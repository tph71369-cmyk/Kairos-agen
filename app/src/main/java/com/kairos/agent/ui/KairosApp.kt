package com.kairos.agent.ui

import androidx.annotation.StringRes
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.R
import com.kairos.agent.ui.components.DebugLogSheet
import com.kairos.agent.ui.components.KairosMark
import com.kairos.agent.ui.theme.KairosTheme
import com.kairos.agent.ui.theme.AetherBgSecondary
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherSurfaceElevated
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherTextMuted
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.voice.BargeInController
import kotlinx.coroutines.launch

object KairosRoutes {
    const val HOME = "home"
    const val JARVIS = "jarvis"
    const val APP_BLOCKING = "app_blocking"
    const val ANALYTICS = "analytics"
    const val AGENT_VIEW = "agent_view"
    const val MEMORY = "memory"
    const val SETTINGS = "settings"
    const val READINESS = "readiness"
    const val ROUTINES = "routines"
    const val SKILL_EDITOR = "skill_editor"
    const val TASKS = "tasks_study"
    const val DIAGNOSTICS = "diagnostics"
    const val STUDY_COMPANION = "study_companion"
    const val MISSION_CONTROL = "mission_control"
    const val MEMORY_PALACE = "memory_palace"
    const val FILE_ASSISTANT = "file_assistant"
    const val RESEARCH_WORKFLOWS = "research_workflows"
    const val DAILY_PLANNER = "daily_planner"
    const val TIME_ARCHAEOLOGIST = "time_archaeologist"
    const val PRIVACY_SENTINEL = "privacy_sentinel"
    const val SERVICE_DIAGNOSTICS = "service_diagnostics"
    const val KNOWLEDGE_GRAPH = "knowledge_graph"
    const val PARALLEL_LIFE_SIMULATOR = "parallel_life_simulator"
    const val CONVERSATION_BRIDGE = "conversation_bridge"
}

private data class NavDestination(
    val route: String,
    @param:StringRes val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
)

private val TopDestinations = listOf(
    NavDestination(KairosRoutes.HOME, R.string.nav_home, Icons.Filled.Home, Icons.Outlined.Home, "nav_home"),
    NavDestination(KairosRoutes.TASKS, R.string.nav_study, Icons.Filled.Shield, Icons.Outlined.Shield, "nav_study"),
    NavDestination(KairosRoutes.ANALYTICS, R.string.nav_analytics, Icons.Filled.BarChart, Icons.Outlined.BarChart, "nav_analytics"),
    NavDestination(KairosRoutes.SETTINGS, R.string.nav_settings, Icons.Filled.Settings, Icons.Outlined.Settings, "nav_settings")
)

