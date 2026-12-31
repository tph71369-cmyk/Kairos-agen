package com.kairos.agent.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class KairosServiceId(
    val displayName: String,
    val componentClass: String,
    val dependentFeatures: String,
    val defaultStaleThresholdMs: Long = 10L * 60L * 1_000L
) {
    AGENT_FGS(
        displayName = "AgentForegroundService",
        componentClass = "com.kairos.agent.service.AgentForegroundService",
        dependentFeatures = "Always-on voice assistant, MediaProjection mirror",
        defaultStaleThresholdMs = 3L * 60L * 1_000L
    ),
    ACCESSIBILITY(
        displayName = "AgentAccessibilityService",
        componentClass = "com.kairos.agent.device.AgentAccessibilityService",
        dependentFeatures = "Screen reading, automation, App Blocking, Teach Mode",
        defaultStaleThresholdMs = 30L * 60L * 1_000L
    ),
    NOTIFICATION_HUB(
        displayName = "NotificationHub",
        componentClass = "com.kairos.agent.device.NotificationHub",
        dependentFeatures = "Focus notification triage, media session tracking",
        defaultStaleThresholdMs = 60L * 60L * 1_000L
    ),
    OVERLAY(
        displayName = "LiveAssistantOverlayService",
        componentClass = "com.kairos.agent.ui.LiveAssistantOverlayService",
        dependentFeatures = "Floating assistant bubble & quick controls",
        defaultStaleThresholdMs = 15L * 60L * 1_000L
    ),
    DNS_FIREWALL(
        displayName = "StudyDnsFirewallService",
        componentClass = "com.kairos.agent.skills.StudyDnsFirewallService",
        dependentFeatures = "Local DNS website blocking & study allowlist",
        defaultStaleThresholdMs = 15L * 60L * 1_000L
    ),
    CAMERA_GUARD(
        displayName = "CameraGuardForegroundService",
        componentClass = "com.kairos.agent.skills.CameraGuardForegroundService",
        dependentFeatures = "Hand/eye gestures, Always-On Guardian",
        defaultStaleThresholdMs = 5L * 60L * 1_000L
    ),
    MEMORY_JOB(
        displayName = "MemoryConsolidationJobService",
        componentClass = "com.kairos.agent.memory.MemoryConsolidationJobService",
        dependentFeatures = "Nightly on-device memory consolidation",
        defaultStaleThresholdMs = 26L * 60L * 60L * 1_000L
    )
}

/**
 * Explicit lifecycle states reported by Kairos services themselves.
 * Services start as [UNKNOWN] until a real lifecycle callback runs; manifest registration
 * never causes a service to report as active.
 */
enum class ServiceLifecycleState(val label: String) {
    CREATED("Created"),
    STARTED("Started"),
    STOPPED("Stopped"),
    RESTARTING("Restarting"),
    STALE("Stale"),
    UNKNOWN("Unknown"),
    PERMISSION_REQUIRED("Permission required")
}

data class ServiceRegistryEntry(
    val serviceId: KairosServiceId,
    val state: ServiceLifecycleState = ServiceLifecycleState.UNKNOWN,
    val lastLifecycleEvent: String = "No lifecycle callback received yet",
    val lastEventAtMs: Long = 0L,
    val lastHeartbeatMs: Long = 0L,
    val lastSuccessfulOperation: String = "None recorded",
    val lastSuccessAtMs: Long = 0L,
    val failureReason: String? = null,
    val restartCount: Int = 0,
    val staleThresholdMs: Long = serviceId.defaultStaleThresholdMs
)

enum class KairosSensorSessionState(val label: String) {
    IDLE("Idle"),
    ACTIVE("Active"),
    PAUSED("Paused"),
    RECORDING("Recording"),
    PERMISSION_REQUIRED("Permission required"),
    ERROR("Error")
}

data class KairosSensorSession(
    val state: KairosSensorSessionState = KairosSensorSessionState.IDLE,
    val owner: String = "None",
    val detail: String = "No active Kairos session",
    val lastChangedAtMs: Long = 0L,
    val lastStartedAtMs: Long = 0L,
    val lastStoppedAtMs: Long = 0L
)

data class KairosSensorStatus(
    val microphone: KairosSensorSession = KairosSensorSession(),
    val camera: KairosSensorSession = KairosSensorSession()
)

