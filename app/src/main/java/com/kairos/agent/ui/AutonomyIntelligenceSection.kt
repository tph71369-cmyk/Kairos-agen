package com.kairos.agent.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.outlined.AddTask
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.NotificationsPaused
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Undo
import androidx.compose.material.icons.outlined.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.core.OfflineFallbackController
import com.kairos.agent.device.NotificationHub
import com.kairos.agent.media.MediaSessionObserver
import com.kairos.agent.proactive.AutonomyRuleEngine
import com.kairos.agent.proactive.AutonomyTier
import com.kairos.agent.security.PasswordStrengthLab
import com.kairos.agent.security.PasswordTier
import com.kairos.agent.skills.AppQuotaEngine
import com.kairos.agent.skills.CalendarStudySync
import com.kairos.agent.skills.LockdownPolicyEngine
import com.kairos.agent.skills.NotificationTriageEngine
import com.kairos.agent.skills.PlaybackObservationState
import com.kairos.agent.skills.StudyCoachMonitor
import com.kairos.agent.skills.StudyDnsFirewallService
import com.kairos.agent.skills.StudyIntelligenceEngine
import com.kairos.agent.skills.TriagedPriority
import com.kairos.agent.ui.components.HudCard
import com.kairos.agent.ui.components.KairosListRow
import com.kairos.agent.ui.components.KairosStatusDot
import com.kairos.agent.ui.components.SectionHeader
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.AetherRadius
import com.kairos.agent.ui.theme.AetherWarning
import com.kairos.agent.ui.theme.AetherError
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherAccent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pack 1 UI: Self-Driven Autonomy Engine
 * (Macro Protocols, Battery/Thermal Autopilot, IF->THEN Rules with 4-tier approval, Undoable Timeline).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AutonomyControlSection(onFeedback: (String) -> Unit) {
    val context = LocalContext.current
    val rules by AutonomyRuleEngine.rules.collectAsStateWithLifecycle()
    val logs by AutonomyRuleEngine.logs.collectAsStateWithLifecycle()
    val power by AutonomyRuleEngine.power.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            AutonomyRuleEngine.load(context)
            AutonomyRuleEngine.refreshPowerState(context)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // Multi-Step Macro Protocols
        HudCard {
            SectionHeader(title = "Protocols", trailing = "1-tap macros")
            Spacer(modifier = Modifier.height(10.dp))
            AutonomyRuleEngine.BUILTIN_PROTOCOLS.forEachIndexed { idx, proto ->
                KairosListRow(
                    title = proto.name,
                    subtitle = proto.summary,
                    leading = { KairosStatusDot(if (idx == 0) AetherAccent else if (idx == 1) AetherWarning else AetherSuccess) },
                    trailing = {
                        OutlinedButton(
                            onClick = { onFeedback(AutonomyRuleEngine.runProtocol(context, proto.id)) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("protocol_run_${proto.id}")
                        ) {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Run")
                        }
                    },
                    showDivider = idx < AutonomyRuleEngine.BUILTIN_PROTOCOLS.lastIndex
                )
            }
        }

        // Battery & Thermal Autopilot
        HudCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(
                        Icons.Outlined.BatteryChargingFull,
                        contentDescription = null,
                        tint = if (power.throttleActive) AetherWarning else AetherAccent,
                        modifier = Modifier.size(18.dp)
                    )
                    Column {
                        Text("Power & Thermal Autopilot", style = MaterialTheme.typography.titleSmall)
                        Text(power.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                ToolTag(
                    text = if (power.throttleActive) "SAVER" else "NOMINAL",
                    accent = if (power.throttleActive) AetherWarning else AetherSuccess
                )
            }
        }

        // IF -> THEN Autonomy Rules & 4-Tier Approval
        HudCard {
            SectionHeader(title = "Autonomous Rules", trailing = "${rules.count { it.enabled }} active")
            Spacer(modifier = Modifier.height(6.dp))
            rules.forEachIndexed { idx, rule ->
                var menuOpen by remember(rule.id) { mutableStateOf(false) }
                KairosListRow(
                    title = rule.name,
                    subtitle = "${rule.trigger.label} → ${rule.action.label} · ${rule.tier.label}",
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box {
                                TextButton(
                                    onClick = { menuOpen = true },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) { Text("Tier") }
                                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                    AutonomyTier.entries.forEach { t ->
                                        DropdownMenuItem(
                                            text = { Text(t.label) },
                                            onClick = {
                                                menuOpen = false
                                                AutonomyRuleEngine.updateRuleTier(context, rule.id, t)
                                            }
                                        )
                                    }
                                }
                            }
                            Switch(
                                checked = rule.enabled,
                                onCheckedChange = { AutonomyRuleEngine.toggleRule(context, rule.id, it) }
                            )
                        }
                    },
                    showDivider = idx < rules.lastIndex
                )
            }
        }

        // Action Timeline with 1-Tap Approve & Undo
        HudCard {
            SectionHeader(title = "Action Timeline", trailing = "${logs.size} recent")
            Spacer(modifier = Modifier.height(6.dp))
            if (logs.isEmpty()) {
                Text(
                    "Autonomous actions, pending approvals, and undoable changes will appear here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                logs.take(12).forEachIndexed { idx, entry ->
                    KairosListRow(
                        title = entry.ruleName,
                        subtitle = entry.detail,
                        leading = {
                            KairosStatusDot(
                                when (entry.status) {
                                    "executed" -> AetherSuccess
                                    "pending_approval" -> AetherWarning
                                    "undone" -> MaterialTheme.colorScheme.onSurfaceVariant
                                    else -> AetherAccent
                                }
                            )
                        },
                        trailing = {
                            when (entry.status) {
                                "pending_approval" -> TextButton(
                                    onClick = { onFeedback(AutonomyRuleEngine.approvePending(context, entry.id)) },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) { Text("Approve") }
                                "executed" -> IconButton(
                                    onClick = { onFeedback(AutonomyRuleEngine.undoAction(context, entry.id)) }
                                ) {
                                    Icon(Icons.Outlined.Undo, contentDescription = "Undo action", modifier = Modifier.size(18.dp))
                                }
                                else -> ToolTag(text = entry.status.uppercase())
                            }
                        },
                        showDivider = idx < minOf(logs.lastIndex, 11)
                    )
                }
            }
        }
    }
}

