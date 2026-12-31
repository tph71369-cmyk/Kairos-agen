package com.kairos.agent.voice

import android.content.Context
import com.kairos.agent.brain.ControlAction
import com.kairos.agent.brain.FastPathRouter
import com.kairos.agent.core.ChatMessage
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.core.MessageRole
import com.kairos.agent.core.OrbState
import com.kairos.agent.core.PreferencesRepository
import com.kairos.agent.core.SttLanguage
import com.kairos.agent.core.WakeWordMode
import com.kairos.agent.memory.MemoryRepository
import com.kairos.agent.service.AgentForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * Shared coordinator owned by AppContainer so AgentForegroundService and UI ViewModel
 * stay synchronized on ONE ContinuousListener, ONE VoskManager, ONE RateLimitManager,
 * ONE SttChain, ONE TtsChain, and ONE FastPathRouter.
 */
class VoiceCoordinator(
    private val context: Context,
    private val preferencesRepository: PreferencesRepository,
    val memoryRepository: MemoryRepository,
    val wakeWordCoordinator: WakeWordCoordinator = WakeWordCoordinator()
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val rateLimitManager = RateLimitManager(context, scope)
    val voskManager = VoskManager(context, scope)
    val sttChain = SttChain(
        rateLimitManager = rateLimitManager,
        voskManager = voskManager,
        context = context,
        appNamesProvider = {
            runCatching {
                com.kairos.agent.brain.AppMatcher.listLaunchableApps(context).map { it.label }.take(24)
            }.getOrDefault(emptyList())
        }
    )
    @Volatile var onPrefillComposer: ((String) -> Unit)? = null
    private val _pendingVoiceTranscript = MutableStateFlow<String?>(null)
    val pendingVoiceTranscript: StateFlow<String?> = _pendingVoiceTranscript.asStateFlow()
    private val _pendingVoiceEngine = MutableStateFlow("")
    val pendingVoiceEngine: StateFlow<String> = _pendingVoiceEngine.asStateFlow()
    val ttsChain = TtsChain(context, scope, rateLimitManager)
    val listener = ContinuousListener(scope)
    val speakerVerifier = SpeakerVerifier(context)
    val voiceMacroStore = com.kairos.agent.brain.VoiceMacroStore(context)
    val actionAuditLog = com.kairos.agent.core.ActionAuditLog(context)
    val securityGateManager = com.kairos.agent.brain.SecurityGateManager()
    val conversationContext = com.kairos.agent.core.ConversationContextManager(context)
    val router = FastPathRouter(
        context = context,
        rateLimitManager = rateLimitManager,
        memoryRepository = memoryRepository,
        actionAuditLog = actionAuditLog,
        securityGateManager = securityGateManager,
        voiceMacroStore = voiceMacroStore
    )
    val pendingTaskManager = com.kairos.agent.brain.PendingTaskManager(
        contactLookup = { query ->
            com.kairos.agent.device.DeviceIntents.lookupContacts(context, query)
                .map { com.kairos.agent.brain.ContactCandidate(it.displayName, it.phoneNumber) }
        },
        appMatcher = { query ->
            val apps = com.kairos.agent.brain.AppMatcher.listLaunchableApps(context)
            when (val m = com.kairos.agent.brain.AppMatcher.match(query, apps)) {
                is com.kairos.agent.brain.AppMatchResult.Exact -> listOf(m.app.label)
                is com.kairos.agent.brain.AppMatchResult.Ambiguous -> m.candidates.map { it.label }
                com.kairos.agent.brain.AppMatchResult.NotFound -> listOf(query)
            }
        }
    )
    val voiceMessageSender = com.kairos.agent.brain.VoiceMessageSender(context, ttsChain)
    val dialogTestRunner = com.kairos.agent.brain.DialogTestRunner()
    val pendingTask: StateFlow<com.kairos.agent.brain.PendingTask?> = pendingTaskManager.pendingTask
    val dialogTestResults: StateFlow<List<com.kairos.agent.brain.DialogTestResult>> = dialogTestRunner.results
    val recordingCountdownSec: StateFlow<Int> = voiceMessageSender.recordingCountdownSec
    val recordingPrompt: StateFlow<String?> = voiceMessageSender.recordingPrompt
    private val _requestAudioFilePicker = MutableStateFlow(false)
    val requestAudioFilePicker: StateFlow<Boolean> = _requestAudioFilePicker.asStateFlow()

    @Volatile var onGlobalStop: (() -> Unit)? = null
    @Volatile var onNewCommand: (() -> Unit)? = null
    @Volatile var activeTaskStopSummaryProvider: (() -> String?)? = null
    private var lastUndoRecords: List<com.kairos.agent.brain.UndoRecord> = emptyList()

    private val _orbState = MutableStateFlow(OrbState.IDLE)
    val orbState: StateFlow<OrbState> = _orbState.asStateFlow()

    private val _liveCaption = MutableStateFlow("Tap Start Mic to begin always-on voice, or type a command.")
    val liveCaption: StateFlow<String> = _liveCaption.asStateFlow()

    private val _isServiceActive = MutableStateFlow(false)
    val isServiceActive: StateFlow<Boolean> = _isServiceActive.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _sttTestRunning = MutableStateFlow(false)
    val sttTestRunning: StateFlow<Boolean> = _sttTestRunning.asStateFlow()

    private val _sttTestReports = MutableStateFlow<List<SttEngineTestReport>>(emptyList())
    val sttTestReports: StateFlow<List<SttEngineTestReport>> = _sttTestReports.asStateFlow()

    private val _llmTestRunning = MutableStateFlow(false)
    val llmTestRunning: StateFlow<Boolean> = _llmTestRunning.asStateFlow()

    private val _llmTestReports = MutableStateFlow<List<com.kairos.agent.brain.LlmEngineTestReport>>(emptyList())
    val llmTestReports: StateFlow<List<com.kairos.agent.brain.LlmEngineTestReport>> = _llmTestReports.asStateFlow()

    private val _micCalRunning = MutableStateFlow(false)
    val micCalRunning: StateFlow<Boolean> = _micCalRunning.asStateFlow()

    private val _micCalStatus = MutableStateFlow("")
    val micCalStatus: StateFlow<String> = _micCalStatus.asStateFlow()

    private val _wakeTestRunning = MutableStateFlow(false)
    val wakeTestRunning: StateFlow<Boolean> = _wakeTestRunning.asStateFlow()

    private val _wakeTestResult = MutableStateFlow("")
    val wakeTestResult: StateFlow<String> = _wakeTestResult.asStateFlow()

    data class RoutingSampleResult(
        val input: String,
        val passed: Boolean,
        val route: String,
        val slots: String,
        val durationMs: Long
    )

    private val _routingTestResults = MutableStateFlow<List<RoutingSampleResult>>(emptyList())
    val routingTestResults: StateFlow<List<RoutingSampleResult>> = _routingTestResults.asStateFlow()

    private val _speakerBusy = MutableStateFlow(false)
    val speakerBusy: StateFlow<Boolean> = _speakerBusy.asStateFlow()

    private val _speakerStatus = MutableStateFlow(
        if (speakerVerifier.isEnrolled.value) "Voiceprint enrolled" else "No voiceprint enrolled"
    )
    val speakerStatus: StateFlow<String> = _speakerStatus.asStateFlow()

    private val _messages = MutableStateFlow(
        conversationContext.toUiMessages().ifEmpty {
            listOf(
                ChatMessage(
                    id = "welcome-nyro",
                    role = MessageRole.AGENT,
                    text = "Nyro is ready. Ask a study question, follow up on anything we discussed, or give a focus command.",
                    timestampMs = System.currentTimeMillis(),
                    toolTag = "voice.boot",
                    engineTag = ttsChain.chainLabel()
                )
            )
        }
    )
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private var utteranceJob: Job? = null
    private var turnJob: Job? = null

    init {
        router.pendingTaskManager = pendingTaskManager
        router.agentBrain?.conversationContext = conversationContext
        listener.onBargeInDetected = { reason ->
            DebugLog.warn("VoiceCoord", "Barge-in triggered: $reason")
            ttsChain.stop(reason)
            listener.endTtsSpeaking()
            _orbState.value = if (_isServiceActive.value && !_isPaused.value) OrbState.LISTENING else OrbState.IDLE
        }

        // Sync Vosk readiness to WakeWordCoordinator
        scope.launch {
            voskManager.isReady.collect { ready ->
                wakeWordCoordinator.setVoskReady(ready)
            }
        }

        // Keep live VAD & DSP calibration synced from DataStore
        scope.launch {
            preferencesRepository.settings.collect { s ->
                listener.applyConfig(
                    source = s.micAudioSource,
                    calibratedGate = s.calibratedStartGate,
                    calibratedGain = s.calibratedGain,
                    calibratedFloor = s.calibratedNoiseFloor,
                    noiseCleanupEnabled = s.noiseCleanupEnabled
                )
            }
        }

        // Live follow-up countdown in caption while listening
        scope.launch {
            wakeWordCoordinator.followUpRemainingSec.collect { rem ->
                if (_isServiceActive.value && !_isPaused.value && _orbState.value == OrbState.LISTENING) {
                    _liveCaption.value = if (rem > 0) {
                        "Listening · follow-up ${rem}s left (no wake word needed)"
                    } else {
                        "Listening · say \"Hey Kairos\" + command"
                    }
                }
            }
        }

        utteranceJob = scope.launch {
            listener.utterances.collect { utterance ->
                val settings = preferencesRepository.settings.first()
                handleCapturedUtterance(utterance, settings)
            }
        }
    }

    fun readAudioLevel(): Float = listener.latestAudioLevel
    fun readDbFs(): Float = listener.latestDbFs

    fun startListeningService() {
        ttsChain.stop("mic_opening")
        listener.endTtsSpeaking()
        AgentForegroundService.start(context)
    }

    fun stopListeningService() {
        listener.stop()
        _isServiceActive.value = false
        _isPaused.value = false
        if (_orbState.value == OrbState.LISTENING) {
            _orbState.value = OrbState.IDLE
        }
    }

    fun startListeningInternal(settings: KairosSettings) {
        // Always stop TTS completely BEFORE opening the microphone so speaker bleed is never transcribed.
        ttsChain.stop("mic_opening")
        listener.endTtsSpeaking()
        listener.applyConfig(
            source = settings.micAudioSource,
            calibratedGate = settings.calibratedStartGate,
            calibratedGain = settings.calibratedGain,
            calibratedFloor = settings.calibratedNoiseFloor,
            noiseCleanupEnabled = settings.noiseCleanupEnabled
        )
        val started = listener.start(settings.micAudioSource)
        _isServiceActive.value = started
        _isPaused.value = false
        if (started) {
            _orbState.value = OrbState.LISTENING
            _liveCaption.value = "Listening (${settings.micAudioSource.label}, 16 kHz, no beeps)…"
        } else {
            _orbState.value = OrbState.LIMITED
            _liveCaption.value = "Could not open AudioRecord — check Microphone permission."
        }
        DebugLog.info("VoiceCoord", "Continuous listener started=$started source=${settings.micAudioSource.label}")
    }

    fun onServiceDestroyed() {
        listener.stop()
        ttsChain.stop("service_destroyed")
        _isServiceActive.value = false
        _isPaused.value = false
        _orbState.value = OrbState.IDLE
    }

    fun togglePause() {
        val next = !_isPaused.value
        _isPaused.value = next
        if (next) {
            listener.setPaused(true)
            ttsChain.stop("user_pause")
            _orbState.value = OrbState.IDLE
            _liveCaption.value = "Paused · tap Resume to continue listening."
            DebugLog.info("VoiceCoord", "Paused")
        } else {
            if (!_isServiceActive.value || !listener.isRunning.value) {
                startListeningService()
                _liveCaption.value = "Starting microphone…"
                DebugLog.info("VoiceCoord", "Resume restarted foreground listener service")
            } else {
                listener.setPaused(false)
                _orbState.value = OrbState.LISTENING
                _liveCaption.value = "Listening continuously…"
                DebugLog.info("VoiceCoord", "Resumed")
            }
        }
    }

    fun triggerStop() {
        val stopSummary = activeTaskStopSummaryProvider?.invoke()
        com.kairos.agent.device.ShizukuShellExecutor.instance?.triggerEmergencyStop()
        securityGateManager.clearAll()
        turnJob?.cancel()
        onGlobalStop?.invoke()
        ttsChain.stop("global_stop")
        listener.endTtsSpeaking()
        _orbState.value = if (_isServiceActive.value && !_isPaused.value) OrbState.LISTENING else OrbState.IDLE
        val msg = if (!stopSummary.isNullOrBlank()) "STOP triggered — $stopSummary" else "STOP triggered — active speech/turn cancelled."
        _liveCaption.value = msg
        appendMessage(MessageRole.SYSTEM, msg, toolTag = "global.stop")
        actionAuditLog.record(rawStt = "stop", route = "preset", toolOrRoute = "preset.kill_switch", result = "stopped")
        DebugLog.warn("VoiceCoord", "Global STOP triggered: $msg")
    }

    fun undoLastChatChanges() {
        val records = lastUndoRecords
        if (records.isEmpty()) {
            appendMessage(MessageRole.SYSTEM, "No reversible changes available to undo.", toolTag = "undo")
            return
        }
        val brain = router.agentBrain
        scope.launch {
            var undone = 0
            records.reversed().forEach { rec ->
                val ok = if (brain != null) {
                    val toolRes = runCatching {
                        val reg = com.kairos.agent.brain.ToolRegistry(context, memoryRepository)
                        reg.executeSuspend(rec.undoAction)
                    }.getOrNull()
                    toolRes?.ok == true
                } else false
                if (ok) undone++
            }
            lastUndoRecords = emptyList()
            val msg = "Undid $undone/${records.size} change(s)."
            _liveCaption.value = msg
            appendMessage(MessageRole.AGENT, msg, toolTag = "undo.done")
        }
    }

    fun saveSkillFromGoal(goal: String) {
        if (goal.isBlank()) return
        scope.launch {
            memoryRepository.saveSkill(
                com.kairos.agent.memory.SkillEntity(
                    appPackage = "global",
                    intentKey = goal.trim().lowercase().take(80),
                    stepsJson = "[]",
                    verificationSteps = "user_saved",
                    successCount = 1,
                    failureCount = 0
                )
            )
            appendMessage(MessageRole.AGENT, "Saved \"$goal\" as a reusable Skill.", toolTag = "skill.saved")
        }
    }

    fun submitTextTurn(rawText: String, speakReply: Boolean = true, isAnswerChip: Boolean = false) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        turnJob?.cancel()
        turnJob = scope.launch {
            val settings = preferencesRepository.settings.first()
            if (_isServiceActive.value && !_isPaused.value) {
                wakeWordCoordinator.markAcceptedCommand(settings.followUpWindowSec)
            }
            processTranscript(
                text = text,
                language = if (text.any { it.code in 0x0D00..0x0D7F }) "ml" else "en",
                sttEngine = if (isAnswerChip) "chip" else "text",
                settings = settings,
                speakReply = speakReply,
                isAnswerChip = isAnswerChip
            )
        }
    }

    /**
     * Unified command execution entry point shared by the floating `Kairos Command` overlay
     * and any other surface. Reuses the exact same [processTranscript] -> [FastPathRouter] ->
     * [AgentBrain] pipeline without instantiating a second router or planner.
     */
    suspend fun submitCommand(
        text: String,
        source: String = "command_overlay",
        speakReply: Boolean = true,
        isAnswerChip: Boolean = false,
        onStatus: (String) -> Unit = {}
    ): com.kairos.agent.core.AgentDispatchResult {
        val clean = text.trim()
        if (clean.isEmpty()) {
            return com.kairos.agent.core.AgentDispatchResult("none", false, "Empty command.")
        }
        turnJob?.cancel()
        val settings = preferencesRepository.settings.first()
        if (_isServiceActive.value && !_isPaused.value) {
            wakeWordCoordinator.markAcceptedCommand(settings.followUpWindowSec)
        }
        val res = processTranscript(
            text = clean,
            language = if (clean.any { it.code in 0x0D00..0x0D7F }) "ml" else "en",
            sttEngine = source,
            settings = settings,
            speakReply = speakReply,
            isAnswerChip = isAnswerChip,
            onStatus = onStatus
        ) ?: return com.kairos.agent.core.AgentDispatchResult(
            tool = "none",
            ok = false,
            statusText = "Command ignored."
        )
        val isErr = res.toolTag.endsWith(".failed") ||
            res.toolTag.endsWith(".miss") ||
            res.toolTag.endsWith(".accessibility_off") ||
            res.toolTag.endsWith(".error") ||
            res.toolTag == "turn.timeout"
        val labeledTool = if (!res.techniqueTag.isNullOrBlank()) {
            "${res.techniqueTag} · ${res.toolTag}"
        } else {
            res.toolTag
        }
        return com.kairos.agent.core.AgentDispatchResult(
            tool = labeledTool,
            ok = !isErr,
            statusText = res.replyText,
            spokenText = res.spokenText
        )
    }

    fun consumeAudioFilePickerRequest() {
        _requestAudioFilePicker.value = false
    }

    fun attachAudioFileUri(uriString: String) {
        turnJob?.cancel()
        val sessionId = ttsChain.speechCoordinator.beginSession("attach_audio_file") {
            ttsChain.stop("attach_audio_file")
        }
        turnJob = scope.launch {
            val settings = preferencesRepository.settings.first()
            val decision = pendingTaskManager.attachAudioFileUri(uriString)
            if (decision is com.kairos.agent.brain.DialogDecision.Run) {
                val brain = router.agentBrain ?: return@launch
                pendingTaskManager.markExecuting(decision.task.id)
                _orbState.value = OrbState.ACTING
                _liveCaption.value = "Sending selected audio file…"
                val res = brain.executePendingTask(decision.task, settings, decision.assumptionNote) { p ->
                    _liveCaption.value = p
                }
                pendingTaskManager.markDone(decision.task.id)
                if (!ttsChain.speechCoordinator.isSessionActive(sessionId)) return@launch
                _liveCaption.value = res.replyText
                appendMessage(MessageRole.AGENT, res.replyText, toolTag = res.toolTag)
                speakWithBargeGuard(res.spokenText, res.language, settings, localOnly = true, sessionId = sessionId)
                _orbState.value = if (_isServiceActive.value && !_isPaused.value) OrbState.LISTENING else OrbState.IDLE
            }
        }
    }

    fun runPendingTaskNow() {
        submitTextTurn("do it", speakReply = true, isAnswerChip = true)
    }

    fun cancelPendingTask() {
        pendingTaskManager.cancelTask()
        appendMessage(MessageRole.SYSTEM, "Cancelled pending task.", toolTag = "dialog.cancel")
        _liveCaption.value = "Cancelled pending task."
    }

    fun editPendingSlot(slotKey: String, value: String) {
        val d = pendingTaskManager.editSlot(slotKey, value)
        if (d is com.kairos.agent.brain.DialogDecision.Ask) {
            _liveCaption.value = d.replyText
        }
    }

    fun runDialogTests() {
        scope.launch {
            dialogTestRunner.runAll()
        }
    }

    /**
     * Records a 3-second clip and tests Groq, Gemini, and Vosk individually.
     */
    fun runSttEngineTest() {
        if (_sttTestRunning.value) return
        scope.launch {
            _sttTestRunning.value = true
            _sttTestReports.value = emptyList()
            try {
                _liveCaption.value = "STT test: speak for 3 seconds…"
                val wav = listener.captureTestWav(durationMs = 3_000L)
                if (wav == null) {
                    _sttTestReports.value = listOf(
                        SttEngineTestReport("Mic", false, "", "FAIL: Could not record 3s clip (check Microphone permission)", 0L)
                    )
                    return@launch
                }
                val settings = preferencesRepository.settings.first()
                _liveCaption.value = "STT test: checking Groq, Gemini & Vosk…"
                val reports = sttChain.testAllEngines(wav, settings)
                _sttTestReports.value = reports
                _liveCaption.value = "STT test complete."
            } finally {
                _sttTestRunning.value = false
            }
        }
    }

    /**
     * Tests Gemini, Groq, and OpenRouter individually with a real JSON tool-calling probe.
     */
    fun runLlmEngineTest() {
        if (_llmTestRunning.value) return
        scope.launch {
            _llmTestRunning.value = true
            _llmTestReports.value = emptyList()
            try {
                val brain = router.agentBrain
                if (brain == null) {
                    _llmTestReports.value = listOf(
                        com.kairos.agent.brain.LlmEngineTestReport("Brain", false, "", "AgentBrain not initialized", 0L)
                    )
                    return@launch
                }
                val settings = preferencesRepository.settings.first()
                _liveCaption.value = "Testing Gemini, Groq & OpenRouter…"
                _llmTestReports.value = brain.providerChain.testAllProviders(settings)
                _liveCaption.value = "AI model test complete."
            } finally {
                _llmTestRunning.value = false
            }
        }
    }

    /**
     * Records 5 seconds and shows the raw unfiltered Vosk hypothesis so Hisham can tune wake variants.
     */
    fun runWakeWordTest() {
        if (_wakeTestRunning.value || _sttTestRunning.value || _micCalRunning.value) return
        scope.launch {
            _wakeTestRunning.value = true
            _wakeTestResult.value = "Listening for 5 seconds… say your wake phrase."
            try {
                val wav = listener.captureTestWav(durationMs = 5_000L)
                if (wav == null) {
                    _wakeTestResult.value = "FAIL: Could not record 5s clip (check Microphone permission)."
                    return@launch
                }
                if (!voskManager.isReady.value) {
                    voskManager.prepareModel()
                }
                if (!voskManager.isReady.value) {
                    _wakeTestResult.value = "Vosk not ready: ${voskManager.status.value}"
                    return@launch
                }
                val settings = preferencesRepository.settings.first()
                val raw = voskManager.rawHypothesis(wav)
                val matched = wakeWordCoordinator.matchesWakeHypothesis(raw, settings)
                _wakeTestResult.value = if (raw.isBlank()) {
                    "Raw Vosk: (empty — nothing recognized)"
                } else {
                    "Raw Vosk: \"$raw\" · ${if (matched) "MATCHED wake gate" else "NOT matched (add variant below)"}"
                }
                DebugLog.info("WakeTest", _wakeTestResult.value)
            } finally {
                _wakeTestRunning.value = false
            }
        }
    }

    /**
     * Guided 5s speech + 3s silence calibration comparing VOICE_RECOGNITION vs UNPROCESSED.
     */
    fun runMicCalibration() {
        if (_micCalRunning.value) return
        scope.launch {
            _micCalRunning.value = true
            val wasRunning = _isServiceActive.value
            if (wasRunning) {
                listener.stop()
            }
            try {
                val res = MicCalibrator.runCalibration { step ->
                    _micCalStatus.value = step
                }
                if (res != null) {
                    preferencesRepository.saveMicCalibration(
                        source = res.chosenSource,
                        startGate = res.startGate,
                        gain = res.gain,
                        noiseFloor = res.noiseFloorRms
                    )
                    listener.applyConfig(res.chosenSource, res.startGate, res.gain, res.noiseFloorRms)
                    _micCalStatus.value = res.summary
                } else {
                    _micCalStatus.value = "Calibration failed — verify Microphone permission."
                }
            } finally {
                _micCalRunning.value = false
                if (wasRunning) {
                    val s = preferencesRepository.settings.first()
                    startListeningInternal(s)
                }
            }
        }
    }

    fun enrollSpeakerVoice() {
        if (_speakerBusy.value || _sttTestRunning.value || _micCalRunning.value) return
        scope.launch {
            _speakerBusy.value = true
            _speakerStatus.value = "Speak normally for 4 seconds to enroll…"
            try {
                val wav = listener.captureTestWav(durationMs = 4_000L)
                if (wav == null) {
                    _speakerStatus.value = "Enroll failed: check Microphone permission."
                    return@launch
                }
                val pcm = decodeWavPcm16(wav)
                val ok = speakerVerifier.enroll(pcm)
                _speakerStatus.value = if (ok) {
                    "Voiceprint enrolled (${pcm.size / 16} ms sample)."
                } else {
                    "Enroll failed: voice too quiet or short. Try speaking closer."
                }
                DebugLog.info("SpeakerLock", _speakerStatus.value)
            } finally {
                _speakerBusy.value = false
            }
        }
    }

    fun testSpeakerVoice() {
        if (_speakerBusy.value || _sttTestRunning.value || _micCalRunning.value) return
        if (!speakerVerifier.isEnrolled.value) {
            _speakerStatus.value = "Enroll your voice first."
            return
        }
        scope.launch {
            _speakerBusy.value = true
            _speakerStatus.value = "Speak for 3 seconds to test match…"
            try {
                val wav = listener.captureTestWav(durationMs = 3_000L)
                if (wav == null) {
                    _speakerStatus.value = "Test failed: check Microphone permission."
                    return@launch
                }
                val settings = preferencesRepository.settings.first()
                val res = speakerVerifier.verify(decodeWavPcm16(wav), settings.speakerThreshold)
                val pct = (res.similarity * 100f).toInt()
                _speakerStatus.value = if (res.accepted) {
                    "MATCH ${pct}% (${res.reason})"
                } else {
                    "REJECTED ${pct}% (${res.reason})"
                }
                DebugLog.info("SpeakerLock", "Test match: ${_speakerStatus.value}")
            } finally {
                _speakerBusy.value = false
            }
        }
    }

    fun clearSpeakerVoice() {
        speakerVerifier.clear()
        _speakerStatus.value = "Voiceprint cleared"
        DebugLog.info("SpeakerLock", "Voiceprint cleared")
    }

    private fun decodeWavPcm16(wavBytes: ByteArray): ShortArray {
        val header = 44
        if (wavBytes.size <= header + 2) return ShortArray(0)
        val count = (wavBytes.size - header) / 2
        return ShortArray(count) { i ->
            val lo = wavBytes[header + i * 2].toInt() and 0xFF
            val hi = wavBytes[header + i * 2 + 1].toInt()
            ((hi shl 8) or lo).toShort()
        }
    }

    private fun handleCapturedUtterance(utterance: CapturedUtterance, settings: KairosSettings) {
        // NEVER cancel an active TTS reply when barge-in is OFF (fixes premature TTS CUT).
        if (ttsChain.isSpeaking.value && !settings.bargeInEnabled) {
            DebugLog.info("VoiceCoord", "Ignored captured clip while speaking (barge-in OFF)")
            return
        }
        turnJob?.cancel()
        turnJob = scope.launch {
            // On-device speaker verification gate ("listen only to my voice")
            if (settings.speakerLockEnabled && speakerVerifier.isEnrolled.value) {
                val spk = speakerVerifier.verify(utterance.pcmSamples, settings.speakerThreshold)
                val pct = (spk.similarity * 100f).toInt()
                if (!spk.accepted) {
                    val msg = "Ignored non-owner voice (${pct}% · ${spk.reason})"
                    _speakerStatus.value = msg
                    _liveCaption.value = msg
                    DebugLog.info("SpeakerLock", msg)
                    _orbState.value = if (_isServiceActive.value && !_isPaused.value) OrbState.LISTENING else OrbState.IDLE
                    return@launch
                }
                _speakerStatus.value = "Owner matched (${pct}%)"
            }

            // Vosk is disabled for command transcription (used only for optional wake-word tests).

            // Local Vosk wake gate using configured wake phrase, variants, and lenient mode ("hey okay")
            val needLocalWakeGate = voskManager.isReady.value &&
                settings.wakeWordEnabled &&
                settings.wakeWordMode != WakeWordMode.OFF &&
                !wakeWordCoordinator.isInFollowUpWindow()

            if (needLocalWakeGate && settings.sttLanguage != SttLanguage.ML) {
                val grammarHit = voskManager.quickGrammarCheck(utterance.wavBytes, settings)
                val looksLikeWakeOrCmd = grammarHit != null && (
                    wakeWordCoordinator.matchesWakeHypothesis(grammarHit, settings) ||
                        grammarHit.contains("stop") ||
                        grammarHit.contains("pause") ||
                        grammarHit.contains("resume") ||
                        grammarHit.contains("open") ||
                        grammarHit.contains("call")
                    )
                if (!looksLikeWakeOrCmd) {
                    DebugLog.info(
                        "WakeWord",
                        "Local Vosk gate blocked upload (hit=${grammarHit ?: "none"}, windowRemaining=${wakeWordCoordinator.remainingFollowUpSeconds()}s)"
                    )
                    _liveCaption.value = "Say \"${settings.wakePhrase}\" + command (local Vosk gate)"
                    _orbState.value = if (_isServiceActive.value && !_isPaused.value) OrbState.LISTENING else OrbState.IDLE
                    return@launch
                }
            }

            _orbState.value = OrbState.THINKING
            _liveCaption.value = "Transcribing ${utterance.durationMs}ms (${sttChain.chainLabel(settings)})…"

            val outcome = sttChain.transcribe(
                wavBytes = utterance.wavBytes,
                settings = settings,
                onRateLimitFallback = { msg ->
                    // Caption-only intermediate status: NEVER spawn a concurrent TTS coroutine during STT.
                    _orbState.value = OrbState.LIMITED
                    _liveCaption.value = msg
                    DebugLog.warn("VoiceCoord", "STT fallback status (silent): $msg")
                }
            )

            when (outcome) {
                is SttOutcome.Success -> {
                    val decision = wakeWordCoordinator.evaluate(
                        rawText = outcome.result.text,
                        settings = settings,
                        isHighConfidenceFastCommand = router::matchesHighConfidenceCommand
                    )
                    if (!decision.accepted) {
                        _liveCaption.value = "Ignored [${outcome.result.engineId}] (${decision.reason}) · say \"Hey Kairos\" + command"
                        _orbState.value = if (_isServiceActive.value && !_isPaused.value) OrbState.LISTENING else OrbState.IDLE
                        return@launch
                    }
                    val heard = decision.commandText.trim()
                    val engine = outcome.result.engineId
                    DebugLog.info(
                        "WakeWord",
                        "[STT] engine=$engine lang=${outcome.result.language} accepted=\"$heard\" reason=${decision.reason}"
                    )
                    _pendingVoiceTranscript.value = heard
                    _pendingVoiceEngine.value = engine
                    _liveCaption.value = "Heard [$engine]: \"$heard\""
                    processTranscript(
                        text = heard,
                        language = outcome.result.language,
                        sttEngine = engine,
                        settings = settings,
                        speakReply = true
                    )
                }
                is SttOutcome.RateLimited -> {
                    val msg = "All STT engines are rate limited (${outcome.retryAfterSec}s). You can still type."
                    _orbState.value = OrbState.LIMITED
                    _liveCaption.value = msg
                    appendMessage(MessageRole.SYSTEM, msg, toolTag = "stt.ratelimit")
                    speakWithBargeGuard(msg, "en", settings)
                }
                is SttOutcome.Unavailable -> {
                    val msg = "No STT engine ready. Add Groq/Gemini key & model in Settings (or bundle Vosk model)."
                    _orbState.value = if (_isServiceActive.value) OrbState.LISTENING else OrbState.IDLE
                    _liveCaption.value = msg
                    appendMessage(MessageRole.SYSTEM, msg, toolTag = "stt.unconfigured")
                    DebugLog.warn("VoiceCoord", outcome.reason)
                }
                is SttOutcome.Failed -> {
                    val msg = "Couldn't transcribe audio: ${outcome.reason}"
                    _orbState.value = if (_isServiceActive.value) OrbState.LISTENING else OrbState.IDLE
                    _liveCaption.value = msg
                    DebugLog.warn("VoiceCoord", msg)
                }
            }
        }
    }

    private suspend fun processTranscript(
        text: String,
        language: String,
        sttEngine: String,
        settings: KairosSettings,
        speakReply: Boolean,
        isAnswerChip: Boolean = false,
        onStatus: ((String) -> Unit)? = null
    ): com.kairos.agent.brain.FastPathResult? {
        // Core Loop Fix: block empty/blank transcripts completely (no LLM call, no spoken fallback)
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            DebugLog.info("VoiceCoord", "Blocked blank STT transcript ($sttEngine) — no LLM call, no reply")
            _orbState.value = if (_isServiceActive.value && !_isPaused.value) OrbState.LISTENING else OrbState.IDLE
            return null
        }
        // Clear previous emergency stop & stale SG1/SG2 cards when user initiates a fresh command
        com.kairos.agent.device.ShizukuShellExecutor.instance?.clearEmergencyStop()
        val sessionId = ttsChain.speechCoordinator.beginSession("new_turn") {
            ttsChain.stopAudioOnly("superseded_by_new_turn")
        }
        if (!isAnswerChip) {
            onNewCommand?.invoke()
        }

        // Ensure brain always has our shared conversationContext even if lazily created later
        router.agentBrain?.conversationContext = conversationContext
        conversationContext.recordUserTurn(cleanText)
        appendMessage(MessageRole.USER, cleanText, engineTag = sttEngine)
        _orbState.value = OrbState.THINKING
        _liveCaption.value = "Routing \"$cleanText\"…"
        onStatus?.invoke("Routing \"$cleanText\"…")

        val startMs = System.currentTimeMillis()
        router.agentBrain?.providerChain?.beginTurn("planner")
        val timedResult = withTimeoutOrNull(com.kairos.agent.core.AgentConfig.TURN_WATCHDOG_MS) {
            router.route(
                rawInput = cleanText,
                detectedLanguage = language,
                listenerRunning = _isServiceActive.value && !_isPaused.value,
                settings = settings,
                isAnswerChip = isAnswerChip,
                onProgress = { progressMsg ->
                    // Silence intermediate readouts: visual caption only, never TTS
                    if (ttsChain.speechCoordinator.isSessionActive(sessionId)) {
                        _orbState.value = OrbState.ACTING
                        _liveCaption.value = progressMsg
                        onStatus?.invoke(progressMsg)
                    }
                }
            )
        }
        val result = if (timedResult != null) {
            timedResult
        } else {
            val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            val parsedFallback = com.kairos.agent.brain.FastCommandRouter.parse(cleanText, language)
            val showedCard = parsedFallback != null && pendingTaskManager.showConfirmationCardForParse(parsedFallback, cleanText, language) != null
            val chain = router.agentBrain?.providerChain
            val timeoutMsg = chain?.buildTimeoutMessage(elapsedMs, showedCard)
                ?: "Timed out in planner stage after ${(elapsedMs + 500L) / 1000L}s (no provider invoked)."
            DebugLog.warn(
                "VoiceCoord",
                "Turn watchdog fired after ${elapsedMs}ms (attempted=${chain?.lastAttemptedProviders}, stage=${chain?.lastStage}, status=${chain?.lastHttpStatus}, card=$showedCard)"
            )
            com.kairos.agent.brain.FastPathResult(
                toolTag = "turn.timeout",
                replyText = timeoutMsg,
                spokenText = if (showedCard) "Timed out. Confirmation card ready." else timeoutMsg.substringBefore('.'),
                language = language,
                route = "timeout",
                forceLocalTts = true
            )
        }

        // Stale scope rule: staleness may ONLY drop spoken audio. Chat bubbles, confirmation cards,
        // ask_user questions, results, and errors are ALWAYS shown (marked "(late)" if superseded).
        val activeNow = ttsChain.speechCoordinator.currentSessionId()
        val isLate = ttsChain.speechCoordinator.isStale(sessionId)
        val displayReply = if (isLate && !result.replyText.endsWith("(late)")) {
            "${result.replyText} (late)"
        } else {
            result.replyText
        }
        if (isLate) {
            DebugLog.info(
                "VoiceCoord",
                "STALE text shown late session=$sessionId (active=$activeNow) tool=${result.toolTag}"
            )
        }

        if (result.toolTag == "voice_msg.pick_file") {
            _requestAudioFilePicker.value = true
        }
        val durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        val isErr = result.toolTag.endsWith(".failed") ||
            result.toolTag.endsWith(".miss") ||
            result.toolTag == "turn.timeout" ||
            result.toolTag.contains("serpapi_key_missing") ||
            result.toolTag.contains("serpapi_http_") ||
            result.toolTag.contains("serpapi_network_error") ||
            result.toolTag.contains("serpapi_empty_") ||
            result.toolTag.contains("serpapi_api_error") ||
            result.toolTag.contains("serpapi_no_results") ||
            result.toolTag.contains("serpapi_unsupported_engine")
        val resolvedTargetApp = if (result.targetApp != "-") result.targetApp else (pendingTask.value?.slot("app") ?: "-")
        val slotSummary = pendingTask.value?.slots?.entries?.joinToString(",") { "${it.key}=${it.value.value}" }.orEmpty()
        val activeProvider = router.agentBrain?.providerChain?.lastActiveProvider.orEmpty().ifBlank { "local" }

        DebugLog.logRoute(
            input = cleanText,
            route = result.route,
            slots = slotSummary,
            durationMs = durationMs,
            outcome = result.toolTag,
            provider = if (result.route in setOf("fast", "fast_voice", "preset", "local", "local_auto", "teach", "teach_replay", "skill")) "local" else activeProvider,
            status = if (isErr) "fail" else "ok"
        )

        actionAuditLog.record(
            rawStt = cleanText,
            route = result.route,
            toolOrRoute = result.toolTag,
            targetApp = resolvedTargetApp,
            result = if (isErr) "failed" else displayReply.take(80),
            error = if (isErr) displayReply.take(80) else ""
        )

        if (!isErr && settings.passiveSkillSuggestions &&
            result.route !in setOf("teach", "teach_replay", "local_auto", "preset", "skill") &&
            result.toolTag !in setOf("dialog.ask", "dialog.confirm", "turn.timeout")
        ) {
            router.teachRecorder?.observeCompletedActionSignature(
                rawGoal = cleanText,
                signature = "${result.route}:${result.toolTag}:$resolvedTargetApp",
                enabled = true
            )
        }

        if (settings.memoryEnabled && result.toolTag != "memory.clear_all" && result.toolTag != "memory.working_clear") {
            memoryRepository.workingMemory.recordTurn(text, result.replyText, result.toolTag)
            scope.launch(Dispatchers.IO) {
                memoryRepository.logEpisode(
                    userRequest = text,
                    toolsUsed = result.toolTag,
                    outcome = if (isErr) "miss" else "ok",
                    summary = result.replyText,
                    durationMs = durationMs
                )
                if (!result.toolTag.startsWith("memory.")) {
                    memoryRepository.extractFactsFromTurn(text, settings)
                }
            }
        }

        if (!isLate) {
            when (result.controlAction) {
                ControlAction.STOP -> {
                    ttsChain.stopAudioOnly("voice_stop_command")
                    _orbState.value = if (_isServiceActive.value) OrbState.LISTENING else OrbState.IDLE
                }
                ControlAction.PAUSE -> {
                    _isPaused.value = true
                    listener.setPaused(true)
                    _orbState.value = OrbState.IDLE
                }
                ControlAction.RESUME -> {
                    _isPaused.value = false
                    listener.setPaused(false)
                    _orbState.value = if (_isServiceActive.value) OrbState.LISTENING else OrbState.IDLE
                }
                ControlAction.NONE -> {
                    _orbState.value = OrbState.ACTING
                }
            }
            _liveCaption.value = displayReply
        }

        if (result.undoRecords.isNotEmpty()) lastUndoRecords = result.undoRecords
        val msgId = UUID.randomUUID().toString()
        val nowMsgMs = System.currentTimeMillis()
        conversationContext.recordAssistantTurn(
            text = displayReply,
            toolTag = result.toolTag,
            providerTag = activeProvider,
            id = msgId,
            timestampMs = nowMsgMs
        )
        _messages.update {
            it + ChatMessage(
                id = msgId,
                role = MessageRole.AGENT,
                text = displayReply,
                timestampMs = nowMsgMs,
                toolTag = result.toolTag,
                engineTag = "$sttEngine → …",
                techniqueTag = result.techniqueTag,
                choices = result.choices,
                offerSaveSkill = result.offerSaveSkill,
                skillGoal = result.skillGoal,
                undoCount = result.undoRecords.size
            )
        }

        val useLocalTtsOnly = result.forceLocalTts ||
            settings.localOnlyMode ||
            rateLimitManager.areAllConfiguredLlmsBlocked(settings)
        val spokenText = if (result.toolTag.startsWith("send_voice_message")) {
            when {
                result.toolTag.endsWith(".sent") -> if (result.language == "ml") "വോയ്സ് സന്ദേശം അയച്ചു." else "Voice message sent."
                result.toolTag.endsWith(".unconfirmed") -> if (result.language == "ml") "വോയ്സ് സന്ദേശം ഉറപ്പാക്കാനായില്ല." else "Voice message unconfirmed."
                else -> if (result.language == "ml") "വോയ്സ് സന്ദേശം അയയ്ക്കാനായില്ല." else "Voice message failed."
            }
        } else {
            result.spokenText
        }
        val spokenEngine = if (speakReply && !isLate) {
            speakWithBargeGuard(spokenText, result.language, settings, localOnly = useLocalTtsOnly, sessionId = sessionId)
        } else if (!speakReply) {
            "text-only"
        } else {
            DebugLog.info(
                "VoiceCoord",
                "STALE audio dropped session=$sessionId (active=${ttsChain.speechCoordinator.currentSessionId()}) tool=${result.toolTag}"
            )
            SpeechCoordinator.DROPPED_STALE
        }

        _messages.update { list ->
            list.map { m ->
                if (m.id == msgId) m.copy(engineTag = "$sttEngine → $spokenEngine") else m
            }
        }

        DebugLog.logTurn(
            sttRaw = text,
            sttEngine = sttEngine,
            language = result.language,
            routedTool = result.toolTag,
            reply = displayReply,
            ttsEngine = spokenEngine,
            rateLimitState = rateLimitManager.summary()
        )

        if (!isLate) {
            // Restart follow-up window when mic is listening OR when Kairos asked a single hands-free question
            val shouldOpenListenWindow = result.needsMicListen ||
                (_isServiceActive.value && !_isPaused.value &&
                    result.controlAction != ControlAction.PAUSE && result.controlAction != ControlAction.STOP)
            if (shouldOpenListenWindow) {
                wakeWordCoordinator.openFollowUpWindow(settings.followUpWindowSec)
            }

            if (result.controlAction != ControlAction.PAUSE) {
                _orbState.value = if ((_isServiceActive.value && !_isPaused.value) || result.needsMicListen) {
                    OrbState.LISTENING
                } else {
                    OrbState.IDLE
                }
            }
        }
        onStatus?.invoke(displayReply)
        return result
    }

    private suspend fun speakWithBargeGuard(
        text: String,
        language: String,
        settings: KairosSettings,
        localOnly: Boolean = false,
        sessionId: Long = ttsChain.speechCoordinator.currentSessionId()
    ): String {
        if (!ttsChain.speechCoordinator.isSessionActive(sessionId)) {
            return SpeechCoordinator.DROPPED_STALE
        }
        if (SpeechCoordinator.containsLeakedPrompt(text)) {
            DebugLog.warn("VoiceCoord", "Blocked leaked prompt string from speakWithBargeGuard")
            return "blocked_prompt"
        }
        listener.beginTtsSpeaking(bargeInEnabled = settings.bargeInEnabled)
        _orbState.value = OrbState.SPEAKING
        return try {
            // Single serialized SpeechCoordinator mutex path — never bypass directly to AndroidTtsEngine
            ttsChain.speak(
                fullText = text,
                language = language,
                settings = settings,
                sessionId = sessionId,
                localOnly = localOnly
            )
        } finally {
            listener.endTtsSpeaking()
        }
    }

    fun analyzeCameraImage(jpegBytes: ByteArray) {
        turnJob?.cancel()
        val sessionId = ttsChain.speechCoordinator.beginSession("vision_camera") {
            ttsChain.stop("vision_camera")
        }
        turnJob = scope.launch {
            val settings = preferencesRepository.settings.first()
            _orbState.value = OrbState.THINKING
            _liveCaption.value = "Analyzing camera frame…"
            val chain = com.kairos.agent.brain.ProviderChain(rateLimitManager)
            val sys = "You are Kairos vision. Briefly describe what is in this photo in under 25 words. Reply ONLY with JSON: {\"tool\":\"done\",\"summary\":\"<description>\"}"
            val res = chain.decideNextAction(sys, "What am I looking at?", jpegBytes, settings)
            if (!ttsChain.speechCoordinator.isSessionActive(sessionId)) return@launch
            val reply = when (res) {
                is com.kairos.agent.brain.LlmOutcome.Action -> res.action.summary ?: "Vision completed."
                is com.kairos.agent.brain.LlmOutcome.Unavailable -> "Configure Groq or Gemini vision model & key in Settings to describe photos."
                is com.kairos.agent.brain.LlmOutcome.RateLimited -> "Vision provider rate-limited (${res.retryAfterSec}s)."
                is com.kairos.agent.brain.LlmOutcome.Failed -> "Vision failed: ${res.reason}"
            }
            appendMessage(MessageRole.AGENT, reply, toolTag = "vision.camera")
            _liveCaption.value = reply
            speakWithBargeGuard(reply, "en", settings, sessionId = sessionId)
            wakeWordCoordinator.openFollowUpWindow(settings.followUpWindowSec)
            _orbState.value = if (_isServiceActive.value && !_isPaused.value) OrbState.LISTENING else OrbState.IDLE
        }
    }

    fun runRoutingTests() {
        val samples = listOf(
            "send hi to hamraz in WhatsApp" to "SendMessage",
            "send voice message to hamraz in WhatsApp saying hello" to "SendMessage",
            "turn wifi on" to "WifiToggle"
        )
        val out = samples.map { (phrase, expectedType) ->
            val t0 = System.nanoTime()
            val parsed = com.kairos.agent.brain.FastCommandRouter.parse(phrase, "en")
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
            val routeName = parsed?.javaClass?.simpleName ?: "none"
            val ok = routeName == expectedType
            val slots = when (parsed) {
                is com.kairos.agent.brain.ParsedLocalCommand.SendMessage ->
                    "ch=${parsed.channel},contact=${parsed.contact},voice=${parsed.isVoiceNote},body=${parsed.body}"
                is com.kairos.agent.brain.ParsedLocalCommand.WifiToggle ->
                    "enabled=${parsed.enabled}"
                else -> "-"
            }
            DebugLog.logRoute(
                input = phrase,
                route = "test:$routeName",
                slots = slots,
                durationMs = ms,
                outcome = if (ok) "pass" else "fail",
                provider = "local",
                status = if (ok) "ok" else "fail"
            )
            RoutingSampleResult(phrase, ok, routeName, slots, ms)
        }
        _routingTestResults.value = out
    }

    fun setOrbStatePreview(state: OrbState) {
        _orbState.value = state
        _liveCaption.value = state.statusHint
    }

    fun startNewConversation(assistantName: String = com.kairos.agent.core.AgentConfig.DEFAULT_ASSISTANT_NAME) {
        conversationContext.startNewConversation()
        val name = assistantName.trim().ifBlank { com.kairos.agent.core.AgentConfig.DEFAULT_ASSISTANT_NAME }
        _messages.value = listOf(
            ChatMessage(
                id = "welcome-${UUID.randomUUID().toString().take(8)}",
                role = MessageRole.AGENT,
                text = "$name started a fresh conversation. What are we working on?",
                timestampMs = System.currentTimeMillis(),
                toolTag = "conversation.new"
            )
        )
    }

    private fun appendMessage(
        role: MessageRole,
        text: String,
        toolTag: String? = null,
        engineTag: String? = null
    ) {
        val msg = ChatMessage(
            id = UUID.randomUUID().toString(),
            role = role,
            text = text,
            timestampMs = System.currentTimeMillis(),
            toolTag = toolTag,
            engineTag = engineTag
        )
        _messages.update { it + msg }
    }
}