/**
 * Centralized, process-local lifecycle registry for all Kairos foreground and background services.
 *
 * Services push explicit lifecycle callbacks, heartbeats, successes, and failures here.
 * Never uses ActivityManager.getRunningServices() and never assumes a manifest-registered
 * service is running.
 */
object KairosServiceRegistry {

    private fun initialEntries(): Map<KairosServiceId, ServiceRegistryEntry> =
        KairosServiceId.entries.associateWith { ServiceRegistryEntry(serviceId = it) }

    private val _entries = MutableStateFlow(initialEntries())
    val entries: StateFlow<Map<KairosServiceId, ServiceRegistryEntry>> = _entries.asStateFlow()

    private val _sensorStatus = MutableStateFlow(KairosSensorStatus())
    val sensorStatus: StateFlow<KairosSensorStatus> = _sensorStatus.asStateFlow()

    fun reportCreated(
        id: KairosServiceId,
        event: String = "onCreate",
        nowMs: Long = System.currentTimeMillis()
    ) {
        _entries.update { map ->
            val prev = map[id] ?: ServiceRegistryEntry(id)
            map + (id to prev.copy(
                state = ServiceLifecycleState.CREATED,
                lastLifecycleEvent = event,
                lastEventAtMs = nowMs,
                lastHeartbeatMs = nowMs,
                failureReason = null
            ))
        }
    }

    fun reportStarted(
        id: KairosServiceId,
        event: String = "onStartCommand",
        operation: String? = null,
        isRestart: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ) {
        _entries.update { map ->
            val prev = map[id] ?: ServiceRegistryEntry(id)
            val nextRestartCount = if (isRestart) prev.restartCount + 1 else prev.restartCount
            map + (id to prev.copy(
                state = ServiceLifecycleState.STARTED,
                lastLifecycleEvent = event,
                lastEventAtMs = nowMs,
                lastHeartbeatMs = nowMs,
                lastSuccessfulOperation = operation ?: prev.lastSuccessfulOperation,
                lastSuccessAtMs = if (operation != null) nowMs else prev.lastSuccessAtMs,
                failureReason = null,
                restartCount = nextRestartCount
            ))
        }
    }

    fun reportRestarting(
        id: KairosServiceId,
        event: String = "restarting",
        reason: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ) {
        _entries.update { map ->
            val prev = map[id] ?: ServiceRegistryEntry(id)
            map + (id to prev.copy(
                state = ServiceLifecycleState.RESTARTING,
                lastLifecycleEvent = event,
                lastEventAtMs = nowMs,
                lastHeartbeatMs = nowMs,
                restartCount = prev.restartCount + 1,
                failureReason = reason ?: prev.failureReason
            ))
        }
    }

    fun reportStopped(
        id: KairosServiceId,
        event: String = "stopped",
        reason: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ) {
        _entries.update { map ->
            val prev = map[id] ?: ServiceRegistryEntry(id)
            map + (id to prev.copy(
                state = ServiceLifecycleState.STOPPED,
                lastLifecycleEvent = event,
                lastEventAtMs = nowMs,
                failureReason = reason
            ))
        }
    }

    fun reportPermissionRequired(
        id: KairosServiceId,
        reason: String,
        event: String = "permission_required",
        nowMs: Long = System.currentTimeMillis()
    ) {
        _entries.update { map ->
            val prev = map[id] ?: ServiceRegistryEntry(id)
            map + (id to prev.copy(
                state = ServiceLifecycleState.PERMISSION_REQUIRED,
                lastLifecycleEvent = event,
                lastEventAtMs = nowMs,
                failureReason = reason
            ))
        }
    }

    fun reportHeartbeat(
        id: KairosServiceId,
        operation: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ) {
        _entries.update { map ->
            val prev = map[id] ?: ServiceRegistryEntry(id)
            val nextState = if (prev.state == ServiceLifecycleState.STALE) {
                ServiceLifecycleState.STARTED
            } else {
                prev.state
            }
            map + (id to prev.copy(
                state = nextState,
                lastHeartbeatMs = nowMs,
                lastSuccessfulOperation = operation ?: prev.lastSuccessfulOperation,
                lastSuccessAtMs = if (operation != null) nowMs else prev.lastSuccessAtMs
            ))
        }
    }

