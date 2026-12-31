package com.kairos.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.kairos.agent.intelligence.DecisionEntry
import com.kairos.agent.intelligence.PatternCategory

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AddObservationDialog(
    onDismiss: () -> Unit,
    onSave: (PatternCategory, String, String) -> Unit
) {
    var category by remember { mutableStateOf(PatternCategory.STUDY_HABIT) }
    var summary by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add Learned Pattern") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PatternCategory.entries.forEach { cat ->
                        FilterChip(
                            selected = category == cat,
                            onClick = { category = cat },
                            label = { Text(cat.label) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
                OutlinedTextField(
                    value = summary,
                    onValueChange = { summary = it },
                    label = { Text("Pattern summary") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("palace_obs_summary_input")
                )
                OutlinedTextField(
                    value = detail,
                    onValueChange = { detail = it },
                    label = { Text("Details (optional)") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                enabled = summary.isNotBlank(),
                onClick = { onSave(category, summary, detail) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("palace_obs_save_btn")
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    )
}

@Composable
internal fun LogCorrectionDialog(
    onDismiss: () -> Unit,
    onSave: (String, String, String) -> Unit
) {
    var topic by remember { mutableStateOf("") }
    var original by remember { mutableStateOf("") }
    var preferred by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Log Correction") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = topic,
                    onValueChange = { topic = it },
                    label = { Text("Topic (e.g. Briefings, Study)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = original,
                    onValueChange = { original = it },
                    label = { Text("What happened before (optional)") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = preferred,
                    onValueChange = { preferred = it },
                    label = { Text("What should happen instead") },
                    modifier = Modifier.fillMaxWidth().testTag("palace_corr_preferred_input")
                )
            }
        },
        confirmButton = {
            Button(
                enabled = preferred.isNotBlank(),
                onClick = { onSave(topic, original, preferred) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("palace_corr_save_btn")
            ) { Text("Pin Correction") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NewDecisionDialog(
    onDismiss: () -> Unit,
    onSave: (String, List<String>, String, String, Int, Int) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var optionsRaw by remember { mutableStateOf("") }
    var chosen by remember { mutableStateOf("") }
    var expected by remember { mutableStateOf("") }
    var confidence by remember { mutableFloatStateOf(70f) }
    var reviewDays by remember { mutableIntStateOf(7) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Log Decision") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Decision title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("palace_dec_title_input")
                )
                OutlinedTextField(
                    value = optionsRaw,
                    onValueChange = { optionsRaw = it },
                    label = { Text("Options (comma-separated)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = chosen,
                    onValueChange = { chosen = it },
                    label = { Text("Chosen option") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = expected,
                    onValueChange = { expected = it },
                    label = { Text("Expected outcome") },
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Confidence: ${confidence.toInt()}%", style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = confidence,
                    onValueChange = { confidence = it },
                    valueRange = 10f..100f
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(3, 7, 14, 30).forEach { days ->
                        FilterChip(
                            selected = reviewDays == days,
                            onClick = { reviewDays = days },
                            label = { Text("${days}d") },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = title.isNotBlank(),
                onClick = {
                    val opts = optionsRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    onSave(title, opts, chosen, expected, confidence.toInt(), reviewDays)
                },
                modifier = Modifier.heightIn(min = 48.dp).testTag("palace_dec_save_btn")
            ) { Text("Log") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    )
}

@Composable
internal fun RecordOutcomeDialog(
    decision: DecisionEntry,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var actual by remember { mutableStateOf(decision.actualOutcome) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Record Outcome") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(decision.title, style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = actual,
                    onValueChange = { actual = it },
                    label = { Text("What actually happened?") },
                    modifier = Modifier.fillMaxWidth().testTag("palace_outcome_input")
                )
            }
        },
        confirmButton = {
            Button(
                enabled = actual.isNotBlank(),
                onClick = { onSave(actual) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("palace_outcome_save_btn")
            ) { Text("Save Outcome") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    )
}
