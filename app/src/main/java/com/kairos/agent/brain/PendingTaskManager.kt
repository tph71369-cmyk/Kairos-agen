package com.kairos.agent.brain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

sealed interface DialogDecision {
    /** Frame is incomplete — ask ONE deterministic template question. */
    data class Ask(
        val task: PendingTask,
        val question: FrameQuestion,
        val replyText: String
    ) : DialogDecision

    /** Frame is READY — run immediately (with optional 1-line assumption notice). */
    data class Run(
        val task: PendingTask,
        val assumptionNote: String? = null
    ) : DialogDecision

    /** Pending task was cancelled by user ("not this", "cancel", "no"). */
    data class Cancelled(val replyText: String) : DialogDecision

    /** User said "do it" / "yes" / "ok" with no active pending task. */
    data class NothingPending(val replyText: String) : DialogDecision

    /** Free-form chat or non-framed query — pass through to normal AgentBrain. */
    data object PassThrough : DialogDecision

    /** Loop breaker stopped asking because required info is missing with no safe default. */
    data class MissingReport(val task: PendingTask, val replyText: String) : DialogDecision
}

/**
 * Deterministic Phase 5d PendingTask state machine & slot filler.
 * - Typed intent frames decided by code (LLM only proposes {intent, slots, confidence}).
 * - Never re-asks a filled slot; never re-routes a pending question answer as a new command.
 * - Free-text answers can fill multiple slots at once.
 * - Short replies ("do it", "yes", "ok", "go", "no", "cancel", "not this") bind strictly to PendingTask.
 * - Max 3 questions per task + loop breaker (same slot asked twice or 3 in a row).
 * - Single matching contact or app auto-fills without asking.
 * - Memory aliases are strictly firewall-scoped to entities named in the current frame.
 */
