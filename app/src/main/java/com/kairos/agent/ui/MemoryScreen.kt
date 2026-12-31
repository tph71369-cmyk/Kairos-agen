package com.kairos.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.QuestionMark
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.kairos.agent.memory.EpisodeEntity
import com.kairos.agent.memory.FactEntity
import com.kairos.agent.memory.MemoryCategories
import com.kairos.agent.memory.MemoryRecallTrace
import com.kairos.agent.memory.SkillEntity
import com.kairos.agent.memory.SuggestionEntity
import com.kairos.agent.ui.components.EmptyStatePanel
import com.kairos.agent.ui.components.HudCard
import com.kairos.agent.ui.components.SectionHeader
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.StateActingAmber
import com.kairos.agent.ui.theme.StateLimitedCoral
import com.kairos.agent.ui.theme.StateListeningGreen
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val MemoryTabs = listOf("Facts", "People", "Episodes", "Skills", "Suggestions")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryScreen(
    viewModel: MemoryViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val facts by viewModel.facts.collectAsStateWithLifecycle()
    val people by viewModel.people.collectAsStateWithLifecycle()
    val episodes by viewModel.episodes.collectAsStateWithLifecycle()
    val skills by viewModel.skills.collectAsStateWithLifecycle()
    val suggestions by viewModel.suggestions.collectAsStateWithLifecycle()
    val profileCard by viewModel.profileCard.collectAsStateWithLifecycle()
    val lastTrace by viewModel.lastRecallTrace.collectAsStateWithLifecycle()
    val statusBanner by viewModel.statusBanner.collectAsStateWithLifecycle()

    var selectedTab by remember { mutableIntStateOf(0) }
    var searchQuery by remember { mutableStateOf("") }
    var editingFact by remember { mutableStateOf<FactEntity?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var showWhySheet by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }
    var exportedJson by remember { mutableStateOf<String?>(null) }

    val q = searchQuery.trim().lowercase()
    val filteredFacts = remember(facts, q) {
        if (q.isEmpty()) facts else facts.filter {
            it.key.lowercase().contains(q) || it.value.lowercase().contains(q) || it.category.lowercase().contains(q)
        }
    }
    val filteredPeople = remember(people, q) {
        if (q.isEmpty()) people else people.filter {
            it.key.lowercase().contains(q) || it.value.lowercase().contains(q)
        }
    }
    val filteredEpisodes = remember(episodes, q) {
        if (q.isEmpty()) episodes else episodes.filter {
            it.userRequest.lowercase().contains(q) || it.summary.lowercase().contains(q) || it.toolsUsed.lowercase().contains(q)
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAddDialog = true },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.testTag("memory_add_fab")
            ) {
                Icon(Icons.Outlined.Add, contentDescription = "Add memory fact")
            }
        },
        modifier = modifier
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 820.dp)
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.nav_memory),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                OutlinedButton(
                    onClick = { showWhySheet = true },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("memory_why_button")
                ) {
                    Icon(Icons.Outlined.QuestionMark, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Why did you say that?")
                }
            }

            // Profile card summary
            profileCard?.let { card ->
                Spacer(modifier = Modifier.height(8.dp))
                HudCard(borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)) {
                    SectionHeader(title = "Profile Card", trailing = "Always included")
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = card.summaryText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            statusBanner?.let { banner ->
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(banner, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        IconButton(onClick = { viewModel.dismissBanner() }) {
                            Icon(Icons.Outlined.Close, contentDescription = "Dismiss", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Utility action bar: Consolidate, Export, Import, Clear all
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { viewModel.consolidateNow() },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Consolidate")
                }
                OutlinedButton(
                    onClick = {
                        scope.launch { exportedJson = viewModel.exportJson() }
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Outlined.Upload, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Export JSON")
                }
                OutlinedButton(
                    onClick = { showImportDialog = true },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Import")
                }
                TextButton(
                    onClick = { showClearConfirm = true },
                    colors = ButtonDefaults.textButtonColors(contentColor = StateLimitedCoral),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Outlined.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Clear all")
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                placeholder = { Text("Search facts, people, episodes…") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("memory_search_input")
            )

            Spacer(modifier = Modifier.height(6.dp))

            com.kairos.agent.ui.components.KairosUnderlineTabs(
                items = MemoryTabs.indices.toList(),
                selected = selectedTab,
                labelOf = { idx ->
                    val title = MemoryTabs[idx]
                    val count = when (idx) {
                        0 -> facts.size
                        1 -> people.size
                        2 -> episodes.size
                        3 -> skills.size
                        else -> suggestions.size
                    }
                    if (count > 0) "$title ($count)" else title
                },
                tagOf = { idx -> "memory_tab_${MemoryTabs[idx].lowercase()}" },
                onSelect = { selectedTab = it }
            )

            Spacer(modifier = Modifier.height(8.dp))

            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(bottom = 88.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when (selectedTab) {
                    0 -> {
                        if (filteredFacts.isEmpty()) {
                            item {
                                EmptyStatePanel(
                                    icon = Icons.Outlined.Memory,
                                    title = "No facts stored yet",
                                    body = "Say \"remember that Amma = mother\" or tap + to add one."
                                )
                            }
                        } else {
                            items(filteredFacts, key = { it.id }) { fact ->
                                FactCard(
                                    fact = fact,
                                    onPin = { viewModel.togglePin(fact) },
                                    onEdit = { editingFact = fact },
                                    onDelete = { viewModel.deleteFact(fact.id) }
                                )
                            }
                        }
                    }
                    1 -> {
                        if (filteredPeople.isEmpty()) {
                            item {
                                EmptyStatePanel(
                                    icon = Icons.Outlined.People,
                                    title = "No people saved",
                                    body = "Add contacts and aliases under the People category (e.g. Amma = mother)."
                                )
                            }
                        } else {
                            items(filteredPeople, key = { it.id }) { person ->
                                FactCard(
                                    fact = person,
                                    onPin = { viewModel.togglePin(person) },
                                    onEdit = { editingFact = person },
                                    onDelete = { viewModel.deleteFact(person.id) }
                                )
                            }
                        }
                    }
                    2 -> {
                        if (filteredEpisodes.isEmpty()) {
                            item {
                                EmptyStatePanel(
                                    icon = Icons.Outlined.History,
                                    title = "No episodes logged",
                                    body = "Every voice and text command logs an episode so Kairos remembers what worked."
                                )
                            }
                        } else {
                            items(filteredEpisodes, key = { it.id }) { ep ->
                                EpisodeCard(ep = ep, onDelete = { viewModel.deleteEpisode(ep.id) })
                            }
                        }
                    }
                    3 -> {
                        if (skills.isEmpty()) {
                            item {
                                EmptyStatePanel(
                                    icon = Icons.Outlined.Psychology,
                                    title = "No procedural skills yet",
                                    body = "Successful multi-step action sequences are stored as reusable Skills in Phase 5."
                                )
                            }
                        } else {
                            items(skills, key = { it.id }) { skill ->
                                SkillCard(skill = skill, onDelete = { viewModel.deleteSkill(skill.id) })
                            }
                        }
                    }
                    else -> {
                        if (suggestions.isEmpty()) {
                            item {
                                EmptyStatePanel(
                                    icon = Icons.Outlined.AutoAwesome,
                                    title = "Suggestions queue empty",
                                    body = "Uncertain or sensitive auto-extracted facts wait here for your approval."
                                )
                            }
                        } else {
                            items(suggestions, key = { it.id }) { s ->
                                SuggestionCard(
                                    suggestion = s,
                                    onApprove = { viewModel.approveSuggestion(s) },
                                    onDismiss = { viewModel.dismissSuggestion(s.id) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        FactEditorDialog(
            initial = null,
            onDismiss = { showAddDialog = false },
            onSave = { k, v, cat, pin ->
                viewModel.addFact(k, v, cat, pin)
                showAddDialog = false
            }
        )
    }

    editingFact?.let { fact ->
        FactEditorDialog(
            initial = fact,
            onDismiss = { editingFact = null },
            onSave = { k, v, cat, pin ->
                viewModel.updateFact(fact.copy(key = k, value = v, category = cat, pinned = pin))
                editingFact = null
            }
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("Clear all memory?") },
            text = { Text("This deletes all facts, people, episodes, skills, and suggestions from local storage.") },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.clearAll()
                        showClearConfirm = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = StateLimitedCoral)
                ) { Text("Clear all") }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("Cancel") }
            }
        )
    }

    exportedJson?.let { json ->
        AlertDialog(
            onDismissRequest = { exportedJson = null },
            title = { Text("Exported Memory JSON") },
            text = {
                OutlinedTextField(
                    value = json,
                    onValueChange = {},
                    readOnly = true,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Kairos Memory JSON", json))
                    Toast.makeText(context, "JSON copied to clipboard", Toast.LENGTH_SHORT).show()
                    exportedJson = null
                }) { Text("Copy JSON") }
            },
            dismissButton = {
                TextButton(onClick = { exportedJson = null }) { Text("Close") }
            }
        )
    }

    if (showImportDialog) {
        var draftJson by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            title = { Text("Import Memory JSON") },
            text = {
                OutlinedTextField(
                    value = draftJson,
                    onValueChange = { draftJson = it },
                    placeholder = { Text("Paste exported Kairos JSON here…") },
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = draftJson.isNotBlank(),
                    onClick = {
                        viewModel.importJson(draftJson)
                        showImportDialog = false
                    }
                ) { Text("Import") }
            },
            dismissButton = {
                TextButton(onClick = { showImportDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showWhySheet) {
        ModalBottomSheet(
            onDismissRequest = { showWhySheet = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            WhyRecallSheetContent(trace = lastTrace)
        }
    }
}

@Composable
private fun FactCard(
    fact: FactEntity,
    onPin: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    HudCard(
        borderColor = if (fact.pinned) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
        else MaterialTheme.colorScheme.outlineVariant
    ) {
        Row(verticalAlignment = Alignment.Top, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ToolTag(text = fact.category)
                    if (fact.pinned) ToolTag(text = "PINNED", accent = StateListeningGreen)
                    Text(
                        text = "uses:${fact.useCount}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = fact.key,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = fact.value,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row {
                IconButton(onClick = onPin) {
                    Icon(
                        imageVector = Icons.Outlined.PushPin,
                        contentDescription = if (fact.pinned) "Unpin" else "Pin",
                        tint = if (fact.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Outlined.Edit, contentDescription = "Edit fact")
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete fact", tint = StateLimitedCoral)
                }
            }
        }
    }
}

@Composable
private fun EpisodeCard(ep: EpisodeEntity, onDelete: () -> Unit) {
    val timeText = remember(ep.time) {
        SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(ep.time))
    }
    HudCard {
        Row(verticalAlignment = Alignment.Top, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ToolTag(text = ep.toolsUsed.ifBlank { "turn" })
                    ToolTag(
                        text = ep.outcome.uppercase(),
                        accent = if (ep.outcome == "ok") StateListeningGreen else StateActingAmber
                    )
                    Text(timeText, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(ep.userRequest, style = MaterialTheme.typography.titleSmall)
                if (ep.summary.isNotBlank()) {
                    Text(ep.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete episode")
            }
        }
    }
}

@Composable
private fun SkillCard(skill: SkillEntity, onDelete: () -> Unit) {
    HudCard {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ToolTag(text = skill.appPackage)
                    ToolTag(
                        text = "${(skill.successRate * 100).toInt()}% OK",
                        accent = if (skill.enabled) StateListeningGreen else StateLimitedCoral
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(skill.intentKey, style = MaterialTheme.typography.titleSmall)
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete skill")
            }
        }
    }
}

@Composable
private fun SuggestionCard(
    suggestion: SuggestionEntity,
    onApprove: () -> Unit,
    onDismiss: () -> Unit
) {
    HudCard(borderColor = StateActingAmber.copy(alpha = 0.35f)) {
        Row(verticalAlignment = Alignment.Top, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                ToolTag(text = suggestion.category, accent = StateActingAmber)
                Spacer(modifier = Modifier.height(6.dp))
                Text("${suggestion.key} = ${suggestion.value}", style = MaterialTheme.typography.titleSmall)
                Text(suggestion.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row {
                IconButton(onClick = onApprove) {
                    Icon(Icons.Outlined.Check, contentDescription = "Approve suggestion", tint = StateListeningGreen)
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Outlined.Close, contentDescription = "Dismiss suggestion", tint = StateLimitedCoral)
                }
            }
        }
    }
}

@Composable
private fun FactEditorDialog(
    initial: FactEntity?,
    onDismiss: () -> Unit,
    onSave: (key: String, value: String, category: String, pinned: Boolean) -> Unit
) {
    var key by remember { mutableStateOf(initial?.key.orEmpty()) }
    var value by remember { mutableStateOf(initial?.value.orEmpty()) }
    var category by remember { mutableStateOf(initial?.category ?: MemoryCategories.NOTES) }
    var pinned by remember { mutableStateOf(initial?.pinned ?: false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Add Memory Fact" else "Edit Memory Fact") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it },
                    label = { Text("Key (e.g. Amma, wake_time)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text("Value") },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MemoryCategories.ALL.forEach { cat ->
                        FilterChip(
                            selected = category == cat,
                            onClick = { category = cat },
                            label = { Text(cat) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Pinned")
                    Switch(checked = pinned, onCheckedChange = { pinned = it })
                }
            }
        },
        confirmButton = {
            Button(
                enabled = key.isNotBlank() && value.isNotBlank(),
                onClick = { onSave(key, value, category, pinned) }
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun WhyRecallSheetContent(trace: MemoryRecallTrace?) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Why did you say that?", style = MaterialTheme.typography.titleLarge)
        if (trace == null) {
            Text(
                "No memory lookup recorded yet. Ask \"what do you remember about ...\" or send a message.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Text(
                "Query: \"${trace.query}\" · Mode: ${trace.retrievalMode}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
            HudCard {
                SectionHeader(title = "Profile Card")
                Text(trace.profileCardUsed, style = MaterialTheme.typography.bodySmall)
            }
            if (trace.factsUsed.isNotEmpty()) {
                SectionHeader(title = "Facts Used (${trace.factsUsed.size})")
                trace.factsUsed.forEach { f ->
                    Text("• [${f.category}] ${f.key} = ${f.value}", style = MaterialTheme.typography.bodySmall)
                }
            }
            if (trace.episodesUsed.isNotEmpty()) {
                SectionHeader(title = "Episodes Used (${trace.episodesUsed.size})")
                trace.episodesUsed.forEach { e ->
                    Text("• ${e.userRequest} (${e.outcome})", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
    }
}
