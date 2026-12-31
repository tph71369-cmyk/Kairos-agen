package com.kairos.agent.ui.components

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.ReceiptLong
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import com.kairos.agent.brain.TaskTraceRecord
import com.kairos.agent.brain.TaskTraceStore
import com.kairos.agent.brain.VerifyState
import com.kairos.agent.device.DeviceIntents
import com.kairos.agent.teach.TraceJsonlExporter
import com.kairos.agent.ui.theme.StateActingAmber
import com.kairos.agent.ui.theme.StateLimitedCoral
import com.kairos.agent.ui.theme.StateListeningGreen

@Composable
fun TaskTracePanel(
    traces: List<TaskTraceRecord>,
    traceStore: TaskTraceStore,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var copiedNotice by remember { mutableStateOf("") }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HudCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Task Traces (${traces.size}/20)",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Thumbnails, tree excerpt, JSON, verifier outcome & latency.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(
                    enabled = traces.isNotEmpty(),
                    onClick = {
                        traceStore.clear()
                        copiedNotice = "Cleared trace history."
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Clear traces", modifier = Modifier.size(18.dp))
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                enabled = traces.isNotEmpty(),
                onClick = {
                    val result = TraceJsonlExporter.exportToFile(context, traces)
                    if (result.jsonl.isNotBlank()) {
                        DeviceIntents.writeClipboard(context, result.jsonl)
                    }
                    val pathLabel = result.savedPath.ifBlank { result.outputFile?.name.orEmpty() }
                    copiedNotice = "Exported ${result.stats.exportedSteps} clean step(s) " +
                        "(${result.stats.droppedSteps} filtered) -> $pathLabel"
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("export_jsonl_button")
            ) {
                Icon(Icons.Outlined.Download, contentDescription = "Export clean JSONL", modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Export clean JSONL (in-app only)")
            }
            if (copiedNotice.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(copiedNotice, style = MaterialTheme.typography.labelSmall, color = StateListeningGreen)
            }
        }

        if (traces.isEmpty()) {
            HudCard {
                EmptyStatePanel(
                    icon = Icons.Outlined.ReceiptLong,
                    title = "No task traces yet",
                    body = "Run the demo task, Planner, or Benchmark to inspect step-by-step traces."
                )
            }
        } else {
            traces.forEach { record ->
                var expanded by remember(record.id) { mutableStateOf(record == traces.first()) }
                val accent = when (record.status) {
                    "PASSED" -> StateListeningGreen
                    "FAILED" -> StateLimitedCoral
                    else -> StateActingAmber
                }
                HudCard(borderColor = accent.copy(alpha = 0.35f)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable { expanded = !expanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = record.goal,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "${record.status} · ${record.steps.size} steps · ${record.durationMs}ms · ${record.modelSummary}",
                                style = MaterialTheme.typography.labelSmall,
                                color = accent
                            )
                        }
                        Icon(
                            imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                            contentDescription = if (expanded) "Collapse trace" else "Expand trace"
                        )
                    }

                    AnimatedVisibility(visible = expanded) {
                        Column(
                            modifier = Modifier.padding(top = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (record.frameSummary.isNotBlank() || record.slotsSummary.isNotBlank()) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("trace_frame_metadata")
                                ) {
                                    Column(
                                        modifier = Modifier.padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        if (record.frameSummary.isNotBlank()) {
                                            Text(
                                                text = "Frame: ${record.frameSummary}",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                        if (record.slotsSummary.isNotBlank()) {
                                            Text(
                                                text = "Slots: ${record.slotsSummary}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                            Button(
                                onClick = {
                                    DeviceIntents.writeClipboard(context, traceStore.formatTraceAsText(record))
                                    copiedNotice = "Copied trace for \"${record.goal.take(28)}\"."
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("copy_trace_button")
                            ) {
                                Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Copy trace")
                            }

                            record.steps.forEach { step ->
                                val sColor = when (step.verifyState) {
                                    VerifyState.VERIFIED -> StateListeningGreen
                                    VerifyState.UNVERIFIED -> StateActingAmber
                                    VerifyState.FAILED -> StateLimitedCoral
                                }
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.background,
                                    border = BorderStroke(1.dp, sColor.copy(alpha = 0.35f)),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "#${step.stepNumber} ${step.actionSignature}",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                modifier = Modifier.weight(1f)
                                            )
                                            ToolTag(text = step.verifyState.name, accent = sColor)
                                        }
                                        val tokInfo = if (step.promptTokens > 0 || step.completionTokens > 0) {
                                            " · ${step.promptTokens}in/${step.completionTokens}out tok"
                                        } else ""
                                        Text(
                                            text = "${step.modelUsed} · ${step.latencyMs}ms$tokInfo${if (step.usedVision) " · vision" else ""}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        if (step.thought.isNotBlank()) {
                                            Text("Thought: ${step.thought}", style = MaterialTheme.typography.bodySmall)
                                        }
                                        Text(
                                            text = "Result: ${step.toolDetail}\nVerify: ${step.verifyNote}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Text(
                                            text = "JSON: ${step.actionJson}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        if (step.treeExcerpt.isNotBlank()) {
                                            Text(
                                                text = step.treeExcerpt.take(260),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        val bmp = remember(step.thumbnailJpeg) {
                                            step.thumbnailJpeg?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                                        }
                                        if (bmp != null) {
                                            Image(
                                                bitmap = bmp.asImageBitmap(),
                                                contentDescription = "Step ${step.stepNumber} thumbnail",
                                                contentScale = ContentScale.FillWidth,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(8.dp))
                                            )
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
}
