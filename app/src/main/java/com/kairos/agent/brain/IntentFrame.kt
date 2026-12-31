package com.kairos.agent.brain

import com.kairos.agent.core.AgentConfig
import org.json.JSONObject
import java.util.UUID

/**
 * Typed Phase 5d intent frames decided strictly by code.
 * The LLM only extracts {intent, slots, confidence}; code owns validation,
 * missing-slot checks, state transitions, and EN/ML question templates.
 */
enum class FrameIntent(
    val toolName: String,
    val labelEn: String,
    val labelMl: String,
    val requiredSlots: List<String>,
    val allSlots: List<String>
) {
    SEND_VOICE_MESSAGE(
        toolName = "send_voice_message",
        labelEn = "Send voice message",
        labelMl = "വോയ്സ് സന്ദേശം അയയ്ക്കുക",
        requiredSlots = listOf("app", "contact", "audioMode"),
        allSlots = listOf("app", "contact", "audioMode", "text", "fileUri")
    ),
    SEND_MESSAGE(
        toolName = "send_message",
        labelEn = "Send message",
        labelMl = "സന്ദേശം അയയ്ക്കുക",
        requiredSlots = listOf("app", "contact", "text"),
        allSlots = listOf("app", "contact", "text")
    ),
    CALL(
        toolName = "call",
        labelEn = "Call",
        labelMl = "വിളിക്കുക",
        requiredSlots = listOf("contact"),
        allSlots = listOf("contact", "app", "video")
    ),
    SET_ALARM(
        toolName = "set_alarm",
        labelEn = "Set alarm",
        labelMl = "അലാറം വയ്ക്കുക",
        requiredSlots = listOf("time"),
        allSlots = listOf("time", "label")
    ),
    SET_TIMER(
        toolName = "set_timer",
        labelEn = "Set timer",
        labelMl = "ടൈമർ വയ്ക്കുക",
        requiredSlots = listOf("seconds"),
        allSlots = listOf("seconds", "label")
    ),
    DRAFT_MESSAGE(
        toolName = "draft_message",
        labelEn = "Draft message",
        labelMl = "സന്ദേശം ഡ്രാഫ്റ്റ് ചെയ്യുക",
        requiredSlots = listOf("text"),
        allSlots = listOf("app", "contact", "text")
    ),
    CREATE_EVENT(
        toolName = "add_calendar_event",
        labelEn = "Create calendar event",
        labelMl = "കലണ്ടർ ഇവന്റ് ചേർക്കുക",
        requiredSlots = listOf("title"),
        allSlots = listOf("title", "date", "time", "allDay", "description", "location")
    ),
    OPEN_APP(
        toolName = "open_app",
        labelEn = "Open app",
        labelMl = "ആപ്പ് തുറക്കുക",
        requiredSlots = listOf("app"),
        allSlots = listOf("app")
    ),
    FORWARD_MESSAGE(
        toolName = "forward_message",
        labelEn = "Forward message",
        labelMl = "സന്ദേശം ഫോർവേഡ് ചെയ്യുക",
        requiredSlots = listOf("contact"),
        allSlots = listOf("app", "selectionCriteria", "contact")
    ),
    WEB_SEARCH(
        toolName = "web_search",
        labelEn = "Search web",
        labelMl = "വെബിൽ തിരയുക",
        requiredSlots = listOf("query"),
        allSlots = listOf("query", "app")
    ),
    PLAY_MEDIA(
        toolName = "play_media_search",
        labelEn = "Play media",
        labelMl = "മീഡിയ പ്ലേ ചെയ്യുക",
        requiredSlots = listOf("query"),
        allSlots = listOf("query", "app")
    ),
    SHARE_ITEM(
        toolName = "share_item",
        labelEn = "Share",
        labelMl = "ഷെയർ ചെയ്യുക",
        requiredSlots = listOf("app"),
        allSlots = listOf("app", "text")
    ),
    CHAT(
        toolName = "chat",
        labelEn = "Chat",
        labelMl = "ചാറ്റ്",
        requiredSlots = emptyList(),
        allSlots = listOf("query")
    );

    companion object {
        fun fromWireName(raw: String): FrameIntent? {
            val clean = raw.trim().lowercase()
            return when (clean) {
                "send_voice_message", "voice_message", "voice_note", "send_voice_note", "audio_message" -> SEND_VOICE_MESSAGE
                "draft_message", "draft_whatsapp", "draft_sms", "compose_message", "draft" -> DRAFT_MESSAGE
                "send_message", "send_whatsapp", "send_sms", "message", "text_message" -> SEND_MESSAGE
                "call", "call_contact", "video_call", "voice_call", "phone_call" -> CALL
                "create_event", "add_event", "add_calendar_event", "calendar_event", "event", "schedule_event" -> CREATE_EVENT
                "set_alarm", "alarm" -> SET_ALARM
                "set_timer", "timer" -> SET_TIMER
                "open_app", "launch_app", "open" -> OPEN_APP
                "forward_message", "forward" -> FORWARD_MESSAGE
                "web_search", "search" -> WEB_SEARCH
                "play_media", "play_media_search", "play" -> PLAY_MEDIA
                "share_item", "share", "share_text", "share_via_sheet" -> SHARE_ITEM
                "chat", "general", "none" -> CHAT
                else -> entries.firstOrNull { it.name.equals(clean, ignoreCase = true) || it.toolName == clean }
            }
        }
    }
}

