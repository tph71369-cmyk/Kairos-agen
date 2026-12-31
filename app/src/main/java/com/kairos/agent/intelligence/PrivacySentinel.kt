package com.kairos.agent.intelligence

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.kairos.agent.core.KairosSensorSessionState
import com.kairos.agent.core.KairosSensorStatus
import com.kairos.agent.core.KairosServiceId
import com.kairos.agent.core.KairosServiceRegistry
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.core.ServiceLifecycleState
import com.kairos.agent.core.ServiceRegistryEntry
import com.kairos.agent.core.UsageAccessHelper
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.NotificationHub
import com.kairos.agent.service.AgentForegroundService
import com.kairos.agent.skills.FrontGestureWatcher
import com.kairos.agent.skills.StudyDnsFirewallService
import com.kairos.agent.ui.LiveAssistantOverlayService

enum class PermissionState(val label: String) {
    GRANTED("Granted"),
    DENIED("Denied"),
    SPECIAL_ENABLED("Enabled"),
    SPECIAL_DISABLED("Disabled"),
    NOT_DECLARED("Not declared"),
    NOT_APPLICABLE("Not required")
}

enum class PermissionCategory(val label: String) {
    SENSORS("Sensors"),
    DEVICE_ACCESS("Device Access"),
    COMMUNICATION("Communication"),
    SYSTEM("System & Background"),
    NETWORK("Network & VPN")
}

enum class SettingsDestination(val label: String) {
    APP_DETAILS("App Permissions"),
    ACCESSIBILITY("Accessibility Settings"),
    NOTIFICATION_LISTENER("Notification Access"),
    USAGE_ACCESS("Usage Access"),
    OVERLAY("Display Over Apps"),
    BATTERY_OPTIMIZATION("Battery Optimization"),
    EXACT_ALARM("Alarms & Reminders"),
    VPN_SETTINGS("VPN Settings"),
    SYSTEM_PRIVACY("Android Privacy"),
    KAIROS_PRIVACY_SETTINGS("Kairos Settings")
}

data class PermissionAuditItem(
    val id: String,
    val name: String,
    val manifestPermission: String,
    val category: PermissionCategory,
    val state: PermissionState,
    val whyNeeded: String,
    val dependentFeatures: String,
    val settingsHint: String,
    val destination: SettingsDestination,
    val isDeclared: Boolean,
    val runtimeRequestable: Boolean = false
)

enum class ServiceState(val label: String) {
    ACTIVE("Active"),
    INACTIVE("Inactive"),
    PERMISSION_REQUIRED("Permission required"),
    RESTRICTED_BY_ANDROID("Restricted by Android"),
    NOT_AVAILABLE("Not available")
}

data class ServiceAuditItem(
    val id: String,
    val name: String,
    val componentClass: String,
    val state: ServiceState,
    val lifecycleState: ServiceLifecycleState = ServiceLifecycleState.UNKNOWN,
    val lastLifecycleEvent: String = "No lifecycle callback received yet",
    val lastHeartbeatMs: Long = 0L,
    val lastSuccessfulOperation: String = "None recorded",
    val failureReason: String? = null,
    val restartCount: Int = 0,
    val statusDetail: String,
    val dependentFeatures: String,
    val destination: SettingsDestination? = null
)

enum class PrivacySignalSource(val label: String) {
    ANDROID_SYSTEM("Android OS"),
    KAIROS_RUNTIME("Kairos Runtime"),
    OS_RESTRICTED("OS Restricted")
}

data class PrivacyActivityItem(
    val id: String,
    val title: String,
    val value: String,
    val detail: String,
    val source: PrivacySignalSource,
    val isActiveNow: Boolean = false,
    val actionDestination: SettingsDestination? = null,
    val actionLabel: String? = null
)

data class SettingsLaunchResult(
    val opened: Boolean,
    val usedFallback: Boolean,
    val resolvedAction: String?,
    val attemptedActions: List<String>,
    val message: String
)

data class PrivacyDisclosureSection(
    val title: String,
    val body: String,
    val staysLocal: Boolean
)

data class PrivacySentinelSnapshot(
    val checkedAtMs: Long,
    val permissions: List<PermissionAuditItem>,
    val services: List<ServiceAuditItem>,
    val activitySignals: List<PrivacyActivityItem>,
    val disclosures: List<PrivacyDisclosureSection>,
    val localOnlyModeEnabled: Boolean,
    val configuredCloudProviders: List<String>,
    val grantedOrEnabledCount: Int,
    val declaredActionableCount: Int,
    val activeServicesCount: Int
)

/**
 * Snapshot of real system states injected into the pure audit builder for deterministic unit tests.
 */
data class SentinelSystemInputs(
    val declaredPermissions: Set<String>,
    val runtimeGranted: Map<String, Boolean>,
    val notificationsEnabled: Boolean,
    val overlayGranted: Boolean,
    val usageAccessGranted: Boolean,
    val batteryOptimizationIgnored: Boolean,
    val exactAlarmAllowed: Boolean,
    val vpnPrepared: Boolean,
    val vpnTransportActive: Boolean,
    val accessibilitySettingEnabled: Boolean,
    val accessibilityBound: Boolean,
    val notificationListenerSettingEnabled: Boolean,
    val notificationListenerBound: Boolean,
    val agentServiceRunning: Boolean,
    val overlayServiceRunning: Boolean,
    val firewallServiceActive: Boolean,
    val cameraServiceRunning: Boolean,
    val memoryJobScheduled: Boolean,
    val localOnlyModeEnabled: Boolean,
    val configuredCloudProviders: List<String>,
    val registryEntries: Map<KairosServiceId, ServiceRegistryEntry> = emptyMap(),
    val kairosSensorStatus: KairosSensorStatus = KairosSensorStatus(),
    val checkedAtMs: Long = System.currentTimeMillis()
)

