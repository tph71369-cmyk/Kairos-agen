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
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Style
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.mission.MissionStore
import com.kairos.agent.mission.MissionWorker
import com.kairos.agent.proactive.AutonomyRuleEngine
import com.kairos.agent.proactive.NaturalLanguageAutonomyBuilder
import com.kairos.agent.research.ResearchBriefEngine
import com.kairos.agent.research.ResearchOutcome
import com.kairos.agent.tasks.FlashcardRepository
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
import com.kairos.agent.workflow.WorkflowComposer
import com.kairos.agent.workflow.WorkflowStep
import com.kairos.agent.workflow.WorkflowStepKind
import com.kairos.agent.workflow.WorkflowTemplate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val ResearchWorkflowTabs = listOf("Research", "Workflows", "NL Rules")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ResearchWorkflowScreen(
    settings: KairosSettings,
    assistantName: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val briefs by ResearchBriefEngine.briefs.collectAsStateWithLifecycle()
    val workflows by WorkflowComposer.workflows.collectAsStateWithLifecycle()
    val autonomyRules by AutonomyRuleEngine.rules.collectAsStateWithLifecycle()

    var selectedTab by remember { mutableIntStateOf(0) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    // Research state
    var topicInput by remember { mutableStateOf("") }
    var researching by remember { mutableStateOf(false) }
    var expandedBriefId by remember { mutableStateOf<String?>(null) }
    val plannedQuestions = remember(topicInput) {
        if (topicInput.trim().length >= 3) ResearchBriefEngine.buildResearchPlan(topicInput) else emptyList()
    }

    // Workflow composer dialog state
    var showNewWorkflowDialog by remember { mutableStateOf(false) }

    // NL rule state
    var nlInput by remember { mutableStateOf("") }
    val draft = remember(nlInput) { NaturalLanguageAutonomyBuilder.parse(nlInput) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            ResearchBriefEngine.load(context)
            WorkflowComposer.load(context)
            AutonomyRuleEngine.load(context)
        }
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
            IconButton(onClick = onBack, modifier = Modifier.testTag("rw_back_btn")) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = AetherTextPrimary)
            }
            Column {
                Text(
                    text = "Research & Workflows",
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = AetherTextPrimary
                )
                Text(
                    text = "Cited briefs, chains & plain-English rules for $assistantName",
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
            ResearchWorkflowTabs.forEachIndexed { idx, title ->
                Tab(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("rw_tab_$idx"),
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
                    AetherSurfaceCard {
                        OutlinedTextField(
                            value = topicInput,
                            onValueChange = { topicInput = it },
                            label = { Text("Research topic") },
                            placeholder = { Text("e.g. Carnot cycle efficiency formula") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("rw_research_input")
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            if (settings.localOnlyMode) {
                                "Local-only mode is ON — web research requests are blocked."
                            } else {
                                "Uses your Tavily key when configured, with automatic DuckDuckGo fallback."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (settings.localOnlyMode) AetherWarning else AetherTextSecondary
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(
                            enabled = topicInput.isNotBlank() && !researching,
                            onClick = {
                                researching = true
                                val topic = topicInput
                                scope.launch {
                                    when (val res = ResearchBriefEngine.runResearch(context, topic, settings)) {
                                        is ResearchOutcome.Success -> {
                                            topicInput = ""
                                            statusBanner = "Saved cited brief via ${res.brief.engineUsed}."
                                        }
                                        is ResearchOutcome.Unavailable -> statusBanner = res.reason
                                        is ResearchOutcome.Failed -> statusBanner = res.reason
                                    }
                                    researching = false
                                }
                            },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("rw_research_run_btn")
                        ) {
                            if (researching) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Researching…")
                            } else {
                                Icon(Icons.Outlined.TravelExplore, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Run Research")
                            }
                        }
                        if (plannedQuestions.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                "Planned Sub-Questions",
                                style = MaterialTheme.typography.labelMedium,
                                color = AetherAccent
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            plannedQuestions.take(3).forEachIndexed { idx, q ->
                                Text(
                                    "${idx + 1}. $q",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = AetherTextMuted
                                )
                            }
                        }
                    }
                }
                items(briefs, key = { it.id }) { brief ->
                    val isExpanded = expandedBriefId == brief.id
                    AetherSurfaceCard(highlighted = isExpanded, contentPadding = 14.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                ToolTag(text = "${brief.engineUsed.uppercase()} · ${brief.sources.size} SRC", accent = AetherSuccess)
                                if (brief.knowledgeGaps.isNotEmpty()) {
                                    ToolTag(text = "${brief.knowledgeGaps.size} GAP${if (brief.knowledgeGaps.size == 1) "" else "S"}", accent = AetherWarning)
                                }
                            }
                            Row {
                                IconButton(
                                    onClick = { expandedBriefId = if (isExpanded) null else brief.id },
                                    modifier = Modifier.testTag("rw_brief_toggle_${brief.id}")
                                ) {
                                    Icon(
                                        if (isExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                        contentDescription = if (isExpanded) "Collapse report" else "Expand report",
                                        tint = AetherTextSecondary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                IconButton(onClick = { ResearchBriefEngine.deleteBrief(context, brief.id) }) {
                                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete brief", tint = AetherError, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                        Text(brief.topic, style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(brief.summary, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                        brief.sources.take(if (isExpanded) 5 else 3).forEachIndexed { idx, src ->
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                "[${idx + 1}] ${src.title}${if (src.url.isNotBlank()) " — ${src.url}" else ""}",
                                style = MaterialTheme.typography.labelSmall,
                                color = AetherTextMuted,
                                maxLines = if (isExpanded) 2 else 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        if (isExpanded) {
                            if (brief.sourceComparison.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Text("Source Comparison", style = MaterialTheme.typography.labelLarge, color = AetherAccent)
                                Spacer(modifier = Modifier.height(4.dp))
                                brief.sourceComparison.forEach { row ->
                                    Text(
                                        "[${row.index}] ${row.domain} · shared: ${row.sharedTerms.ifEmpty { listOf("none") }.joinToString(", ")} · unique: ${row.uniqueTerms.ifEmpty { listOf("none") }.joinToString(", ")}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = AetherTextSecondary
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                }
                            }
                            if (brief.knowledgeGaps.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Text("Knowledge Gaps", style = MaterialTheme.typography.labelLarge, color = AetherWarning)
                                Spacer(modifier = Modifier.height(4.dp))
                                brief.knowledgeGaps.forEach { gap ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            "• $gap",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = AetherTextSecondary,
                                            modifier = Modifier.weight(1f)
                                        )
                                        if (!gap.startsWith("Cross-check")) {
                                            TextButton(
                                                onClick = { topicInput = gap.take(90) },
                                                modifier = Modifier.heightIn(min = 48.dp)
                                            ) {
                                                Text("Queue")
                                            }
                                        }
                                    }
                                }
                            }
                            if (brief.practiceQuestions.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Text("Practice Prompts", style = MaterialTheme.typography.labelLarge, color = AetherSuccess)
                                Spacer(modifier = Modifier.height(4.dp))
                                brief.practiceQuestions.forEach { pq ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            "• $pq",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = AetherTextPrimary,
                                            modifier = Modifier.weight(1f)
                                        )
                                        TextButton(
                                            onClick = {
                                                val created = FlashcardRepository.getInstance(context).addCard(
                                                    front = pq,
                                                    back = brief.keyFindings.firstOrNull() ?: brief.summary,
                                                    deck = brief.topic.take(30)
                                                )
                                                statusBanner = if (created != null) {
                                                    "Added flashcard to deck \"${created.deck}\"."
                                                } else {
                                                    "Could not save flashcard."
                                                }
                                            },
                                            modifier = Modifier.heightIn(min = 48.dp)
                                        ) {
                                            Icon(Icons.Outlined.Style, contentDescription = null, modifier = Modifier.size(14.dp))
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text("Card")
                                        }
                                    }
                                }
                            }
                            if (brief.assumptionsNote.isNotBlank()) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Text("Fact vs. Synthesis", style = MaterialTheme.typography.labelMedium, color = AetherTextMuted)
                                Text(brief.assumptionsNote, style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    val slug = ResearchBriefEngine.saveBriefToWiki(context, brief)
                                    statusBanner = "Saved to Wiki ($slug) — linked in Memory Palace Graph."
                                },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("rw_save_wiki_btn")
                            ) {
                                Icon(Icons.Outlined.Book, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Save to Wiki")
                            }
                            OutlinedButton(
                                onClick = {
                                    val ok = ResearchBriefEngine.shareBriefReport(context, brief)
                                    if (!ok) statusBanner = "Could not open ShareSheet on this device."
                                },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("rw_share_report_btn")
                            ) {
                                Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Share Report")
                            }
                        }
                    }
                }
            }

            1 -> LazyColumn(
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    Button(
                        onClick = { showNewWorkflowDialog = true },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("rw_new_workflow_btn")
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("New Workflow")
                    }
                }
                items(workflows, key = { it.id }) { wf ->
                    AetherSurfaceCard(highlighted = wf.builtIn, contentPadding = 14.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ToolTag(
                                text = if (wf.builtIn) "BUILT-IN" else "CUSTOM · ${wf.runCount} RUNS",
                                accent = if (wf.builtIn) AetherAccent else AetherSuccess
                            )
                            if (!wf.builtIn) {
                                IconButton(onClick = { WorkflowComposer.deleteCustomWorkflow(context, wf.id) }) {
                                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete workflow", tint = AetherError, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                        Text(wf.name, style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
                        if (wf.description.isNotBlank()) {
                            Text(wf.description, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        wf.steps.forEachIndexed { idx, step ->
                            Text(
                                "${idx + 1}. ${step.label}${if (step.requiresApproval) " (approval)" else ""}",
                                style = MaterialTheme.typography.labelSmall,
                                color = AetherTextMuted
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    val res = WorkflowComposer.runWorkflow(context, wf)
                                    statusBanner = "Ran ${res.workflowName}: ${res.completedSteps.size} done" +
                                        if (res.awaitingApprovalSteps.isNotEmpty()) ", ${res.awaitingApprovalSteps.size} awaiting approval." else "."
                                },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("rw_run_${wf.id}")
                            ) {
                                Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Run")
                            }
                            OutlinedButton(
                                onClick = {
                                    val mission = WorkflowComposer.toMission(wf)
                                    MissionStore.upsert(context, mission)
                                    MissionWorker.enqueueMissionWork(context, mission)
                                    statusBanner = "Queued \"${wf.name}\" in Mission Control."
                                },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) {
                                Icon(Icons.Outlined.RocketLaunch, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Queue Mission")
                            }
                        }
                    }
                }
            }

            2 -> LazyColumn(
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    AetherSurfaceCard {
                        Text("Plain-English Autonomy Rule", style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedTextField(
                            value = nlInput,
                            onValueChange = { nlInput = it },
                            label = { Text("Describe a rule") },
                            placeholder = { Text("When focus starts play brown noise") },
                            modifier = Modifier.fillMaxWidth().testTag("rw_nl_input")
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf(
                                "When focus starts play brown noise",
                                "If battery is low switch to exam mode",
                                "When blocked 3 times turn on firewall ask me first"
                            ).forEach { example ->
                                FilterChip(
                                    selected = nlInput == example,
                                    onClick = { nlInput = example },
                                    label = { Text(example, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                )
                            }
                        }
                        if (draft != null) {
                            Spacer(modifier = Modifier.height(10.dp))
                            ToolTag(text = "PARSED · ${draft.confidencePercent}% · ${draft.tier.label.uppercase()}", accent = AetherSuccess)
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(draft.name, style = MaterialTheme.typography.bodyMedium, color = AetherTextPrimary)
                            Spacer(modifier = Modifier.height(8.dp))
                            Button(
                                onClick = {
                                    NaturalLanguageAutonomyBuilder.commitDraft(context, draft)
                                    nlInput = ""
                                    statusBanner = "Added rule: ${draft.name}"
                                },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("rw_nl_commit_btn")
                            ) {
                                Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Add Rule")
                            }
                        } else if (nlInput.length >= 8) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                "Include a trigger (battery low, exam soon, focus starts/ends, blocked 3 times) and an action (exam mode, reading mode, brown noise, stop audio, firewall).",
                                style = MaterialTheme.typography.bodySmall,
                                color = AetherWarning
                            )
                        }
                    }
                }
                item {
                    Text(
                        "Active Autonomy Rules (${autonomyRules.size})",
                        style = MaterialTheme.typography.titleSmall,
                        color = AetherTextPrimary
                    )
                }
                items(autonomyRules, key = { it.id }) { rule ->
                    AetherSurfaceCard(contentPadding = 12.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(rule.name, style = MaterialTheme.typography.bodyMedium, color = AetherTextPrimary)
                                Text(
                                    "${rule.trigger.label} → ${rule.action.label} · ${rule.tier.label}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = AetherTextMuted
                                )
                            }
                            ToolTag(
                                text = if (rule.enabled) "ON" else "OFF",
                                accent = if (rule.enabled) AetherSuccess else AetherTextMuted
                            )
                        }
                    }
                }
            }
        }
    }

    if (showNewWorkflowDialog) {
        NewWorkflowDialog(
            onDismiss = { showNewWorkflowDialog = false },
            onSave = { wf ->
                WorkflowComposer.saveCustomWorkflow(context, wf)
                showNewWorkflowDialog = false
                statusBanner = "Saved custom workflow \"${wf.name}\"."
            }
        )
    }
}

@Composable
private fun NewWorkflowDialog(
    onDismiss: () -> Unit,
    onSave: (WorkflowTemplate) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var useExamProfile by remember { mutableStateOf(true) }
    var useFirewall by remember { mutableStateOf(true) }
    var useFocusTimer by remember { mutableStateOf(true) }
    var useBrownNoise by remember { mutableStateOf(false) }
    var createTaskText by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New Workflow") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Workflow name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("rw_wf_name_input")
                )
                WorkflowCheckRow("Switch to Exam Mode", useExamProfile) { useExamProfile = it }
                WorkflowCheckRow("Enable Study Firewall", useFirewall) { useFirewall = it }
                WorkflowCheckRow("Start 45m Focus Timer", useFocusTimer) { useFocusTimer = it }
                WorkflowCheckRow("Play Brown Noise", useBrownNoise) { useBrownNoise = it }
                OutlinedTextField(
                    value = createTaskText,
                    onValueChange = { createTaskText = it },
                    label = { Text("Optional task to create") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            val steps = buildList {
                if (useExamProfile) add(WorkflowStep(kind = WorkflowStepKind.BLOCKING_PROFILE, label = "Switch to Exam Mode", param = "EXAM"))
                if (useFirewall) add(WorkflowStep(kind = WorkflowStepKind.FIREWALL, label = "Enable Study Firewall", param = "ON"))
                if (useFocusTimer) add(WorkflowStep(kind = WorkflowStepKind.FOCUS_TIMER, label = "Start 45m focus", param = "45"))
                if (useBrownNoise) add(WorkflowStep(kind = WorkflowStepKind.AMBIENT_AUDIO, label = "Play Brown Noise", param = "BROWN_NOISE"))
                if (createTaskText.isNotBlank()) add(WorkflowStep(kind = WorkflowStepKind.CREATE_TASK, label = "Create task", param = createTaskText.trim()))
            }
            Button(
                enabled = name.isNotBlank() && steps.isNotEmpty(),
                onClick = {
                    onSave(
                        WorkflowTemplate(
                            name = name.trim(),
                            description = steps.joinToString(" → ") { it.label },
                            steps = steps
                        )
                    )
                },
                modifier = Modifier.heightIn(min = 48.dp).testTag("rw_wf_save_btn")
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    )
}

@Composable
private fun WorkflowCheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}
