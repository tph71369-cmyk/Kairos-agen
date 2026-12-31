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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.brain.ToolRiskLevel
import com.kairos.agent.mission.Mission
import com.kairos.agent.mission.MissionOrchestrator
import com.kairos.agent.mission.MissionPriority
import com.kairos.agent.mission.MissionStatus
import com.kairos.agent.mission.MissionStep
import com.kairos.agent.mission.MissionStepStatus
import com.kairos.agent.mission.MissionStore
import com.kairos.agent.mission.RecoveryOrchestrator
import com.kairos.agent.mission.RecoveryReport
import com.kairos.agent.mission.RecoverySeverity
import com.kairos.agent.ui.components.AetherSurfaceCard
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherAccentBright
import com.kairos.agent.ui.theme.AetherBgPrimary
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherError
import com.kairos.agent.ui.theme.AetherOnAccent
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherTextMuted
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import com.kairos.agent.ui.theme.AetherWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MissionControlScreen(
    assistantName: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val missions by MissionStore.missions.collectAsStateWithLifecycle()
    var banner by remember { mutableStateOf<String?>(null) }
    var recoveryReport by remember { mutableStateOf<RecoveryReport?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            MissionStore.load(context)
        }
        recoveryReport = withContext(Dispatchers.IO) {
            RecoveryOrchestrator.inspect(context)
        }
    }

    val activeCount = missions.count { it.status.isActive() }
    val approvalCount = missions.count { it.status == MissionStatus.WAITING_APPROVAL }
    val doneCount = missions.count { it.status == MissionStatus.COMPLETED }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(AetherBgPrimary)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp)
                .align(Alignment.TopCenter)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("mission_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = "Back",
                        tint = AetherTextPrimary
                    )
                }
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(AetherAccent.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.RocketLaunch,
                        contentDescription = null,
                        tint = AetherAccentBright,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Mission Control",
                        style = MaterialTheme.typography.titleLarge,
                        color = AetherTextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "$assistantName · Resumable WorkManager queue",
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherTextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = {
                        scope.launch {
                            recoveryReport = withContext(Dispatchers.IO) {
                                RecoveryOrchestrator.inspect(context)
                            }
                            banner = "Refreshed mission status and recovery health."
                        }
                    },
                    modifier = Modifier.testTag("mission_refresh_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = "Refresh missions",
                        tint = AetherTextSecondary
                    )
                }
            }

            if (!banner.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = AetherAccent.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, AetherAccent.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = banner.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = AetherTextPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { banner = null }) {
                            Text("OK", color = AetherAccentBright)
                        }
                    }
                }
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item("mission_summary") {
                    AetherSurfaceCard(highlighted = approvalCount > 0) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            MetricPill("Active", activeCount.toString(), AetherAccentBright)
                            MetricPill("Approval", approvalCount.toString(), if (approvalCount > 0) AetherWarning else AetherTextMuted)
                            MetricPill("Completed", doneCount.toString(), AetherSuccess)
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { showCreateDialog = true },
                                colors = ButtonDefaults.buttonColors(containerColor = AetherAccent, contentColor = AetherOnAccent),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("mission_create_button")
                            ) {
                                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("New Mission")
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val report = withContext(Dispatchers.IO) {
                                            RecoveryOrchestrator.recoverAllSafe(context)
                                        }
                                        recoveryReport = report
                                        banner = report.summary
                                    }
                                },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("mission_recover_button")
                            ) { Text("Recover") }
                        }
                    }
                }

                recoveryReport?.let { report ->
                    item("recovery_report") {
                        val hasRecoverable = report.items.any { it.severity == RecoverySeverity.RECOVERABLE }
                        AetherSurfaceCard(
                            borderColor = if (hasRecoverable) AetherWarning.copy(alpha = 0.5f) else AetherBorder
                        ) {
                            Text(
                                text = "Recovery Orchestrator",
                                style = MaterialTheme.typography.titleSmall,
                                color = AetherTextPrimary
                            )
                            Text(
                                text = report.summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (hasRecoverable) AetherWarning else AetherTextSecondary
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            report.items.forEach { item ->
                                Text(
                                    text = "• ${item.source}: ${item.detail}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = when (item.severity) {
                                        RecoverySeverity.RECOVERABLE -> AetherWarning
                                        RecoverySeverity.OK -> AetherSuccess
                                        RecoverySeverity.INFO -> AetherTextMuted
                                    }
                                )
                            }
                        }
                    }
                }

                if (missions.isEmpty()) {
                    item("mission_empty") {
                        AetherSurfaceCard {
                            Text(
                                text = "No missions queued yet",
                                style = MaterialTheme.typography.titleSmall,
                                color = AetherTextPrimary
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Create a checkpointed mission to run multi-step workflows with WorkManager retries, pause/resume, and approval gates for HIGH-risk steps.",
                                style = MaterialTheme.typography.bodySmall,
                                color = AetherTextSecondary
                            )
                        }
                    }
                } else {
                    items(missions, key = { it.id }) { mission ->
                        MissionCard(
                            mission = mission,
                            onRunNow = {
                                scope.launch {
                                    val outcome = withContext(Dispatchers.IO) {
                                        MissionOrchestrator.executeMission(context, mission.id)
                                    }
                                    banner = "${mission.title}: ${outcome.name.replace('_', ' ').lowercase()}."
                                }
                            },
                            onPause = {
                                MissionOrchestrator.pauseMission(context, mission.id)
                                banner = "Paused \"${mission.title}\"."
                            },
                            onResume = {
                                MissionOrchestrator.resumeMission(context, mission.id)
                                banner = "Resumed \"${mission.title}\"."
                            },
                            onCancel = {
                                MissionOrchestrator.cancelMission(context, mission.id)
                                banner = "Cancelled \"${mission.title}\"."
                            },
                            onDelete = {
                                MissionWorkerSafeCancel.cancel(context, mission.id)
                                MissionStore.delete(context, mission.id)
                                banner = "Deleted \"${mission.title}\"."
                            },
                            onApproveStep = { stepId ->
                                MissionOrchestrator.approvePendingStep(context, mission.id, stepId, scheduleBackground = true)
                                banner = "Approved step and re-queued \"${mission.title}\"."
                            }
                        )
                    }
                }

                item("mission_background_note") {
                    AetherSurfaceCard(borderColor = AetherWarning.copy(alpha = 0.4f)) {
                        Text(
                            text = "Background Execution Limit",
                            style = MaterialTheme.typography.labelMedium,
                            color = AetherWarning
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "WorkManager complements existing JobService and AlarmManager tasks. Aggressive OEM battery savers (such as HyperOS) may delay background runs until charging or app open unless unrestricted battery access is enabled.",
                            style = MaterialTheme.typography.bodySmall,
                            color = AetherTextSecondary
                        )
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        CreateMissionDialog(
            onDismiss = { showCreateDialog = false },
            onCreate = { title, goal, priority, needsNet, needsCharge, steps ->
                MissionOrchestrator.createAndQueueMission(
                    context = context,
                    title = title,
                    goal = goal,
                    steps = steps,
                    priority = priority,
                    requiresNetwork = needsNet,
                    requiresCharging = needsCharge,
                    scheduleBackground = true
                )
                showCreateDialog = false
                banner = "Queued mission \"$title\"."
            }
        )
    }
}

