package com.kairos.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kairos.agent.skills.DistractionMonitor
import com.kairos.agent.tasks.TaskRepository
import com.kairos.agent.tasks.TaskSummaryStats
import com.kairos.agent.ui.components.AetherMiniBarChart
import com.kairos.agent.ui.components.AetherProgressRing
import com.kairos.agent.ui.components.AetherStatusStrip
import com.kairos.agent.ui.components.AetherSurfaceCard
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherAccentBright
import com.kairos.agent.ui.theme.AetherBgPrimary
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherTextMuted
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import com.kairos.agent.ui.theme.AetherType
import com.kairos.agent.ui.theme.AetherWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Dedicated Analytics tab matching the KAIROS AETHER 4-tab navigation architecture.
 * Unifies focus telemetry, distraction monitoring, weekly trend chart, and deep links
 * into Readiness, Diagnostics & Gestures, Memory, Agent View, App Blocking, and Logs.
 */
@Composable
fun AnalyticsScreen(
    onOpenAppBlocking: () -> Unit,
    onOpenReadiness: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenAgentView: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenTimeArchaeologist: () -> Unit = {},
    onOpenPrivacySentinel: () -> Unit = {},
    onOpenServiceDiagnostics: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var daily by remember { mutableStateOf(TaskSummaryStats("Today", 0, 0, 0, 0, 0, 0, 0)) }
    var weekly by remember { mutableStateOf(TaskSummaryStats("This week", 0, 0, 0, 0, 0, 0, 0)) }
    var goalMinutes by remember { mutableStateOf(180) }
    var bars by remember { mutableStateOf(listOf(0.2f, 0.3f, 0.25f, 0.45f, 0.6f, 0.7f, 0.85f)) }
    var feedbackBanner by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            val repo = TaskRepository.getInstance(context)
            val d = repo.getDailySummary()
            val w = repo.getWeeklySummary()
            val cfg = runCatching { DistractionMonitor.loadConfig(context) }.getOrNull()
            runCatching { DistractionMonitor.refreshNow(context) }
            val recent = repo.recentSessions.value
            val chartBars = if (recent.size >= 3) {
                recent.take(7).reversed().map { it.durationMinutes.coerceAtLeast(5).toFloat() }
            } else {
                listOf(
                    10f,
                    (w.focusMinutes / 6f).coerceAtLeast(10f),
                    18f,
                    (w.focusMinutes / 4f).coerceAtLeast(14f),
                    (d.focusMinutes.toFloat()).coerceAtLeast(12f),
                    (d.focusMinutes * 1.15f).coerceAtLeast(16f)
                )
            }
            Triple(d, w, Pair(cfg?.dailyStudyGoalMinutes ?: 180, chartBars))
        }
        daily = loaded.first
        weekly = loaded.second
        goalMinutes = loaded.third.first.coerceAtLeast(15)
        bars = loaded.third.second
    }

    val goalRatio = (daily.focusMinutes.toFloat() / goalMinutes.toFloat()).coerceIn(0f, 1f)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(AetherBgPrimary)
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp)
                .align(Alignment.TopCenter),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item(key = "analytics_header") {
                Column {
                    Text(
                        text = "Analytics",
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = AetherTextPrimary
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Focus velocity, distractions & system health",
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherTextSecondary
                    )
                }
            }

            if (!feedbackBanner.isNullOrBlank()) {
                item(key = "analytics_feedback") {
                    Text(
                        text = feedbackBanner.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherAccentBright
                    )
                }
            }

            item(key = "analytics_hero_overview") {
                AetherSurfaceCard(highlighted = true, cornerRadius = 22.dp) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Weekly Focus", style = MaterialTheme.typography.labelLarge, color = AetherTextSecondary)
                            Text(
                                text = formatMinutesHuman(weekly.focusMinutes),
                                style = AetherType.TimerDisplay.copy(fontSize = 34.sp),
                                color = AetherTextPrimary
                            )
                            Text(
                                text = "${weekly.completedSessions} sessions · ${daily.completedTasks}/${daily.totalTasks} tasks today",
                                style = MaterialTheme.typography.bodySmall,
                                color = AetherTextMuted
                            )
                        }
                        AetherProgressRing(
                            progress = goalRatio,
                            strokeWidth = 8.dp,
                            accentStart = AetherSuccess.copy(alpha = 0.7f),
                            accentEnd = AetherSuccess,
                            modifier = Modifier.size(84.dp)
                        ) {
                            Text(
                                text = "${(goalRatio * 100).toInt()}%",
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.SemiBold,
                                    fontFeatureSettings = "tnum"
                                ),
                                color = AetherTextPrimary
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                    AetherMiniBarChart(
                        values = bars,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(82.dp)
                    )
                }
            }

            item(key = "analytics_distractions") {
                StudyDistractionStatsCard(onFeedback = { feedbackBanner = it })
            }

            item(key = "analytics_system_links_header") {
                Text(
                    text = "System & Intelligence",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = AetherTextSecondary,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }

            item(key = "analytics_links") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    AetherStatusStrip(
                        title = "Time Archaeologist",
                        subtitle = "App timeline, hourly activity & focus estimates",
                        icon = Icons.Outlined.History,
                        iconTint = AetherAccentBright,
                        onClick = onOpenTimeArchaeologist,
                        trailing = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = AetherTextMuted) },
                        modifier = Modifier.testTag("analytics_open_time_archaeologist")
                    )
                    AetherStatusStrip(
                        title = "Privacy Sentinel",
                        subtitle = "Live permissions, active services & data disclosures",
                        icon = Icons.Outlined.Security,
                        iconTint = AetherSuccess,
                        onClick = onOpenPrivacySentinel,
                        trailing = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = AetherTextMuted) },
                        modifier = Modifier.testTag("analytics_open_privacy_sentinel")
                    )
                    AetherStatusStrip(
                        title = "Service Diagnostics",
                        subtitle = "Lifecycle registry, heartbeats & Kairos sensor sessions",
                        icon = Icons.Outlined.MonitorHeart,
                        iconTint = AetherAccentBright,
                        onClick = onOpenServiceDiagnostics,
                        trailing = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = AetherTextMuted) },
                        modifier = Modifier.testTag("analytics_open_service_diagnostics")
                    )
                    AetherStatusStrip(
                        title = "App Blocking",
                        subtitle = "Manage blocked apps & schedules",
                        icon = Icons.Outlined.Shield,
                        iconTint = AetherSuccess,
                        onClick = onOpenAppBlocking,
                        trailing = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = AetherTextMuted) },
                        modifier = Modifier.testTag("analytics_open_blocking")
                    )
                    AetherStatusStrip(
                        title = "Diagnostics & Gesture Controls",
                        subtitle = "Hand/eye gestures, STT/TTS & subsystem checks",
                        icon = Icons.Outlined.Speed,
                        iconTint = AetherAccentBright,
                        onClick = onOpenDiagnostics,
                        trailing = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = AetherTextMuted) },
                        modifier = Modifier.testTag("analytics_open_diagnostics")
                    )
                    AetherStatusStrip(
                        title = "Device Readiness",
                        subtitle = "Accessibility, overlay, mic & HyperOS checks",
                        icon = Icons.Outlined.VerifiedUser,
                        iconTint = AetherWarning,
                        onClick = onOpenReadiness,
                        trailing = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = AetherTextMuted) },
                        modifier = Modifier.testTag("analytics_open_readiness")
                    )
                    AetherStatusStrip(
                        title = "Memory & Knowledge",
                        subtitle = "Learned facts, context & skills",
                        icon = Icons.Outlined.Memory,
                        iconTint = AetherAccent,
                        onClick = onOpenMemory,
                        trailing = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = AetherTextMuted) },
                        modifier = Modifier.testTag("analytics_open_memory")
                    )
                    AetherStatusStrip(
                        title = "Live Agent View",
                        subtitle = "Screen intelligence & task trace",
                        icon = Icons.Outlined.MonitorHeart,
                        iconTint = AetherAccentBright,
                        onClick = onOpenAgentView,
                        trailing = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = AetherTextMuted) },
                        modifier = Modifier.testTag("analytics_open_agent_view")
                    )
                    AetherStatusStrip(
                        title = "Debug Logs",
                        subtitle = "Inspect runtime events & export telemetry",
                        icon = Icons.Outlined.BugReport,
                        iconTint = AetherTextSecondary,
                        onClick = onOpenLogs,
                        trailing = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = AetherTextMuted) },
                        modifier = Modifier.testTag("analytics_open_logs")
                    )
                }
            }
        }
    }
}
