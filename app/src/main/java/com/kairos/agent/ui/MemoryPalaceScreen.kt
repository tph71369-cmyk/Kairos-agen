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
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.PrimaryTabRow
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
import com.kairos.agent.intelligence.DecisionEntry
import com.kairos.agent.intelligence.DecisionJournalStore
import com.kairos.agent.intelligence.DecisionOutcomeMatch
import com.kairos.agent.intelligence.DecisionStatus
import com.kairos.agent.intelligence.ExplanationLength
import com.kairos.agent.intelligence.InterruptionFrequency
import com.kairos.agent.intelligence.KnowledgeGraphEngine
import com.kairos.agent.intelligence.KnowledgeGraphSnapshot
import com.kairos.agent.intelligence.LearnedPattern
import com.kairos.agent.intelligence.LearningEngineStore
import com.kairos.agent.intelligence.MemoryPalaceSearchEngine
import com.kairos.agent.intelligence.PalaceCounts
import com.kairos.agent.intelligence.PalaceSearchResult
import com.kairos.agent.intelligence.PalaceSource
import com.kairos.agent.intelligence.PersonalisationProfile
import com.kairos.agent.intelligence.ReminderTiming
import com.kairos.agent.intelligence.StudySuggestionStyle
import com.kairos.agent.intelligence.TaskBreakdownStyle
import com.kairos.agent.memory.MemoryRepository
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val PalaceTabs = listOf("Search", "Graph", "Learning", "Decisions")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MemoryPalaceScreen(
    memoryRepository: MemoryRepository?,
    assistantName: String,
    onBack: () -> Unit,
    onOpenMemoryManager: () -> Unit,
    initialTab: Int = 0,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val patterns by LearningEngineStore.patterns.collectAsStateWithLifecycle()
    val learningProfile by LearningEngineStore.profile.collectAsStateWithLifecycle()
    val decisions by DecisionJournalStore.entries.collectAsStateWithLifecycle()

    var selectedTab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, PalaceTabs.lastIndex)) }
    var searchQuery by remember { mutableStateOf("") }
    var activeSources by remember { mutableStateOf(PalaceSource.entries.toSet()) }
    var counts by remember { mutableStateOf(PalaceCounts()) }
    var results by remember { mutableStateOf<List<PalaceSearchResult>>(emptyList()) }
    var graphSnapshot by remember {
        mutableStateOf(
            KnowledgeGraphSnapshot(
                nodes = emptyList(),
                edges = emptyList(),
                clusters = emptyList(),
                isolatedNodeIds = emptyList(),
                topBridgeNodeIds = emptyList()
            )
        )
    }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    var showCorrectionDialog by remember { mutableStateOf(false) }
    var showObservationDialog by remember { mutableStateOf(false) }
    var showNewDecisionDialog by remember { mutableStateOf(false) }
    var showResetLearningDialog by remember { mutableStateOf(false) }
    var outcomeTarget by remember { mutableStateOf<DecisionEntry?>(null) }

    fun refreshSearch() {
        scope.launch {
            counts = MemoryPalaceSearchEngine.getCounts(context, memoryRepository)
            results = MemoryPalaceSearchEngine.search(
                context = context,
                memoryRepository = memoryRepository,
                query = searchQuery,
                sources = activeSources
            )
        }
    }

    fun refreshGraph() {
        scope.launch {
            graphSnapshot = KnowledgeGraphEngine.buildFromStores(context, memoryRepository)
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            LearningEngineStore.load(context)
            DecisionJournalStore.load(context)
        }
        refreshSearch()
        refreshGraph()
    }

    LaunchedEffect(searchQuery, activeSources, patterns, decisions) {
        results = MemoryPalaceSearchEngine.search(
            context = context,
            memoryRepository = memoryRepository,
            query = searchQuery,
            sources = activeSources
        )
        counts = MemoryPalaceSearchEngine.getCounts(context, memoryRepository)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(AetherBgPrimary)
            .widthIn(max = 860.dp)
            .padding(horizontal = 16.dp)
    ) {
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("palace_back_btn")
                ) {
                    Icon(
                        Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = "Back",
                        tint = AetherTextPrimary
                    )
                }
                Column {
                    Text(
                        text = "Memory Palace",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = AetherTextPrimary
                    )
                    Text(
                        text = "Unified recall for $assistantName",
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherTextSecondary
                    )
                }
            }
            OutlinedButton(
                onClick = onOpenMemoryManager,
                modifier = Modifier.heightIn(min = 48.dp).testTag("palace_open_facts_btn")
            ) {
                Icon(Icons.Outlined.Memory, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Facts")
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
                    TextButton(
                        onClick = { statusBanner = null },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text("OK") }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        AetherSurfaceCard(contentPadding = 14.dp) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PalaceMetric("Facts", counts.facts.toString())
                PalaceMetric("Wiki", counts.wikiPages.toString())
                PalaceMetric("Tasks", counts.tasks.toString())
                PalaceMetric("Learned", counts.patterns.toString())
                PalaceMetric("Decisions", counts.decisions.toString())
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        PrimaryTabRow(
            selectedTabIndex = selectedTab,
            containerColor = AetherBgPrimary,
            contentColor = AetherAccent
        ) {
            PalaceTabs.forEachIndexed { idx, title ->
                Tab(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("palace_tab_${title.lowercase()}"),
                    text = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        when (selectedTab) {
            0 -> PalaceSearchTab(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                activeSources = activeSources,
                onToggleSource = { src ->
                    activeSources = if (src in activeSources && activeSources.size > 1) {
                        activeSources - src
                    } else if (src in activeSources) {
                        activeSources
                    } else {
                        activeSources + src
                    }
                },
                onResetAllSources = { activeSources = PalaceSource.entries.toSet() },
                results = results
            )

            1 -> KnowledgeGraphTab(
                snapshot = graphSnapshot,
                onRefresh = { refreshGraph() }
            )

            2 -> PalaceLearningTab(
                profile = learningProfile,
                patterns = patterns.filter { !it.archived },
                onToggleLearningEnabled = { enabled ->
                    LearningEngineStore.setLearningEnabled(context, enabled)
                    statusBanner = if (enabled) "Personalisation enabled." else "Personalisation paused — hints omitted from prompts."
                },
                onUpdateProfile = { transform ->
                    LearningEngineStore.updateProfile(context, transform)
                },
                onRequestResetAll = { showResetLearningDialog = true },
                onAddObservation = { showObservationDialog = true },
                onLogCorrection = { showCorrectionDialog = true },
                onTogglePin = { LearningEngineStore.togglePin(context, it) },
                onArchive = { id ->
                    LearningEngineStore.setArchived(context, id, true)
                    statusBanner = "Pattern archived."
                },
                onDelete = { id ->
                    LearningEngineStore.deletePattern(context, id)
                    statusBanner = "Pattern removed."
                }
            )

            3 -> PalaceDecisionsTab(
                decisions = decisions,
                onAddDecision = { showNewDecisionDialog = true },
                onRecordOutcome = { outcomeTarget = it },
                onDelete = { id ->
                    DecisionJournalStore.deleteDecision(context, id)
                    statusBanner = "Decision deleted."
                }
            )
        }
    }

    if (showObservationDialog) {
        AddObservationDialog(
            onDismiss = { showObservationDialog = false },
            onSave = { cat, summary, detail ->
                LearningEngineStore.recordObservation(context, cat, summary, detail, source = "manual")
                showObservationDialog = false
                statusBanner = "Saved learned pattern."
            }
        )
    }

    if (showCorrectionDialog) {
        LogCorrectionDialog(
            onDismiss = { showCorrectionDialog = false },
            onSave = { topic, orig, pref ->
                LearningEngineStore.recordCorrection(context, topic, orig, pref)
                showCorrectionDialog = false
                statusBanner = "Correction saved and pinned."
            }
        )
    }

    if (showNewDecisionDialog) {
        NewDecisionDialog(
            onDismiss = { showNewDecisionDialog = false },
            onSave = { title, opts, chosen, expected, confidence, reviewDays ->
                val reviewAt = System.currentTimeMillis() + reviewDays * 24L * 60L * 60L * 1000L
                DecisionJournalStore.addDecision(
                    context = context,
                    title = title,
                    options = opts,
                    chosenOption = chosen,
                    expectedOutcome = expected,
                    confidencePercent = confidence,
                    reviewAtMs = reviewAt
                )
                showNewDecisionDialog = false
                statusBanner = "Decision logged for review in $reviewDays day(s)."
            }
        )
    }

    outcomeTarget?.let { target ->
        RecordOutcomeDialog(
            decision = target,
            onDismiss = { outcomeTarget = null },
            onSave = { actual ->
                DecisionJournalStore.recordOutcome(context, target.id, actual, DecisionStatus.RESOLVED)
                outcomeTarget = null
                statusBanner = "Outcome recorded."
            }
        )
    }

    if (showResetLearningDialog) {
        AlertDialog(
            onDismissRequest = { showResetLearningDialog = false },
            title = { Text("Reset Personalisation?") },
            text = { Text("This clears all learned patterns, corrections, and preference overrides back to defaults.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        LearningEngineStore.resetAll(context)
                        showResetLearningDialog = false
                        statusBanner = "Personalisation reset to defaults."
                    },
                    modifier = Modifier.testTag("palace_confirm_reset_learning_btn")
                ) {
                    Text("Reset All", color = AetherError)
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetLearningDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun PalaceMetric(label: String, value: String) {
    Column(horizontalAlignment = Alignment.Start) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = AetherTextPrimary
        )
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PalaceSearchTab(
    query: String,
    onQueryChange: (String) -> Unit,
    activeSources: Set<PalaceSource>,
    onToggleSource: (PalaceSource) -> Unit,
    onResetAllSources: () -> Unit,
    results: List<PalaceSearchResult>
) {
    Column(modifier = Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
            placeholder = { Text("Search facts, wiki, tasks, decisions, patterns…") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("palace_search_input")
        )
        Spacer(modifier = Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            FilterChip(
                selected = activeSources.size == PalaceSource.entries.size,
                onClick = onResetAllSources,
                label = { Text("All") },
                modifier = Modifier.heightIn(min = 48.dp).testTag("palace_filter_all")
            )
            PalaceSource.entries.forEach { src ->
                FilterChip(
                    selected = src in activeSources,
                    onClick = { onToggleSource(src) },
                    label = { Text(src.label) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("palace_filter_${src.name.lowercase()}")
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        if (results.isEmpty()) {
            AetherSurfaceCard {
                Text(
                    text = if (query.isBlank()) {
                        "No entries yet. Add facts, wiki notes, tasks, decisions, or learned patterns to see them here."
                    } else {
                        "No matches found for \"$query\" across the selected sources."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = AetherTextSecondary
                )
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(results, key = { it.id }) { item ->
                    val accent = when (item.source) {
                        PalaceSource.MEMORY_FACT -> AetherAccent
                        PalaceSource.EPISODE -> AetherTextSecondary
                        PalaceSource.WIKI -> AetherSuccess
                        PalaceSource.TASK -> AetherWarning
                        PalaceSource.DECISION -> AetherError
                        PalaceSource.LEARNING -> AetherSuccess
                    }
                    AetherSurfaceCard(contentPadding = 14.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ToolTag(text = item.source.label.uppercase(), accent = accent)
                            if (item.metaTag.isNotBlank()) {
                                Text(item.metaTag, style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(item.title, style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
                        if (item.snippet.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                item.snippet,
                                style = MaterialTheme.typography.bodySmall,
                                color = AetherTextSecondary,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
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
private fun PalaceLearningTab(
    profile: PersonalisationProfile,
    patterns: List<LearnedPattern>,
    onToggleLearningEnabled: (Boolean) -> Unit,
    onUpdateProfile: ((PersonalisationProfile) -> PersonalisationProfile) -> Unit,
    onRequestResetAll: () -> Unit,
    onAddObservation: () -> Unit,
    onLogCorrection: () -> Unit,
    onTogglePin: (String) -> Unit,
    onArchive: (String) -> Unit,
    onDelete: (String) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "learning_profile_card") {
            AetherSurfaceCard(highlighted = profile.learningEnabled, contentPadding = 14.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Personalisation Profile", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = AetherTextPrimary)
                        Text(
                            text = if (profile.learningEnabled) "Applied to assistant prompts." else "Disabled — assistant uses neutral defaults.",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (profile.learningEnabled) AetherSuccess else AetherWarning
                        )
                    }
                    Switch(
                        checked = profile.learningEnabled,
                        onCheckedChange = onToggleLearningEnabled,
                        modifier = Modifier.testTag("palace_learning_enabled_switch")
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text("Explanation Length", style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ExplanationLength.entries.forEach { opt ->
                        FilterChip(
                            selected = profile.explanationLength == opt,
                            onClick = { onUpdateProfile { p -> p.copy(explanationLength = opt) } },
                            label = { Text(opt.label) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text("Task Breakdown", style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TaskBreakdownStyle.entries.forEach { opt ->
                        FilterChip(
                            selected = profile.taskBreakdownStyle == opt,
                            onClick = { onUpdateProfile { p -> p.copy(taskBreakdownStyle = opt) } },
                            label = { Text(opt.label) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text("Reminders & Check-ins", style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ReminderTiming.entries.forEach { opt ->
                        FilterChip(
                            selected = profile.reminderTiming == opt,
                            onClick = { onUpdateProfile { p -> p.copy(reminderTiming = opt) } },
                            label = { Text(opt.label) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    InterruptionFrequency.entries.forEach { opt ->
                        FilterChip(
                            selected = profile.interruptionFrequency == opt,
                            onClick = { onUpdateProfile { p -> p.copy(interruptionFrequency = opt) } },
                            label = { Text("Nudges: ${opt.label}") },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text("Study Suggestions", style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    StudySuggestionStyle.entries.forEach { opt ->
                        FilterChip(
                            selected = profile.studySuggestionStyle == opt,
                            onClick = { onUpdateProfile { p -> p.copy(studySuggestionStyle = opt) } },
                            label = { Text(opt.label) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(
                    onClick = onRequestResetAll,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("palace_reset_learning_btn")
                ) {
                    Text("Reset All Learned Data", color = AetherError)
                }
            }
        }

        item(key = "learning_actions") {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onLogCorrection,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("palace_log_correction_btn")
                ) {
                    Icon(Icons.Outlined.EditNote, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Log Correction")
                }
                OutlinedButton(
                    onClick = onAddObservation,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("palace_add_observation_btn")
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Add Pattern")
                }
            }
        }

        if (patterns.isEmpty()) {
            item(key = "learning_empty") {
                AetherSurfaceCard {
                    Text(
                        "Record study habits, preferences, or corrections so Kairos remembers how you like to work.",
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherTextSecondary
                    )
                }
            }
        } else {
            items(patterns, key = { it.id }) { p ->
                val pct = (p.confidence * 100f).toInt()
                AetherSurfaceCard(highlighted = p.pinned, contentPadding = 14.dp) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ToolTag(
                            text = "${p.category.label.uppercase()} · $pct%",
                            accent = if (p.pinned) AetherAccent else AetherSuccess
                        )
                        Row {
                            IconButton(onClick = { onTogglePin(p.id) }) {
                                Icon(
                                    Icons.Outlined.PushPin,
                                    contentDescription = if (p.pinned) "Unpin pattern" else "Pin pattern",
                                    tint = if (p.pinned) AetherAccent else AetherTextMuted,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            IconButton(onClick = { onArchive(p.id) }) {
                                Icon(Icons.Outlined.Archive, contentDescription = "Archive pattern", tint = AetherTextMuted, modifier = Modifier.size(18.dp))
                            }
                            IconButton(onClick = { onDelete(p.id) }) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete pattern", tint = AetherError, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                    Text(p.summary, style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
                    if (p.detail.isNotBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(p.detail, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "${p.evidenceCount} observation(s) · ${p.source}",
                        style = MaterialTheme.typography.labelSmall,
                        color = AetherTextMuted
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PalaceDecisionsTab(
    decisions: List<DecisionEntry>,
    onAddDecision: () -> Unit,
    onRecordOutcome: (DecisionEntry) -> Unit,
    onDelete: (String) -> Unit
) {
    var query by remember { mutableStateOf("") }
    var statusFilter by remember { mutableStateOf<DecisionStatus?>(null) }

    val insights = remember(decisions) { DecisionJournalStore.computeInsights(decisions) }
    val retro = remember(decisions) { DecisionJournalStore.computeRetrospective(decisions) }
    val filtered = remember(decisions, query, statusFilter) {
        DecisionJournalStore.search(decisions, query, statusFilter)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "decisions_metrics") {
            AetherSurfaceCard(contentPadding = 14.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        PalaceMetric("Open", insights.openCount.toString())
                        PalaceMetric("Due", insights.dueForReviewCount.toString())
                        PalaceMetric("Avg Conf", "${insights.avgConfidencePercent}%")
                    }
                    Button(
                        onClick = onAddDecision,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("palace_new_decision_btn")
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Log Decision")
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(retro.calibrationNote, style = MaterialTheme.typography.labelSmall, color = AetherTextSecondary)
                if (retro.resolvedCount > 0) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "Matched: ${retro.matchedCount} · Partial: ${retro.partialCount} · Diverged: ${retro.divergedCount}",
                        style = MaterialTheme.typography.labelSmall,
                        color = AetherAccent
                    )
                }
            }
        }

        item(key = "decisions_search") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                    placeholder = { Text("Search decisions, outcomes, tags…") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("palace_decision_search_input")
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilterChip(
                        selected = statusFilter == null,
                        onClick = { statusFilter = null },
                        label = { Text("All") },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                    DecisionStatus.entries.forEach { st ->
                        FilterChip(
                            selected = statusFilter == st,
                            onClick = { statusFilter = st },
                            label = { Text(st.label) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
            }
        }

        if (filtered.isEmpty()) {
            item(key = "decisions_empty") {
                AetherSurfaceCard {
                    Text(
                        if (decisions.isEmpty()) {
                            "Log key study or life decisions with your expected outcome and review them later to improve judgment."
                        } else {
                            "No decisions match your current search or filter."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherTextSecondary
                    )
                }
            }
        } else {
            items(filtered, key = { it.id }) { dec ->
                val statusColor = when (dec.status) {
                    DecisionStatus.OPEN -> AetherWarning
                    DecisionStatus.REVIEWED -> AetherAccent
                    DecisionStatus.RESOLVED -> AetherSuccess
                }
                val match = remember(dec) {
                    if (dec.status != DecisionStatus.OPEN) DecisionJournalStore.compareExpectedVsActual(dec) else null
                }
                AetherSurfaceCard(contentPadding = 14.dp) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ToolTag(text = "${dec.status.label.uppercase()} · ${dec.confidencePercent}%", accent = statusColor)
                        IconButton(onClick = { onDelete(dec.id) }) {
                            Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete decision", tint = AetherError, modifier = Modifier.size(18.dp))
                        }
                    }
                    Text(dec.title, style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
                    if (dec.chosenOption.isNotBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text("Chosen: ${dec.chosenOption}", style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                    }
                    if (dec.expectedOutcome.isNotBlank()) {
                        Text("Expected: ${dec.expectedOutcome}", style = MaterialTheme.typography.bodySmall, color = AetherTextMuted)
                    }
                    if (dec.actualOutcome.isNotBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text("Actual: ${dec.actualOutcome}", style = MaterialTheme.typography.bodySmall, color = AetherSuccess)
                    }
                    match?.takeIf { it != DecisionOutcomeMatch.UNCOMPARED }?.let { m ->
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            "Retrospective: ${m.label}",
                            style = MaterialTheme.typography.labelSmall,
                            color = when (m) {
                                DecisionOutcomeMatch.MATCHED -> AetherSuccess
                                DecisionOutcomeMatch.PARTIAL -> AetherWarning
                                else -> AetherError
                            }
                        )
                    }
                    if (dec.status == DecisionStatus.OPEN) {
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedButton(
                            onClick = { onRecordOutcome(dec) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Icon(Icons.Outlined.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Record Outcome")
                        }
                    }
                }
            }
        }
    }
}