enum class SlotSource(val tag: String) {
    USER_TEXT("user_text"),
    ANSWER("answer"),
    MEMORY_DEFAULT("memory_default"),
    CONTACT_LOOKUP("contact_lookup"),
    BEST_GUESS("best_guess")
}

data class SlotValue(
    val value: String,
    val source: SlotSource
)

enum class AudioMode(val wireName: String) {
    TTS_TEXT("tts_text"),
    RECORD_NOW("record_now"),
    FILE("file");

    companion object {
        fun fromString(raw: String?): AudioMode? {
            if (raw.isNullOrBlank()) return null
            val lower = raw.trim().lowercase()
            return when {
                lower == "tts_text" || lower == "tts" || "type" in lower || "text" in lower -> TTS_TEXT
                lower == "record_now" || lower == "record" || "say it" in lower || "speak" in lower -> RECORD_NOW
                lower == "file" || "audio file" in lower || "pick" in lower -> FILE
                else -> null
            }
        }
    }
}

enum class PendingState {
    COLLECTING,
    READY,
    EXECUTING,
    VERIFYING,
    DONE,
    FAILED,
    CANCELLED
}

data class ContactCandidate(
    val displayName: String,
    val phoneNumber: String
)

data class FrameQuestion(
    val id: String,
    val slotKey: String,
    val promptEn: String,
    val promptMl: String,
    val options: List<String> = emptyList()
) {
    fun promptFor(language: String): String = if (language == "ml") promptMl else promptEn
}

data class IntentFrameResult(
    val intent: FrameIntent,
    val slots: Map<String, String>,
    val confidence: Float
) {
    companion object {
        fun fromJson(raw: String): IntentFrameResult? = runCatching {
            val cleaned = cleanModelText(raw)
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            val obj = JSONObject(cleaned.substring(start, end + 1))
            val intentRaw = obj.optString("intent").ifBlank { obj.optString("action") }
            val intent = FrameIntent.fromWireName(intentRaw) ?: return null
            val confidence = obj.optDouble("confidence", 0.75).toFloat().coerceIn(0f, 1f)
            val slotsObj = obj.optJSONObject("slots") ?: obj.optJSONObject("args") ?: JSONObject()
            val slots = mutableMapOf<String, String>()
            val keys = slotsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = slotsObj.opt(k)?.toString()?.trim().orEmpty()
                if (v.isNotBlank() && v != "null") {
                    slots[normalizeSlotKey(k)] = v
                }
            }
            IntentFrameResult(intent = intent, slots = slots, confidence = confidence)
        }.getOrNull()

        private fun normalizeSlotKey(raw: String): String = when (raw.trim().lowercase()) {
            "recipient", "person", "to", "name", "phone", "targetchatname", "target_chat" -> "contact"
            "message", "body", "content", "say" -> "text"
            "audio_mode", "audiomode", "mode" -> "audioMode"
            "file", "file_uri", "fileuri", "uri", "audio_uri" -> "fileUri"
            "app_name", "appname", "platform", "service" -> "app"
            "search", "term" -> "query"
            "duration", "duration_sec" -> "seconds"
            else -> raw.trim()
        }
    }
}

