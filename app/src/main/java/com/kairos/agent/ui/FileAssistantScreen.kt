package com.kairos.agent.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.AddTask
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.School
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.Button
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.files.DocumentSummary
import com.kairos.agent.files.FileAssistantEngine
import com.kairos.agent.files.FileCategory
import com.kairos.agent.files.InspectedFile
import com.kairos.agent.files.RecentFileEntry
import com.kairos.agent.files.VisualAnalysisRecord
import com.kairos.agent.files.VisualQaEngine
import com.kairos.agent.files.VisualQaResult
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

private val FileAssistantTabs = listOf("Files (SAF)", "Visual Q&A")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FileAssistantScreen(
    settings: KairosSettings,
    assistantName: String,
    onBack: () -> Unit,
    onOpenAgentView: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedTab by remember { mutableIntStateOf(0) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    // SAF File state
    var recentFiles by remember { mutableStateOf<List<RecentFileEntry>>(emptyList()) }
    var activeFile by remember { mutableStateOf<InspectedFile?>(null) }
    var activeSummary by remember { mutableStateOf<DocumentSummary?>(null) }
    var fileQuery by remember { mutableStateOf("") }

    // Visual Q&A state
    val visualHistory by VisualQaEngine.history.collectAsStateWithLifecycle()
    var selectedImageBytes by remember { mutableStateOf<ByteArray?>(null) }
    var selectedImageBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var selectedImageInfo by remember { mutableStateOf("") }
    var visionQuestion by remember { mutableStateOf("") }
    var visionBusy by remember { mutableStateOf(false) }
    var visionResult by remember { mutableStateOf<VisualQaResult?>(null) }
    var lastSavedRecord by remember { mutableStateOf<VisualAnalysisRecord?>(null) }
    var mistakeSubject by remember { mutableStateOf("Mathematics") }

    fun openDocumentUri(uri: Uri) {
        scope.launch {
            val inspected = withContext(Dispatchers.IO) {
                FileAssistantEngine.inspectDocument(context, uri)
            }
            activeFile = inspected
            activeSummary = if (inspected.textPreview.isNotBlank()) {
                FileAssistantEngine.summarizeTextLocally(inspected.displayName, inspected.textPreview)
            } else null
            fileQuery = ""
            recentFiles = FileAssistantEngine.loadRecentFiles(context)
            statusBanner = "Opened ${inspected.displayName} via SAF."
        }
    }

    val openDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) openDocumentUri(uri)
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val bytes = withContext(Dispatchers.IO) {
                    VisualQaEngine.decodeAndDownscaleJpeg(context, uri)
                }
                if (bytes != null) {
                    selectedImageBytes = bytes
                    selectedImageBitmap = withContext(Dispatchers.IO) {
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }
                    selectedImageInfo = VisualQaEngine.buildLocalImageInfo(bytes)
                    visionResult = null
                    selectedTab = 1
                } else {
                    statusBanner = "Could not decode the selected image."
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            recentFiles = FileAssistantEngine.loadRecentFiles(context)
            VisualQaEngine.loadHistory(context)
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
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.testTag("files_back_btn")) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = AetherTextPrimary)
            }
            Column {
                Text(
                    text = "Files & Visual Q&A",
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = AetherTextPrimary
                )
                Text(
                    text = "Zero broad storage permissions · SAF & Photo Picker",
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
            FileAssistantTabs.forEachIndexed { idx, label ->
                Tab(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("files_tab_$idx"),
                    text = { Text(label) }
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Open Document via SAF", style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
                                Text(
                                    "Inspect text, code, JSON, CSV, or PDFs using Android's system document picker.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AetherTextSecondary
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Button(
                                onClick = { openDocLauncher.launch(arrayOf("*/*")) },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("files_pick_doc_btn")
                            ) {
                                Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Pick File")
                            }
                        }
                    }
                }

                activeFile?.let { file ->
                    item {
                        ActiveFileCard(
                            file = file,
                            summary = activeSummary,
                            query = fileQuery,
                            onQueryChange = { fileQuery = it },
                            onSaveToWiki = {
                                val sum = activeSummary ?: return@ActiveFileCard
                                val slug = FileAssistantEngine.saveSummaryToWiki(context, file.displayName, sum)
                                statusBanner = "Saved summary to Wiki ($slug) — searchable in Memory Palace."
                            },
                            onExtractTasks = {
                                val sum = activeSummary ?: return@ActiveFileCard
                                val count = FileAssistantEngine.createTasksFromActionItems(context, file.displayName, sum)
                                statusBanner = "Created $count task(s) from action items."
                            },
                            onInspectPdfPage = {
                                scope.launch {
                                    val bmp = withContext(Dispatchers.IO) {
                                        FileAssistantEngine.renderPdfPagePreview(context, Uri.parse(file.uriString), 0)
                                    }
                                    if (bmp != null) {
                                        val bytes = withContext(Dispatchers.IO) {
                                            VisualQaEngine.encodeBitmapToJpeg(bmp)
                                        }
                                        selectedImageBitmap = bmp
                                        selectedImageBytes = bytes
                                        selectedImageInfo = "PDF p.1 · ${VisualQaEngine.buildLocalImageInfo(bytes)}"
                                        visionResult = null
                                        selectedTab = 1
                                    } else {
                                        statusBanner = "Unable to render PDF page preview."
                                    }
                                }
                            }
                        )
                    }
                }

                if (recentFiles.isNotEmpty()) {
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Recent SAF Files", style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
                            TextButton(
                                onClick = {
                                    FileAssistantEngine.clearRecentFiles(context)
                                    recentFiles = emptyList()
                                },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) { Text("Clear") }
                        }
                    }
                    items(recentFiles, key = { it.uriString }) { entry ->
                        AetherSurfaceCard(
                            contentPadding = 12.dp,
                            onClick = { openDocumentUri(Uri.parse(entry.uriString)) }
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(Icons.Outlined.Description, contentDescription = null, tint = AetherAccent, modifier = Modifier.size(18.dp))
                                    Column {
                                        Text(entry.displayName, style = MaterialTheme.typography.bodyMedium, color = AetherTextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text("${(entry.sizeBytes / 1024).coerceAtLeast(1)} KB", style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                                    }
                                }
                                ToolTag(text = entry.category.label.uppercase(), accent = AetherAccent)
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
                    AetherSurfaceCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Visual Q&A", style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
                                Text(
                                    if (settings.localOnlyMode) {
                                        "Local-only mode is ON — cloud vision requests are blocked."
                                    } else {
                                        "Uses your configured Gemini or Groq Vision key via Android Photo Picker."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (settings.localOnlyMode) AetherWarning else AetherTextSecondary
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Button(
                                onClick = {
                                    photoPickerLauncher.launch(
                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                    )
                                },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("vision_pick_photo_btn")
                            ) {
                                Icon(Icons.Outlined.Image, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Pick Photo")
                            }
                        }
                    }
                }

                selectedImageBitmap?.let { bmp ->
                    item {
                        AetherSurfaceCard(contentPadding = 12.dp) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "Selected image for visual analysis",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 260.dp)
                                    .clip(RoundedCornerShape(12.dp))
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            ToolTag(text = selectedImageInfo.ifBlank { "IMAGE READY" }, accent = AetherSuccess)
                        }
                    }
                }

                item {
                    AetherSurfaceCard {
                        OutlinedTextField(
                            value = visionQuestion,
                            onValueChange = { visionQuestion = it },
                            label = { Text("Ask $assistantName about this image") },
                            placeholder = { Text("Explain the diagram, check my derivation, or summarize…") },
                            modifier = Modifier.fillMaxWidth().testTag("vision_question_input")
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf("Summarize this", "Explain step by step", "Extract formulas", "Check my work", "Identify UI error").forEach { prompt ->
                                FilterChip(
                                    selected = visionQuestion == prompt,
                                    onClick = { visionQuestion = prompt },
                                    label = { Text(prompt) },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            enabled = selectedImageBytes != null && !visionBusy,
                            onClick = {
                                val bytes = selectedImageBytes ?: return@Button
                                visionBusy = true
                                visionResult = null
                                lastSavedRecord = null
                                scope.launch {
                                    val outcome = VisualQaEngine.analyzeImage(
                                        jpegBytes = bytes,
                                        question = visionQuestion,
                                        settings = settings
                                    )
                                    visionResult = outcome
                                    if (outcome is VisualQaResult.Answer) {
                                        val rec = VisualQaEngine.recordAnalysis(
                                            context = context,
                                            question = visionQuestion,
                                            answer = outcome,
                                            imageMeta = selectedImageInfo
                                        )
                                        lastSavedRecord = rec
                                        mistakeSubject = rec.subject
                                    }
                                    visionBusy = false
                                }
                            },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("vision_analyze_btn")
                        ) {
                            if (visionBusy) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Analyzing…")
                            } else {
                                Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Ask $assistantName")
                            }
                        }
                    }
                }

                visionResult?.let { res ->
                    item {
                        AetherSurfaceCard(highlighted = res is VisualQaResult.Answer) {
                            when (res) {
                                is VisualQaResult.Answer -> {
                                    ToolTag(text = "${res.providerName.uppercase()} · ${res.modelUsed}", accent = AetherSuccess)
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(res.text, style = MaterialTheme.typography.bodyMedium, color = AetherTextPrimary)
                                    Spacer(modifier = Modifier.height(10.dp))
                                    Text("Save destination subject", style = MaterialTheme.typography.labelMedium, color = AetherTextSecondary)
                                    Spacer(modifier = Modifier.height(4.dp))
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        VisualQaEngine.SUBJECT_OPTIONS.forEach { subj ->
                                            FilterChip(
                                                selected = mistakeSubject == subj,
                                                onClick = { mistakeSubject = subj },
                                                label = { Text(subj) },
                                                modifier = Modifier.heightIn(min = 48.dp)
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(8.dp))
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = {
                                                val card = VisualQaEngine.saveQuestionToMistakes(
                                                    context = context,
                                                    topic = mistakeSubject,
                                                    question = visionQuestion.ifBlank { "Visual study question" },
                                                    explanation = res.text,
                                                    recordId = lastSavedRecord?.id
                                                )
                                                statusBanner = if (card != null) {
                                                    "Saved to $mistakeSubject mistakes & created a review flashcard."
                                                } else {
                                                    "Could not save mistake."
                                                }
                                            },
                                            modifier = Modifier.heightIn(min = 48.dp).testTag("vision_save_mistake_btn")
                                        ) {
                                            Icon(Icons.Outlined.School, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text("Save to Mistakes")
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                val rec = lastSavedRecord ?: VisualAnalysisRecord(
                                                    question = visionQuestion.ifBlank { "Visual query" },
                                                    answer = res.text,
                                                    providerName = res.providerName,
                                                    modelUsed = res.modelUsed,
                                                    imageMeta = selectedImageInfo,
                                                    subject = mistakeSubject
                                                )
                                                val slug = VisualQaEngine.saveAnalysisToWiki(context, rec)
                                                statusBanner = "Saved visual note to Wiki ($slug) — linked in Memory Palace Graph."
                                            },
                                            modifier = Modifier.heightIn(min = 48.dp).testTag("vision_save_wiki_btn")
                                        ) {
                                            Icon(Icons.Outlined.Book, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text("Save to Wiki")
                                        }
                                    }
                                }
                                is VisualQaResult.NeedsConfiguration -> {
                                    ToolTag(text = "SETUP NEEDED", accent = AetherWarning)
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(res.message, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                                }
                                is VisualQaResult.Failed -> {
                                    ToolTag(text = "ERROR", accent = AetherError)
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(res.message, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                                }
                            }
                        }
                    }
                }

                item {
                    AetherSurfaceCard(contentPadding = 12.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Explicit Screen Observation", style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
                                Text(
                                    "Kairos never secretly captures screens. Open Agent View only when you want live observation.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AetherTextMuted
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = onOpenAgentView,
                                modifier = Modifier.heightIn(min = 48.dp).testTag("vision_open_agent_view_btn")
                            ) {
                                Text("Agent View")
                            }
                        }
                    }
                }

                if (visualHistory.isNotEmpty()) {
                    item {
                        Text(
                            "Recent Visual Analyses (${visualHistory.size})",
                            style = MaterialTheme.typography.titleSmall,
                            color = AetherTextSecondary,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    items(visualHistory, key = { it.id }) { rec ->
                        AetherSurfaceCard(contentPadding = 12.dp) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
                                    ToolTag(text = rec.subject.uppercase(), accent = AetherAccent)
                                    if (rec.savedToMistakes) {
                                        ToolTag(text = "IN MISTAKES", accent = AetherSuccess)
                                    }
                                }
                                IconButton(onClick = { VisualQaEngine.deleteHistoryItem(context, rec.id) }) {
                                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete visual note", tint = AetherError, modifier = Modifier.size(18.dp))
                                }
                            }
                            Text(rec.question, style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(rec.answer, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            Spacer(modifier = Modifier.height(4.dp))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = {
                                        val slug = VisualQaEngine.saveAnalysisToWiki(context, rec)
                                        statusBanner = "Saved visual note to Wiki ($slug)."
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) {
                                    Text("Save to Wiki")
                                }
                                if (!rec.savedToMistakes) {
                                    TextButton(
                                        onClick = {
                                            VisualQaEngine.saveQuestionToMistakes(context, rec.subject, rec.question, rec.answer, rec.id)
                                            statusBanner = "Added to ${rec.subject} mistakes & flashcards."
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    ) {
                                        Text("Save Mistake")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActiveFileCard(
    file: InspectedFile,
    summary: DocumentSummary?,
    query: String,
    onQueryChange: (String) -> Unit,
    onSaveToWiki: () -> Unit,
    onExtractTasks: () -> Unit,
    onInspectPdfPage: () -> Unit
) {
    val hits = remember(file.textPreview, query) {
        FileAssistantEngine.searchWithinText(file.textPreview, query)
    }
    AetherSurfaceCard(highlighted = true) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(file.displayName, style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            ToolTag(text = file.category.label.uppercase(), accent = AetherAccent)
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            buildString {
                append("${(file.sizeBytes / 1024).coerceAtLeast(1)} KB")
                if (file.pdfPageCount > 0) append(" · ${file.pdfPageCount} page(s)")
                if (file.wordCount > 0) append(" · ${file.wordCount} words")
                if (file.lineCount > 0) append(" · ${file.lineCount} lines")
            },
            style = MaterialTheme.typography.labelSmall,
            color = AetherTextMuted
        )

        if (file.category == FileCategory.PDF) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                "PDF pages are inspected via Android's built-in PdfRenderer. Open page 1 visually to run Q&A on diagrams or scanned text.",
                style = MaterialTheme.typography.bodySmall,
                color = AetherTextSecondary
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = onInspectPdfPage,
                modifier = Modifier.heightIn(min = 48.dp).testTag("files_pdf_visual_btn")
            ) {
                Icon(Icons.Outlined.Visibility, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Inspect Page 1 Visually")
            }
        }

        if (file.textPreview.isNotBlank()) {
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                placeholder = { Text("Search inside file…") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("files_search_input")
            )
            if (query.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    if (hits.isEmpty()) "No matching lines found." else "${hits.size} match(es):",
                    style = MaterialTheme.typography.labelSmall,
                    color = AetherTextMuted
                )
                hits.take(5).forEach { hit ->
                    Text(
                        "L${hit.lineNumber}: ${hit.snippet}",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = AetherTextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            summary?.let { s ->
                Spacer(modifier = Modifier.height(10.dp))
                Text("Offline Summary", style = MaterialTheme.typography.labelLarge, color = AetherAccent)
                Text(s.headline, style = MaterialTheme.typography.bodyMedium, color = AetherTextPrimary)
                s.keyPoints.take(3).forEach { pt ->
                    Text("• $pt", style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                }
                if (s.actionItems.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("${s.actionItems.size} action item(s) detected", style = MaterialTheme.typography.labelSmall, color = AetherSuccess)
                }
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onSaveToWiki,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("files_save_wiki_btn")
                    ) {
                        Icon(Icons.Outlined.Book, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Save to Wiki")
                    }
                    if (s.actionItems.isNotEmpty()) {
                        OutlinedButton(
                            onClick = onExtractTasks,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("files_create_tasks_btn")
                        ) {
                            Icon(Icons.Outlined.AddTask, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Create Tasks")
                        }
                    }
                }
            }
        }
    }
}
