package com.kairos.agent.brain

import android.content.Context
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.KairosScreenshotResult
import com.kairos.agent.device.SetOfMarks
import com.kairos.agent.memory.MemoryRepository
import com.kairos.agent.voice.RateLimitManager
import com.kairos.agent.voice.TtsChain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Goal-Driven Phase 5c Multi-App Agent Brain (for Voice & Chat commands):
 * - Builds a TaskSpec before acting (normalizes typos, splits compound instructions).
 * - Uses Lite model for pure chat; Planner model (gemini-3.5-flash) for screen steps.
 * - Enforces SideEffectGuard (never touches volume/mute/DND unless requested).
 * - Enforces anti-repeat ledger, selection rule (pick ONE option), [SGx] thought grounding,
 *   goal-check-before-action, stall recovery (45s/2-step/6-step), and hard 15/40 budget.
 * - Emits CompletionReport with tappable ask_user choices, Undo changes, and Save as Skill.
 */
class AgentBrain(
    private val memoryRepository: MemoryRepository,
    private val toolRegistry: ToolRegistry,
    rateLimitManager: RateLimitManager,
    val providerChain: ProviderChain = ProviderChain(rateLimitManager),
    private val context: Context? = null,
    private val verifier: Verifier? = null,
    private val genericSkills: GenericSkills? = null,
    private val traceStore: TaskTraceStore? = null,
    private val voiceMessageSender: VoiceMessageSender? = null,
    private val pauseListener: () -> Unit = {},
    private val resumeListener: () -> Unit = {}
) {
    @Volatile
    var securityGateManager: SecurityGateManager? = null

    @Volatile
    var weatherClient: OpenMeteoWeatherClient = OpenMeteoWeatherClient()

    @Volatile
    var teachReplayer: com.kairos.agent.teach.TeachReplayer? = null

    @Volatile
    var agentDb: com.kairos.agent.memory.AgentDb? = context?.let {
        runCatching { com.kairos.agent.memory.AgentDb.getInstance(it) }.getOrNull()
    }

    @Volatile
    var wikiStore: com.kairos.agent.memory.KairosWikiStore? = context?.let {
        runCatching { com.kairos.agent.memory.KairosWikiStore.getInstance(it) }.getOrNull()
    }

    @Volatile
    var conversationContext: com.kairos.agent.core.ConversationContextManager? = null

    fun dryRunRoute(query: String): List<RouteCandidate> =
        TechniqueRouter.dryRunRoute(query, wikiStore, agentDb)

    @Volatile
    private var activeStep: Int = 0

    @Volatile
    private var activeSubgoalId: String = "SG1"

    @Volatile
    private var taskActive: Boolean = false

    fun getStopSummary(): String? = if (taskActive || activeStep > 0) {
        "Stopped at step $activeStep, subgoal $activeSubgoalId."
    } else null

    suspend fun executePendingTask(
        task: PendingTask,
        settings: KairosSettings,
        assumptionPrefix: String? = null,
        onProgress: (String) -> Unit = {}
    ): FastPathResult {
        val lang = task.language
        val startMs = System.currentTimeMillis()
        val traceSteps = mutableListOf<TraceStep>()

        val taskTech = TechniqueRouter.select(task.originalText, wikiStore, agentDb, isExplicitToolAction = true)

        fun finishWithTrace(tag: String, reply: String, ok: Boolean, model: String = "deterministic"): FastPathResult {
            val fullReply = if (!assumptionPrefix.isNullOrBlank()) "$assumptionPrefix. $reply" else reply
            val spoken = TtsChain.trimToWordLimit(fullReply, AgentConfig.MAX_SPOKEN_WORDS)
            val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            traceStore?.addTrace(
                TaskTraceRecord(
                    goal = task.summaryLine(),
                    startedAtMs = startMs,
                    durationMs = latencyMs,
                    status = if (ok) "PASSED" else "FAILED",
                    modelSummary = model,
                    frameSummary = task.frameTraceSummary(),
                    slotsSummary = task.slotsTraceSummary(),
                    steps = traceSteps
                )
            )
            agentDb?.recordRunAsync(
                userQuery = task.originalText,
                selectedTool = tag,
                technique = taskTech.technique.label,
                status = if (ok) "ok" else "err",
                latencyMs = latencyMs,
                detail = reply
            )
            return FastPathResult(tag, fullReply, spoken, lang, techniqueTag = taskTech.technique.label)
        }

        // 1. Dedicated 3-mode voice message tool
        if (task.intent == FrameIntent.SEND_VOICE_MESSAGE) {
            activeStep = 0
            activeSubgoalId = "SG1"
            val sender = voiceMessageSender
                ?: return finishWithTrace("send_voice_message.failed", "Voice message sender is not initialized.", false)
            val res = sender.send(
                task = task,
                settings = settings,
                pauseListener = pauseListener,
                resumeListener = resumeListener,
                onProgress = onProgress,
                commandId = task.id
            )
            val tag = "send_voice_message.${res.statusLabel}"
            val verifyState = when {
                res.verifiedBubble -> VerifyState.VERIFIED
                res.statusLabel == "unconfirmed" -> VerifyState.UNVERIFIED
                else -> VerifyState.FAILED
            }
            traceSteps.add(
                TraceStep(
                    stepNumber = 1,
                    thought = "[SG1] send_voice_message (${task.slot("audioMode") ?: "auto"}) status=${res.statusLabel}",
                    actionJson = "{\"action\":\"send_voice_message\",\"args\":{\"commandId\":\"${task.id}\",\"app\":\"${task.slot("app")}\",\"contact\":\"${task.slot("contact")}\",\"audioMode\":\"${task.slot("audioMode")}\",\"sourceId\":\"${res.payloadReceipt?.sourceId.orEmpty()}\"}}",
                    actionSignature = "send_voice_message:${task.slot("app")}:${task.slot("contact")}",
                    toolOk = res.ok,
                    toolDetail = res.detail,
                    verifyState = verifyState,
                    verifyNote = if (res.verifiedBubble) "Audio bubble detected" else "No audio bubble confirmed (${res.statusLabel})",
                    treeExcerpt = "",
                    latencyMs = System.currentTimeMillis() - startMs,
                    modelUsed = "deterministic"
                )
            )
            return finishWithTrace(tag, res.detail, res.verifiedBubble)
        }

        // 1b. Direct fast execution for SEND_MESSAGE (WhatsApp, SMS, Email) with strict email channel lock.
        // Email addresses NEVER run contact lookup and NEVER switch to WhatsApp/SMS.
        if (task.intent == FrameIntent.SEND_MESSAGE) {
            val rawRecipient = task.slot("email")
                ?: MessageChannelPolicy.extractEmail(task.slot("contact"))
                ?: MessageChannelPolicy.extractEmail(task.originalText)
                ?: task.slot("contact").orEmpty().ifBlank { "recipient" }
            val body = task.slot("text").orEmpty()
            val subject = task.slot("subject").orEmpty()
            val resolvedTool = MessageChannelPolicy.resolveSendTool(task.slot("app"), rawRecipient, task.originalText)
            if (resolvedTool == null) {
                return finishWithTrace("frame.unsupported_channel", "Unsupported channel \"${task.slot("app")}\". Stopped (did not switch channels).", false)
            }
            val channelLabel = when (resolvedTool) {
                "send_email" -> MessageChannelPolicy.displayEmailChannel(task.slot("app"), task.originalText)
                "send_sms" -> "SMS"
                else -> "WhatsApp"
            }
            val safePhone = if (resolvedTool == "send_email") {
                null
            } else {
                rawRecipient.filter { it.isDigit() || it == '+' }.takeIf { it.length >= 6 }
            }
            val action = AgentAction(
                tool = resolvedTool,
                appName = channelLabel,
                contact = rawRecipient,
                phone = safePhone,
                text = body,
                key = subject.ifBlank { null }
            )
            onProgress("Sending via $channelLabel to $rawRecipient…")
            val res = toolRegistry.executeSuspend(action)
            val tag = if (res.ok) "frame.$resolvedTool" else "frame.$resolvedTool.failed"
            traceSteps.add(
                TraceStep(
                    stepNumber = 1,
                    thought = "[SG1] $resolvedTool",
                    actionJson = action.toJson().toString(),
                    actionSignature = "$resolvedTool:$rawRecipient",
                    toolOk = res.ok,
                    toolDetail = res.detail,
                    verifyState = if (res.ok) VerifyState.VERIFIED else VerifyState.FAILED,
                    verifyNote = res.detail,
                    treeExcerpt = "",
                    latencyMs = System.currentTimeMillis() - startMs,
                    modelUsed = "deterministic"
                )
            )
            return finishWithTrace(tag, res.detail, res.ok)
        }
        if (task.intent == FrameIntent.CALL && task.slot("confirmed") != "true") {
            val contact = task.slot("contact").orEmpty().ifBlank { task.slot("phone").orEmpty().ifBlank { "contact" } }
            val action = AgentAction("call_contact", contact = task.slot("contact"), phone = task.slot("phone"))
            securityGateManager?.requestConfirmation(RiskCategory.CALL, action, targetLabel = contact)
            val prompt = "Call $contact?"
            return FastPathResult(
                toolTag = "confirm.call",
                replyText = prompt,
                spokenText = prompt,
                language = lang,
                choices = listOf("Confirm", "Cancel"),
                route = "confirm",
                targetApp = "Phone",
                forceLocalTts = true
            )
        }

        // 2. Direct single-intent tools with zero LLM idling
        if (task.isDirectExecutable()) {
            val lowerOrig = task.originalText.lowercase()
            val action = when (task.intent) {
                FrameIntent.OPEN_APP -> AgentAction("open_app", appName = task.slot("app"))
                FrameIntent.CREATE_EVENT -> {
                    val title = task.slot("title").orEmpty().ifBlank { "Event" }
                    val dateHint = task.slot("date").orEmpty()
                    val timeHint = task.slot("time").orEmpty()
                    val desc = task.slot("description").orEmpty()
                    val loc = task.slot("location").orEmpty()
                    val ctx = context
                    if (ctx != null) {
                        val timing = com.kairos.agent.device.DeviceIntents.resolveEventTiming(
                            dateHint = dateHint,
                            timeHint = timeHint
                        )
                        // Path A: WRITE_CALENDAR granted -> insert directly via CalendarContract and read back to verify.
                        if (com.kairos.agent.device.DeviceIntents.hasWriteCalendarPermission(ctx)) {
                            val insertRes = com.kairos.agent.device.DeviceIntents.insertAndVerifyCalendarEvent(
                                context = ctx,
                                title = title,
                                startMs = timing.startMs,
                                endMs = timing.endMs,
                                allDay = timing.allDay,
                                description = desc,
                                location = loc
                            )
                            val verifyState = when {
                                insertRes.verified -> VerifyState.VERIFIED
                                insertRes.ok -> VerifyState.UNVERIFIED
                                else -> VerifyState.FAILED
                            }
                            traceSteps.add(
                                TraceStep(
                                    stepNumber = 1,
                                    thought = "[SG1] add_calendar_event (direct)",
                                    actionJson = AgentAction("add_calendar_event", key = title, text = dateHint).toJson().toString(),
                                    actionSignature = "add_calendar_event:$title:$dateHint",
                                    toolOk = insertRes.ok,
                                    toolDetail = insertRes.detail,
                                    verifyState = verifyState,
                                    verifyNote = insertRes.detail,
                                    treeExcerpt = "",
                                    latencyMs = System.currentTimeMillis() - startMs,
                                    modelUsed = "deterministic"
                                )
                            )
                            val tag = if (insertRes.ok) "frame.add_calendar_event" else "frame.add_calendar_event.failed"
                            return finishWithTrace(tag, insertRes.detail, insertRes.verified)
                        }
                        // Path B: No WRITE_CALENDAR -> open Calendar insert form, tap Save via Accessibility, verify closed & exists.
                        val ok = com.kairos.agent.device.DeviceIntents.addCalendarEvent(
                            context = ctx,
                            title = title,
                            startMs = timing.startMs,
                            endMs = timing.endMs,
                            allDay = timing.allDay,
                            description = desc,
                            location = loc
                        )
                        var verifyState = VerifyState.FAILED
                        val detail = if (!ok) {
                            "No calendar app available to create event \"$title\"."
                        } else {
                            val a11y = AgentAccessibilityService.instance
                            if (a11y != null) {
                                var tappedSave: String? = null
                                for (i in 0..8) {
                                    delay(300L)
                                    val snap = a11y.refreshTreeNow()
                                    if (snap.packageName.contains("calendar", ignoreCase = true) ||
                                        snap.nodes.any { it.text.equals("Save", ignoreCase = true) || it.contentDescription.equals("Save", ignoreCase = true) }
                                    ) {
                                        tappedSave = a11y.tapByText("Save")
                                            ?: a11y.tapByText("Save event")
                                            ?: a11y.tapByText("Done")
                                        if (tappedSave != null) break
                                    }
                                }
                                if (tappedSave != null) {
                                    delay(900L)
                                    val afterSnap = a11y.refreshTreeNow()
                                    val saveStillVisible = afterSnap.nodes.any {
                                        it.text.equals("Save", ignoreCase = true) ||
                                            it.contentDescription.equals("Save", ignoreCase = true)
                                    }
                                    val existsInDb = com.kairos.agent.device.DeviceIntents.verifyCalendarEventExists(
                                        ctx, title, timing.startMs, timing.endMs
                                    )
                                    when {
                                        !saveStillVisible && existsInDb -> {
                                            verifyState = VerifyState.VERIFIED
                                            "Saved calendar event \"$title\" (${timing.displayLabel}) and verified it exists."
                                        }
                                        !saveStillVisible -> {
                                            verifyState = VerifyState.UNVERIFIED
                                            "Tapped Save for \"$title\" and the editor closed, but could not read Calendar to confirm it exists."
                                        }
                                        else -> {
                                            verifyState = VerifyState.UNVERIFIED
                                            "Tapped Save for \"$title\", but the Calendar editor is still open — please check and tap Save."
                                        }
                                    }
                                } else {
                                    verifyState = VerifyState.UNVERIFIED
                                    "Opened Calendar event form for \"$title\" (${timing.displayLabel}) — could not find Save button; tap Save to finish."
                                }
                            } else {
                                verifyState = VerifyState.UNVERIFIED
                                "Opened Calendar event form for \"$title\" (${timing.displayLabel}) — enable Accessibility or grant Calendar write permission to auto-save."
                            }
                        }
                        traceSteps.add(
                            TraceStep(
                                stepNumber = 1,
                                thought = "[SG1] add_calendar_event",
                                actionJson = AgentAction("add_calendar_event", key = title, text = dateHint).toJson().toString(),
                                actionSignature = "add_calendar_event:$title:$dateHint",
                                toolOk = verifyState != VerifyState.FAILED,
                                toolDetail = detail,
                                verifyState = verifyState,
                                verifyNote = detail,
                                treeExcerpt = "",
                                latencyMs = System.currentTimeMillis() - startMs,
                                modelUsed = "deterministic"
                            )
                        )
                        return finishWithTrace("frame.add_calendar_event", detail, verifyState == VerifyState.VERIFIED)
                    } else {
                        val parsedTime = if (timeHint.isNotBlank()) parseAlarmHourMinute(timeHint) else null
                        AgentAction(
                            tool = "add_calendar_event",
                            key = title,
                            text = dateHint.ifBlank { null },
                            hour = parsedTime?.first,
                            minute = parsedTime?.second,
                            value = desc.ifBlank { null }
                        )
                    }
                }
                FrameIntent.DRAFT_MESSAGE -> {
                    val isSms = task.slot("app").orEmpty().contains("sms", ignoreCase = true)
                    val tool = if (isSms) "draft_sms" else "draft_whatsapp"
                    val target = task.slot("contact").orEmpty().ifBlank { "myself" }
                    AgentAction(
                        tool = tool,
                        contact = target,
                        phone = task.slot("phone"),
                        text = task.slot("text").orEmpty()
                    )
                }
                FrameIntent.SET_ALARM -> {
                    val rawTime = task.slot("time").orEmpty().trim()
                    val mentionsEvent = Regex("""\b(event|calendar|meeting|appointment)\b""").containsMatchIn(lowerOrig)
                    if (rawTime.isBlank() || (mentionsEvent && !lowerOrig.contains("alarm"))) {
                        val msg = if (mentionsEvent) {
                            "That sounds like a calendar event, not an alarm. Say \"set an event tomorrow as <title>\"."
                        } else {
                            "What time should I set the alarm for?"
                        }
                        return finishWithTrace("frame.set_alarm.blocked", msg, false)
                    }
                    val (h, m) = parseAlarmHourMinute(rawTime)
                    AgentAction("set_alarm", hour = h, minute = m, text = task.slot("label") ?: "Kairos Alarm")
                }
                FrameIntent.SET_TIMER -> {
                    val secs = task.slot("seconds")?.toIntOrNull() ?: PendingTaskManager.parseDurationSeconds(task.originalText) ?: 60
                    AgentAction("set_timer", seconds = secs, text = task.slot("label") ?: "Kairos Timer")
                }
                FrameIntent.WEB_SEARCH -> {
                    val searchQuery = (task.slot("query") ?: task.originalText).trim()
                    val serpIntent = com.kairos.agent.skills.SerpApiClient.resolveSearchIntent(task.originalText)
                        ?: com.kairos.agent.skills.SerpApiClient.resolveSearchIntent(searchQuery)
                    if (context != null && serpIntent != null) {
                        onProgress("Searching ${serpIntent.engine} for \"${serpIntent.query}\"…")
                        val res = com.kairos.agent.skills.SerpApiClient(context).search(
                            engine = serpIntent.engine,
                            query = serpIntent.query,
                            location = serpIntent.location
                        )
                        val badge = res.engineTag()
                        val statusSuffix = if (res.ok) "ok" else res.errorCode.ifBlank { "failed" }
                        com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus("$badge · $statusSuffix")
                        traceSteps.add(
                            TraceStep(
                                stepNumber = 1,
                                thought = "[SG1] frame.serpapi_search ($badge)",
                                actionJson = org.json.JSONObject()
                                    .put("action", "frame.serpapi_search")
                                    .put(
                                        "args",
                                        org.json.JSONObject()
                                            .put("engine", serpIntent.engine)
                                            .put("query", serpIntent.query)
                                            .apply { serpIntent.location?.let { put("location", it) } }
                                    )
                                    .toString(),
                                actionSignature = "$badge:${serpIntent.query}",
                                toolOk = res.ok,
                                toolDetail = res.summary,
                                verifyState = if (res.ok) VerifyState.VERIFIED else VerifyState.FAILED,
                                verifyNote = statusSuffix,
                                treeExcerpt = "",
                                latencyMs = System.currentTimeMillis() - startMs,
                                modelUsed = badge
                            )
                        )
                        val tag = if (res.ok) badge else "$badge.${res.errorCode.ifBlank { "failed" }}"
                        return finishWithTrace(tag, res.summary, res.ok, model = badge)
                    }
                    if (context != null && searchQuery.isNotBlank()) {
                        onProgress("Searching web for \"$searchQuery\"…")
                        val webSkill = com.kairos.agent.skills.WebSearchSpeakSkill(
                            context = context,
                            providerChain = providerChain
                        )
                        val webRes = webSkill.searchAndSpeak(
                            query = searchQuery,
                            settings = settings,
                            speakResult = false,
                            language = lang
                        )
                        val errSuffix = if (webRes.httpErrorSummary.isNotBlank()) {
                            " [errors: ${webRes.httpErrorSummary}]"
                        } else ""
                        val detail = "${webRes.spokenAnswer}$errSuffix"
                        val traceJson = org.json.JSONObject()
                            .put("action", "web_search")
                            .put(
                                "args",
                                org.json.JSONObject()
                                    .put("query", searchQuery)
                                    .put("engine", webRes.engineUsed)
                                    .put("httpErrors", webRes.httpErrorSummary)
                            )
                            .toString()
                        traceSteps.add(
                            TraceStep(
                                stepNumber = 1,
                                thought = "[SG1] web_search (${webRes.engineUsed})$errSuffix",
                                actionJson = traceJson,
                                actionSignature = "web_search:$searchQuery",
                                toolOk = webRes.ok,
                                toolDetail = detail,
                                verifyState = if (webRes.ok) VerifyState.VERIFIED else VerifyState.FAILED,
                                verifyNote = webRes.httpErrorSummary.ifBlank { webRes.engineUsed },
                                treeExcerpt = "",
                                latencyMs = System.currentTimeMillis() - startMs,
                                modelUsed = webRes.engineUsed
                            )
                        )
                        return finishWithTrace("frame.web_search", detail, webRes.ok, model = webRes.engineUsed)
                    }
                    AgentAction("web_search", text = searchQuery, appName = task.slot("app"))
                }
                FrameIntent.PLAY_MEDIA -> {
                    val query = (task.slot("query") ?: task.originalText).trim()
                    val appLow = task.slot("app").orEmpty().lowercase()
                    val qLow = query.lowercase()
                    val useSpotifyMood = context != null && (appLow.contains("spotify") ||
                        (!appLow.contains("youtube") && listOf("focus", "study", "alarm", "wake", "intense", "workout", "heavy")
                            .any { it in qLow }))
                    if (useSpotifyMood && context != null) {
                        val playRes = com.kairos.agent.skills.SpotifyAutoPlaySkill.play(context, query)
                        if (playRes.ok) {
                            return finishWithTrace("frame.play_music", playRes.detail, true, model = "spotify_uri")
                        }
                    }
                    AgentAction("play_media_search", text = query, appName = task.slot("app"))
                }
                else -> null
            }
            if (action != null) {
                onProgress("Executing ${action.tool}…")
                val exec = toolRegistry.executeSuspend(action)
                traceSteps.add(
                    TraceStep(
                        stepNumber = 1,
                        thought = "[SG1] ${action.tool}",
                        actionJson = action.toJson().toString(),
                        actionSignature = action.signature(),
                        toolOk = exec.ok,
                        toolDetail = exec.detail,
                        verifyState = if (exec.ok) VerifyState.VERIFIED else VerifyState.FAILED,
                        verifyNote = exec.detail,
                        treeExcerpt = "",
                        latencyMs = System.currentTimeMillis() - startMs,
                        modelUsed = "deterministic"
                    )
                )
                return finishWithTrace("frame.${action.tool}", exec.detail, exec.ok)
            }
        }

        // 3. Multi-step framed task -> run goal-driven loop with strict firewall memory & task.toTaskSpec()
        return handleQuery(
            userText = task.originalText,
            language = lang,
            settings = settings,
            onProgress = onProgress,
            providedTask = task
        )
    }

    private fun parseAlarmHourMinute(raw: String): Pair<Int, Int> {
        val m = Regex("""(\d{1,2})(?::(\d{2}))?\s*(am|pm)?""", RegexOption.IGNORE_CASE).find(raw.trim())
            ?: return 7 to 0
        var h = m.groupValues[1].toIntOrNull() ?: 7
        val min = m.groupValues[2].toIntOrNull() ?: 0
        val ap = m.groupValues[3].lowercase()
        if (ap == "pm" && h < 12) h += 12
        if (ap == "am" && h == 12) h = 0
        return h.coerceIn(0, 23) to min.coerceIn(0, 59)
    }

    internal fun cleanNoteKey(raw: String): String = raw
        .replace(Regex("""\b(?:and\s+)?save\s+(?:it\s+|this\s+|that\s+|the\s+result\s+)?(?:to|in|into)\s+(?:my\s+)?(?:notes?|memory)\b""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""^(?:search|google|look\s+up|find)\s+(?:for\s+)?""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+"""), " ")
        .trim(' ', '.', ',', '-', ':', '"', '\'')
        .take(48)
        .ifBlank { "web note" }

    suspend fun handleQuery(
        userText: String,
        language: String,
        settings: KairosSettings,
        onProgress: (String) -> Unit = {},
        providedTask: PendingTask? = null
    ): FastPathResult {
        val isMl = language == "ml" || userText.any { it.code in 0x0D00..0x0D7F }
        val lang = if (isMl) "ml" else "en"
        val normalizedInput = GoalEngine.normalizeInstruction(userText)
        activeStep = 0
        activeSubgoalId = "SG1"

        val handleStartMs = System.currentTimeMillis()
        val techDecision = TechniqueRouter.select(
            query = normalizedInput,
            wikiStore = wikiStore,
            agentDb = agentDb,
            isExplicitToolAction = providedTask != null
        )
        val activeTechniqueLabel = techDecision.technique.label

        // 0. Intercept Telegram download requests deterministically BEFORE SG1/SG2/SG3 subgoals
        val telegramSlots = com.kairos.agent.teach.TelegramTo1DmSkill.parseCommand(normalizedInput)
        if (telegramSlots != null) {
            val replayer = teachReplayer
            if (AgentAccessibilityService.instance == null) {
                val msg = "Accessibility Service is off — enable it in Readiness to run Telegram-to-1DM download for \"${telegramSlots.query}\"."
                agentDb?.recordRunAsync(normalizedInput, "TelegramTo1DmSkill", activeTechniqueLabel, "err", System.currentTimeMillis() - handleStartMs, msg)
                return FastPathResult("skill.download_movie_telegram_1dm.accessibility_off", msg, msg, lang, route = "skill", targetApp = "Telegram", forceLocalTts = true, techniqueTag = activeTechniqueLabel)
            }
            if (replayer != null) {
                onProgress("Running download_movie_telegram_1dm for \"${telegramSlots.query}\"…")
                val res = replayer.runTelegramTo1Dm(
                    slots = telegramSlots,
                    isStopped = { com.kairos.agent.device.ShizukuShellExecutor.instance?.isEmergencyStopped == true },
                    onProgress = onProgress
                )
                val pendingTag = if (res.outcome == com.kairos.agent.teach.DownloadMovieOutcome.PENDING_CHANNEL_APPROVAL) {
                    "PENDING_APPROVAL: "
                } else ""
                val traceNote = if (res.exportedTracePath.isNotBlank()) " Trace: ${res.exportedTracePath}" else ""
                val tgTag = "skill.download_movie_telegram_1dm.${res.outcome.wireName}"
                agentDb?.recordRunAsync(normalizedInput, "TelegramTo1DmSkill", activeTechniqueLabel, if (res.ok) "ok" else "err", System.currentTimeMillis() - handleStartMs, res.summary)
                return FastPathResult(
                    toolTag = tgTag,
                    replyText = "$pendingTag${res.summary}$traceNote",
                    spokenText = "$pendingTag${res.summary}",
                    language = lang,
                    route = "skill",
                    targetApp = "Telegram",
                    forceLocalTts = true,
                    techniqueTag = activeTechniqueLabel
                )
            }
        }

        // 1. Weather & live web questions route through Gemini Search grounding
        if (isWebOrWeatherQuery(normalizedInput)) {
            val lowerNorm = normalizedInput.lowercase()
            val shouldSaveToNotes = lowerNorm.contains("save") &&
                (lowerNorm.contains("note") || lowerNorm.contains("memory"))
            onProgress(if (shouldSaveToNotes) "Searching & saving to notes…" else "Searching live web…")
            DebugLog.info("AgentBrain", "Routing web/weather query via Gemini Search grounding (saveToNotes=$shouldSaveToNotes)")
            val geminiFailureReason: String? = when (val grounded = providerChain.askWebGroundedGemini(normalizedInput, lang, settings)) {
                is TextChatOutcome.Reply -> {
                    val savedText = if (shouldSaveToNotes) {
                        val safeValue = com.kairos.agent.core.PrivacyScreenGuard.redactText(grounded.content)
                        val noteKey = cleanNoteKey(normalizedInput)
                        val saved = memoryRepository.rememberFact(
                            key = noteKey,
                            value = safeValue,
                            category = com.kairos.agent.memory.MemoryCategories.NOTES,
                            source = "agent"
                        )
                        val verifiedById = memoryRepository.verifyFactPersisted(saved.id, saved.value)
                        val verifiedInSnapshot = memoryRepository.getAllFactsSnapshot()
                            .any { it.id == saved.id && it.value == safeValue }
                        if (verifiedById && verifiedInSnapshot) {
                            "${grounded.content.trim()}\n\nSaved to notes as \"$noteKey\" (verified)."
                        } else {
                            "${grounded.content.trim()}\n\nCould not confirm the note was saved."
                        }
                    } else {
                        grounded.content
                    }
                    val spoken = TtsChain.trimToWordLimit(savedText, AgentConfig.MAX_SPOKEN_WORDS)
                    return FastPathResult(
                        toolTag = if (shouldSaveToNotes) "brain.web_save_note(${grounded.providerName})" else "brain.web(${grounded.providerName})",
                        replyText = savedText,
                        spokenText = spoken,
                        language = lang
                    )
                }
                is TextChatOutcome.RateLimited -> {
                    val reason = "Gemini rate-limited (${grounded.retryAfterSec}s cooldown)"
                    DebugLog.warn("AgentBrain", "Web grounding failed: $reason")
                    reason
                }
                is TextChatOutcome.Unavailable -> {
                    val reason = "Gemini unavailable: ${grounded.reason}"
                    DebugLog.warn("AgentBrain", "Web grounding failed: $reason")
                    reason
                }
                is TextChatOutcome.Failed -> {
                    val reason = "Gemini error: ${grounded.reason}"
                    DebugLog.warn("AgentBrain", "Web grounding failed: $reason")
                    reason
                }
            }

            // Open-Meteo free no-key weather fallback whenever Gemini is rate-limited/unavailable/failed.
            val isWeatherQuery = listOf("weather", "forecast", "temperature", "rain", "humidity", "കാലാവസ്ഥ", "മഴ")
                .any { lowerNorm.contains(it) }
            if (isWeatherQuery && geminiFailureReason != null) {
                onProgress("Checking Open-Meteo weather…")
                DebugLog.info("AgentBrain", "Trying Open-Meteo fallback after: $geminiFailureReason")
                when (val meteo = weatherClient.fetchWeatherForQuery(normalizedInput)) {
                    is OpenMeteoResult.Success -> {
                        val savedText = if (shouldSaveToNotes) {
                            val noteKey = cleanNoteKey(normalizedInput)
                            val saved = memoryRepository.rememberFact(
                                key = noteKey,
                                value = meteo.summary,
                                category = com.kairos.agent.memory.MemoryCategories.NOTES,
                                source = "open-meteo"
                            )
                            val verifiedById = memoryRepository.verifyFactPersisted(saved.id, saved.value)
                            val verifiedInSnapshot = memoryRepository.getAllFactsSnapshot()
                                .any { it.id == saved.id && it.value == meteo.summary }
                            if (verifiedById && verifiedInSnapshot) {
                                "${meteo.summary}\n\nSaved to notes as \"$noteKey\" (verified)."
                            } else {
                                "${meteo.summary}\n\nCould not confirm the note was saved."
                            }
                        } else {
                            meteo.summary
                        }
                        val spoken = TtsChain.trimToWordLimit(savedText, AgentConfig.MAX_SPOKEN_WORDS)
                        return FastPathResult(
                            toolTag = if (shouldSaveToNotes) "brain.web_save_note(open-meteo)" else "brain.web(open-meteo)",
                            replyText = savedText,
                            spokenText = spoken,
                            language = lang
                        )
                    }
                    is OpenMeteoResult.PlaceNotFound -> {
                        val place = meteo.queriedPlace.ifBlank { "that place" }
                        val msg = "I couldn't find weather data for \"$place\" ($geminiFailureReason). Which nearest town should I check?"
                        return FastPathResult("brain.weather.place_not_found", msg, msg, lang)
                    }
                    is OpenMeteoResult.Failed -> {
                        val msg = "Could not fetch live weather ($geminiFailureReason; ${meteo.errorDetail}). Nothing was saved to notes."
                        return FastPathResult("brain.web_save_note.failed", msg, msg, lang)
                    }
                }
            }
            if (shouldSaveToNotes && geminiFailureReason != null) {
                val msg = "Could not fetch live results ($geminiFailureReason). Nothing was saved to notes."
                return FastPathResult("brain.web_save_note.failed", msg, msg, lang)
            }
        }

        // 1.5 Non-actionable chat, complaints, venting, follow-ups, and pure Q&A MUST NOT spawn UI subgoals (SG1/SG2).
        val isFollowUp = com.kairos.agent.core.ConversationContextManager.isFollowUpReference(normalizedInput)
        if (providedTask == null && (isFollowUp || !GoalEngine.isActionableTask(normalizedInput))) {
            DebugLog.info("AgentBrain", "Non-actionable/follow-up input -> multi-turn chat reply (followUp=$isFollowUp, technique=$activeTechniqueLabel)")
            return singleTurnChatReply(normalizedInput, lang, settings, techDecision)
        }

        // 2. Gather firewall-scoped memory, playbooks, and build TaskSpec before acting
        val trace = if (providedTask != null) {
            memoryRepository.retrieveForFrame(
                entities = providedTask.entitiesForMemory(),
                intentName = providedTask.intent.toolName,
                targetApp = providedTask.slot("app")
            )
        } else {
            val inferredApp = when {
                "whatsapp" in normalizedInput.lowercase() -> "WhatsApp"
                "telegram" in normalizedInput.lowercase() -> "Telegram"
                else -> null
            }
            if (inferredApp != null) {
                val entities = normalizedInput.split(Regex("\\s+"))
                    .filter { it.length >= 3 && it.lowercase() !in setOf("send", "voice", "message", "the", "and", "for", "with", "that", "this") }
                memoryRepository.retrieveForFrame(entities, "ad_hoc", inferredApp)
            } else {
                memoryRepository.retrieveForPrompt(normalizedInput)
            }
        }
        val memoryBlock = memoryRepository.formatMemoryBlock(trace)
        val working = memoryRepository.workingMemory.formatForPrompt()
        val playbooksBlock = AgentPlaybooks.buildRelevantGuidance(normalizedInput, memoryRepository)
        val a11yConnected = AgentAccessibilityService.isConnected.value
        val startSnap = AgentAccessibilityService.instance?.refreshTreeNow()
        val startPkg = startSnap?.packageName.orEmpty().ifBlank { "unknown" }

        val spec = providedTask?.toTaskSpec()
            ?: providerChain.generateTaskSpec(normalizedInput, memoryBlock, startPkg, settings)
        if (providedTask == null &&
            (spec.subgoals.isEmpty() || spec.subgoals.all { it.kind == SubgoalKind.GENERAL && GoalEngine.isMetaSubgoal(it.description) })
        ) {
            DebugLog.info("AgentBrain", "TaskSpec produced no actionable UI subgoals -> single-turn chat reply")
            return singleTurnChatReply(normalizedInput, lang, settings, techDecision)
        }
        val effectiveMaxSteps = spec.maxSteps.coerceAtMost(AgentConfig.MAX_AUTONOMOUS_STEPS)
        val downloadRequest = GoalEngine.parseDownloadFromApp(normalizedInput)
        val isMultiStepDownload = downloadRequest != null || spec.subgoals.any { it.kind == SubgoalKind.WAIT_DOWNLOAD }
        var state = ProgressState(spec = spec.copy(maxSteps = effectiveMaxSteps), startTimeMs = System.currentTimeMillis()).withActiveSubgoalStarted()
        activeSubgoalId = state.currentSubgoal?.id ?: "SG1"

        // Ask ONE clear question with tappable options if ambiguous
        if (!spec.ambiguousQuestion.isNullOrBlank()) {
            return FastPathResult(
                toolTag = "brain.ask_user",
                replyText = spec.ambiguousQuestion,
                spokenText = TtsChain.trimToWordLimit(spec.ambiguousQuestion, AgentConfig.MAX_SPOKEN_WORDS),
                language = lang,
                choices = spec.choices
            )
        }

        val agentsSchema = wikiStore?.readAgentsSchema().orEmpty()
        val ragBlock = if (techDecision.ragSnippets.isNotEmpty()) {
            wikiStore?.formatRagBlock(techDecision.ragSnippets).orEmpty()
        } else ""
        val systemPrompt = buildString {
            appendLine(Persona.systemPrompt(settings.personaStyle, lang, settings.effectiveAssistantName()))
            if (agentsSchema.isNotBlank()) {
                appendLine()
                appendLine(agentsSchema)
            }
            if (ragBlock.isNotBlank()) {
                appendLine()
                appendLine(ragBlock)
            }
            if (techDecision.reflexionNote.isNotBlank()) {
                appendLine()
                appendLine(techDecision.reflexionNote)
            }
            val learningHints = context?.let {
                runCatching { com.kairos.agent.intelligence.LearningEngineStore.buildPromptHints(it) }.getOrDefault("")
            }.orEmpty()
            if (learningHints.isNotBlank()) {
                appendLine()
                appendLine(learningHints)
            }
            appendLine(ScreenAgentLoop.STRICT_SYSTEM_INSTRUCTION)
            appendLine("AGENT: never ask for mark/node IDs, bounds, or coordinates; never emit wait_seconds; after open_app take a goal-directed step; prefer Android intent tools first; pure chat uses action=\"done\" with concise summary.")
            if (playbooksBlock.isNotBlank()) {
                appendLine()
                appendLine(playbooksBlock)
            }
            appendLine()
            appendLine(toolRegistry.schemaDescription())
        }.trim()

        val stepHistory = mutableListOf<String>()
        val executedActions = mutableListOf<AgentAction>()
        val toolsCalled = mutableListOf<String>()
        val traceSteps = mutableListOf<TraceStep>()
        var lastModelUsed = providerChain.activePlannerModel.value
        var nudgedMarkIdOnce = false
        var consecutiveFailures = 0
        var transient503Rotations = 0
        var lastFailureReason = ""
        var lastOutcome = CompletionOutcome.PARTLY_DONE
        var lastReason = ""
        var askChoices: List<String> = emptyList()
        val startMs = System.currentTimeMillis()

        taskActive = true
        try {
            // 3. Goal-driven execution loop (stops after 25 steps or 3 consecutive failures)
            for (iter in 1..effectiveMaxSteps) {
                if (com.kairos.agent.device.ShizukuShellExecutor.instance?.isEmergencyStopped == true) {
                    lastOutcome = CompletionOutcome.STOPPED
                    lastReason = "Emergency stop triggered."
                    break
                }
                state = state.withActiveSubgoalStarted()
                val activeSg = state.currentSubgoal
                if (activeSg == null || state.isAllDone) {
                    lastOutcome = CompletionOutcome.DONE
                    lastReason = "All subgoals completed."
                    break
                }
                activeStep = iter
                activeSubgoalId = activeSg.id

                val a11y = AgentAccessibilityService.instance
                val liveSnap = if (a11y != null) a11y.refreshTreeNow() else AgentAccessibilityService.liveTree.value
                val currentPkg = liveSnap.packageName.ifBlank { "unknown" }
                val validIds = liveSnap.validIds()
                val treeHash = verifier?.snapshotHash(liveSnap) ?: liveSnap.nodes.hashCode()
                val screenSig = GoalEngine.screenSignature(liveSnap, treeHash)

                // Check Telegram channel join / approval gate immediately before subgoal tapping
                if (isMultiStepDownload || currentPkg.startsWith("org.telegram.")) {
                    val gate = com.kairos.agent.teach.ChannelGateHandler.detect(liveSnap)
                    if (gate.detected) {
                        val pendingMsg = "PENDING_APPROVAL: Join/request gate detected (${gate.promptSummary.ifBlank { "awaiting approval" }}). Approve in Telegram, then retry."
                        lastOutcome = CompletionOutcome.ASK_USER
                        lastReason = pendingMsg
                        onProgress(pendingMsg)
                        return FastPathResult(
                            toolTag = "skill.download_movie_telegram_1dm.pending_approval",
                            replyText = pendingMsg,
                            spokenText = pendingMsg,
                            language = lang,
                            route = "skill",
                            targetApp = "Telegram",
                            forceLocalTts = true
                        )
                    }
                }

                // Goal check before every action
                val alreadyMet = GoalEngine.checkSubgoalAlreadyMet(activeSg, liveSnap, state.notes)
                if (alreadyMet != null) {
                    state = state.markCurrentDone(alreadyMet)
                    stepHistory.add("[$iter] ${activeSg.id} AUTO_DONE: $alreadyMet")
                    if (state.isAllDone) {
                        lastOutcome = CompletionOutcome.DONE
                        lastReason = "All subgoals met."
                        break
                    }
                    continue
                }

                // Auto-abort stuck non-UI subgoals after 5s instead of hanging on 45s NEEDS INPUT prompt
                val elapsedSgMs = if (activeSg.startedAtMs > 0L) System.currentTimeMillis() - activeSg.startedAtMs else 0L
                val isNonUiSubgoal = activeSg.kind == SubgoalKind.GENERAL &&
                    (GoalEngine.isMetaSubgoal(activeSg.description) || !a11yConnected)
                if (isNonUiSubgoal && elapsedSgMs >= AgentConfig.NON_UI_SUBGOAL_TIMEOUT_MS) {
                    state = state.markCurrentDone("Auto-closed non-UI subgoal after 5s")
                    lastOutcome = CompletionOutcome.STOPPED
                    lastReason = "Auto-aborted stuck non-UI step ${activeSg.id} after 5s."
                    break
                }

                // 45s subgoal cap for real UI subgoals
                if (elapsedSgMs >= AgentConfig.SUBGOAL_TIMEOUT_MS) {
                    state = state.markCurrentBlocked("45s timeout")
                    lastOutcome = CompletionOutcome.ASK_USER
                    lastReason = "Stuck on ${activeSg.id} (${activeSg.description}) for 45s. How should I proceed?"
                    askChoices = listOf("Retry ${activeSg.id}", "Skip ${activeSg.id}", "Stop")
                    break
                }

                // 15-step subgoal budget
                if (activeSg.stepsUsed >= AgentConfig.MAX_SUBGOAL_STEPS) {
                    state = state.markCurrentBlocked("15-step limit")
                    lastOutcome = CompletionOutcome.PARTLY_DONE
                    lastReason = "Reached ${AgentConfig.MAX_SUBGOAL_STEPS} steps on ${activeSg.id}."
                    askChoices = listOf("Skip ${activeSg.id}", "Stop")
                    break
                }

                // 3 consecutive no-progress steps -> ask_user with options
                if (state.noProgressStreak >= AgentConfig.NO_PROGRESS_ASK_STEPS) {
                    state = state.markCurrentBlocked("No progress")
                    lastOutcome = CompletionOutcome.ASK_USER
                    lastReason = "Stuck on ${activeSg.id}: no progress for ${state.noProgressStreak} steps."
                    askChoices = listOf("Try scrolling", "Retry ${activeSg.id}", "Skip ${activeSg.id}", "Stop")
                    break
                }

                val stalled = state.unchangedScreenStreak >= AgentConfig.STALL_UNCHANGED_STEPS ||
                    activeSg.stepsUsed >= AgentConfig.STALL_SUBGOAL_STEPS ||
                    state.noProgressStreak >= AgentConfig.NO_PROGRESS_REPLAN_STEPS

                val turnPrompt = buildString {
                    if (iter == 1) {
                        appendLine(memoryBlock)
                        if (working.isNotBlank()) {
                            appendLine()
                            appendLine("RECENT_CHAT:")
                            appendLine(working)
                        }
                        appendLine()
                    }
                    appendLine(state.formatForPrompt(stepHistory.takeLast(5)))
                    appendLine("ACCESSIBILITY: $a11yConnected")
                    if (stalled) {
                        appendLine("WARNING: STUCK on ${activeSg.id}. Replan from current screen or use a different strategy.")
                    }
                    if (validIds.isNotEmpty()) appendLine("VALID_IDS: $validIds")
                    appendLine()
                    appendLine("CURRENT_SCREEN_TREE:")
                    appendLine(
                        if (a11yConnected) ScreenAgentLoop.formatSafeCompactScreen(liveSnap)
                        else "(Accessibility Service is OFF — only intent tools work.)"
                    )
                    appendLine()
                    appendLine("Return the NEXT single JSON action {\"thought\":\"[${activeSg.id}] ...\",\"action\":\"...\",\"args\":{...}}.")
                }.trim()

                // Use Planner model (gemini-3.5-flash) for screen-controlling steps, lite model for pure chat
                val needVision = a11yConnected && a11y != null && (liveSnap.nodes.size < 4 || stalled)
                val isScreenTask = spec.subgoals.any { it.kind != SubgoalKind.GENERAL } || a11yConnected
                val replyResult = if (needVision) {
                    onProgress("Step $iter/${spec.maxSteps} · ${activeSg.id}: inspecting screen…")
                    callWithVisionFallback(systemPrompt, turnPrompt, a11y, settings)
                } else if (isScreenTask) {
                    val plannerSettings = settings.copy(geminiTextModel = settings.effectiveGeminiPlannerModel())
                    providerChain.chatCompletion(
                        listOf(ChatTurnMessage("system", systemPrompt), ChatTurnMessage("user", turnPrompt)),
                        jsonMode = true,
                        settings = plannerSettings
                    )
                } else {
                    providerChain.chatCompletion(
                        listOf(ChatTurnMessage("system", systemPrompt), ChatTurnMessage("user", turnPrompt)),
                        jsonMode = true,
                        settings = settings
                    )
                }

                when (replyResult) {
                    is TextChatOutcome.Reply -> {
                        val stepModel = "${replyResult.providerName}/${replyResult.modelUsed}"
                        lastModelUsed = stepModel
                        var action = parseActionJson(replyResult.content)
                        // Phase 5d: If model returns no usable action on a screen task, retry once with planner chain, then report
                        if (action == null && isScreenTask) {
                            val retryRes = providerChain.decideNextAction(
                                systemPrompt = systemPrompt,
                                userPrompt = "$turnPrompt\n\nERROR: Return one valid JSON action or done/ask_user. Do not reply with plain text.",
                                jpegFrame = null,
                                settings = settings
                            )
                            if (retryRes is LlmOutcome.Action) {
                                action = retryRes.action
                                lastModelUsed = "${retryRes.providerName}/${retryRes.modelUsed}"
                            }
                        }
                        if (action == null) {
                            val full = replyResult.content.trim()
                            if (mentionsMarkIdRequest(full) && !nudgedMarkIdOnce) {
                                nudgedMarkIdOnce = true
                                continue
                            }
                            return FastPathResult(
                                toolTag = "brain.${replyResult.providerName}",
                                replyText = full,
                                spokenText = TtsChain.trimToWordLimit(full, AgentConfig.MAX_SPOKEN_WORDS),
                                language = lang
                            )
                        }

                        // Reject actions targeting completed/wrong subgoal
                        val completedIds = state.completedSubgoals.map { it.id.uppercase() }.toSet()
                        val thoughtViolation = GoalEngine.validateThoughtSubgoal(action.thought, activeSg, completedIds)
                        if (thoughtViolation != null) {
                            state = state.incrementStepForCurrent(false, true, screenSig)
                            stepHistory.add("[$iter] REJECTED: $thoughtViolation")
                            continue
                        }

                        // Guardrail against invented node IDs
                        if (action.id != null && action.tool in setOf("tap", "long_press", "type") &&
                            validIds.isNotEmpty() && action.id !in validIds
                        ) {
                            state = state.incrementStepForCurrent(false, true, screenSig)
                            stepHistory.add("[$iter] REJECTED invented id ${action.id}")
                            continue
                        }

                        // Side-effect guard
                        val safety = SideEffectGuard.classify(action, liveSnap, spec, state.notes)
                        if (!safety.allowed) {
                            state = state.incrementStepForCurrent(false, true, screenSig)
                            stepHistory.add("[$iter] BLOCKED: ${safety.reason}")
                            DebugLog.warn("AgentBrain", safety.reason)
                            continue
                        }
                        // Hard channel guard in planner loop: never let planner send an email via WhatsApp/SMS
                        if (MessageChannelPolicy.shouldRefuseMessagingTool(
                                action.tool,
                                action.contact,
                                action.phone,
                                action.appName,
                                MessageChannelPolicy.extractEmail(spec.originalInstruction)
                            )
                        ) {
                            state = state.incrementStepForCurrent(false, true, screenSig)
                            stepHistory.add("[$iter] BLOCKED: email address must use send_email, never ${action.tool}")
                            DebugLog.warn("AgentBrain", "Planner blocked ${action.tool} on email request")
                            continue
                        }
                        if (safety.requiresConfirmation && !spec.goal.contains("[confirmed]", ignoreCase = true)) {
                            lastOutcome = CompletionOutcome.ASK_USER
                            if (action.tool in setOf("send_email", "send_whatsapp", "send_sms")) {
                                val recipient = if (action.tool == "send_email") {
                                    MessageChannelPolicy.extractEmail(action.contact)
                                        ?: MessageChannelPolicy.extractEmail(spec.originalInstruction)
                                        ?: action.contact.orEmpty()
                                } else {
                                    action.contact ?: action.phone.orEmpty()
                                }
                                val channel = when (action.tool) {
                                    "send_email" -> MessageChannelPolicy.displayEmailChannel(action.appName, spec.originalInstruction)
                                    "send_sms" -> "SMS"
                                    else -> "WhatsApp"
                                }
                                val payload = ConfirmedSendPayload(
                                    channel = channel,
                                    tool = action.tool,
                                    recipient = recipient,
                                    text = (action.text ?: action.value).orEmpty(),
                                    subject = action.key.orEmpty()
                                )
                                val req = securityGateManager?.requestSendConfirmation(payload)
                                lastReason = req?.promptText ?: "Send via $channel to $recipient: \"${payload.text}\"?"
                            } else {
                                val targetDesc = action.contact ?: action.phone ?: action.text?.take(36) ?: action.tool
                                securityGateManager?.requestConfirmation(safety.category, action, targetLabel = targetDesc)
                                lastReason = "Confirm before ${safety.category.name.lowercase().replace('_', ' ')}: $targetDesc?"
                            }
                            askChoices = listOf("Confirm", "Cancel")
                            DebugLog.info("AgentBrain", "Confirmation required: ${safety.reason}")
                            break
                        }

                        // Prompt-injection guard (reject tool calls diverging from original user goal)
                        val injectionViolation = ScreenAgentLoop.validateAgainstUserGoal(action, spec.goal)
                        if (injectionViolation != null) {
                            state = state.incrementStepForCurrent(false, true, screenSig)
                            stepHistory.add("[$iter] INJECTION_BLOCKED: $injectionViolation")
                            DebugLog.warn("AgentBrain", injectionViolation)
                            continue
                        }

                        // Anti-repeat + selection rule check
                        val repeatViolation = GoalEngine.checkRepeatViolation(state, screenSig, action, activeSg)
                        if (repeatViolation != null) {
                            state = state.incrementStepForCurrent(false, true, screenSig)
                            stepHistory.add("[$iter] REPEAT_BLOCKED: $repeatViolation")
                            continue
                        }

                        // Phase 5d: Reject standalone wait_seconds so the agent advances immediately instead of idling
                        if (action.tool == "wait_seconds") {
                            state = state.incrementStepForCurrent(false, true, screenSig)
                            stepHistory.add("[$iter] WAIT_BLOCKED: Choose a goal-directed action or done/ask_user.")
                            continue
                        }

                        if (action.tool == "done" || action.tool == "ask_user") {
                            val rawFinal = action.summary.orEmpty().ifBlank { if (isMl) "പൂർത്തിയായി." else "Done." }
                            val safeFinal = if (mentionsMarkIdRequest(rawFinal)) {
                                if (a11yConnected) "I couldn't complete that automatically — please check the open app screen."
                                else "Please enable Kairos Accessibility Service in Readiness so I can tap and type for you."
                            } else rawFinal

                            if (action.tool == "done") {
                                val onlyOpenedApp = executedActions.isNotEmpty() && executedActions.all {
                                    it.tool in setOf("open_app", "open_activity", "open_telegram_chat")
                                }
                                if (isMultiStepDownload && onlyOpenedApp) {
                                    val appLabel = downloadRequest?.second ?: executedActions.first().appName ?: "the app"
                                    lastOutcome = CompletionOutcome.PARTLY_DONE
                                    lastReason = "Opened $appLabel only — search and download steps were not completed."
                                } else {
                                    state = state.markCurrentDone(safeFinal)
                                    lastOutcome = if (state.pendingSubgoals.isEmpty() || executedActions.isEmpty()) {
                                        CompletionOutcome.DONE
                                    } else {
                                        CompletionOutcome.PARTLY_DONE
                                    }
                                    lastReason = safeFinal
                                }
                            } else {
                                lastOutcome = CompletionOutcome.ASK_USER
                                lastReason = safeFinal
                                askChoices = action.choices.ifEmpty { listOf("Continue", "Skip ${activeSg.id}", "Stop") }
                            }
                            break
                        }

                        val targetLabel = action.contact ?: action.appName ?: action.username ?: action.phone ?: action.text?.take(22) ?: ""
                        onProgress("Step $iter/${spec.maxSteps} · ${activeSg.id}: ${action.tool} $targetLabel".trim().take(60))

                        val winBefore = AgentAccessibilityService.windowEventSeq.value
                        val contentBefore = AgentAccessibilityService.contentEventSeq.value
                        val undoRec = context?.let { SideEffectGuard.buildUndoRecord(it, action, liveSnap) }

                        // Generic skills first, then atomic tool execution
                        val skillResult = genericSkills?.runSkill(action, iter)
                        val exec = if (skillResult != null) {
                            skillResult.updatedNotes.forEach { (k, v) -> state = state.withNote(k, v) }
                            ToolExecResult(skillResult.ok, skillResult.detail, mutatesScreen = true)
                        } else {
                            toolRegistry.executeSuspend(action)
                        }

                        toolsCalled.add(action.tool)
                        if (exec.mutatesScreen && AgentAccessibilityService.isConnected.value) {
                            waitForUiTransition(winBefore, contentBefore, maxWaitMs = 2_800L)
                        }

                        val afterSnap = AgentAccessibilityService.instance?.refreshTreeNow() ?: liveSnap
                        val afterHash = verifier?.snapshotHash(afterSnap) ?: afterSnap.nodes.hashCode()
                        val afterSig = GoalEngine.screenSignature(afterSnap, afterHash)
                        val screenUnchanged = afterSig == screenSig

                        val targetElem = GoalEngine.actionTargetElement(action)
                        if (exec.ok) {
                            consecutiveFailures = 0
                            lastFailureReason = ""
                            executedActions.add(action)
                            if (undoRec != null) state = state.withUndo(undoRec)
                            if (activeSg.kind == SubgoalKind.CHOOSE_ONE && action.tool in setOf("tap", "tap_text")) {
                                state = state.withChosenOption(activeSg.id).withNote("chosen_item_${activeSg.id}", targetElem)
                            }
                            when (action.tool) {
                                "type", "type_text", "search_in_app" -> action.text?.let { state = state.withNote("searched_${activeSg.id}", it) }
                                "send_email", "send_sms", "send_whatsapp" -> action.contact?.let { state = state.withNote("target_chat", it) }
                                "open_telegram_chat" -> action.username?.let { state = state.withNote("target_chat", it) }
                                "forward_message" -> state = state.withNote("forwarded_${activeSg.id}", action.contact ?: "chat")
                                "share_via_sheet", "share_text" -> state = state.withNote("shared_${activeSg.id}", action.appName ?: "share")
                                "copy_link_from_screen" -> {
                                    val link = exec.detail.substringAfter("link:", "").trim()
                                    if (link.isNotBlank()) state = state.withNote("copied_link", link).withNote("clipboard", link)
                                }
                                "copy_text", "set_clipboard" -> {
                                    val valText = (action.text ?: exec.detail.substringAfter("clipboard:", "")).trim()
                                    if (valText.isNotBlank()) state = state.withNote("copied_text", valText).withNote("clipboard", valText)
                                }
                                "read_clipboard" -> {
                                    val clip = exec.detail.substringAfter("Clipboard:", "").trim()
                                    if (clip.isNotBlank() && !clip.startsWith("Clipboard is empty")) {
                                        state = state.withNote("clipboard", clip)
                                    }
                                }
                            }
                        } else {
                            consecutiveFailures++
                            lastFailureReason = exec.detail.ifBlank { "${action.tool} failed" }
                        }

                        state = state.withLedgerEntry(
                            ActionLedgerEntry(
                                stepNumber = iter,
                                screenSignature = screenSig,
                                targetElement = targetElem,
                                action = action.tool,
                                subgoalId = activeSg.id,
                                outcome = when {
                                    exec.ok && !screenUnchanged -> "ok_screen_changed"
                                    exec.ok -> "ok_unchanged"
                                    else -> "failed"
                                }
                            )
                        )

                        val criterionMet = exec.ok && (
                            GoalEngine.checkSubgoalAlreadyMet(activeSg, afterSnap, state.notes) != null ||
                                (activeSg.kind == SubgoalKind.SEND_MESSAGE && action.tool in setOf("send_sms", "send_whatsapp", "tap_send")) ||
                                (activeSg.kind == SubgoalKind.FORWARD_MESSAGE && action.tool == "forward_message") ||
                                (activeSg.kind == SubgoalKind.SHARE && action.tool in setOf("share_via_sheet", "share_text")) ||
                                (activeSg.kind == SubgoalKind.NAVIGATE && action.tool in setOf("scroll", "back") && !screenUnchanged)
                            )
                        val madeProgress = GoalEngine.scoreProgress(
                            prevHash = treeHash,
                            nextHash = afterHash,
                            prevPkg = currentPkg,
                            nextPkg = afterSnap.packageName,
                            prevNodesCount = liveSnap.nodes.size,
                            nextNodesCount = afterSnap.nodes.size,
                            criterionJustMet = criterionMet,
                            newInfoCaptured = exec.ok && action.tool in setOf("read_screen", "read_clipboard", "copy_link_from_screen")
                        )

                        state = state.incrementStepForCurrent(madeProgress, screenUnchanged, afterSig)
                        if (criterionMet) state = state.markCurrentDone(exec.detail.take(80))
                        stepHistory.add("[$iter] ${activeSg.id} ${action.signature().take(48)} -> ok=${exec.ok} (${exec.detail.take(70)})")
                        traceSteps.add(
                            TraceStep(
                                stepNumber = iter,
                                thought = action.thought.orEmpty(),
                                actionJson = action.toJson().toString(),
                                actionSignature = action.signature(),
                                toolOk = exec.ok,
                                toolDetail = exec.detail,
                                verifyState = if (criterionMet) VerifyState.VERIFIED else if (exec.ok) VerifyState.UNVERIFIED else VerifyState.FAILED,
                                verifyNote = if (criterionMet) "criterion met" else exec.detail.take(80),
                                treeExcerpt = afterSnap.toCompactText(10),
                                latencyMs = 0L,
                                modelUsed = lastModelUsed,
                                usedVision = needVision
                            )
                        )

                        if (consecutiveFailures >= AgentConfig.MAX_AGENT_FAILURES) {
                            lastOutcome = CompletionOutcome.FAILED
                            lastReason = "Stopped after ${AgentConfig.MAX_AGENT_FAILURES} consecutive failures. Last error: $lastFailureReason"
                            break
                        }
                        if (state.isAllDone) {
                            lastOutcome = CompletionOutcome.DONE
                            lastReason = "Completed all ${spec.subgoals.size} subgoals."
                            break
                        }
                        if (iter == effectiveMaxSteps) {
                            lastOutcome = if (state.completedSubgoals.isNotEmpty()) CompletionOutcome.PARTLY_DONE else CompletionOutcome.FAILED
                            lastReason = "Reached hard limit of $effectiveMaxSteps steps."
                            askChoices = listOf("Continue", "Stop")
                        }
                    }
                    is TextChatOutcome.RateLimited -> {
                        lastOutcome = CompletionOutcome.ASK_USER
                        lastReason = if (isMl) "എല്ലാ LLM ദാതാക്കളും റേറ്റ് ലിമിറ്റിലാണ് (${replyResult.retryAfterSec}s)."
                        else "All AI providers are rate-limited (${replyResult.retryAfterSec}s). Try again shortly."
                        break
                    }
                    is TextChatOutcome.Unavailable -> {
                        lastOutcome = CompletionOutcome.ASK_USER
                        lastReason = if (isMl) "Settings-ൽ Groq, Gemini, അല്ലെങ്കിൽ OpenRouter API key നൽകുക."
                        else "Add a Groq, Gemini, or OpenRouter API key in Settings so I can run that."
                        break
                    }
                    is TextChatOutcome.Failed -> {
                        val reasonLow = replyResult.reason.lowercase()
                        val isTimeout = "timeout" in reasonLow || "timed out" in reasonLow
                        if (isTimeout && (isMultiStepDownload || currentPkg.startsWith("org.telegram."))) {
                            val gate = com.kairos.agent.teach.ChannelGateHandler.detect(liveSnap)
                            if (gate.detected) {
                                val pendingMsg = "PENDING_APPROVAL: Telegram gate detected (${gate.promptSummary.ifBlank { "awaiting approval" }}). Stopped cleanly."
                                return FastPathResult(
                                    toolTag = "skill.download_movie_telegram_1dm.pending_approval",
                                    replyText = pendingMsg,
                                    spokenText = pendingMsg,
                                    language = lang,
                                    route = "skill",
                                    targetApp = "Telegram",
                                    forceLocalTts = true
                                )
                            }
                            val lines = liveSnap.nodes.mapNotNull { it.text.trim().takeIf(String::isNotBlank) }
                            val directUrl = com.kairos.agent.teach.TelegramTo1DmSkill.extractDownloadUrl(lines)
                            if (directUrl != null && context != null) {
                                val (ok, msg) = com.kairos.agent.device.DeviceIntents.openUrlInDownloadManager(
                                    context,
                                    directUrl,
                                    com.kairos.agent.teach.DownloadMovieSlots.DEFAULT_DOWNLOADER_PKG
                                )
                                return FastPathResult(
                                    toolTag = if (ok) "skill.download_movie_telegram_1dm.started" else "skill.download_movie_telegram_1dm.link_ready_no_1dm_start",
                                    replyText = "Planner timed out after Telegram search; handed link to 1DM: $msg",
                                    spokenText = if (ok) "Planner timed out, so I handed the link to 1DM." else msg,
                                    language = lang,
                                    route = "skill",
                                    targetApp = "1DM",
                                    forceLocalTts = true
                                )
                            }
                            val fallbackMsg = "Planner timed out after Telegram search results appeared. Select the file/link or run the Telegram-to-1DM skill directly."
                            lastOutcome = CompletionOutcome.PARTLY_DONE
                            lastReason = fallbackMsg
                            break
                        }
                        if (isTransientOverloadError(replyResult.reason) && transient503Rotations < 2) {
                            transient503Rotations++
                            DebugLog.warn("AgentBrain", "Non-fatal transient overload (${replyResult.reason.take(80)}) — rotating provider ($transient503Rotations/2)")
                            val rotated = providerChain.decideNextAction(
                                systemPrompt = systemPrompt,
                                userPrompt = turnPrompt,
                                jpegFrame = null,
                                settings = settings,
                                skipProviderId = "gemini_llm"
                            )
                            if (rotated is LlmOutcome.Action) {
                                lastModelUsed = "${rotated.providerName}/${rotated.modelUsed}"
                                stepHistory.add("[$iter] ROTATED after 503 -> $lastModelUsed")
                                continue
                            }
                            stepHistory.add("[$iter] SKIPPED transient 503 ($transient503Rotations/2)")
                            delay(400)
                            continue
                        }
                        lastOutcome = CompletionOutcome.FAILED
                        lastReason = if (isMl) "ഉത്തരം ലഭിച്ചില്ല: ${replyResult.reason}"
                        else "Couldn't reach AI provider: ${replyResult.reason}"
                        break
                    }
                }
            }
        } catch (_: CancellationException) {
            lastOutcome = CompletionOutcome.STOPPED
            lastReason = "Stopped at step $activeStep, subgoal $activeSubgoalId."
            throw CancellationException(lastReason)
        } finally {
            taskActive = false
        }

        // Guard early exits (rate-limit/failure) after only opening the target app on a download command
        val onlyOpenedAppAtEnd = executedActions.isNotEmpty() && executedActions.all {
            it.tool in setOf("open_app", "open_activity", "open_telegram_chat")
        }
        if (isMultiStepDownload && onlyOpenedAppAtEnd && lastOutcome != CompletionOutcome.STOPPED) {
            val appLabel = downloadRequest?.second ?: executedActions.first().appName ?: "the app"
            lastOutcome = CompletionOutcome.PARTLY_DONE
            lastReason = "Opened $appLabel only — search and download steps were not completed."
        }

        // 4. Build CompletionReport and save episode
        val report = GoalEngine.buildCompletionReport(
            state = state,
            outcome = lastOutcome,
            reason = lastReason.ifBlank { "Task ended." },
            offerSaveSkill = lastOutcome == CompletionOutcome.DONE && executedActions.size >= 2,
            askChoices = askChoices
        )
        if (executedActions.isNotEmpty() || traceSteps.isNotEmpty()) {
            traceStore?.addTrace(
                TaskTraceRecord(
                    goal = spec.goal,
                    startedAtMs = startMs,
                    durationMs = System.currentTimeMillis() - startMs,
                    status = when (lastOutcome) {
                        CompletionOutcome.DONE -> "PASSED"
                        CompletionOutcome.PARTLY_DONE -> "PARTIAL"
                        CompletionOutcome.STOPPED -> "STOPPED"
                        CompletionOutcome.ASK_USER -> "ASK_USER"
                        CompletionOutcome.FAILED -> "FAILED"
                    },
                    modelSummary = lastModelUsed,
                    frameSummary = providedTask?.frameTraceSummary().orEmpty(),
                    slotsSummary = providedTask?.slotsTraceSummary().orEmpty(),
                    steps = traceSteps
                )
            )
            memoryRepository.logEpisode(
                userRequest = userText,
                toolsUsed = toolsCalled.joinToString(","),
                outcome = if (lastOutcome == CompletionOutcome.DONE) "ok" else lastOutcome.name.lowercase(),
                summary = report.spokenSummary,
                durationMs = System.currentTimeMillis() - startMs
            )
        }
        val learning = if (lastOutcome == CompletionOutcome.DONE && executedActions.isNotEmpty()) {
            AutomationLearner.recordSuccess(memoryRepository, userText, startPkg, executedActions)
        } else {
            LearningOutcome.Skipped
        }
        val baseReply = if (executedActions.isEmpty()) lastReason.ifBlank { report.displaySummary } else report.displaySummary
        val replyWithLearning = when (learning) {
            is LearningOutcome.Promoted -> "$baseReply · Learned as local automation — future runs use 0 API calls."
            is LearningOutcome.Studying -> baseReply
            is LearningOutcome.Updated, LearningOutcome.Skipped -> baseReply
        }
        val spokenWithLearning = if (learning is LearningOutcome.Promoted) {
            "${report.spokenSummary} Learned for offline reuse."
        } else {
            report.spokenSummary
        }
        val tag = if (toolsCalled.isEmpty()) "brain.${lastOutcome.name.lowercase()}" else "brain(${toolsCalled.takeLast(6).joinToString("→")})"
        agentDb?.recordRunAsync(
            userQuery = userText,
            selectedTool = tag,
            technique = activeTechniqueLabel,
            status = if (lastOutcome == CompletionOutcome.DONE) "ok" else "err",
            latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
            detail = report.spokenSummary
        )
        return FastPathResult(
            toolTag = tag,
            replyText = replyWithLearning,
            spokenText = TtsChain.trimToWordLimit(spokenWithLearning, AgentConfig.MAX_SPOKEN_WORDS),
            language = lang,
            choices = report.askChoices,
            offerSaveSkill = report.offerSaveSkill && learning !is LearningOutcome.Promoted,
            skillGoal = if (report.offerSaveSkill && learning !is LearningOutcome.Promoted) userText else "",
            undoRecords = report.undoRecords,
            techniqueTag = activeTechniqueLabel
        )
    }

    private suspend fun callWithVisionFallback(
        systemPrompt: String,
        userPrompt: String,
        a11y: AgentAccessibilityService,
        settings: KairosSettings
    ): TextChatOutcome {
        var jpegBytes: ByteArray? = null
        val ctx = context
        if (ctx != null) {
            val shot = a11y.takeScreenshotBitmap()
            if (shot is KairosScreenshotResult.Success) {
                val dm = ctx.resources.displayMetrics
                val marked = SetOfMarks.renderMarkedBitmap(
                    source = shot.bitmap,
                    nodes = AgentAccessibilityService.liveTree.value.nodes,
                    screenWidthPx = dm.widthPixels,
                    screenHeightPx = dm.heightPixels,
                    highlightId = null
                )
                jpegBytes = SetOfMarks.compressJpeg(marked)
                marked.recycle()
                if (!shot.bitmap.isRecycled) shot.bitmap.recycle()
            }
        }
        return when (val out = providerChain.decideNextAction(systemPrompt, userPrompt, jpegBytes, settings)) {
            is LlmOutcome.Action -> TextChatOutcome.Reply(
                content = out.rawJson.ifBlank { out.action.toJson().toString() },
                providerName = "${out.providerName}(V)",
                modelUsed = out.modelUsed
            )
            is LlmOutcome.RateLimited -> TextChatOutcome.RateLimited(out.retryAfterSec)
            is LlmOutcome.Unavailable -> TextChatOutcome.Unavailable(out.reason)
            is LlmOutcome.Failed -> TextChatOutcome.Failed(out.reason)
        }
    }

    private suspend fun waitForUiTransition(winBefore: Long, contentBefore: Long, maxWaitMs: Long) {
        delay(450L)
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < maxWaitMs) {
            val advanced = AgentAccessibilityService.windowEventSeq.value > winBefore ||
                AgentAccessibilityService.contentEventSeq.value > contentBefore
            if (advanced) {
                val quietFor = System.currentTimeMillis() - AgentAccessibilityService.lastEventAtMs.value
                if (quietFor >= 280L) return
            }
            delay(120L)
        }
    }

    private fun mentionsMarkIdRequest(text: String): Boolean {
        val lower = text.lowercase()
        return lower.contains("mark id") ||
            lower.contains("mark_id") ||
            lower.contains("mark ids") ||
            lower.contains("node id") ||
            lower.contains("element id") ||
            lower.contains("provide the id")
    }

    private fun isWebOrWeatherQuery(input: String): Boolean {
        val lower = input.lowercase()
        val keywords = listOf(
            "weather", "forecast", "temperature", "rain", "humidity", "climate",
            "news", "headline", "score", "match", "price", "stock", "exchange rate",
            "latest", "current", "today", "tomorrow", "right now", "who is",
            "search ", "google ", "look up", "കാലാവസ്ഥ", "മഴ", "വാർത്ത"
        )
        val isAppTask = listOf("telegram", "whatsapp", "1dm", "adm", "open ", "send ", "bot", "paste", "download", "forward", "copy ", "chrome")
            .any { it in lower }
        if (isAppTask && !lower.contains("weather") && !lower.contains("news") && !lower.contains("price")) {
            return false
        }
        if (lower.contains("chrome") && lower.contains("weather")) return false
        return keywords.any { it in lower }
    }

    private suspend fun singleTurnChatReply(
        input: String,
        lang: String,
        settings: KairosSettings,
        techniqueDecision: TechniqueDecision? = null
    ): FastPathResult {
        val chatStartMs = System.currentTimeMillis()
        val resolvedTech = techniqueDecision ?: TechniqueRouter.select(input, wikiStore, agentDb)
        val techLabel = resolvedTech.technique.label
        val agentsSchema = wikiStore?.readAgentsSchema().orEmpty()
        val ragBlock = if (resolvedTech.ragSnippets.isNotEmpty()) {
            wikiStore?.formatRagBlock(resolvedTech.ragSnippets).orEmpty()
        } else ""
        val assistantName = settings.effectiveAssistantName()
        val sys = buildString {
            appendLine(Persona.chatSystemPrompt(settings.personaStyle, lang, assistantName))
            if (agentsSchema.isNotBlank()) {
                appendLine()
                appendLine(agentsSchema)
            }
            if (ragBlock.isNotBlank()) {
                appendLine()
                appendLine(ragBlock)
            }
            if (resolvedTech.reflexionNote.isNotBlank()) {
                appendLine()
                appendLine(resolvedTech.reflexionNote)
            }
            val learningHints = context?.let {
                runCatching { com.kairos.agent.intelligence.LearningEngineStore.buildPromptHints(it) }.getOrDefault("")
            }.orEmpty()
            if (learningHints.isNotBlank()) {
                appendLine()
                appendLine(learningHints)
            }
        }.trim()
        val messages = conversationContext?.buildLlmMessages(
            systemPrompt = sys,
            currentInput = input
        ) ?: listOf(
            ChatTurnMessage("system", sys),
            ChatTurnMessage("user", input)
        )
        return when (val out = providerChain.chatCompletion(messages, jsonMode = false, settings = settings)) {
            is TextChatOutcome.Reply -> {
                val text = out.content.trim().ifBlank { "Fair point. Keeping it brief." }
                val providerTag = "${out.providerName}/${out.modelUsed}".trimEnd('/')
                val toolTag = if (resolvedTech.technique == Technique.RAG) "wiki.rag($providerTag)" else "brain.chat($providerTag)"
                agentDb?.recordRunAsync(input, toolTag, techLabel, "ok", System.currentTimeMillis() - chatStartMs, text)
                FastPathResult(
                    toolTag = toolTag,
                    replyText = text,
                    spokenText = TtsChain.trimToWordLimit(text, AgentConfig.MAX_SPOKEN_WORDS),
                    language = lang,
                    route = if (out.providerName.contains("local", ignoreCase = true)) "local_llm" else "cloud_chat",
                    techniqueTag = techLabel
                )
            }
            else -> {
                val localOut = if (settings.isLocalLlmConfigured()) {
                    providerChain.askLocalLoopbackFallback(input, lang, settings)
                } else {
                    null
                }
                if (localOut is TextChatOutcome.Reply && localOut.content.isNotBlank()) {
                    val reply = localOut.content.trim()
                    agentDb?.recordRunAsync(input, "brain.local_loopback", techLabel, "ok", System.currentTimeMillis() - chatStartMs, reply)
                    FastPathResult(
                        toolTag = "brain.local_loopback",
                        replyText = reply,
                        spokenText = TtsChain.trimToWordLimit(reply, AgentConfig.MAX_SPOKEN_WORDS),
                        language = lang,
                        route = "local_llm",
                        forceLocalTts = true,
                        techniqueTag = techLabel
                    )
                } else {
                    val reply = if (ragBlock.isNotBlank()) {
                        resolvedTech.ragSnippets.first().excerpt
                    } else if (lang == "ml") {
                        "ക്ഷമിക്കണം, ചെറുതായി നിർത്താം. എന്ത് ചെയ്യണം?"
                    } else {
                        "Fair point — keeping it brief and skipping extra steps."
                    }
                    val toolTag = if (ragBlock.isNotBlank()) "wiki.rag" else "brain.chat.local"
                    val status = if (ragBlock.isNotBlank()) "ok" else "err"
                    agentDb?.recordRunAsync(input, toolTag, techLabel, status, System.currentTimeMillis() - chatStartMs, reply)
                    FastPathResult(
                        toolTag = toolTag,
                        replyText = reply,
                        spokenText = TtsChain.trimToWordLimit(reply, AgentConfig.MAX_SPOKEN_WORDS),
                        language = lang,
                        route = "local",
                        forceLocalTts = true,
                        techniqueTag = techLabel
                    )
                }
            }
        }
    }
}