class PendingTaskManager(
    var contactLookup: (String) -> List<ContactCandidate> = { emptyList() },
    var appMatcher: (String) -> List<String> = { query -> listOf(query) },
    var memoryAliasLookup: (List<String>, FrameIntent) -> Map<String, String> = { _, _ -> emptyMap() },
    var llmFrameExtractor: (suspend (String, PendingTask?, String) -> IntentFrameResult?)? = null
) {
    private val _pendingTask = MutableStateFlow<PendingTask?>(null)
    val pendingTask: StateFlow<PendingTask?> = _pendingTask.asStateFlow()

    @Volatile
    var lastFailedTask: PendingTask? = null
        private set

    @Volatile
    private var awaitingLiteralConfirm: Pair<PendingTask, String>? = null

    val currentQuestion: FrameQuestion?
        get() = _pendingTask.value?.pendingQuestion

    fun recordFailedTask(task: PendingTask) {
        if (task.intent != FrameIntent.CHAT) {
            lastFailedTask = task.copy(state = PendingState.FAILED, pendingQuestion = null, updatedAtMs = System.currentTimeMillis())
        }
    }

    suspend fun handleInput(
        rawText: String,
        language: String = "en",
        isAnswerChip: Boolean = false
    ): DialogDecision {
        val text = rawText.trim()
        if (text.isEmpty()) return DialogDecision.PassThrough
        val lower = normalizeReply(text)
        val isMl = language == "ml" || text.any { it.code in 0x0D00..0x0D7F }
        val lang = if (isMl) "ml" else "en"
        val current = _pendingTask.value?.takeIf { it.isActive() }

        // 0. Resolve pending literal control-phrase confirmation ("Send the words 'try again' literally?")
        val litConfirm = awaitingLiteralConfirm
        if (litConfirm != null) {
            val (blockedTask, literalWords) = litConfirm
            if (isCancelReply(lower, text) || lower == "no" || lower == "don't send") {
                awaitingLiteralConfirm = null
                cancelTask()
                return DialogDecision.Cancelled(QuestionTemplates.cancelled(lang))
            }
            if (lower == "send literally" || lower == "yes" || lower == "send it" || lower == "confirm" || lower == "yes send literally") {
                awaitingLiteralConfirm = null
                val updated = blockedTask.copy(
                    state = PendingState.READY,
                    pendingQuestion = null,
                    slots = blockedTask.slots +
                        ("text" to SlotValue(literalWords, SlotSource.ANSWER)) +
                        ("allowLiteral" to SlotValue("true", SlotSource.ANSWER)),
                    updatedAtMs = System.currentTimeMillis()
                )
                _pendingTask.value = updated
                return DialogDecision.Run(updated)
            }
            // Any other utterance clears the literal prompt and proceeds normally
            awaitingLiteralConfirm = null
        }

        // 1. Short cancel replies always bind to PendingTask
        if (isCancelReply(lower, text)) {
            return if (current != null) {
                cancelTask()
                DialogDecision.Cancelled(QuestionTemplates.cancelled(lang))
            } else {
                DialogDecision.PassThrough
            }
        }

        // 1.5 Retry control phrases ("try again", "retry", "again", "do it again") NEVER become message text!
        if (isRetryPhrase(lower)) {
            val failed = lastFailedTask
            if (failed != null) {
                val retried = failed.copy(
                    id = java.util.UUID.randomUUID().toString(),
                    state = PendingState.READY,
                    pendingQuestion = null,
                    updatedAtMs = System.currentTimeMillis()
                )
                _pendingTask.value = retried
                return DialogDecision.Run(retried, assumptionNote = "Retrying last failed task.")
            }
            if (current != null && current.pendingQuestion?.slotKey == "text") {
                return buildLiteralConfirmAsk(current, text, lang)
            }
            return DialogDecision.NothingPending(
                if (lang == "ml") "വീണ്ടും ശ്രമിക്കാൻ പരാജയപ്പെട്ട ടാസ്ക് ഒന്നുമില്ല." else "No failed task to retry."
            )
        }

        // 2. Short confirm replies ("do it", "yes", "ok", "go") bind strictly to PendingTask
        if (isConfirmReply(lower, text)) {
            if (current == null) {
                return DialogDecision.NothingPending(QuestionTemplates.nothingPending(lang))
            }
            return confirmOrProceed(current, lang)
        }

        // 3. If a PendingTask is awaiting a question answer, treat input as answering THAT task first!
        if (current != null && (current.pendingQuestion != null || isAnswerChip)) {
            return handleAnswerToPending(current, text, lang)
        }

        // 4. Otherwise extract a new IntentFrame (single-step commands ONLY — multi-step/unclear go to AgentBrain planner!)
        if (FastCommandRouter.isMultiStepOrCompound(text)) {
            return DialogDecision.PassThrough
        }
        val deterministic = parseDeterministicFrame(text, lang)
        val llmCandidate = if (deterministic == null) llmFrameExtractor?.invoke(text, current, lang) else null
        val rawExtracted = guardFrameIntent(text, deterministic ?: llmCandidate)
        if (rawExtracted == null || rawExtracted.intent == FrameIntent.CHAT) {
            return DialogDecision.PassThrough
        }

        // Never hijack non-share commands (e.g., saving URLs to memory) into a Share sheet
        if (rawExtracted.intent == FrameIntent.SHARE_ITEM &&
            !Regex("""\bshare\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        ) {
            return DialogDecision.PassThrough
        }

        // Auto-extract explicit app name before ever prompting dialog.ask(app)
        val mergedSlots = rawExtracted.slots.toMutableMap()
        if (!mergedSlots.containsKey("app")) {
            extractAppFromText(text)?.let { explicitApp ->
                mergedSlots["app"] = explicitApp
            }
        }

        val initialSlots = mergedSlots.mapValues { SlotValue(it.value, SlotSource.USER_TEXT) }
        val fresh = PendingTask(
            intent = rawExtracted.intent,
            state = PendingState.COLLECTING,
            originalText = text,
            language = lang,
            slots = initialSlots
        )

        // Content guard on send_message / send_voice_message: block unquoted control phrases!
        val bodyText = fresh.slot("text").orEmpty()
        val isQuoted = hasExplicitQuotesAround(text, bodyText)
        if ((fresh.intent == FrameIntent.SEND_MESSAGE || fresh.intent == FrameIntent.SEND_VOICE_MESSAGE) &&
            bodyText.isNotBlank() &&
            !isQuoted &&
            VoiceMessageSender.isControlPhrase(bodyText)
        ) {
            return buildLiteralConfirmAsk(fresh, bodyText, lang)
        }

        if (isQuoted && VoiceMessageSender.isControlPhrase(bodyText)) {
            return advanceTask(fresh.copy(slots = fresh.slots + ("allowLiteral" to SlotValue("true", SlotSource.USER_TEXT))))
        }

        return advanceTask(fresh)
    }

    private fun buildLiteralConfirmAsk(task: PendingTask, phrase: String, lang: String): DialogDecision.Ask {
        val clean = phrase.trim().trim('"', '\'')
        awaitingLiteralConfirm = task to clean
        val prompt = "Send the words '$clean' literally?"
        val q = FrameQuestion(
            id = "q_literal_control_${clean.replace(" ", "_")}",
            slotKey = "allowLiteral",
            promptEn = prompt,
            promptMl = prompt,
            options = listOf("Send literally", "Cancel")
        )
        val updated = task.copy(
            state = PendingState.COLLECTING,
            pendingQuestion = q,
            updatedAtMs = System.currentTimeMillis()
        )
        _pendingTask.value = updated
        return DialogDecision.Ask(updated, q, prompt)
    }

    /** Manually edit a single slot from the Home PendingTask card Edit dialog. */
    fun editSlot(slotKey: String, newValue: String): DialogDecision? {
        val current = _pendingTask.value ?: return null
        val clean = newValue.trim()
        val nextSlots = current.slots.toMutableMap()
        if (clean.isEmpty()) {
            nextSlots.remove(slotKey)
        } else {
            nextSlots[slotKey] = SlotValue(clean, SlotSource.ANSWER)
            if (slotKey == "text" && current.intent == FrameIntent.SEND_VOICE_MESSAGE && !nextSlots.containsKey("audioMode")) {
                nextSlots["audioMode"] = SlotValue(AudioMode.TTS_TEXT.wireName, SlotSource.ANSWER)
            }
        }
        val updated = current.copy(
            slots = nextSlots,
            contactCandidates = if (slotKey == "contact") emptyList() else current.contactCandidates,
            updatedAtMs = System.currentTimeMillis()
        )
        return advanceTask(updated)
    }

    /** Triggered by the Run button on Home PendingTask card. */
    fun runNow(): DialogDecision {
        val current = _pendingTask.value?.takeIf { it.isActive() }
            ?: return DialogDecision.NothingPending(QuestionTemplates.nothingPending("en"))
        return confirmOrProceed(current, current.language)
    }

    /** Shows a Run/Cancel confirmation card built from a local FastCommandRouter parse on watchdog timeout. */
    fun showConfirmationCardForParse(parsed: ParsedLocalCommand, rawText: String, language: String = "en"): PendingTask? {
        val (intent, slots) = when (parsed) {
            is ParsedLocalCommand.SendMessage -> {
                val i = if (parsed.isVoiceNote) FrameIntent.SEND_VOICE_MESSAGE else FrameIntent.SEND_MESSAGE
                val s = buildMap {
                    put("app", parsed.channel)
                    parsed.contact?.let { put("contact", it) }
                    parsed.body?.let { put("text", it) }
                    parsed.audioMode?.let { put("audioMode", it.wireName) }
                }
                i to s
            }
            is ParsedLocalCommand.CallContact -> FrameIntent.CALL to mapOf("contact" to parsed.contact)
            is ParsedLocalCommand.OpenActivity -> FrameIntent.OPEN_APP to mapOf("app" to parsed.appQuery)
            is ParsedLocalCommand.PlayMedia -> FrameIntent.PLAY_MEDIA to buildMap {
                put("query", parsed.query)
                parsed.app?.let { put("app", it) }
            }
            is ParsedLocalCommand.SetAlarm -> FrameIntent.SET_ALARM to mapOf("time" to parsed.time)
            is ParsedLocalCommand.SetTimer -> FrameIntent.SET_TIMER to mapOf("seconds" to parsed.seconds.toString())
            is ParsedLocalCommand.CreateCalendarEvent -> FrameIntent.CREATE_EVENT to buildMap {
                put("title", parsed.title)
                if (parsed.dateHint.isNotBlank()) put("date", parsed.dateHint)
                if (parsed.timeHint.isNotBlank()) put("time", parsed.timeHint)
                put("allDay", parsed.allDay.toString())
            }
            is ParsedLocalCommand.DraftWhatsApp -> FrameIntent.DRAFT_MESSAGE to buildMap {
                put("app", "WhatsApp")
                put("contact", parsed.recipient)
                put("text", parsed.message)
            }
            else -> return null
        }
        val task = PendingTask(
            intent = intent,
            state = PendingState.READY,
            originalText = rawText,
            language = language,
            slots = slots.mapValues { SlotValue(it.value, SlotSource.USER_TEXT) }
        )
        _pendingTask.value = task
        return task
    }

    fun cancelTask() {
        val current = _pendingTask.value ?: return
        _pendingTask.value = current.copy(
            state = PendingState.CANCELLED,
            pendingQuestion = null,
            updatedAtMs = System.currentTimeMillis()
        )
        _pendingTask.value = null
    }

    fun clearIfFinished() {
        val cur = _pendingTask.value
        if (cur != null && !cur.isActive()) {
            _pendingTask.value = null
        }
    }

    fun markExecuting(taskId: String? = null) {
        val cur = _pendingTask.value ?: return
        if (taskId != null && cur.id != taskId) return
        _pendingTask.value = cur.copy(state = PendingState.EXECUTING, pendingQuestion = null, updatedAtMs = System.currentTimeMillis())
    }

    fun markVerifying(taskId: String? = null) {
        val cur = _pendingTask.value ?: return
        if (taskId != null && cur.id != taskId) return
        _pendingTask.value = cur.copy(state = PendingState.VERIFYING, updatedAtMs = System.currentTimeMillis())
    }

    fun markDone(taskId: String? = null) {
        val cur = _pendingTask.value ?: return
        if (taskId != null && cur.id != taskId) return
        _pendingTask.value = null
    }

    fun markFailed(taskId: String? = null) {
        val cur = _pendingTask.value ?: return
        if (taskId != null && cur.id != taskId) return
        recordFailedTask(cur)
        _pendingTask.value = null
    }

    /** Force-sets a picked audio file URI for SEND_VOICE_MESSAGE file mode. */
    fun attachAudioFileUri(uriString: String): DialogDecision? {
        val current = _pendingTask.value ?: return null
        val nextSlots = current.slots.toMutableMap()
        nextSlots["audioMode"] = SlotValue(AudioMode.FILE.wireName, SlotSource.ANSWER)
        nextSlots["fileUri"] = SlotValue(uriString, SlotSource.ANSWER)
        return advanceTask(current.copy(slots = nextSlots, pendingQuestion = null, updatedAtMs = System.currentTimeMillis()))
    }

    /** Helper used by loop-breaker tests or explicit repeated prompt checks. */
    fun shouldBreakLoop(task: PendingTask, nextSlotKey: String): Boolean {
        val timesAsked = task.askedSlotCounts[nextSlotKey] ?: 0
        return timesAsked >= 1 || task.questionCount >= MAX_QUESTIONS_PER_TASK
    }

    private fun confirmOrProceed(current: PendingTask, lang: String): DialogDecision {
        val withDefaults = applyBestGuessDefaults(current.copy(language = lang)).let { defaulted ->
            if (defaulted.intent == FrameIntent.SEND_VOICE_MESSAGE &&
                !defaulted.hasSlot("text") &&
                AudioMode.fromString(defaulted.slot("audioMode")) == AudioMode.TTS_TEXT &&
                defaulted.slots["audioMode"]?.source != SlotSource.ANSWER
            ) {
                defaulted.copy(
                    slots = defaulted.slots + ("audioMode" to SlotValue(AudioMode.RECORD_NOW.wireName, SlotSource.BEST_GUESS))
                )
            } else {
                defaulted
            }
        }
        val stillMissing = missingRequiredSlot(withDefaults)
        if (stillMissing == null) {
            val assumption = if (withDefaults.slots.values.any { it.source == SlotSource.BEST_GUESS } ||
                current.questionCount >= MAX_QUESTIONS_PER_TASK
            ) {
                QuestionTemplates.assumptionLine(withDefaults)
            } else null
            val ready = withDefaults.copy(
                state = PendingState.READY,
                pendingQuestion = null,
                assumptionNote = assumption,
                updatedAtMs = System.currentTimeMillis()
            )
            _pendingTask.value = ready
            return DialogDecision.Run(ready, assumptionNote = assumption)
        }
        return advanceTask(withDefaults)
    }

    private fun handleAnswerToPending(
        current: PendingTask,
        rawAnswer: String,
        lang: String
    ): DialogDecision {
        val q = current.pendingQuestion
        val lower = rawAnswer.trim().lowercase()
        val nextSlots = current.slots.toMutableMap()
        var nextCandidates = current.contactCandidates

        // Handle explicit option taps for SEND_VOICE_MESSAGE audio mode
        if (current.intent == FrameIntent.SEND_VOICE_MESSAGE && (q?.slotKey == "audioMode" || q?.slotKey == "text")) {
            when {
                lower == QuestionTemplates.OPT_SAY_NOW.lowercase() || lower == "record now" || lower == "record" || lower == "speak now" -> {
                    nextSlots["audioMode"] = SlotValue(AudioMode.RECORD_NOW.wireName, SlotSource.ANSWER)
                    return advanceTask(current.copy(slots = nextSlots, language = lang, pendingQuestion = null))
                }
                lower == QuestionTemplates.OPT_PICK_FILE.lowercase() || lower == "audio file" || lower == "file" -> {
                    nextSlots["audioMode"] = SlotValue(AudioMode.FILE.wireName, SlotSource.ANSWER)
                    return advanceTask(current.copy(slots = nextSlots, language = lang, pendingQuestion = null))
                }
                lower == QuestionTemplates.OPT_TYPE_TEXT.lowercase() -> {
                    nextSlots["audioMode"] = SlotValue(AudioMode.TTS_TEXT.wireName, SlotSource.ANSWER)
                    val updated = current.copy(slots = nextSlots, language = lang, pendingQuestion = null)
                    return advanceTask(updated)
                }
            }
        }

        // First try multi-slot extraction so a full sentence fills several slots at once!
        val multi = extractMultiSlots(rawAnswer, current.intent)
        multi.forEach { (k, v) ->
            if (v.isNotBlank()) {
                nextSlots[k] = SlotValue(v, SlotSource.ANSWER)
                if (k == "contact") nextCandidates = emptyList()
            }
        }

        // Bind directly to the pending question's target slot if multi-slot extraction didn't already fill it
        if (q != null && !multi.containsKey(q.slotKey)) {
            when (q.slotKey) {
                "audioMode" -> {
                    val mode = AudioMode.fromString(rawAnswer)
                    if (mode != null) {
                        nextSlots["audioMode"] = SlotValue(mode.wireName, SlotSource.ANSWER)
                    } else {
                        // User typed actual message content directly when asked how/what to send!
                        nextSlots["audioMode"] = SlotValue(AudioMode.TTS_TEXT.wireName, SlotSource.ANSWER)
                        nextSlots["text"] = SlotValue(rawAnswer, SlotSource.ANSWER)
                    }
                }
                "contact" -> {
                    val picked = current.contactCandidates.firstOrNull {
                        it.displayName.equals(rawAnswer, ignoreCase = true) ||
                            it.phoneNumber.equals(rawAnswer, ignoreCase = true)
                    }
                    if (picked != null) {
                        nextSlots["contact"] = SlotValue(picked.displayName, SlotSource.ANSWER)
                        nextSlots["phone"] = SlotValue(picked.phoneNumber, SlotSource.CONTACT_LOOKUP)
                        nextCandidates = emptyList()
                    } else {
                        nextSlots["contact"] = SlotValue(rawAnswer, SlotSource.ANSWER)
                        nextCandidates = emptyList()
                    }
                }
                "seconds" -> {
                    val secs = parseDurationSeconds(rawAnswer) ?: 60
                    nextSlots["seconds"] = SlotValue(secs.toString(), SlotSource.ANSWER)
                }
                "text" -> {
                    val isQuoted = hasExplicitQuotesAround(rawAnswer, rawAnswer.trim().trim('"', '\''))
                    val unquoted = rawAnswer.trim().trim('"', '\'')
                    if (!isQuoted && VoiceMessageSender.isControlPhrase(unquoted) &&
                        (current.intent == FrameIntent.SEND_MESSAGE || current.intent == FrameIntent.SEND_VOICE_MESSAGE)
                    ) {
                        return buildLiteralConfirmAsk(current, unquoted, lang)
                    }
                    nextSlots["text"] = SlotValue(unquoted, SlotSource.ANSWER)
                    if (isQuoted && VoiceMessageSender.isControlPhrase(unquoted)) {
                        nextSlots["allowLiteral"] = SlotValue("true", SlotSource.ANSWER)
                    }
                    if (current.intent == FrameIntent.SEND_VOICE_MESSAGE) {
                        nextSlots["audioMode"] = SlotValue(AudioMode.TTS_TEXT.wireName, SlotSource.ANSWER)
                    }
                }
                else -> {
                    nextSlots[q.slotKey] = SlotValue(rawAnswer, SlotSource.ANSWER)
                }
            }
        }

        val updated = current.copy(
            slots = nextSlots,
            contactCandidates = nextCandidates,
            language = lang,
            pendingQuestion = null,
            updatedAtMs = System.currentTimeMillis()
        )
        return advanceTask(updated)
    }

    private fun advanceTask(initial: PendingTask): DialogDecision {
        var task = initial

        // A. Auto-fill audioMode=tts_text if user already supplied text for voice message
        if (task.intent == FrameIntent.SEND_VOICE_MESSAGE && task.hasSlot("text") && !task.hasSlot("audioMode")) {
            task = task.copy(
                slots = task.slots + ("audioMode" to SlotValue(AudioMode.TTS_TEXT.wireName, SlotSource.USER_TEXT))
            )
        }

        // B. Firewall-scoped memory alias defaults ONLY for entities named in this frame
        val frameEntities = task.entitiesForMemory()
        if (frameEntities.isNotEmpty()) {
            val defaults = memoryAliasLookup(frameEntities, task.intent)
            if (defaults.isNotEmpty()) {
                val merged = task.slots.toMutableMap()
                defaults.forEach { (k, v) ->
                    if (!merged.containsKey(k) && v.isNotBlank() && isSlotAllowedFromMemory(k, task)) {
                        merged[k] = SlotValue(v, SlotSource.MEMORY_DEFAULT)
                    }
                }
                task = task.copy(slots = merged)
            }
        }

        // C. App normalization: single match -> auto-fill; multiple -> ask once
        val rawApp = task.slot("app")
        if (!rawApp.isNullOrBlank() && task.appCandidates.isEmpty()) {
            val matches = appMatcher(rawApp)
            if (matches.size == 1) {
                task = task.copy(
                    slots = task.slots + ("app" to SlotValue(matches[0], task.slots["app"]?.source ?: SlotSource.USER_TEXT)),
                    appCandidates = matches
                )
            } else if (matches.size > 1) {
                task = task.copy(appCandidates = matches)
                val q = QuestionTemplates.forMissingSlot(task.intent, "app", appCandidates = matches)
                return askOrBreakLoop(task, q)
            }
        }

        // D. Contact lookup: NEVER run on email requests or email addresses!
        val rawContact = task.slot("contact")
        val exactEmail = task.slot("email")
            ?: MessageChannelPolicy.extractEmail(rawContact)
            ?: MessageChannelPolicy.extractEmail(task.originalText)
        val isEmailTask = MessageChannelPolicy.isEmailRequest(task.slot("app"), rawContact, task.slot("email"), task.originalText) &&
            !task.originalText.lowercase(Locale.US).contains("whatsapp") &&
            !task.originalText.lowercase(Locale.US).contains("sms")
        if (exactEmail != null || isEmailTask) {
            val updated = task.slots.toMutableMap()
            if (exactEmail != null) {
                updated["contact"] = SlotValue(exactEmail, SlotSource.USER_TEXT)
                updated["email"] = SlotValue(exactEmail, SlotSource.USER_TEXT)
            }
            updated["app"] = SlotValue(MessageChannelPolicy.displayEmailChannel(task.slot("app"), task.originalText), SlotSource.USER_TEXT)
            updated.remove("phone")
            task = task.copy(slots = updated)
        }
        val phoneAlreadyResolved = task.hasSlot("phone")
        if (!isEmailTask && exactEmail == null && !rawContact.isNullOrBlank() && !phoneAlreadyResolved && task.contactCandidates.isEmpty()) {
            val digits = rawContact.filter { it.isDigit() }
            if (digits.length >= 6 && digits.length >= rawContact.length - 4) {
                task = task.copy(
                    slots = task.slots + ("phone" to SlotValue(rawContact, SlotSource.USER_TEXT))
                )
            } else {
                val matches = contactLookup(rawContact)
                when {
                    matches.size == 1 -> {
                        val m = matches[0]
                        val updatedSlots = task.slots.toMutableMap()
                        updatedSlots["contact"] = SlotValue(m.displayName, SlotSource.CONTACT_LOOKUP)
                        updatedSlots["phone"] = SlotValue(m.phoneNumber, SlotSource.CONTACT_LOOKUP)
                        task = task.copy(slots = updatedSlots, contactCandidates = matches)
                    }
                    matches.size > 1 -> {
                        task = task.copy(contactCandidates = matches)
                        val q = QuestionTemplates.forMissingSlot(
                            intent = task.intent,
                            slotKey = "contact",
                            contactCandidates = matches
                        )
                        return askOrBreakLoop(task, q)
                    }
                }
            }
        }

        // E. Check required missing slots (ask strictly ONE at a time using code templates)
        val missing = missingRequiredSlot(task)
        if (missing != null) {
            val q = QuestionTemplates.forMissingSlot(
                intent = task.intent,
                slotKey = missing,
                contactCandidates = task.contactCandidates,
                appCandidates = task.appCandidates
            )
            return askOrBreakLoop(task, q)
        }

        // F. All required slots filled -> READY
        val ready = task.copy(
            state = PendingState.READY,
            pendingQuestion = null,
            updatedAtMs = System.currentTimeMillis()
        )
        _pendingTask.value = ready
        return DialogDecision.Run(ready, assumptionNote = ready.assumptionNote)
    }

    private fun askOrBreakLoop(task: PendingTask, question: FrameQuestion): DialogDecision {
        // Loop breaker: never ask the same slot twice, never exceed MAX_QUESTIONS_PER_TASK (3)
        if (shouldBreakLoop(task, question.slotKey)) {
            val defaulted = applyBestGuessDefaults(task)
            val remaining = missingRequiredSlot(defaulted)
            return if (remaining == null) {
                val assumption = QuestionTemplates.assumptionLine(defaulted)
                val ready = defaulted.copy(
                    state = PendingState.READY,
                    pendingQuestion = null,
                    assumptionNote = assumption,
                    updatedAtMs = System.currentTimeMillis()
                )
                _pendingTask.value = ready
                DialogDecision.Run(ready, assumptionNote = assumption)
            } else {
                val msg = if (task.language == "ml") {
                    "തുടരാൻ $remaining ആവശ്യമാണ്. ദയവായി അത് നൽകുക."
                } else {
                    "Stopped asking after ${task.questionCount} question(s). Still missing: $remaining."
                }
                _pendingTask.value = defaulted.copy(state = PendingState.COLLECTING, pendingQuestion = null)
                DialogDecision.MissingReport(defaulted, msg)
            }
        }

        val updatedCounts = task.askedSlotCounts.toMutableMap()
        updatedCounts[question.slotKey] = (updatedCounts[question.slotKey] ?: 0) + 1
        val next = task.copy(
            state = PendingState.COLLECTING,
            askedQuestionIds = task.askedQuestionIds + question.id,
            askedSlotCounts = updatedCounts,
            questionCount = task.questionCount + 1,
            pendingQuestion = question,
            updatedAtMs = System.currentTimeMillis()
        )
        _pendingTask.value = next
        return DialogDecision.Ask(
            task = next,
            question = question,
            replyText = question.promptFor(next.language)
        )
    }

    private fun missingRequiredSlot(task: PendingTask): String? {
        for (req in task.intent.requiredSlots) {
            if (!task.hasSlot(req)) return req
        }
        // Conditional required slots for SEND_VOICE_MESSAGE
        if (task.intent == FrameIntent.SEND_VOICE_MESSAGE) {
            val mode = AudioMode.fromString(task.slot("audioMode"))
            if (mode == AudioMode.TTS_TEXT && !task.hasSlot("text")) return "text"
            // fileUri is fulfilled right after launching the system audio picker in the executor
        }
        return null
    }

    private fun applyBestGuessDefaults(task: PendingTask): PendingTask {
        val next = task.slots.toMutableMap()
        when (task.intent) {
            FrameIntent.SEND_VOICE_MESSAGE -> {
                if (!next.containsKey("app")) next["app"] = SlotValue("WhatsApp", SlotSource.BEST_GUESS)
                if (!next.containsKey("audioMode")) {
                    next["audioMode"] = if (next.containsKey("text")) {
                        SlotValue(AudioMode.TTS_TEXT.wireName, SlotSource.BEST_GUESS)
                    } else {
                        SlotValue(AudioMode.RECORD_NOW.wireName, SlotSource.BEST_GUESS)
                    }
                }
            }
            FrameIntent.SEND_MESSAGE -> {
                if (!next.containsKey("app")) next["app"] = SlotValue("WhatsApp", SlotSource.BEST_GUESS)
            }
            FrameIntent.SET_TIMER -> {
                if (!next.containsKey("seconds")) next["seconds"] = SlotValue("60", SlotSource.BEST_GUESS)
            }
            else -> Unit
        }
        return task.copy(slots = next)
    }

    private fun isSlotAllowedFromMemory(slotKey: String, task: PendingTask): Boolean {
        // Memory may only fill preferences/aliases for slots relevant to the user's current frame intent.
        // Never allow memory to inject an unrelated app (like Telegram bot) into a WhatsApp task!
        if (slotKey == "app" && task.hasSlot("app")) return false
        return slotKey in setOf("phone", "contact", "app") && task.intent != FrameIntent.CHAT
    }

    companion object {
        const val MAX_QUESTIONS_PER_TASK = 3

        private val CONFIRM_REPLIES = setOf(
            "do it", "yes", "ok", "okay", "go", "go ahead", "run", "run it",
            "send it", "sure", "yep", "yeah", "proceed", "confirm", "athe", "അതെ", "ചെയ്യൂ"
        )

        private val CANCEL_REPLIES = setOf(
            "not this", "no", "cancel", "nope", "never mind", "nevermind",
            "abort", "forget it", "don't", "dont", "venda", "വേണ്ട", "റദ്ദാക്കുക"
        )

        private val RETRY_REPLIES = setOf(
            "try again", "retry", "again", "do it again", "veendum cheyyu", "വീണ്ടും ചെയ്യുക"
        )

        fun normalizeReply(raw: String): String =
            raw.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9\\s\\u0D00-\\u0D7F]"), "").replace(Regex("\\s+"), " ").trim()

        fun isConfirmReply(normalized: String, raw: String): Boolean =
            normalized in CONFIRM_REPLIES || raw.trim() in CONFIRM_REPLIES

        fun isCancelReply(normalized: String, raw: String): Boolean =
            normalized in CANCEL_REPLIES || raw.trim() in CANCEL_REPLIES

        fun isRetryPhrase(normalized: String): Boolean =
            normalized in RETRY_REPLIES

        fun hasExplicitQuotesAround(fullText: String, candidate: String): Boolean {
            val clean = candidate.trim()
            if (clean.isEmpty()) return false
            return fullText.contains("\"$clean\"") || fullText.contains("'$clean'") ||
                fullText.contains("“$clean”") || fullText.contains("‘$clean’")
        }

        /**
         * Deterministic frame parser covering common Android assistant tasks with zero LLM drift.
         */
        fun parseDeterministicFrame(rawText: String, language: String = "en"): IntentFrameResult? {
            val text = GoalEngine.normalizeInstruction(rawText).trim()
            val lower = text.lowercase(Locale.US)
            if (lower.isEmpty()) return null

            // 0. Multi-step / compound commands MUST pass through to the AgentBrain planner loop.
            if (FastCommandRouter.isMultiStepOrCompound(text)) return null

            // 0a. Calendar event MUST run before alarm/open_app so "event" never becomes an alarm or opens Calendar only.
            FastCommandRouter.parseCalendarEventCommand(text)?.let { ev ->
                val slots = buildMap {
                    put("title", ev.title)
                    if (ev.dateHint.isNotBlank()) put("date", ev.dateHint)
                    if (ev.timeHint.isNotBlank()) put("time", ev.timeHint)
                    put("allDay", ev.allDay.toString())
                }
                return IntentFrameResult(FrameIntent.CREATE_EVENT, slots, 0.96f)
            }

            // 0b. Draft message MUST run before SEND_MESSAGE so "draft" NEVER auto-sends.
            FastCommandRouter.parseDraftCommand(text)?.let { draft ->
                if (draft is ParsedLocalCommand.DraftWhatsApp) {
                    val slots = buildMap {
                        put("app", "WhatsApp")
                        put("contact", draft.recipient)
                        if (draft.message.isNotBlank()) put("text", draft.message)
                    }
                    return IntentFrameResult(FrameIntent.DRAFT_MESSAGE, slots, 0.96f)
                }
            }

            // 1. Voice message (EN, Manglish, Malayalam)
            val isVoiceMsg = ("voice message" in lower || "voice note" in lower || "audio message" in lower ||
                "വോയ്സ്" in text || "വോയ്‌സ്" in text || "വോയിസ്" in text) &&
                ("send" in lower || "message" in lower || "whatsapp" in lower || "telegram" in lower ||
                    "to " in lower || "ayakku" in lower || "ayakkuka" in lower || "അയയ്ക്ക" in text ||
                    "അയക്കു" in text || "voice" in lower || "വോയ്" in text || "വോയി" in text)
            if (isVoiceMsg) {
                val slots = extractMultiSlots(text, FrameIntent.SEND_VOICE_MESSAGE).toMutableMap()
                if (!slots.containsKey("audioMode")) {
                    slots["audioMode"] = AudioMode.TTS_TEXT.wireName
                }
                return IntentFrameResult(FrameIntent.SEND_VOICE_MESSAGE, slots, 0.96f)
            }

            // 2. Call / video call
            if (lower.startsWith("call ") || lower.startsWith("video call ") || lower.startsWith("voice call ") ||
                lower.startsWith("dial ") || lower.startsWith("phone ")
            ) {
                val slots = extractMultiSlots(text, FrameIntent.CALL)
                if (slots.containsKey("contact")) {
                    return IntentFrameResult(FrameIntent.CALL, slots, 0.92f)
                }
            }

            // 3. Set alarm (NEVER match event/calendar commands as alarms!)
            val hasEventWord = Regex("""\b(?:event|calendar|meeting|appointment)\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower)
            val hasAlarmWord = Regex("""\balarm\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower)
            if ((!hasEventWord || hasAlarmWord) &&
                ("set alarm" in lower || "set an alarm" in lower || "alarm for" in lower || "wake me" in lower)
            ) {
                val slots = extractMultiSlots(text, FrameIntent.SET_ALARM)
                return IntentFrameResult(FrameIntent.SET_ALARM, slots, 0.93f)
            }

            // 4. Set timer
            if ("set timer" in lower || "set a timer" in lower || "timer for" in lower) {
                val slots = extractMultiSlots(text, FrameIntent.SET_TIMER)
                return IntentFrameResult(FrameIntent.SET_TIMER, slots, 0.93f)
            }

            // 5. Text / Email message (email checked FIRST before WhatsApp/SMS!)
            val isCompound = listOf(" then ", " download ", " copy ", " paste ", " join ", " forward ").any { it in lower }
            if (!isCompound) {
                val emailCmd = FastCommandRouter.parseSendEmailCommand(text)
                if (emailCmd != null && !emailCmd.contact.isNullOrBlank()) {
                    return IntentFrameResult(
                        FrameIntent.SEND_MESSAGE,
                        buildMap {
                            put("app", emailCmd.channel)
                            put("contact", emailCmd.contact)
                            put("email", emailCmd.contact)
                            emailCmd.body?.takeIf { it.isNotBlank() }?.let { put("text", it) }
                            emailCmd.rawSlots["subject"]?.takeIf { it.isNotBlank() }?.let { put("subject", it) }
                        },
                        0.96f
                    )
                }
                val bodyFirst = Regex(
                    """^send\s+["']?(.+?)["']?\s+to\s+(.+?)\s+(?:on|in|via)\s+(whatsapp|watsap|whastapp|wa|telegram|telgram|tg|sms)$""",
                    RegexOption.IGNORE_CASE
                ).matchEntire(text.trimEnd('.', '!', '?'))
                if (bodyFirst != null) {
                    val app = when (bodyFirst.groupValues[3].lowercase(Locale.US)) {
                        "sms" -> "SMS"
                        "telegram", "telgram", "tg" -> "Telegram"
                        else -> "WhatsApp"
                    }
                    return IntentFrameResult(
                        FrameIntent.SEND_MESSAGE,
                        mapOf("app" to app, "contact" to bodyFirst.groupValues[2].trim(), "text" to bodyFirst.groupValues[1].trim()),
                        0.95f
                    )
                }
                if (lower.startsWith("send a message") || lower.startsWith("send message") ||
                    lower.startsWith("message ") || lower.startsWith("text ") ||
                    lower.startsWith("whatsapp ") || lower.startsWith("send whatsapp") ||
                    lower.startsWith("send sms")
                ) {
                    val slots = extractMultiSlots(text, FrameIntent.SEND_MESSAGE)
                    if (slots.isNotEmpty()) {
                        return IntentFrameResult(FrameIntent.SEND_MESSAGE, slots, 0.90f)
                    }
                }
            }

            // 6. Play <query> in <app>
            val playMatch = Regex("""^(?:please\s+)?play\s+(.+?)(?:\s+(?:on|in|via)\s+(youtube|spotify|chrome|music))?$""", RegexOption.IGNORE_CASE)
                .matchEntire(text.trimEnd('.', '!', '?'))
            if (!isCompound && playMatch != null) {
                val slots = mutableMapOf("query" to playMatch.groupValues[1].trim())
                playMatch.groupValues[2].trim().takeIf { it.isNotBlank() }?.let { slots["app"] = it }
                return IntentFrameResult(FrameIntent.PLAY_MEDIA, slots, 0.91f)
            }

            return null
        }

        /**
         * Post-guards any LLM-proposed intent frame so known misclassifications can never happen:
         * - Multi-step commands pass through to AgentBrain planner.
         * - "event"/"calendar" commands can NEVER become SET_ALARM or OPEN_APP("Calendar").
         * - "draft"/"compose"/"prepare" commands can NEVER become SEND_MESSAGE/SEND_VOICE_MESSAGE.
         * - "search X and save to notes" can NEVER become a bare WEB_SEARCH.
         */
        fun guardFrameIntent(rawText: String, candidate: IntentFrameResult?): IntentFrameResult? {
            if (candidate == null) return null
            val lower = rawText.trim().lowercase(Locale.US)
            if (FastCommandRouter.isMultiStepOrCompound(rawText)) return null

            val mentionsEvent = Regex("""\b(?:event|calendar|meeting|appointment)\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower)
            val mentionsAlarm = Regex("""\balarm\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower)
            if (mentionsEvent && !mentionsAlarm && (candidate.intent == FrameIntent.SET_ALARM || candidate.intent == FrameIntent.OPEN_APP)) {
                val ev = FastCommandRouter.parseCalendarEventCommand(rawText)
                if (ev != null) {
                    return IntentFrameResult(
                        FrameIntent.CREATE_EVENT,
                        buildMap {
                            put("title", ev.title)
                            if (ev.dateHint.isNotBlank()) put("date", ev.dateHint)
                            if (ev.timeHint.isNotBlank()) put("time", ev.timeHint)
                            put("allDay", ev.allDay.toString())
                        },
                        0.95f
                    )
                }
                return null
            }

            val isDraftPhrase = Regex("""^(?:please\s+)?(?:draft|compose|prepare)\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower) &&
                !Regex("""\bsend\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower)
            if (isDraftPhrase && (candidate.intent == FrameIntent.SEND_MESSAGE || candidate.intent == FrameIntent.SEND_VOICE_MESSAGE)) {
                return IntentFrameResult(
                    FrameIntent.DRAFT_MESSAGE,
                    candidate.slots + ("app" to (candidate.slots["app"] ?: "WhatsApp")),
                    0.95f
                )
            }

            if (candidate.intent == FrameIntent.WEB_SEARCH && lower.contains("save") &&
                (lower.contains("note") || lower.contains("memory"))
            ) {
                return null
            }

            // Hard email lock: if raw text contains an email address (or email send request),
            // NEVER let an LLM frame switch the app to WhatsApp/SMS or replace the email address.
            val rawEmail = MessageChannelPolicy.extractEmail(rawText)
            if (rawEmail != null && (candidate.intent == FrameIntent.SEND_MESSAGE || candidate.intent == FrameIntent.SEND_VOICE_MESSAGE)) {
                val lockedSlots = candidate.slots.toMutableMap()
                lockedSlots["app"] = MessageChannelPolicy.displayEmailChannel(candidate.slots["app"], rawText)
                lockedSlots["contact"] = rawEmail
                lockedSlots["email"] = rawEmail
                lockedSlots.remove("phone")
                return IntentFrameResult(FrameIntent.SEND_MESSAGE, lockedSlots, candidate.confidence)
            }

            return candidate
        }

        /**
         * Extracts ALL recognizable slots from a free-text sentence at once.
         * Supports phrases like "send a voice message on whatsapp to hamraz saying hi this is a test"
         * or typed answers like "on WhatsApp to Hamraz saying hello there".
         */
        fun extractMultiSlots(rawText: String, intent: FrameIntent): Map<String, String> {
            val text = rawText.trim()
            val lower = text.lowercase(Locale.US)
            val out = mutableMapOf<String, String>()

            // Detect email address FIRST before any app/contact parsing!
            val exactEmail = MessageChannelPolicy.extractEmail(text)
            if (exactEmail != null) {
                out["contact"] = exactEmail
                out["email"] = exactEmail
                out["app"] = MessageChannelPolicy.displayEmailChannel(null, text)
            }

            // App extraction (don't override locked Email channel with unrelated tokens)
            if (!out.containsKey("email")) {
                extractAppFromText(text)?.let { out["app"] = it }
            }

            // Audio mode extraction for voice message
            if (intent == FrameIntent.SEND_VOICE_MESSAGE) {
                when {
                    "record now" in lower || "say it now" in lower || "record my voice" in lower || "let me speak" in lower ->
                        out["audioMode"] = AudioMode.RECORD_NOW.wireName
                    "audio file" in lower || "pick file" in lower || "from file" in lower ->
                        out["audioMode"] = AudioMode.FILE.wireName
                }
            }

            // Video call flag
            if (intent == FrameIntent.CALL && "video" in lower) {
                out["video"] = "true"
            }

            // 1. Voice-message body-before-target patterns (EN / Manglish / Malayalam)
            if (intent == FrameIntent.SEND_VOICE_MESSAGE) {
                val cleanSentence = text.trimEnd('.', '!', '?').trim()

                // Pattern A: "send <text> as (a) voice message/note to <contact> (in/on/via <app>)"
                val bodyAsVoiceToContact = Regex(
                    """^(?:please\s+)?send\s+["']?(.+?)["']?\s+(?:as\s+(?:a\s+|an\s+)?)(?:voice\s+message|voice\s+note|audio\s+message)\s+to\s+(.+?)(?:\s+(?:in|on|via)\s+(whatsapp|telegram|sms))?$""",
                    RegexOption.IGNORE_CASE
                ).matchEntire(cleanSentence)
                if (bodyAsVoiceToContact != null) {
                    val body = bodyAsVoiceToContact.groupValues[1].trim()
                    val contact = bodyAsVoiceToContact.groupValues[2].trim()
                    if (body.isNotBlank() && !isGenericVoicePlaceholder(body)) out["text"] = body
                    if (contact.isNotBlank()) out["contact"] = contact
                    bodyAsVoiceToContact.groupValues[3].trim().takeIf { it.isNotBlank() }?.let {
                        out["app"] = normalizeParsedApp(it)
                    }
                    out.putIfAbsent("audioMode", AudioMode.TTS_TEXT.wireName)
                }

                // Pattern B: "send <text> to <contact> (in/on/via <app>) as (a) voice message/note"
                if (!out.containsKey("text")) {
                    val bodyToContactAsVoice = Regex(
                        """^(?:please\s+)?send\s+["']?(.+?)["']?\s+to\s+(.+?)(?:\s+(?:in|on|via)\s+(whatsapp|telegram|sms))?\s+as\s+(?:a\s+|an\s+)?(?:voice\s+message|voice\s+note|audio\s+message)$""",
                        RegexOption.IGNORE_CASE
                    ).matchEntire(cleanSentence)
                    if (bodyToContactAsVoice != null) {
                        val body = bodyToContactAsVoice.groupValues[1].trim()
                        val contact = bodyToContactAsVoice.groupValues[2].trim()
                        if (body.isNotBlank() && !isGenericVoicePlaceholder(body)) out["text"] = body
                        if (contact.isNotBlank()) out["contact"] = contact
                        bodyToContactAsVoice.groupValues[3].trim().takeIf { it.isNotBlank() }?.let {
                            out["app"] = normalizeParsedApp(it)
                        }
                        out.putIfAbsent("audioMode", AudioMode.TTS_TEXT.wireName)
                    }
                }

                // Pattern C: Manglish "<contact> nu/kku <body> (ennu) voice message ayakku (whatsapp il)"
                if (!out.containsKey("text")) {
                    val manglishVoice = Regex(
                        """^(.+?)\s+(?:nu|kku|ku)\s+["']?(.+?)["']?(?:\s+ennu)?\s+(?:voice\s+message|voice\s+note|audio\s+message)\s+(?:ayakkuka|ayakku|ayacku|aykku|send)(?:\s+(?:in|on|via)?\s*(whatsapp|telegram|sms)(?:\s+il)?)?$""",
                        RegexOption.IGNORE_CASE
                    ).matchEntire(cleanSentence)
                    if (manglishVoice != null) {
                        val contact = manglishVoice.groupValues[1].trim()
                        val body = manglishVoice.groupValues[2].trim()
                        if (contact.isNotBlank()) out["contact"] = contact
                        if (body.isNotBlank() && !isGenericVoicePlaceholder(body)) out["text"] = body
                        manglishVoice.groupValues[3].trim().takeIf { it.isNotBlank() }?.let {
                            out["app"] = normalizeParsedApp(it)
                        }
                        out.putIfAbsent("audioMode", AudioMode.TTS_TEXT.wireName)
                    }
                }

                // Pattern D: Malayalam "<contact>ിന്/ന്/നു <body> വോയ്സ് മെസ്സേജ് (വാട്ട്‌സ്ആപ്പിൽ) അയയ്ക്കുക"
                if (!out.containsKey("text") && text.any { it.code in 0x0D00..0x0D7F }) {
                    val mlVoice = Regex(
                        """^(.+?)(?:ിന്|ന്|നു|ക്കു|ക്ക്)\s+["']?(.+?)["']?\s+(?:വോയ്‌സ്|വോയ്സ്|വോയിസ്)\s*(?:മെസ്സേജ്|മെസേജ്|നോട്ട്|സന്ദേശം)?(?:\s+(വാട്ട്‌?സ്ആപ്പിൽ|വാട്ട്‌?സ്ആപ്പ്|ടെലിഗ്രാമിൽ|ടെലിഗ്രാം))?\s*(?:അയയ്ക്കുക|അയക്കുക|അയക്കു|അയക്കൂ|അയക്ക്)?$"""
                    ).matchEntire(cleanSentence)
                    if (mlVoice != null) {
                        val contact = mlVoice.groupValues[1].trim()
                        val body = mlVoice.groupValues[2].trim()
                        if (contact.isNotBlank()) out["contact"] = contact
                        if (body.isNotBlank()) out["text"] = body
                        val mlApp = mlVoice.groupValues[3].trim()
                        if (mlApp.contains("ടെലിഗ്രാം")) out["app"] = "Telegram"
                        else if (mlApp.isNotBlank()) out["app"] = "WhatsApp"
                        out.putIfAbsent("audioMode", AudioMode.TTS_TEXT.wireName)
                    }
                }
            }

            // Spoken/written content extraction ("saying ...", "that says ...", "that ...")
            if (!out.containsKey("text")) {
                val sayRegex = Regex(
                    """\b(?:saying|that says|say|with text|with message|msg|text|that)\s+["']?(.+?)["']?$""",
                    RegexOption.IGNORE_CASE
                )
                val sayMatch = sayRegex.find(text)
                if (sayMatch != null) {
                    val body = sayMatch.groupValues[1].trim().trimEnd('.', '!')
                        .replace(Regex("""\s+(?:on|in|via)\s+(?:whatsapp|telegram|sms)$""", RegexOption.IGNORE_CASE), "")
                        .replace(Regex("""\s+as\s+(?:a\s+|an\s+)?(?:voice\s+message|voice\s+note|audio\s+message)$""", RegexOption.IGNORE_CASE), "")
                        .trim()
                    if (body.isNotBlank() && !isGenericVoicePlaceholder(body) &&
                        body.lowercase(Locale.US) !in setOf("it now", "hi on whatsapp")
                    ) {
                        out["text"] = body
                        if (intent == FrameIntent.SEND_VOICE_MESSAGE && !out.containsKey("audioMode")) {
                            out["audioMode"] = AudioMode.TTS_TEXT.wireName
                        }
                    }
                }
            }

            // Contact extraction ("to <name>")
            if (!out.containsKey("contact")) {
                val toRegex = Regex(
                    """\b(?:to|call|dial|phone|message|text|whatsapp)\s+([A-Za-z0-9+\u0D00-\u0D7F][A-Za-z0-9+\s._\-\u0D00-\u0D7F]{0,36}?)(?=\s+(?:on|in|via|using|saying|that|with|about|as|hi|hello|hey|voice|message|video|audio)\b|$)""",
                    RegexOption.IGNORE_CASE
                )
                val skipWords = setOf(
                    "a", "an", "the", "me", "my", "on", "in", "to", "whatsapp", "telegram", "sms",
                    "voice", "message", "note", "audio", "video", "call", "text", "send", "file"
                )
                for (m in toRegex.findAll(text)) {
                    val candidate = m.groupValues[1]
                        .replace(Regex("""^(?:to|on|in|via)\s+""", RegexOption.IGNORE_CASE), "")
                        .trim()
                        .trimEnd(',', '.', '!', '?')
                    val words = candidate.split(Regex("\\s+")).filter { it.isNotBlank() }
                    if (words.isNotEmpty() && words.first().lowercase(Locale.US) !in skipWords &&
                        candidate.lowercase(Locale.US) !in skipWords
                    ) {
                        out["contact"] = candidate
                        break
                    }
                }

                // Fallback contact pattern for "send message on whatsapp to hamraz"
                if (!out.containsKey("contact")) {
                    val simpleTo = Regex("""\bto\s+([A-Za-z\u0D00-\u0D7F][A-Za-z0-9\s._\u0D00-\u0D7F]{0,28})""", RegexOption.IGNORE_CASE).find(text)
                    if (simpleTo != null) {
                        val cleaned = simpleTo.groupValues[1]
                            .replace(Regex("""\b(?:saying|on|in|via|using|that|with|as)\b.*$""", RegexOption.IGNORE_CASE), "")
                            .trim()
                            .trimEnd(',', '.', '!')
                        if (cleaned.isNotBlank() && cleaned.lowercase(Locale.US) !in skipWords) {
                            out["contact"] = cleaned
                        }
                    }
                }
            }

            // Time extraction for alarms
            if (intent == FrameIntent.SET_ALARM) {
                val timeMatch = Regex("""(\d{1,2}(?::\d{2})?\s*(?:am|pm)?)""", RegexOption.IGNORE_CASE).find(text)
                if (timeMatch != null) {
                    out["time"] = timeMatch.groupValues[1].trim()
                }
            }

            // Duration extraction for timers
            if (intent == FrameIntent.SET_TIMER) {
                parseDurationSeconds(text)?.let { out["seconds"] = it.toString() }
            }

            // Capitalize simple single-word contact nicely when from lowercase input
            out["contact"]?.let { c ->
                if (c.all { it.isLowerCase() || it.isWhitespace() }) {
                    out["contact"] = c.split(" ").joinToString(" ") { w ->
                        w.replaceFirstChar { ch -> ch.titlecase(Locale.US) }
                    }
                }
            }

            return out
        }

        private fun isGenericVoicePlaceholder(raw: String): Boolean {
            val l = raw.trim().lowercase(Locale.US)
            return l in setOf("a", "an", "voice", "voice message", "a voice message", "voice note", "a voice note", "audio message", "an audio message", "message", "a message")
        }

        private fun normalizeParsedApp(raw: String): String = when (raw.trim().lowercase(Locale.US)) {
            "sms", "messages" -> "SMS"
            "telegram", "telgram", "tg" -> "Telegram"
            "gmail" -> "Gmail"
            "email", "e-mail", "mail", "outlook" -> "Email"
            "whatsapp", "watsap", "whastapp", "wa" -> "WhatsApp"
            else -> raw.trim().ifBlank { "WhatsApp" }
        }

        fun extractAppFromText(raw: String): String? {
            val lower = raw.lowercase(Locale.US)
            return when {
                MessageChannelPolicy.containsEmail(raw) -> if (lower.contains("gmail")) "Gmail" else "Email"
                Regex("""\bgmail\b""").containsMatchIn(lower) -> "Gmail"
                Regex("""\b(?:e-?mail|mail)\b""").containsMatchIn(lower) -> "Email"
                Regex("""\b(?:whatsapp|whats\s+app)\b""").containsMatchIn(lower) ||
                    Regex("""\bwa\b""").containsMatchIn(lower) ||
                    raw.contains("വാട്ട്") -> "WhatsApp"
                Regex("""\b(?:telegram|telgram)\b""").containsMatchIn(lower) ||
                    raw.contains("ടെലിഗ്രാം") -> "Telegram"
                Regex("""\b(?:sms|messages\s+app)\b""").containsMatchIn(lower) -> "SMS"
                Regex("""\binstagram\b""").containsMatchIn(lower) -> "Instagram"
                Regex("""\byoutube\b""").containsMatchIn(lower) -> "YouTube"
                Regex("""\bchrome\b""").containsMatchIn(lower) -> "Chrome"
                Regex("""\bspotify\b""").containsMatchIn(lower) -> "Spotify"
                Regex("""\bgoogle\s+maps\b|\bmaps\b""").containsMatchIn(lower) -> "Maps"
                Regex("""\bsettings\b""").containsMatchIn(lower) -> "Settings"
                Regex("""\bcamera\b""").containsMatchIn(lower) -> "Camera"
                Regex("""\bgoogle\s+drive\b|\bdrive\b""").containsMatchIn(lower) -> "Drive"
                else -> null
            }
        }

        fun parseDurationSeconds(raw: String): Int? {
            val lower = raw.lowercase(Locale.US)
            val m = Regex("""(\d+)\s*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\b""").find(lower) ?: return null
            val n = m.groupValues[1].toIntOrNull() ?: return null
            return when {
                m.groupValues[2].startsWith("h") -> n * 3600
                m.groupValues[2].startsWith("m") -> n * 60
                else -> n
            }
        }
    }
}