/**
 * Real-time read-only privacy and device-access auditor for Kairos.
 *
 * Reads actual Android PackageManager, AppOpsManager, PowerManager, AlarmManager,
 * ConnectivityManager, JobScheduler, and live service state flows. Never fakes statuses,
 * never revokes user-granted permissions, and never logs API keys or personal usage data.
 */
class PrivacySentinel(private val context: Context? = null) {

    fun inspect(settings: KairosSettings = KairosSettings()): PrivacySentinelSnapshot {
        val ctx = context?.applicationContext
            ?: return evaluate(
                SentinelSystemInputs(
                    declaredPermissions = emptySet(),
                    runtimeGranted = emptyMap(),
                    notificationsEnabled = false,
                    overlayGranted = false,
                    usageAccessGranted = false,
                    batteryOptimizationIgnored = false,
                    exactAlarmAllowed = false,
                    vpnPrepared = false,
                    vpnTransportActive = false,
                    accessibilitySettingEnabled = false,
                    accessibilityBound = false,
                    notificationListenerSettingEnabled = false,
                    notificationListenerBound = false,
                    agentServiceRunning = false,
                    overlayServiceRunning = false,
                    firewallServiceActive = false,
                    cameraServiceRunning = false,
                    memoryJobScheduled = false,
                    localOnlyModeEnabled = settings.localOnlyMode,
                    configuredCloudProviders = configuredProviderNames(settings)
                )
            )

        val pkgInfo = runCatching {
            @Suppress("DEPRECATION")
            ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS)
        }.getOrNull()
        val declared = pkgInfo?.requestedPermissions?.toSet().orEmpty()

        fun isGranted(perm: String): Boolean =
            ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED

