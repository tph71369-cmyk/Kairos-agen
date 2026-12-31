package com.kairos.agent.brain

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import com.kairos.agent.core.DebugLog
import com.kairos.agent.memory.MemoryCategories
import com.kairos.agent.memory.MemoryRepository
import com.kairos.agent.voice.RateLimitManager
import java.util.Locale

data class FastPathResult(
    val toolTag: String,
    val replyText: String,
    val spokenText: String,
    val language: String,
    val controlAction: ControlAction = ControlAction.NONE,
    val choices: List<String> = emptyList(),
    val offerSaveSkill: Boolean = false,
    val skillGoal: String = "",
    val undoRecords: List<UndoRecord> = emptyList(),
    val route: String = "fast",
    val targetApp: String = "-",
    val forceLocalTts: Boolean = false,
    val needsMicListen: Boolean = false,
    val techniqueTag: String? = null
)

enum class ControlAction {
    NONE,
    STOP,
    PAUSE,
    RESUME
}

/**
 * Deterministic zero-LLM local-first router executed BEFORE TaskSpec, Planner,
 * rate-limit checks, or any cloud LLM/TTS call.
 * All tier-based execution gates and confirmation read-backs are removed.
 */
class FastPathRouter(
    private val context: Context,
    private val rateLimitManager: RateLimitManager,
    private val memoryRepository: MemoryRepository,
    @Volatile var agentBrain: AgentBrain? = null,
    @Volatile var pendingTaskManager: PendingTaskManager? = null,
    @Volatile var actionAuditLog: com.kairos.agent.core.ActionAuditLog? = null,
    @Volatile var securityGateManager: SecurityGateManager? = null,
    @Volatile var shizukuExecutor: com.kairos.agent.device.ShizukuShellExecutor? = null,
    @Volatile var presetRegistry: ShizukuPresetRegistry? = null,
    @Volatile var toolRegistry: ToolRegistry? = null,
    @Volatile var onEnableShizukuPref: (() -> Unit)? = null,
    @Volatile var voiceMacroStore: VoiceMacroStore? = null,
    @Volatile var teachRecorder: com.kairos.agent.teach.TeachRecorder? = null,
    @Volatile var teachReplayer: com.kairos.agent.teach.TeachReplayer? = null,
    @Volatile var callActionExecutor: com.kairos.agent.device.CallActionExecutor? = null
) {
    @Volatile
    private var awaitingForgetAllConfirm = false

    @Volatile
    private var pendingTeachSlot: com.kairos.agent.teach.TeachReplayResult.AskUserSlot? = null

    @Volatile
    private var pendingCallDisambiguation: Pair<String, List<com.kairos.agent.device.CallProviderOption>>? = null

    private data class PendingCallMessagePrompt(
        val target: String,
        val appHint: String?,
        val simSlotHint: Int?,
        val speakModeOverride: com.kairos.agent.core.CallSpeakMode?,
        val isVideo: Boolean
    )

    private data class PendingCloudCallFallback(
        val target: String,
        val appHint: String?,
        val simSlotHint: Int?,
        val message: String
    )

    @Volatile
    private var pendingCallMessagePrompt: PendingCallMessagePrompt? = null

    @Volatile
    private var pendingCloudCallFallback: PendingCloudCallFallback? = null

    private val fallbackPresets: ShizukuPresetRegistry by lazy { ShizukuPresetRegistry(context) }

    fun matchesHighConfidenceCommand(rawInput: String): Boolean {
        val text = rawInput.trim()
        val lower = text.lowercase().trimEnd('.', '!', '?')
        if (FastCommandRouter.matchesHighConfidence(text, context, voiceMacroStore)) return true
        if (lower in setOf("use shizuku", "shizuku status", "back", "home", "recents", "screenshot")) return true
        val callTarget = extractAfterPrefix(text, listOf("call ", "dial ", "phone "))
        return !callTarget.isNullOrBlank()
    }

    suspend fun route(
        rawInput: String,
        detectedLanguage: String = "en",
        listenerRunning: Boolean = false,
        settings: com.kairos.agent.core.KairosSettings = com.kairos.agent.core.KairosSettings(),
        isAnswerChip: Boolean = false,
        onProgress: (String) -> Unit = {}
    ): FastPathResult {
        val text = rawInput.trim()
        val lower = text.lowercase().trimEnd('.', '!', '?')
        val isMl = detectedLanguage == "ml" || text.any { it.code in 0x0D00..0x0D7F }
        val lang = if (isMl) "ml" else "en"

        // -1. Side-effect-free Dry-Run Route Inspector (`--dry <command>`)
        val dryQuery = TechniqueRouter.stripDryPrefix(text)
        if (dryQuery != null) {
            val db = runCatching { com.kairos.agent.memory.AgentDb.getInstance(context) }.getOrNull()
            val wiki = runCatching { com.kairos.agent.memory.KairosWikiStore.getInstance(context) }.getOrNull()
            val target = dryQuery.ifBlank { "help" }
            val startDryMs = System.currentTimeMillis()
            val candidates = TechniqueRouter.dryRunRoute(target, wiki, db)
            val summary = TechniqueRouter.formatDryRunSummary(target, candidates)
            val top = candidates.firstOrNull()
            db?.recordRunAsync(
                userQuery = target,
                selectedTool = top?.tool ?: "brain.chat",
                technique = top?.technique ?: Technique.REACT.label,
                status = "dry",
                latencyMs = (System.currentTimeMillis() - startDryMs).coerceAtLeast(1L),
                detail = summary.replace("\n", " | ")
            )
            com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus(
                "DRY · ${top?.tool ?: "brain.chat"} [${top?.technique ?: "ReAct"}]"
            )
            return FastPathResult(
                toolTag = "dry_run",
                replyText = summary,
                spokenText = "Dry run top match: ${top?.tool ?: "chat"} using ${top?.technique ?: "ReAct"}.",
                language = lang,
                route = "dry",
                targetApp = top?.tool ?: "-",
                forceLocalTts = true,
                techniqueTag = top?.technique ?: Technique.REACT.label
            )
        }

        // 0. Pending confirmation for "forget everything"
        if (awaitingForgetAllConfirm) {
            awaitingForgetAllConfirm = false
            if (lower in setOf("yes", "confirm", "yes forget everything", "confirm forget everything", "athe", "അതെ")) {
                memoryRepository.clearAllMemory()
                val reply = if (isMl) "എല്ലാ ഓർമ്മകളും മായ്ച്ചു." else "All memory cleared."
                return FastPathResult("memory.clear_all", reply, reply, lang, route = "local", forceLocalTts = true)
            } else if (lower in setOf("no", "cancel", "stop", "venda", "വേണ്ട")) {
                val reply = if (isMl) "റദ്ദാക്കി. ഓർമ്മകൾ സുരക്ഷിതമാണ്." else "Cancelled. Memory kept."
                return FastPathResult("memory.clear_cancel", reply, reply, lang, route = "local", forceLocalTts = true)
            }
        }

        // 0a. Pending high-impact action confirmation (SEND / CALL / CALENDAR / DELETE / PURCHASE / GRANT_PERMISSION)
        val pendingGate = securityGateManager?.pendingConfirmation()
        if (pendingGate != null) {
            when {
                SecurityGateManager.isAffirmative(text) -> {
                    val consumed = securityGateManager?.consumePending() ?: pendingGate
                    // CalendarContract confirmed insert + read-back verification
                    consumed.calendarPayload?.let { cal ->
                        onProgress("Saving calendar event \"${cal.title}\"…")
                        val res = com.kairos.agent.device.DeviceIntents.insertAndVerifyCalendarEvent(
                            context = context,
                            title = cal.title,
                            startMs = cal.startMs,
                            endMs = cal.endMs,
                            allDay = cal.allDay,
                            description = cal.description,
                            location = cal.location
                        )
                        return FastPathResult(
                            toolTag = if (res.verified) "confirm.executed.add_calendar_event" else "confirm.failed.add_calendar_event",
                            replyText = res.detail,
                            spokenText = com.kairos.agent.voice.TtsChain.trimToWordLimit(res.detail, com.kairos.agent.core.AgentConfig.MAX_SPOKEN_WORDS),
                            language = lang,
                            route = "confirm",
                            targetApp = "Calendar",
                            forceLocalTts = true
                        )
                    }
                    // Send confirmed payload — execute ONLY the saved channel/tool/recipient/text object.
                    val actionToRun = consumed.sendPayload?.let { payload ->
                        if (MessageChannelPolicy.shouldRefuseMessagingTool(payload.tool, payload.recipient, payload.channel)) {
                            val refusal = "Refused: email address \"${payload.recipient}\" cannot run via ${payload.tool}."
                            return FastPathResult("confirm.refused.channel_mismatch", refusal, refusal, lang, route = "confirm", forceLocalTts = true)
                        }
                        payload.toAction()
                    } ?: consumed.action
                    if (MessageChannelPolicy.shouldRefuseMessagingTool(actionToRun.tool, actionToRun.contact, actionToRun.phone, actionToRun.appName)) {
                        val refusal = "Refused: email request cannot run via ${actionToRun.tool}."
                        return FastPathResult("confirm.refused.channel_mismatch", refusal, refusal, lang, route = "confirm", forceLocalTts = true)
                    }
                    onProgress("Confirmed — running ${actionToRun.tool}…")
                    val exec = toolRegistry?.executeSuspend(actionToRun)
                    val ok = exec?.ok == true
                    val reply = exec?.detail ?: "Could not execute confirmed action (${actionToRun.tool})."
                    return FastPathResult(
                        toolTag = if (ok) "confirm.executed.${actionToRun.tool}" else "confirm.failed.${actionToRun.tool}",
                        replyText = reply,
                        spokenText = com.kairos.agent.voice.TtsChain.trimToWordLimit(reply, com.kairos.agent.core.AgentConfig.MAX_SPOKEN_WORDS),
                        language = lang,
                        route = "confirm",
                        targetApp = consumed.sendPayload?.channel ?: "-",
                        forceLocalTts = true
                    )
                }
                SecurityGateManager.isNegative(text) -> {
                    val consumed = securityGateManager?.consumePending() ?: pendingGate
                    val reply = if (consumed.category == RiskCategory.SEND) {
                        if (isMl) "റദ്ദാക്കി. ഒന്നും അയച്ചിട്ടില്ല." else "Cancelled. Nothing was sent."
                    } else {
                        if (isMl) "റദ്ദാക്കി." else "Cancelled."
                    }
                    return FastPathResult("confirm.cancelled", reply, reply, lang, route = "confirm", forceLocalTts = true)
                }
                else -> {
                    // User moved on to a new command — clear stale confirmation safely without executing.
                    securityGateManager?.consumePending()
                }
            }
        }

        // 0a2. Unified Daily Tasks, Study Timer, Study Coach, Blocker & Verified Screenshot commands
        TaskStudyVoiceCommands.tryRoute(context, text, lower, lang)?.let { return it }

        // 0b. Teach Mode voice commands (leaves study_mode completely untouched)
        if (lower in setOf("teach mode on", "start teach mode", "teach me", "start teaching", "record a skill", "record skill")) {
            val rec = teachRecorder
            if (rec != null) {
                rec.startRecording()
                val reply = if (isMl) "ടീച്ച് മോഡ് തുടങ്ങി. ഇപ്പോൾ ചെയ്യേണ്ടത് കാണിച്ചുതരൂ." else "Teach mode on. Show me the task, then tap Stop on the pill."
                return FastPathResult("teach.start", reply, reply, lang, route = "teach", forceLocalTts = true)
            }
        }
        if (lower in setOf("teach mode off", "stop teach mode", "stop teaching", "finish teaching")) {
            val rec = teachRecorder
            if (rec != null && rec.isRecordingOrPaused) {
                val draft = rec.stopAndBuildDraft()
                val reply = if (isMl) "ടീച്ച് മോഡ് നിർത്തി (${draft.steps.size} ഘട്ടങ്ങൾ)." else "Teach mode stopped — ${draft.steps.size} step(s) captured. Review and save in Skill Editor."
                return FastPathResult("teach.stop", reply, reply, lang, route = "teach", forceLocalTts = true)
            }
        }
        if (lower in setOf("pause teach mode", "pause teaching")) {
            teachRecorder?.pauseRecording()
            return FastPathResult("teach.pause", "Teach mode paused.", "Teach mode paused.", lang, route = "teach", forceLocalTts = true)
        }
        if (lower in setOf("cancel teach mode", "cancel teaching")) {
            teachRecorder?.cancelRecording()
            return FastPathResult("teach.cancel", "Teach mode cancelled.", "Teach mode cancelled.", lang, route = "teach", forceLocalTts = true)
        }
        if (teachRecorder?.isRecordingOrPaused == true &&
            lower in setOf(
                "that is the variable", "that's the variable", "this is the variable",
                "mark as variable", "mark that as variable", "make that a variable",
                "make that variable", "variable"
            )
        ) {
            val marked = teachRecorder?.markLastTypedAsVariable() == true
            val reply = if (marked) "Marked last typed field as variable." else "No typed field yet to mark as variable."
            return FastPathResult("teach.mark_var", reply, reply, lang, route = "teach", forceLocalTts = true)
        }

        // 0b2. Pending call-provider disambiguation reply ("SIM 1", "SIM 2", "WhatsApp", etc.)
        val activeCallAsk = pendingCallDisambiguation
        if (activeCallAsk != null) {
            pendingCallDisambiguation = null
            if (lower in setOf("cancel", "stop", "nevermind", "never mind", "venda", "വേണ്ട")) {
                return FastPathResult("call.cancelled", "Call cancelled.", "Call cancelled.", lang, route = "call", forceLocalTts = true)
            }
            val executor = callActionExecutor ?: com.kairos.agent.device.CallActionExecutor(context)
            val chosen = executor.matchDisambiguationReply(text, activeCallAsk.second)
            if (chosen != null) {
                val res = executor.placeCallWithOption(activeCallAsk.first, chosen, settings, lang)
                return FastPathResult(
                    toolTag = if (res.ok) "call.disambiguated" else "call.failed",
                    replyText = res.spokenMessage,
                    spokenText = res.spokenMessage,
                    language = lang,
                    route = "call",
                    targetApp = res.appLabel,
                    forceLocalTts = true
                )
            }
        }

        // 0b3. Pending "call <name> and say" follow-up message answer
        val activeCallMsg = pendingCallMessagePrompt
        if (activeCallMsg != null) {
            pendingCallMessagePrompt = null
            if (lower in setOf("cancel", "stop", "nevermind", "never mind", "venda", "വേണ്ട")) {
                return FastPathResult("call.cancelled", "Call cancelled.", "Call cancelled.", lang, route = "call", forceLocalTts = true)
            }
            val executor = callActionExecutor ?: com.kairos.agent.device.CallActionExecutor(context)
            val res = executor.placeCall(
                request = com.kairos.agent.device.CallRequest(
                    target = activeCallMsg.target,
                    callType = if (activeCallMsg.isVideo) com.kairos.agent.device.CallType.VIDEO else com.kairos.agent.device.CallType.VOICE,
                    appHint = activeCallMsg.appHint,
                    simSlotHint = activeCallMsg.simSlotHint,
                    message = text.trim(),
                    speakModeOverride = activeCallMsg.speakModeOverride
                ),
                settings = settings,
                language = lang
            )
            if (res.fallbackChoices.isNotEmpty()) {
                pendingCloudCallFallback = PendingCloudCallFallback(
                    target = res.resolvedName.ifBlank { activeCallMsg.target },
                    appHint = activeCallMsg.appHint,
                    simSlotHint = activeCallMsg.simSlotHint,
                    message = text.trim()
                )
            }
            return FastPathResult(
                toolTag = if (res.ok) "call.speak.dispatched" else "call.speak.failed",
                replyText = res.spokenMessage,
                spokenText = res.spokenMessage,
                language = lang,
                choices = res.fallbackChoices,
                route = "call",
                targetApp = res.appLabel,
                forceLocalTts = true,
                needsMicListen = res.needsMicListen
            )
        }

        // 0b4. Pending Cloud TTS fallback offer ("Use speakerphone" / "Send WhatsApp message")
        val activeCloudFallback = pendingCloudCallFallback
        if (activeCloudFallback != null) {
            pendingCloudCallFallback = null
            if (lower in setOf("cancel", "stop", "no", "nevermind", "never mind", "venda")) {
                return FastPathResult("call.cancelled", "Okay, cancelled.", "Cancelled.", lang, route = "call", forceLocalTts = true)
            }
            if (lower.contains("speaker")) {
                val executor = callActionExecutor ?: com.kairos.agent.device.CallActionExecutor(context)
                val res = executor.placeCall(
                    request = com.kairos.agent.device.CallRequest(
                        target = activeCloudFallback.target,
                        appHint = activeCloudFallback.appHint,
                        simSlotHint = activeCloudFallback.simSlotHint,
                        message = activeCloudFallback.message,
                        speakModeOverride = com.kairos.agent.core.CallSpeakMode.ON_DEVICE_SPEAKERPHONE
                    ),
                    settings = settings,
                    language = lang
                )
                return FastPathResult(
                    toolTag = if (res.ok) "call.fallback_speaker" else "call.failed",
                    replyText = res.spokenMessage,
                    spokenText = res.spokenMessage,
                    language = lang,
                    route = "call",
                    targetApp = res.appLabel,
                    forceLocalTts = true
                )
            }
            if (lower.contains("whatsapp") || lower.contains("message")) {
                val msgText = "send whatsapp message to ${activeCloudFallback.target} saying ${activeCloudFallback.message}"
                val parsed = FastCommandRouter.parse(msgText, lang)
                if (parsed != null) {
                    FastCommandRouter.execute(
                        command = parsed,
                        rawInput = msgText,
                        language = lang,
                        context = context,
                        shizuku = shizukuExecutor,
                        presetRegistry = presetRegistry ?: fallbackPresets,
                        toolRegistry = toolRegistry,
                        voiceMacroStore = voiceMacroStore,
                        onEnableShizukuPref = onEnableShizukuPref,
                        onProgress = onProgress,
                        memoryRepository = memoryRepository
                    )?.let { return it }
                }
            }
        }

        // 0c. Follow-up slot answer for a Teach Mode skill (supports "yes" to approve default example)
        val activeTeachAsk = pendingTeachSlot
        if (activeTeachAsk != null) {
            pendingTeachSlot = null
            if (lower in setOf("cancel", "stop", "nevermind", "never mind", "venda")) {
                return FastPathResult("teach.cancel_slot", "Cancelled skill replay.", "Cancelled.", lang, route = "skill", forceLocalTts = true)
            }
            val isApproveDefault = lower in setOf("yes", "yep", "yeah", "ok", "okay", "sure", "use default", "athe", "അതെ")
            val slotValue = if (isApproveDefault && activeTeachAsk.slot.example.isNotBlank()) {
                activeTeachAsk.slot.example
            } else {
                text
            }
            val filled = activeTeachAsk.collectedSlots + (activeTeachAsk.slot.name to slotValue)
            val replayer = teachReplayer
            if (replayer != null) {
                val runConfirm = "Running ${activeTeachAsk.payload.skillName} for $slotValue"
                onProgress(runConfirm)
                val replayOut = replayer.replay(
                    skill = activeTeachAsk.skill,
                    payload = activeTeachAsk.payload,
                    runtimeSlots = filled,
                    settings = settings,
                    language = lang,
                    allowLlmFallback = false,
                    isStopped = { shizukuExecutor?.isEmergencyStopped == true },
                    onProgress = onProgress
                )
                return formatTeachReplayResult(replayOut, lang, confirmPrefix = runConfirm)
            }
        }

        // 1. Kill switch ALWAYS runs first before any skill or command routing.
        val activePresets = presetRegistry ?: fallbackPresets
        val hasPendingQuestion = pendingTaskManager?.pendingTask?.value?.let { it.isActive() && it.pendingQuestion != null } == true
        val parsedLocal = FastCommandRouter.parse(text, lang)
        val isKill = ShizukuPresetRegistry.isKillSwitch(lower, text)
        if (parsedLocal is ParsedLocalCommand.KillSwitch) {
            val fastCmdResult = FastCommandRouter.execute(
                command = parsedLocal,
                rawInput = text,
                language = lang,
                context = context,
                shizuku = shizukuExecutor,
                presetRegistry = activePresets,
                toolRegistry = toolRegistry,
                voiceMacroStore = voiceMacroStore,
                onEnableShizukuPref = onEnableShizukuPref,
                onProgress = onProgress,
                memoryRepository = memoryRepository
            )
            if (fastCmdResult != null) {
                if (fastCmdResult.controlAction == ControlAction.STOP) {
                    pendingTaskManager?.cancelTask()
                    securityGateManager?.clearAll()
                }
                return fastCmdResult
            }
        }

        // 1a. Phase 6b: Teach Mode fuzzy skill matching runs FIRST (before FastCommandRouter,
        // presets, macros, PendingTaskManager, or any LLM) and logs "SKILL MATCH" on every attempt.
        if (!isKill &&
            !hasPendingQuestion &&
            !PendingTaskManager.isRetryPhrase(text) &&
            !FastCommandRouter.isMemorySaveCommand(text)
        ) {
            val tReplayer = teachReplayer
            if (tReplayer != null) {
                val allSkills = memoryRepository.getAllSkillsSnapshot()
                val taughtMatch = tReplayer.findBestMatchingTeachSkill(allSkills, text)
                if (taughtMatch != null) {
                    val (skill, payload, slots) = taughtMatch
                    val singleVal = slots.values.firstOrNull()?.takeIf { it.isNotBlank() }
                    val runConfirm = if (singleVal != null) {
                        "Running ${payload.skillName} for $singleVal"
                    } else {
                        "Running ${payload.skillName}"
                    }
                    onProgress(runConfirm)
                    val replayOut = tReplayer.replay(
                        skill = skill,
                        payload = payload,
                        runtimeSlots = slots,
                        settings = settings,
                        language = lang,
                        allowLlmFallback = false,
                        isStopped = { shizukuExecutor?.isEmergencyStopped == true },
                        onProgress = onProgress
                    )
                    return formatTeachReplayResult(replayOut, lang, confirmPrefix = if (replayOut is com.kairos.agent.teach.TeachReplayResult.AskUserSlot) "" else runConfirm)
                }
            }
        }

        // 1a-bis. Parameterized Telegram-to-1DM movie automation skill (zero-LLM, guardrailed)
        if (!isKill && !hasPendingQuestion) {
            if (com.kairos.agent.teach.TelegramTo1DmSkill.cachedOptions.isNotEmpty()) {
                if (lower in setOf("cancel", "stop", "nevermind", "never mind")) {
                    com.kairos.agent.teach.TelegramTo1DmSkill.clearCachedOptions()
                    return FastPathResult("skill.download_movie_telegram_1dm.cancelled", "Cancelled movie selection.", "Cancelled.", lang, route = "skill", targetApp = "Telegram", forceLocalTts = true)
                }
                val matchedCached = com.kairos.agent.teach.TelegramTo1DmSkill.matchCachedOption(text)
                val replayer = teachReplayer
                if (matchedCached != null && replayer != null) {
                    onProgress("Selecting cached option #${matchedCached.index}: ${matchedCached.title.take(36)}…")
                    val cachedRes = replayer.runTelegramCachedChoice(
                        option = matchedCached,
                        isStopped = { shizukuExecutor?.isEmergencyStopped == true },
                        onProgress = onProgress
                    )
                    return FastPathResult(
                        toolTag = "skill.download_movie_telegram_1dm.${cachedRes.outcome.wireName}",
                        replyText = cachedRes.summary,
                        spokenText = cachedRes.summary,
                        language = lang,
                        route = "skill",
                        targetApp = "Telegram",
                        forceLocalTts = true
                    )
                }
            }
            val movieSlots = com.kairos.agent.teach.TelegramTo1DmSkill.parseCommand(text)
            if (movieSlots != null) {
                val replayer = teachReplayer
                if (com.kairos.agent.device.AgentAccessibilityService.instance == null) {
                    val msg = "Accessibility Service is off — enable it in Readiness to run Telegram-to-1DM download for \"${movieSlots.query}\"."
                    return FastPathResult(
                        toolTag = "skill.download_movie_telegram_1dm.accessibility_off",
                        replyText = msg,
                        spokenText = msg,
                        language = lang,
                        route = "skill",
                        targetApp = "Telegram",
                        forceLocalTts = true
                    )
                }
                if (replayer == null) {
                    val msg = "Telegram-to-1DM skill runner is not initialized for \"${movieSlots.query}\"."
                    return FastPathResult(
                        toolTag = "skill.download_movie_telegram_1dm.failed",
                        replyText = msg,
                        spokenText = msg,
                        language = lang,
                        route = "skill",
                        targetApp = "Telegram",
                        forceLocalTts = true
                    )
                }
                onProgress("Running download_movie_telegram_1dm for \"${movieSlots.query}\"…")
                val skillRes = replayer.runTelegramTo1Dm(
                    slots = movieSlots,
                    isStopped = { shizukuExecutor?.isEmergencyStopped == true },
                    onProgress = onProgress
                )
                val traceNote = if (skillRes.exportedTracePath.isNotBlank()) " Trace: ${skillRes.exportedTracePath}" else ""
                val statusTag = when (skillRes.outcome) {
                    com.kairos.agent.teach.DownloadMovieOutcome.QUERY_SEND_FAILED -> "QUERY_SEND_FAILED: "
                    com.kairos.agent.teach.DownloadMovieOutcome.TARGET_FILE_NOT_FOUND -> "TARGET_FILE_NOT_FOUND: "
                    com.kairos.agent.teach.DownloadMovieOutcome.FORWARD_SEND_FAILED -> "FORWARD_SEND_FAILED: "
                    com.kairos.agent.teach.DownloadMovieOutcome.PENDING_CHANNEL_APPROVAL -> "PENDING_APPROVAL: "
                    com.kairos.agent.teach.DownloadMovieOutcome.PENDING_1DM_START -> "PENDING_1DM_START: "
                    com.kairos.agent.teach.DownloadMovieOutcome.NEEDS_USER_CHOICE -> "NEEDS_CHOICE: "
                    else -> ""
                }
                val reply = "$statusTag${skillRes.summary}$traceNote"
                return FastPathResult(
                    toolTag = "skill.download_movie_telegram_1dm.${skillRes.outcome.wireName}",
                    replyText = reply,
                    spokenText = "$statusTag${skillRes.summary}",
                    language = lang,
                    route = "skill",
                    targetApp = "Telegram",
                    forceLocalTts = true
                )
            }
        }

        // 1a-ter. Installed AI handoff (Gemini/Claude explicit package targeting; never falls back to browser/search)
        if (!isKill && !hasPendingQuestion) {
            val trimmedLow = text.trim().lowercase(Locale.US)
            val aiTarget = when {
                trimmedLow.startsWith("ask gemini") || trimmedLow == "open gemini" ->
                    com.kairos.agent.skills.AskInstalledAiSkill.TARGET_GEMINI
                trimmedLow.startsWith("ask claude") || trimmedLow == "open claude" ->
                    com.kairos.agent.skills.AskInstalledAiSkill.TARGET_CLAUDE
                else -> null
            }
            if (aiTarget != null) {
                val prompt = text.trim()
                    .replaceFirst(Regex("""^(?:ask|open)\s+(?:gemini|claude)\b[:,\-\s]*(?:to\s+)?""", RegexOption.IGNORE_CASE), "")
                    .trim()
                val res = com.kairos.agent.skills.AskInstalledAiSkill.sendToApp(context, aiTarget, prompt)
                return FastPathResult(
                    toolTag = "frame.ask_ai_app.${res.launchMode}",
                    replyText = res.detail,
                    spokenText = res.detail,
                    language = lang,
                    route = "skill",
                    targetApp = com.kairos.agent.skills.AskInstalledAiSkill.displayName(aiTarget),
                    forceLocalTts = true
                )
            }
        }

        // 1a-quater. Zero-OAuth Email Read / Write / Edit routing (keeps frame.whatsapp_send intact)
        if (!isKill && !hasPendingQuestion) {
            val trimmedLow = text.trim().lowercase(Locale.US)
            val isEmailRead = Regex("""^(?:read|check|show|open)\s+(?:my\s+)?(?:unread\s+)?emails?(?:\s+inbox)?$|^frame\.email_read\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(trimmedLow)
            val isEmailEdit = Regex("""^(?:edit|revise|update)\s+(?:my\s+)?(?:email|mail)(?:\s+draft)?\b|^frame\.email_edit\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(trimmedLow)
            val isEmailWrite = !isEmailEdit && Regex(
                """^(?:compose|write|draft)\s+(?:an?\s+)?(?:email|mail)\b|^frame\.email_(?:write|compose)\b""",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(trimmedLow)
            when {
                isEmailRead -> {
                    val res = com.kairos.agent.skills.EmailSkill.readUnreadOrOpenApp(context)
                    return FastPathResult(
                        toolTag = "frame.email_read",
                        replyText = res.detail,
                        spokenText = res.detail,
                        language = lang,
                        route = "skill",
                        targetApp = "Email",
                        forceLocalTts = true
                    )
                }
                isEmailEdit || isEmailWrite -> {
                    val addr = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""").find(text)?.value.orEmpty()
                    val subjectMatch = Regex("""(?:subject|about)\s*[:\-]?\s*([^.;\n]+)""", RegexOption.IGNORE_CASE).find(text)
                    val subject = subjectMatch?.groupValues?.get(1)?.trim().orEmpty()
                    val bodyMatch = Regex("""(?:saying|body|text|message)\s*[:\-]?\s*(.+)$""", RegexOption.IGNORE_CASE).find(text)
                    val body = bodyMatch?.groupValues?.get(1)?.trim().orEmpty()
                    val res = com.kairos.agent.skills.EmailSkill.composeOrEdit(
                        context = context,
                        to = addr,
                        subject = subject,
                        body = body,
                        isEdit = isEmailEdit
                    )
                    return FastPathResult(
                        toolTag = if (isEmailEdit) "frame.email_edit" else "frame.email_write",
                        replyText = res.detail,
                        spokenText = res.detail,
                        language = lang,
                        route = "skill",
                        targetApp = "Email",
                        forceLocalTts = true
                    )
                }
            }
        }

        // 1a-quinquies. Zero-MediaProjection voice/text screenshot (frame.take_screenshot)
        if (!isKill && !hasPendingQuestion) {
            val trimmedLow = text.trim().lowercase(Locale.US).trimEnd('.', '!', '?')
            val isScreenshotCmd = trimmedLow in setOf(
                "take screenshot", "take a screenshot", "capture screen",
                "capture the screen", "screenshot this", "screenshot", "frame.take_screenshot"
            )
            if (isScreenshotCmd) {
                val a11y = com.kairos.agent.device.AgentAccessibilityService.instance
                val ok = a11y?.takeGlobalScreenshot() == true
                val msg = when {
                    a11y == null -> "Enable Accessibility Service to capture screenshots."
                    ok -> "Screenshot captured"
                    else -> "Screenshot failed."
                }
                com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus(msg)
                return FastPathResult(
                    toolTag = "frame.take_screenshot",
                    replyText = msg,
                    spokenText = msg,
                    language = lang,
                    route = "skill",
                    targetApp = "System",
                    forceLocalTts = true
                )
            }
        }

        // 1a-quinquies-b. Unified Settings-only SerpApi fast-path routes (serapi / google map / nearby / news / explicit frame.serpapi_search)
        if (!isKill && !hasPendingQuestion) {
            val serpIntent = com.kairos.agent.skills.SerpApiClient.resolveSearchIntent(text)
            if (serpIntent != null) {
                val db = runCatching { com.kairos.agent.memory.AgentDb.getInstance(context) }.getOrNull()
                val techDecision = TechniqueRouter.select(text, agentDb = db, isExplicitToolAction = true)
                val serpStartMs = System.currentTimeMillis()
                val res = com.kairos.agent.skills.SerpApiClient(context).search(
                    engine = serpIntent.engine,
                    query = serpIntent.query,
                    location = serpIntent.location
                )
                val badge = res.engineTag()
                val statusSuffix = if (res.ok) "ok" else res.errorCode.ifBlank { "failed" }
                db?.recordRunAsync(
                    userQuery = text,
                    selectedTool = badge,
                    technique = techDecision.technique.label,
                    status = if (res.ok) "ok" else "err",
                    latencyMs = (System.currentTimeMillis() - serpStartMs).coerceAtLeast(1L),
                    detail = if (res.ok) res.summary else statusSuffix
                )
                com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus(
                    "${techDecision.technique.label} · $badge · $statusSuffix"
                )
                return FastPathResult(
                    toolTag = if (res.ok) badge else "$badge.${res.errorCode.ifBlank { "failed" }}",
                    replyText = res.summary,
                    spokenText = res.summary,
                    language = lang,
                    route = "skill",
                    targetApp = badge,
                    forceLocalTts = true,
                    techniqueTag = techDecision.technique.label
                )
            }
        }

        // 1a-sexies. Named protocols, visual scan, multi-playlist Spotify, morning brief & wake-up checker
        if (!isKill && !hasPendingQuestion) {
            val trimmedLow = text.trim().lowercase(Locale.US).trimEnd('.', '!', '?')

            // Named Protocols
            when (trimmedLow) {
                "protocol focus" -> {
                    val res = com.kairos.agent.skills.ProtocolExecutor.executeFocus(context)
                    return FastPathResult(
                        toolTag = "protocol.focus",
                        replyText = res.summary,
                        spokenText = res.summary,
                        language = lang,
                        route = "skill",
                        targetApp = "System",
                        forceLocalTts = true
                    )
                }
                "protocol lockdown" -> {
                    val res = com.kairos.agent.skills.ProtocolExecutor.executeLockdown(context)
                    return FastPathResult(
                        toolTag = "protocol.lockdown",
                        replyText = res.summary,
                        spokenText = res.summary,
                        language = lang,
                        route = "skill",
                        targetApp = "CameraGuard",
                        forceLocalTts = true
                    )
                }
                "protocol stand down" -> {
                    val res = com.kairos.agent.skills.ProtocolExecutor.executeStandDown(context)
                    return FastPathResult(
                        toolTag = "protocol.stand_down",
                        replyText = res.summary,
                        spokenText = res.summary,
                        language = lang,
                        route = "skill",
                        targetApp = "System",
                        forceLocalTts = true
                    )
                }
                "scan this", "analyze screen", "scan screen" -> {
                    val (shotOk, shotMsg) = com.kairos.agent.skills.FrontGestureWatcher.executeTakeScreenshotPath("visual_scan")
                    val a11y = com.kairos.agent.device.AgentAccessibilityService.instance
                    val screenText = a11y?.refreshTreeNow()?.nodes
                        ?.mapNotNull { it.text.trim().takeIf { s -> s.length >= 3 } }
                        ?.distinct()?.take(8)?.joinToString(", ").orEmpty()
                    val summary = if (com.kairos.agent.core.ApiKeyProvider.hasSerpApiKey(context) && screenText.isNotBlank()) {
                        val serp = com.kairos.agent.skills.SerpApiClient(context).search(engine = "google_lens", query = screenText.take(120))
                        if (serp.ok) serp.summary else "$shotMsg. ${serp.summary}"
                    } else if (screenText.isNotBlank()) {
                        "${if (shotOk) "Captured. " else ""}Visible on screen: ${screenText.take(160)}."
                    } else {
                        shotMsg
                    }
                    return FastPathResult(
                        toolTag = "frame.visual_scan",
                        replyText = summary,
                        spokenText = summary,
                        language = lang,
                        route = "skill",
                        targetApp = "System",
                        forceLocalTts = true
                    )
                }
                "list playlists", "list spotify playlists", "my playlists" -> {
                    val summary = com.kairos.agent.skills.SpotifyUriConfig.listPlaylistsSummary(context)
                    return FastPathResult(
                        toolTag = "spotify.list_playlists",
                        replyText = summary,
                        spokenText = summary,
                        language = lang,
                        route = "skill",
                        targetApp = "Spotify",
                        forceLocalTts = true
                    )
                }
            }

            // Dynamic Spotify multi-playlist matching ("play <name>", "play <name> playlist", "switch to <name> music")
            val requestedPlaylist: String? = when {
                trimmedLow.startsWith("switch to ") && trimmedLow.endsWith(" music") ->
                    trimmedLow.removePrefix("switch to ").removeSuffix(" music").trim()
                trimmedLow.startsWith("play ") && trimmedLow.endsWith(" playlist") ->
                    trimmedLow.removePrefix("play ").removeSuffix(" playlist").trim()
                trimmedLow.startsWith("play ") -> {
                    val cand = trimmedLow.removePrefix("play ").trim()
                    if (com.kairos.agent.skills.SpotifyUriConfig.matchSavedPlaylist(context, cand) != null) cand else null
                }
                else -> null
            }
            val isPlayMusic = trimmedLow == "frame.play_music" ||
                requestedPlaylist != null ||
                (trimmedLow.startsWith("play ") && (
                    "music" in trimmedLow || "focus" in trimmedLow || "intense" in trimmedLow ||
                        "workout" in trimmedLow || "spotify" in trimmedLow || "favorite" in trimmedLow
                    ))
            if (isPlayMusic) {
                val queryOrMood = requestedPlaylist ?: when {
                    "alarm" in trimmedLow || "wake" in trimmedLow -> "alarm"
                    "intense" in trimmedLow || "workout" in trimmedLow || "heavy" in trimmedLow -> "intense"
                    "focus" in trimmedLow || "study" in trimmedLow -> "focus"
                    else -> "default"
                }
                val res = com.kairos.agent.skills.SpotifyAutoPlaySkill.play(context, queryOrMood)
                return FastPathResult(
                    toolTag = if (res.ok) "frame.play_music" else "frame.play_music.failed",
                    replyText = res.detail,
                    spokenText = res.detail,
                    language = lang,
                    route = "skill",
                    targetApp = "Spotify",
                    forceLocalTts = true
                )
            }
            if (trimmedLow in setOf("morning brief", "morning summary", "daily brief", "frame.morning_brief")) {
                val res = com.kairos.agent.skills.MorningBriefSkill(context = context).runBrief(
                    settings = settings,
                    autoPlayFocusMusic = true,
                    speakResult = false
                )
                return FastPathResult(
                    toolTag = if (res.ok) "frame.morning_brief" else "frame.morning_brief.failed",
                    replyText = res.spokenText,
                    spokenText = res.spokenText,
                    language = lang,
                    route = "skill",
                    targetApp = "System",
                    forceLocalTts = true
                )
            }
            if (trimmedLow in setOf("start wakeup checker", "wake up checker", "wakeup checker", "test wakeup")) {
                com.kairos.agent.skills.MorningWakeupScheduler.launchNow(context)
                val msg = "Wake-up checker launched."
                return FastPathResult(
                    toolTag = "frame.start_wakeup_checker",
                    replyText = msg,
                    spokenText = msg,
                    language = lang,
                    route = "skill",
                    targetApp = "System",
                    forceLocalTts = true
                )
            }
        }

        // 1b. ZERO-LLM LOCAL-FIRST BYPASS: FastCommandRouter runs BEFORE TaskSpec, Planner,
        // local-only checks, or cloud circuit breakers (covers WhatsApp/SMS/Email direct sends,
        // study_mode, wifi_toggle, hotspot_toggle, force_stop_app, open_activity, create_event, draft_whatsapp).
        if (parsedLocal != null && !hasPendingQuestion) {
            val fastCmdResult = FastCommandRouter.execute(
                command = parsedLocal,
                rawInput = text,
                language = lang,
                context = context,
                shizuku = shizukuExecutor,
                presetRegistry = activePresets,
                toolRegistry = toolRegistry,
                voiceMacroStore = voiceMacroStore,
                onEnableShizukuPref = onEnableShizukuPref,
                onProgress = onProgress,
                memoryRepository = memoryRepository,
                callActionExecutor = callActionExecutor,
                settings = settings,
                onCallDisambiguation = { name, opts ->
                    pendingCallDisambiguation = name to opts
                },
                onCallMessagePrompt = { target, appHint, simSlot, modeOverride, isVideo ->
                    pendingCallMessagePrompt = PendingCallMessagePrompt(target, appHint, simSlot, modeOverride, isVideo)
                },
                onCloudCallFallback = { target, appHint, simSlot, msg ->
                    pendingCloudCallFallback = PendingCloudCallFallback(target, appHint, simSlot, msg)
                }
            )
            if (fastCmdResult != null) {
                if (fastCmdResult.controlAction == ControlAction.STOP) {
                    pendingTaskManager?.cancelTask()
                    securityGateManager?.clearAll()
                    pendingCallDisambiguation = null
                    pendingCallMessagePrompt = null
                    pendingCloudCallFallback = null
                    pendingTeachSlot = null
                }
                return fastCmdResult
            }
        }

        // 1c. Zero-dialog voice message send when command already specifies recipient + app/body.
        // Unquoted control phrases fall through to PendingTaskManager so Kairos asks
        // "Send the words '<phrase>' literally?" instead of silently blocking or sending them.
        if (!hasPendingQuestion &&
            parsedLocal is ParsedLocalCommand.SendMessage &&
            parsedLocal.isVoiceNote &&
            !parsedLocal.contact.isNullOrBlank() &&
            parsedLocal.audioMode != AudioMode.FILE
        ) {
            val brain = agentBrain
            if (brain != null) {
                val contactQuery = parsedLocal.contact
                val matches = com.kairos.agent.device.DeviceIntents.lookupContacts(context, contactQuery)
                if (matches.size <= 1) {
                    val resolvedName = matches.firstOrNull()?.displayName ?: contactQuery
                    val resolvedPhone = matches.firstOrNull()?.phoneNumber.orEmpty()
                    val explicitMode = parsedLocal.audioMode
                    val rawBody = parsedLocal.body?.trim().orEmpty()
                    val isControl = rawBody.isNotEmpty() && VoiceMessageSender.isControlPhrase(rawBody)
                    val isQuoted = rawBody.isNotEmpty() && PendingTaskManager.hasExplicitQuotesAround(text, rawBody)
                    // Missing text or unquoted control phrase falls through to PendingTaskManager.
                    if ((explicitMode != AudioMode.RECORD_NOW && rawBody.isEmpty()) ||
                        (explicitMode != AudioMode.RECORD_NOW && isControl && !isQuoted)
                    ) {
                        // fall through to step 5 (PendingTaskManager)
                    } else {
                        val mode = explicitMode ?: AudioMode.TTS_TEXT
                        val payloadErr = if (mode == AudioMode.TTS_TEXT) {
                            VoiceMessageSender.validateOutgoingTranscript(rawBody, allowLiteralControl = isQuoted)
                        } else {
                            null
                        }
                        if (payloadErr != null) {
                            return FastPathResult(
                                toolTag = "send_voice_message.blocked",
                                replyText = payloadErr,
                                spokenText = "Blocked voice message due to invalid text payload.",
                                language = lang,
                                route = "fast_voice",
                                targetApp = parsedLocal.channel,
                                forceLocalTts = true
                            )
                        }
                        val slots = buildMap {
                            put("app", SlotValue(parsedLocal.channel, SlotSource.USER_TEXT))
                            put("contact", SlotValue(resolvedName, if (matches.size == 1) SlotSource.CONTACT_LOOKUP else SlotSource.USER_TEXT))
                            if (resolvedPhone.isNotBlank()) {
                                put("phone", SlotValue(resolvedPhone, SlotSource.CONTACT_LOOKUP))
                            }
                            put("audioMode", SlotValue(mode.wireName, if (explicitMode != null) SlotSource.USER_TEXT else SlotSource.BEST_GUESS))
                            if (rawBody.isNotBlank()) {
                                put("text", SlotValue(rawBody, SlotSource.USER_TEXT))
                            }
                            if (isQuoted && isControl) {
                                put("allowLiteral", SlotValue("true", SlotSource.USER_TEXT))
                            }
                        }
                        val directTask = PendingTask(
                            intent = FrameIntent.SEND_VOICE_MESSAGE,
                            state = PendingState.EXECUTING,
                            originalText = text,
                            language = lang,
                            slots = slots
                        )
                        val res = brain.executePendingTask(
                            task = directTask,
                            settings = settings,
                            assumptionPrefix = null,
                            onProgress = onProgress
                        )
                        if (isFailedOutcome(res.toolTag)) {
                            pendingTaskManager?.recordFailedTask(directTask)
                        }
                        return res.copy(route = "fast_voice", forceLocalTts = true)
                    }
                }
            }
        }

        // 1d. Remaining Shizuku presets (shizuku_status, key_event, tap_xy, swipe_screen, text_input, screenshot_raw)
        if (isKill || !hasPendingQuestion) {
            val presetResult = activePresets.matchAndExecute(
                rawInput = text,
                detectedLanguage = lang,
                shizuku = shizukuExecutor,
                toolRegistry = toolRegistry,
                onEnableShizukuPref = onEnableShizukuPref
            )
            if (presetResult != null) {
                if (presetResult.controlAction == ControlAction.STOP) {
                    pendingTaskManager?.cancelTask()
                    securityGateManager?.clearAll()
                }
                return presetResult
            }

            // 1b. Persistent zero-LLM Voice Macros (chained preset execution)
            val macro = voiceMacroStore?.findMatch(text)
            if (macro != null) {
                val results = mutableListOf<String>()
                var executed = 0
                for (step in macro.steps) {
                    onProgress("Macro \"${macro.triggerPhrase}\": $step")
                    val stepRes = activePresets.matchAndExecute(
                        rawInput = step,
                        detectedLanguage = lang,
                        shizuku = shizukuExecutor,
                        toolRegistry = toolRegistry,
                        onEnableShizukuPref = onEnableShizukuPref
                    )
                    if (stepRes != null) {
                        executed++
                        results.add(stepRes.replyText)
                    } else {
                        results.add("skipped($step)")
                    }
                }
                val summary = if (isMl) {
                    "മാക്രോ \"${macro.triggerPhrase}\" പൂർത്തിയായി ($executed/${macro.steps.size})."
                } else {
                    "Macro \"${macro.triggerPhrase}\" ran $executed/${macro.steps.size}: ${results.joinToString("; ")}"
                }
                DebugLog.info("FastPath", summary)
                return FastPathResult(
                    toolTag = "macro.${macro.id}",
                    replyText = summary,
                    spokenText = if (isMl) summary else "Ran ${macro.triggerPhrase} ($executed of ${macro.steps.size} steps).",
                    language = lang,
                    route = "macro",
                    forceLocalTts = true
                )
            }

            // 1e. Auto-promoted local automations (Teach Mode skills already checked first in 1a)
            if (!isKill && !FastCommandRouter.isMemorySaveCommand(text)) {
                val allSkills = memoryRepository.getAllSkillsSnapshot()
                val reg = toolRegistry
                if (reg != null) {
                    val promotedMatch = AutomationLearner.findMatchingSkill(allSkills, text)
                    if (promotedMatch != null) {
                        val (promoted, slots) = promotedMatch
                        val replay = AutomationLearner.replaySkill(
                            skill = promoted,
                            toolRegistry = reg,
                            runtimeSlots = slots,
                            isStopped = { shizukuExecutor?.isEmergencyStopped == true },
                            onProgress = onProgress
                        )
                        memoryRepository.recordSkillOutcome(promoted, replay.ok)
                        if (replay.ok) {
                            val reply = if (isMl) {
                                "ലോക്കൽ ഓട്ടോമേഷൻ പൂർത്തിയായി (${replay.executedSteps}/${replay.totalSteps} ഘട്ടം, API കോളുകൾ ഇല്ല)."
                            } else {
                                "Ran learned automation (${replay.executedSteps}/${replay.totalSteps} step(s), 0 API calls). ${replay.lastDetail}".trim()
                            }
                            val spoken = if (isMl) {
                                "ലോക്കൽ ഓട്ടോമേഷൻ പൂർത്തിയായി."
                            } else {
                                "Done locally via learned automation."
                            }
                            return FastPathResult(
                                toolTag = "automation.replay",
                                replyText = reply,
                                spokenText = spoken,
                                language = lang,
                                route = "local_auto",
                                forceLocalTts = true
                            )
                        } else {
                            DebugLog.warn("FastPath", "Learned automation \"${promoted.intentKey}\" failed (${replay.lastDetail}); falling back to normal routing.")
                        }
                    }
                }
            }
        }

        // 2. Local Audit Log readout ("what did you just do" / "last action") — zero LLM/cloud TTS
        if (lower.contains("what did you just do") || lower.contains("last action") ||
            text.contains("അവസാന പ്രവർത്തനം")
        ) {
            val summary = actionAuditLog?.latestSpokenSummary(lang)
                ?: if (isMl) "ഇതുവരെ പ്രവർത്തനങ്ങളൊന്നുമില്ല." else "No actions recorded yet."
            return FastPathResult("audit.last_action", summary, summary, lang, route = "local", forceLocalTts = true)
        }

        // 3. Instant local timer (zero LLM)
        if (!hasPendingQuestion && (lower.startsWith("set timer ") || lower.startsWith("set a timer ") || lower.startsWith("timer "))) {
            val sec = PendingTaskManager.parseDurationSeconds(text)
            if (sec != null && sec > 0) {
                val ok = com.kairos.agent.device.DeviceIntents.setTimer(context, sec, "Kairos Timer")
                val reply = if (ok) {
                    if (isMl) "$sec സെക്കൻഡ് ടൈമർ വച്ചു." else "Timer set for ${sec}s."
                } else {
                    if (isMl) "ടൈമർ വയ്ക്കാൻ കഴിഞ്ഞില്ല." else "Couldn't set timer."
                }
                return FastPathResult("preset.set_timer", reply, reply, lang, route = "preset", forceLocalTts = true)
            }
        }

        // 4. Local-Only Mode check before any LLM/cloud path
        // (Allow explicit memory, presence, diagnostics, direct call, greetings below)

        // 5. Phase 5d Task State + Slot Filling (deterministic frames run EVEN when Local Only
        // is ON or all cloud LLMs are cooling down; AppContainer gates only the optional LLM extractor).
        val ptm = pendingTaskManager
        if (ptm != null) {
            val activePending = ptm.pendingTask.value?.takeIf { it.isActive() }
            val isExplicitMemoryCmd = activePending == null && (
                FastCommandRouter.isMemorySaveCommand(text) ||
                    lower.startsWith("forget ") || lower.startsWith("pin ") ||
                    lower == "new chat" || lower == "clear chat" ||
                    lower.contains("why did you say")
                )
            if (!isExplicitMemoryCmd) {
                when (val decision = ptm.handleInput(text, lang, isAnswerChip = isAnswerChip)) {
                    is DialogDecision.Ask -> {
                        return FastPathResult(
                            toolTag = "dialog.ask(${decision.question.slotKey})",
                            replyText = decision.replyText,
                            spokenText = decision.replyText,
                            language = lang,
                            choices = decision.question.options,
                            route = "dialog"
                        )
                    }
                    is DialogDecision.Cancelled -> {
                        return FastPathResult("dialog.cancel", decision.replyText, decision.replyText, lang, route = "dialog", forceLocalTts = true)
                    }
                    is DialogDecision.NothingPending -> {
                        return FastPathResult("dialog.none", decision.replyText, decision.replyText, lang, route = "dialog", forceLocalTts = true)
                    }
                    is DialogDecision.MissingReport -> {
                        return FastPathResult("dialog.missing", decision.replyText, decision.replyText, lang, route = "dialog", forceLocalTts = true)
                    }
                    is DialogDecision.Run -> {
                        if (decision.task.intent == FrameIntent.SEND_VOICE_MESSAGE &&
                            AudioMode.fromString(decision.task.slot("audioMode")) == AudioMode.FILE &&
                            !decision.task.hasSlot("fileUri")
                        ) {
                            val prompt = if (isMl) "അയയ്ക്കാൻ ഒരു ഓഡിയോ ഫയൽ തിരഞ്ഞെടുക്കുക." else "Choose an audio file to send."
                            return FastPathResult("voice_msg.pick_file", prompt, prompt, lang, route = "dialog", forceLocalTts = true)
                        }
                        val brain = agentBrain
                        if (brain != null) {
                            ptm.markExecuting(decision.task.id)
                            return try {
                                val res = brain.executePendingTask(
                                    task = decision.task,
                                    settings = settings,
                                    assumptionPrefix = decision.assumptionNote,
                                    onProgress = onProgress
                                )
                                if (isFailedOutcome(res.toolTag)) {
                                    ptm.markFailed(decision.task.id)
                                } else {
                                    ptm.markDone(decision.task.id)
                                }
                                res
                            } catch (t: Throwable) {
                                ptm.markFailed(decision.task.id)
                                throw t
                            }
                        }
                    }
                    DialogDecision.PassThrough -> Unit
                }
            }
        }

        // 6. New chat
        if (lower == "new chat" || lower == "clear chat" || text.contains("പുതിയ ചാറ്റ്")) {
            memoryRepository.workingMemory.clear()
            val reply = if (isMl) "പുതിയ ചാറ്റ് തുടങ്ങി. വർക്കിംഗ് മെമ്മറി മായ്ച്ചു." else "New chat started. Working memory cleared."
            return FastPathResult("memory.working_clear", reply, reply, lang, route = "local", forceLocalTts = true)
        }

        // 7. "Why did you say that?"
        if (lower.contains("why did you say") || lower.contains("what memory did you use")) {
            val trace = memoryRepository.lastRecallTrace.value
            val reply = if (trace == null || (trace.factsUsed.isEmpty() && trace.episodesUsed.isEmpty())) {
                "No stored facts were used in the last reply."
            } else {
                val names = trace.factsUsed.take(4).joinToString(", ") { "${it.key}=${it.value}" }
                "Last recall used ${trace.factsUsed.size} fact(s): $names."
            }
            return FastPathResult("memory.why", reply, reply, lang, route = "local", forceLocalTts = true)
        }

        // 8. Forget everything
        if (lower == "forget everything" || lower == "clear all memory" || text.contains("എല്ലാം മറക്കുക")) {
            awaitingForgetAllConfirm = true
            val reply = if (isMl) {
                "എല്ലാ ഓർമ്മകളും സ്ഥിരമായി മായ്ക്കണോ? 'അതെ' അല്ലെങ്കിൽ 'വേണ്ട' എന്ന് പറയുക."
            } else {
                "Erase all saved memory permanently? Yes to proceed, no to keep it."
            }
            return FastPathResult("memory.confirm_clear", reply, reply, lang, route = "local", forceLocalTts = true)
        }

        // 9. Pin this
        if (lower == "pin this" || lower == "pin that" || lower.startsWith("pin ")) {
            val target = memoryRepository.pinLatestFact()
            val reply = if (target != null) {
                if (isMl) "പിൻ ചെയ്തു: ${target.key} = ${target.value}." else "Pinned: ${target.key} = ${target.value}."
            } else {
                if (isMl) "പിൻ ചെയ്യാൻ ഓർമ്മകൾ ഒന്നുമില്ല." else "No saved fact to pin yet."
            }
            return FastPathResult("memory.pin", reply, reply, lang, route = "local", forceLocalTts = true)
        }

        // 10. Remember / Save (delegates to URL-safe multi-pair parser + persistence read-back verification)
        if (FastCommandRouter.isMemorySaveCommand(text)) {
            val pairs = FastCommandRouter.extractMemoryPairs(text)
            if (pairs.isNotEmpty()) {
                val res = FastCommandRouter.execute(
                    command = ParsedLocalCommand.MemoryRemember(pairs),
                    rawInput = text,
                    language = lang,
                    context = context,
                    shizuku = shizukuExecutor,
                    presetRegistry = activePresets,
                    toolRegistry = toolRegistry,
                    voiceMacroStore = voiceMacroStore,
                    onEnableShizukuPref = onEnableShizukuPref,
                    onProgress = onProgress,
                    memoryRepository = memoryRepository
                )
                if (res != null) return res
            }
        }

        // 11. Forget <query>
        val forgetBody = extractAfterPrefix(
            text,
            listOf("forget about ", "forget ", "delete memory ", "marakkuka ", "മറക്കുക ")
        )
        if (forgetBody != null) {
            val removed = memoryRepository.forgetMatching(forgetBody)
            val reply = if (removed > 0) {
                if (isMl) "$forgetBody മറന്നു ($removed)." else "Forgot $removed matching note(s) for \"$forgetBody\"."
            } else {
                if (isMl) "\"$forgetBody\" ഓർമ്മയിൽ ഇല്ല." else "Nothing matched \"$forgetBody\" in memory."
            }
            return FastPathResult("memory.forget", reply, reply, lang, route = "local", forceLocalTts = true)
        }

        // 12. Recall
        val recallBody = extractAfterPrefix(
            text,
            listOf("what do you remember about ", "what do you know about ", "recall ", "do you remember ")
        )
        if (recallBody != null) {
            val trace = memoryRepository.retrieveForPrompt(recallBody)
            val reply = if (trace.factsUsed.isEmpty()) {
                if (isMl) "\"$recallBody\" നെക്കുറിച്ച് എനിക്കൊന്നും അറിയില്ല." else "I don't have anything saved about \"$recallBody\"."
            } else {
                val summary = trace.factsUsed.take(4).joinToString("; ") { "${it.key}: ${it.value}" }
                if (isMl) "ഓർമ്മയിലുള്ളത്: $summary." else "Here's what I remember: $summary."
            }
            return FastPathResult("memory.recall", reply, reply, lang, route = "local", forceLocalTts = true)
        }

        // 13. Pause / Resume / Briefings / Diagnostics
        if (lower in setOf("pause", "sleep", "stop listening", "mute mic") || text.contains("വിശ്രമിക്കൂ")) {
            val reply = if (isMl) "ശ്രദ്ധ താൽക്കാലികമായി നിർത്തി." else "Paused listening."
            return FastPathResult("presence.pause", reply, reply, lang, ControlAction.PAUSE, route = "local", forceLocalTts = true)
        }
        if (lower in setOf("resume", "wake", "wake up", "start listening", "listen")) {
            val reply = if (isMl) "ഞാൻ കേൾക്കുന്നുണ്ട്." else "Listening."
            return FastPathResult("presence.resume", reply, reply, lang, ControlAction.RESUME, route = "local", forceLocalTts = true)
        }
        if (lower.contains("good morning") || lower.contains("morning briefing") || text.contains("സുപ്രഭാതം")) {
            val brief = com.kairos.agent.proactive.Briefings.buildMorningBriefing(context, rateLimitManager)
            val spoken = if (isMl) "സുപ്രഭാതം. സംഗ്രഹം സ്ക്രീനിലുണ്ട്." else brief
            return FastPathResult("briefing.morning", brief, spoken, lang, route = "local", forceLocalTts = true)
        }
        if (lower.contains("anything important") || lower.contains("triage") || lower.contains("unread notifications")) {
            val triage = com.kairos.agent.proactive.Briefings.buildNotificationTriage()
            return FastPathResult("notifications.triage", triage, triage, lang, route = "local", forceLocalTts = true)
        }
        if (lower == "focus mode" || lower == "enable focus mode") {
            val reply = if (isMl) "ഫോക്കസ് മോഡ് സജീവമാക്കി." else "Focus mode ready. Open Routines to schedule or customize it."
            return FastPathResult("routine.focus", reply, reply, lang, route = "local", forceLocalTts = true)
        }
        if (lower.contains("diagnostic") || lower.contains("status") || text.contains("പരിശോധന")) {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val batteryPct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val rl = rateLimitManager.summary()
            val full = if (isMl) {
                "ബാറ്ററി $batteryPct%. മൈക്ക്: ${if (listenerRunning) "സജീവം" else "നിശ്ചലം"}. ക്വോട്ട: $rl."
            } else {
                "Battery $batteryPct%. Mic: ${if (listenerRunning) "live" else "standby"}. Rate limit: $rl."
            }
            return FastPathResult("system.diagnostics", full, full, lang, route = "local", forceLocalTts = true)
        }

        // 14. Direct Call via Universal CallActionExecutor (NO ACTION_DIAL fallback when CALL_PHONE granted)
        val callTarget = extractAfterPrefix(text, listOf("call ", "dial ", "phone "))
        if (callTarget != null) {
            val (cleanTarget, appHint, simSlot) = FastCommandRouter.parseCallTargetAndApp(callTarget)
            val executor = callActionExecutor ?: com.kairos.agent.device.CallActionExecutor(context)
            val callRes = executor.placeCall(
                request = com.kairos.agent.device.CallRequest(
                    target = cleanTarget,
                    callType = com.kairos.agent.device.CallType.VOICE,
                    appHint = appHint,
                    simSlotHint = simSlot
                ),
                settings = settings,
                language = lang
            )
            if (callRes.ambiguousOptions.isNotEmpty()) {
                pendingCallDisambiguation = callRes.resolvedName.ifBlank { cleanTarget } to callRes.ambiguousOptions
            }
            return FastPathResult(
                toolTag = if (callRes.ok) "device.call" else if (callRes.ambiguousOptions.isNotEmpty()) "device.call.disambiguate" else "device.call.failed",
                replyText = callRes.spokenMessage,
                spokenText = callRes.spokenMessage,
                language = lang,
                choices = callRes.ambiguousOptions.map { it.label }.distinct(),
                route = "call",
                targetApp = callRes.appLabel,
                forceLocalTts = true,
                needsMicListen = callRes.needsMicListen
            )
        }

        // 15. Greetings
        if (lower in setOf("hi", "hello", "hey", "hey kairos", "kairos") ||
            text.contains("ഹായ്") || text.contains("നമസ്കാരം")
        ) {
            val useName = Persona.shouldUseUserName()
            val reply = if (isMl) {
                if (useName) "തയ്യാറാണ്, ${com.kairos.agent.core.AgentConfig.USER_NAME}. എന്താണ് വേണ്ടത്?" else "തയ്യാറാണ്. എന്താണ് വേണ്ടത്?"
            } else {
                if (useName) "Online, ${com.kairos.agent.core.AgentConfig.USER_NAME}. At your service." else "At your service. What do we need?"
            }
            return FastPathResult("presence.greet", reply, reply, lang, route = "local", forceLocalTts = true)
        }

        // Safety net: never block send_message / voice_note / study_mode with local_only.blocked or circuit_breaker.busy
        if (FastCommandRouter.isProtectedAction(text)) {
            val protectedCmd = FastCommandRouter.parse(text, lang)
            if (protectedCmd != null) {
                val res = FastCommandRouter.execute(
                    command = protectedCmd,
                    rawInput = text,
                    language = lang,
                    context = context,
                    shizuku = shizukuExecutor,
                    presetRegistry = activePresets,
                    toolRegistry = toolRegistry,
                    voiceMacroStore = voiceMacroStore,
                    onEnableShizukuPref = onEnableShizukuPref,
                    onProgress = onProgress,
                    memoryRepository = memoryRepository
                )
                if (res != null) return res
            }
            val msg = if (isMl) {
                "സന്ദേശം അയയ്ക്കാൻ സ്വീകർത്താവും ഉള്ളടക്കവും വ്യക്തമാക്കുക (ഉദാ: send whatsapp to Rahul saying hi)."
            } else {
                "Tell me who and what to send (e.g. \"send WhatsApp to Rahul saying hi\")."
            }
            return FastPathResult("fast_cmd.needs_slot", msg, msg, lang, route = "fast_cmd", forceLocalTts = true)
        }

        // 15b. Honest open-app fallback for multi-step downloads when Local Only or all LLMs are cooling down
        val downloadReq = GoalEngine.parseDownloadFromApp(text)
        if (downloadReq != null && (settings.localOnlyMode || rateLimitManager.areAllConfiguredLlmsBlocked(settings))) {
            val (item, appLabel) = downloadReq
            val apps = AppMatcher.listLaunchableApps(context)
            val match = AppMatcher.match(appLabel, apps)
            val opened = if (match is AppMatchResult.Exact) {
                com.kairos.agent.device.DeviceIntents.openApp(context, match.app.packageName)
            } else {
                false
            }
            val reply = if (opened) {
                if (isMl) {
                    "$appLabel മാത്രം തുറന്നു. \"$item\" തിരയലും ഡൗൺലോഡും പൂർത്തിയാക്കിയില്ല."
                } else {
                    "Opened $appLabel only — search and download steps for \"$item\" were not completed."
                }
            } else {
                if (isMl) {
                    "$appLabel തുറക്കാൻ കഴിഞ്ഞില്ല; \"$item\" ഡൗൺലോഡ് ചെയ്തില്ല."
                } else {
                    "Could not open $appLabel; download for \"$item\" was not started."
                }
            }
            return FastPathResult(
                toolTag = if (opened) "download.opened_app_only" else "download.failed",
                replyText = reply,
                spokenText = if (opened && !isMl) "Opened $appLabel only. Download steps were not completed." else reply,
                language = lang,
                route = "local",
                targetApp = appLabel,
                forceLocalTts = true
            )
        }

        // 16. Local-Only Mode guard (never call cloud LLM or gemini_tts)
        if (settings.localOnlyMode) {
            val reply = if (isMl) {
                "ലോക്കൽ മോഡ് സജീവമാണ്. ലോക്കൽ കമാൻഡുകൾ തയ്യാറാണ്."
            } else {
                "Local-only mode active. Direct device controls are ready."
            }
            return FastPathResult("local_only.blocked", reply, reply, lang, route = "local", forceLocalTts = true)
        }

        // 17. Rate-limit circuit breaker: try optional loopback fallback once before returning busy
        if (rateLimitManager.areAllConfiguredLlmsBlocked(settings)) {
            val brain = agentBrain
            if (brain != null && settings.isLocalLlmConfigured()) {
                onProgress("Cloud AI cooling down · routing to local fallback…")
                val localOut = brain.providerChain.askLocalLoopbackFallback(text, lang, settings)
                if (localOut is TextChatOutcome.Reply) {
                    val spoken = com.kairos.agent.voice.TtsChain.trimToWordLimit(
                        localOut.content,
                        com.kairos.agent.core.AgentConfig.MAX_SPOKEN_WORDS
                    )
                    return FastPathResult(
                        toolTag = "brain.local_loopback",
                        replyText = localOut.content,
                        spokenText = spoken,
                        language = lang,
                        route = "local_llm",
                        forceLocalTts = true
                    )
                }
            }
            val msg = "Cloud AI cooling down; local commands remain active."
            return FastPathResult("circuit_breaker.busy", msg, msg, "en", route = "circuit_breaker", forceLocalTts = true)
        }

        // 18. Cloud Agent Brain
        val brain = agentBrain
        if (brain != null) {
            val hasAnyCloudKey = settings.groqApiKey.isNotBlank() ||
                settings.geminiApiKey.isNotBlank() ||
                settings.openRouterApiKey.isNotBlank()
            if (!hasAnyCloudKey && settings.isLocalLlmConfigured()) {
                onProgress("Querying local loopback LLM…")
                val localOut = brain.providerChain.askLocalLoopbackFallback(text, lang, settings)
                if (localOut is TextChatOutcome.Reply) {
                    val spoken = com.kairos.agent.voice.TtsChain.trimToWordLimit(
                        localOut.content,
                        com.kairos.agent.core.AgentConfig.MAX_SPOKEN_WORDS
                    )
                    return FastPathResult(
                        toolTag = "brain.local_loopback",
                        replyText = localOut.content,
                        spokenText = spoken,
                        language = lang,
                        route = "local_llm",
                        forceLocalTts = true
                    )
                }
            }
            return brain.handleQuery(userText = text, language = lang, settings = settings, onProgress = onProgress)
                .copy(route = "cloud_brain")
        }
        val fallback = if (isMl) {
            "Agent brain സജ്ജമല്ല. Settings-ൽ API keyയും model-ഉം പരിശോധിക്കുക."
        } else {
            "Agent brain isn't ready yet. Check your API key and text model in Settings."
        }
        return FastPathResult("brain.unavailable", fallback, fallback, lang, route = "local", forceLocalTts = true)
    }

    private fun isFailedOutcome(toolTag: String): Boolean =
        toolTag.endsWith(".failed") ||
            toolTag.endsWith(".blocked") ||
            toolTag.endsWith(".unconfirmed") ||
            toolTag.endsWith(".miss")

    private fun formatTeachReplayResult(
        out: com.kairos.agent.teach.TeachReplayResult,
        lang: String,
        confirmPrefix: String = ""
    ): FastPathResult {
        val isMl = lang == "ml"
        val prefix = if (confirmPrefix.isNotBlank() && !isMl) "$confirmPrefix. " else ""
        return when (out) {
            is com.kairos.agent.teach.TeachReplayResult.Done -> {
                val repairedNote = if (out.repairedCount > 0) " (repaired ${out.repairedCount} selector)" else ""
                val msg = if (isMl) {
                    "\"${out.skillName}\" പൂർത്തിയായി (${out.stepsCompleted}/${out.totalSteps})."
                } else {
                    "${prefix}Done: \"${out.skillName}\" (${out.stepsCompleted}/${out.totalSteps} steps)$repairedNote."
                }
                FastPathResult("teach.replay.done", msg, msg, lang, route = "skill", forceLocalTts = true)
            }
            is com.kairos.agent.teach.TeachReplayResult.PartlyDone -> {
                val msg = "${prefix}Partly done: \"${out.skillName}\" (${out.stepsCompleted}/${out.totalSteps}) — ${out.reason}"
                FastPathResult("teach.replay.partly", msg, msg, lang, route = "skill", forceLocalTts = true)
            }
            is com.kairos.agent.teach.TeachReplayResult.FailedAtStep -> {
                val msg = "${prefix}Failed at step ${out.failedStepIndex}/${out.totalSteps} of \"${out.skillName}\": ${out.reason}"
                FastPathResult("teach.replay.failed", msg, msg, lang, route = "skill", forceLocalTts = true)
            }
            is com.kairos.agent.teach.TeachReplayResult.AskUserSlot -> {
                pendingTeachSlot = out
                val prompt = if (isMl) out.slot.promptMl else out.slot.promptEn
                val choices = if (out.slot.example.isNotBlank()) listOf("Yes (${out.slot.example})", "Cancel") else listOf("Cancel")
                FastPathResult(
                    toolTag = "teach.ask(${out.slot.name})",
                    replyText = prompt,
                    spokenText = prompt,
                    language = lang,
                    choices = choices,
                    route = "skill",
                    forceLocalTts = true,
                    needsMicListen = true
                )
            }
        }
    }

    private fun extractAfterPrefix(raw: String, prefixes: List<String>): String? {
        val trimmed = raw.trim().trimEnd('.', '!', '?')
        val lower = trimmed.lowercase()
        for (prefix in prefixes) {
            if (lower.startsWith(prefix)) {
                return trimmed.substring(prefix.length).trim().takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    private fun splitFactPair(body: String): Pair<String, String> {
        val handleMatch = Regex("""(@[A-Za-z0-9_]{3,})""").find(body)
        if (handleMatch != null) {
            val handle = handleMatch.value
            val label = body.replace(handle, "").replace(Regex("[:=-]+"), " ").trim()
            return (label.ifBlank { "handle" }.take(28)) to handle
        }
        return when {
            "=" in body -> body.substringBefore("=").trim() to body.substringAfter("=").trim()
            " is " in body.lowercase() -> {
                val idx = body.lowercase().indexOf(" is ")
                body.substring(0, idx).trim() to body.substring(idx + 4).trim()
            }
            else -> body.take(28).trim() to body.trim()
        }
    }

    private fun inferCategory(key: String, value: String): String {
        val s = "$key $value".lowercase()
        return when {
            listOf("amma", "mother", "mom", "appa", "dad", "father", "sister", "brother", "friend").any { it in s } ->
                MemoryCategories.PEOPLE
            listOf("music", "app", "prefer", "favourite", "favorite", "theme").any { it in s } ->
                MemoryCategories.PREFERENCES
            listOf("wake", "sleep", "morning", "night", "routine").any { it in s } ->
                MemoryCategories.ROUTINES
            listOf("home", "office", "place", "city").any { it in s } ->
                MemoryCategories.PLACES
            else -> MemoryCategories.NOTES
        }
    }
}
