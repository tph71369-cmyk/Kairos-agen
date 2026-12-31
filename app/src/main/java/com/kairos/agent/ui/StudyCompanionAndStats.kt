package com.kairos.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material.icons.outlined.TrendingUp
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.brain.ChatTurnMessage
import com.kairos.agent.brain.ProviderChain
import com.kairos.agent.brain.TextChatOutcome
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.skills.DistractionMonitor
import com.kairos.agent.skills.StudySessionManager
import com.kairos.agent.tasks.StudySessionRecord
import com.kairos.agent.tasks.TaskSummaryStats
import com.kairos.agent.ui.components.HudCard
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.StateActingAmber
import com.kairos.agent.ui.theme.StateLimitedCoral
import com.kairos.agent.ui.theme.StateListeningGreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StudyDashboardGoalsCard(
    dailySummary: TaskSummaryStats,
    weeklySummary: TaskSummaryStats,
    onFeedback: (String) -> Unit
) {
    val context = LocalContext.current
    val distCfg by DistractionMonitor.config.collectAsStateWithLifecycle()
    val goalMin = distCfg.dailyStudyGoalMinutes.coerceAtLeast(15)
    val progress = (dailySummary.focusMinutes.toFloat() / goalMin.toFloat()).coerceIn(0f, 1f)

    HudCard(borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.TrendingUp,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Today's Study Dashboard",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            ToolTag(
                text = "${(progress * 100).toInt()}% GOAL",
                accent = if (progress >= 1f) StateListeningGreen else MaterialTheme.colorScheme.primary
            )
        }

        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            StudyMetricPill(label = "Focused", value = "${dailySummary.focusMinutes}m")
            StudyMetricPill(label = "Goal", value = "${goalMin}m")
            StudyMetricPill(label = "Sessions", value = "${dailySummary.completedSessions}")
            StudyMetricPill(label = "Tasks Done", value = "${dailySummary.completedTasks}/${dailySummary.totalTasks}")
        }

        Spacer(modifier = Modifier.height(10.dp))
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth(),
            color = if (progress >= 1f) StateListeningGreen else MaterialTheme.colorScheme.primary
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "This week: ${weeklySummary.focusMinutes}m focused • ${weeklySummary.completedSessions} completed sessions",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        HorizontalDivider(
            modifier = Modifier.padding(vertical = 10.dp),
            color = MaterialTheme.colorScheme.outlineVariant
        )

        Text(
            text = "Daily Goal Target",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(4.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(60, 120, 180, 240, 360).forEach { mins ->
                FilterChip(
                    selected = distCfg.dailyStudyGoalMinutes == mins,
                    onClick = {
                        DistractionMonitor.saveConfig(context, distCfg.copy(dailyStudyGoalMinutes = mins))
                        onFeedback("Daily goal updated to ${mins}m.")
                    },
                    label = { Text("${mins / 60}h") },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Default Session Target",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(4.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(15, 25, 45, 60, 90).forEach { mins ->
                FilterChip(
                    selected = distCfg.sessionGoalMinutes == mins,
                    onClick = {
                        DistractionMonitor.saveConfig(context, distCfg.copy(sessionGoalMinutes = mins))
                        onFeedback("Default session target updated to ${mins}m.")
                    },
                    label = { Text("${mins}m") },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
        }
    }
}

@Composable
private fun StudyMetricPill(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StudyDistractionStatsCard(onFeedback: (String) -> Unit) {
    val context = LocalContext.current
    val snap by DistractionMonitor.snapshot.collectAsStateWithLifecycle()
    val cfg by DistractionMonitor.config.collectAsStateWithLifecycle()

    val limitMs = (cfg.dailyLimitMinutes * 60_000L).coerceAtLeast(60_000L)
    val usageRatio = (snap.todayTotalMs.toFloat() / limitMs.toFloat()).coerceIn(0f, 1f)

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HudCard(
            borderColor = if (usageRatio >= 1f) StateLimitedCoral.copy(alpha = 0.5f)
            else MaterialTheme.colorScheme.outlineVariant
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Distraction Monitoring",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                OutlinedButton(
                    onClick = {
                        DistractionMonitor.refreshAsync(context)
                        onFeedback("Distraction stats refreshed.")
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text("Refresh")
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                StudyMetricPill(label = "Today", value = snap.formattedTotalTime())
                StudyMetricPill(label = "Opens", value = "${snap.todayOpens}")
                StudyMetricPill(label = "Left Study", value = "${snap.leftStudyCount}")
                StudyMetricPill(label = "Limit", value = "${cfg.dailyLimitMinutes}m")
            }
            Spacer(modifier = Modifier.height(10.dp))
            LinearProgressIndicator(
                progress = { usageRatio },
                modifier = Modifier.fillMaxWidth(),
                color = when {
                    usageRatio >= 1f -> StateLimitedCoral
                    usageRatio >= 0.7f -> StateActingAmber
                    else -> StateListeningGreen
                }
            )
            if (snap.lastAlertMessage.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = StateActingAmber.copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = snap.lastAlertMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Enable distraction monitoring", style = MaterialTheme.typography.bodySmall)
                Switch(
                    checked = cfg.monitoringEnabled,
                    onCheckedChange = { DistractionMonitor.saveConfig(context, cfg.copy(monitoringEnabled = it)) }
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Alert when leaving Study screen", style = MaterialTheme.typography.bodySmall)
                Switch(
                    checked = cfg.alertOnLeaveStudy,
                    onCheckedChange = { DistractionMonitor.saveConfig(context, cfg.copy(alertOnLeaveStudy = it)) }
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Daily distraction limit",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(15, 30, 45, 60, 90).forEach { mins ->
                    FilterChip(
                        selected = cfg.dailyLimitMinutes == mins,
                        onClick = { DistractionMonitor.saveConfig(context, cfg.copy(dailyLimitMinutes = mins)) },
                        label = { Text("${mins}m") },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
            }
        }

        HudCard {
            Text(
                text = "Per-App Distraction Breakdown",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(8.dp))
            if (snap.perAppStats.isEmpty()) {
                Text(
                    text = "No distracting app usage recorded today. Mark apps as Track or Block in the Blocker tab.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                val maxMs = snap.perAppStats.maxOf { it.totalMs }.coerceAtLeast(1L)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    snap.perAppStats.forEach { stat ->
                        val mins = stat.totalMs / 60_000L
                        val secs = (stat.totalMs % 60_000L) / 1000L
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = stat.appLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = "${mins}m ${secs}s • ${stat.openCount}x",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            LinearProgressIndicator(
                                progress = { (stat.totalMs.toFloat() / maxMs.toFloat()).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                                color = StateActingAmber
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StudyAiCompanionAndHistory(
    recentSessions: List<StudySessionRecord>,
    activeTaskTitle: String,
    providerChain: ProviderChain?,
    settings: KairosSettings?
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val timerState by StudySessionManager.state.collectAsStateWithLifecycle()

    var question by remember { mutableStateOf("") }
    var aiReply by remember { mutableStateOf("") }
    var aiLoading by remember { mutableStateOf(false) }

    fun askAi(promptText: String) {
        val clean = promptText.trim()
        if (clean.isEmpty() || aiLoading) return
        aiLoading = true
        scope.launch {
            val reply = if (providerChain != null && settings != null) {
                withContext(Dispatchers.IO) {
                    val outcome = runCatching {
                        providerChain.chatCompletion(
                            messages = listOf(
                                ChatTurnMessage(
                                    role = "system",
                                    content = "You are Kairos, a calm, sharp, practical AI study companion. " +
                                        "Give concise, step-by-step guidance or motivation in 2-5 short sentences. " +
                                        "Current study task: ${activeTaskTitle.ifBlank { "General study" }}."
                                ),
                                ChatTurnMessage(role = "user", content = clean)
                            ),
                            jsonMode = false,
                            settings = settings
                        )
                    }.getOrNull()
                    when (outcome) {
                        is TextChatOutcome.Reply -> outcome.content
                        is TextChatOutcome.RateLimited -> "AI model rate-limited (${outcome.retryAfterSec}s). Local tip: ${StudySessionManager.nextStuckHint(context)}"
                        is TextChatOutcome.Unavailable -> "No AI model configured in Settings yet. Local hint: ${StudySessionManager.nextStuckHint(context)}"
                        is TextChatOutcome.Failed -> "AI request failed (${outcome.reason.take(80)}). Local hint: ${StudySessionManager.nextStuckHint(context)}"
                        null -> "AI temporarily unavailable. Local hint: ${StudySessionManager.nextStuckHint(context)}"
                    }
                }
            } else {
                StudySessionManager.nextStuckHint(context, clean)
            }
            aiReply = reply
            aiLoading = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HudCard(borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "AI Study Companion",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { StudySessionManager.nextStuckHint(context) },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("coach_stuck_hint")
                ) {
                    Icon(Icons.Outlined.Lightbulb, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("I'm Stuck (Hint)")
                }
                OutlinedButton(
                    enabled = !aiLoading,
                    onClick = { askAi("Give me a quick, practical motivation nudge to stay focused for the next 25 minutes.") },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text("Motivate Me")
                }
                OutlinedButton(
                    enabled = !aiLoading,
                    onClick = { askAi("Help me break my current study task into a concrete 10-minute start plan.") },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text("Start Plan")
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = question,
                    onValueChange = { question = it },
                    label = { Text("Ask AI study tutor…") },
                    singleLine = true,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("study_ai_input")
                )
                Button(
                    enabled = question.isNotBlank() && !aiLoading,
                    onClick = {
                        val q = question
                        question = ""
                        askAi(q)
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("study_ai_send")
                ) {
                    if (aiLoading) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Outlined.Send, contentDescription = "Ask AI Tutor", modifier = Modifier.size(18.dp))
                    }
                }
            }
            val shownReply = aiReply.ifBlank { timerState.activeHintText }
            if (shownReply.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = shownReply,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        HudCard {
            Text(
                text = "Study History",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(8.dp))
            if (recentSessions.isEmpty()) {
                Text(
                    text = "No completed study sessions yet. Start your first focus block above!",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                val fmt = remember { SimpleDateFormat("MMM d, HH:mm", Locale.US) }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    recentSessions.take(15).forEach { s ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${s.mode} • ${s.taskTitle.ifBlank { "General study" }}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${fmt.format(Date(s.startedAtMs))} • ${s.durationMinutes}m • ${s.appSwitchCount} switches",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            ToolTag(
                                text = if (s.completed) "DONE" else "PARTIAL",
                                accent = if (s.completed) StateListeningGreen else StateActingAmber
                            )
                        }
                    }
                }
            }
        }
    }
}
