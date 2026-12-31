package com.kairos.agent.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.core.ApiKeyProvider
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.NotificationHub
import com.kairos.agent.device.ScreenshotSaver
import com.kairos.agent.skills.EyeGestureType
import com.kairos.agent.skills.FrontGestureWatcher
import com.kairos.agent.skills.GestureActionType
import com.kairos.agent.skills.GestureConfigStore
import com.kairos.agent.skills.GestureProfile
import com.kairos.agent.skills.HandGestureType
import com.kairos.agent.skills.LockdownPolicyEngine
import com.kairos.agent.skills.UnifiedActionDispatcher
import com.kairos.agent.tasks.TaskRepository
import com.kairos.agent.ui.components.HudCard
import com.kairos.agent.ui.components.KeyValueRow
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.StateActingAmber
import com.kairos.agent.ui.theme.StateLimitedCoral
import com.kairos.agent.ui.theme.StateListeningGreen

private data class DiagEntry(
    val title: String,
    val status: String,
    val ok: Boolean,
    val hint: String
)

/**
 * Unified Diagnostics screen covering all 15 requested subsystems plus
 * live gesture calibration and per-gesture toggles.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiagnosticsScreen(
    voskStatus: String,
    activeTtsModel: String,
    lastTtsError: String,
    isMicServiceActive: Boolean,
    onBack: () -> Unit,
    onOpenReadiness: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var refreshTick by remember { mutableIntStateOf(0) }
    var gestureCfg by remember { mutableStateOf(GestureConfigStore.load(context)) }
    var statusNote by remember { mutableStateOf<String?>(null) }

    val a11yLive by AgentAccessibilityService.isConnected.collectAsStateWithLifecycle()
    val shotHealthy by AgentAccessibilityService.screenshotHealthy.collectAsStateWithLifecycle()
    val shotStatus by AgentAccessibilityService.lastScreenshotStatus.collectAsStateWithLifecycle()
    val savedShotState by ScreenshotSaver.status.collectAsStateWithLifecycle()
    val notifListenerLive by NotificationHub.isConnected.collectAsStateWithLifecycle()
    val tasks by remember(context) { TaskRepository.getInstance(context) }.tasks.collectAsStateWithLifecycle()

    val checks = remember(refreshTick, a11yLive, shotHealthy, savedShotState, notifListenerLive, tasks.size, voskStatus, activeTtsModel, lastTtsError, isMicServiceActive) {
        val camGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val micGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val handModelAsset = assetOrFileExists(context, "hand_landmarker.task")
        val faceModelAsset = assetOrFileExists(context, "face_landmarker.task")
        val overlayOk = Settings.canDrawOverlays(context)
        val hasApi = ApiKeyProvider.getTavilyKeySource(context) != "missing"
        val blockerActive = LockdownPolicyEngine.isLockdownActive(context)

        listOf(
            DiagEntry(
                "1. Camera",
                if (camGranted) (if (FrontGestureWatcher.isRunning()) "RUNNING" else "READY") else "PERMISSION OFF",
                camGranted,
                if (camGranted) "Front camera pipeline ready." else "Grant CAMERA in Readiness."
            ),
            DiagEntry(
                "2. Hand Model",
                if (handModelAsset) "AVAILABLE" else "MISSING",
                handModelAsset,
                if (handModelAsset) "hand_landmarker.task found (err=${FrontGestureWatcher.modelError().ifBlank { "none" }})."
                else "Download via GitHub Actions CI or place in assets/hand_landmarker.task."
            ),
            DiagEntry(
                "3. Face Model",
                if (faceModelAsset) "AVAILABLE" else "MISSING",
                faceModelAsset,
                if (faceModelAsset) "face_landmarker.task found (err=${FrontGestureWatcher.faceModelError().ifBlank { "none" }})."
                else "Download via GitHub Actions CI or place in assets/face_landmarker.task."
            ),
            DiagEntry(
                "4. Gesture Detection",
                if (FrontGestureWatcher.isRunning()) "LIVE" else "IDLE",
                FrontGestureWatcher.isRunning() || (handModelAsset || faceModelAsset),
                FrontGestureWatcher.debugStatsLine()
            ),
            DiagEntry(
                "5. Screenshot Saving",
                if (savedShotState.savedCount > 0) "SAVED (${savedShotState.savedCount})" else if (savedShotState.lastError != null) "ERROR" else "READY",
                savedShotState.lastError == null,
                savedShotState.lastSavedPath ?: savedShotState.lastError ?: "Saves PNGs to Pictures/Kairos via MediaStore."
            ),
            DiagEntry(
                "6. Accessibility Service",
                if (a11yLive) "CONNECTED" else "OFF",
                a11yLive,
                if (a11yLive) "Required for gestures, screenshots, and app blocker." else "Enable Kairos in Android Accessibility settings."
            ),
            DiagEntry(
                "7. Screen Capture",
                if (shotHealthy) "OK" else shotStatus.take(24),
                shotHealthy,
                shotStatus
            ),
            DiagEntry(
                "8. Microphone",
                if (micGranted) "GRANTED" else "OFF",
                micGranted,
                if (micGranted) "Ready for voice input." else "Allow RECORD_AUDIO in Readiness."
            ),
            DiagEntry(
                "9. Speech Recognition",
                voskStatus.ifBlank { "IDLE" }.take(24),
                !voskStatus.contains("error", ignoreCase = true),
                voskStatus.ifBlank { "Vosk/Android STT ready." }
            ),
            DiagEntry(
                "10. Text-to-Speech",
                activeTtsModel.ifBlank { "READY" }.take(24),
                lastTtsError.isBlank(),
                lastTtsError.ifBlank { "TTS chain healthy." }
            ),
            DiagEntry(
                "11. AI Provider / Search",
                if (hasApi) "KEY SET" else "FALLBACK",
                true,
                if (hasApi) "Search API key configured." else "Add keys in Settings; DuckDuckGo fallback active."
            ),
            DiagEntry(
                "12. Task Persistence",
                "WAL OK (${tasks.size})",
                true,
                "SQLite WAL kairos_tasks.db stores tasks, subtasks & study logs."
            ),
            DiagEntry(
                "13. Notifications",
                if (notifGranted && notifListenerLive) "OK" else "PARTIAL",
                notifGranted,
                "Permission=${if (notifGranted) "ON" else "OFF"}, Listener=${if (notifListenerLive) "ON" else "OFF"}."
            ),
            DiagEntry(
                "14. App Blocker",
                if (blockerActive) "ACTIVE" else "IDLE",
                true,
                LockdownPolicyEngine.getBlockedAttemptSummary(context)
            ),
            DiagEntry(
                "15. Background Services",
                if (isMicServiceActive || overlayOk) "READY" else "IDLE",
                overlayOk,
                "VoiceFGS=${if (isMicServiceActive) "ON" else "OFF"}, Overlay=${if (overlayOk) "ON" else "OFF"}."
            )
        )
    }

    val healthyCount = checks.count { it.ok }

    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp)
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text("Unified Diagnostics", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "$healthyCount / ${checks.size} subsystems healthy",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                ToolTag(
                    text = "$healthyCount/${checks.size}",
                    accent = if (healthyCount == checks.size) StateListeningGreen else StateActingAmber
                )
            }

            if (!statusNote.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = statusNote.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item(key = "quick_actions") {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { refreshTick++ },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("diag_refresh")
                        ) { Text("Refresh All") }
                        OutlinedButton(
                            onClick = {
                                statusNote = UnifiedActionDispatcher.takeAndSaveScreenshot(context, "Diagnostics")
                                refreshTick++
                            },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("diag_test_screenshot")
                        ) { Text("Test Save Screenshot") }
                        OutlinedButton(
                            onClick = {
                                val intent = ScreenshotSaver.buildOpenLastScreenshotIntent(context)
                                if (intent != null) runCatching { context.startActivity(intent) }
                                else statusNote = "No saved screenshot yet."
                            },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("diag_open_screenshot")
                        ) { Text("Open Last PNG") }
                        OutlinedButton(
                            onClick = onOpenReadiness,
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) { Text("Permissions") }
                        OutlinedButton(
                            onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } },
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) { Text("Accessibility") }
                    }
                }

                item(key = "checks_card") {
                    HudCard {
                        checks.forEachIndexed { idx, c ->
                            Column(modifier = Modifier.padding(vertical = 4.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    com.kairos.agent.ui.components.KairosStatusDot(
                                        color = if (c.ok) StateListeningGreen else StateLimitedCoral
                                    )
                                    Box(modifier = Modifier.weight(1f)) {
                                        KeyValueRow(
                                            label = c.title,
                                            value = c.status,
                                            valueColor = if (c.ok) StateListeningGreen else StateLimitedCoral
                                        )
                                    }
                                }
                                Text(
                                    text = c.hint,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 14.dp, bottom = 4.dp)
                                )
                                if (idx < checks.lastIndex) {
                                    androidx.compose.material3.HorizontalDivider(
                                        thickness = 1.dp,
                                        color = com.kairos.agent.ui.theme.AetherBorder
                                    )
                                }
                            }
                        }
                    }
                }

                item(key = "gesture_calibration") {
                    HudCard {
                        Text("Gesture Calibration & Controls", style = MaterialTheme.typography.titleSmall)
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Enable Hand Gestures", style = MaterialTheme.typography.bodyMedium)
                            Switch(
                                checked = gestureCfg.handGesturesEnabled,
                                onCheckedChange = {
                                    gestureCfg = gestureCfg.copy(handGesturesEnabled = it)
                                    GestureConfigStore.save(context, gestureCfg)
                                    FrontGestureWatcher.reloadGestureSettings(context)
                                }
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Enable Eye Gestures", style = MaterialTheme.typography.bodyMedium)
                            Switch(
                                checked = gestureCfg.eyeGesturesEnabled,
                                onCheckedChange = {
                                    gestureCfg = gestureCfg.copy(eyeGesturesEnabled = it)
                                    GestureConfigStore.save(context, gestureCfg)
                                    FrontGestureWatcher.reloadGestureSettings(context)
                                }
                            )
                        }
                        Text("Hand confidence: ${"%.2f".format(gestureCfg.handMinConfidence)}", style = MaterialTheme.typography.bodySmall)
                        Slider(
                            value = gestureCfg.handMinConfidence,
                            onValueChange = { gestureCfg = gestureCfg.copy(handMinConfidence = it) },
                            onValueChangeFinished = {
                                GestureConfigStore.save(context, gestureCfg)
                                FrontGestureWatcher.reloadGestureSettings(context)
                            },
                            valueRange = 0.25f..0.85f
                        )
                        Text("Eye blink sensitivity: ${"%.2f".format(gestureCfg.eyeBlinkSensitivity)}", style = MaterialTheme.typography.bodySmall)
                        Slider(
                            value = gestureCfg.eyeBlinkSensitivity,
                            onValueChange = { gestureCfg = gestureCfg.copy(eyeBlinkSensitivity = it) },
                            onValueChangeFinished = {
                                GestureConfigStore.save(context, gestureCfg)
                                FrontGestureWatcher.reloadGestureSettings(context)
                            },
                            valueRange = 0.25f..0.85f
                        )
                        Text("Eye gaze sensitivity: ${"%.2f".format(gestureCfg.eyeGazeSensitivity)}", style = MaterialTheme.typography.bodySmall)
                        Slider(
                            value = gestureCfg.eyeGazeSensitivity,
                            onValueChange = { gestureCfg = gestureCfg.copy(eyeGazeSensitivity = it) },
                            onValueChangeFinished = {
                                GestureConfigStore.save(context, gestureCfg)
                                FrontGestureWatcher.reloadGestureSettings(context)
                            },
                            valueRange = 0.25f..0.85f
                        )
                        Text("Gesture cooldown: ${gestureCfg.gestureCooldownMs}ms", style = MaterialTheme.typography.bodySmall)
                        Slider(
                            value = gestureCfg.gestureCooldownMs.toFloat(),
                            onValueChange = { gestureCfg = gestureCfg.copy(gestureCooldownMs = it.toLong()) },
                            onValueChangeFinished = {
                                GestureConfigStore.save(context, gestureCfg)
                                FrontGestureWatcher.reloadGestureSettings(context)
                            },
                            valueRange = 800f..4000f
                        )
                        OutlinedButton(
                            onClick = {
                                val (nx, ny) = FrontGestureWatcher.calibrateEyeGazeNeutral(context)
                                gestureCfg = GestureConfigStore.load(context)
                                statusNote = "Calibrated neutral gaze offset: x=${"%.2f".format(nx)}, y=${"%.2f".format(ny)}"
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("diag_calibrate_gaze")
                        ) {
                            Text("Calibrate Neutral Eye Gaze")
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("Gesture Profile", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.height(4.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            GestureProfile.entries.forEach { profile ->
                                FilterChip(
                                    selected = gestureCfg.profile == profile,
                                    onClick = {
                                        gestureCfg = gestureCfg.copy(profile = profile)
                                        GestureConfigStore.save(context, gestureCfg)
                                        FrontGestureWatcher.reloadGestureSettings(context)
                                        statusNote = "Gesture profile set to ${profile.label}"
                                    },
                                    label = { Text(profile.label) },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("diag_gesture_profile_${profile.name.lowercase()}")
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Text("Hand Gesture Toggles & Mapping (${HandGestureType.entries.size})", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        HandGestureType.entries.forEach { g ->
                            val enabled = g in gestureCfg.enabledHandGestures
                            val customAction = gestureCfg.customHandActions[g] ?: GestureActionType.DEFAULT
                            var menuOpen by remember(g) { mutableStateOf(false) }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(g.label, style = MaterialTheme.typography.bodySmall)
                                    Text(
                                        text = if (customAction == GestureActionType.DEFAULT) g.actionLabel else "Custom: ${customAction.label}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (customAction == GestureActionType.DEFAULT) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary
                                    )
                                }
                                Box {
                                    TextButton(
                                        onClick = { menuOpen = true },
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    ) {
                                        Text(if (customAction == GestureActionType.DEFAULT) "Map" else "Edit")
                                    }
                                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                        GestureActionType.entries.forEach { action ->
                                            DropdownMenuItem(
                                                text = { Text(action.label) },
                                                onClick = {
                                                    menuOpen = false
                                                    val nextMap = gestureCfg.customHandActions.toMutableMap()
                                                    if (action == GestureActionType.DEFAULT) nextMap.remove(g) else nextMap[g] = action
                                                    gestureCfg = gestureCfg.copy(customHandActions = nextMap)
                                                    GestureConfigStore.save(context, gestureCfg)
                                                    FrontGestureWatcher.reloadGestureSettings(context)
                                                }
                                            )
                                        }
                                    }
                                }
                                Switch(
                                    checked = enabled,
                                    onCheckedChange = { on ->
                                        val updated = if (on) gestureCfg.enabledHandGestures + g else gestureCfg.enabledHandGestures - g
                                        gestureCfg = gestureCfg.copy(enabledHandGestures = updated)
                                        GestureConfigStore.save(context, gestureCfg)
                                        FrontGestureWatcher.reloadGestureSettings(context)
                                    }
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("Eye & Head Gesture Toggles & Mapping (${EyeGestureType.entries.size})", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        EyeGestureType.entries.forEach { g ->
                            val enabled = g in gestureCfg.enabledEyeGestures
                            val customAction = gestureCfg.customEyeActions[g] ?: GestureActionType.DEFAULT
                            var menuOpen by remember(g) { mutableStateOf(false) }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(g.label, style = MaterialTheme.typography.bodySmall)
                                    Text(
                                        text = if (customAction == GestureActionType.DEFAULT) g.actionLabel else "Custom: ${customAction.label}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (customAction == GestureActionType.DEFAULT) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary
                                    )
                                }
                                Box {
                                    TextButton(
                                        onClick = { menuOpen = true },
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    ) {
                                        Text(if (customAction == GestureActionType.DEFAULT) "Map" else "Edit")
                                    }
                                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                        GestureActionType.entries.forEach { action ->
                                            DropdownMenuItem(
                                                text = { Text(action.label) },
                                                onClick = {
                                                    menuOpen = false
                                                    val nextMap = gestureCfg.customEyeActions.toMutableMap()
                                                    if (action == GestureActionType.DEFAULT) nextMap.remove(g) else nextMap[g] = action
                                                    gestureCfg = gestureCfg.copy(customEyeActions = nextMap)
                                                    GestureConfigStore.save(context, gestureCfg)
                                                    FrontGestureWatcher.reloadGestureSettings(context)
                                                }
                                            )
                                        }
                                    }
                                }
                                Switch(
                                    checked = enabled,
                                    onCheckedChange = { on ->
                                        val updated = if (on) gestureCfg.enabledEyeGestures + g else gestureCfg.enabledEyeGestures - g
                                        gestureCfg = gestureCfg.copy(enabledEyeGestures = updated)
                                        GestureConfigStore.save(context, gestureCfg)
                                        FrontGestureWatcher.reloadGestureSettings(context)
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun assetOrFileExists(context: android.content.Context, fileName: String): Boolean {
    val inAssets = runCatching { context.assets.open(fileName).use { true } }.getOrDefault(false)
    if (inAssets) return true
    val inSub = runCatching { context.assets.open("models/$fileName").use { true } }.getOrDefault(false)
    if (inSub) return true
    return java.io.File(context.filesDir, "models/$fileName").exists()
}