data class PendingTask(
    val id: String = UUID.randomUUID().toString(),
    val intent: FrameIntent,
    val state: PendingState = PendingState.COLLECTING,
    val originalText: String,
    val language: String = "en",
    val slots: Map<String, SlotValue> = emptyMap(),
    val askedQuestionIds: List<String> = emptyList(),
    val askedSlotCounts: Map<String, Int> = emptyMap(),
    val questionCount: Int = 0,
    val pendingQuestion: FrameQuestion? = null,
    val assumptionNote: String? = null,
    val contactCandidates: List<ContactCandidate> = emptyList(),
    val appCandidates: List<String> = emptyList(),
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun slot(key: String): String? = slots[key]?.value?.takeIf { it.isNotBlank() }

    fun hasSlot(key: String): Boolean = !slot(key).isNullOrBlank()

    /** Compact summary shown on Home PendingTask card: "Send voice message | WhatsApp | Hamraz | 'hi'" */
    fun summaryLine(): String {
        val parts = mutableListOf(intent.labelEn)
        slot("app")?.let { parts.add(it) }
        slot("contact")?.let { parts.add(it) }
        slot("audioMode")?.let { mode ->
            when (AudioMode.fromString(mode)) {
                AudioMode.RECORD_NOW -> parts.add("Record now")
                AudioMode.FILE -> parts.add("Audio file")
                AudioMode.TTS_TEXT -> Unit
                null -> Unit
            }
        }
        slot("title")?.let { parts.add("'$it'") }
        slot("date")?.let { parts.add(it) }
        slot("text")?.let { parts.add("'$it'") }
        slot("query")?.let { parts.add("'$it'") }
        slot("time")?.let { parts.add(it) }
        slot("seconds")?.let { parts.add("${it}s") }
        slot("label")?.let { parts.add(it) }
        return parts.joinToString(" | ")
    }

    fun frameTraceSummary(): String = "${intent.toolName} [${state.name}]"

    fun slotsTraceSummary(): String {
        if (slots.isEmpty()) return "(none)"
        return slots.entries.joinToString(", ") { (k, v) -> "$k=${v.value} (${v.source.tag})" }
    }

    /** Only entities explicitly named in this frame may cross the memory firewall. */
    fun entitiesForMemory(): List<String> = buildList {
        slot("app")?.let { add(it) }
        slot("contact")?.let { add(it) }
        slot("query")?.let { add(it) }
        slot("selectionCriteria")?.let { add(it) }
    }.map { it.trim() }.filter { it.length >= 2 }.distinct()

    fun isActive(): Boolean = state == PendingState.COLLECTING || state == PendingState.READY

    fun toTaskSpec(): TaskSpec {
        val app = slot("app")
        val contact = slot("contact")
        val text = slot("text")
        val query = slot("query")
        val subgoals = when (intent) {
            FrameIntent.SEND_VOICE_MESSAGE -> listOf(
                Subgoal(
                    id = "SG1",
                    description = "Send voice message on ${app ?: "WhatsApp"} to ${contact ?: "contact"}",
                    successCriterion = "Audio message bubble visible in chat",
                    kind = SubgoalKind.SEND_MESSAGE,
                    targetKeyword = contact.orEmpty()
                )
            )
            FrameIntent.SEND_MESSAGE -> listOf(
                Subgoal(
                    id = "SG1",
                    description = "Send message on ${app ?: "WhatsApp"} to ${contact ?: "contact"}${text?.let { ": \"$it\"" }.orEmpty()}",
                    successCriterion = "Message sent and outgoing bubble visible",
                    kind = SubgoalKind.SEND_MESSAGE,
                    targetKeyword = contact.orEmpty()
                )
            )
            FrameIntent.CALL -> listOf(
                Subgoal(
                    id = "SG1",
                    description = "${if (slot("video") == "true") "Video call" else "Call"} ${contact ?: "contact"}${app?.let { " on $it" }.orEmpty()}",
                    successCriterion = "Dialer or call screen open",
                    kind = SubgoalKind.OPEN_APP,
                    targetKeyword = contact.orEmpty()
                )
            )
            FrameIntent.DRAFT_MESSAGE -> listOf(
                Subgoal(
                    id = "SG1",
                    description = "Draft message on ${app ?: "WhatsApp"} for ${contact ?: "yourself"}${text?.let { ": \"$it\"" }.orEmpty()} (do NOT send)",
                    successCriterion = "Composer open with text pre-filled and unsent",
                    kind = SubgoalKind.GENERAL,
                    targetKeyword = contact.orEmpty()
                )
            )
            FrameIntent.CREATE_EVENT -> listOf(
                Subgoal(
                    id = "SG1",
                    description = "Create calendar event \"${slot("title") ?: "event"}\"${slot("date")?.let { " on $it" }.orEmpty()}",
                    successCriterion = "Calendar event form opened with title and date filled",
                    kind = SubgoalKind.GENERAL,
                    targetKeyword = slot("title").orEmpty()
                )
            )
            FrameIntent.OPEN_APP -> listOf(
                Subgoal(
                    id = "SG1",
                    description = "Open ${app ?: "app"}",
                    successCriterion = "${app ?: "Target app"} is in foreground",
                    kind = SubgoalKind.OPEN_APP,
                    targetKeyword = app.orEmpty()
                )
            )
            FrameIntent.FORWARD_MESSAGE -> listOf(
                Subgoal(
                    id = "SG1",
                    description = "Forward message to ${contact ?: "chat"}",
                    successCriterion = "Message forwarded and visible in target chat",
                    kind = SubgoalKind.FORWARD_MESSAGE,
                    targetKeyword = contact.orEmpty()
                )
            )
            FrameIntent.SET_ALARM -> listOf(
                Subgoal(
                    id = "SG1",
                    description = "Set alarm for ${slot("time") ?: "requested time"}",
                    successCriterion = "Alarm confirmed",
                    kind = SubgoalKind.GENERAL
                )
            )
            FrameIntent.SET_TIMER -> listOf(
                Subgoal(
                    id = "SG1",
                    description = "Set timer for ${slot("seconds") ?: "60"}s",
                    successCriterion = "Timer started",
                    kind = SubgoalKind.GENERAL
                )
            )
            FrameIntent.WEB_SEARCH -> listOf(
                Subgoal(
                    id = "SG1",
                    description = "Search web for ${query ?: originalText}",
                    successCriterion = "Search results visible",
                    kind = SubgoalKind.SEARCH,
                    targetKeyword = query.orEmpty()
                )
            )
            FrameIntent.PLAY_MEDIA -> listOf(
                Subgoal(
                    id = "SG1",
                    description = "Play ${query ?: originalText}",
                    successCriterion = "Media search or playback open",
                    kind = SubgoalKind.SEARCH,
                    targetKeyword = query.orEmpty()
                )
            )
            FrameIntent.SHARE_ITEM -> listOf(
                Subgoal(
                    id = "SG1",
                    description = "Share to ${app ?: "target app"}",
                    successCriterion = "Share sheet or target app open",
                    kind = SubgoalKind.SHARE,
                    targetKeyword = app.orEmpty()
                )
            )
            FrameIntent.CHAT -> listOf(
                Subgoal(
                    id = "SG1",
                    description = "Answer: ${originalText.take(60)}",
                    successCriterion = "Concise reply delivered",
                    kind = SubgoalKind.GENERAL
                )
            )
        }
        return TaskSpec(
            goal = summaryLine(),
            originalInstruction = originalText,
            normalizedInstruction = GoalEngine.normalizeInstruction(originalText),
            subgoals = subgoals,
            maxSteps = AgentConfig.MAX_AGENT_STEPS,
            maxSeconds = AgentConfig.MAX_TASK_SECONDS
        )
    }

    fun isDirectExecutable(): Boolean {
        if (FastCommandRouter.isMultiStepOrCompound(originalText)) return false
        return when (intent) {
            FrameIntent.SEND_VOICE_MESSAGE,
            FrameIntent.SEND_MESSAGE,
            FrameIntent.DRAFT_MESSAGE,
            FrameIntent.CREATE_EVENT,
            FrameIntent.OPEN_APP,
            FrameIntent.SET_ALARM,
            FrameIntent.SET_TIMER,
            FrameIntent.WEB_SEARCH,
            FrameIntent.PLAY_MEDIA -> true
            // Calls still ask for confirmation.
            FrameIntent.CALL -> false
            else -> false
        }
    }
}