        val runtimeMap = mapOf(
            Manifest.permission.RECORD_AUDIO to isGranted(Manifest.permission.RECORD_AUDIO),
            Manifest.permission.CAMERA to isGranted(Manifest.permission.CAMERA),
            Manifest.permission.ACCESS_FINE_LOCATION to isGranted(Manifest.permission.ACCESS_FINE_LOCATION),
            Manifest.permission.ACCESS_COARSE_LOCATION to isGranted(Manifest.permission.ACCESS_COARSE_LOCATION),
            Manifest.permission.POST_NOTIFICATIONS to (
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) isGranted(Manifest.permission.POST_NOTIFICATIONS)
                else true
            ),
            Manifest.permission.READ_CALENDAR to isGranted(Manifest.permission.READ_CALENDAR),
            Manifest.permission.WRITE_CALENDAR to isGranted(Manifest.permission.WRITE_CALENDAR),
            Manifest.permission.READ_CONTACTS to isGranted(Manifest.permission.READ_CONTACTS),
            Manifest.permission.SEND_SMS to isGranted(Manifest.permission.SEND_SMS),
            Manifest.permission.CALL_PHONE to isGranted(Manifest.permission.CALL_PHONE),
            Manifest.permission.READ_PHONE_STATE to isGranted(Manifest.permission.READ_PHONE_STATE),
            Manifest.permission.ANSWER_PHONE_CALLS to isGranted(Manifest.permission.ANSWER_PHONE_CALLS)
        )

        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val notifsEnabled = nm?.areNotificationsEnabled() ?: false
        val overlayOk = runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)
        val usageOk = UsageAccessHelper.isUsageAccessGranted(ctx)
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryIgnored = pm?.isIgnoringBatteryOptimizations(ctx.packageName) ?: false
        val exactAlarmOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            am?.canScheduleExactAlarms() ?: false
        } else {
            true
        }
        val vpnPrepared = runCatching { VpnService.prepare(ctx) == null }.getOrDefault(false)
        val vpnTransportActive = runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork
            val caps = net?.let { cm.getNetworkCapabilities(it) }
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }.getOrDefault(false)

        val a11ySetting = isServiceListedInSecureSetting(
            ctx,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ComponentName(ctx, AgentAccessibilityService::class.java)
        )
        val notifListenerSetting = isServiceListedInSecureSetting(
            ctx,
            "enabled_notification_listeners",
            ComponentName(ctx, NotificationHub::class.java)
        )

        val scheduler = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
        val memoryJobScheduled = runCatching { scheduler?.getPendingJob(MEMORY_JOB_ID) != null }.getOrDefault(false)

        return evaluate(
            SentinelSystemInputs(
                declaredPermissions = declared,
                runtimeGranted = runtimeMap,
                notificationsEnabled = notifsEnabled,
                overlayGranted = overlayOk,
                usageAccessGranted = usageOk,
                batteryOptimizationIgnored = batteryIgnored,
                exactAlarmAllowed = exactAlarmOk,
                vpnPrepared = vpnPrepared,
                vpnTransportActive = vpnTransportActive,
                accessibilitySettingEnabled = a11ySetting,
                accessibilityBound = AgentAccessibilityService.isConnected.value,
                notificationListenerSettingEnabled = notifListenerSetting,
                notificationListenerBound = NotificationHub.isConnected.value,
                agentServiceRunning = AgentForegroundService.isServiceRunning.value,
                overlayServiceRunning = LiveAssistantOverlayService.isServiceRunning.value,
                firewallServiceActive = StudyDnsFirewallService.state.value.active,
                cameraServiceRunning = FrontGestureWatcher.isCameraForegroundServiceActive(),
                memoryJobScheduled = memoryJobScheduled,
                localOnlyModeEnabled = settings.localOnlyMode,
                configuredCloudProviders = configuredProviderNames(settings),
                registryEntries = KairosServiceRegistry.snapshot().associateBy { it.serviceId },
                kairosSensorStatus = KairosServiceRegistry.sensorStatus.value
            )
        )
    }

    companion object {
        private const val MEMORY_JOB_ID = 4201

        /** Returns only provider names (never API key values or lengths). */
        fun configuredProviderNames(settings: KairosSettings): List<String> = buildList {
            if (settings.geminiApiKey.isNotBlank()) add("Gemini")
            if (settings.groqApiKey.isNotBlank()) add("Groq")
            if (settings.openRouterApiKey.isNotBlank()) add("OpenRouter")
            if (settings.localLlmEnabled) add("Local Loopback LLM")
        }

        fun evaluate(inputs: SentinelSystemInputs): PrivacySentinelSnapshot {
            fun runtimeItem(
                id: String,
                name: String,
                perm: String,
                category: PermissionCategory,
                why: String,
                features: String,
                hint: String
            ): PermissionAuditItem {
                val declared = inputs.declaredPermissions.contains(perm)
                val state = when {
                    !declared -> PermissionState.NOT_DECLARED
                    inputs.runtimeGranted[perm] == true -> PermissionState.GRANTED
                    else -> PermissionState.DENIED
                }
                return PermissionAuditItem(
                    id = id,
                    name = name,
                    manifestPermission = perm,
                    category = category,
                    state = state,
                    whyNeeded = why,
                    dependentFeatures = features,
                    settingsHint = hint,
                    destination = SettingsDestination.APP_DETAILS,
                    isDeclared = declared,
                    runtimeRequestable = declared
                )
            }

            val locationDeclared =
                inputs.declaredPermissions.contains(Manifest.permission.ACCESS_FINE_LOCATION) ||
                    inputs.declaredPermissions.contains(Manifest.permission.ACCESS_COARSE_LOCATION)
            val locationGranted =
                inputs.runtimeGranted[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                    inputs.runtimeGranted[Manifest.permission.ACCESS_COARSE_LOCATION] == true

            val permissions = listOf(
                runtimeItem(
                    id = "microphone",
                    name = "Microphone",
                    perm = Manifest.permission.RECORD_AUDIO,
                    category = PermissionCategory.SENSORS,
                    why = "Captures voice commands and wake-word audio only when listening is active.",
                    features = "Voice assistant, wake word, speech-to-text",
                    hint = "App Permissions → Microphone"
                ),
                runtimeItem(
                    id = "camera",
                    name = "Camera",
                    perm = Manifest.permission.CAMERA,
                    category = PermissionCategory.SENSORS,
                    why = "Processes optional on-device hand/eye gestures and guardian monitoring.",
                    features = "Hand & eye gestures, Camera Guard",
                    hint = "App Permissions → Camera"
                ),
                PermissionAuditItem(
                    id = "location",
                    name = "Location",
                    manifestPermission = "ACCESS_FINE_LOCATION / ACCESS_COARSE_LOCATION",
                    category = PermissionCategory.SENSORS,
                    state = if (!locationDeclared) PermissionState.NOT_DECLARED else if (locationGranted) PermissionState.GRANTED else PermissionState.DENIED,
                    whyNeeded = if (!locationDeclared) "Not requested or declared by Kairos." else "Optional location-aware tools.",
                    dependentFeatures = if (!locationDeclared) "None" else "Weather / location context",
                    settingsHint = if (!locationDeclared) "No action needed — not used by Kairos" else "App Permissions → Location",
                    destination = SettingsDestination.APP_DETAILS,
                    isDeclared = locationDeclared
                ),
                PermissionAuditItem(
                    id = "notifications",
                    name = "Notifications",
                    manifestPermission = Manifest.permission.POST_NOTIFICATIONS,
                    category = PermissionCategory.SYSTEM,
                    state = if (inputs.notificationsEnabled) PermissionState.GRANTED else PermissionState.DENIED,
                    whyNeeded = "Displays foreground service controls, reminders, and study alerts.",
                    dependentFeatures = "Voice service, timers, routine reminders, Study Companion",
                    settingsHint = "App Settings → Notifications",
                    destination = SettingsDestination.APP_DETAILS,
                    isDeclared = inputs.declaredPermissions.contains(Manifest.permission.POST_NOTIFICATIONS),
                    runtimeRequestable = true
                ),
                PermissionAuditItem(
                    id = "accessibility",
                    name = "Accessibility Service",
                    manifestPermission = "BIND_ACCESSIBILITY_SERVICE",
                    category = PermissionCategory.DEVICE_ACCESS,
                    state = if (inputs.accessibilityBound || inputs.accessibilitySettingEnabled) PermissionState.SPECIAL_ENABLED else PermissionState.SPECIAL_DISABLED,
                    whyNeeded = "Reads visible UI trees (excluding redacted banking/password screens) and executes requested actions.",
                    dependentFeatures = "Screen automation, App Blocking, Teach Mode, Distraction Monitor",
                    settingsHint = "Accessibility → Installed Apps → Kairos",
                    destination = SettingsDestination.ACCESSIBILITY,
                    isDeclared = true
                ),
                PermissionAuditItem(
                    id = "notification_listener",
                    name = "Notification Access",
                    manifestPermission = "BIND_NOTIFICATION_LISTENER_SERVICE",
                    category = PermissionCategory.DEVICE_ACCESS,
                    state = if (inputs.notificationListenerBound || inputs.notificationListenerSettingEnabled) PermissionState.SPECIAL_ENABLED else PermissionState.SPECIAL_DISABLED,
                    whyNeeded = "Reads and triages incoming notifications locally during focus sessions.",
                    dependentFeatures = "Notification Hub, Focus triage",
                    settingsHint = "Special App Access → Notification Access → Kairos",
                    destination = SettingsDestination.NOTIFICATION_LISTENER,
                    isDeclared = true
                ),
                PermissionAuditItem(
                    id = "overlay",
                    name = "Display Over Other Apps",
                    manifestPermission = Manifest.permission.SYSTEM_ALERT_WINDOW,
                    category = PermissionCategory.DEVICE_ACCESS,
                    state = if (inputs.overlayGranted) PermissionState.SPECIAL_ENABLED else PermissionState.SPECIAL_DISABLED,
                    whyNeeded = "Shows the floating Kairos assistant bubble and live control pill.",
                    dependentFeatures = "Floating Assistant Overlay, quick stop control",
                    settingsHint = "Special App Access → Display over other apps",
                    destination = SettingsDestination.OVERLAY,
                    isDeclared = inputs.declaredPermissions.contains(Manifest.permission.SYSTEM_ALERT_WINDOW)
                ),
                PermissionAuditItem(
                    id = "usage_access",
                    name = "Usage Access",
                    manifestPermission = Manifest.permission.PACKAGE_USAGE_STATS,
                    category = PermissionCategory.DEVICE_ACCESS,
                    state = if (inputs.usageAccessGranted) PermissionState.SPECIAL_ENABLED else PermissionState.SPECIAL_DISABLED,
                    whyNeeded = "Optional access used strictly on-device by Time Archaeologist for app timelines.",
                    dependentFeatures = "Time Archaeologist (full device history)",
                    settingsHint = "Special App Access → Usage Access → Kairos",
                    destination = SettingsDestination.USAGE_ACCESS,
                    isDeclared = inputs.declaredPermissions.contains(Manifest.permission.PACKAGE_USAGE_STATS)
                ),
                PermissionAuditItem(
                    id = "vpn",
                    name = "Local DNS VPN",
                    manifestPermission = "BIND_VPN_SERVICE",
                    category = PermissionCategory.NETWORK,
                    state = if (inputs.vpnPrepared || inputs.firewallServiceActive) PermissionState.SPECIAL_ENABLED else PermissionState.SPECIAL_DISABLED,
                    whyNeeded = "Enables on-device DNS filtering for blocked websites and study allowlists.",
                    dependentFeatures = "Study DNS Firewall, Website Policy",
                    settingsHint = "Settings → Network → VPN",
                    destination = SettingsDestination.VPN_SETTINGS,
                    isDeclared = true
                ),
                PermissionAuditItem(
                    id = "battery_opt",
                    name = "Battery Optimization Exemption",
                    manifestPermission = Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    category = PermissionCategory.SYSTEM,
                    state = if (inputs.batteryOptimizationIgnored) PermissionState.SPECIAL_ENABLED else PermissionState.SPECIAL_DISABLED,
                    whyNeeded = "Prevents aggressive OS killing of timers, alarms, and active voice services.",
                    dependentFeatures = "Always-on voice, Study timer, Night Shield, Routines",
                    settingsHint = "Battery → Unrestricted / Ignore optimization",
                    destination = SettingsDestination.BATTERY_OPTIMIZATION,
                    isDeclared = inputs.declaredPermissions.contains(Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                ),
                PermissionAuditItem(
                    id = "exact_alarm",
                    name = "Exact Alarms & Reminders",
                    manifestPermission = Manifest.permission.SCHEDULE_EXACT_ALARM,
                    category = PermissionCategory.SYSTEM,
                    state = if (inputs.exactAlarmAllowed) PermissionState.SPECIAL_ENABLED else PermissionState.SPECIAL_DISABLED,
                    whyNeeded = "Fires morning wake alarms, task reminders, and Night Shield curfew transitions on time.",
                    dependentFeatures = "Routines, Morning Wakeup, Task reminders, Night Shield",
                    settingsHint = "Special App Access → Alarms & reminders",
                    destination = SettingsDestination.EXACT_ALARM,
                    isDeclared = inputs.declaredPermissions.contains(Manifest.permission.SCHEDULE_EXACT_ALARM)
                ),
                runtimeItem(
                    id = "read_calendar",
                    name = "Calendar (Read)",
                    perm = Manifest.permission.READ_CALENDAR,
                    category = PermissionCategory.COMMUNICATION,
                    why = "Reads upcoming events for Daily Planner and morning briefings when enabled.",
                    features = "Calendar Study Sync, Morning Brief, Daily Planner",
                    hint = "App Permissions → Calendar"
                ),
                runtimeItem(
                    id = "write_calendar",
                    name = "Calendar (Write)",
                    perm = Manifest.permission.WRITE_CALENDAR,
                    category = PermissionCategory.COMMUNICATION,
                    why = "Adds study blocks or reminders to your calendar only when requested.",
                    features = "Calendar Study Sync",
                    hint = "App Permissions → Calendar"
                ),
                runtimeItem(
                    id = "contacts",
                    name = "Contacts",
                    perm = Manifest.permission.READ_CONTACTS,
                    category = PermissionCategory.COMMUNICATION,
                    why = "Resolves spoken contact names before placing calls or drafting messages.",
                    features = "Voice calling & messaging commands",
                    hint = "App Permissions → Contacts"
                ),
                runtimeItem(
                    id = "sms",
                    name = "SMS",
                    perm = Manifest.permission.SEND_SMS,
                    category = PermissionCategory.COMMUNICATION,
                    why = "Sends SMS messages only when explicitly triggered by the user.",
                    features = "Voice/command SMS sending",
                    hint = "App Permissions → SMS"
                ),
                runtimeItem(
                    id = "call_phone",
                    name = "Phone (Call)",
                    perm = Manifest.permission.CALL_PHONE,
                    category = PermissionCategory.COMMUNICATION,
                    why = "Places phone calls only on explicit user command.",
                    features = "Call actions",
                    hint = "App Permissions → Phone"
                ),
                runtimeItem(
                    id = "phone_state",
                    name = "Phone State",
                    perm = Manifest.permission.READ_PHONE_STATE,
                    category = PermissionCategory.COMMUNICATION,
                    why = "Detects active call state so the voice listener pauses cleanly during calls.",
                    features = "Call handling, mic audio coexistence",
                    hint = "App Permissions → Phone"
                ),
                runtimeItem(
                    id = "answer_calls",
                    name = "Answer Phone Calls",
                    perm = Manifest.permission.ANSWER_PHONE_CALLS,
                    category = PermissionCategory.COMMUNICATION,
                    why = "Answers incoming calls on explicit voice command.",
                    features = "Hands-free call control",
                    hint = "App Permissions → Phone"
                )
            )

            val micGranted = inputs.runtimeGranted[Manifest.permission.RECORD_AUDIO] == true
            val camGranted = inputs.runtimeGranted[Manifest.permission.CAMERA] == true

            val a11yServiceState = when {
                inputs.accessibilityBound -> ServiceState.ACTIVE
                inputs.accessibilitySettingEnabled -> ServiceState.RESTRICTED_BY_ANDROID
                else -> ServiceState.PERMISSION_REQUIRED
            }
            val a11yServiceDetail = when (a11yServiceState) {
                ServiceState.ACTIVE -> "Bound and receiving accessibility events."
                ServiceState.RESTRICTED_BY_ANDROID -> "Enabled in Settings, but not currently bound (check OEM restrictions or restart service)."
                else -> "Enable Kairos in Android Accessibility Settings to activate."
            }

            val notifServiceState = when {
                inputs.notificationListenerBound -> ServiceState.ACTIVE
                inputs.notificationListenerSettingEnabled -> ServiceState.RESTRICTED_BY_ANDROID
                else -> ServiceState.PERMISSION_REQUIRED
            }
            val notifServiceDetail = when (notifServiceState) {
                ServiceState.ACTIVE -> "Bound and triaging notifications locally."
                ServiceState.RESTRICTED_BY_ANDROID -> "Enabled in Settings, but not currently bound by Android."
                else -> "Grant Notification Access in Settings to enable local notification triage."
            }

            val regMap = inputs.registryEntries
            fun regFor(id: KairosServiceId): ServiceRegistryEntry =
                regMap[id]?.let { KairosServiceRegistry.effectiveEntry(it, inputs.checkedAtMs) }
                    ?: ServiceRegistryEntry(serviceId = id)

            val agentReg = regFor(KairosServiceId.AGENT_FGS)
            val a11yReg = regFor(KairosServiceId.ACCESSIBILITY)
            val notifReg = regFor(KairosServiceId.NOTIFICATION_HUB)
            val overlayReg = regFor(KairosServiceId.OVERLAY)
            val firewallReg = regFor(KairosServiceId.DNS_FIREWALL)
            val cameraReg = regFor(KairosServiceId.CAMERA_GUARD)
            val memoryReg = regFor(KairosServiceId.MEMORY_JOB)

            val services = listOf(
                ServiceAuditItem(
                    id = "agent_fgs",
                    name = "AgentForegroundService",
                    componentClass = "com.kairos.agent.service.AgentForegroundService",
                    state = when {
                        inputs.agentServiceRunning || agentReg.state == ServiceLifecycleState.STARTED -> ServiceState.ACTIVE
                        agentReg.state == ServiceLifecycleState.STALE -> ServiceState.RESTRICTED_BY_ANDROID
                        !micGranted -> ServiceState.PERMISSION_REQUIRED
                        else -> ServiceState.INACTIVE
                    },
                    lifecycleState = agentReg.state,
                    lastLifecycleEvent = agentReg.lastLifecycleEvent,
                    lastHeartbeatMs = agentReg.lastHeartbeatMs,
                    lastSuccessfulOperation = agentReg.lastSuccessfulOperation,
                    failureReason = agentReg.failureReason,
                    restartCount = agentReg.restartCount,
                    statusDetail = when {
                        agentReg.state == ServiceLifecycleState.STALE -> "Heartbeat expired while marked STARTED — check OEM battery killer."
                        inputs.agentServiceRunning -> "Running in foreground (voice/projection controller)."
                        !micGranted -> "Microphone permission required to start listening."
                        else -> "Standby — not currently running."
                    },
                    dependentFeatures = "Always-on voice assistant, MediaProjection mirror",
                    destination = SettingsDestination.APP_DETAILS
                ),
                ServiceAuditItem(
                    id = "a11y_service",
                    name = "AgentAccessibilityService",
                    componentClass = "com.kairos.agent.device.AgentAccessibilityService",
                    state = a11yServiceState,
                    lifecycleState = a11yReg.state,
                    lastLifecycleEvent = a11yReg.lastLifecycleEvent,
                    lastHeartbeatMs = a11yReg.lastHeartbeatMs,
                    lastSuccessfulOperation = a11yReg.lastSuccessfulOperation,
                    failureReason = a11yReg.failureReason,
                    restartCount = a11yReg.restartCount,
                    statusDetail = a11yServiceDetail,
                    dependentFeatures = "Screen reading, automation, App Blocking, Teach Mode",
                    destination = SettingsDestination.ACCESSIBILITY
                ),
                ServiceAuditItem(
                    id = "notification_hub",
                    name = "NotificationHub",
                    componentClass = "com.kairos.agent.device.NotificationHub",
                    state = notifServiceState,
                    lifecycleState = notifReg.state,
                    lastLifecycleEvent = notifReg.lastLifecycleEvent,
                    lastHeartbeatMs = notifReg.lastHeartbeatMs,
                    lastSuccessfulOperation = notifReg.lastSuccessfulOperation,
                    failureReason = notifReg.failureReason,
                    restartCount = notifReg.restartCount,
                    statusDetail = notifServiceDetail,
                    dependentFeatures = "Focus notification triage",
                    destination = SettingsDestination.NOTIFICATION_LISTENER
                ),
                ServiceAuditItem(
                    id = "overlay_service",
                    name = "LiveAssistantOverlayService",
                    componentClass = "com.kairos.agent.ui.LiveAssistantOverlayService",
                    state = when {
                        inputs.overlayServiceRunning || overlayReg.state == ServiceLifecycleState.STARTED -> ServiceState.ACTIVE
                        !inputs.overlayGranted -> ServiceState.PERMISSION_REQUIRED
                        else -> ServiceState.INACTIVE
                    },
                    lifecycleState = overlayReg.state,
                    lastLifecycleEvent = overlayReg.lastLifecycleEvent,
                    lastHeartbeatMs = overlayReg.lastHeartbeatMs,
                    lastSuccessfulOperation = overlayReg.lastSuccessfulOperation,
                    failureReason = overlayReg.failureReason,
                    restartCount = overlayReg.restartCount,
                    statusDetail = when {
                        inputs.overlayServiceRunning -> "Floating overlay service running."
                        !inputs.overlayGranted -> "Display Over Other Apps permission required."
                        else -> "Standby — floating bubble is currently closed."
                    },
                    dependentFeatures = "Floating assistant bubble & quick controls",
                    destination = SettingsDestination.OVERLAY
                ),
                ServiceAuditItem(
                    id = "dns_firewall",
                    name = "StudyDnsFirewallService",
                    componentClass = "com.kairos.agent.skills.StudyDnsFirewallService",
                    state = when {
                        inputs.firewallServiceActive || firewallReg.state == ServiceLifecycleState.STARTED -> ServiceState.ACTIVE
                        !inputs.vpnPrepared || firewallReg.state == ServiceLifecycleState.PERMISSION_REQUIRED -> ServiceState.PERMISSION_REQUIRED
                        else -> ServiceState.INACTIVE
                    },
                    lifecycleState = firewallReg.state,
                    lastLifecycleEvent = firewallReg.lastLifecycleEvent,
                    lastHeartbeatMs = firewallReg.lastHeartbeatMs,
                    lastSuccessfulOperation = firewallReg.lastSuccessfulOperation,
                    failureReason = firewallReg.failureReason,
                    restartCount = firewallReg.restartCount,
                    statusDetail = when {
                        inputs.firewallServiceActive -> "Local DNS VPN tunnel active."
                        !inputs.vpnPrepared -> "VPN consent required before enabling Study DNS Firewall."
                        else -> "VPN prepared but firewall is currently off."
                    },
                    dependentFeatures = "Website blocking & study allowlist",
                    destination = SettingsDestination.VPN_SETTINGS
                ),
                ServiceAuditItem(
                    id = "camera_guard",
                    name = "CameraGuardForegroundService",
                    componentClass = "com.kairos.agent.skills.CameraGuardForegroundService",
                    state = when {
                        inputs.cameraServiceRunning || cameraReg.state == ServiceLifecycleState.STARTED -> ServiceState.ACTIVE
                        !camGranted || cameraReg.state == ServiceLifecycleState.PERMISSION_REQUIRED -> ServiceState.PERMISSION_REQUIRED
                        else -> ServiceState.INACTIVE
                    },
                    lifecycleState = cameraReg.state,
                    lastLifecycleEvent = cameraReg.lastLifecycleEvent,
                    lastHeartbeatMs = cameraReg.lastHeartbeatMs,
                    lastSuccessfulOperation = cameraReg.lastSuccessfulOperation,
                    failureReason = cameraReg.failureReason,
                    restartCount = cameraReg.restartCount,
                    statusDetail = when {
                        inputs.cameraServiceRunning -> "Front camera gesture/guardian pipeline active."
                        !camGranted -> "Camera permission required."
                        else -> "Standby — gesture camera pipeline is off."
                    },
                    dependentFeatures = "Hand/eye gestures, Always-On Guardian",
                    destination = SettingsDestination.APP_DETAILS
                ),
                ServiceAuditItem(
                    id = "memory_job",
                    name = "MemoryConsolidationJobService",
                    componentClass = "com.kairos.agent.memory.MemoryConsolidationJobService",
                    state = if (memoryReg.state == ServiceLifecycleState.STARTED) ServiceState.ACTIVE else ServiceState.INACTIVE,
                    lifecycleState = memoryReg.state,
                    lastLifecycleEvent = memoryReg.lastLifecycleEvent,
                    lastHeartbeatMs = memoryReg.lastHeartbeatMs,
                    lastSuccessfulOperation = memoryReg.lastSuccessfulOperation,
                    failureReason = memoryReg.failureReason,
                    restartCount = memoryReg.restartCount,
                    statusDetail = when {
                        memoryReg.state == ServiceLifecycleState.STARTED -> "Nightly consolidation job currently executing."
                        inputs.memoryJobScheduled -> "Scheduled via JobScheduler (runs nightly while charging)."
                        else -> "Not currently scheduled."
                    },
                    dependentFeatures = "Nightly on-device memory consolidation",
                    destination = SettingsDestination.BATTERY_OPTIMIZATION
                ),
                ServiceAuditItem(
                    id = "quick_tiles",
                    name = "Quick Settings Tiles (4)",
                    componentClass = "TeachTileService · FocusTileService · BlockerTileService · GestureTileService",
                    state = ServiceState.NOT_AVAILABLE,
                    lifecycleState = ServiceLifecycleState.UNKNOWN,
                    lastLifecycleEvent = "Managed by Android System UI",
                    statusDetail = "On-demand system tiles managed by Android System UI — Android does not report live tile state here.",
                    dependentFeatures = "Quick Settings shortcuts"
                )
            )

            val ownMic = inputs.kairosSensorStatus.microphone
            val ownCam = inputs.kairosSensorStatus.camera
            val micActiveNow = inputs.agentServiceRunning ||
                ownMic.state == KairosSensorSessionState.ACTIVE ||
                ownMic.state == KairosSensorSessionState.RECORDING
            val camActiveNow = inputs.cameraServiceRunning ||
                ownCam.state == KairosSensorSessionState.ACTIVE ||
                ownCam.state == KairosSensorSessionState.RECORDING

            val activitySignals = listOf(
                PrivacyActivityItem(
                    id = "sig_a11y",
                    title = "Accessibility Service",
                    value = if (inputs.accessibilityBound) "Connected" else if (inputs.accessibilitySettingEnabled) "Enabled (Unbound)" else "Off",
                    detail = "Verified from AgentAccessibilityService binding and Android Secure Settings.",
                    source = PrivacySignalSource.KAIROS_RUNTIME,
                    isActiveNow = inputs.accessibilityBound
                ),
                PrivacyActivityItem(
                    id = "sig_vpn",
                    title = "VPN Transport",
                    value = if (inputs.vpnTransportActive || inputs.firewallServiceActive) "Active" else "Inactive",
                    detail = "Read from ConnectivityManager VPN capability and StudyDnsFirewallService state.",
                    source = PrivacySignalSource.ANDROID_SYSTEM,
                    isActiveNow = inputs.vpnTransportActive || inputs.firewallServiceActive
                ),
                PrivacyActivityItem(
                    id = "sig_notif",
                    title = "Notification Access",
                    value = if (inputs.notificationListenerBound) "Connected" else if (inputs.notificationListenerSettingEnabled) "Enabled (Unbound)" else "Off",
                    detail = "Read from NotificationHub binding and Android listener settings.",
                    source = PrivacySignalSource.KAIROS_RUNTIME,
                    isActiveNow = inputs.notificationListenerBound
                ),
                PrivacyActivityItem(
                    id = "sig_usage",
                    title = "Usage Access (PACKAGE_USAGE_STATS)",
                    value = if (inputs.usageAccessGranted) "Allowed" else "Not granted",
                    detail = "Verified live via AppOpsManager.OPSTR_GET_USAGE_STATS.",
                    source = PrivacySignalSource.ANDROID_SYSTEM,
                    isActiveNow = inputs.usageAccessGranted,
                    actionDestination = SettingsDestination.USAGE_ACCESS,
                    actionLabel = "Usage Access"
                ),
                PrivacyActivityItem(
                    id = "sig_mic_kairos",
                    title = "Kairos Microphone Session (Own App Only)",
                    value = "Perm: ${if (micGranted) "Granted" else "Denied"} · Session: ${if (micActiveNow && ownMic.state == KairosSensorSessionState.IDLE) "Active" else ownMic.state.label}",
                    detail = "Tracked strictly from Kairos's own voice service lifecycle (${ownMic.owner}). ${ownMic.detail}.",
                    source = PrivacySignalSource.KAIROS_RUNTIME,
                    isActiveNow = micActiveNow,
                    actionDestination = SettingsDestination.APP_DETAILS,
                    actionLabel = "App Permissions"
                ),
                PrivacyActivityItem(
                    id = "sig_cam_kairos",
                    title = "Kairos Camera Session (Own App Only)",
                    value = "Perm: ${if (camGranted) "Granted" else "Denied"} · Session: ${if (camActiveNow && ownCam.state == KairosSensorSessionState.IDLE) "Active" else ownCam.state.label}",
                    detail = "Tracked strictly from Kairos's own CameraGuard lifecycle (${ownCam.owner}). ${ownCam.detail}.",
                    source = PrivacySignalSource.KAIROS_RUNTIME,
                    isActiveNow = camActiveNow,
                    actionDestination = SettingsDestination.APP_DETAILS,
                    actionLabel = "App Permissions"
                ),
                PrivacyActivityItem(
                    id = "sig_os_history",
                    title = "Other Apps' Mic & Camera Access History",
                    value = "OS_RESTRICTED",
                    detail = "Kairos cannot retrieve complete system-wide microphone or camera access history through public Android APIs. Open Android Privacy Dashboard to review other apps' access.",
                    source = PrivacySignalSource.OS_RESTRICTED,
                    isActiveNow = false,
                    actionDestination = SettingsDestination.SYSTEM_PRIVACY,
                    actionLabel = "Open Privacy Dashboard"
                )
            )

            val providersLabel = if (inputs.configuredCloudProviders.isEmpty()) {
                "No cloud AI providers currently configured."
            } else {
                "Configured providers: ${inputs.configuredCloudProviders.joinToString(", ")}."
            }

            val disclosures = listOf(
                PrivacyDisclosureSection(
                    title = "What stays strictly on this device",
                    body = "UsageStats timelines, Distraction Monitor stats, Study sessions, Daily Planner items, Room/SQLite memory cards, local Wiki notes, DNS blocklists, and Privacy Sentinel snapshots are processed and stored locally.",
                    staysLocal = true
                ),
                PrivacyDisclosureSection(
                    title = "What may leave the device when you use cloud AI",
                    body = "When Local-Only Mode is OFF (currently ${if (inputs.localOnlyModeEnabled) "ON — cloud requests blocked" else "OFF"}), prompts, voice transcripts, or images you explicitly send to an AI provider are transmitted to that provider. $providersLabel Banking, wallet, password, and OTP text are redacted by PrivacyScreenGuard before logging or LLM calls where supported.",
                    staysLocal = false
                ),
                PrivacyDisclosureSection(
                    title = "What Kairos cannot inspect or guarantee",
                    body = "Kairos cannot read other apps' private sensor history or override Android OS privacy policies. No app can guarantee zero risk across external cloud providers you choose to enable.",
                    staysLocal = true
                ),
                PrivacyDisclosureSection(
                    title = "How to disable optional capabilities",
                    body = "Use the Android Settings shortcuts in this screen to turn off Usage Access, Accessibility, Notification Access, Overlay, Camera, Microphone, or VPN at any time. You can also toggle Local-Only Mode inside Kairos Settings.",
                    staysLocal = true
                )
            )

            val declaredActionable = permissions.filter { it.isDeclared }
            val grantedCount = declaredActionable.count {
                it.state == PermissionState.GRANTED || it.state == PermissionState.SPECIAL_ENABLED
            }
            val activeServices = services.count { it.state == ServiceState.ACTIVE }

            return PrivacySentinelSnapshot(
                checkedAtMs = inputs.checkedAtMs,
                permissions = permissions,
                services = services,
                activitySignals = activitySignals,
                disclosures = disclosures,
                localOnlyModeEnabled = inputs.localOnlyModeEnabled,
                configuredCloudProviders = inputs.configuredCloudProviders,
                grantedOrEnabledCount = grantedCount,
                declaredActionableCount = declaredActionable.size,
                activeServicesCount = activeServices
            )
        }

        const val ACTION_PRIVACY_DASHBOARD = "android.settings.PRIVACY_DASHBOARD"

        /**
         * Ordered intent candidate chain for each settings destination so OEMs/HyperOS/emulators
         * that omit a specific settings Activity fall back cleanly without crashing.
         */
        fun buildSettingsIntentCandidates(
            context: Context,
            destination: SettingsDestination
        ): List<Intent> {
            val pkgUri = Uri.parse("package:${context.packageName}")
            val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = pkgUri
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val genericSettings = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return when (destination) {
                SettingsDestination.APP_DETAILS -> listOf(appDetails, genericSettings)
                SettingsDestination.ACCESSIBILITY -> listOf(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    appDetails,
                    genericSettings
                )
                SettingsDestination.NOTIFICATION_LISTENER -> listOf(
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    appDetails,
                    genericSettings
                )
                SettingsDestination.USAGE_ACCESS -> listOf(
                    UsageAccessHelper.buildSettingsIntent().apply { data = pkgUri },
                    UsageAccessHelper.buildSettingsIntent(),
                    appDetails,
                    genericSettings
                )
                SettingsDestination.OVERLAY -> listOf(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    appDetails,
                    genericSettings
                )
                SettingsDestination.BATTERY_OPTIMIZATION -> listOf(
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    appDetails,
                    genericSettings
                )
                SettingsDestination.EXACT_ALARM -> buildList {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        add(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkgUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        add(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    add(appDetails)
                    add(genericSettings)
                }
                SettingsDestination.VPN_SETTINGS -> listOf(
                    Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    genericSettings
                )
                SettingsDestination.SYSTEM_PRIVACY -> buildList {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        add(Intent(ACTION_PRIVACY_DASHBOARD).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    add(Intent(Settings.ACTION_PRIVACY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    add(genericSettings)
                    add(appDetails)
                }
                SettingsDestination.KAIROS_PRIVACY_SETTINGS -> listOf(appDetails, genericSettings)
            }
        }

        fun buildSettingsIntent(context: Context, destination: SettingsDestination): Intent =
            buildSettingsIntentCandidates(context, destination).first()

        fun resolveFirstAvailableIntent(context: Context, destination: SettingsDestination): Intent? {
            val pm = context.packageManager
            return buildSettingsIntentCandidates(context, destination).firstOrNull { candidate ->
                runCatching { candidate.resolveActivity(pm) != null }.getOrDefault(false)
            }
        }

        fun openSettingsDestinationWithReport(
            context: Context,
            destination: SettingsDestination
        ): SettingsLaunchResult {
            val candidates = buildSettingsIntentCandidates(context, destination)
            val attempted = mutableListOf<String>()
            candidates.forEachIndexed { idx, intent ->
                val actionName = intent.action ?: intent.toString()
                attempted += actionName
                val launched = runCatching {
                    context.startActivity(intent)
                    true
                }.getOrDefault(false)
                if (launched) {
                    val usedFallback = idx > 0
                    val msg = if (usedFallback) {
                        "${destination.label} primary screen unavailable; opened fallback ($actionName). Changes refresh when you return."
                    } else {
                        "Opened ${destination.label}. Changes refresh automatically when you return."
                    }
                    return SettingsLaunchResult(
                        opened = true,
                        usedFallback = usedFallback,
                        resolvedAction = actionName,
                        attemptedActions = attempted,
                        message = msg
                    )
                }
            }
            return SettingsLaunchResult(
                opened = false,
                usedFallback = false,
                resolvedAction = null,
                attemptedActions = attempted,
                message = "No compatible Settings screen found for ${destination.label} on this device."
            )
        }

        fun openSettingsDestination(context: Context, destination: SettingsDestination): Boolean =
            openSettingsDestinationWithReport(context, destination).opened

        private fun isServiceListedInSecureSetting(
            context: Context,
            settingKey: String,
            component: ComponentName
        ): Boolean = runCatching {
            val raw = Settings.Secure.getString(context.contentResolver, settingKey) ?: return false
            val full = component.flattenToString()
            val short = component.flattenToShortString()
            raw.split(':').any { entry ->
                entry.equals(full, ignoreCase = true) || entry.equals(short, ignoreCase = true)
            }
        }.getOrDefault(false)
    }
}
