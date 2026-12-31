package com.kairos.agent.core

import android.content.Context
import com.kairos.agent.brain.BenchmarkRunner
import com.kairos.agent.brain.GeminiLiveSession
import com.kairos.agent.brain.Planner
import com.kairos.agent.device.CallActionExecutor
import com.kairos.agent.device.CloudTtsCallClient
import com.kairos.agent.device.LiveScreenStream
import com.kairos.agent.device.OverlayController
import com.kairos.agent.device.ShizukuBridge
import com.kairos.agent.device.ShizukuShellExecutor
import com.kairos.agent.device.SmartHomeClient
import com.kairos.agent.memory.KairosDatabase
import com.kairos.agent.memory.MemoryRepository
import com.kairos.agent.proactive.RoutineEngine
import com.kairos.agent.voice.VoiceCoordinator
import com.kairos.agent.voice.WakeWordCoordinator
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Manual dependency container (no Hilt) wired once inside KairosApplication.
 */
class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    val preferencesRepository: PreferencesRepository = PreferencesRepository(appContext)
    val database: KairosDatabase = KairosDatabase.getInstance(appContext)
    val memoryRepository: MemoryRepository = MemoryRepository(database.memoryDao())
    val liveScreenStream: LiveScreenStream = LiveScreenStream(appContext)
    val routineEngine: RoutineEngine = RoutineEngine(appContext)
    val smartHomeClient: SmartHomeClient = SmartHomeClient()
    val wakeWordCoordinator: WakeWordCoordinator = WakeWordCoordinator()
    val shizukuBridge: ShizukuBridge = ShizukuBridge(appContext)
    val shizukuShellExecutor: ShizukuShellExecutor = ShizukuShellExecutor(appContext).also {
        ShizukuShellExecutor.instance = it
        it.registerListeners()
    }
    val teachRecorder: com.kairos.agent.teach.TeachRecorder = com.kairos.agent.teach.TeachRecorder(appContext)
    val secureTokenStore: SecureTokenStore = SecureTokenStore(appContext)
    val cloudTtsCallClient: CloudTtsCallClient = CloudTtsCallClient()
    val timeArchaeologist: com.kairos.agent.intelligence.TimeArchaeologist =
        com.kairos.agent.intelligence.TimeArchaeologist(appContext)
    val privacySentinel: com.kairos.agent.intelligence.PrivacySentinel =
        com.kairos.agent.intelligence.PrivacySentinel(appContext)
    val voiceCoordinator: VoiceCoordinator = VoiceCoordinator(
        appContext,
        preferencesRepository,
        memoryRepository,
        wakeWordCoordinator
    )
    val callActionExecutor: CallActionExecutor = CallActionExecutor(
        context = appContext,
        shizukuRunner = { cmd ->
            if (!shizukuShellExecutor.isActive()) false
            else shizukuShellExecutor.execShell(cmd, preset = "call_action").exitCode == 0
        },
        cloudTtsClient = cloudTtsCallClient,
        cloudAuthTokenProvider = {
            secureTokenStore.readToken(SecureTokenStore.KEY_CLOUD_CALL_TOKEN)
        },
        speakerTtsPlayer = { spokenText ->
            val currentSettings = preferencesRepository.settings.first()
            val usedEngine = voiceCoordinator.ttsChain.speak(spokenText, "en", currentSettings)
            usedEngine.isNotBlank() && usedEngine != "none"
        },
        micListenerPauser = { paused ->
            if (paused) {
                voiceCoordinator.listener.setPaused(true)
            } else if (voiceCoordinator.isServiceActive.value && !voiceCoordinator.isPaused.value) {
                voiceCoordinator.listener.setPaused(false)
            }
        }
    )
    val geminiLiveSession: GeminiLiveSession = GeminiLiveSession(
        rateLimitManager = voiceCoordinator.rateLimitManager,
        scope = voiceCoordinator.scope
    )
    lateinit var teachReplayer: com.kairos.agent.teach.TeachReplayer
        private set
    lateinit var agentRouter: AgentRouter
        private set
    lateinit var planner: Planner
        private set
    lateinit var benchmarkRunner: BenchmarkRunner
        private set

    val overlayController: OverlayController = OverlayController(
        context = appContext,
        onStopClicked = {
            voiceCoordinator.triggerStop()
            if (::planner.isInitialized) planner.stop()
            if (::benchmarkRunner.isInitialized) benchmarkRunner.stop()
            geminiLiveSession.disconnect()
            liveScreenStream.stop()
        },
        onMicClicked = {
            if (!voiceCoordinator.isServiceActive.value) {
                voiceCoordinator.startListeningService()
            } else {
                voiceCoordinator.togglePause()
            }
        }
    )

    init {
        planner = Planner(
            context = appContext,
            scope = voiceCoordinator.scope,
            memoryRepository = memoryRepository,
            liveScreenStream = liveScreenStream,
            overlayController = overlayController,
            rateLimitManager = voiceCoordinator.rateLimitManager
        )
        benchmarkRunner = BenchmarkRunner(
            scope = voiceCoordinator.scope,
            toolRegistry = planner.toolRegistry,
            verifier = planner.verifier,
            traceStore = planner.traceStore,
            genericSkills = planner.genericSkills,
            context = appContext
        )
        val brain = com.kairos.agent.brain.AgentBrain(
            memoryRepository = memoryRepository,
            toolRegistry = planner.toolRegistry,
            rateLimitManager = voiceCoordinator.rateLimitManager,
            context = appContext,
            verifier = planner.verifier,
            genericSkills = planner.genericSkills,
            traceStore = planner.traceStore,
            voiceMessageSender = voiceCoordinator.voiceMessageSender,
            pauseListener = { voiceCoordinator.listener.setPaused(true) },
            resumeListener = {
                if (voiceCoordinator.isServiceActive.value && !voiceCoordinator.isPaused.value) {
                    voiceCoordinator.listener.setPaused(false)
                }
            }
        )
        teachReplayer = com.kairos.agent.teach.TeachReplayer(
            context = appContext,
            memoryRepository = memoryRepository,
            providerChain = brain.providerChain,
            modelRunner = com.kairos.agent.teach.TeachActionModelRunner(appContext),
            traceStore = planner.traceStore
        )
        agentRouter = AgentRouter(
            context = appContext,
            providerChain = brain.providerChain,
            preferencesRepository = preferencesRepository,
            toolRegistry = planner.toolRegistry,
            ttsChain = voiceCoordinator.ttsChain,
            teachReplayer = teachReplayer,
            fastPathRouter = voiceCoordinator.router
        )
        brain.securityGateManager = voiceCoordinator.securityGateManager
        brain.teachReplayer = teachReplayer
        voiceCoordinator.router.agentBrain = brain
        voiceCoordinator.router.shizukuExecutor = shizukuShellExecutor
        voiceCoordinator.router.toolRegistry = planner.toolRegistry
        voiceCoordinator.router.teachRecorder = teachRecorder
        voiceCoordinator.router.teachReplayer = teachReplayer
        voiceCoordinator.router.callActionExecutor = callActionExecutor
        voiceCoordinator.router.presetRegistry = com.kairos.agent.brain.ShizukuPresetRegistry(
            context = appContext,
            preferencesRepository = preferencesRepository
        )
        voiceCoordinator.router.onEnableShizukuPref = {
            voiceCoordinator.scope.launch {
                preferencesRepository.updateBool(SettingBoolKey.SHIZUKU_EXP, true)
            }
        }
        voiceCoordinator.pendingTaskManager.llmFrameExtractor = { text, pending, _ ->
            val settings = preferencesRepository.settings.first()
            if (settings.localOnlyMode || voiceCoordinator.rateLimitManager.areAllConfiguredLlmsBlocked(settings)) {
                null
            } else {
                brain.providerChain.extractIntentFrame(text, pending, settings)
            }
        }
        voiceCoordinator.activeTaskStopSummaryProvider = {
            if (planner.isRunning.value) planner.getStopSummary()
            else brain.getStopSummary()
        }
        voiceCoordinator.onNewCommand = {
            planner.clearStaleSubgoals()
        }
        voiceCoordinator.onGlobalStop = {
            voiceCoordinator.pendingTaskManager.cancelTask()
            planner.stop()
            planner.clearStaleSubgoals()
            geminiLiveSession.disconnect()
        }
        geminiLiveSession.onDegradeToFrameSampling = { reason ->
            DebugLog.warn("GeminiLive", "Falling back to Planner keyframe sampling: $reason")
        }
    }
}
