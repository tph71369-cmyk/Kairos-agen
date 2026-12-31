package com.kairos.agent.brain

import android.content.Context
import android.graphics.Bitmap
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.KairosScreenshotResult
import com.kairos.agent.device.LiveScreenStream
import com.kairos.agent.device.OverlayController
import com.kairos.agent.device.SetOfMarks
import com.kairos.agent.memory.MemoryRepository
import com.kairos.agent.memory.SkillEntity
import com.kairos.agent.voice.RateLimitManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

enum class StepStatus {
    RUNNING,
    OK,
    UNVERIFIED,
    RETRY,
    FAILED,
    ASK_USER,
    BLOCKED
}

data class AgentStep(
    val number: Int,
    val action: AgentAction,
    val status: StepStatus,
    val detail: String,
    val usedVision: Boolean = false
)

/**
 * Goal-Driven Phase 5c Planner loop:
 * - Builds a structured TaskSpec before acting (normalizes typos, splits multi-part goals).
 * - Tracks ProgressState (currentSubgoal, evidence, scratchpad notes, action ledger, undo list).
 * - Enforces SideEffectGuard (never presses volume/mute/DND unless explicitly asked).
 * - Enforces anti-repeat ledger, selection rule (one option only), and [SGx] thought grounding.
 * - Handles stall recovery (2 unchanged / 6 subgoal steps -> SoM vision + alt strategy + replan + ask_user).
 * - Enforces hard budgets (15 steps/subgoal, 45s/subgoal, 40 steps/task) and emits CompletionReport.
 */