/**
 * Pack 2 UI: Memory, Briefings, Workspace Resume, Calendar Sync,
 * Voice Dump, Smart Clipboard, Mistake-to-Flashcard & Weak-Topic Drill.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun IntelligenceSection(
    activeTaskTitle: String,
    onFeedback: (String) -> Unit,
    onTasksChanged: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val digest by NotificationTriageEngine.digest.collectAsStateWithLifecycle()
    val triageOn by NotificationTriageEngine.enabled.collectAsStateWithLifecycle()
    val triageConfig by NotificationTriageEngine.config.collectAsStateWithLifecycle()
    val notifConnected by NotificationHub.isConnected.collectAsStateWithLifecycle()
    val mediaSnapshot by MediaSessionObserver.snapshot.collectAsStateWithLifecycle()

    var briefingText by remember { mutableStateOf("") }
    var calendarLine by remember { mutableStateOf("Checking calendar…") }
    var voiceDumpText by remember { mutableStateOf("") }
    var mistakeTopic by remember { mutableStateOf(activeTaskTitle) }
    var mistakeText by remember { mutableStateOf("") }
    var mistakeRule by remember { mutableStateOf("") }
    var clipboardPreview by remember { mutableStateOf("") }

    val snapshot = remember(activeTaskTitle) { StudyIntelligenceEngine.loadWorkspaceSnapshot(context) }
    val weakCards = remember(briefingText, mistakeRule) { StudyIntelligenceEngine.getWeakestCards(context, 4) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { NotificationTriageEngine.load(context) }
        calendarLine = withContext(Dispatchers.IO) { CalendarStudySync.summarizeToday(context) }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboardPreview = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty().take(160)
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // Briefings & Where Was I?
        HudCard {
            SectionHeader(title = "Daily Briefings & Calendar")
            Spacer(modifier = Modifier.height(6.dp))
            Text(calendarLine, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.height(10.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        scope.launch {
                            val text = withContext(Dispatchers.IO) { StudyIntelligenceEngine.buildBriefing(context, isMorning = true) }
                            briefingText = text
                            StudyCoachMonitor.speakText(context, text)
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("briefing_morning_btn")
                ) {
                    Icon(Icons.Outlined.VolumeUp, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Morning Briefing")
                }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val text = withContext(Dispatchers.IO) { StudyIntelligenceEngine.buildBriefing(context, isMorning = false) }
                            briefingText = text
                            StudyCoachMonitor.speakText(context, text)
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("briefing_night_btn")
                ) { Text("Night Recap") }
                if (snapshot.taskTitle.isNotBlank()) {
                    OutlinedButton(
                        onClick = { onFeedback("Resumed last focus task: ${snapshot.taskTitle}") },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text("Resume: ${snapshot.taskTitle.take(18)}") }
                }
            }
            if (briefingText.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(briefingText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            }
        }

        // Smart Clipboard Suggestion
        if (clipboardPreview.isNotBlank()) {
            val kind = remember(clipboardPreview) { StudyIntelligenceEngine.classifyClipboard(clipboardPreview) }
            HudCard(borderColor = AetherAccent.copy(alpha = 0.3f)) {
                SectionHeader(title = "Clipboard · ${kind.label}", trailing = kind.suggestedAction)
                Spacer(modifier = Modifier.height(4.dp))
                Text(clipboardPreview, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        val res = StudyIntelligenceEngine.parseVoiceDump(context, clipboardPreview)
                        onTasksChanged()
                        onFeedback("Processed clipboard: ${res.createdTasks.size} task(s) created.")
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("Capture to Study") }
            }
        }

        // Voice Dump -> Structured Tasks & Wiki
        HudCard {
            SectionHeader(title = "Quick Capture → Tasks")
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = voiceDumpText,
                onValueChange = { voiceDumpText = it },
                label = { Text("Paste or dictate messy notes") },
                placeholder = { Text("Study optics chapter 4, solve 10 pyqs, revise notes") },
                modifier = Modifier.fillMaxWidth().testTag("voice_dump_input")
            )
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                enabled = voiceDumpText.isNotBlank(),
                onClick = {
                    val result = StudyIntelligenceEngine.parseVoiceDump(context, voiceDumpText)
                    voiceDumpText = ""
                    onTasksChanged()
                    onFeedback("Created ${result.createdTasks.size} task(s).")
                },
                modifier = Modifier.heightIn(min = 48.dp).testTag("voice_dump_parse_btn")
            ) {
                Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Extract Tasks")
            }
        }

        // Mistake-to-Flashcard Auto-Logger
        HudCard {
            SectionHeader(title = "Mistake → Flashcard Logger", trailing = "Wiki + SM-2")
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(value = mistakeTopic, onValueChange = { mistakeTopic = it }, label = { Text("Topic") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(value = mistakeText, onValueChange = { mistakeText = it }, label = { Text("What went wrong?") }, modifier = Modifier.fillMaxWidth())
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(value = mistakeRule, onValueChange = { mistakeRule = it }, label = { Text("Correct rule / formula") }, modifier = Modifier.fillMaxWidth())
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                enabled = mistakeText.isNotBlank() && mistakeRule.isNotBlank(),
                onClick = {
                    StudyIntelligenceEngine.logMistakeToFlashcard(context, mistakeTopic, mistakeText, mistakeRule)
                    mistakeText = ""
                    mistakeRule = ""
                    onFeedback("Logged to error_log.md and added a review flashcard.")
                },
                modifier = Modifier.heightIn(min = 48.dp).testTag("mistake_log_btn")
            ) { Text("Log Mistake & Create Card") }

            if (weakCards.isNotEmpty()) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = AetherBorder)
                SectionHeader(title = "Weakest Topics To Drill")
                Spacer(modifier = Modifier.height(4.dp))
                weakCards.forEach { card ->
                    KairosListRow(
                        title = card.front,
                        subtitle = "${card.deck} · Ease ${"%.2f".format(card.easeFactor)}",
                        showDivider = false
                    )
                }
            }
        }

        // Persistent Notification Intelligence Digest
        HudCard {
            val digestSummary = remember(digest) { NotificationTriageEngine.buildDigestSummary(digest) }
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
                    Icon(Icons.Outlined.NotificationsPaused, contentDescription = null, tint = AetherAccent, modifier = Modifier.size(18.dp))
                    Column {
                        Text("Notification Intelligence", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${digest.size} held · Calls, WhatsApp, Mom-Comms & urgent keywords pass",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Switch(
                    checked = triageOn,
                    onCheckedChange = { NotificationTriageEngine.setEnabled(context, it) },
                    modifier = Modifier.testTag("triage_enabled_switch")
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilterChip(
                    selected = triageConfig.deferSocial,
                    onClick = {
                        NotificationTriageEngine.updateConfig(
                            context,
                            triageConfig.copy(deferSocial = !triageConfig.deferSocial)
                        )
                    },
                    label = { Text("Social") },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("triage_rule_social")
                )
                FilterChip(
                    selected = triageConfig.deferPromotions,
                    onClick = {
                        NotificationTriageEngine.updateConfig(
                            context,
                            triageConfig.copy(deferPromotions = !triageConfig.deferPromotions)
                        )
                    },
                    label = { Text("Promos") },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("triage_rule_promos")
                )
                FilterChip(
                    selected = triageConfig.autoSummarize,
                    onClick = {
                        NotificationTriageEngine.updateConfig(
                            context,
                            triageConfig.copy(autoSummarize = !triageConfig.autoSummarize)
                        )
                    },
                    label = { Text("Auto-summary") },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("triage_rule_summary")
                )
            }
            if (digest.isNotEmpty()) {
                if (triageConfig.autoSummarize) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        digestSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("triage_digest_summary")
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            StudyCoachMonitor.speakText(context, digestSummary)
                            onFeedback("Reading notification summary aloud.")
                        },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("triage_read_aloud_btn")
                    ) {
                        Icon(Icons.Outlined.VolumeUp, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Read Aloud")
                    }
                    TextButton(
                        onClick = {
                            NotificationTriageEngine.consumeDigest(context)
                            onFeedback("Digest cleared.")
                        },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("triage_clear_btn")
                    ) { Text("Clear Digest") }
                }
                Spacer(modifier = Modifier.height(6.dp))
                digest.take(6).forEachIndexed { idx, n ->
                    val label = n.appLabel.ifBlank { n.packageName.substringAfterLast('.').ifBlank { "App" } }
                    val accent = when (n.priority) {
                        TriagedPriority.URGENT -> AetherError
                        TriagedPriority.NORMAL -> AetherAccent
                        TriagedPriority.LOW -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    KairosListRow(
                        title = n.title.ifBlank { label },
                        subtitle = "$label · ${n.text}".trim().trimEnd('·'),
                        leading = {
                            ToolTag(text = n.priority.label.uppercase(), accent = accent)
                        },
                        trailing = {
                            if (n.convertedToTaskId != null) {
                                ToolTag(text = "SAVED", accent = AetherSuccess)
                            } else {
                                TextButton(
                                    onClick = {
                                        val task = NotificationTriageEngine.convertToReminder(context, n)
                                        onTasksChanged()
                                        onFeedback("Added reminder: ${task.title.take(36)}")
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("triage_remind_${idx}")
                                ) {
                                    Icon(Icons.Outlined.AddTask, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Remind")
                                }
                            }
                        },
                        showDivider = idx < minOf(digest.lastIndex, 5)
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                if (notifConnected) {
                    "Notification Access active. Reads posted notification previews only — never full private chat histories."
                } else {
                    "Enable Notification Access in Android Settings to capture previews and attach the media observer. Previews only — never full private chat histories."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // Media Playback Observer (attached to NotificationHub)
        HudCard {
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
                    Icon(
                        Icons.Outlined.PlayCircle,
                        contentDescription = null,
                        tint = when (mediaSnapshot.playbackState) {
                            PlaybackObservationState.PLAYING -> AetherSuccess
                            PlaybackObservationState.PAUSED, PlaybackObservationState.BUFFERING -> AetherWarning
                            else -> AetherAccent
                        },
                        modifier = Modifier.size(18.dp)
                    )
                    Column {
                        Text("Media Playback Observer", style = MaterialTheme.typography.titleSmall)
                        val detail = when {
                            mediaSnapshot.lastError.isNotBlank() -> mediaSnapshot.lastError
                            mediaSnapshot.activePackage.isNotBlank() -> buildString {
                                append(mediaSnapshot.title.ifBlank { mediaSnapshot.activePackage.substringAfterLast('.') })
                                append(" · ")
                                append(mediaSnapshot.playbackState.name)
                                if (mediaSnapshot.durationMs > 0L) {
                                    append(" (${mediaSnapshot.positionMs / 60_000L}m / ${mediaSnapshot.durationMs / 60_000L}m)")
                                }
                            }
                            mediaSnapshot.attached -> "Attached via NotificationHub · Waiting for VLC or allowed player."
                            else -> "Inactive until Notification Access is granted."
                        }
                        Text(
                            detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("media_observer_status_text")
                        )
                    }
                }
                ToolTag(
                    text = if (mediaSnapshot.attached) mediaSnapshot.playbackState.name else "DETACHED",
                    accent = if (mediaSnapshot.attached) AetherSuccess else AetherWarning
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                "Tracks active MediaSession metadata only; VLC or another allowed player must publish playback state.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Tools UI: Offline Password Strength Lab, On-Device Study Firewall (VpnService),
 * Per-App Daily Quotas, and Smart Offline Queue.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SecurityAndToolsSection(onFeedback: (String) -> Unit) {
    val context = LocalContext.current
    val firewallState by StudyDnsFirewallService.state.collectAsStateWithLifecycle()
    val offlineState by OfflineFallbackController.status.collectAsStateWithLifecycle()

    var pwdInput by remember { mutableStateOf("") }
    var hidePwd by remember { mutableStateOf(false) }
    var quotaTick by remember { mutableIntStateOf(0) }
    val audit = remember(pwdInput) { PasswordStrengthLab.analyze(pwdInput) }
    val quotas = remember(quotaTick) { AppQuotaEngine.getAllQuotas(context) }

    val vpnLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            StudyDnsFirewallService.start(context)
            onFeedback("Study Firewall enabled.")
        } else {
            onFeedback("VPN permission declined — Study Firewall stayed OFF.")
        }
    }

    LaunchedEffect(Unit) {
        OfflineFallbackController.refresh(context)
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // Offline Password Strength Lab
        HudCard {
            SectionHeader(title = "Password Strength Lab", trailing = "100% offline")
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                "Analyzed strictly in memory on this device. Nothing is saved or sent online.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedTextField(
                value = pwdInput,
                onValueChange = { pwdInput = it },
                label = { Text("Enter password to audit") },
                singleLine = true,
                visualTransformation = if (hidePwd) PasswordVisualTransformation() else VisualTransformation.None,
                trailingIcon = {
                    IconButton(onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("Kairos Password", pwdInput))
                        onFeedback("Copied to clipboard.")
                    }) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = "Copy password", modifier = Modifier.size(18.dp))
                    }
                },
                modifier = Modifier.fillMaxWidth().testTag("password_lab_input")
            )
            Spacer(modifier = Modifier.height(8.dp))
            val tierColor = when (audit.tier) {
                PasswordTier.VERY_WEAK, PasswordTier.WEAK -> AetherError
                PasswordTier.FAIR -> AetherWarning
                PasswordTier.STRONG, PasswordTier.FORTRESS -> AetherSuccess
            }
            LinearProgressIndicator(
                progress = { audit.score / 100f },
                color = tierColor,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("${audit.tier.label} · ${audit.score}/100", style = MaterialTheme.typography.labelMedium, color = tierColor)
                Text("${audit.entropyBits} bits · ${audit.estimatedCrackTime}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (audit.warnings.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                audit.warnings.forEach { w ->
                    Text("• $w", style = MaterialTheme.typography.bodySmall, color = AetherWarning)
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { pwdInput = PasswordStrengthLab.generate(18) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("password_generate_btn")
                ) {
                    Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Generate Strong")
                }
                OutlinedButton(
                    onClick = { hidePwd = !hidePwd },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text(if (hidePwd) "Show" else "Hide") }
            }
        }

        // On-Device Study Firewall (VpnService)
        HudCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Outlined.Shield, contentDescription = null, tint = if (firewallState.active) AetherAccent else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    Column {
                        Text("On-Device Study Firewall", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (firewallState.active) "Active · ${firewallState.blockedCount} distraction request(s) blocked"
                            else "Blocks distracting domains locally via Android VPN API",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Switch(
                    checked = firewallState.active,
                    onCheckedChange = { wantOn ->
                        if (wantOn) {
                            val prep = StudyDnsFirewallService.prepareIntent(context)
                            if (prep != null) vpnLauncher.launch(prep)
                            else StudyDnsFirewallService.start(context)
                        } else {
                            StudyDnsFirewallService.stop(context)
                        }
                    },
                    modifier = Modifier.testTag("firewall_toggle_switch")
                )
            }
        }

        // Per-App Daily Time Quotas
        HudCard {
            SectionHeader(title = "Per-App Daily Quotas", trailing = "75% / 90% alerts")
            Spacer(modifier = Modifier.height(6.dp))
            val blocked = LockdownPolicyEngine.loadConfig(context).blockedPackages.take(6)
            if (blocked.isEmpty()) {
                Text("Select apps in the Blocker tab to assign daily time limits here.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                blocked.forEachIndexed { idx, pkg ->
                    val label = remember(pkg) { LockdownPolicyEngine.resolveAppLabel(context, pkg) }
                    val limit = quotas[pkg] ?: 0
                    val check = remember(pkg, quotaTick) { AppQuotaEngine.checkQuota(context, pkg) }
                    Column(modifier = Modifier.padding(vertical = 4.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, modifier = Modifier.weight(1f))
                            Text(
                                if (limit == 0) "No limit" else "${check?.usedMinutes ?: 0}/${limit}m",
                                style = MaterialTheme.typography.labelSmall,
                                color = AetherAccent
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(0, 15, 30, 60).forEach { mins ->
                                FilterChip(
                                    selected = limit == mins,
                                    onClick = {
                                        AppQuotaEngine.setQuotaMinutes(context, pkg, mins)
                                        quotaTick++
                                    },
                                    label = { Text(if (mins == 0) "Off" else "${mins}m") },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                )
                            }
                        }
                    }
                    if (idx < blocked.lastIndex) HorizontalDivider(color = AetherBorder)
                }
            }
        }

        // Offline Fallback Status
        HudCard {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Smart Offline Fallback", style = MaterialTheme.typography.titleSmall)
                    Text(offlineState.statusLine, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { OfflineFallbackController.refresh(context) }) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Refresh connectivity status")
                }
            }
        }
    }
}
