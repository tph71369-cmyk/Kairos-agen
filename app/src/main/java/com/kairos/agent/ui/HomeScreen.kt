package com.kairos.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.brain.PendingTask
import com.kairos.agent.core.ChatMessage
import com.kairos.agent.core.HudStatus
import com.kairos.agent.core.OrbState
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.memory.SkillEntity
import com.kairos.agent.skills.DistractionMonitor
import com.kairos.agent.skills.LockdownPolicyEngine
import com.kairos.agent.skills.StudyMode
import com.kairos.agent.skills.StudySessionManager
import com.kairos.agent.skills.StudyTimerState
import com.kairos.agent.tasks.TaskRepository
import com.kairos.agent.ui.components.AetherAmbientOrbBackdrop
import com.kairos.agent.ui.components.AetherFocusWave
import com.kairos.agent.ui.components.AetherMiniBarChart
import com.kairos.agent.ui.components.AetherProgressRing
import com.kairos.agent.ui.components.AetherQuickTile
import com.kairos.agent.ui.components.AetherSurfaceCard
import com.kairos.agent.ui.components.KairosMark
import com.kairos.agent.ui.components.KairosStatusDot
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherAccentBright
import com.kairos.agent.ui.theme.AetherBgPrimary
import com.kairos.agent.ui.theme.AetherBgSecondary
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherBorderIce
import com.kairos.agent.ui.theme.AetherError
import com.kairos.agent.ui.theme.AetherOnAccent
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherSurfaceElevated
import com.kairos.agent.ui.theme.AetherTextMuted
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import com.kairos.agent.ui.theme.AetherType
import com.kairos.agent.ui.theme.AetherWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Calendar

private data class HomeDashboardStats(
    val todayFocusMinutes: Int = 0,
    val dailyGoalMinutes: Int = 180,
    val weeklySessions: Int = 0,
    val weeklyFocusMinutes: Int = 0,
    val pendingTasks: Int = 0,
    val completedTasksToday: Int = 0,
    val distractionMinutes: Int = 0,
    val blockedCount: Int = 0,
    val barValues: List<Float> = listOf(0.2f, 0.35f, 0.3f, 0.55f, 0.65f, 0.8f)
)