/**
 * Code-owned EN and Malayalam question templates.
 * Question wording NEVER comes from the LLM, so it cannot drift or re-ask filled slots.
 */
object QuestionTemplates {
    const val OPT_SAY_NOW = "Say it now"
    const val OPT_TYPE_TEXT = "Type the text"
    const val OPT_PICK_FILE = "Pick audio file"
    const val OPT_CANCEL = "Cancel"

    fun forMissingSlot(
        intent: FrameIntent,
        slotKey: String,
        contactCandidates: List<ContactCandidate> = emptyList(),
        appCandidates: List<String> = emptyList()
    ): FrameQuestion = when (slotKey) {
        "audioMode" -> FrameQuestion(
            id = "q_${intent.toolName}_audioMode",
            slotKey = "audioMode",
            promptEn = "How should I send the voice message?",
            promptMl = "വോയ്സ് സന്ദേശം എങ്ങനെ അയയ്ക്കണം?",
            options = listOf(OPT_SAY_NOW, OPT_TYPE_TEXT, OPT_CANCEL)
        )
        "text" -> if (intent == FrameIntent.SEND_VOICE_MESSAGE) {
            FrameQuestion(
                id = "q_send_voice_message_text",
                slotKey = "text",
                promptEn = "What should the voice message say?",
                promptMl = "വോയ്സ് സന്ദേശത്തിൽ എന്താണ് പറയേണ്ടത്?",
                options = listOf(OPT_SAY_NOW, OPT_PICK_FILE, OPT_CANCEL)
            )
        } else {
            FrameQuestion(
                id = "q_${intent.toolName}_text",
                slotKey = "text",
                promptEn = "What message should I send?",
                promptMl = "എന്ത് സന്ദേശമാണ് അയയ്ക്കേണ്ടത്?",
                options = listOf(OPT_CANCEL)
            )
        }
        "contact" -> if (contactCandidates.size > 1) {
            val names = contactCandidates.take(4).map { it.displayName }
            FrameQuestion(
                id = "q_${intent.toolName}_contact_pick",
                slotKey = "contact",
                promptEn = "Multiple contacts match. Which one?",
                promptMl = "ഒന്നിലധികം കോൺടാക്റ്റുകൾ പൊരുത്തപ്പെടുന്നു. ഏതാണ് വേണ്ടത്?",
                options = names
            )
        } else {
            FrameQuestion(
                id = "q_${intent.toolName}_contact",
                slotKey = "contact",
                promptEn = "Who should I send this to?",
                promptMl = "ആർക്കാണ് അയയ്ക്കേണ്ടത്?",
                options = listOf(OPT_CANCEL)
            )
        }
        "app" -> {
            val opts = when {
                appCandidates.isNotEmpty() -> appCandidates.take(4)
                intent == FrameIntent.SEND_VOICE_MESSAGE -> listOf("WhatsApp", "Telegram", OPT_CANCEL)
                intent == FrameIntent.SEND_MESSAGE -> listOf("WhatsApp", "SMS", "Telegram", OPT_CANCEL)
                else -> listOf("WhatsApp", "Chrome", "Telegram", OPT_CANCEL)
            }
            FrameQuestion(
                id = "q_${intent.toolName}_app",
                slotKey = "app",
                promptEn = "Which app should I use?",
                promptMl = "ഏത് ആപ്പ് ഉപയോഗിക്കണം?",
                options = opts
            )
        }
        "time" -> FrameQuestion(
            id = "q_set_alarm_time",
            slotKey = "time",
            promptEn = "What time should I set the alarm for?",
            promptMl = "അലാറം എത്ര മണിക്കാണ് വയ്ക്കേണ്ടത്?",
            options = listOf("6:00 AM", "7:00 AM", "8:00 AM", OPT_CANCEL)
        )
        "seconds" -> FrameQuestion(
            id = "q_set_timer_seconds",
            slotKey = "seconds",
            promptEn = "How long should the timer run?",
            promptMl = "ടൈമർ എത്ര നേരത്തേക്ക് വയ്ക്കണം?",
            options = listOf("1 min", "5 min", "10 min", OPT_CANCEL)
        )
        "query" -> FrameQuestion(
            id = "q_${intent.toolName}_query",
            slotKey = "query",
            promptEn = "What should I search for?",
            promptMl = "എന്താണ് തിരയേണ്ടത്?",
            options = listOf(OPT_CANCEL)
        )
        "fileUri" -> FrameQuestion(
            id = "q_send_voice_message_fileUri",
            slotKey = "fileUri",
            promptEn = "Pick an audio file to send.",
            promptMl = "അയയ്ക്കാൻ ഒരു ഓഡിയോ ഫയൽ തിരഞ്ഞെടുക്കുക.",
            options = listOf(OPT_PICK_FILE, OPT_CANCEL)
        )
        else -> FrameQuestion(
            id = "q_${intent.toolName}_$slotKey",
            slotKey = slotKey,
            promptEn = "Please provide $slotKey.",
            promptMl = "ദയവായി $slotKey നൽകുക.",
            options = listOf(OPT_CANCEL)
        )
    }