private object MissionWorkerSafeCancel {
    fun cancel(context: android.content.Context, missionId: String) {
        com.kairos.agent.mission.MissionWorker.cancelMissionWork(context, missionId)
    }
}

@Composable
private fun MetricPill(label: String, value: String, color: androidx.compose.ui.graphics.Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
            color = color
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = AetherTextMuted
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MissionCard(
    mission: Mission,
    onRunNow: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    onApproveStep: (String) -> Unit
) {
    val badgeColor = when (mission.status) {
        MissionStatus.COMPLETED -> AetherSuccess
        MissionStatus.WAITING_APPROVAL -> AetherWarning
        MissionStatus.FAILED, MissionStatus.CANCELLED -> AetherError
        MissionStatus.RUNNING, MissionStatus.QUEUED -> AetherAccentBright
        MissionStatus.PAUSED -> AetherTextMuted
    }

    AetherSurfaceCard(highlighted = mission.status == MissionStatus.WAITING_APPROVAL) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = mission.title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = AetherTextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (mission.goal.isNotBlank()) {
                    Text(
                        text = mission.goal,
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherTextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            ToolTag(text = mission.status.label.uppercase(), accent = badgeColor)
        }
        Spacer(modifier = Modifier.height(8.dp))
        LinearProgressIndicator(
            progress = { mission.progressFraction() },
            color = badgeColor,
            trackColor = AetherBorder,
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
        )
        Spacer(modifier = Modifier.height(4.dp))
        val constraintsText = buildList {
            add("${mission.completedStepCount()}/${mission.steps.size} steps")
            add(mission.priority.label)
            if (mission.requiresNetwork) add("Network")
            if (mission.requiresCharging) add("Charging")
        }.joinToString(" · ")
        Text(constraintsText, style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)

        if (mission.recoveryNote.isNotBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(mission.recoveryNote, style = MaterialTheme.typography.labelSmall, color = AetherTextSecondary)
        }

        if (mission.steps.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            HorizontalDivider(color = AetherBorder.copy(alpha = 0.5f))
            Spacer(modifier = Modifier.height(6.dp))
            mission.steps.forEach { step ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = when (step.status) {
                            MissionStepStatus.COMPLETED -> Icons.Outlined.CheckCircle
                            MissionStepStatus.FAILED -> Icons.Outlined.ErrorOutline
                            else -> Icons.Outlined.RadioButtonUnchecked
                        },
                        contentDescription = step.status.label,
                        tint = when (step.status) {
                            MissionStepStatus.COMPLETED -> AetherSuccess
                            MissionStepStatus.FAILED -> AetherError
                            MissionStepStatus.WAITING_APPROVAL -> AetherWarning
                            else -> AetherTextMuted
                        },
                        modifier = Modifier.size(18.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = step.title,
                            style = MaterialTheme.typography.bodySmall,
                            color = AetherTextPrimary
                        )
                        val meta = buildString {
                            append(step.toolName)
                            if (step.riskLevel == ToolRiskLevel.HIGH) append(" · HIGH RISK")
                            if (step.retryCount > 0) append(" · retry ${step.retryCount}/${step.maxRetries}")
                            if (step.resultSummary.isNotBlank()) append(" · ${step.resultSummary}")
                        }
                        Text(
                            text = meta,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (step.riskLevel == ToolRiskLevel.HIGH) AetherWarning else AetherTextMuted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (step.status == MissionStepStatus.WAITING_APPROVAL) {
                        Button(
                            onClick = { onApproveStep(step.id) },
                            colors = ButtonDefaults.buttonColors(containerColor = AetherWarning, contentColor = AetherOnAccent),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("mission_approve_${step.id}")
                        ) { Text("Approve") }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (!mission.status.isTerminal() && mission.status != MissionStatus.WAITING_APPROVAL) {
                OutlinedButton(
                    onClick = onRunNow,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("mission_run_${mission.id}")
                ) {
                    Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Run Now")
                }
            }
            if (mission.status == MissionStatus.QUEUED || mission.status == MissionStatus.RUNNING) {
                OutlinedButton(
                    onClick = onPause,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Outlined.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Pause")
                }
            } else if (mission.status == MissionStatus.PAUSED) {
                OutlinedButton(
                    onClick = onResume,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Resume")
                }
            }
            if (!mission.status.isTerminal()) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Outlined.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Cancel")
                }
            }
            IconButton(
                onClick = onDelete,
                modifier = Modifier.testTag("mission_delete_${mission.id}")
            ) {
                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete ${mission.title}", tint = AetherError)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CreateMissionDialog(
    onDismiss: () -> Unit,
    onCreate: (String, String, MissionPriority, Boolean, Boolean, List<MissionStep>) -> Unit
) {
    var title by remember { mutableStateOf("Study Session Prep") }
    var goal by remember { mutableStateOf("Sync study context and record checkpoint.") }
    var priority by remember { mutableStateOf(MissionPriority.NORMAL) }
    var requiresNetwork by remember { mutableStateOf(false) }
    var requiresCharging by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New Background Mission") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Mission title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("mission_title_input")
                )
                OutlinedTextField(
                    value = goal,
                    onValueChange = { goal = it },
                    label = { Text("Goal / note") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MissionPriority.entries.forEach { p ->
                        FilterChip(
                            selected = priority == p,
                            onClick = { priority = p },
                            label = { Text(p.label) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = requiresNetwork, onCheckedChange = { requiresNetwork = it })
                    Text("Require network", style = MaterialTheme.typography.bodySmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = requiresCharging, onCheckedChange = { requiresCharging = it })
                    Text("Require charging", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val step1 = MissionStep(
                        id = "prep",
                        title = "Refresh personal intelligence state",
                        toolName = "refresh_intelligence"
                    )
                    val step2 = MissionStep(
                        id = "log",
                        title = "Log mission goal note",
                        toolName = "log",
                        dependsOnStepIds = listOf("prep")
                    )
                    val step3 = MissionStep(
                        id = "done",
                        title = "Save completion checkpoint",
                        toolName = "checkpoint",
                        dependsOnStepIds = listOf("log")
                    )
                    onCreate(title, goal, priority, requiresNetwork, requiresCharging, listOf(step1, step2, step3))
                },
                colors = ButtonDefaults.buttonColors(containerColor = AetherAccent, contentColor = AetherOnAccent),
                modifier = Modifier.heightIn(min = 48.dp).testTag("mission_confirm_create")
            ) { Text("Queue Mission") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Cancel")
            }
        }
    )
}