    fun reportOperationSuccess(
        id: KairosServiceId,
        operation: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        _entries.update { map ->
            val prev = map[id] ?: ServiceRegistryEntry(id)
            map + (id to prev.copy(
                lastHeartbeatMs = if (prev.state == ServiceLifecycleState.STARTED) nowMs else prev.lastHeartbeatMs,
                lastSuccessfulOperation = operation,
                lastSuccessAtMs = nowMs,
                failureReason = null
            ))
        }
    }

    fun reportFailure(
        id: KairosServiceId,
        reason: String,
        event: String = "failure",
        keepCurrentState: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ) {
        _entries.update { map ->
            val prev = map[id] ?: ServiceRegistryEntry(id)
            map + (id to prev.copy(
                state = if (keepCurrentState) prev.state else ServiceLifecycleState.STOPPED,
                lastLifecycleEvent = event,
                lastEventAtMs = nowMs,
                failureReason = reason
            ))
        }
    }

    /**
     * Resolves an entry's effective state at [nowMs], automatically flagging a STARTED service
     * as [ServiceLifecycleState.STALE] if its heartbeat exceeded [ServiceRegistryEntry.staleThresholdMs].
     */
    fun effectiveEntry(
        entry: ServiceRegistryEntry,
        nowMs: Long = System.currentTimeMillis()
    ): ServiceRegistryEntry {
        if (entry.state == ServiceLifecycleState.STARTED && entry.staleThresholdMs > 0L) {
            val referenceMs = maxOf(entry.lastHeartbeatMs, entry.lastEventAtMs)
            if (referenceMs > 0L && (nowMs - referenceMs) > entry.staleThresholdMs) {
                return entry.copy(state = ServiceLifecycleState.STALE)
            }
        }
        return entry
    }

    fun snapshot(nowMs: Long = System.currentTimeMillis()): List<ServiceRegistryEntry> =
        KairosServiceId.entries.map { id ->
            val raw = _entries.value[id] ?: ServiceRegistryEntry(id)
            effectiveEntry(raw, nowMs)
        }

    fun entryFor(id: KairosServiceId, nowMs: Long = System.currentTimeMillis()): ServiceRegistryEntry {
        val raw = _entries.value[id] ?: ServiceRegistryEntry(id)
        return effectiveEntry(raw, nowMs)
    }

    fun reportMicrophoneSession(
        state: KairosSensorSessionState,
        owner: String,
        detail: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        _sensorStatus.update { cur ->
            val prev = cur.microphone
            val startedAt = if (state == KairosSensorSessionState.ACTIVE || state == KairosSensorSessionState.RECORDING) {
                if (prev.state == state) prev.lastStartedAtMs.takeIf { it > 0L } ?: nowMs else nowMs
            } else {
                prev.lastStartedAtMs
            }
            val stoppedAt = if (state == KairosSensorSessionState.IDLE || state == KairosSensorSessionState.ERROR) {
                nowMs
            } else {
                prev.lastStoppedAtMs
            }
            cur.copy(
                microphone = KairosSensorSession(
                    state = state,
                    owner = owner,
                    detail = detail,
                    lastChangedAtMs = nowMs,
                    lastStartedAtMs = startedAt,
                    lastStoppedAtMs = stoppedAt
                )
            )
        }
    }

    fun reportCameraSession(
        state: KairosSensorSessionState,
        owner: String,
        detail: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        _sensorStatus.update { cur ->
            val prev = cur.camera
            val startedAt = if (state == KairosSensorSessionState.ACTIVE || state == KairosSensorSessionState.RECORDING) {
                if (prev.state == state) prev.lastStartedAtMs.takeIf { it > 0L } ?: nowMs else nowMs
            } else {
                prev.lastStartedAtMs
            }
            val stoppedAt = if (state == KairosSensorSessionState.IDLE || state == KairosSensorSessionState.ERROR) {
                nowMs
            } else {
                prev.lastStoppedAtMs
            }
            cur.copy(
                camera = KairosSensorSession(
                    state = state,
                    owner = owner,
                    detail = detail,
                    lastChangedAtMs = nowMs,
                    lastStartedAtMs = startedAt,
                    lastStoppedAtMs = stoppedAt
                )
            )
        }
    }

    fun resetForTest() {
        _entries.value = initialEntries()
        _sensorStatus.value = KairosSensorStatus()
    }
}
