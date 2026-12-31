package com.kairos.agent.ui

import android.Manifest
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.HealthAndSafety
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.device.CheckResult
import com.kairos.agent.device.DiagnosisCheck
import com.kairos.agent.device.LiveScreenStream
import com.kairos.agent.device.SetOfMarks
import com.kairos.agent.device.SmartHomeClient
import com.kairos.agent.device.SystemStatus
import com.kairos.agent.proactive.AgentRoutine
import com.kairos.agent.proactive.Briefings
import com.kairos.agent.proactive.ProactiveSuggestions
import com.kairos.agent.proactive.RoutineEngine
import com.kairos.agent.ui.components.HudCard
import com.kairos.agent.ui.components.KeyValueRow
import com.kairos.agent.ui.components.SectionHeader
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.brain.GeminiLiveSession
import com.kairos.agent.brain.LiveSessionState
import com.kairos.agent.device.ShizukuBridge
import com.kairos.agent.device.ShizukuShellExecutor
import com.kairos.agent.ui.theme.StateActingAmber
import com.kairos.agent.ui.theme.StateLimitedCoral
import com.kairos.agent.ui.theme.StateListeningGreen
import com.kairos.agent.voice.RateLimitManager
import com.kairos.agent.voice.SherpaTtsEngine
import com.kairos.agent.voice.WakeWordCoordinator
import kotlinx.coroutines.launch
import java.util.UUID

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.HorizontalDivider
import com.kairos.agent.core.SettingBoolKey
import com.kairos.agent.device.OverlayController
import com.kairos.agent.voice.VoiceCoordinator

/**
 * Phase 6/7 Jarvis Extras & Experimental hub: Self-Diagnosis (PASS/FAIL), Quick Voice Lock & Macros,
 * Briefings, Notification Triage, Proactive Suggestions, Camera Vision, Smart-Home Webhook,
 * Scheduled Routines, and Experimental adapters.
 */
