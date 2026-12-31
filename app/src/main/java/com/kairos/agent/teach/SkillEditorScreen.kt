package com.kairos.agent.teach

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.kairos.agent.device.DeviceIntents
import com.kairos.agent.ui.components.HudCard
import com.kairos.agent.ui.theme.StateActingAmber
import com.kairos.agent.ui.theme.StateListeningGreen
import java.io.File
import java.util.Locale

/**
 * Phase 6c Skill Editor:
 * - Shows a **"What changes each time?"** variable picker immediately after stopping Teach Mode
 *   (pre-selecting the best single candidate; max 3 variables; "Nothing changes" button).
 * - Caps variables at 3, allows **renaming** variables (updating steps & triggers),
 *   editing a trigger **verb**, editing/adding EN/Manglish/ML triggers, reordering/deleting steps,
 *   trimming when `>25 steps` or `>3 variables`, running `"Test run with example"`, and saving.
 */
@Composable
fun SkillEditorScreen(
    initialDraft: TeachSkillPayload,
    variableCandidates: List<TypedFieldCandidate> = emptyList(),
    showInitialVariablePicker: Boolean = false,
    onDismissVariablePicker: () -> Unit = {},
    onSave: (TeachSkillPayload) -> Unit,
    onTestRun: (TeachSkillPayload, Map<String, String>) -> Unit,
    onBack: () -> Unit,
    onReRecord: () -> Unit = {},
    lastRunReport: SkillRunReport? = null,
    onRunFromStep: (TeachSkillPayload, Map<String, String>, Int) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    BackHandler(onBack = onBack)

    var showPicker by remember(initialDraft, showInitialVariablePicker) {
        mutableStateOf(showInitialVariablePicker && variableCandidates.isNotEmpty())
    }
    val selectedCandidateIndices = remember(initialDraft, variableCandidates) {
        val preselected = buildSet {
            variableCandidates.filter { it.markedDuringRecording }
                .take(SlotDetector.MAX_SLOTS)
                .forEach { add(it.stepIndex) }
            if (isEmpty()) {
                SlotDetector.autoSuggestCandidateIndex(variableCandidates)?.let(::add)
            }
        }
        mutableStateListOf<Int>().apply { addAll(preselected) }
    }

    var skillName by remember(initialDraft) { mutableStateOf(initialDraft.skillName) }
    var triggerVerb by remember(initialDraft) {
        mutableStateOf(initialDraft.triggerVerb.ifBlank { SlotDetector.defaultVerbFromSkillName(initialDraft.skillName) })
    }
    var triggersText by remember(initialDraft) {
        mutableStateOf(initialDraft.triggers.joinToString("\n"))
    }
    val steps = remember(initialDraft) {
        mutableStateListOf<TeachStep>().apply { addAll(initialDraft.steps) }
    }
    val slots = remember(initialDraft) {
        mutableStateListOf<TeachSlot>().apply { addAll(initialDraft.slots) }
    }
    var statusNote by remember { mutableStateOf("") }
    val quality = remember(steps.size, slots.size) {
        StepNormalizer.evaluateQuality(steps.toList(), slots.toList())
    }
    val nameValid = skillName.trim().isNotEmpty()

    fun regenerateTriggers() {
        val appLabel = initialDraft.primaryPackage.substringAfterLast(".").replaceFirstChar { it.uppercase() }
        val gen = SlotDetector.buildSuggestedTriggers(
            skillName = skillName.trim(),
            slots = slots.toList(),
            appLabel = appLabel,
            triggerVerb = triggerVerb.trim()
        )
        if (gen.isNotEmpty()) {
            triggersText = gen.joinToString("\n")
            statusNote = "Generated ${gen.size} trigger phrase(s)."
        }
    }

    fun applyPickerSelection(indices: Set<Int>) {
        val result = SlotDetector.applySelectedVariables(
            skillName = skillName.trim(),
            triggerVerb = triggerVerb.trim(),
            steps = steps.toList(),
            selectedStepIndices = indices
        )
        steps.clear()
        steps.addAll(result.steps)
        slots.clear()
        slots.addAll(result.slots)
        if (result.suggestedTriggers.isNotEmpty()) {
            triggersText = result.suggestedTriggers.joinToString("\n")
        }
        showPicker = false
        onDismissVariablePicker()
        statusNote = if (result.slots.isEmpty()) {
            "All values kept fixed (0 variables)."
        } else {
            "Selected ${result.slots.size} variable(s): ${result.slots.joinToString { "{${it.name}}" }}"
        }
    }

    fun renameSlot(oldName: String, rawNewName: String) {
        val cleanNew = rawNewName.trim().lowercase(Locale.US)
            .replace(Regex("""[^a-z0-9_]"""), "_")
            .trim('_')
        if (cleanNew.isEmpty() || cleanNew == oldName) return
        if (slots.any { it.name == cleanNew }) {
            statusNote = "Variable {$cleanNew} already exists."
            return
        }
        val slotIdx = slots.indexOfFirst { it.name == oldName }
        if (slotIdx < 0) return
        val oldSlot = slots[slotIdx]
        slots[slotIdx] = oldSlot.copy(
            name = cleanNew,
            label = cleanNew.replace("_", " ").replaceFirstChar { it.uppercase() }
        )
        steps.forEachIndexed { idx, st ->
            if (st.slotName == oldName) {
                steps[idx] = st.copy(
                    slotName = cleanNew,
                    value = if (st.type == TeachStepType.TYPE) "{$cleanNew}" else st.value,
                    selector = if (st.type != TeachStepType.TYPE) {
                        st.selector.copy(text = st.selector.text.replace("{$oldName}", "{$cleanNew}"))
                    } else st.selector
                )
            }
        }
        triggersText = triggersText.replace("{$oldName}", "{$cleanNew}", ignoreCase = true)
        statusNote = "Renamed {$oldName} → {$cleanNew}."
    }

    fun buildPayload(): TeachSkillPayload {
        val cleanName = skillName.trim()
        val cleanVerb = triggerVerb.trim().ifBlank { SlotDetector.defaultVerbFromSkillName(cleanName) }
        val parsedTriggers = triggersText.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        if (cleanName.isNotEmpty() && parsedTriggers.none { it.equals(cleanName, ignoreCase = true) }) {
            parsedTriggers.add(0, cleanName.lowercase(Locale.US))
        }
        val sanitizedSteps = steps.map { st ->
            if (!st.slotName.isNullOrBlank() && st.type == TeachStepType.TYPE) {
                st.copy(value = "{${st.slotName}}")
            } else {
                st
            }
        }
        val (_, cappedSlots) = StepNormalizer.trimToMaxSlots(sanitizedSteps, slots.toList())
        return TeachSkillPayload(
            skillName = cleanName,
            triggers = parsedTriggers.distinct(),
            slots = cappedSlots,
            steps = sanitizedSteps,
            primaryPackage = initialDraft.primaryPackage,
            lastRunAt = initialDraft.lastRunAt,
            lastOutcome = initialDraft.lastOutcome,
            triggerVerb = cleanVerb
        )
    }

    fun toggleVariable(index: Int) {
        val step = steps.getOrNull(index) ?: return
        if (step.isPassword) return
        if (!step.slotName.isNullOrBlank()) {
            val restored = step.exampleValue.ifBlank { step.value }
            steps[index] = step.copy(
                slotName = null,
                markedAsVariable = false,
                value = if (step.type == TeachStepType.TYPE) restored else step.value,
                selector = if (step.type != TeachStepType.TYPE && restored.isNotBlank()) {
                    step.selector.copy(text = restored)
                } else step.selector
            )
            slots.removeAll { s -> steps.none { it.slotName == s.name } }
        } else {
            if (slots.size >= SlotDetector.MAX_SLOTS) {
                statusNote = "Limit reached: max ${SlotDetector.MAX_SLOTS} variables per skill."
                return
            }
            val base = when {
                step.type == TeachStepType.TYPE -> if (slots.isEmpty()) "value" else "text"
                else -> "contact"
            }
            var candidate = base
            var n = 2
            while (slots.any { it.name == candidate }) {
                candidate = "${base}_$n"
                n++
            }
            val ex = if (step.type == TeachStepType.TYPE) step.value else step.selector.text
            slots.add(TeachSlot(name = candidate, example = ex))
            steps[index] = if (step.type == TeachStepType.TYPE) {
                step.copy(slotName = candidate, exampleValue = ex, value = "{$candidate}", markedAsVariable = true)
            } else {
                step.copy(
                    slotName = candidate,
                    exampleValue = ex,
                    markedAsVariable = true,
                    selector = step.selector.copy(text = "{$candidate}")
                )
            }
        }
    }

    if (showPicker) {
        WhatChangesEachTimeScreen(
            candidates = variableCandidates,
            selectedIndices = selectedCandidateIndices.toSet(),
            onToggle = { stepIdx ->
                if (stepIdx in selectedCandidateIndices) {
                    selectedCandidateIndices.remove(stepIdx)
                } else if (selectedCandidateIndices.size < SlotDetector.MAX_SLOTS) {
                    selectedCandidateIndices.add(stepIdx)
                }
            },
            onNothingChanges = { applyPickerSelection(emptySet()) },
            onConfirm = { applyPickerSelection(selectedCandidateIndices.toSet()) },
            onBack = {
                showPicker = false
                onDismissVariablePicker()
            },
            modifier = modifier
        )
        return
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 760.dp)
            .padding(horizontal = 16.dp)
    ) {
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("skill_editor_back_button")
                ) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                }
                Text(
                    text = "Skill Editor",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                text = "${steps.size} step(s) · ${slots.size}/${SlotDetector.MAX_SLOTS} var",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (quality.hasWarnings) {
                item(key = "quality_warning_card") {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = StateActingAmber.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, StateActingAmber.copy(alpha = 0.6f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("skill_editor_quality_warning")
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = "Quality warning",
                                style = MaterialTheme.typography.titleSmall,
                                color = StateActingAmber
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            quality.warnings.forEach { w ->
                                Text(
                                    text = "• $w",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        val trimmedSteps = StepNormalizer.trimToMaxSteps(steps.toList())
                                        val (finalSteps, finalSlots) = StepNormalizer.trimToMaxSlots(trimmedSteps, slots.toList())
                                        steps.clear()
                                        steps.addAll(finalSteps)
                                        slots.clear()
                                        slots.addAll(finalSlots)
                                        statusNote = "Trimmed to ${steps.size} step(s) and ${slots.size} variable(s)."
                                    },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("skill_editor_trim_button")
                                ) {
                                    Text("Trim")
                                }
                                OutlinedButton(
                                    onClick = onReRecord,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("skill_editor_rerecord_button")
                                ) {
                                    Text("Re-record")
                                }
                            }
                        }
                    }
                }
            }

            item(key = "meta_card") {
                HudCard {
                    OutlinedTextField(
                        value = skillName,
                        onValueChange = { skillName = it },
                        label = { Text(if (nameValid) "Skill name" else "Name this skill *") },
                        placeholder = { Text("e.g. Movie search") },
                        supportingText = if (!nameValid) {
                            { Text("Required before saving this skill.") }
                        } else null,
                        isError = !nameValid,
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("skill_editor_name_input")
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = triggerVerb,
                            onValueChange = { triggerVerb = it },
                            label = { Text("Trigger verb") },
                            placeholder = { Text("e.g. search, check, play") },
                            singleLine = true,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("skill_editor_verb_input")
                        )
                        OutlinedButton(
                            onClick = { regenerateTriggers() },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("skill_editor_regen_triggers_button")
                        ) {
                            Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Generate")
                        }
                    }
                    if (initialDraft.lastOutcome.isNotBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Last result: ${initialDraft.lastOutcome}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = triggersText,
                        onValueChange = { triggersText = it },
                        label = { Text("Trigger phrases (EN / Manglish / ML, one per line)") },
                        placeholder = { Text("run movie search for {query}") },
                        minLines = 3,
                        maxLines = 5,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("skill_editor_triggers_input")
                    )
                    if (slots.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "Variables (${slots.size}/${SlotDetector.MAX_SLOTS}) — constants stay fixed:",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        slots.forEachIndexed { i, s ->
                            var renameDraft by remember(s.name) { mutableStateOf(s.name) }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 3.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = renameDraft,
                                    onValueChange = { renameDraft = it },
                                    label = { Text("Var name") },
                                    singleLine = true,
                                    modifier = Modifier.weight(0.45f)
                                )
                                OutlinedTextField(
                                    value = s.example,
                                    onValueChange = { slots[i] = s.copy(example = it) },
                                    label = { Text("Default / example") },
                                    singleLine = true,
                                    modifier = Modifier.weight(0.55f)
                                )
                                if (renameDraft.trim() != s.name && renameDraft.isNotBlank()) {
                                    OutlinedButton(
                                        onClick = { renameSlot(s.name, renameDraft) },
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    ) {
                                        Text("Set")
                                    }
                                }
                            }
                        }
                    }
                    if (variableCandidates.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedButton(
                            onClick = { showPicker = true },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("skill_editor_pick_vars_button")
                        ) {
                            Text("What changes each time? (${variableCandidates.size})")
                        }
                    }
                }
            }

            if (lastRunReport != null && lastRunReport.skillName == skillName.trim()) {
                item(key = "skill_run_report_card") {
                    HudCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("skill_run_report_card")
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "Skill run report (${lastRunReport.status} ${lastRunReport.completed}/${lastRunReport.total})",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (lastRunReport.status == "done") StateListeningGreen else StateActingAmber
                                )
                                IconButton(
                                    onClick = {
                                        DeviceIntents.writeClipboard(context, lastRunReport.formatReport())
                                        statusNote = "Copied skill run report."
                                    },
                                    modifier = Modifier.testTag("copy_skill_report_button")
                                ) {
                                    Icon(Icons.Outlined.ContentCopy, contentDescription = "Copy skill run report")
                                }
                            }
                            lastRunReport.steps.forEach { st ->
                                val reasonTxt = if (st.reason.isNotBlank()) " — ${st.reason}" else ""
                                Text(
                                    text = "${st.stepIndex}. [${st.status}] ${st.label}$reasonTxt",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            itemsIndexed(steps, key = { _, step -> step.id }) { idx, step ->
                TeachStepEditorCard(
                    index = idx,
                    total = steps.size,
                    step = step,
                    onMoveUp = {
                        if (idx > 0) {
                            val item = steps.removeAt(idx)
                            steps.add(idx - 1, item)
                        }
                    },
                    onMoveDown = {
                        if (idx < steps.lastIndex) {
                            val item = steps.removeAt(idx)
                            steps.add(idx + 1, item)
                        }
                    },
                    onDelete = {
                        val removed = steps.removeAt(idx)
                        if (removed.slotName != null) {
                            slots.removeAll { s -> steps.none { it.slotName == s.name } }
                        }
                    },
                    onToggleVariable = { toggleVariable(idx) },
                    onAddVerifyText = { verifyText ->
                        steps[idx] = step.copy(
                            verify = step.verify.copy(expectedVisibleText = verifyText)
                        )
                    },
                    onRunFromHere = {
                        val payload = buildPayload()
                        val exMap = payload.slots.associate { it.name to it.example }
                        onRunFromStep(payload, exMap, idx)
                        statusNote = "Running from step ${idx + 1}…"
                    }
                )
            }

            item(key = "add_wait_row") {
                OutlinedButton(
                    onClick = {
                        steps.add(
                            TeachStep(
                                type = TeachStepType.WAIT_FOR,
                                packageName = initialDraft.primaryPackage,
                                value = "screen settled",
                                waitTimeoutMs = 2_500L
                            )
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("skill_editor_add_wait_button")
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Icon(Icons.Outlined.Timer, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Add wait step")
                }
            }
        }

        if (statusNote.isNotBlank()) {
            Text(
                text = statusNote,
                style = MaterialTheme.typography.labelSmall,
                color = StateListeningGreen,
                modifier = Modifier.padding(bottom = 6.dp)
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = {
                    val payload = buildPayload()
                    val exMap = payload.slots.associate { it.name to it.example }
                    onTestRun(payload, exMap)
                    statusNote = "Running test with example values…"
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("skill_editor_test_run_button")
            ) {
                Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Test run with example")
            }
            Button(
                enabled = nameValid && steps.isNotEmpty(),
                onClick = {
                    val payload = buildPayload()
                    onSave(payload)
                    statusNote = "Saved \"${payload.skillName}\""
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("skill_editor_save_button")
            ) {
                Icon(Icons.Outlined.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Save skill")
            }
        }
    }
}

@Composable
private fun WhatChangesEachTimeScreen(
    candidates: List<TypedFieldCandidate>,
    selectedIndices: Set<Int>,
    onToggle: (Int) -> Unit,
    onNothingChanges: () -> Unit,
    onConfirm: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 760.dp)
            .padding(horizontal = 16.dp)
    ) {
        Spacer(modifier = Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack, modifier = Modifier.testTag("var_picker_back_button")) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
            }
            Column {
                Text(
                    text = "What changes each time?",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Pick 1 variable (max ${SlotDetector.MAX_SLOTS}). Everything else stays fixed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            itemsIndexed(candidates, key = { _, c -> c.stepId }) { _, c ->
                val isSelected = c.stepIndex in selectedIndices
                val thumbBitmap = remember(c.thumbnailPath) {
                    c.thumbnailPath
                        ?.takeIf { File(it).exists() }
                        ?.let { runCatching { BitmapFactory.decodeFile(it) }.getOrNull() }
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                    else MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(
                        width = if (isSelected) 2.dp else 1.dp,
                        color = if (isSelected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outlineVariant
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 64.dp)
                        .clickable { onToggle(c.stepIndex) }
                        .testTag("var_picker_candidate_${c.stepIndex}")
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = if (isSelected) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                            contentDescription = if (isSelected) "Selected" else "Not selected",
                            tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(24.dp)
                        )
                        if (thumbBitmap != null) {
                            Image(
                                bitmap = thumbBitmap.asImageBitmap(),
                                contentDescription = "Field thumbnail",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(width = 64.dp, height = 48.dp)
                                    .clip(RoundedCornerShape(8.dp))
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "\"${c.value}\"",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = buildString {
                                    append(c.appLabel)
                                    append(" · ")
                                    append(c.fieldHint)
                                    if (c.markedDuringRecording) append(" · marked")
                                    else if (c.isSearchOrMessage) append(" · suggested")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onNothingChanges,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("var_picker_nothing_button")
            ) {
                Text("Nothing changes")
            }
            Button(
                onClick = onConfirm,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("var_picker_confirm_button")
            ) {
                Text(
                    if (selectedIndices.isEmpty()) "Keep all fixed"
                    else "Use ${selectedIndices.size} variable${if (selectedIndices.size > 1) "s" else ""}"
                )
            }
        }
    }
}

@Composable
private fun TeachStepEditorCard(
    index: Int,
    total: Int,
    step: TeachStep,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
    onToggleVariable: () -> Unit,
    onAddVerifyText: (String) -> Unit,
    onRunFromHere: () -> Unit = {}
) {
    val thumbBitmap = remember(step.thumbnailPath) {
        step.thumbnailPath
            ?.takeIf { File(it).exists() }
            ?.let { runCatching { BitmapFactory.decodeFile(it) }.getOrNull() }
    }
    var showVerifyField by remember { mutableStateOf(step.verify.expectedVisibleText.isNotBlank()) }
    var verifyDraft by remember(step.id) { mutableStateOf(step.verify.expectedVisibleText) }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            1.dp,
            if (step.isPassword) StateActingAmber.copy(alpha = 0.55f)
            else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (thumbBitmap != null) {
                    Image(
                        bitmap = thumbBitmap.asImageBitmap(),
                        contentDescription = "Step ${index + 1} thumbnail",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(width = 64.dp, height = 48.dp)
                            .clip(RoundedCornerShape(8.dp))
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "${index + 1}. ${step.humanLabel()}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (step.isPassword) {
                            Icon(
                                imageVector = Icons.Outlined.Lock,
                                contentDescription = "Password scrubbed",
                                tint = StateActingAmber,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                    Text(
                        text = buildString {
                            append(step.type.wireName)
                            if (step.selector.stabilityScore > 0f) {
                                append(" · stability ${(step.selector.stabilityScore * 100).toInt()}%")
                            }
                            if (!step.verify.expectedPackage.isBlank()) {
                                append(" · verify=${step.verify.expectedPackage.substringAfterLast(".")}")
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!step.isPassword && (step.type == TeachStepType.TYPE || step.type == TeachStepType.TAP)) {
                        FilterChip(
                            selected = !step.slotName.isNullOrBlank(),
                            onClick = onToggleVariable,
                            label = {
                                Text(
                                    if (!step.slotName.isNullOrBlank()) "{${step.slotName}}" else "Fixed",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                    FilterChip(
                        selected = showVerifyField,
                        onClick = { showVerifyField = !showVerifyField },
                        label = { Text("Verify", style = MaterialTheme.typography.labelSmall) },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                    FilterChip(
                        selected = false,
                        onClick = onRunFromHere,
                        label = { Text("Run from #${index + 1}", style = MaterialTheme.typography.labelSmall) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("run_from_step_${index + 1}")
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onMoveUp, enabled = index > 0) {
                        Icon(Icons.Outlined.ArrowUpward, contentDescription = "Move step up")
                    }
                    IconButton(onClick = onMoveDown, enabled = index < total - 1) {
                        Icon(Icons.Outlined.ArrowDownward, contentDescription = "Move step down")
                    }
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete step")
                    }
                }
            }

            if (showVerifyField) {
                OutlinedTextField(
                    value = verifyDraft,
                    onValueChange = {
                        verifyDraft = it
                        onAddVerifyText(it)
                    },
                    label = { Text("Expect visible text after step") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                )
            }
        }
    }
}
