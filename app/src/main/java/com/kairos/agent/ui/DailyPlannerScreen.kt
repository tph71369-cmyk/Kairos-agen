package com.kairos.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.BookmarkAdd
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.planner.PlannerItemKind
import com.kairos.agent.planner.UnifiedDailyPlannerEngine
import com.kairos.agent.planner.UnifiedDayPlan
import com.kairos.agent.planner.WorkspaceResumeEngine
import com.kairos.agent.tasks.TaskPriority
import com.kairos.agent.tasks.TaskRepository
import com.kairos.agent.ui.components.AetherSurfaceCard
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherBgPrimary
import com.kairos.agent.ui.theme.AetherError
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherTextMuted
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import com.kairos.agent.ui.theme.AetherWarning

private val PlannerTabs = listOf("Today's Plan", "Where Was I?")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DailyPlannerScreen(
    assistantName: String,
    onBack: () -> Unit,
    onOpenSimulator: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val checkpoints by WorkspaceResumeEngine.checkpoints.collectAsStateWithLifecycle()

    var selectedTab by remember { mutableIntStateOf(0) }
    var startHour by remember { mutableIntStateOf(8) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var quickTaskTitle by remember { mutableStateOf("") }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var showSaveCheckpointDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        WorkspaceResumeEngine.load(context)
    }

    val plan: UnifiedDayPlan = remember(startHour, refreshTick, checkpoints) {
        UnifiedDailyPlannerEngine.buildDayPlan(context, startHour = startHour)
    }
    val resumeBriefing = remember(refreshTick, checkpoints) {
        WorkspaceResumeEngine.buildResumeBriefing(context)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(AetherBgPrimary)
            .widthIn(max = 860.dp)
            .padding(horizontal = 16.dp)
    ) {
        Spacer(modifier = Modifier.height(10.dp))
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack, modifier = Modifier.testTag("planner_back_btn")) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = AetherTextPrimary)
            }
            Column {
                Text(
                    text = "Daily Planner",
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = AetherTextPrimary
                )
                Text(
                    text = "${plan.dateKey} · Wake ${plan.wakeTimeLabel} · $assistantName",
                    style = MaterialTheme.typography.bodySmall,
                    color = AetherTextSecondary
                )
            }
        }

        statusBanner?.let { banner ->
            Spacer(modifier = Modifier.height(8.dp))
            AetherSurfaceCard(highlighted = true, contentPadding = 12.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(banner, style = MaterialTheme.typography.bodySmall, color = AetherTextPrimary, modifier = Modifier.weight(1f))
                    TextButton(onClick = { statusBanner = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("OK") }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        PrimaryTabRow(
            selectedTabIndex = selectedTab,
            containerColor = AetherBgPrimary,
            contentColor = AetherAccent
        ) {
            PlannerTabs.forEachIndexed { idx, title ->
                Tab(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("planner_tab_$idx"),
                    text = { Text(title) }
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        when (selectedTab) {
            0 -> LazyColumn(
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    AetherSurfaceCard(highlighted = true) {
                        ToolTag(text = "${plan.totalPlannedMinutes}M PLANNED · ${plan.completedCount} DONE", accent = AetherAccent)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(plan.goal, style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text("Next small step: ${plan.nextSmallAction}", style = MaterialTheme.typography.bodySmall, color = AetherSuccess)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(plan.calendarSummary, style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                    }
                }

                item {
                    AetherSurfaceCard(contentPadding = 14.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = quickTaskTitle,
                                onValueChange = { quickTaskTitle = it },
                                label = { Text("Quick add task") },
                                singleLine = true,
                                modifier = Modifier.weight(1f).testTag("planner_quick_task_input")
                            )
                            Button(
                                enabled = quickTaskTitle.isNotBlank(),
                                onClick = {
                                    TaskRepository.getInstance(context).addTask(
                                        title = quickTaskTitle.trim(),
                                        priority = TaskPriority.MEDIUM,
                                        estimatedMinutes = 30
                                    )
                                    quickTaskTitle = ""
                                    refreshTick++
                                    statusBanner = "Added task to today's plan."
                                },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("planner_quick_add_btn")
                            ) {
                                Icon(Icons.Outlined.Add, contentDescription = "Add task", modifier = Modifier.size(18.dp))
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    val created = UnifiedDailyPlannerEngine.promoteTomorrowPlanToTasks(context)
                                    refreshTick++
                                    statusBanner = if (created > 0) "Synced $created item(s) from Tomorrow Plan." else "Tomorrow Plan is already synced."
                                },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("planner_sync_tomorrow_btn")
                            ) {
                                Icon(Icons.Outlined.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Sync Tomorrow")
                            }
                            OutlinedButton(
                                onClick = onOpenSimulator,
                                modifier = Modifier.heightIn(min = 48.dp).testTag("planner_open_simulator_btn")
                            ) {
                                Icon(Icons.Outlined.History, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("What-If Simulator")
                            }
                        }
                    }
                }

                item {
                    AetherSurfaceCard(contentPadding = 14.dp) {
                        Text("Suggested Time Blocks", style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
                        Spacer(modifier = Modifier.height(6.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf(6 to "6 AM", 8 to "8 AM", 10 to "10 AM", 14 to "2 PM", 18 to "6 PM").forEach { (h, lbl) ->
                                FilterChip(
                                    selected = startHour == h,
                                    onClick = { startHour = h },
                                    label = { Text(lbl) },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        if (plan.scheduleBlocks.isEmpty()) {
                            Text("Add open tasks to generate a suggested schedule.", style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                        } else {
                            plan.scheduleBlocks.forEach { block ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("${block.startLabel}–${block.endLabel}", style = MaterialTheme.typography.labelMedium, color = AetherAccent)
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text(block.title, style = MaterialTheme.typography.bodySmall, color = AetherTextPrimary, modifier = Modifier.weight(1f))
                                    Text("${block.minutes}m", style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                                }
                            }
                        }
                    }
                }

                items(plan.items, key = { it.id }) { item ->
                    val tagAccent = when (item.kind) {
                        PlannerItemKind.TASK -> AetherAccent
                        PlannerItemKind.TOMORROW_PLAN -> AetherSuccess
                        PlannerItemKind.MISSION -> AetherWarning
                        PlannerItemKind.DECISION_REVIEW -> AetherError
                    }
                    AetherSurfaceCard(contentPadding = 12.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (item.kind == PlannerItemKind.TASK) {
                                    IconButton(
                                        onClick = {
                                            TaskRepository.getInstance(context).setTaskCompleted(item.sourceId, !item.completed)
                                            refreshTick++
                                        }
                                    ) {
                                        Icon(
                                            if (item.completed) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                                            contentDescription = if (item.completed) "Mark incomplete" else "Mark done",
                                            tint = if (item.completed) AetherSuccess else AetherTextMuted
                                        )
                                    }
                                }
                                Column {
                                    Text(item.title, style = MaterialTheme.typography.bodyMedium, color = AetherTextPrimary)
                                    Text(item.subtitle, style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                                }
                            }
                            ToolTag(text = item.kind.label.uppercase(), accent = tagAccent)
                        }
                    }
                }
            }

            1 -> LazyColumn(
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    AetherSurfaceCard(highlighted = true) {
                        ToolTag(text = "CURRENT CONTEXT", accent = AetherAccent)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(resumeBriefing.headline, style = MaterialTheme.typography.titleMedium, color = AetherTextPrimary)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(resumeBriefing.nextStep, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                        if (resumeBriefing.activeFileName.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text("Recent file: ${resumeBriefing.activeFileName}", style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                        }
                        if (resumeBriefing.activeMissionTitle.isNotBlank()) {
                            Text("Active mission: ${resumeBriefing.activeMissionTitle}", style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                        }
                        if (resumeBriefing.dueDecisionTitle.isNotBlank()) {
                            Text("Due review: ${resumeBriefing.dueDecisionTitle}", style = MaterialTheme.typography.labelSmall, color = AetherWarning)
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            onClick = { showSaveCheckpointDialog = true },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("planner_save_checkpoint_btn")
                        ) {
                            Icon(Icons.Outlined.BookmarkAdd, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Save Checkpoint")
                        }
                    }
                }

                items(checkpoints, key = { it.id }) { cp ->
                    AetherSurfaceCard(contentPadding = 12.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(Icons.Outlined.History, contentDescription = null, tint = AetherAccent, modifier = Modifier.size(18.dp))
                                Column {
                                    Text(cp.label, style = MaterialTheme.typography.bodyMedium, color = AetherTextPrimary)
                                    if (cp.noteSnippet.isNotBlank()) {
                                        Text(cp.noteSnippet, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                                    }
                                    if (cp.fileName.isNotBlank()) {
                                        Text("File: ${cp.fileName}", style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                                    }
                                }
                            }
                            IconButton(onClick = { WorkspaceResumeEngine.deleteCheckpoint(context, cp.id) }) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete checkpoint", tint = AetherError, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSaveCheckpointDialog) {
        SaveCheckpointDialog(
            onDismiss = { showSaveCheckpointDialog = false },
            onSave = { label, taskTitle, note ->
                WorkspaceResumeEngine.saveCheckpoint(
                    context = context,
                    label = label,
                    taskTitle = taskTitle,
                    noteSnippet = note
                )
                showSaveCheckpointDialog = false
                refreshTick++
                statusBanner = "Saved checkpoint: $label"
            }
        )
    }
}

@Composable
private fun SaveCheckpointDialog(
    onDismiss: () -> Unit,
    onSave: (String, String, String) -> Unit
) {
    var label by remember { mutableStateOf("") }
    var taskTitle by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save Context Checkpoint") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("Where are you? (e.g. Optics Q14)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("planner_cp_label_input")
                )
                OutlinedTextField(
                    value = taskTitle,
                    onValueChange = { taskTitle = it },
                    label = { Text("Active task (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("Next exact step when returning") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                enabled = label.isNotBlank(),
                onClick = { onSave(label, taskTitle, note) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("planner_cp_save_btn")
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    )
}