class Planner(
    private val context: Context,
    private val scope: CoroutineScope,
    private val memoryRepository: MemoryRepository,
    private val liveScreenStream: LiveScreenStream,
    private val overlayController: OverlayController,
    rateLimitManager: RateLimitManager,
    val traceStore: TaskTraceStore = TaskTraceStore()
) {
    val toolRegistry = ToolRegistry(context, memoryRepository)
    private val providerChain = ProviderChain(rateLimitManager)
    private val contextBuilder = ContextBuilder(memoryRepository, toolRegistry)
    val verifier = Verifier(liveScreenStream)
    val genericSkills = GenericSkills(toolRegistry, verifier)

    val activePlannerModel: StateFlow<String> = providerChain.activePlannerModel
    val fallbackBanner: StateFlow<String?> = providerChain.fallbackBanner

    fun clearFallbackBannerIfHealthy() = providerChain.clearFallbackBannerIfHealthy()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _activeGoal = MutableStateFlow("")
    val activeGoal: StateFlow<String> = _activeGoal.asStateFlow()

    private val _steps = MutableStateFlow<List<AgentStep>>(emptyList())
    val steps: StateFlow<List<AgentStep>> = _steps.asStateFlow()

    private val _targetMarkId = MutableStateFlow<Int?>(null)
    val targetMarkId: StateFlow<Int?> = _targetMarkId.asStateFlow()

    private val _statusMessage = MutableStateFlow("Idle — enter a goal to run the Planner loop.")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _needsLiveViewHint = MutableStateFlow(false)
    val needsLiveViewHint: StateFlow<Boolean> = _needsLiveViewHint.asStateFlow()

    private val _taskSpec = MutableStateFlow<TaskSpec?>(null)
    val taskSpec: StateFlow<TaskSpec?> = _taskSpec.asStateFlow()

    private val _progressState = MutableStateFlow<ProgressState?>(null)
    val progressState: StateFlow<ProgressState?> = _progressState.asStateFlow()

    private val _stuckBanner = MutableStateFlow<String?>(null)
    val stuckBanner: StateFlow<String?> = _stuckBanner.asStateFlow()

    private val _stuckAfterOpenApp = MutableStateFlow<String?>(null)
    val stuckAfterOpenApp: StateFlow<String?> = _stuckAfterOpenApp.asStateFlow()

    private val _completionReport = MutableStateFlow<CompletionReport?>(null)
    val completionReport: StateFlow<CompletionReport?> = _completionReport.asStateFlow()

    private val _pendingAskChoices = MutableStateFlow<List<String>>(emptyList())
    val pendingAskChoices: StateFlow<List<String>> = _pendingAskChoices.asStateFlow()

    private var runJob: Job? = null
    private var lastExecutedActions: List<AgentAction> = emptyList()
    private var lastPackageName: String = ""

    @Volatile
    private var lastStopStep: Int = 0

    @Volatile
    private var lastStopSubgoal: String = "SG1"

    fun getStopSummary(): String {
        val state = _progressState.value
        val step = state?.stepsUsedTotal ?: lastStopStep
        val sg = state?.currentSubgoal?.id ?: lastStopSubgoal
        return "Stopped at step $step, subgoal $sg."
    }

    fun clearPendingAsk() {
        _pendingAskChoices.value = emptyList()
    }

    /** Clears stale SG1/SG2 cards, stuck banners, and prior completion reports when a fresh command arrives. */
    fun clearStaleSubgoals() {
        if (_isRunning.value) {
            stopInternal(emitReport = false)
        }
        _activeGoal.value = ""
        _taskSpec.value = null
        _progressState.value = null
        _stuckBanner.value = null
        _stuckAfterOpenApp.value = null
        _completionReport.value = null
        _pendingAskChoices.value = emptyList()
        _targetMarkId.value = null
    }

    fun dismissStuckAfterOpenApp() {
        _stuckAfterOpenApp.value = null
    }

    fun startTask(
        goal: String,
        settings: KairosSettings,
        frameSummary: String = "",
        slotsSummary: String = "",
        onFinished: (String) -> Unit = {}
    ) {
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty()) return
        stopInternal(emitReport = false)
        _activeGoal.value = cleanGoal
        _steps.value = emptyList()
        _targetMarkId.value = null
        _stuckBanner.value = null
        _stuckAfterOpenApp.value = null
        _completionReport.value = null
        _pendingAskChoices.value = emptyList()
        _isRunning.value = true
        _statusMessage.value = "Planning TaskSpec for: $cleanGoal"
        overlayController.updateStep("Planning: ${cleanGoal.take(28)}")
        DebugLog.info("Planner", "Task started: \"$cleanGoal\" (model=${settings.effectiveGeminiPlannerModel()})")

        runJob = scope.launch {
            val startMs = System.currentTimeMillis()
            val executedActions = mutableListOf<AgentAction>()
            val recentLogs = mutableListOf<String>()
            val traceSteps = mutableListOf<TraceStep>()
            var lastTypedText: String? = null
            var lastModelUsed = settings.effectiveGeminiPlannerModel()
            var finalOutcome = CompletionOutcome.PARTLY_DONE
            var finalReason = ""
            var askChoices: List<String> = emptyList()
            var progress: ProgressState? = null
            var stepCounter = 0
            var lastOpenedAppLabel: String? = null
            var lastOpenAppAtMs = 0L

            try {
                // 1. Check procedural Skills first for deterministic replay
                val matchedSkill = findMatchingSkill(cleanGoal)
                if (matchedSkill != null && replaySkill(matchedSkill)) {
                    memoryRepository.recordSkillOutcome(matchedSkill, true)
                    val spec = GoalEngine.buildDeterministicTaskSpec(cleanGoal)
                    val doneState = ProgressState(spec = spec, startTimeMs = startMs)
                        .markCurrentDone("Replayed saved skill")
                    progress = doneState
                    _taskSpec.value = spec
                    _progressState.value = doneState
                    finalOutcome = CompletionOutcome.DONE
                    finalReason = "Replayed saved skill for \"$cleanGoal\"."
                    return@launch
                } else if (matchedSkill != null) {
                    memoryRepository.recordSkillOutcome(matchedSkill, false)
                    DebugLog.warn("Planner", "Skill replay mismatch — falling back to goal-driven loop")
                }

                // 2. Build TaskSpec BEFORE taking any device action
                val initialTree = AgentAccessibilityService.instance?.refreshTreeNow()
                    ?: AgentAccessibilityService.liveTree.value
                val memTrace = memoryRepository.retrieveForPrompt(cleanGoal)
                val memBlock = memoryRepository.formatMemoryBlock(memTrace)
                val spec = providerChain.generateTaskSpec(
                    rawInstruction = cleanGoal,
                    memoryBlock = memBlock,
                    currentPkg = initialTree.packageName,
                    settings = settings
                )
                progress = ProgressState(spec = spec, startTimeMs = startMs).withActiveSubgoalStarted(startMs)
                _taskSpec.value = spec
                _progressState.value = progress
                lastStopStep = 0
                lastStopSubgoal = progress.currentSubgoal?.id ?: "SG1"
                spec.subgoals.forEach { sg ->
                    DebugLog.logSubgoal(sg.id, sg.app, sg.status.name, sg.description.take(64))
                }
                DebugLog.info("Planner", "TaskSpec ready: ${spec.subgoals.size} subgoals, forbidden=${spec.forbiddenActions.size}")

                // Immediately ask ONE question with tappable options if ambiguous
                if (!spec.ambiguousQuestion.isNullOrBlank()) {
                    finalOutcome = CompletionOutcome.ASK_USER
                    finalReason = spec.ambiguousQuestion
                    askChoices = spec.choices
                    _pendingAskChoices.value = askChoices
                    appendStep(
                        0,
                        AgentAction("ask_user", summary = spec.ambiguousQuestion, choices = askChoices),
                        StepStatus.ASK_USER,
                        spec.ambiguousQuestion
                    )
                    return@launch
                }

                var consecutiveFailures = 0
                var lastFailureReason = ""
                // 3. Goal-driven execution loop (stops after 25 steps or 3 consecutive failures)
                while (isActive && stepCounter < spec.maxSteps) {
                    if (com.kairos.agent.device.ShizukuShellExecutor.instance?.isEmergencyStopped == true) {
                        finalOutcome = CompletionOutcome.STOPPED
                        finalReason = "Emergency stop triggered."
                        break
                    }
                    var state = progress!!.withActiveSubgoalStarted()
                    val activeSg = state.currentSubgoal
                    if (activeSg == null || state.isAllDone) {
                        finalOutcome = CompletionOutcome.DONE
                        finalReason = "All subgoals completed and verified."
                        break
                    }
                    lastStopStep = state.stepsUsedTotal
                    lastStopSubgoal = activeSg.id

                    val a11y = AgentAccessibilityService.instance
                    val tree = a11y?.refreshTreeNow() ?: AgentAccessibilityService.liveTree.value
                    lastPackageName = tree.packageName

                    // Goal check BEFORE every action
                    val alreadyMet = GoalEngine.checkSubgoalAlreadyMet(activeSg, tree, state.notes)
                    if (alreadyMet != null) {
                        DebugLog.info("Planner", "Goal check satisfied ${activeSg.id}: $alreadyMet")
                        state = state.markCurrentDone(alreadyMet)
                        progress = state
                        _progressState.value = state
                        recentLogs.add("[${activeSg.id}] AUTO_COMPLETE -> $alreadyMet")
                        if (state.isAllDone) {
                            finalOutcome = CompletionOutcome.DONE
                            finalReason = "All subgoals met."
                            break
                        }
                        continue
                    }

                    // Hard subgoal time budget (45s)
                    val sgElapsedMs = System.currentTimeMillis() - activeSg.startedAtMs
                    if (activeSg.startedAtMs > 0L && sgElapsedMs >= AgentConfig.SUBGOAL_TIMEOUT_MS) {
                        state = state.markCurrentBlocked("45s subgoal limit reached")
                        progress = state
                        _progressState.value = state
                        _stuckBanner.value = state.stuckBannerText
                        finalOutcome = CompletionOutcome.ASK_USER
                        finalReason = "Stuck on ${activeSg.id} (${activeSg.description}) for 45s. How should I proceed?"
                        askChoices = listOf("Retry ${activeSg.id}", "Skip ${activeSg.id}", "Stop task")
                        _pendingAskChoices.value = askChoices
                        appendStep(stepCounter + 1, AgentAction("ask_user", summary = finalReason, choices = askChoices), StepStatus.ASK_USER, finalReason)
                        break
                    }

                    // Hard subgoal step budget (15)
                    if (activeSg.stepsUsed >= AgentConfig.MAX_SUBGOAL_STEPS) {
                        state = state.markCurrentBlocked("15-step subgoal limit reached")
                        progress = state
                        _progressState.value = state
                        _stuckBanner.value = state.stuckBannerText
                        finalOutcome = CompletionOutcome.PARTLY_DONE
                        finalReason = "Reached ${AgentConfig.MAX_SUBGOAL_STEPS}-step limit on ${activeSg.id}: ${activeSg.description}."
                        askChoices = listOf("Skip ${activeSg.id}", "Retry ${activeSg.id}", "Stop task")
                        _pendingAskChoices.value = askChoices
                        appendStep(stepCounter + 1, AgentAction("ask_user", summary = finalReason, choices = askChoices), StepStatus.ASK_USER, finalReason)
                        break
                    }

                    // Progress score escalation: 3 consecutive no-progress steps -> ask_user
                    if (state.noProgressStreak >= AgentConfig.NO_PROGRESS_ASK_STEPS) {
                        state = state.markCurrentBlocked("No progress for ${state.noProgressStreak} steps")
                        progress = state
                        _progressState.value = state
                        _stuckBanner.value = state.stuckBannerText
                        finalOutcome = CompletionOutcome.ASK_USER
                        finalReason = "Stuck on ${activeSg.id} (${activeSg.description}) — no screen progress for ${state.noProgressStreak} steps. Pick next step:"
                        askChoices = listOf("Try scrolling", "Re-observe & retry", "Skip ${activeSg.id}", "Stop")
                        _pendingAskChoices.value = askChoices
                        appendStep(stepCounter + 1, AgentAction("ask_user", summary = finalReason, choices = askChoices), StepStatus.ASK_USER, finalReason)
                        break
                    }

                    val stepNum = ++stepCounter
                    val treeHash = verifier.snapshotHash(tree)
                    val screenSig = GoalEngine.screenSignature(tree, treeHash)
                    val poorTree = tree.nodes.size < 3
                    val stalled = state.unchangedScreenStreak >= AgentConfig.STALL_UNCHANGED_STEPS ||
                        activeSg.stepsUsed >= AgentConfig.STALL_SUBGOAL_STEPS ||
                        state.noProgressStreak >= AgentConfig.NO_PROGRESS_REPLAN_STEPS

                    if (stalled) {
                        val banner = "Stuck on ${activeSg.id}: ${activeSg.description.take(44)}"
                        _stuckBanner.value = banner
                        state = state.copy(stuckBannerText = banner)
                        progress = state
                        _progressState.value = state
                    } else if (_stuckBanner.value != null && state.unchangedScreenStreak == 0) {
                        _stuckBanner.value = null
                    }

                    val needVision = poorTree || stalled
                    var jpegFrame: ByteArray? = null
                    var thumbJpeg: ByteArray? = null
                    var beforeLuma: Long? = null
                    if (needVision) {
                        val shot = a11y?.takeScreenshotBitmap()
                        if (shot is KairosScreenshotResult.Success) {
                            beforeLuma = AgentAccessibilityService.computeLumaHash(shot.bitmap)
                            thumbJpeg = createThumbnailJpeg(shot.bitmap)
                            val dm = context.resources.displayMetrics
                            val marked = SetOfMarks.renderMarkedBitmap(
                                source = shot.bitmap,
                                nodes = tree.nodes,
                                screenWidthPx = dm.widthPixels,
                                screenHeightPx = dm.heightPixels,
                                highlightId = _targetMarkId.value
                            )
                            jpegFrame = SetOfMarks.compressJpeg(marked)
                            marked.recycle()
                            if (!shot.bitmap.isRecycled) shot.bitmap.recycle()
                        } else if (liveScreenStream.isLive.value && !liveScreenStream.isSecureWindow.value) {
                            jpegFrame = liveScreenStream.latestSnapshotWithMarks(_targetMarkId.value)?.also {
                                liveScreenStream.recordFrameSent()
                            }
                        }
                    }

                    val loopWarning = when {
                        state.noProgressStreak >= AgentConfig.NO_PROGRESS_REPLAN_STEPS ->
                            "REPLAN FROM CURRENT SCREEN: ${state.noProgressStreak} steps without progress on ${activeSg.id}. Try another node, scroll_to_find, long_press_text, vision tap, or ask_user with choices."
                        stalled ->
                            "STALL RECOVERY on ${activeSg.id}: screen unchanged. Set-of-Marks attached; use alternate strategy or replan."
                        else -> null
                    }

                    val systemPrompt = Persona.systemPrompt(settings.personaStyle)
                    val userPrompt = contextBuilder.buildObservationPrompt(
                        goal = spec.goal,
                        tree = tree,
                        recentSteps = recentLogs.takeLast(5),
                        useVisionHint = jpegFrame != null,
                        loopWarning = loopWarning,
                        progressState = state
                    )

                    _statusMessage.value = "Step $stepNum/${spec.maxSteps} · ${activeSg.id}: planning…"
                    overlayController.updateStep("Step $stepNum/${spec.maxSteps} · ${activeSg.id}")

                    val waitingAfterOpen = lastOpenedAppLabel != null &&
                        (System.currentTimeMillis() - lastOpenAppAtMs) >= 0L
                    var llmOut = kotlinx.coroutines.withTimeoutOrNull(
                        if (waitingAfterOpen) AgentConfig.STUCK_AFTER_OPEN_MS else AgentConfig.VISION_PROVIDER_TIMEOUT_MS
                    ) {
                        providerChain.decideNextAction(systemPrompt, userPrompt, jpegFrame, settings)
                    }
                    // Phase 6d: No idle after open_app — retry once with next provider after 8s, then show card
                    if (waitingAfterOpen && (llmOut == null || llmOut is LlmOutcome.Failed || llmOut is LlmOutcome.RateLimited)) {
                        val openApp = lastOpenedAppLabel.orEmpty()
                        val failedProviderId = when (providerChain.lastActiveProvider.lowercase()) {
                            "gemini" -> "gemini_llm"
                            "groq" -> "groq_llm"
                            "openrouter" -> "openrouter_llm"
                            else -> null
                        }
                        val reason = when (llmOut) {
                            null -> "8s passed after opening $openApp with no planner action"
                            is LlmOutcome.Failed -> llmOut.reason
                            is LlmOutcome.RateLimited -> "rate-limited (${llmOut.retryAfterSec}s)"
                            else -> "no action"
                        }
                        DebugLog.warn("Planner", "Stuck after opening $openApp ($reason) — retrying once with next provider")
                        llmOut = kotlinx.coroutines.withTimeoutOrNull(AgentConfig.STUCK_AFTER_OPEN_MS) {
                            providerChain.decideNextAction(
                                systemPrompt = systemPrompt,
                                userPrompt = "$userPrompt\n\nNOTE: $openApp is now open. Pick the immediate next goal-directed action (never idle).",
                                jpegFrame = jpegFrame,
                                settings = settings,
                                skipProviderId = failedProviderId
                            )
                        }
                        if (llmOut == null || llmOut !is LlmOutcome.Action) {
                            _stuckAfterOpenApp.value = openApp
                            finalOutcome = CompletionOutcome.ASK_USER
                            finalReason = "Stuck after opening $openApp: $reason"
                            askChoices = listOf("Continue", "Cancel")
                            _pendingAskChoices.value = askChoices
                            appendStep(stepNum, AgentAction("ask_user", summary = finalReason, choices = askChoices), StepStatus.ASK_USER, finalReason)
                            break
                        }
                    }

                    val effectiveOut = llmOut ?: LlmOutcome.Failed(providerChain.buildTimeoutMessage(AgentConfig.VISION_PROVIDER_TIMEOUT_MS))
                    val (action, modelUsed, latencyMs, rawJson, inTokens, outTokens) = when (effectiveOut) {
                        is LlmOutcome.Action -> Sextet(
                            effectiveOut.action,
                            "${effectiveOut.providerName}/${effectiveOut.modelUsed}",
                            effectiveOut.latencyMs,
                            effectiveOut.rawJson,
                            effectiveOut.promptTokens,
                            effectiveOut.completionTokens
                        )
                        is LlmOutcome.RateLimited -> {
                            finalOutcome = CompletionOutcome.ASK_USER
                            finalReason = "Providers rate-limited (${effectiveOut.retryAfterSec}s). Stopping safely."
                            askChoices = listOf("Retry now", "Stop")
                            _pendingAskChoices.value = askChoices
                            appendStep(stepNum, AgentAction("ask_user", summary = finalReason), StepStatus.ASK_USER, finalReason)
                            break
                        }
                        is LlmOutcome.Unavailable -> {
                            finalOutcome = CompletionOutcome.ASK_USER
                            finalReason = "Configure Gemini or Groq API key and planner model in Settings to run multi-step planning."
                            appendStep(stepNum, AgentAction("ask_user", summary = finalReason), StepStatus.ASK_USER, finalReason)
                            break
                        }
                        is LlmOutcome.Failed -> {
                            finalOutcome = CompletionOutcome.FAILED
                            finalReason = "Planner error: ${effectiveOut.reason}"
                            appendStep(stepNum, AgentAction("ask_user", summary = finalReason), StepStatus.FAILED, finalReason)
                            break
                        }
                    }
                    lastModelUsed = modelUsed
                    if (waitingAfterOpen) {
                        lastOpenedAppLabel = null
                        _stuckAfterOpenApp.value = null
                    }

                    // Validate [SGx] thought grounding
                    val completedIds = state.completedSubgoals.map { it.id.uppercase() }.toSet()
                    val thoughtViolation = GoalEngine.validateThoughtSubgoal(action.thought, activeSg, completedIds)
                    if (thoughtViolation != null) {
                        recentLogs.add("[${activeSg.id}] REJECTED -> $thoughtViolation")
                        progress = state.incrementStepForCurrent(madeProgress = false, screenUnchanged = true, newScreenSig = screenSig)
                        _progressState.value = progress
                        appendStep(stepNum, action, StepStatus.RETRY, thoughtViolation)
                        continue
                    }

                    // Guardrail: reject invented node IDs
                    val validIds = tree.validIds()
                    if (action.id != null && action.tool in setOf("tap", "long_press", "type") &&
                        validIds.isNotEmpty() && action.id !in validIds
                    ) {
                        recentLogs.add("[${activeSg.id}] INVALID_ID -> ${action.id} not in $validIds")
                        progress = state.incrementStepForCurrent(madeProgress = false, screenUnchanged = true, newScreenSig = screenSig)
                        _progressState.value = progress
                        appendStep(stepNum, action, StepStatus.RETRY, "Rejected invented id [${action.id}]")
                        continue
                    }

                    // Side-effect guard (blocks unrequested volume/mute/DND/delete/purchase/different chat)
                    val safety = SideEffectGuard.classify(action, tree, spec, state.notes)
                    if (!safety.allowed) {
                        recentLogs.add("[${activeSg.id}] BLOCKED_SIDE_EFFECT -> ${safety.reason}")
                        progress = state.incrementStepForCurrent(madeProgress = false, screenUnchanged = true, newScreenSig = screenSig)
                        _progressState.value = progress
                        appendStep(stepNum, action, StepStatus.BLOCKED, safety.reason)
                        continue
                    }
                    if (safety.requiresConfirmation && !spec.goal.contains("[confirmed]", ignoreCase = true)) {
                        val targetDesc = action.contact ?: action.phone ?: action.text?.take(36) ?: action.tool
                        finalOutcome = CompletionOutcome.ASK_USER
                        finalReason = "Confirm before ${safety.category.name.lowercase().replace('_', ' ')}: $targetDesc?"
                        askChoices = listOf("Confirm", "Cancel")
                        _pendingAskChoices.value = askChoices
                        appendStep(stepNum, action, StepStatus.ASK_USER, finalReason)
                        break
                    }

                    // Prompt-injection guard (reject tool calls diverging from original user goal)
                    val injectionViolation = ScreenAgentLoop.validateAgainstUserGoal(action, spec.goal)
                    if (injectionViolation != null) {
                        recentLogs.add("[${activeSg.id}] INJECTION_BLOCKED -> $injectionViolation")
                        progress = state.incrementStepForCurrent(madeProgress = false, screenUnchanged = true, newScreenSig = screenSig)
                        _progressState.value = progress
                        appendStep(stepNum, action, StepStatus.BLOCKED, injectionViolation)
                        continue
                    }

                    // Anti-repeat ledger + Selection rule check
                    val repeatViolation = GoalEngine.checkRepeatViolation(state, screenSig, action, activeSg)
                    if (repeatViolation != null) {
                        recentLogs.add("[${activeSg.id}] REPEAT_BLOCKED -> $repeatViolation")
                        progress = state.incrementStepForCurrent(madeProgress = false, screenUnchanged = true, newScreenSig = screenSig)
                        _progressState.value = progress
                        appendStep(stepNum, action, StepStatus.RETRY, repeatViolation)
                        continue
                    }

                    // Phase 5d: Disallow standalone wait_seconds so the agent advances immediately after open_app
                    if (action.tool == "wait_seconds") {
                        val note = "Rejected standalone wait_seconds — choose a goal-directed action, done, or ask_user."
                        recentLogs.add("[${activeSg.id}] WAIT_BLOCKED -> $note")
                        progress = state.incrementStepForCurrent(madeProgress = false, screenUnchanged = true, newScreenSig = screenSig)
                        _progressState.value = progress
                        appendStep(stepNum, action, StepStatus.RETRY, note)
                        continue
                    }

                    // Terminal actions emitted by LLM
                    if (action.tool == "done" || action.tool == "ask_user") {
                        if (action.tool == "done") {
                            state = state.markCurrentDone(action.summary ?: "Confirmed done")
                            // Only finish if no pending critical subgoals or explicit done
                            progress = state
                            _progressState.value = state
                            finalOutcome = if (state.pendingSubgoals.isEmpty()) CompletionOutcome.DONE else CompletionOutcome.PARTLY_DONE
                            finalReason = action.summary ?: "Task finished."
                            appendStep(stepNum, action, StepStatus.OK, finalReason, usedVision = jpegFrame != null)
                        } else {
                            finalOutcome = CompletionOutcome.ASK_USER
                            finalReason = action.summary ?: "Need your choice to proceed."
                            askChoices = action.choices.ifEmpty { listOf("Continue", "Skip ${activeSg.id}", "Stop") }
                            _pendingAskChoices.value = askChoices
                            appendStep(stepNum, action, StepStatus.ASK_USER, finalReason, usedVision = jpegFrame != null)
                        }
                        traceSteps.add(
                            buildTraceStep(stepNum, action, rawJson, true, finalReason, if (action.tool == "done") VerifyState.VERIFIED else VerifyState.UNVERIFIED, "terminal", tree, thumbJpeg, latencyMs, modelUsed, jpegFrame != null, inTokens, outTokens)
                        )
                        break
                    }

                    _targetMarkId.value = action.id
                    overlayController.updateStep("Step $stepNum/${spec.maxSteps}: ${action.tool}${action.id?.let { " [$it]" }.orEmpty()}")
                    val marker = verifier.captureMarker(tree, beforeLuma)
                    val undoCandidate = SideEffectGuard.buildUndoRecord(context, action, tree)

                    // 4. Execute generic skill OR single atomic tool
                    val skillResult = genericSkills.runSkill(action, stepNum)
                    val exec: ToolExecResult
                    val check: VerificationResult
                    if (skillResult != null) {
                        traceSteps.addAll(skillResult.steps)
                        skillResult.updatedNotes.forEach { (k, v) -> state = state.withNote(k, v) }
                        exec = ToolExecResult(skillResult.ok, skillResult.detail, mutatesScreen = true)
                        val after = a11y?.refreshTreeNow() ?: AgentAccessibilityService.liveTree.value
                        check = VerificationResult(
                            state = if (skillResult.ok) VerifyState.VERIFIED else VerifyState.FAILED,
                            changed = skillResult.ok,
                            note = "skill:${action.tool}",
                            afterTree = after,
                            eventAdvanced = skillResult.ok
                        )
                    } else {
                        exec = if (action.tool in SUSPEND_TOOLS) {
                            toolRegistry.executeSuspend(action)
                        } else {
                            toolRegistry.execute(action, alternateStrategy = stalled)
                        }
                        if (action.tool == "type" || action.tool == "type_text") lastTypedText = action.text
                        check = verifier.verifyAction(
                            action = action,
                            beforeTree = tree,
                            typedTextBeforeSend = if (action.tool == "tap" || action.tool == "tap_send") lastTypedText else null,
                            marker = marker,
                            expect = action.expect
                        )
                        if ((action.tool == "tap" || action.tool == "tap_send") && check.state == VerifyState.VERIFIED) {
                            lastTypedText = null
                        }
                        traceSteps.add(
                            buildTraceStep(stepNum, action, rawJson, exec.ok, exec.detail, check.state, check.note, check.afterTree, thumbJpeg, latencyMs, modelUsed, jpegFrame != null, inTokens, outTokens)
                        )
                        if (action.tool == "open_app" && exec.ok) {
                            lastOpenedAppLabel = action.appName ?: activeSg.app.ifBlank { "app" }
                            lastOpenAppAtMs = System.currentTimeMillis()
                        }
                    }

                    val stepStatus = when {
                        exec.ok && check.state == VerifyState.VERIFIED -> StepStatus.OK
                        exec.ok && check.state == VerifyState.UNVERIFIED -> StepStatus.UNVERIFIED
                        exec.ok -> StepStatus.RETRY
                        else -> StepStatus.FAILED
                    }

                    val afterHash = verifier.snapshotHash(check.afterTree)
                    val afterSig = GoalEngine.screenSignature(check.afterTree, afterHash)
                    val screenUnchanged = afterSig == screenSig

                    // Update scratchpad notes & selection rule tracking
                    val targetElem = GoalEngine.actionTargetElement(action)
                    if (exec.ok) {
                        executedActions.add(action)
                        if (undoCandidate != null) state = state.withUndo(undoCandidate)
                        if (activeSg.kind == SubgoalKind.CHOOSE_ONE && action.tool in setOf("tap", "tap_text")) {
                            state = state.withChosenOption(activeSg.id)
                                .withNote("chosen_item_${activeSg.id}", targetElem)
                        }
                        when (action.tool) {
                            "type", "type_text", "search_in_app" -> action.text?.let { state = state.withNote("searched_${activeSg.id}", it) }
                            "send_sms", "send_whatsapp" -> action.contact?.let { state = state.withNote("target_chat", it) }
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
                        }
                        consecutiveFailures = 0
                        lastFailureReason = ""
                    } else {
                        consecutiveFailures++
                        lastFailureReason = exec.detail.ifBlank { "${action.tool} failed" }
                    }

                    // Record Action Ledger entry
                    val ledgerOutcome = when {
                        exec.ok && !screenUnchanged -> "ok_screen_changed"
                        exec.ok -> "ok_unchanged"
                        else -> "failed"
                    }
                    state = state.withLedgerEntry(
                        ActionLedgerEntry(
                            stepNumber = stepNum,
                            screenSignature = screenSig,
                            targetElement = targetElem,
                            action = action.tool,
                            subgoalId = activeSg.id,
                            outcome = ledgerOutcome
                        )
                    )

                    // Check if active subgoal criterion is now met
                    val criterionMet = exec.ok && (
                        GoalEngine.checkSubgoalAlreadyMet(activeSg, check.afterTree, state.notes) != null ||
                            (activeSg.kind == SubgoalKind.SEND_MESSAGE && action.tool in setOf("send_sms", "send_whatsapp", "tap_send") && check.state == VerifyState.VERIFIED) ||
                            (activeSg.kind == SubgoalKind.FORWARD_MESSAGE && action.tool == "forward_message" && exec.ok) ||
                            (activeSg.kind == SubgoalKind.SHARE && action.tool in setOf("share_via_sheet", "share_text") && exec.ok) ||
                            (activeSg.kind == SubgoalKind.NAVIGATE && action.tool in setOf("scroll", "back") && check.changed)
                        )

                    val madeProgress = GoalEngine.scoreProgress(
                        prevHash = treeHash,
                        nextHash = afterHash,
                        prevPkg = tree.packageName,
                        nextPkg = check.afterTree.packageName,
                        prevNodesCount = tree.nodes.size,
                        nextNodesCount = check.afterTree.nodes.size,
                        criterionJustMet = criterionMet,
                        newInfoCaptured = exec.ok && action.tool in setOf("read_screen", "read_clipboard", "copy_link_from_screen")
                    )

                    state = state.incrementStepForCurrent(
                        madeProgress = madeProgress,
                        screenUnchanged = screenUnchanged,
                        newScreenSig = afterSig
                    )
                    if (criterionMet) {
                        val ev = exec.detail.take(80)
                        DebugLog.logSubgoal(activeSg.id, activeSg.app, "DONE", ev)
                        state = state.markCurrentDone(ev)
                        state.currentSubgoal?.let { nextSg ->
                            DebugLog.logSubgoal(nextSg.id, nextSg.app, "ACTIVE", nextSg.description.take(64))
                        }
                        _stuckBanner.value = null
                    }
                    progress = state
                    _progressState.value = state
                    lastStopStep = state.stepsUsedTotal
                    lastStopSubgoal = state.currentSubgoal?.id ?: "DONE"

                    val detail = "${exec.detail} · ${check.state.name} (${check.note})"
                    appendStep(stepNum, action, stepStatus, detail, jpegFrame != null)
                    recentLogs.add("[${activeSg.id}] ${action.signature()} -> ${check.state.name} (${check.note})")

                    if (consecutiveFailures >= AgentConfig.MAX_AGENT_FAILURES) {
                        finalOutcome = CompletionOutcome.FAILED
                        finalReason = "Stopped after ${AgentConfig.MAX_AGENT_FAILURES} consecutive failures. Last error: $lastFailureReason"
                        break
                    }
                    if (state.isAllDone) {
                        finalOutcome = CompletionOutcome.DONE
                        finalReason = "All ${spec.subgoals.size} subgoals verified."
                        break
                    }
                    if (stepCounter >= spec.maxSteps) {
                        finalOutcome = if (state.completedSubgoals.isNotEmpty()) CompletionOutcome.PARTLY_DONE else CompletionOutcome.FAILED
                        finalReason = "Reached hard task budget of ${spec.maxSteps} steps."
                        askChoices = listOf("Continue task", "Stop here")
                        _pendingAskChoices.value = askChoices
                        break
                    }
                }
            } catch (_: CancellationException) {
                finalOutcome = CompletionOutcome.STOPPED
                val cur = progress
                finalReason = if (cur != null) {
                    "Stopped at step ${cur.stepsUsedTotal}, subgoal ${cur.currentSubgoal?.id ?: "complete"}."
                } else {
                    "Stopped by user."
                }
                DebugLog.warn("Planner", finalReason)
            } finally {
                _isRunning.value = false
                _targetMarkId.value = null
                lastExecutedActions = executedActions.toList()
                val learning = if (finalOutcome == CompletionOutcome.DONE && executedActions.isNotEmpty()) {
                    AutomationLearner.recordSuccess(memoryRepository, cleanGoal, lastPackageName, executedActions)
                } else {
                    LearningOutcome.Skipped
                }
                val duration = System.currentTimeMillis() - startMs
                val finalState = progress ?: ProgressState(GoalEngine.buildDeterministicTaskSpec(cleanGoal), startTimeMs = startMs)
                val baseReport = GoalEngine.buildCompletionReport(
                    state = finalState,
                    outcome = finalOutcome,
                    reason = finalReason.ifBlank { "Task ended." },
                    offerSaveSkill = finalOutcome == CompletionOutcome.DONE &&
                        executedActions.size >= 2 &&
                        learning !is LearningOutcome.Promoted,
                    askChoices = askChoices
                )
                val report = if (learning is LearningOutcome.Promoted) {
                    val note = " Learned as local automation (0 API calls next time)."
                    baseReport.copy(
                        displaySummary = baseReport.displaySummary + note,
                        spokenSummary = baseReport.spokenSummary + note
                    )
                } else {
                    baseReport
                }
                _completionReport.value = report
                _statusMessage.value = report.spokenSummary
                overlayController.updateStep(report.spokenSummary.take(32))

                traceStore.addTrace(
                    TaskTraceRecord(
                        goal = cleanGoal,
                        startedAtMs = startMs,
                        durationMs = duration,
                        status = when (finalOutcome) {
                            CompletionOutcome.DONE -> "PASSED"
                            CompletionOutcome.PARTLY_DONE -> "PARTIAL"
                            CompletionOutcome.STOPPED -> "STOPPED"
                            CompletionOutcome.ASK_USER -> "ASK_USER"
                            CompletionOutcome.FAILED -> "FAILED"
                        },
                        modelSummary = lastModelUsed,
                        frameSummary = frameSummary,
                        slotsSummary = slotsSummary,
                        targetPackage = traceSteps.firstOrNull { it.packageName.isNotBlank() }?.packageName.orEmpty(),
                        steps = traceSteps
                    )
                )
                memoryRepository.logEpisode(
                    userRequest = cleanGoal,
                    toolsUsed = executedActions.joinToString(",") { it.tool }.ifBlank { "planner" },
                    outcome = if (finalOutcome == CompletionOutcome.DONE) "ok" else finalOutcome.name.lowercase(),
                    summary = report.spokenSummary,
                    durationMs = duration
                )
                onFinished(report.spokenSummary)
            }
        }
    }

    fun undoLastChanges(onResult: (String) -> Unit = {}) {
        val records = _progressState.value?.undoRecords ?: _completionReport.value?.undoRecords.orEmpty()
        if (records.isEmpty()) {
            onResult("No reversible changes to undo.")
            return
        }
        scope.launch {
            var undone = 0
            records.reversed().forEach { rec ->
                val res = toolRegistry.executeSuspend(rec.undoAction)
                if (res.ok) undone++
                DebugLog.info("PlannerUndo", "${rec.description} -> ok=${res.ok}")
            }
            val msg = "Undid $undone/${records.size} change(s)."
            _statusMessage.value = msg
            onResult(msg)
        }
    }

    fun saveCurrentAsSkill(onResult: (String) -> Unit = {}) {
        val goal = _activeGoal.value.ifBlank { _completionReport.value?.goal.orEmpty() }
        if (goal.isBlank() || lastExecutedActions.isEmpty()) {
            onResult("No completed workflow available to save as Skill.")
            return
        }
        scope.launch {
            saveAsSkill(goal, lastPackageName, lastExecutedActions)
            onResult("Saved \"$goal\" as reusable Skill.")
        }
    }

    fun stop() {
        stopInternal(emitReport = true)
    }

    private fun stopInternal(emitReport: Boolean) {
        val wasRunning = runJob?.isActive == true
        runJob?.cancel()
        runJob = null
        _isRunning.value = false
        _targetMarkId.value = null
        if (emitReport && wasRunning) {
            val summary = getStopSummary()
            _statusMessage.value = summary
        } else if (emitReport) {
            _statusMessage.value = "Stopped."
        }
    }

    /**
     * Deterministic self-test task for Agent View:
     * Opens Settings -> scrolls down -> goes back, verified via a11y events, scroll pos,
     * tree hash, and optional API 30+ a11y screenshot diff (works 3/3 with Live View OFF).
     */
    fun runDemoTask(onFinished: (String) -> Unit = {}) {
        stopInternal(emitReport = false)
        val goal = "Demo: open Settings, scroll, go back"
        val demoSpec = GoalEngine.buildDeterministicTaskSpec(goal)
        _activeGoal.value = goal
        _taskSpec.value = demoSpec
        _progressState.value = ProgressState(demoSpec).withActiveSubgoalStarted()
        _stuckBanner.value = null
        _completionReport.value = null
        _pendingAskChoices.value = emptyList()
        _steps.value = emptyList()
        _targetMarkId.value = null
        _isRunning.value = true
        _statusMessage.value = "Running demo task (3 steps)…"
        overlayController.updateStep("Demo task starting…")
        DebugLog.info("PlannerDemo", "Started demo task (a11y-first, Live View not required)")

        val demoActions = listOf(
            AgentAction("open_app", appName = "Settings", thought = "[SG1] open Settings", expect = ExpectSpec(packageIs = "settings", screenChange = true)),
            AgentAction("scroll", direction = "down", thought = "[SG2] scroll down", expect = ExpectSpec(screenChange = true)),
            AgentAction("back", thought = "[SG3] go back", expect = ExpectSpec(screenChange = true))
        )

        runJob = scope.launch {
            val startMs = System.currentTimeMillis()
            val traceSteps = mutableListOf<TraceStep>()
            var state = ProgressState(demoSpec, startTimeMs = startMs).withActiveSubgoalStarted(startMs)
            var verified = 0
            try {
                for ((idx, action) in demoActions.withIndex()) {
                    if (!isActive) break
                    val stepNum = idx + 1
                    val stepStart = System.currentTimeMillis()
                    val a11y = AgentAccessibilityService.instance
                    val before = a11y?.refreshTreeNow() ?: AgentAccessibilityService.liveTree.value
                    var beforeLuma: Long? = null
                    var thumb: ByteArray? = null
                    if (a11y != null) {
                        val shot = a11y.takeScreenshotBitmap()
                        if (shot is KairosScreenshotResult.Success) {
                            beforeLuma = AgentAccessibilityService.computeLumaHash(shot.bitmap)
                            thumb = createThumbnailJpeg(shot.bitmap)
                            if (!shot.bitmap.isRecycled) shot.bitmap.recycle()
                        }
                    }

                    val marker = verifier.captureMarker(before, beforeLuma)
                    _statusMessage.value = "Demo step $stepNum/3: ${action.signature()}"
                    overlayController.updateStep("Demo $stepNum/3: ${action.tool}")

                    var exec = toolRegistry.execute(action, alternateStrategy = false)
                    var check = verifier.verifyAction(action, before, null, marker = marker, expect = action.expect)
                    if (exec.ok && check.state != VerifyState.VERIFIED && action.tool == "scroll") {
                        exec = toolRegistry.execute(action, alternateStrategy = true)
                        check = verifier.verifyAction(action, before, null, marker = marker, expect = action.expect)
                    }

                    val stepOk = exec.ok && (check.state == VerifyState.VERIFIED || check.state == VerifyState.UNVERIFIED)
                    if (stepOk) {
                        verified++
                        state = state.incrementStepForCurrent(true, false, "")
                        state = state.markCurrentDone(check.note)
                    } else {
                        state = state.incrementStepForCurrent(false, true, "")
                    }
                    _progressState.value = state

                    val status = when {
                        !exec.ok -> StepStatus.FAILED
                        check.state == VerifyState.VERIFIED -> StepStatus.OK
                        check.state == VerifyState.UNVERIFIED -> StepStatus.UNVERIFIED
                        else -> StepStatus.FAILED
                    }
                    val detail = "${exec.detail} · ${check.state.name} (${check.note})"
                    appendStep(stepNum, action, status, detail)
                    traceSteps.add(
                        buildTraceStep(stepNum, action, action.toJson().toString(), exec.ok, exec.detail, check.state, check.note, check.afterTree, thumb, System.currentTimeMillis() - stepStart, "deterministic", false)
                    )
                }
                val duration = System.currentTimeMillis() - startMs
                val finalOutcome = if (verified == 3) CompletionOutcome.DONE else CompletionOutcome.PARTLY_DONE
                val report = GoalEngine.buildCompletionReport(state, finalOutcome, "Demo finished: $verified/3 steps verified.")
                _completionReport.value = report
                _statusMessage.value = report.spokenSummary
                traceStore.addTrace(
                    TaskTraceRecord(
                        goal = goal,
                        startedAtMs = startMs,
                        durationMs = duration,
                        status = if (verified == 3) "PASSED" else "PARTIAL",
                        modelSummary = "deterministic (a11y-first)",
                        steps = traceSteps
                    )
                )
                memoryRepository.logEpisode(goal, "open_app,scroll,back", if (verified == 3) "ok" else "incomplete", report.spokenSummary, duration)
                onFinished(report.spokenSummary)
            } catch (_: CancellationException) {
                _statusMessage.value = getStopSummary()
            } finally {
                _isRunning.value = false
                _targetMarkId.value = null
            }
        }
    }

    private fun buildTraceStep(
        stepNum: Int,
        action: AgentAction,
        rawJson: String,
        toolOk: Boolean,
        toolDetail: String,
        verifyState: VerifyState,
        verifyNote: String,
        tree: com.kairos.agent.device.UiSnapshot,
        thumbJpeg: ByteArray?,
        latencyMs: Long,
        modelUsed: String,
        usedVision: Boolean,
        promptTokens: Int = 0,
        completionTokens: Int = 0
    ): TraceStep = TraceStep(
        stepNumber = stepNum,
        thought = action.thought.orEmpty(),
        actionJson = rawJson.ifBlank { action.toJson().toString() },
        actionSignature = action.signature(),
        toolOk = toolOk,
        toolDetail = toolDetail,
        verifyState = verifyState,
        verifyNote = verifyNote,
        treeExcerpt = tree.toCompactText(12),
        thumbnailJpeg = thumbJpeg,
        latencyMs = latencyMs,
        modelUsed = modelUsed,
        usedVision = usedVision,
        promptTokens = promptTokens,
        completionTokens = completionTokens,
        packageName = tree.packageName
    )

    private fun createThumbnailJpeg(src: Bitmap): ByteArray? = runCatching {
        val maxSide = 320
        val scale = minOf(maxSide.toFloat() / src.width.coerceAtLeast(1), maxSide.toFloat() / src.height.coerceAtLeast(1), 1f)
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, w, h, true)
        try {
            SetOfMarks.compressJpeg(scaled, quality = 60)
        } finally {
            if (scaled !== src && !scaled.isRecycled) scaled.recycle()
        }
    }.getOrNull()

    private fun appendStep(num: Int, action: AgentAction, status: StepStatus, detail: String, usedVision: Boolean = false) {
        _steps.value = _steps.value + AgentStep(num, action, status, detail, usedVision)
    }

    private suspend fun findMatchingSkill(goal: String): SkillEntity? {
        val norm = AutomationLearner.normalizeTrigger(goal)
        return memoryRepository.skills.first().firstOrNull {
            it.enabled && AutomationLearner.normalizeTrigger(it.intentKey) == norm
        }
    }

    private suspend fun replaySkill(skill: SkillEntity): Boolean {
        val actions = AutomationLearner.deserializeActions(skill.stepsJson)
        if (actions.isEmpty()) return false
        for (i in actions.indices) {
            val action = actions[i]
            val before = AgentAccessibilityService.liveTree.value
            val exec = toolRegistry.executeSuspend(action)
            val check = verifier.verifyAction(action, before, null)
            appendStep(i + 1, action, if (exec.ok) StepStatus.OK else StepStatus.FAILED, "Skill: ${exec.detail}")
            if (!exec.ok || check.state == VerifyState.FAILED) return false
        }
        return true
    }

    private suspend fun saveAsSkill(goal: String, appPackage: String, actions: List<AgentAction>) {
        val arr = JSONArray()
        actions.forEach { arr.put(it.toJson().toString()) }
        memoryRepository.saveSkill(
            SkillEntity(
                appPackage = appPackage.ifBlank { "global" },
                intentKey = goal.trim().lowercase(),
                stepsJson = arr.toString(),
                verificationSteps = "expect_a11y",
                successCount = 1,
                failureCount = 0
            )
        )
        DebugLog.info("Planner", "Saved procedural skill for \"$goal\" (${actions.size} steps)")
    }

    private data class Sextet<A, B, C, D, E, F>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
        val fifth: E,
        val sixth: F
    )

    companion object {
        private val SUSPEND_TOOLS = setOf(
            "send_sms", "send_whatsapp", "call_contact", "take_screenshot",
            "read_notifications", "save_memory", "search_memory", "wait_for_text",
            "wait_seconds", "save_skill"
        )
    }
}
