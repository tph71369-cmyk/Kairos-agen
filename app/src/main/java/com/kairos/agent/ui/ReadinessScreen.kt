package com.kairos.agent.ui

import android.Manifest
import android.app.AlarmManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.AccessibilityNew
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.BatterySaver
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.Phone
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.SettingsApplications
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.kairos.agent.core.DebugLog
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.NotificationHub
import com.kairos.agent.ui.components.HudCard
import com.kairos.agent.ui.components.KeyValueRow
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.StateActingAmber
import com.kairos.agent.ui.theme.StateListeningGreen
import com.kairos.agent.ui.theme.StatusWarningBg

private data class ReadinessItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val isReady: Boolean,
    val actionLabel: String,
    val onAction: () -> Unit
)

@Composable
fun ReadinessScreen(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var refreshTick by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        DebugLog.info("Readiness", "CAMERA granted=$granted")
        refreshTick++
    }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        DebugLog.info("Readiness", "RECORD_AUDIO granted=$granted")
        refreshTick++
    }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        DebugLog.info("Readiness", "POST_NOTIFICATIONS granted=$granted")
        refreshTick++
    }

    val contactsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        DebugLog.info("Readiness", "READ_CONTACTS granted=$granted")
        refreshTick++
    }

    val calendarLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        DebugLog.info("Readiness", "READ_CALENDAR granted=$granted")
        refreshTick++
    }

    val phoneLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        DebugLog.info("Readiness", "PHONE permissions=$results")
        refreshTick++
    }

    val smsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        DebugLog.info("Readiness", "SEND_SMS granted=$granted")
        refreshTick++
    }

    val a11yLive by AgentAccessibilityService.isConnected.collectAsStateWithLifecycle()
    val shotHealthy by AgentAccessibilityService.screenshotHealthy.collectAsStateWithLifecycle()
    val shotStatus by AgentAccessibilityService.lastScreenshotStatus.collectAsStateWithLifecycle()
    val notifListenerLive by NotificationHub.isConnected.collectAsStateWithLifecycle()
    val overlayOk = remember(refreshTick) { Settings.canDrawOverlays(context) }

    val coreItems = remember(refreshTick, a11yLive, shotHealthy, notifListenerLive) {
        buildCoreReadinessItems(
            context = context,
            onRequestCamera = { cameraLauncher.launch(Manifest.permission.CAMERA) },
            onRequestMic = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
            onRequestNotif = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            },
            onRequestContacts = { contactsLauncher.launch(Manifest.permission.READ_CONTACTS) },
            onRequestCalendar = { calendarLauncher.launch(Manifest.permission.READ_CALENDAR) },
            onRequestPhone = {
                phoneLauncher.launch(
                    arrayOf(Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE)
                )
            }
        )
    }

    val extraItems = remember(refreshTick) {
        buildExtraReadinessItems(
            context = context,
            onRequestSms = { smsLauncher.launch(Manifest.permission.SEND_SMS) }
        )
    }

    val readyCount = coreItems.count { it.isReady }

    Column(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 760.dp)
            .padding(horizontal = 16.dp)
    ) {
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.readiness_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.readiness_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            ToolTag(
                text = "$readyCount / ${coreItems.size} ON",
                accent = if (readyCount == coreItems.size) StateListeningGreen else StateActingAmber
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = StatusWarningBg,
            border = BorderStroke(1.dp, StateActingAmber.copy(alpha = 0.25f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = stringResource(R.string.readiness_restricted_tip),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(14.dp)
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        HudCard(borderColor = (if (a11yLive && shotHealthy && overlayOk) StateListeningGreen else StateActingAmber).copy(alpha = 0.4f)) {
            Text(
                text = "Live Service Health",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(4.dp))
            val tavilySource = remember(refreshTick) {
                com.kairos.agent.core.ApiKeyProvider.getTavilyKeySource(context)
            }
            val tavilyLabel = when (tavilySource) {
                "override" -> "Override"
                "buildconfig" -> "BuildConfig"
                else -> "DDG fallback"
            }
            val savedShot by com.kairos.agent.device.ScreenshotSaver.status.collectAsStateWithLifecycle()
            val handModelOk = remember(refreshTick) {
                runCatching { context.assets.open("hand_landmarker.task").use { true } }.getOrDefault(false) ||
                    java.io.File(context.filesDir, "models/hand_landmarker.task").exists()
            }
            val faceModelOk = remember(refreshTick) {
                runCatching { context.assets.open("face_landmarker.task").use { true } }.getOrDefault(false) ||
                    java.io.File(context.filesDir, "models/face_landmarker.task").exists()
            }
            KeyValueRow("Accessibility", if (a11yLive) "On" else "Off", if (a11yLive) StateListeningGreen else StateActingAmber)
            KeyValueRow("A11y Screenshot", shotStatus, if (shotHealthy) StateListeningGreen else StateActingAmber)
            KeyValueRow("Saved Screenshots", "${savedShot.savedCount} saved", if (savedShot.lastError == null) StateListeningGreen else StateActingAmber)
            KeyValueRow("Hand Model", if (handModelOk) "Ready" else "Missing (CI download)", if (handModelOk) StateListeningGreen else StateActingAmber)
            KeyValueRow("Face Model (Eyes)", if (faceModelOk) "Ready" else "Missing (CI download)", if (faceModelOk) StateListeningGreen else StateActingAmber)
            KeyValueRow("Overlay Bubble", if (overlayOk) "On" else "Off", if (overlayOk) StateListeningGreen else StateActingAmber)
            KeyValueRow("Tavily Search Key", tavilyLabel, if (tavilySource != "missing") StateListeningGreen else StateActingAmber)
        }

        Spacer(modifier = Modifier.height(10.dp))

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item(key = "core_header") {
                Text(
                    text = "Core Readiness (${coreItems.size} checks)",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            items(coreItems, key = { it.id }) { item ->
                ReadinessCard(item)
            }
            item(key = "extra_header") {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Device Extras & OEM Helpers",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            items(extraItems, key = { it.id }) { item ->
                ReadinessCard(item)
            }
            item(key = "refresh_button") {
                Spacer(modifier = Modifier.height(4.dp))
                OutlinedButton(
                    onClick = { refreshTick++ },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("readiness_refresh_button")
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.readiness_refresh))
                }
            }
        }
    }
}

@Composable
private fun ReadinessCard(item: ReadinessItem) {
    val statusColor = if (item.isReady) StateListeningGreen else StateActingAmber
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            com.kairos.agent.ui.components.KairosStatusDot(color = statusColor)
            Icon(
                imageVector = item.icon,
                contentDescription = null,
                tint = if (item.isReady) MaterialTheme.colorScheme.onSurface else statusColor,
                modifier = Modifier.size(20.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = item.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (item.isReady) {
                ToolTag(text = "ON", accent = statusColor)
            } else {
                OutlinedButton(
                    onClick = item.onAction,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, statusColor.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("readiness_action_${item.id}")
                ) {
                    Text(item.actionLabel)
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(14.dp))
                }
            }
        }
        androidx.compose.material3.HorizontalDivider(
            thickness = 1.dp,
            color = com.kairos.agent.ui.theme.AetherBorder
        )
    }
}