/**
 * Structurally redesigned Home Dashboard matching the KAIROS AETHER visual reference:
 * minimal brand header, calm greeting over ambient halo, hero Focus Status card with wave,
 * Today's Progress mint-teal ring, 4-tile quick actions row, and Quick Insights mini chart.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    orbState: OrbState,
    status: HudStatus,
    liveCaption: String,
    messages: List<ChatMessage>,
    composerText: String,
    isMicServiceActive: Boolean,
    uiTestMode: Boolean,
    followUpRemainingSec: Int,
    audioLevelProvider: () -> Float,
    onSelectOrbState: (OrbState) -> Unit,
    onTogglePause: () -> Unit,
    onStop: () -> Unit,
    onComposerChange: (String) -> Unit,
    onSend: (String?) -> Unit,
    onChoiceClick: (String) -> Unit = { onSend(it) },
    onOpenLogs: () -> Unit,
    onOpenReadiness: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenRoutines: () -> Unit,
    onUndoChanges: () -> Unit = {},
    onSaveSkill: (String) -> Unit = {},
    pendingTask: PendingTask? = null,
    activePlannerModel: String = "",
    fallbackBanner: String? = null,
    recordingPrompt: String? = null,
    recordingCountdownSec: Int = 0,
    onRunPendingTask: () -> Unit = {},
    onCancelPendingTask: () -> Unit = {},
    onEditPendingSlot: (String, String) -> Unit = { _, _ -> },
    localOnlyMode: Boolean = false,
    onToggleLocalOnlyMode: () -> Unit = {},
    onStartTeachMode: () -> Unit = {},
    taughtSkills: List<SkillEntity> = emptyList(),
    onRunSkill: (SkillEntity) -> Unit = {},
    onOpenTasks: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {},
    onOpenJarvis: () -> Unit = {},
    onOpenAppBlocking: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onOpenAgentView: () -> Unit = {},
    onOpenAnalytics: () -> Unit = {},
    onOpenStudyCompanion: () -> Unit = {},
    onOpenMissionControl: () -> Unit = {},
    onOpenMemoryPalace: () -> Unit = {},
    onOpenFileAssistant: () -> Unit = {},
    onOpenResearchWorkflows: () -> Unit = {},
    onOpenDailyPlanner: () -> Unit = {},
    onOpenTimeArchaeologist: () -> Unit = {},
    onOpenPrivacySentinel: () -> Unit = {},
    assistantName: String = com.kairos.agent.core.AgentConfig.DEFAULT_ASSISTANT_NAME,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val timerState by StudySessionManager.state.collectAsStateWithLifecycle()
    val a11yActive by AgentAccessibilityService.isConnected.collectAsStateWithLifecycle()
    val distSnap by DistractionMonitor.snapshot.collectAsStateWithLifecycle()
    val distCfg by DistractionMonitor.config.collectAsStateWithLifecycle()

    var stats by remember { mutableStateOf(HomeDashboardStats()) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var showMoreSheet by remember { mutableStateOf(false) }

    // Off-main-thread load prevents SQLite/SharedPreferences startup hangs
    LaunchedEffect(refreshTick, timerState.mode, a11yActive, distCfg.dailyStudyGoalMinutes) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching { StudySessionManager.restoreIfNeeded(context) }
            val repo = TaskRepository.getInstance(context)
            val daily = repo.getDailySummary()
            val weekly = repo.getWeeklySummary()
            val cfg = runCatching { DistractionMonitor.loadConfig(context) }.getOrNull()
            val blkCount = runCatching { LockdownPolicyEngine.loadConfig(context).blockedPackages.size }.getOrDefault(0)
            val recent = repo.recentSessions.value
            val bars = if (recent.isEmpty()) {
                listOf(
                    (daily.focusMinutes.coerceAtLeast(10)).toFloat(),
                    (weekly.focusMinutes / 6f).coerceAtLeast(8f),
                    (daily.focusMinutes.coerceAtLeast(12)).toFloat(),
                    (weekly.focusMinutes / 4f).coerceAtLeast(14f),
                    (daily.focusMinutes * 1.1f).coerceAtLeast(16f),
                    (daily.focusMinutes * 1.25f).coerceAtLeast(20f)
                )
            } else {
                recent.take(6).reversed().map { it.durationMinutes.coerceAtLeast(5).toFloat() }
            }
            HomeDashboardStats(
                todayFocusMinutes = daily.focusMinutes,
                dailyGoalMinutes = (cfg?.dailyStudyGoalMinutes ?: 180).coerceAtLeast(15),
                weeklySessions = weekly.completedSessions,
                weeklyFocusMinutes = weekly.focusMinutes,
                pendingTasks = (daily.totalTasks - daily.completedTasks).coerceAtLeast(0),
                completedTasksToday = daily.completedTasks,
                distractionMinutes = (distSnap.todayTotalMs / 60_000L).toInt(),
                blockedCount = blkCount,
                barValues = bars
            )
        }
        stats = loaded
    }

    val greeting = remember {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        when (hour) {
            in 4..11 -> "Good Morning,"
            in 12..16 -> "Good Afternoon,"
            else -> "Good Evening,"
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(AetherBgPrimary)
    ) {
        val isExpanded = maxWidth >= 840.dp

        // Subtle atmospheric halo behind upper greeting
        AetherAmbientOrbBackdrop(
            modifier = Modifier
                .fillMaxWidth()
                .height(300.dp)
                .align(Alignment.TopEnd),
            centerXFraction = 0.88f,
            centerYFraction = 0.42f
        )

        if (isExpanded) {
            // Tablet / Landscape 2-column composition
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 28.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp)
            ) {
                Column(
                    modifier = Modifier.weight(0.5f),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    HomeHeader(onOpenSettings = onOpenSettings)
                    HomeGreetingBlock(greeting = greeting)
                    FocusHeroCard(
                        timerState = timerState,
                        onOpenStudy = onOpenTasks,
                        onToggleTimer = {
                            if (timerState.mode == StudyMode.IDLE) {
                                StudySessionManager.startFocus(context, distCfg.sessionGoalMinutes, activateBlocker = true)
                            } else {
                                StudySessionManager.togglePauseResume(context)
                            }
                            refreshTick++
                        }
                    )
                    QuickActionsRow(
                        assistantName = assistantName,
                        onStudy = onOpenTasks,
                        onJarvis = onOpenJarvis,
                        onBlockApps = onOpenAppBlocking,
                        onMore = { showMoreSheet = true }
                    )
                }

                Column(
                    modifier = Modifier
                        .weight(0.5f)
                        .padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    TodayProgressCard(stats = stats, onClick = onOpenAnalytics)
                    QuickInsightsCard(stats = stats, onClick = onOpenAnalytics)
                    HomeActiveBanners(
                        pendingTask = pendingTask,
                        recordingPrompt = recordingPrompt,
                        recordingCountdownSec = recordingCountdownSec,
                        fallbackBanner = fallbackBanner,
                        onRunPendingTask = onRunPendingTask,
                        onCancelPendingTask = onCancelPendingTask
                    )
                    // Tablet live assistant preview strip
                    AetherSurfaceCard(
                        highlighted = isMicServiceActive && !status.isPaused,
                        onClick = onOpenJarvis,
                        contentPadding = 16.dp
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            KairosMark(size = 28.dp)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "$assistantName Assistant",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = AetherTextPrimary
                                )
                                Text(
                                    text = liveCaption.ifBlank { "Tap to chat or start hands-free voice" },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AetherTextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                                contentDescription = "Open $assistantName",
                                tint = AetherTextSecondary
                            )
                        }
                    }
                }
            }
        } else {
            // Compact Portrait matching reference layout cleanly
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 600.dp)
                    .align(Alignment.TopCenter),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                item(key = "home_header") {
                    HomeHeader(onOpenSettings = onOpenSettings)
                }

                item(key = "home_greeting") {
                    HomeGreetingBlock(greeting = greeting)
                }

                item(key = "home_banners") {
                    HomeActiveBanners(
                        pendingTask = pendingTask,
                        recordingPrompt = recordingPrompt,
                        recordingCountdownSec = recordingCountdownSec,
                        fallbackBanner = fallbackBanner,
                        onRunPendingTask = onRunPendingTask,
                        onCancelPendingTask = onCancelPendingTask
                    )
                }

                item(key = "home_focus_hero") {
                    FocusHeroCard(
                        timerState = timerState,
                        onOpenStudy = onOpenTasks,
                        onToggleTimer = {
                            if (timerState.mode == StudyMode.IDLE) {
                                StudySessionManager.startFocus(context, distCfg.sessionGoalMinutes, activateBlocker = true)
                            } else {
                                StudySessionManager.togglePauseResume(context)
                            }
                            refreshTick++
                        }
                    )
                }

                item(key = "home_today_progress") {
                    TodayProgressCard(stats = stats, onClick = onOpenAnalytics)
                }

                item(key = "home_quick_actions") {
                    QuickActionsRow(
                        assistantName = assistantName,
                        onStudy = onOpenTasks,
                        onJarvis = onOpenJarvis,
                        onBlockApps = onOpenAppBlocking,
                        onMore = { showMoreSheet = true }
                    )
                }

                item(key = "home_quick_insights") {
                    QuickInsightsCard(stats = stats, onClick = onOpenAnalytics)
                }

                item(key = "home_bottom_spacer") {
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }
        }
    }

    if (showMoreSheet) {
        ModalBottomSheet(
            onDismissRequest = { showMoreSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = AetherBgSecondary,
            contentColor = AetherTextPrimary
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = "More Tools",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = AetherTextPrimary,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                MoreSheetItem("Study Companion Hub", "Firewall allowlist, Night Shield, Tomorrow Plan & Movie Protocol", Icons.Outlined.VerifiedUser) {
                    showMoreSheet = false; onOpenStudyCompanion()
                }
                MoreSheetItem("Mission Control", "Background WorkManager queue, approvals & recovery", Icons.Outlined.Schedule) {
                    showMoreSheet = false; onOpenMissionControl()
                }
                MoreSheetItem("Agent Screen View", "Live vision & task execution overlay", Icons.Outlined.MonitorHeart) {
                    showMoreSheet = false; onOpenAgentView()
                }
                MoreSheetItem("Memory Palace", "Unified search, learning patterns & decision journal", Icons.Outlined.Memory) {
                    showMoreSheet = false; onOpenMemoryPalace()
                }
                MoreSheetItem("Files & Visual Q&A", "SAF document summary, Wiki export & Photo Picker Q&A", Icons.Outlined.Edit) {
                    showMoreSheet = false; onOpenFileAssistant()
                }
                MoreSheetItem("Research & Workflows", "Cited briefs, multi-step chains & NL rules", Icons.Outlined.Schedule) {
                    showMoreSheet = false; onOpenResearchWorkflows()
                }
                MoreSheetItem("Daily Planner", "Unified schedule, time-blocks & Where Was I?", Icons.Outlined.Schedule) {
                    showMoreSheet = false; onOpenDailyPlanner()
                }
                MoreSheetItem("Time Archaeologist", "On-device app timeline, charts & focus estimates", Icons.Outlined.Schedule) {
                    showMoreSheet = false; onOpenTimeArchaeologist()
                }
                MoreSheetItem("Privacy Sentinel", "Live permissions, services & data-flow audit", Icons.Outlined.Shield) {
                    showMoreSheet = false; onOpenPrivacySentinel()
                }
                MoreSheetItem("Memory & Knowledge", "View & manage learned context", Icons.Outlined.Memory) {
                    showMoreSheet = false; onOpenMemory()
                }
                MoreSheetItem("Routines & Smart Home", "Automated schedules & voice triggers", Icons.Outlined.Schedule) {
                    showMoreSheet = false; onOpenRoutines()
                }
                MoreSheetItem("Teach Mode", "Record a custom automated skill", Icons.Outlined.Edit) {
                    showMoreSheet = false; onStartTeachMode()
                }
                MoreSheetItem("Device Readiness", "HyperOS permissions checklist", Icons.Outlined.VerifiedUser) {
                    showMoreSheet = false; onOpenReadiness()
                }
                MoreSheetItem("Diagnostics & Gestures", "Hand/eye controls & subsystem health", Icons.Outlined.Speed) {
                    showMoreSheet = false; onOpenDiagnostics()
                }
                MoreSheetItem("Debug Logs", "Live runtime telemetry & export", Icons.Outlined.BugReport, showDivider = false) {
                    showMoreSheet = false; onOpenLogs()
                }
                Spacer(modifier = Modifier.height(18.dp))
            }
        }
    }
}

@Composable
private fun HomeHeader(onOpenSettings: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            KairosMark(size = 22.dp)
            Text(
                text = "KAIROS",
                style = AetherType.BrandWordmark,
                color = AetherTextPrimary
            )
        }
        IconButton(
            onClick = onOpenSettings,
            modifier = Modifier.testTag("home_settings_button")
        ) {
            Icon(
                imageVector = Icons.Outlined.Settings,
                contentDescription = "Open Settings",
                tint = AetherTextSecondary
            )
        }
    }
}

@Composable
private fun HomeGreetingBlock(greeting: String) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = greeting,
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Normal),
            color = AetherTextPrimary.copy(alpha = 0.9f)
        )
        Text(
            text = "Focus Ready",
            style = MaterialTheme.typography.headlineLarge.copy(
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.5).sp
            ),
            color = AetherTextPrimary
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Stay focused. You're doing great!",
            style = MaterialTheme.typography.bodyMedium,
            color = AetherTextSecondary
        )
    }
}

@Composable
private fun FocusHeroCard(
    timerState: StudyTimerState,
    onOpenStudy: () -> Unit,
    onToggleTimer: () -> Unit
) {
    val active = timerState.mode != StudyMode.IDLE && !timerState.isPaused
    val statusLabel = when {
        timerState.mode == StudyMode.FOCUS && !timerState.isPaused -> "Focus Active"
        timerState.mode == StudyMode.FOCUS && timerState.isPaused -> "Focus Paused"
        timerState.mode == StudyMode.BREAK -> "Break Time"
        else -> "Focus Status"
    }
    val dotColor = when {
        timerState.mode == StudyMode.FOCUS && !timerState.isPaused -> AetherAccentBright
        timerState.mode == StudyMode.BREAK -> AetherWarning
        else -> AetherAccent
    }
    val timerText = formatHms(timerState.remainingSeconds)

    AetherSurfaceCard(
        highlighted = true,
        cornerRadius = 22.dp,
        contentPadding = 0.dp,
        onClick = onOpenStudy,
        modifier = Modifier.testTag("home_focus_hero_card")
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 18.dp, top = 18.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        KairosStatusDot(color = dotColor)
                        Text(
                            text = statusLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = AetherTextSecondary
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = timerText,
                        style = AetherType.TimerDisplay.copy(fontSize = 38.sp, letterSpacing = (-0.8).sp),
                        color = AetherTextPrimary
                    )
                }

                Surface(
                    onClick = onToggleTimer,
                    shape = CircleShape,
                    color = if (active) AetherSurfaceElevated else AetherAccent,
                    border = BorderStroke(1.dp, if (active) AetherBorderIce else AetherAccentBright),
                    modifier = Modifier
                        .size(54.dp)
                        .testTag("home_focus_toggle_button")
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (active) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                            contentDescription = if (active) "Pause focus" else "Start focus",
                            tint = if (active) AetherTextPrimary else AetherOnAccent,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }
            }
            AetherFocusWave(
                active = active,
                accent = dotColor,
                modifier = Modifier.height(44.dp)
            )
        }
    }
}

@Composable
private fun TodayProgressCard(
    stats: HomeDashboardStats,
    onClick: () -> Unit
) {
    val ratio = (stats.todayFocusMinutes.toFloat() / stats.dailyGoalMinutes.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
    val percent = (ratio * 100).toInt()
    val focusedLabel = formatMinutesHuman(stats.todayFocusMinutes)
    val goalLabel = formatMinutesHuman(stats.dailyGoalMinutes)

    AetherSurfaceCard(
        cornerRadius = 22.dp,
        onClick = onClick,
        modifier = Modifier.testTag("home_today_progress_card")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Today's Progress",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
                    color = AetherTextSecondary
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = focusedLabel,
                    style = MaterialTheme.typography.headlineMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum"
                    ),
                    color = AetherTextPrimary
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "of $goalLabel goal · ${stats.pendingTasks} tasks left",
                    style = MaterialTheme.typography.bodySmall,
                    color = AetherTextMuted
                )
            }

            AetherProgressRing(
                progress = ratio,
                strokeWidth = 8.dp,
                accentStart = AetherSuccess.copy(alpha = 0.72f),
                accentEnd = AetherSuccess,
                modifier = Modifier.size(84.dp)
            ) {
                Text(
                    text = "$percent%",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum"
                    ),
                    color = AetherTextPrimary
                )
            }
        }
    }
}

@Composable
private fun QuickActionsRow(
    assistantName: String,
    onStudy: () -> Unit,
    onJarvis: () -> Unit,
    onBlockApps: () -> Unit,
    onMore: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        AetherQuickTile(
            label = "Study",
            icon = Icons.Outlined.MenuBook,
            onClick = onStudy,
            modifier = Modifier.weight(1f).testTag("home_tile_study")
        )
        AetherQuickTile(
            label = assistantName,
            icon = Icons.Outlined.AutoAwesome,
            onClick = onJarvis,
            modifier = Modifier.weight(1f).testTag("home_tile_jarvis")
        )
        AetherQuickTile(
            label = "Block Apps",
            icon = Icons.Outlined.Shield,
            onClick = onBlockApps,
            modifier = Modifier.weight(1f).testTag("home_tile_block_apps")
        )
        AetherQuickTile(
            label = "More",
            icon = Icons.Outlined.GridView,
            iconTint = AetherTextSecondary,
            onClick = onMore,
            modifier = Modifier.weight(1f).testTag("home_tile_more")
        )
    }
}

@Composable
private fun QuickInsightsCard(
    stats: HomeDashboardStats,
    onClick: () -> Unit
) {
    val focusScore = remember(stats) {
        val ratio = (stats.todayFocusMinutes.toFloat() / stats.dailyGoalMinutes.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
        val penalty = (stats.distractionMinutes * 0.6f).coerceAtMost(30f)
        (ratio * 100f - penalty).toInt().coerceIn(0, 100)
    }

    AetherSurfaceCard(
        cornerRadius = 22.dp,
        onClick = onClick,
        modifier = Modifier.testTag("home_quick_insights_card")
    ) {
        Text(
            text = "Quick Insights",
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
            color = AetherTextPrimary
        )
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Column(modifier = Modifier.weight(0.32f)) {
                Text(
                    text = "$focusScore%",
                    style = AetherType.MetricValue,
                    color = AetherSuccess
                )
                Text(
                    text = "Focus Score",
                    style = MaterialTheme.typography.labelSmall,
                    color = AetherTextMuted,
                    maxLines = 1
                )
            }
            Column(modifier = Modifier.weight(0.34f)) {
                Text(
                    text = formatMinutesHuman(stats.distractionMinutes),
                    style = AetherType.MetricValue,
                    color = AetherTextPrimary
                )
                Text(
                    text = "Distractions",
                    style = MaterialTheme.typography.labelSmall,
                    color = AetherTextMuted,
                    maxLines = 1
                )
            }
            AetherMiniBarChart(
                values = stats.barValues,
                modifier = Modifier
                    .weight(0.34f)
                    .height(50.dp)
            )
        }
    }
}

@Composable
private fun HomeActiveBanners(
    pendingTask: PendingTask?,
    recordingPrompt: String?,
    recordingCountdownSec: Int,
    fallbackBanner: String?,
    onRunPendingTask: () -> Unit,
    onCancelPendingTask: () -> Unit
) {
    if (!recordingPrompt.isNullOrBlank()) {
        AetherSurfaceCard(highlighted = true, contentPadding = 12.dp) {
            Text(
                text = "Recording (${recordingCountdownSec}s): $recordingPrompt",
                style = MaterialTheme.typography.bodySmall,
                color = AetherAccentBright
            )
        }
    }
    if (!fallbackBanner.isNullOrBlank()) {
        AetherSurfaceCard(borderColor = AetherError.copy(alpha = 0.5f), contentPadding = 12.dp) {
            Text(
                text = fallbackBanner,
                style = MaterialTheme.typography.bodySmall,
                color = AetherError
            )
        }
    }
    if (pendingTask != null && pendingTask.isActive()) {
        AetherSurfaceCard(highlighted = true, contentPadding = 14.dp) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Pending Action", style = MaterialTheme.typography.labelSmall, color = AetherAccentBright)
                    Text(pendingTask.originalText, style = MaterialTheme.typography.bodySmall, color = AetherTextPrimary, maxLines = 2)
                }
                OutlinedButton(onClick = onCancelPendingTask, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                Button(
                    onClick = onRunPendingTask,
                    colors = ButtonDefaults.buttonColors(containerColor = AetherAccent, contentColor = AetherOnAccent),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("Run") }
            }
        }
    }
}

@Composable
private fun MoreSheetItem(
    title: String,
    subtitle: String,
    icon: ImageVector,
    showDivider: Boolean = true,
    onClick: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 60.dp)
                .clickable(onClick = onClick)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(AetherAccent.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = AetherAccentBright, modifier = Modifier.size(20.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = AetherTextPrimary)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
            }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = AetherTextMuted)
        }
        if (showDivider) HorizontalDivider(color = AetherBorder.copy(alpha = 0.5f))
    }
}

internal fun formatHms(totalSeconds: Int): String {
    val safe = totalSeconds.coerceAtLeast(0)
    val h = safe / 3600
    val m = (safe % 3600) / 60
    val s = safe % 60
    return if (h > 0) "%02d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

internal fun formatMinutesHuman(minutes: Int): String {
    val safe = minutes.coerceAtLeast(0)
    val h = safe / 60
    val m = safe % 60
    return when {
        h > 0 && m > 0 -> "${h}h ${m}m"
        h > 0 -> "${h}h"
        else -> "${m}m"
    }
}
