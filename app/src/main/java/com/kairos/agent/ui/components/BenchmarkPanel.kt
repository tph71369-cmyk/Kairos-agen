package com.kairos.agent.ui.components

import android.provider.ContactsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.brain.BenchmarkRunner
import com.kairos.agent.brain.BenchmarkStatus
import com.kairos.agent.device.DeviceIntents
import com.kairos.agent.ui.theme.StateActingAmber
import com.kairos.agent.ui.theme.StateLimitedCoral
import com.kairos.agent.ui.theme.StateListeningGreen

@Composable
fun BenchmarkPanel(
    benchmarkRunner: BenchmarkRunner,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isRunning by benchmarkRunner.isRunning.collectAsStateWithLifecycle()
    val results by benchmarkRunner.results.collectAsStateWithLifecycle()
    val volumeUnchanged by benchmarkRunner.volumeUnchanged.collectAsStateWithLifecycle()

    var contactName by remember { mutableStateOf("") }
    var contactPhone by remember { mutableStateOf("") }
    var contactConfirmed by remember { mutableStateOf(false) }
    var forwardTargetChat by remember { mutableStateOf("") }
    var downloadsFileName by remember { mutableStateOf("") }
    var copyNote by remember { mutableStateOf("") }

    val contactPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickContact()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idIdx = c.getColumnIndex(ContactsContract.Contacts._ID)
                    val nameIdx = c.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME)
                    val hasNumIdx = c.getColumnIndex(ContactsContract.Contacts.HAS_PHONE_NUMBER)
                    val id = if (idIdx >= 0) c.getString(idIdx) else return@use
                    contactName = if (nameIdx >= 0) c.getString(nameIdx).orEmpty() else ""
                    val hasNum = hasNumIdx >= 0 && c.getInt(hasNumIdx) > 0
                    if (hasNum) {
                        context.contentResolver.query(
                            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
                            arrayOf(id),
                            null
                        )?.use { pc ->
                            if (pc.moveToFirst()) {
                                contactPhone = pc.getString(0).orEmpty()
                                contactConfirmed = false
                            }
                        }
                    }
                }
            }
        }
    }

    val passCount = results.count { it.status == BenchmarkStatus.PASS }
    val failCount = results.count { it.status == BenchmarkStatus.FAIL }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HudCard {
            SectionHeader(title = "Target Contact for SMS & WhatsApp", trailing = if (contactConfirmed) "CONFIRMED" else "REQUIRED")
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Pick or enter your own number for WhatsApp (#6). Optional fields configure Telegram Forward (#3) and Downloads (#8).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = contactPhone,
                onValueChange = {
                    contactPhone = it
                    contactConfirmed = false
                },
                label = { Text("Own phone number (with country code)") },
                placeholder = { Text("e.g. +919876543210") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("benchmark_contact_phone")
            )
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = forwardTargetChat,
                onValueChange = { forwardTargetChat = it },
                label = { Text("Forward target chat name (#3)") },
                placeholder = { Text("e.g. Saved Messages or friend name") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("benchmark_forward_chat")
            )
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = downloadsFileName,
                onValueChange = { downloadsFileName = it },
                label = { Text("Downloads file name (#8)") },
                placeholder = { Text("e.g. sample.pdf") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("benchmark_downloads_file")
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = { contactPicker.launch(null) },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Outlined.Contacts, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Pick contact")
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Checkbox(
                        checked = contactConfirmed,
                        onCheckedChange = { contactConfirmed = it && contactPhone.filter { ch -> ch.isDigit() }.length >= 6 }
                    )
                    Text(
                        text = contactName.ifBlank { "Confirm target" },
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1
                    )
                }
            }
        }

        HudCard {
            val volTag = when (volumeUnchanged) {
                true -> " · VOL/MUTE OK"
                false -> " · VOL CHANGED!"
                null -> ""
            }
            SectionHeader(title = "10-Task Benchmark Suite", trailing = "$passCount/10 PASS · $failCount FAIL$volTag")
            Spacer(modifier = Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isRunning) {
                    Button(
                        onClick = { benchmarkRunner.stop() },
                        colors = ButtonDefaults.buttonColors(containerColor = StateLimitedCoral),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                    ) {
                        Icon(Icons.Outlined.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Stop")
                    }
                } else {
                    Button(
                        onClick = {
                            benchmarkRunner.runAll(
                                confirmedContactName = if (contactConfirmed) contactName else "",
                                confirmedContactPhone = if (contactConfirmed) contactPhone else "",
                                forwardTargetChat = forwardTargetChat,
                                downloadsFileName = downloadsFileName
                            )
                        },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("run_benchmark_button")
                    ) {
                        Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Run 10 tasks")
                    }
                }
                OutlinedButton(
                    onClick = {
                        DeviceIntents.writeClipboard(context, benchmarkRunner.formatReport())
                        copyNote = "Benchmark report copied to clipboard."
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("copy_benchmark_report_button")
                ) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Copy report")
                }
            }
            if (copyNote.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(copyNote, style = MaterialTheme.typography.labelSmall, color = StateListeningGreen)
            }
            Spacer(modifier = Modifier.height(10.dp))

            results.forEach { r ->
                val accent = when (r.status) {
                    BenchmarkStatus.PASS -> StateListeningGreen
                    BenchmarkStatus.FAIL -> StateLimitedCoral
                    BenchmarkStatus.RUNNING -> MaterialTheme.colorScheme.primary
                    BenchmarkStatus.SKIPPED -> StateActingAmber
                    BenchmarkStatus.PENDING -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.background,
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp)
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "#${r.id} ${r.title}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                            ToolTag(text = r.status.name, accent = accent)
                        }
                        if (r.steps > 0 || r.durationMs > 0L || r.failingStep.isNotBlank()) {
                            Text(
                                text = "steps=${r.steps} · ${r.durationMs}ms${if (r.failingStep.isNotBlank()) " · ${r.failingStep}" else ""}",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (r.status == BenchmarkStatus.FAIL) StateLimitedCoral else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}