private fun buildCoreReadinessItems(
    context: Context,
    onRequestCamera: () -> Unit,
    onRequestMic: () -> Unit,
    onRequestNotif: () -> Unit,
    onRequestContacts: () -> Unit,
    onRequestCalendar: () -> Unit,
    onRequestPhone: () -> Unit
): List<ReadinessItem> {
    val accessibilityEnabled = isAccessibilityConfigured(context) && AgentAccessibilityService.isConnected.value
    val overlayGranted = Settings.canDrawOverlays(context)
    val notifListenerEnabled = NotificationHub.isConnected.value
    val cameraGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    val micGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    } else true
    val contactsGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    val calendarGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
    val callPhoneGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
    val phoneStateGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
    val phoneGranted = callPhoneGranted && phoneStateGranted
    val exactAlarmGranted = isExactAlarmAllowed(context)
    val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    val batteryExempt = powerManager.isIgnoringBatteryOptimizations(context.packageName)

    return listOf(
        ReadinessItem(
            id = "accessibility",
            title = "Accessibility",
            subtitle = "Reads the active screen tree (excluding passwords/banking) and taps, scrolls, or sets text.",
            icon = Icons.Outlined.AccessibilityNew,
            isReady = accessibilityEnabled,
            actionLabel = if (accessibilityEnabled) "Manage Accessibility" else "Enable Accessibility",
            onAction = { safeStart(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        ),
        ReadinessItem(
            id = "overlay",
            title = "Overlay",
            subtitle = "Displays the floating assistant button and instant STOP control over other apps.",
            icon = Icons.Outlined.Layers,
            isReady = overlayGranted,
            actionLabel = if (overlayGranted) "Manage Overlay" else "Allow Overlay",
            onAction = { openOverlaySettings(context) }
        ),
        ReadinessItem(
            id = "notification_access",
            title = "Notification Access",
            subtitle = "Lets Kairos read, summarize, and triage incoming notifications.",
            icon = Icons.Outlined.NotificationsActive,
            isReady = notifListenerEnabled,
            actionLabel = if (notifListenerEnabled) "Manage Notification Access" else "Enable Notification Access",
            onAction = { safeStart(context, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        ),
        ReadinessItem(
            id = "camera",
            title = "Camera (Hand & Eye Gestures)",
            subtitle = "Runs MediaPipe hand and eye gestures plus Threat Guard in one single front camera session.",
            icon = Icons.Outlined.SettingsApplications,
            isReady = cameraGranted,
            actionLabel = if (cameraGranted) "Permission On" else "Allow Camera",
            onAction = if (cameraGranted) ({ openAppDetails(context) }) else onRequestCamera
        ),
        ReadinessItem(
            id = "microphone",
            title = "Microphone",
            subtitle = "Needed for push-to-talk voice commands and optional wake word listening.",
            icon = Icons.Outlined.Mic,
            isReady = micGranted,
            actionLabel = if (micGranted) "Permission On" else "Allow Microphone",
            onAction = if (micGranted) ({ openAppDetails(context) }) else onRequestMic
        ),
        ReadinessItem(
            id = "notifications",
            title = "Notifications",
            subtitle = "Shows foreground status, current step progress, reminders, and quick STOP action.",
            icon = Icons.Outlined.NotificationsActive,
            isReady = notifGranted,
            actionLabel = if (notifGranted) "Permission On" else "Allow Notifications",
            onAction = if (notifGranted) ({ openAppDetails(context) }) else onRequestNotif
        ),
        ReadinessItem(
            id = "contacts",
            title = "Contacts",
            subtitle = "Looks up contact numbers and names for drafts, messages, and calls.",
            icon = Icons.Outlined.Contacts,
            isReady = contactsGranted,
            actionLabel = if (contactsGranted) "Permission On" else "Allow Contacts",
            onAction = if (contactsGranted) ({ openAppDetails(context) }) else onRequestContacts
        ),
        ReadinessItem(
            id = "calendar",
            title = "Calendar",
            subtitle = "Reads today's schedule for your morning summary and reminders.",
            icon = Icons.Outlined.CalendarMonth,
            isReady = calendarGranted,
            actionLabel = if (calendarGranted) "Permission On" else "Allow Calendar",
            onAction = if (calendarGranted) ({ openAppDetails(context) }) else onRequestCalendar
        ),
        ReadinessItem(
            id = "phone",
            title = "Phone",
            subtitle = "Places confirmed calls and checks dual-SIM/call state.",
            icon = Icons.Outlined.Phone,
            isReady = phoneGranted,
            actionLabel = if (phoneGranted) "Permission On" else "Allow Phone Access",
            onAction = if (phoneGranted) ({ openAppDetails(context) }) else onRequestPhone
        ),
        ReadinessItem(
            id = "exact_alarm",
            title = "Exact Alarm",
            subtitle = "Fires scheduled reminders and morning summaries on time.",
            icon = Icons.Outlined.Alarm,
            isReady = exactAlarmGranted,
            actionLabel = if (exactAlarmGranted) "Exact Alarm On" else "Allow Exact Alarms",
            onAction = { openExactAlarmSettings(context) }
        ),
        ReadinessItem(
            id = "battery",
            title = "Battery",
            subtitle = "Prevents HyperOS/Android from stopping Kairos during reminders or active tasks.",
            icon = Icons.Outlined.BatterySaver,
            isReady = batteryExempt,
            actionLabel = if (batteryExempt) "Unrestricted" else "Exempt Battery Optimization",
            onAction = { openBatteryExemption(context) }
        )
    )
}

private fun buildExtraReadinessItems(
    context: Context,
    onRequestSms: () -> Unit
): List<ReadinessItem> {
    val smsGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
    return listOf(
        ReadinessItem(
            id = "sms",
            title = "Direct SMS (SEND_SMS)",
            subtitle = "Optional — lets Kairos send confirmed SMS messages directly.",
            icon = Icons.Outlined.Sms,
            isReady = smsGranted,
            actionLabel = if (smsGranted) "Permission On" else "Allow SMS",
            onAction = if (smsGranted) ({ openAppDetails(context) }) else onRequestSms
        ),
        ReadinessItem(
            id = "autostart",
            title = "HyperOS Autostart",
            subtitle = "Lets Kairos restore scheduled reminders after reboot.",
            icon = Icons.Outlined.RocketLaunch,
            isReady = false,
            actionLabel = "Open Autostart / App Info",
            onAction = { openHyperOsAutostart(context) }
        ),
        ReadinessItem(
            id = "appinfo",
            title = "App Info (Allow Restricted Settings)",
            subtitle = "Unlocks Accessibility on sideloaded APKs in Android 13+ / HyperOS.",
            icon = Icons.Outlined.SettingsApplications,
            isReady = false,
            actionLabel = "Open App Info",
            onAction = { openAppDetails(context) }
        )
    )
}

private fun isExactAlarmAllowed(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        am?.canScheduleExactAlarms() == true
    } else {
        true
    }
}

private fun openExactAlarmSettings(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        if (safeStart(context, intent)) return
    }
    openAppDetails(context)
}

private fun isAccessibilityConfigured(context: Context): Boolean = runCatching {
    val enabled = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ).orEmpty()
    enabled.contains(context.packageName, ignoreCase = true)
}.getOrDefault(false)

private fun openBatteryExemption(context: Context) {
    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
        data = Uri.parse("package:${context.packageName}")
    }
    if (!safeStart(context, intent)) {
        safeStart(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }
}

private fun openOverlaySettings(context: Context) {
    val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
        data = Uri.parse("package:${context.packageName}")
    }
    if (!safeStart(context, intent)) openAppDetails(context)
}

private fun openHyperOsAutostart(context: Context) {
    val candidates = listOf(
        Intent().setComponent(
            ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            )
        ),
        Intent().setComponent(
            ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.permissions.PermissionsEditorActivity"
            )
        ).putExtra("extra_pkgname", context.packageName)
    )
    val launched = candidates.any { safeStart(context, it) }
    if (!launched) {
        DebugLog.info("Readiness", "HyperOS autostart intent unavailable, falling back to App Info")
        openAppDetails(context)
    }
}

private fun openAppDetails(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.parse("package:${context.packageName}")
    }
    safeStart(context, intent)
}

private fun safeStart(context: Context, intent: Intent): Boolean = runCatching {
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
    true
}.getOrElse {
    DebugLog.warn("Readiness", "Could not open ${intent.action ?: intent.component}: ${it.message}")
    false
}
