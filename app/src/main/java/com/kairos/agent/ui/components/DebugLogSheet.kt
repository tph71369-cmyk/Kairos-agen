package com.kairos.agent.ui.components

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.LogEntry
import com.kairos.agent.core.LogLevel
import com.kairos.agent.ui.theme.StateActingAmber
import com.kairos.agent.ui.theme.StateLimitedCoral
import com.kairos.agent.ui.theme.StateListeningGreen

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DebugLogSheet(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val allEntries by DebugLog.entries.collectAsStateWithLifecycle()
    var filterLevel by remember { mutableStateOf<LogLevel?>(null) }
    var usePreviousSession by remember { mutableStateOf(false) }
    val hasPrev = remember(allEntries.size) { DebugLog.hasPreviousSession() }

    val activeEntries: List<LogEntry> = remember(allEntries, usePreviousSession) {
        if (usePreviousSession) {
            DebugLog.readSessionEntries(previousSession = true).mapIndexed { idx, line ->
                val level = when {
                    line.contains("[ERROR]") -> LogLevel.ERROR
                    line.contains("[WARN]") -> LogLevel.WARN
                    line.contains("[TURN]") -> LogLevel.TURN
                    else -> LogLevel.INFO
                }
                LogEntry(
                    id = -10_000L - idx,
                    timestampMs = 0L,
                    level = level,
                    tag = "Prev",
                    message = line
                )
            }
        } else {
            allEntries
        }
    }

    val filtered = remember(activeEntries, filterLevel) {
        val list = if (filterLevel == null) activeEntries else activeEntries.filter { it.level == filterLevel }
        list.asReversed()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = com.kairos.agent.ui.theme.AetherBgSecondary,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Outlined.BugReport,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.logs_title),
                        style = MaterialTheme.typography.titleLarge
                    )
                }
                Text(
                    text = if (usePreviousSession) "Previous (${activeEntries.size})" else "Current (${activeEntries.size})",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = !usePreviousSession,
                    onClick = { usePreviousSession = false },
                    label = { Text("This session") },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("logs_this_session_chip")
                )
                FilterChip(
                    selected = usePreviousSession,
                    enabled = hasPrev,
                    onClick = { usePreviousSession = true },
                    label = { Text("Previous session") },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("logs_prev_session_chip")
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        DebugLog.copyToClipboard(context, previousSession = usePreviousSession)
                        val label = if (usePreviousSession) "Previous session logs copied" else context.getString(R.string.logs_copied)
                        Toast.makeText(context, label, Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("copy_logs_button")
                ) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.logs_copy))
                }
                OutlinedButton(
                    onClick = {
                        val saved = DebugLog.exportLogToFile(context, previousSession = usePreviousSession)
                        val msg = if (saved != null) "Log exported: $saved" else "Could not export log"
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("export_logs_button")
                ) {
                    Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Export log")
                }
                OutlinedButton(
                    onClick = {
                        val intent = DebugLog.createShareIntent(context, previousSession = usePreviousSession)
                        runCatching {
                            context.startActivity(
                                android.content.Intent.createChooser(intent, context.getString(R.string.logs_share))
                            )
                        }
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("share_logs_button")
                ) {
                    Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.logs_share))
                }
                TextButton(
                    onClick = {
                        DebugLog.logTurn(
                            sttRaw = "open Chrome",
                            sttEngine = "text",
                            language = "en",
                            routedTool = "open_app(Chrome)",
                            reply = "Opening Chrome.",
                            ttsEngine = "Gemini",
                            rateLimitState = "OK"
                        )
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("log_test_turn_button")
                ) {
                    Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.logs_test_turn))
                }
                TextButton(
                    onClick = { DebugLog.clear() },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("clear_logs_button")
                ) {
                    Icon(Icons.Outlined.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.logs_clear))
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = filterLevel == null,
                    onClick = { filterLevel = null },
                    label = { Text("All") },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
                LogLevel.entries.forEach { level ->
                    FilterChip(
                        selected = filterLevel == level,
                        onClick = { filterLevel = if (filterLevel == level) null else level },
                        label = { Text(level.label) },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            if (filtered.isEmpty()) {
                EmptyStatePanel(
                    icon = Icons.Outlined.BugReport,
                    title = stringResource(R.string.logs_empty),
                    body = "Structured turn and system events will stream here.",
                    modifier = Modifier.padding(vertical = 24.dp)
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 380.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(filtered, key = { it.id }) { entry ->
                        LogEntryRow(entry)
                    }
                }
            }
        }
    }
}

@Composable
private fun LogEntryRow(entry: LogEntry) {
    val badgeColor = when (entry.level) {
        LogLevel.ERROR -> StateLimitedCoral
        LogLevel.WARN -> StateActingAmber
        LogLevel.TURN -> StateListeningGreen
        LogLevel.INFO -> MaterialTheme.colorScheme.primary
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            KairosStatusDot(
                color = badgeColor,
                modifier = Modifier.padding(top = 5.dp)
            )
            Text(
                text = entry.formatLine(),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = com.kairos.agent.ui.theme.JetBrainsMonoFamily
                ),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
        }
        androidx.compose.material3.HorizontalDivider(
            thickness = 1.dp,
            color = com.kairos.agent.ui.theme.AetherBorder
        )
    }
}