@Composable
fun RoutinesExtrasScreen(
    routineEngine: RoutineEngine,
    smartHomeClient: SmartHomeClient,
    liveScreenStream: LiveScreenStream,
    rateLimitManager: RateLimitManager,
    sherpaEngine: SherpaTtsEngine,
    wakeWordCoordinator: WakeWordCoordinator,
    geminiLiveSession: GeminiLiveSession,
    shizukuBridge: ShizukuBridge,
    voiceCoordinator: VoiceCoordinator,
    overlayController: OverlayController,
    settings: KairosSettings,
    onUpdateBool: (SettingBoolKey, Boolean) -> Unit,
    onRunCommand: (String) -> Unit,
    onAnalyzeCameraFrame: (ByteArray) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val routines by routineEngine.routines.collectAsStateWithLifecycle(initialValue = RoutineEngine.defaultRoutines())
    val sherpaStatus by sherpaEngine.status.collectAsStateWithLifecycle()
    val sherpaPassed by sherpaEngine.selfTestPassed.collectAsStateWithLifecycle()
    val voskAvailable by wakeWordCoordinator.voskAvailable.collectAsStateWithLifecycle()
    val liveState by geminiLiveSession.state.collectAsStateWithLifecycle()
    val liveDetail by geminiLiveSession.statusDetail.collectAsStateWithLifecycle()
    val shizukuStatus by shizukuBridge.status.collectAsStateWithLifecycle()
    val liveShizukuFlow = remember { ShizukuShellExecutor.instance?.statusLabel }
    val liveShizukuLabel = liveShizukuFlow?.collectAsStateWithLifecycle()?.value
    val dspStatus by voiceCoordinator.listener.hardwareEffectStatus.collectAsStateWithLifecycle()
    val speakerEnrolled by voiceCoordinator.speakerVerifier.isEnrolled.collectAsStateWithLifecycle()
    val speakerBusy by voiceCoordinator.speakerBusy.collectAsStateWithLifecycle()
    val speakerStatus by voiceCoordinator.speakerStatus.collectAsStateWithLifecycle()
    val speakerLastScore by voiceCoordinator.speakerVerifier.lastScore.collectAsStateWithLifecycle()
    val voiceMacros by voiceCoordinator.voiceMacroStore.macros.collectAsStateWithLifecycle()
    val overlayShowing by overlayController.isShowing.collectAsStateWithLifecycle()

    var diagnosis by remember { mutableStateOf<List<DiagnosisCheck>>(emptyList()) }
    var briefingOutput by remember { mutableStateOf("") }
    var webhookCommand by remember { mutableStateOf("lights_toggle") }
    var webhookStatus by remember { mutableStateOf("") }
    var showAddRoutine by remember { mutableStateOf(false) }
    var showAddMacro by remember { mutableStateOf(false) }
    var bubbleStatus by remember { mutableStateOf("") }
    var auditRefreshTick by remember { mutableStateOf(0) }
    val recentAudit = remember(auditRefreshTick, liveShizukuLabel) {
        voiceCoordinator.actionAuditLog.allEntries().takeLast(5).reversed()
    }
    val shizukuPingUid = remember(auditRefreshTick, liveShizukuLabel) {
        val exec = ShizukuShellExecutor.instance
        if (exec == null) "n/a"
        else {
            val alive = exec.pingAlive()
            val uid = exec.readUid()
            "ping=$alive | uid=$uid | perm=${exec.hasPermission()}"
        }
    }

    val calendarLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        briefingOutput = Briefings.buildMorningBriefing(context, rateLimitManager)
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicturePreview()
    ) { bitmap: Bitmap? ->
        if (bitmap != null) {
            val jpeg = SetOfMarks.compressJpeg(bitmap, quality = 72)
            briefingOutput = "Captured camera snapshot (${jpeg.size / 1024} KB). Sending to vision model…"
            onAnalyzeCameraFrame(jpeg)
        }
    }

    val sysSnap = remember(diagnosis) { SystemStatus.snapshot(context, rateLimitManager) }
    val suggestions = remember(sysSnap.batteryPercent, settings.groqApiKey, settings.geminiApiKey) {
        ProactiveSuggestions.generate(context, settings, rateLimitManager)
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 820.dp)
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 12.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Routines & Extras",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                ToolTag(text = "v1.0")
            }
        }

        // Quick Diagnostics, Audio DSP, Voiceprint Lock, Bubble, Macros & Audit
        item(key = "voice_lock_diagnostics") {
            HudCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.GraphicEq, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Voice Lock, DSP & Macros", style = MaterialTheme.typography.titleMedium)
                    }
                    IconButton(
                        onClick = { auditRefreshTick++ },
                        modifier = Modifier.testTag("refresh_diagnostics_button")
                    ) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Refresh diagnostics")
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))

                // 1. Hardware NS/AEC + Pure-Kotlin 100Hz HPF
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("Noise Cleanup (100 Hz HPF + VAD)", style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = "$dspStatus | HPF100Hz: ${if (settings.noiseCleanupEnabled) "ON" else "OFF"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.noiseCleanupEnabled,
                        onCheckedChange = { onUpdateBool(SettingBoolKey.NOISE_CLEANUP, it) },
                        modifier = Modifier.testTag("noise_cleanup_switch")
                    )
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)

                // 2. Speaker Verification ("Listen Only to My Voice")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Lock, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Voiceprint Lock (My Voice Only)", style = MaterialTheme.typography.titleSmall)
                        }
                        Text(
                            text = "$speakerStatus · Last ${(speakerLastScore * 100f).toInt()}% (thr ${(settings.speakerThreshold * 100f).toInt()}%)",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (speakerEnrolled) StateListeningGreen else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.speakerLockEnabled,
                        onCheckedChange = { onUpdateBool(SettingBoolKey.SPEAKER_LOCK, it) },
                        modifier = Modifier.testTag("speaker_lock_switch")
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        enabled = !speakerBusy,
                        onClick = { voiceCoordinator.enrollSpeakerVoice() },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("enroll_voice_button")
                    ) {
                        Text(if (speakerEnrolled) "Re-Enroll 4s" else "Enroll 4s", maxLines = 1)
                    }
                    OutlinedButton(
                        enabled = !speakerBusy && speakerEnrolled,
                        onClick = { voiceCoordinator.testSpeakerVoice() },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("test_voice_button")
                    ) {
                        Text("Test", maxLines = 1)
                    }
                    TextButton(
                        enabled = !speakerBusy && speakerEnrolled,
                        onClick = { voiceCoordinator.clearSpeakerVoice() },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("clear_voice_button")
                    ) {
                        Text("Clear", maxLines = 1)
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)

                // 3. Shizuku live ping/uid + Floating Voice/Stop Pill
                KeyValueRow("Shizuku Live", shizukuPingUid)
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = {
                        if (overlayShowing) {
                            overlayController.hide()
                            bubbleStatus = "Floating voice pill hidden."
                        } else if (!Settings.canDrawOverlays(context)) {
                            bubbleStatus = "Grant 'Display over other apps' permission to show the pill."
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${context.packageName}")
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        } else {
                            val ok = overlayController.showVoiceBubble("Kairos")
                            bubbleStatus = if (ok) "Floating voice pill active." else "Could not open floating pill."
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("toggle_voice_bubble_button")
                ) {
                    Text(if (overlayShowing) "Hide Floating Voice Pill" else "Show Floating Voice / Stop Pill")
                }
                if (bubbleStatus.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(bubbleStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)

                // 4. Zero-LLM Voice Macros
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Voice Macros (Zero-LLM)", style = MaterialTheme.typography.titleSmall)
                    TextButton(
                        onClick = { showAddMacro = true },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("add_macro_button")
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Add")
                    }
                }
                voiceMacros.forEach { m ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("\"${m.triggerPhrase}\"", style = MaterialTheme.typography.labelLarge)
                            Text(
                                text = m.steps.joinToString(" → "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(
                            onClick = {
                                onRunCommand(m.triggerPhrase)
                                auditRefreshTick++
                            },
                            modifier = Modifier.testTag("run_macro_${m.id}")
                        ) {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = "Run ${m.triggerPhrase}")
                        }
                        IconButton(
                            onClick = { voiceCoordinator.voiceMacroStore.delete(m.id) },
                            modifier = Modifier.testTag("delete_macro_${m.id}")
                        ) {
                            Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete ${m.triggerPhrase}", tint = StateLimitedCoral)
                        }
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)

                // 5. Last 5 Audit Actions
                Text("Last 5 Actions", style = MaterialTheme.typography.titleSmall)
                Spacer(modifier = Modifier.height(4.dp))
                if (recentAudit.isEmpty()) {
                    Text(
                        text = "No actions logged yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    recentAudit.forEach { entry ->
                        Text(
                            text = "${entry.timestamp.takeLast(8)} · [${entry.route}] ${entry.toolOrRoute}: ${entry.result}",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (entry.error.isNotBlank()) StateLimitedCoral else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // Self-Diagnosis PASS / WARN / FAIL
        item(key = "diagnosis") {
            HudCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.HealthAndSafety, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("System Status & Self-Diagnosis", style = MaterialTheme.typography.titleMedium)
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                KeyValueRow("Battery", "${sysSnap.batteryPercent}%${if (sysSnap.isCharging) " (Charging)" else ""}")
                KeyValueRow("Storage Free", "${"%.1f".format(sysSnap.storageFreeGb)} / ${"%.1f".format(sysSnap.storageTotalGb)} GB")
                KeyValueRow("RAM Heap", "${sysSnap.heapUsedMb} MB")
                KeyValueRow("Network", sysSnap.networkLabel)
                KeyValueRow("Rate Limits", sysSnap.rateLimitState)
                Spacer(modifier = Modifier.height(10.dp))
                Button(
                    onClick = {
                        diagnosis = SystemStatus.runSelfDiagnosis(
                            context = context,
                            settings = settings,
                            liveScreenActive = liveScreenStream.isLive.value,
                            rateLimitManager = rateLimitManager
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("run_self_diagnosis_button")
                ) {
                    Text("Run Self-Diagnosis (PASS / FAIL)")
                }

                if (diagnosis.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    diagnosis.forEach { check ->
                        val (icon, color) = when (check.result) {
                            CheckResult.PASS -> Icons.Outlined.CheckCircle to StateListeningGreen
                            CheckResult.WARN -> Icons.Outlined.WarningAmber to StateActingAmber
                            CheckResult.FAIL -> Icons.Outlined.ErrorOutline to StateLimitedCoral
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(icon, contentDescription = check.result.name, tint = color, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "${check.name}: ${check.result.name}",
                                style = MaterialTheme.typography.labelMedium,
                                color = color
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = check.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // Briefings, Triage & Camera Vision
        item(key = "briefings") {
            HudCard {
                SectionHeader(title = "Briefings, Triage & Vision")
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            briefingOutput = Briefings.buildMorningBriefing(context, rateLimitManager)
                            onRunCommand("good morning")
                        },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                    ) {
                        Icon(Icons.Outlined.LightMode, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Morning", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = {
                            briefingOutput = Briefings.buildNotificationTriage()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("triage_button")
                    ) {
                        Icon(Icons.Outlined.NotificationsActive, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Triage", maxLines = 1)
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { cameraLauncher.launch(null) },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("camera_vision_button")
                    ) {
                        Icon(Icons.Outlined.CameraAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("What am I looking at?")
                    }
                    TextButton(
                        onClick = { calendarLauncher.launch(Manifest.permission.READ_CALENDAR) },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text("Calendar")
                    }
                }
                if (briefingOutput.isNotBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = briefingOutput,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        // Proactive Suggestions
        if (suggestions.isNotEmpty()) {
            item(key = "suggestions") {
                HudCard {
                    SectionHeader(title = "Proactive Suggestions (Opt-in)")
                    Spacer(modifier = Modifier.height(6.dp))
                    suggestions.forEach { s ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(s.title, style = MaterialTheme.typography.titleSmall)
                                Text(s.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(
                                onClick = { onRunCommand(s.actionCommand) },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) { Text("Run") }
                        }
                    }
                }
            }
        }

        // Smart-Home Webhook Hook
        item(key = "smarthome") {
            HudCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Home, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Smart-Home Webhook", style = MaterialTheme.typography.titleMedium)
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (settings.webhookUrl.isBlank()) "Set URL & Bearer token in Settings → Routines & Smart Home."
                    else "Target: ${settings.webhookUrl}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = webhookCommand,
                        onValueChange = { webhookCommand = it },
                        label = { Text("Command") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            scope.launch {
                                val (_, msg) = smartHomeClient.trigger(webhookCommand, settings)
                                webhookStatus = msg
                            }
                        },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text("Send") }
                }
                if (webhookStatus.isNotBlank()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(webhookStatus, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        // Phase 7 Experimental Adapters (all guarded & OFF by default)
        item(key = "experimental_p7") {
            HudCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Science, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Experimental (Phase 7)", style = MaterialTheme.typography.titleMedium)
                    }
                    ToolTag(text = "OPT-IN")
                }
                Spacer(modifier = Modifier.height(8.dp))

                KeyValueRow(
                    "Sherpa-ONNX v1.x",
                    if (sherpaPassed) "READY" else "OFF (self-test required)"
                )
                Text(
                    text = sherpaStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = { sherpaEngine.warmUpAndSelfTest() },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("sherpa_selftest_button")
                ) {
                    Text("Run Sherpa Self-Test")
                }

                Spacer(modifier = Modifier.height(10.dp))
                KeyValueRow(
                    "Vosk Wake Word",
                    when {
                        !settings.wakeWordEnabled -> "OFF in Settings"
                        voskAvailable -> "Vosk AAR active · 8s follow-up"
                        else -> "Transcript gate · 8s follow-up"
                    }
                )

                Spacer(modifier = Modifier.height(10.dp))
                KeyValueRow("Gemini Live", liveState.label)
                Text(
                    text = liveDetail,
                    style = MaterialTheme.typography.bodySmall,
                    color = when (liveState) {
                        LiveSessionState.CONNECTED -> StateListeningGreen
                        LiveSessionState.DEGRADED -> StateActingAmber
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { geminiLiveSession.connect(settings) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("gemini_live_connect_button")
                    ) {
                        Text("Test Connect")
                    }
                    TextButton(
                        onClick = { geminiLiveSession.disconnect() },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("gemini_live_disconnect_button")
                    ) {
                        Text("Disconnect")
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                KeyValueRow("Shizuku Power Mode", if (settings.shizukuExperimental) "Enabled" else "OFF (default)")
                Text(
                    text = liveShizukuLabel ?: shizukuStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = if ((liveShizukuLabel ?: shizukuStatus) == ShizukuShellExecutor.LABEL_ACTIVE) {
                        StateListeningGreen
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = { shizukuBridge.probe() },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("shizuku_probe_button")
                ) {
                    Text("Probe Shizuku")
                }
            }
        }

        // Scheduled Routines Header
        item(key = "routines_hdr") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Schedule, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Scheduled Routines", style = MaterialTheme.typography.titleMedium)
                }
                OutlinedButton(
                    onClick = { showAddRoutine = true },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Add")
                }
            }
        }

        items(routines, key = { it.id }) { r ->
            HudCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(r.name, style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = "${"%02d:%02d".format(r.triggerHour, r.triggerMinute)} · \"${r.command}\"",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = { onRunCommand(r.command) }) {
                        Icon(Icons.Outlined.PlayArrow, contentDescription = "Run ${r.name}")
                    }
                    IconButton(onClick = {
                        scope.launch { routineEngine.deleteRoutine(r.id, routines) }
                    }) {
                        Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete ${r.name}", tint = StateLimitedCoral)
                    }
                    Switch(
                        checked = r.enabled,
                        onCheckedChange = { enabled ->
                            scope.launch { routineEngine.toggleRoutine(r.id, enabled, routines) }
                        }
                    )
                }
            }
        }
    }

    if (showAddRoutine) {
        var name by remember { mutableStateOf("") }
        var command by remember { mutableStateOf("") }
        var hourStr by remember { mutableStateOf("23") }
        var minStr by remember { mutableStateOf("00") }
        AlertDialog(
            onDismissRequest = { showAddRoutine = false },
            title = { Text("New Routine") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true)
                    OutlinedTextField(value = command, onValueChange = { command = it }, label = { Text("Voice command") }, singleLine = true)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = hourStr, onValueChange = { hourStr = it }, label = { Text("Hour") }, singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedTextField(value = minStr, onValueChange = { minStr = it }, label = { Text("Min") }, singleLine = true, modifier = Modifier.weight(1f))
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = name.isNotBlank() && command.isNotBlank(),
                    onClick = {
                        val routine = AgentRoutine(
                            id = UUID.randomUUID().toString(),
                            name = name.trim(),
                            triggerHour = (hourStr.toIntOrNull() ?: 8).coerceIn(0, 23),
                            triggerMinute = (minStr.toIntOrNull() ?: 0).coerceIn(0, 59),
                            command = command.trim(),
                            enabled = true
                        )
                        scope.launch { routineEngine.saveRoutine(routine, routines) }
                        showAddRoutine = false
                    }
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showAddRoutine = false }) { Text("Cancel") }
            }
        )
    }

    if (showAddMacro) {
        var trigger by remember { mutableStateOf("") }
        var stepsText by remember { mutableStateOf("wifi on, volume down") }
        AlertDialog(
            onDismissRequest = { showAddMacro = false },
            title = { Text("New Voice Macro") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = trigger,
                        onValueChange = { trigger = it },
                        label = { Text("Trigger phrase") },
                        singleLine = true,
                        modifier = Modifier.testTag("macro_trigger_input")
                    )
                    OutlinedTextField(
                        value = stepsText,
                        onValueChange = { stepsText = it },
                        label = { Text("Steps (comma-separated)") },
                        modifier = Modifier.testTag("macro_steps_input")
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = trigger.isNotBlank() && stepsText.isNotBlank(),
                    onClick = {
                        val steps = stepsText.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                        voiceCoordinator.voiceMacroStore.addOrUpdate(trigger, steps)
                        showAddMacro = false
                    },
                    modifier = Modifier.testTag("save_macro_button")
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showAddMacro = false }) { Text("Cancel") }
            }
        )
    }
}