    fun nothingPending(language: String): String =
        if (language == "ml") "തീർച്ചപ്പെടുത്താൻ ടാസ്ക്കുകളൊന്നുമില്ല."
        else "Nothing is pending."

    fun cancelled(language: String): String =
        if (language == "ml") "റദ്ദാക്കി."
        else "Cancelled."

    fun assumptionLine(task: PendingTask): String {
        val app = task.slot("app") ?: "WhatsApp"
        val contact = task.slot("contact") ?: "the contact"
        val isMl = task.language == "ml"
        return if (isMl) {
            when (task.intent) {
                FrameIntent.SEND_VOICE_MESSAGE -> "$app വഴി $contact-ന് വോയ്സ് സന്ദേശം അയയ്ക്കുന്നു, നിർത്താൻ stop പറയുക"
                FrameIntent.SEND_MESSAGE -> "$app വഴി $contact-ന് സന്ദേശം അയയ്ക്കുന്നു, നിർത്താൻ stop പറയുക"
                else -> "${task.summaryLine()}, നിർത്താൻ stop പറയുക"
            }
        } else {
            when (task.intent) {
                FrameIntent.SEND_VOICE_MESSAGE -> "Sending to $contact on $app, say stop to cancel"
                FrameIntent.SEND_MESSAGE -> "Sending to $contact on $app, say stop to cancel"
                else -> "Running ${task.summaryLine()}, say stop to cancel"
            }
        }
    }
}
