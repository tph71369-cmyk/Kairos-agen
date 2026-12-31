package com.kairos.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.core.KairosSensorSession
import com.kairos.agent.core.KairosSensorSessionState
import com.kairos.agent.core.KairosServiceRegistry
import com.kairos.agent.core.ServiceLifecycleState
import com.kairos.agent.core.ServiceRegistryEntry
import com.kairos.agent.intelligence.PrivacySentinel
import com.kairos.agent.intelligence.SettingsDestination
import com.kairos.agent.ui.components.AetherSurfaceCard
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherAccentBright
import com.kairos.agent.ui.theme.AetherBgPrimary
import com.kairos.agent.ui.theme.AetherError
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherTextMuted
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import com.kairos.agent.ui.theme.AetherWarning
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Real-time diagnostics for the centralized [KairosServiceRegistry] and Kairos-owned
 * microphone/camera session lifecycles. Never queries ActivityManager.getRunningServices()
 * and never reports a manifest-declared service as active without a real lifecycle callback.
 */
@Composable
fun ServiceDiagnosticsScreen(
    onBack: () -> Unit,
    onOpenPrivacySentinel: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val rawEntries by KairosServiceRegistry.entries.collectAsStateWithLifecycle()
    val sensorStatus by KairosServiceRegistry.sensorStatus.collectAsStateWithLifecycle()

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                nowMs = System.currentTimeMillis()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val entries = remember(rawEntries, nowMs) {
        rawEntries.values
            .map { KairosServiceRegistry.effectiveEntry(it, nowMs) }
            .sortedBy { it.serviceId.ordinal }
    }

    val startedCount = entries.count { it.state == ServiceLifecycleState.STARTED }
    val staleOrPermCount = entries.count {
        it.state == ServiceLifecycleState.STALE || it.state == ServiceLifecycleState.PERMISSION_REQUIRED
    }
    val unknownCount = entries.count { it.state == ServiceLifecycleState.UNKNOWN }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(AetherBgPrimary)
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 860.dp)
                .align(Alignment.TopCenter),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "sd_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("service_diag_back_btn")) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = AetherTextPrimary)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Service Diagnostics",
                            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = AetherTextPrimary
                        )
                        Text(
                            text = "Central lifecycle registry & Kairos sensor sessions",
                            style = MaterialTheme.typography.bodySmall,
                            color = AetherTextSecondary
                        )
                    }
                    IconButton(
                        onClick = {
                            nowMs = System.currentTimeMillis()
                            statusBanner = "Evaluated heartbeats against current time."
                        },
                        modifier = Modifier.testTag("service_diag_refresh_btn")
                    ) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Refresh service registry", tint = AetherAccentBright)
                    }
                }
            }

            if (!statusBanner.isNullOrBlank()) {
                item(key = "sd_banner") {
                    AetherSurfaceCard(highlighted = true, contentPadding = 12.dp) {
                        Text(statusBanner.orEmpty(), style = MaterialTheme.typography.bodySmall, color = AetherAccentBright)
                    }
                }
            }

            item(key = "sd_summary") {
                AetherSurfaceCard(highlighted = true, cornerRadius = 22.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Outlined.Security, contentDescription = null, tint = AetherAccentBright, modifier = Modifier.size(20.dp))
                        Text(
                            text = "Lifecycle Registry Summary",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = AetherTextPrimary
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        DiagMetric(startedCount.toString(), "Started", AetherSuccess, Modifier.weight(1f))
                        DiagMetric(staleOrPermCount.toString(), "Stale / Perm", AetherWarning, Modifier.weight(1f))
                        DiagMetric(unknownCount.toString(), "Unknown", AetherTextMuted, Modifier.weight(1f))
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Updated strictly via explicit service lifecycle callbacks. Manifest registration never marks a service active, and ActivityManager.getRunningServices() is not used.",
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherTextSecondary
                    )
                }
            }

            item(key = "sd_sensors_header") {
                Text(
                    text = "Kairos-Owned Sensor Sessions",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = AetherTextPrimary
                )
            }

            item(key = "sd_sensors_card") {
                AetherSurfaceCard(contentPadding = 14.dp) {
                    SensorSessionRow(
                        icon = Icons.Outlined.Mic,
                        label = "Microphone (Kairos only)",
                        session = sensorStatus.microphone,
                        nowMs = nowMs
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    SensorSessionRow(
                        icon = Icons.Outlined.Videocam,
                        label = "Camera (Kairos only)",
                        session = sensorStatus.camera,
                        nowMs = nowMs
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "Other apps' microphone and camera access history is OS_RESTRICTED on Android. Use Android Privacy Dashboard to review system-wide access.",
                        style = MaterialTheme.typography.labelSmall,
                        color = AetherTextMuted
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                val res = PrivacySentinel.openSettingsDestinationWithReport(
                                    context,
                                    SettingsDestination.SYSTEM_PRIVACY
                                )
                                statusBanner = res.message
                            },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("service_diag_privacy_dashboard_btn")
                        ) {
                            Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.size(6.dp))
                            Text("Privacy Dashboard")
                        }
                        OutlinedButton(
                            onClick = onOpenPrivacySentinel,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("service_diag_open_sentinel_btn")
                        ) {
                            Text("Privacy Sentinel")
                        }
                    }
                }
            }

            item(key = "sd_services_header") {
                Text(
                    text = "Registered Services (${entries.size})",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = AetherTextPrimary
                )
            }

            items(entries, key = { it.serviceId.name }) { entry ->
                RegistryEntryCard(entry = entry, nowMs = nowMs)
            }
        }
    }
}

