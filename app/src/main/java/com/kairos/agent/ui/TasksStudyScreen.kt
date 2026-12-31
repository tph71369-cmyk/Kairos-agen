package com.kairos.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Today
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.brain.ProviderChain
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.skills.DistractionMonitor
import com.kairos.agent.skills.LockdownPolicyEngine
import com.kairos.agent.skills.StudyMode
import com.kairos.agent.skills.StudySessionManager
import com.kairos.agent.tasks.DailyTask
import com.kairos.agent.tasks.TaskPriority
import com.kairos.agent.tasks.TaskRepository
import com.kairos.agent.tasks.TaskSummaryStats
import com.kairos.agent.ui.components.AetherHorizontalProgressBar
import com.kairos.agent.ui.components.AetherProgressRing
import com.kairos.agent.ui.components.AetherStatusStrip
import com.kairos.agent.ui.components.AetherSurfaceCard
import com.kairos.agent.ui.components.HudCard
import com.kairos.agent.ui.components.KairosUnderlineTabs
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherAccentBright
import com.kairos.agent.ui.theme.AetherAccentDim
import com.kairos.agent.ui.theme.AetherBgPrimary
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherOnAccent
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherSurface
import com.kairos.agent.ui.theme.AetherSurfaceElevated
import com.kairos.agent.ui.theme.AetherTextMuted
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import com.kairos.agent.ui.theme.AetherType
import com.kairos.agent.ui.theme.AetherWarning
import com.kairos.agent.ui.theme.StateActingAmber
import com.kairos.agent.ui.theme.StateLimitedCoral
import com.kairos.agent.ui.theme.StateListeningGreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class StudySection(val label: String, val tag: String) {
    FOCUS("Focus", "study_tab_overview"),
    TASKS("Tasks", "study_tab_tasks"),
    BLOCKER("Blocker", "study_tab_blocker"),
    CARDS("Cards", "study_tab_cards"),
    AUDIO("Audio", "study_tab_audio"),
    AUTO("Auto", "study_tab_auto"),
    BRIEF("Brief", "study_tab_brief"),
    TOOLS("Tools", "study_tab_tools"),
    STATS("Stats", "study_tab_stats"),
    AI_LOG("AI & Log", "study_tab_ai")
}