@Composable
fun KairosApp(
    viewModel: KairosViewModel,
    openStudyEvent: kotlinx.coroutines.flow.StateFlow<Long>? = null
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val orbState by viewModel.orbState.collectAsStateWithLifecycle()
    val hudStatus by viewModel.hudStatus.collectAsStateWithLifecycle()
    val liveCaption by viewModel.liveCaption.collectAsStateWithLifecycle()
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val composerText by viewModel.composerText.collectAsStateWithLifecycle()
    val showDebugSheet by viewModel.showDebugSheet.collectAsStateWithLifecycle()
    val isServiceActive by viewModel.isServiceActive.collectAsStateWithLifecycle()
    val sttTestRunning by viewModel.sttTestRunning.collectAsStateWithLifecycle()
    val sttTestReports by viewModel.sttTestReports.collectAsStateWithLifecycle()
    val llmTestRunning by viewModel.llmTestRunning.collectAsStateWithLifecycle()
    val llmTestReports by viewModel.llmTestReports.collectAsStateWithLifecycle()
    val micCalRunning by viewModel.micCalRunning.collectAsStateWithLifecycle()
    val micCalStatus by viewModel.micCalStatus.collectAsStateWithLifecycle()
    val wakeTestRunning by viewModel.wakeTestRunning.collectAsStateWithLifecycle()
    val wakeTestResult by viewModel.wakeTestResult.collectAsStateWithLifecycle()
    val voskStatus by viewModel.voskStatus.collectAsStateWithLifecycle()
    val followUpRemainingSec by viewModel.followUpRemainingSec.collectAsStateWithLifecycle()
    val pendingTask by viewModel.pendingTask.collectAsStateWithLifecycle()
    val dialogTestResults by viewModel.dialogTestResults.collectAsStateWithLifecycle()
    val recordingCountdownSec by viewModel.recordingCountdownSec.collectAsStateWithLifecycle()
    val recordingPrompt by viewModel.recordingPrompt.collectAsStateWithLifecycle()
    val requestAudioFilePicker by viewModel.requestAudioFilePicker.collectAsStateWithLifecycle()
    val routingTestResults by viewModel.routingTestResults.collectAsStateWithLifecycle()

    val context = androidx.compose.ui.platform.LocalContext.current
    val appContainer = (context.applicationContext as com.kairos.agent.KairosApplication).container
    val plannerModel by appContainer.planner.activePlannerModel.collectAsStateWithLifecycle()
    val plannerFallback by appContainer.planner.fallbackBanner.collectAsStateWithLifecycle()
    val lastSkillRunReport by appContainer.teachReplayer.lastRunReport.collectAsStateWithLifecycle()
    val brainChain = appContainer.voiceCoordinator.router.agentBrain?.providerChain
    val brainModel: String
    val brainFallback: String?
    if (brainChain != null) {
        val m by brainChain.activePlannerModel.collectAsStateWithLifecycle()
        val f by brainChain.fallbackBanner.collectAsStateWithLifecycle()
        brainModel = m
        brainFallback = f
    } else {
        brainModel = ""
        brainFallback = null
    }
    androidx.compose.runtime.LaunchedEffect(hudStatus.quotaCountdownSec) {
        if (hudStatus.quotaCountdownSec == 0) {
            appContainer.planner.clearFallbackBannerIfHealthy()
            brainChain?.clearFallbackBannerIfHealthy()
        }
    }
    val activePlannerModel = if (brainFallback != null) brainModel else plannerModel.ifBlank { brainModel }
    val activeFallbackBanner = if (hudStatus.quotaCountdownSec == 0) null else (brainFallback ?: plannerFallback)

    val micPermissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) viewModel.toggleListeningService()
    }

    val audioFilePickerLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            viewModel.attachAudioFileUri(uri.toString())
        }
    }

    androidx.compose.runtime.LaunchedEffect(requestAudioFilePicker) {
        if (requestAudioFilePicker) {
            viewModel.consumeAudioFilePickerRequest()
            audioFilePickerLauncher.launch("audio/*")
        }
    }

    fun onToggleMicService() {
        if (isServiceActive) {
            viewModel.togglePause()
            return
        }
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) {
            viewModel.toggleListeningService()
        } else {
            micPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
        }
    }

    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination

    val appScope = androidx.compose.runtime.rememberCoroutineScope()
    val teachDraft by appContainer.teachRecorder.pendingDraft.collectAsStateWithLifecycle()
    val teachCandidates by appContainer.teachRecorder.pendingCandidates.collectAsStateWithLifecycle()
    val showTeachVarPicker by appContainer.teachRecorder.showVariablePicker.collectAsStateWithLifecycle()
    val allSkills by appContainer.memoryRepository.skills.collectAsStateWithLifecycle(initialValue = emptyList())
    val activeTtsModel by viewModel.activeTtsModel.collectAsStateWithLifecycle()
    val lastTtsError by viewModel.lastTtsError.collectAsStateWithLifecycle()
    val cooldownMap by appContainer.voiceCoordinator.rateLimitManager.countdownsSec.collectAsStateWithLifecycle()
    val editingSkillId = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<Long?>(null) }

    val providerHealthPills = androidx.compose.runtime.remember(settings, cooldownMap) {
        val rl = appContainer.voiceCoordinator.rateLimitManager
        listOf(
            "Groq" to rl.providerHealthLabel("groq_llm", settings.groqApiKey.isNotBlank()),
            "Gemini" to rl.providerHealthLabel("gemini_llm", settings.geminiApiKey.isNotBlank()),
            "OpenRouter" to rl.providerHealthLabel("openrouter_llm", settings.openRouterApiKey.isNotBlank())
        )
    }

    androidx.compose.runtime.LaunchedEffect(teachDraft) {
        if (teachDraft != null && currentDestination?.route != KairosRoutes.SKILL_EDITOR) {
            navController.navigate(KairosRoutes.SKILL_EDITOR)
        }
    }

    fun startTeachModeNow() {
        appContainer.teachRecorder.startRecording()
    }

    fun navigateTop(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    val studyEventTs = if (openStudyEvent != null) {
        val ts by openStudyEvent.collectAsStateWithLifecycle()
        ts
    } else 0L
    androidx.compose.runtime.LaunchedEffect(studyEventTs) {
        if (studyEventTs > 0L) {
            navigateTop(KairosRoutes.TASKS)
        }
    }

    // Wire interruptible barge-in hooks so any voice/gesture interrupt stops TTS immediately
    androidx.compose.runtime.LaunchedEffect(Unit) {
        BargeInController.registerHooks(
            stopSpeech = { viewModel.triggerStop() },
            openFollowUpMic = {
                if (!isServiceActive) onToggleMicService()
            }
        )
    }

    KairosTheme(reduceMotion = settings.reduceMotion) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
        ) {
            val useRail = maxWidth >= 840.dp
            val currentRoute = currentDestination?.route
            val hideChrome = currentRoute == KairosRoutes.JARVIS || currentRoute == KairosRoutes.SKILL_EDITOR
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                contentWindowInsets = WindowInsets.safeDrawing,
                bottomBar = {
                    if (!useRail && !hideChrome) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(AetherBgSecondary)
                                .navigationBarsPadding()
                        ) {
                            HorizontalDivider(thickness = 1.dp, color = AetherBorder)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 66.dp),
                                horizontalArrangement = Arrangement.SpaceEvenly,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TopDestinations.forEach { dest ->
                                    val selected = currentDestination?.hierarchy?.any { it.route == dest.route } == true
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 62.dp)
                                            .clickable { navigateTop(dest.route) }
                                            .padding(top = 8.dp, bottom = 6.dp)
                                            .testTag(dest.testTag),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                            contentDescription = stringResource(dest.labelRes),
                                            tint = if (selected) AetherAccent else AetherTextMuted
                                        )
                                        Text(
                                            text = stringResource(dest.labelRes),
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                                            ),
                                            color = if (selected) AetherTextPrimary else AetherTextMuted,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Spacer(
                                            modifier = Modifier
                                                .width(if (selected) 26.dp else 0.dp)
                                                .height(2.5.dp)
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(if (selected) AetherAccent else Color.Transparent)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            ) { innerPadding ->
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    if (useRail) {
                        NavigationRail(
                            containerColor = AetherBgSecondary,
                            header = {
                                Spacer(modifier = Modifier.height(8.dp))
                                KairosMark(size = 24.dp)
                                Spacer(modifier = Modifier.height(12.dp))
                            },
                            modifier = Modifier.windowInsetsPadding(WindowInsets(0, 0, 0, 0))
                        ) {
                            TopDestinations.forEach { dest ->
                                val selected = currentDestination?.hierarchy?.any { it.route == dest.route } == true
                                NavigationRailItem(
                                    selected = selected,
                                    onClick = { navigateTop(dest.route) },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                            contentDescription = stringResource(dest.labelRes)
                                        )
                                    },
                                    label = {
                                        Text(
                                            text = stringResource(dest.labelRes),
                                            maxLines = 1
                                        )
                                    },
                                    colors = NavigationRailItemDefaults.colors(
                                        selectedIconColor = AetherAccent,
                                        selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                        indicatorColor = AetherSurfaceElevated,
                                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                    ),
                                    modifier = Modifier.testTag(dest.testTag)
                                )
                            }
                        }
                        VerticalDivider(thickness = 1.dp, color = AetherBorder)
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxSize(),
                        contentAlignment = Alignment.TopCenter
                    ) {
                        val animDur = if (settings.reduceMotion) 0 else 190
                        NavHost(
                            navController = navController,
                            startDestination = KairosRoutes.HOME,
                            enterTransition = { fadeIn(animationSpec = tween(animDur)) },
                            exitTransition = { fadeOut(animationSpec = tween((animDur * 0.8f).toInt())) },
                            popEnterTransition = { fadeIn(animationSpec = tween(animDur)) },
                            popExitTransition = { fadeOut(animationSpec = tween((animDur * 0.8f).toInt())) },
                            modifier = Modifier.fillMaxSize()
                        ) {
                            composable(KairosRoutes.HOME) {
                                HomeScreen(
                                    orbState = orbState,
                                    status = hudStatus,
                                    liveCaption = liveCaption,
                                    messages = messages,
                                    composerText = composerText,
                                    isMicServiceActive = isServiceActive,
                                    uiTestMode = settings.uiTestMode,
                                    followUpRemainingSec = followUpRemainingSec,
                                    audioLevelProvider = viewModel::readAudioLevel,
                                    onSelectOrbState = viewModel::selectOrbState,
                                    onTogglePause = { onToggleMicService() },
                                    onStop = viewModel::triggerStop,
                                    onComposerChange = viewModel::updateComposerText,
                                    onSend = viewModel::sendMessage,
                                    onChoiceClick = viewModel::sendChoiceAnswer,
                                    onOpenLogs = { viewModel.setDebugSheetVisible(true) },
                                    onOpenReadiness = { navigateTop(KairosRoutes.READINESS) },
                                    onOpenMemory = { navigateTop(KairosRoutes.MEMORY) },
                                    onOpenRoutines = { navController.navigate(KairosRoutes.ROUTINES) },
                                    onUndoChanges = viewModel::undoLastChanges,
                                    onSaveSkill = viewModel::saveSkillFromGoal,
                                    pendingTask = pendingTask,
                                    activePlannerModel = activePlannerModel,
                                    fallbackBanner = activeFallbackBanner,
                                    recordingPrompt = recordingPrompt,
                                    recordingCountdownSec = recordingCountdownSec,
                                    onRunPendingTask = viewModel::runPendingTaskNow,
                                    onCancelPendingTask = viewModel::cancelPendingTask,
                                    onEditPendingSlot = viewModel::editPendingSlot,
                                    localOnlyMode = settings.localOnlyMode,
                                    onToggleLocalOnlyMode = {
                                        viewModel.updateSettingBool(
                                            com.kairos.agent.core.SettingBoolKey.LOCAL_ONLY_MODE,
                                            !settings.localOnlyMode
                                        )
                                    },
                                    onStartTeachMode = ::startTeachModeNow,
                                    taughtSkills = allSkills,
                                    onRunSkill = { skill ->
                                        viewModel.sendMessage("run ${skill.intentKey}")
                                    },
                                    onOpenTasks = { navigateTop(KairosRoutes.TASKS) },
                                    onOpenDiagnostics = { navController.navigate(KairosRoutes.DIAGNOSTICS) },
                                    onOpenJarvis = { navController.navigate(KairosRoutes.JARVIS) },
                                    onOpenAppBlocking = { navController.navigate(KairosRoutes.APP_BLOCKING) },
                                    onOpenSettings = { navigateTop(KairosRoutes.SETTINGS) },
                                    onOpenAgentView = { navController.navigate(KairosRoutes.AGENT_VIEW) },
                                    onOpenAnalytics = { navigateTop(KairosRoutes.ANALYTICS) },
                                    onOpenStudyCompanion = { navController.navigate(KairosRoutes.STUDY_COMPANION) },
                                    onOpenMissionControl = { navController.navigate(KairosRoutes.MISSION_CONTROL) },
                                    onOpenMemoryPalace = { navController.navigate(KairosRoutes.MEMORY_PALACE) },
                                    onOpenFileAssistant = { navController.navigate(KairosRoutes.FILE_ASSISTANT) },
                                    onOpenResearchWorkflows = { navController.navigate(KairosRoutes.RESEARCH_WORKFLOWS) },
                                    onOpenDailyPlanner = { navController.navigate(KairosRoutes.DAILY_PLANNER) },
                                    onOpenTimeArchaeologist = { navController.navigate(KairosRoutes.TIME_ARCHAEOLOGIST) },
                                    onOpenPrivacySentinel = { navController.navigate(KairosRoutes.PRIVACY_SENTINEL) },
                                    assistantName = settings.effectiveAssistantName()
                                )
                            }
                            composable(KairosRoutes.JARVIS) {
                                JarvisAssistantScreen(
                                    orbState = orbState,
                                    liveCaption = liveCaption,
                                    messages = messages,
                                    composerText = composerText,
                                    isMicServiceActive = isServiceActive,
                                    isPaused = hudStatus.isPaused,
                                    followUpRemainingSec = if (isServiceActive && !hudStatus.isPaused) followUpRemainingSec else 0,
                                    audioLevelProvider = viewModel::readAudioLevel,
                                    pendingTask = pendingTask,
                                    activePlannerModel = activePlannerModel,
                                    fallbackBanner = activeFallbackBanner,
                                    recordingPrompt = recordingPrompt,
                                    recordingCountdownSec = recordingCountdownSec,
                                    taughtSkills = allSkills,
                                    localOnlyMode = settings.localOnlyMode,
                                    onToggleLocalOnlyMode = {
                                        viewModel.updateSettingBool(
                                            com.kairos.agent.core.SettingBoolKey.LOCAL_ONLY_MODE,
                                            !settings.localOnlyMode
                                        )
                                    },
                                    onTogglePause = { onToggleMicService() },
                                    onStop = viewModel::triggerStop,
                                    onComposerChange = viewModel::updateComposerText,
                                    onSend = viewModel::sendMessage,
                                    onChoiceClick = viewModel::sendChoiceAnswer,
                                    onUndoChanges = viewModel::undoLastChanges,
                                    onSaveSkill = viewModel::saveSkillFromGoal,
                                    onRunPendingTask = viewModel::runPendingTaskNow,
                                    onCancelPendingTask = viewModel::cancelPendingTask,
                                    onRunSkill = { skill -> viewModel.sendMessage("run ${skill.intentKey}") },
                                    onOpenMemory = { navController.navigate(KairosRoutes.MEMORY) },
                                    onBack = { navController.popBackStack() },
                                    assistantName = settings.effectiveAssistantName(),
                                    onNewConversation = viewModel::startNewConversation
                                )
                            }
                            composable(KairosRoutes.APP_BLOCKING) {
                                AppBlockingScreen(
                                    onBack = { navController.popBackStack() },
                                    onOpenStudyCompanion = { navController.navigate(KairosRoutes.STUDY_COMPANION) }
                                )
                            }
                            composable(KairosRoutes.STUDY_COMPANION) {
                                StudyCompanionScreen(
                                    assistantName = settings.effectiveAssistantName(),
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(KairosRoutes.MISSION_CONTROL) {
                                MissionControlScreen(
                                    assistantName = settings.effectiveAssistantName(),
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(KairosRoutes.MEMORY_PALACE) {
                                val app = context.applicationContext as com.kairos.agent.KairosApplication
                                MemoryPalaceScreen(
                                    memoryRepository = app.container.memoryRepository,
                                    assistantName = settings.effectiveAssistantName(),
                                    onBack = { navController.popBackStack() },
                                    onOpenMemoryManager = { navController.navigate(KairosRoutes.MEMORY) }
                                )
                            }
                            composable(KairosRoutes.KNOWLEDGE_GRAPH) {
                                val app = context.applicationContext as com.kairos.agent.KairosApplication
                                MemoryPalaceScreen(
                                    memoryRepository = app.container.memoryRepository,
                                    assistantName = settings.effectiveAssistantName(),
                                    onBack = { navController.popBackStack() },
                                    onOpenMemoryManager = { navController.navigate(KairosRoutes.MEMORY) },
                                    initialTab = 1
                                )
                            }
                            composable(KairosRoutes.FILE_ASSISTANT) {
                                FileAssistantScreen(
                                    settings = settings,
                                    assistantName = settings.effectiveAssistantName(),
                                    onBack = { navController.popBackStack() },
                                    onOpenAgentView = { navController.navigate(KairosRoutes.AGENT_VIEW) }
                                )
                            }
                            composable(KairosRoutes.RESEARCH_WORKFLOWS) {
                                ResearchWorkflowScreen(
                                    settings = settings,
                                    assistantName = settings.effectiveAssistantName(),
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(KairosRoutes.DAILY_PLANNER) {
                                DailyPlannerScreen(
                                    assistantName = settings.effectiveAssistantName(),
                                    onBack = { navController.popBackStack() },
                                    onOpenSimulator = { navController.navigate(KairosRoutes.PARALLEL_LIFE_SIMULATOR) }
                                )
                            }
                            composable(KairosRoutes.PARALLEL_LIFE_SIMULATOR) {
                                ParallelLifeSimulatorScreen(
                                    assistantName = settings.effectiveAssistantName(),
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(KairosRoutes.CONVERSATION_BRIDGE) {
                                ConversationBridgeScreen(
                                    settings = settings,
                                    providerChain = brainChain,
                                    assistantName = settings.effectiveAssistantName(),
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(KairosRoutes.TIME_ARCHAEOLOGIST) {
                                val app = context.applicationContext as com.kairos.agent.KairosApplication
                                TimeArchaeologistScreen(
                                    archaeologist = app.container.timeArchaeologist,
                                    onBack = { navController.popBackStack() },
                                    onOpenStudyCompanion = { navController.navigate(KairosRoutes.STUDY_COMPANION) },
                                    onOpenStudyTimer = { navigateTop(KairosRoutes.TASKS) },
                                    onOpenAppBlocking = { navController.navigate(KairosRoutes.APP_BLOCKING) },
                                    onOpenDailyPlanner = { navController.navigate(KairosRoutes.DAILY_PLANNER) },
                                    onOpenAnalytics = { navigateTop(KairosRoutes.ANALYTICS) }
                                )
                            }
                            composable(KairosRoutes.PRIVACY_SENTINEL) {
                                val app = context.applicationContext as com.kairos.agent.KairosApplication
                                PrivacySentinelScreen(
                                    sentinel = app.container.privacySentinel,
                                    settings = settings,
                                    onBack = { navController.popBackStack() },
                                    onOpenKairosSettings = { navigateTop(KairosRoutes.SETTINGS) },
                                    onOpenServiceDiagnostics = { navController.navigate(KairosRoutes.SERVICE_DIAGNOSTICS) }
                                )
                            }
                            composable(KairosRoutes.SERVICE_DIAGNOSTICS) {
                                ServiceDiagnosticsScreen(
                                    onBack = { navController.popBackStack() },
                                    onOpenPrivacySentinel = { navController.navigate(KairosRoutes.PRIVACY_SENTINEL) }
                                )
                            }
                            composable(KairosRoutes.ANALYTICS) {
                                val app = context.applicationContext as com.kairos.agent.KairosApplication
                                AnalyticsScreen(
                                    onOpenAppBlocking = { navController.navigate(KairosRoutes.APP_BLOCKING) },
                                    onOpenReadiness = { navController.navigate(KairosRoutes.READINESS) },
                                    onOpenDiagnostics = { navController.navigate(KairosRoutes.DIAGNOSTICS) },
                                    onOpenMemory = { navController.navigate(KairosRoutes.MEMORY) },
                                    onOpenAgentView = { navController.navigate(KairosRoutes.AGENT_VIEW) },
                                    onOpenLogs = { viewModel.setDebugSheetVisible(true) },
                                    onOpenTimeArchaeologist = { navController.navigate(KairosRoutes.TIME_ARCHAEOLOGIST) },
                                    onOpenPrivacySentinel = { navController.navigate(KairosRoutes.PRIVACY_SENTINEL) },
                                    onOpenServiceDiagnostics = { navController.navigate(KairosRoutes.SERVICE_DIAGNOSTICS) },
                                    onOpenKnowledgeGraph = { navController.navigate(KairosRoutes.KNOWLEDGE_GRAPH) },
                                    onOpenResearch = { navController.navigate(KairosRoutes.RESEARCH_WORKFLOWS) },
                                    onOpenMissionControl = { navController.navigate(KairosRoutes.MISSION_CONTROL) },
                                    onOpenStudyCompanion = { navController.navigate(KairosRoutes.STUDY_COMPANION) },
                                    onOpenParallelSimulator = { navController.navigate(KairosRoutes.PARALLEL_LIFE_SIMULATOR) },
                                    onOpenConversationBridge = { navController.navigate(KairosRoutes.CONVERSATION_BRIDGE) },
                                    memoryRepository = app.container.memoryRepository
                                )
                            }
                            composable(KairosRoutes.AGENT_VIEW) {
                                val app = context.applicationContext as com.kairos.agent.KairosApplication
                                AgentViewScreen(
                                    liveStream = app.container.liveScreenStream,
                                    overlayController = app.container.overlayController,
                                    planner = app.container.planner,
                                    benchmarkRunner = app.container.benchmarkRunner,
                                    settings = settings
                                )
                            }
                            composable(KairosRoutes.MEMORY) {
                                val app = context.applicationContext as com.kairos.agent.KairosApplication
                                val memVm: MemoryViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                                    factory = MemoryViewModel.Factory(app.container.memoryRepository)
                                )
                                MemoryScreen(viewModel = memVm)
                            }
                            composable(KairosRoutes.READINESS) {
                                ReadinessScreen()
                            }
                            composable(KairosRoutes.TASKS) {
                                TasksStudyScreen(
                                    onBack = { navigateTop(KairosRoutes.HOME) },
                                    onOpenDiagnostics = { navController.navigate(KairosRoutes.DIAGNOSTICS) },
                                    onOpenAppBlocking = { navController.navigate(KairosRoutes.APP_BLOCKING) },
                                    providerChain = brainChain,
                                    settings = settings
                                )
                            }
                            composable(KairosRoutes.DIAGNOSTICS) {
                                DiagnosticsScreen(
                                    voskStatus = voskStatus,
                                    activeTtsModel = activeTtsModel,
                                    lastTtsError = lastTtsError,
                                    isMicServiceActive = isServiceActive,
                                    onBack = { navController.popBackStack() },
                                    onOpenReadiness = { navigateTop(KairosRoutes.READINESS) }
                                )
                            }
                            composable(KairosRoutes.ROUTINES) {
                                val app = context.applicationContext as com.kairos.agent.KairosApplication
                                RoutinesExtrasScreen(
                                    routineEngine = app.container.routineEngine,
                                    smartHomeClient = app.container.smartHomeClient,
                                    liveScreenStream = app.container.liveScreenStream,
                                    rateLimitManager = app.container.voiceCoordinator.rateLimitManager,
                                    sherpaEngine = app.container.voiceCoordinator.ttsChain.sherpaEngine,
                                    wakeWordCoordinator = app.container.wakeWordCoordinator,
                                    geminiLiveSession = app.container.geminiLiveSession,
                                    shizukuBridge = app.container.shizukuBridge,
                                    voiceCoordinator = app.container.voiceCoordinator,
                                    overlayController = app.container.overlayController,
                                    settings = settings,
                                    onUpdateBool = viewModel::updateSettingBool,
                                    onRunCommand = { cmd -> viewModel.sendMessage(cmd) },
                                    onAnalyzeCameraFrame = { jpeg -> app.container.voiceCoordinator.analyzeCameraImage(jpeg) }
                                )
                            }
                            composable(KairosRoutes.SETTINGS) {
                                val app = context.applicationContext as com.kairos.agent.KairosApplication
                                SettingsScreen(
                                    settings = settings,
                                    voskStatus = voskStatus,
                                    sttTestRunning = sttTestRunning,
                                    sttTestReports = sttTestReports,
                                    llmTestRunning = llmTestRunning,
                                    llmTestReports = llmTestReports,
                                    micCalRunning = micCalRunning,
                                    micCalStatus = micCalStatus,
                                    wakeTestRunning = wakeTestRunning,
                                    wakeTestResult = wakeTestResult,
                                    onUpdateString = viewModel::updateSettingString,
                                    onUpdateBool = viewModel::updateSettingBool,
                                    onUpdatePersona = viewModel::updatePersona,
                                    onUpdateSttLanguage = viewModel::updateSttLanguage,
                                    onUpdateWakeWordMode = viewModel::updateWakeWordMode,
                                    onUpdateFollowUpWindowSec = viewModel::updateFollowUpWindowSec,
                                    onUpdateWakeIdleMinutes = viewModel::updateWakeIdleMinutes,
                                    onRunSttEngineTest = viewModel::runSttEngineTest,
                                    onRunLlmEngineTest = viewModel::runLlmEngineTest,
                                    onRunWakeWordTest = viewModel::runWakeWordTest,
                                    onRunMicCalibration = viewModel::runMicCalibration,
                                    onResetModelDefaults = viewModel::resetModelDefaults,
                                    onBuildBackupJson = { viewModel.buildBackupJson(app.container.memoryRepository) },
                                    onRestoreBackupJson = { raw -> viewModel.restoreBackupJson(raw, app.container.memoryRepository) },
                                    onOpenReadiness = { navigateTop(KairosRoutes.READINESS) },
                                    onOpenLogs = { viewModel.setDebugSheetVisible(true) },
                                    dialogTestResults = dialogTestResults,
                                    onRunDialogTests = viewModel::runDialogTests,
                                    skills = allSkills,
                                    onToggleSkill = { skill, enabled ->
                                        appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                            appContainer.memoryRepository.updateSkill(skill.copy(enabled = enabled))
                                        }
                                    },
                                    onDeleteSkill = { id ->
                                        appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                            appContainer.memoryRepository.deleteSkill(id)
                                        }
                                    },
                                    onEditSkill = { skill ->
                                        val payload = com.kairos.agent.teach.TeachSkillPayload.fromJsonString(skill.stepsJson)
                                        if (payload != null) {
                                            editingSkillId.value = skill.id
                                            appContainer.teachRecorder.setDraft(payload)
                                        }
                                    },
                                    onReRecordSkill = { skill ->
                                        editingSkillId.value = skill.id
                                        appContainer.teachRecorder.startRecording(skill.intentKey)
                                    },
                                    onTestRunSkill = { skill ->
                                        val payload = com.kairos.agent.teach.TeachSkillPayload.fromJsonString(skill.stepsJson)
                                        if (payload != null) {
                                            val exampleSlots = payload.slots.associate { it.name to it.example }
                                            appScope.launch {
                                                appContainer.teachReplayer.replay(
                                                    skill = skill,
                                                    payload = payload,
                                                    runtimeSlots = exampleSlots,
                                                    settings = settings,
                                                    isStopped = { appContainer.shizukuShellExecutor.isEmergencyStopped },
                                                    onProgress = { }
                                                )
                                            }
                                        }
                                    },
                                    onStartTeachMode = ::startTeachModeNow,
                                    activeTtsModel = activeTtsModel,
                                    lastTtsError = lastTtsError,
                                    onClearTtsCache = viewModel::clearTtsFailureCache,
                                    providerHealthPills = providerHealthPills,
                                    routingTestResults = routingTestResults,
                                    onRunRoutingTests = viewModel::runRoutingTests,
                                    onUpdateProviderOrderMode = { mode ->
                                        appScope.launch { appContainer.preferencesRepository.updateProviderOrderMode(mode) }
                                    },
                                    onUpdateCallSpeakMode = { mode ->
                                        appScope.launch { appContainer.preferencesRepository.updateCallSpeakMode(mode) }
                                    },
                                    onUpdateCloudCallProvider = { prov ->
                                        appScope.launch { appContainer.preferencesRepository.updateCloudCallProvider(prov) }
                                    },
                                    onUpdateSpeakerSettleDelayMs = { ms ->
                                        appScope.launch { appContainer.preferencesRepository.updateSpeakerSettleDelayMs(ms) }
                                    },
                                    onUpdateSpeakerVolumePercent = { pct ->
                                        appScope.launch { appContainer.preferencesRepository.updateSpeakerVolumePercent(pct) }
                                    },
                                    cloudAuthTokenInitial = androidx.compose.runtime.remember {
                                        runCatching {
                                            appContainer.secureTokenStore.readToken(com.kairos.agent.core.SecureTokenStore.KEY_CLOUD_CALL_TOKEN)
                                        }.getOrDefault("")
                                    },
                                    onSaveCloudAuthToken = { token ->
                                        appContainer.secureTokenStore.saveToken(
                                            com.kairos.agent.core.SecureTokenStore.KEY_CLOUD_CALL_TOKEN,
                                            token
                                        )
                                    },
                                    onTestCloudCallEndpoint = { baseUrl, token ->
                                        val res = appContainer.cloudTtsCallClient.testEndpoint(baseUrl, token)
                                        if (res.ok) true to "OK: ${res.status}"
                                        else false to "Failed: ${res.error}"
                                    },
                                    onOpenStudyCompanion = { navController.navigate(KairosRoutes.STUDY_COMPANION) },
                                    onOpenTimeArchaeologist = { navController.navigate(KairosRoutes.TIME_ARCHAEOLOGIST) },
                                    onOpenPrivacySentinel = { navController.navigate(KairosRoutes.PRIVACY_SENTINEL) }
                                )
                            }
                            composable(KairosRoutes.SKILL_EDITOR) {
                                val draft = teachDraft
                                if (draft != null) {
                                    com.kairos.agent.teach.SkillEditorScreen(
                                        initialDraft = draft,
                                        variableCandidates = teachCandidates,
                                        showInitialVariablePicker = showTeachVarPicker,
                                        onDismissVariablePicker = { appContainer.teachRecorder.dismissVariablePicker() },
                                        onSave = { savedPayload ->
                                            val existingId = editingSkillId.value
                                            val entity = com.kairos.agent.memory.SkillEntity(
                                                id = existingId ?: 0L,
                                                appPackage = savedPayload.primaryPackage,
                                                intentKey = savedPayload.skillName,
                                                stepsJson = savedPayload.toJsonString(),
                                                verificationSteps = com.kairos.agent.brain.AutomationLearner.STATUS_TEACH,
                                                lastUsedAt = System.currentTimeMillis(),
                                                enabled = true
                                            )
                                            appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                                if (existingId != null && existingId > 0L) {
                                                    appContainer.memoryRepository.updateSkill(entity)
                                                } else {
                                                    appContainer.memoryRepository.saveSkill(entity)
                                                }
                                            }
                                            editingSkillId.value = null
                                            appContainer.teachRecorder.clearPendingDraft()
                                            navController.popBackStack()
                                        },
                                        onTestRun = { payload, exampleSlots ->
                                            val tempEntity = com.kairos.agent.memory.SkillEntity(
                                                id = editingSkillId.value ?: 0L,
                                                appPackage = payload.primaryPackage,
                                                intentKey = payload.skillName,
                                                stepsJson = payload.toJsonString(),
                                                verificationSteps = com.kairos.agent.brain.AutomationLearner.STATUS_TEACH,
                                                enabled = true
                                            )
                                            appScope.launch {
                                                appContainer.teachReplayer.replay(
                                                    skill = tempEntity,
                                                    payload = payload,
                                                    runtimeSlots = exampleSlots,
                                                    settings = settings,
                                                    startFromStep = 0,
                                                    allowLlmFallback = false,
                                                    isStopped = { appContainer.shizukuShellExecutor.isEmergencyStopped },
                                                    onProgress = { }
                                                )
                                            }
                                        },
                                        lastRunReport = lastSkillRunReport,
                                        onRunFromStep = { payload, exampleSlots, fromIdx ->
                                            val tempEntity = com.kairos.agent.memory.SkillEntity(
                                                id = editingSkillId.value ?: 0L,
                                                appPackage = payload.primaryPackage,
                                                intentKey = payload.skillName,
                                                stepsJson = payload.toJsonString(),
                                                verificationSteps = com.kairos.agent.brain.AutomationLearner.STATUS_TEACH,
                                                enabled = true
                                            )
                                            appScope.launch {
                                                appContainer.teachReplayer.replay(
                                                    skill = tempEntity,
                                                    payload = payload,
                                                    runtimeSlots = exampleSlots,
                                                    settings = settings,
                                                    startFromStep = fromIdx,
                                                    allowLlmFallback = false,
                                                    isStopped = { appContainer.shizukuShellExecutor.isEmergencyStopped },
                                                    onProgress = { }
                                                )
                                            }
                                        },
                                        onReRecord = {
                                            val existingName = draft.skillName
                                            appContainer.teachRecorder.clearPendingDraft()
                                            navController.popBackStack()
                                            appContainer.teachRecorder.startRecording(existingName)
                                        },
                                        onBack = {
                                            editingSkillId.value = null
                                            appContainer.teachRecorder.clearPendingDraft()
                                            navController.popBackStack()
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (showDebugSheet) {
            DebugLogSheet(onDismiss = { viewModel.setDebugSheetVisible(false) })
        }
    }
}