@Composable
private fun DiagMetric(value: String, label: String, color: androidx.compose.ui.graphics.Color, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
            color = color
        )
        Text(label, style = MaterialTheme.typography.labelSmall, color = AetherTextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SensorSessionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    session: KairosSensorSession,
    nowMs: Long
) {
    val accent = when (session.state) {
        KairosSensorSessionState.ACTIVE, KairosSensorSessionState.RECORDING -> AetherSuccess
        KairosSensorSessionState.PAUSED -> AetherWarning
        KairosSensorSessionState.PERMISSION_REQUIRED, KairosSensorSessionState.ERROR -> AetherError
        KairosSensorSessionState.IDLE -> AetherTextMuted
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = AetherTextPrimary,
                modifier = Modifier.weight(1f)
            )
            ToolTag(text = session.state.label.uppercase(), accent = accent)
        }
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = "Owner: ${session.owner} · ${session.detail}",
            style = MaterialTheme.typography.bodySmall,
            color = AetherTextSecondary
        )
        if (session.lastChangedAtMs > 0L) {
            Text(
                text = "Last change: ${formatDiagTime(session.lastChangedAtMs, nowMs)}",
                style = MaterialTheme.typography.labelSmall,
                color = AetherTextMuted
            )
        }
    }
}

@Composable
private fun RegistryEntryCard(entry: ServiceRegistryEntry, nowMs: Long) {
    val stateColor = when (entry.state) {
        ServiceLifecycleState.STARTED -> AetherSuccess
        ServiceLifecycleState.CREATED, ServiceLifecycleState.RESTARTING -> AetherAccentBright
        ServiceLifecycleState.STOPPED -> AetherAccent
        ServiceLifecycleState.STALE, ServiceLifecycleState.PERMISSION_REQUIRED -> AetherWarning
        ServiceLifecycleState.UNKNOWN -> AetherTextMuted
    }
    AetherSurfaceCard(
        contentPadding = 14.dp,
        modifier = Modifier.testTag("service_diag_card_${entry.serviceId.name.lowercase()}")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.serviceId.displayName,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = AetherTextPrimary
                )
                Text(
                    text = entry.serviceId.componentClass,
                    style = MaterialTheme.typography.labelSmall,
                    color = AetherTextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            ToolTag(text = entry.state.label.uppercase(), accent = stateColor)
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text("Last event: ${entry.lastLifecycleEvent} (${formatDiagTime(entry.lastEventAtMs, nowMs)})", style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
        Text("Last heartbeat: ${formatDiagTime(entry.lastHeartbeatMs, nowMs)}", style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
        Text("Last success: ${entry.lastSuccessfulOperation} (${formatDiagTime(entry.lastSuccessAtMs, nowMs)})", style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
        Text("Restarts observed: ${entry.restartCount} · Features: ${entry.serviceId.dependentFeatures}", style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
        if (!entry.failureReason.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Failure reason: ${entry.failureReason}",
                style = MaterialTheme.typography.bodySmall,
                color = AetherError
            )
        }
    }
}

internal fun formatDiagTime(timestampMs: Long, nowMs: Long): String {
    if (timestampMs <= 0L) return "Never"
    val diffSec = ((nowMs - timestampMs) / 1_000L).coerceAtLeast(0L)
    val rel = when {
        diffSec < 60L -> "${diffSec}s ago"
        diffSec < 3_600L -> "${diffSec / 60L}m ago"
        else -> "${diffSec / 3_600L}h ago"
    }
    val abs = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timestampMs))
    return "$abs ($rel)"
}