/**
 * Structurally redesigned Study Mode screen matching the KAIROS AETHER visual reference:
 * centered hero circular countdown ring with glowing endpoint dot, Focus Mode Active status strip,
 * centered Stop / Play-Pause / Break media controls, Session Goal horizontal bar, and full
 * preservation of Tasks, Blocker, Cards, Audio, Auto, Brief, Tools, Stats, and AI Companion.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TasksStudyScreen(
    onBack: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenAppBlocking: () -> Unit = {},
    providerChain: ProviderChain? = null,
    settings: KairosSettings? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val timerState by StudySessionManager.state.collectAsStateWithLifecycle()
    val distractionCfg by DistractionMonitor.config.collectAsStateWithLifecycle()
    val a11yActive by AgentAccessibilityService.isConnected.collectAsStateWithLifecycle()

    var repoRef by remember { mutableStateOf<TaskRepository?>(null) }
    var tasks by remember { mutableStateOf<List<DailyTask>>(emptyList()) }
    var selectedTaskId by remember { mutableStateOf<String?>(null) }
    var activeSection by remember { mutableStateOf(StudySection.FOCUS) }
    var showAddDialog by remember { mutableStateOf(false) }
    var showOverrideDialog by remember { mutableStateOf(false) }
    var overrideReason by remember { mutableStateOf("") }
    var overridePin by remember { mutableStateOf("") }
    var feedbackBanner by remember { mutableStateOf<String?>(null) }
    var statsTick by remember { mutableIntStateOf(0) }

    var dailySummary by remember { mutableStateOf(TaskSummaryStats("Today", 0, 0, 0, 0, 0, 0, 0)) }
    var weeklySummary by remember { mutableStateOf(TaskSummaryStats("This week", 0, 0, 0, 0, 0, 0, 0)) }
    var blockedCount by remember { mutableIntStateOf(0) }
    var recentSessions by remember { mutableStateOf(emptyList<com.kairos.agent.tasks.StudySessionRecord>()) }

    DisposableEffect(Unit) {
        LockdownPolicyEngine.setStudyScreenActive(true)
        onDispose { LockdownPolicyEngine.setStudyScreenActive(false) }
    }

    // Load repository & configs off main thread to eliminate startup hang
    LaunchedEffect(Unit) {
        val loadedRepo = withContext(Dispatchers.IO) {
            StudySessionManager.restoreIfNeeded(context)
            DistractionMonitor.loadConfig(context)
            DistractionMonitor.refreshNow(context)
            TaskRepository.getInstance(context)
        }
        repoRef = loadedRepo
        tasks = loadedRepo.tasks.value
        selectedTaskId = loadedRepo.selectedTaskId.value
        recentSessions = loadedRepo.recentSessions.value
    }

    LaunchedEffect(repoRef, statsTick) {
        val repo = repoRef ?: return@LaunchedEffect
        val data = withContext(Dispatchers.IO) {
            Triple(
                repo.getDailySummary(),
                repo.getWeeklySummary(),
                LockdownPolicyEngine.loadConfig(context).blockedPackages.size
            )
        }
        dailySummary = data.first
        weeklySummary = data.second
        blockedCount = data.third
        tasks = repo.tasks.value
        selectedTaskId = repo.selectedTaskId.value
        recentSessions = repo.recentSessions.value
    }

    val activeTaskTitle = remember(tasks, selectedTaskId, timerState.activeTaskTitle) {
        timerState.activeTaskTitle.ifBlank {
            tasks.firstOrNull { it.id == selectedTaskId }?.title.orEmpty()
        }
    }

    Scaffold(
        containerColor = AetherBgPrimary,
        modifier = modifier.fillMaxSize(),
        floatingActionButton = {
            if (activeSection == StudySection.TASKS) {
                FloatingActionButton(
                    onClick = { showAddDialog = true },
                    containerColor = AetherAccent,
                    contentColor = AetherOnAccent,
                    modifier = Modifier.testTag("tasks_add_fab")
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = "Add daily task")
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(AetherBgPrimary)
                .padding(innerPadding)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 760.dp)
                    .align(Alignment.TopCenter)
            ) {
                // Minimal reference-style header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("tasks_back_button")
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = AetherTextPrimary)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Study Mode",
                            style = MaterialTheme.typography.titleLarge,
                            color = AetherTextPrimary
                        )
                        Text(
                            text = "Deep Focus, Deep Progress",
                            style = MaterialTheme.typography.bodySmall,
                            color = AetherTextSecondary,
                            maxLines = 1
                        )
                    }
                    IconButton(
                        onClick = onOpenDiagnostics,
                        modifier = Modifier.testTag("tasks_open_diagnostics")
                    ) {
                        Icon(Icons.Outlined.MoreVert, contentDescription = "Diagnostics & options", tint = AetherTextSecondary)
                    }
                }

                if (!feedbackBanner.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = AetherAccent.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, AetherAccent.copy(alpha = 0.35f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = feedbackBanner.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = AetherTextPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { feedbackBanner = null }) {
                                Text("OK", color = AetherAccentBright)
                            }
                        }
                    }
                }

                Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                    KairosUnderlineTabs(
                        items = StudySection.entries,
                        selected = activeSection,
                        labelOf = { it.label },
                        tagOf = { it.tag },
                        onSelect = { activeSection = it }
                    )
                }

                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 92.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    when (activeSection) {
                        StudySection.FOCUS -> {
                            item(key = "study_hero_ring") {
                                val planned = timerState.plannedSeconds.coerceAtLeast(1)
                                val elapsedRatio = (1f - timerState.remainingSeconds.toFloat() / planned.toFloat()).coerceIn(0f, 1f)
                                val isBreak = timerState.mode == StudyMode.BREAK
                                val isRunning = timerState.mode != StudyMode.IDLE && !timerState.isPaused
                                val displaySecs = if (timerState.mode == StudyMode.IDLE) {
                                    distractionCfg.sessionGoalMinutes * 60
                                } else {
                                    timerState.remainingSeconds
                                }
                                val ringAccent = if (isBreak) AetherWarning else AetherAccentBright
                                val ringStart = if (isBreak) AetherWarning.copy(alpha = 0.6f) else AetherAccentDim

                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    AetherProgressRing(
                                        progress = if (timerState.mode == StudyMode.IDLE) 0.12f else elapsedRatio.coerceAtLeast(0.03f),
                                        strokeWidth = 9.dp,
                                        trackColor = AetherSurfaceElevated.copy(alpha = 0.65f),
                                        accentStart = ringStart,
                                        accentEnd = ringAccent,
                                        showEndpointDot = true,
                                        modifier = Modifier.size(230.dp)
                                    ) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            Text(
                                                text = formatHms(displaySecs),
                                                style = AetherType.TimerDisplay.copy(
                                                    fontSize = 40.sp,
                                                    letterSpacing = (-1.0).sp
                                                ),
                                                color = AetherTextPrimary
                                            )
                                            Spacer(modifier = Modifier.height(6.dp))
                                            Text(
                                                text = when {
                                                    isBreak -> "Short Break"
                                                    activeTaskTitle.isNotBlank() -> activeTaskTitle
                                                    isRunning -> "Study Session"
                                                    timerState.isPaused -> "Paused"
                                                    else -> "Ready to Focus"
                                                },
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = AetherTextSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.widthIn(max = 170.dp)
                                            )
                                        }
                                    }

                                    if (timerState.lastCoachMessage.isNotBlank()) {
                                        Spacer(modifier = Modifier.height(10.dp))
                                        Text(
                                            text = timerState.lastCoachMessage,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = AetherTextSecondary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }

                            item(key = "study_shield_strip") {
                                AetherStatusStrip(
                                    title = when {
                                        timerState.mode == StudyMode.FOCUS && a11yActive -> "Focus Mode Active"
                                        a11yActive -> "Focus Shield Ready"
                                        else -> "Enable Focus Shield"
                                    },
                                    subtitle = if (a11yActive) {
                                        "$blockedCount Apps Blocked • Distractions Monitored"
                                    } else {
                                        "Tap to configure app blocking & permissions"
                                    },
                                    icon = Icons.Outlined.Shield,
                                    iconTint = if (a11yActive) AetherSuccess else AetherWarning,
                                    onClick = onOpenAppBlocking,
                                    trailing = {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                                            contentDescription = "Manage blocked apps",
                                            tint = AetherTextMuted
                                        )
                                    },
                                    modifier = Modifier.testTag("study_shield_strip")
                                )
                            }

                            item(key = "study_media_controls") {
                                val isRunning = timerState.mode != StudyMode.IDLE && !timerState.isPaused
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(22.dp, Alignment.CenterHorizontally),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    // Stop
                                    Surface(
                                        onClick = {
                                            StudySessionManager.endSession(context, completed = false)
                                            statsTick++
                                        },
                                        shape = CircleShape,
                                        color = AetherSurface,
                                        border = BorderStroke(1.dp, AetherBorder),
                                        modifier = Modifier
                                            .size(58.dp)
                                            .testTag("study_end")
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = Icons.Outlined.Stop,
                                                contentDescription = "Stop session",
                                                tint = AetherTextPrimary,
                                                modifier = Modifier.size(24.dp)
                                            )
                                        }
                                    }

                                    // Dominant Play / Pause
                                    Surface(
                                        onClick = {
                                            if (timerState.mode == StudyMode.IDLE) {
                                                StudySessionManager.startFocus(
                                                    context = context,
                                                    minutes = distractionCfg.sessionGoalMinutes,
                                                    activateBlocker = true
                                                )
                                            } else {
                                                StudySessionManager.togglePauseResume(context)
                                            }
                                            statsTick++
                                        },
                                        shape = CircleShape,
                                        color = AetherAccent,
                                        border = BorderStroke(1.dp, AetherAccentBright),
                                        modifier = Modifier
                                            .size(76.dp)
                                            .testTag(if (isRunning) "study_pause_resume" else "study_start_focus")
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = if (isRunning) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                                                contentDescription = if (isRunning) "Pause session" else "Start focus session",
                                                tint = AetherOnAccent,
                                                modifier = Modifier.size(34.dp)
                                            )
                                        }
                                    }

                                    // Skip / Start 5m Break
                                    Surface(
                                        onClick = {
                                            StudySessionManager.startBreak(context, minutes = 5)
                                            statsTick++
                                        },
                                        shape = CircleShape,
                                        color = AetherSurface,
                                        border = BorderStroke(1.dp, AetherBorder),
                                        modifier = Modifier
                                            .size(58.dp)
                                            .testTag("study_start_break")
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = Icons.Outlined.SkipNext,
                                                contentDescription = "Start 5m break",
                                                tint = AetherTextPrimary,
                                                modifier = Modifier.size(24.dp)
                                            )
                                        }
                                    }
                                }
                            }

                            item(key = "study_session_goal") {
                                val goalMin = distractionCfg.dailyStudyGoalMinutes.coerceAtLeast(15)
                                val ratio = (dailySummary.focusMinutes.toFloat() / goalMin.toFloat()).coerceIn(0f, 1f)
                                val pct = (ratio * 100).toInt()
                                AetherSurfaceCard(cornerRadius = 18.dp) {
                                    Text(
                                        text = "Session Goal",
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = AetherTextPrimary
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = "${formatMinutesHuman(dailySummary.focusMinutes)} / ${formatMinutesHuman(goalMin)}",
                                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                        color = AetherTextSecondary
                                    )
                                    Spacer(modifier = Modifier.height(10.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        AetherHorizontalProgressBar(
                                            progress = ratio,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Text(
                                            text = "$pct%",
                                            style = MaterialTheme.typography.labelMedium.copy(
                                                fontWeight = FontWeight.SemiBold,
                                                fontFeatureSettings = "tnum"
                                            ),
                                            color = AetherTextPrimary
                                        )
                                    }
                                }
                            }

                            item(key = "study_goals_card") {
                                StudyDashboardGoalsCard(
                                    dailySummary = dailySummary,
                                    weeklySummary = weeklySummary,
                                    onFeedback = { feedbackBanner = it }
                                )
                            }

                            item(key = "study_wellness_card") {
                                StudyWellnessCard(onFeedback = { feedbackBanner = it })
                            }
                        }

                        StudySection.TASKS -> {
                            item(key = "tasks_quick_bar") {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "${tasks.count { !it.isCompleted }} pending / ${tasks.size} total",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = AetherAccentBright
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            val moved = repoRef?.rescheduleUnfinishedToToday() ?: 0
                                            feedbackBanner = if (moved > 0) "Rescheduled $moved unfinished task(s) to today."
                                            else "No overdue unfinished tasks."
                                            statsTick++
                                        },
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("tasks_reschedule_unfinished")
                                    ) {
                                        Icon(Icons.Outlined.Today, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Reschedule")
                                    }
                                }
                            }
                            if (tasks.isEmpty()) {
                                item(key = "empty_tasks") {
                                    AetherSurfaceCard {
                                        Text(
                                            text = "No tasks yet. Tap + to add your first focus task.",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = AetherTextSecondary
                                        )
                                    }
                                }
                            } else {
                                items(tasks, key = { it.id }) { task ->
                                    TaskCard(
                                        task = task,
                                        isSelected = task.id == selectedTaskId,
                                        onSelect = {
                                            repoRef?.selectTask(task.id)
                                            selectedTaskId = task.id
                                        },
                                        onToggleComplete = {
                                            repoRef?.setTaskCompleted(task.id, !task.isCompleted)
                                            statsTick++
                                        },
                                        onBreakdown = {
                                            val added = StudySessionManager.breakdownTask(context, task.id)
                                            feedbackBanner = "Added ${added.size} step(s) to \"${task.title}\"."
                                            statsTick++
                                        },
                                        onToggleSubtask = { subId, done ->
                                            repoRef?.toggleSubtask(subId, done)
                                            statsTick++
                                        },
                                        onDelete = {
                                            repoRef?.deleteTask(task.id)
                                            statsTick++
                                        }
                                    )
                                }
                            }
                        }

                        StudySection.BLOCKER -> {
                            item(key = "blocker_section") {
                                StudyBlockerSection(
                                    onFeedback = { feedbackBanner = it },
                                    onOpenOverrideDialog = { showOverrideDialog = true },
                                    onChanged = { statsTick++ }
                                )
                            }
                        }

                        StudySection.CARDS -> {
                            item(key = "cards_section") {
                                StudyFlashcardsAndQuizCard(
                                    activeTaskTitle = activeTaskTitle,
                                    providerChain = providerChain,
                                    settings = settings,
                                    onFeedback = { feedbackBanner = it }
                                )
                            }
                        }

                        StudySection.AUDIO -> {
                            item(key = "audio_section") {
                                StudyAmbientAudioCard()
                            }
                        }

                        StudySection.AUTO -> {
                            item(key = "autonomy_section") {
                                AutonomyControlSection(onFeedback = { feedbackBanner = it })
                            }
                        }

                        StudySection.BRIEF -> {
                            item(key = "intelligence_section") {
                                IntelligenceSection(
                                    activeTaskTitle = activeTaskTitle,
                                    onFeedback = { feedbackBanner = it },
                                    onTasksChanged = { statsTick++ }
                                )
                            }
                        }

                        StudySection.TOOLS -> {
                            item(key = "tools_section") {
                                SecurityAndToolsSection(onFeedback = { feedbackBanner = it })
                            }
                        }

                        StudySection.STATS -> {
                            item(key = "stats_section") {
                                StudyDistractionStatsCard(onFeedback = { feedbackBanner = it })
                            }
                        }

                        StudySection.AI_LOG -> {
                            item(key = "ai_history_section") {
                                StudyAiCompanionAndHistory(
                                    recentSessions = recentSessions,
                                    activeTaskTitle = activeTaskTitle,
                                    providerChain = providerChain,
                                    settings = settings
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AddTaskDialog(
            onDismiss = { showAddDialog = false },
            onSave = { title, notes, priority, estMin, reminderOffsetMin ->
                val reminderAt = if (reminderOffsetMin > 0) System.currentTimeMillis() + reminderOffsetMin * 60_000L else 0L
                repoRef?.addTask(
                    title = title,
                    notes = notes,
                    priority = priority,
                    estimatedMinutes = estMin,
                    reminderAtMs = reminderAt
                )
                showAddDialog = false
                statsTick++
            }
        )
    }

    if (showOverrideDialog) {
        AlertDialog(
            onDismissRequest = { showOverrideDialog = false },
            title = { Text("Audited Emergency Override") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Override is permanently logged. Enter a brief reason and PIN (if set).",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = overrideReason,
                        onValueChange = { overrideReason = it },
                        label = { Text("Reason") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = overridePin,
                        onValueChange = { overridePin = it },
                        label = { Text("PIN (if configured)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val (_, msg) = LockdownPolicyEngine.emergencyOverride(context, overrideReason, overridePin)
                        feedbackBanner = msg
                        overrideReason = ""
                        overridePin = ""
                        showOverrideDialog = false
                        statsTick++
                    }
                ) { Text("Confirm Override") }
            },
            dismissButton = {
                TextButton(onClick = { showOverrideDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TaskCard(
    task: DailyTask,
    isSelected: Boolean,
    onSelect: () -> Unit,
    onToggleComplete: () -> Unit,
    onBreakdown: () -> Unit,
    onToggleSubtask: (String, Boolean) -> Unit,
    onDelete: () -> Unit
) {
    val priorityColor = when (task.priority) {
        TaskPriority.URGENT -> StateLimitedCoral
        TaskPriority.HIGH -> StateActingAmber
        TaskPriority.MEDIUM -> AetherAccent
        TaskPriority.LOW -> AetherTextMuted
    }
    HudCard(
        borderColor = if (isSelected) AetherAccent else priorityColor.copy(alpha = 0.25f)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onToggleComplete) {
                Icon(
                    imageVector = if (task.isCompleted) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                    contentDescription = if (task.isCompleted) "Mark pending" else "Mark completed",
                    tint = if (task.isCompleted) StateListeningGreen else priorityColor
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.titleSmall.copy(
                        textDecoration = if (task.isCompleted) TextDecoration.LineThrough else TextDecoration.None
                    ),
                    color = AetherTextPrimary
                )
                if (task.notes.isNotBlank()) {
                    Text(
                        text = task.notes,
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherTextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            ToolTag(text = task.priority.label.uppercase(), accent = priorityColor)
            IconButton(onClick = onDelete) {
                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete task", tint = AetherTextSecondary)
            }
        }
        if (task.subtasks.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            task.subtasks.forEach { sub ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = sub.isDone, onCheckedChange = { onToggleSubtask(sub.id, it) })
                    Text(
                        text = sub.title,
                        style = MaterialTheme.typography.bodySmall.copy(
                            textDecoration = if (sub.isDone) TextDecoration.LineThrough else TextDecoration.None
                        ),
                        color = AetherTextSecondary
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = isSelected,
                onClick = onSelect,
                label = { Text(if (isSelected) "Active Task" else "Select Active") },
                modifier = Modifier.heightIn(min = 48.dp)
            )
            OutlinedButton(onClick = onBreakdown, modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("Break Into Steps")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddTaskDialog(
    onDismiss: () -> Unit,
    onSave: (String, String, TaskPriority, Int, Int) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var notes by remember { mutableStateOf("") }
    var priority by remember { mutableStateOf(TaskPriority.MEDIUM) }
    var estMin by remember { mutableStateOf("25") }
    var reminderOffsetMin by remember { mutableIntStateOf(0) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New Daily Task") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Task title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("task_dialog_title")
                )
                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    label = { Text("Notes (optional)") },
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Priority", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TaskPriority.entries.forEach { p ->
                        FilterChip(
                            selected = priority == p,
                            onClick = { priority = p },
                            label = { Text(p.label) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
                OutlinedTextField(
                    value = estMin,
                    onValueChange = { estMin = it.filter { ch -> ch.isDigit() }.take(3) },
                    label = { Text("Estimated minutes") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Reminder", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0 to "None", 15 to "15m", 60 to "1h", 180 to "3h").forEach { (mins, label) ->
                        FilterChip(
                            selected = reminderOffsetMin == mins,
                            onClick = { reminderOffsetMin = mins },
                            label = { Text(label) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = title.isNotBlank(),
                onClick = { onSave(title, notes, priority, estMin.toIntOrNull() ?: 25, reminderOffsetMin) },
                modifier = Modifier.testTag("task_dialog_save")
            ) { Text("Save Task") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
