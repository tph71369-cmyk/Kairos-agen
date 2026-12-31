package com.kairos.agent.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.core.KairosServiceRegistry
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.NotificationHub
import com.kairos.agent.intelligence.PermissionAuditItem
import com.kairos.agent.intelligence.PermissionCategory
import com.kairos.agent.intelligence.PermissionState
import com.kairos.agent.intelligence.PrivacyActivityItem
import com.kairos.agent.intelligence.PrivacyDisclosureSection
import com.kairos.agent.intelligence.PrivacySentinel
import com.kairos.agent.intelligence.PrivacySignalSource
import com.kairos.agent.intelligence.ServiceAuditItem
import com.kairos.agent.intelligence.ServiceState
import com.kairos.agent.intelligence.SettingsDestination
import com.kairos.agent.service.AgentForegroundService
import com.kairos.agent.skills.StudyDnsFirewallService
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

private val SentinelTabs = listOf("Overview", "Permissions", "Services", "Privacy Info")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PrivacySentinelScreen(
    sentinel: PrivacySentinel,
    settings: KairosSettings,
    onBack: () -> Unit,
    onOpenKairosSettings: () -> Unit,
    onOpenServiceDiagnostics: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // Collect live service state flows so active badges update immediately without polling.
    val a11yLive by AgentAccessibilityService.isConnected.collectAsStateWithLifecycle()
    val notifLive by NotificationHub.isConnected.collectAsStateWithLifecycle()
    val agentLive by AgentForegroundService.isServiceRunning.collectAsStateWithLifecycle()
    val overlayLive by LiveAssistantOverlayService.isServiceRunning.collectAsStateWithLifecycle()
    val vpnState by StudyDnsFirewallService.state.collectAsStateWithLifecycle()
    val registryEntries by KairosServiceRegistry.entries.collectAsStateWithLifecycle()
    val sensorStatus by KairosServiceRegistry.sensorStatus.collectAsStateWithLifecycle()

    var selectedTab by remember { mutableIntStateOf(0) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    // Re-read real Android permissions, special accesses, and service bindings on return from Settings.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val snapshot = remember(
        refreshTick,
        settings.localOnlyMode,
        settings.geminiApiKey.isNotBlank(),
        settings.groqApiKey.isNotBlank(),
        settings.openRouterApiKey.isNotBlank(),
        settings.localLlmEnabled,
        a11yLive,
        notifLive,
        agentLive,
        overlayLive,
        vpnState.active,
        registryEntries,
        sensorStatus
    ) {
        sentinel.inspect(settings)
    }

    fun openDestination(destination: SettingsDestination) {
        if (destination == SettingsDestination.KAIROS_PRIVACY_SETTINGS) {
            onOpenKairosSettings()
            return
        }
        val result = PrivacySentinel.openSettingsDestinationWithReport(context, destination)
        statusBanner = result.message
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(AetherBgPrimary)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 860.dp)
                .align(Alignment.TopCenter)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("sentinel_back_btn")) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = AetherTextPrimary)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Privacy Sentinel",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = AetherTextPrimary
                    )
                    Text(
                        text = "Live permissions, services & data-flow transparency",
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherTextSecondary
                    )
                }
                IconButton(
                    onClick = {
                        refreshTick++
                        statusBanner = "Refreshed live Android permission & service statuses."
                    },
                    modifier = Modifier.testTag("sentinel_refresh_btn")
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Refresh privacy status", tint = AetherAccentBright)
                }
            }

            PrimaryTabRow(
                selectedTabIndex = selectedTab,
                containerColor = AetherBgPrimary,
                contentColor = AetherAccentBright
            ) {
                SentinelTabs.forEachIndexed { idx, title ->
                    Tab(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        text = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.testTag("sentinel_tab_$idx")
                    )
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (!statusBanner.isNullOrBlank()) {
                    item(key = "ps_banner") {
                        AetherSurfaceCard(highlighted = true, contentPadding = 12.dp) {
                            Text(statusBanner.orEmpty(), style = MaterialTheme.typography.bodySmall, color = AetherAccentBright)
                        }
                    }
                }

                when (selectedTab) {
                    0 -> {
                        item(key = "ps_hero") {
                            AetherSurfaceCard(highlighted = true, cornerRadius = 22.dp) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Icon(Icons.Outlined.Shield, contentDescription = null, tint = AetherSuccess, modifier = Modifier.size(22.dp))
                                    Text(
                                        text = "Live Device Access Summary",
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = AetherTextPrimary
                                    )
                                }
                                Spacer(modifier = Modifier.height(12.dp))
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    SentinelMetric(
                                        value = "${snapshot.grantedOrEnabledCount}/${snapshot.declaredActionableCount}",
                                        label = "Declared Active",
                                        color = AetherSuccess,
                                        modifier = Modifier.weight(1f)
                                    )
                                    SentinelMetric(
                                        value = snapshot.activeServicesCount.toString(),
                                        label = "Services Live",
                                        color = AetherAccentBright,
                                        modifier = Modifier.weight(1f)
                                    )
                                    SentinelMetric(
                                        value = if (snapshot.localOnlyModeEnabled) "ON" else "OFF",
                                        label = "Local-Only",
                                        color = if (snapshot.localOnlyModeEnabled) AetherSuccess else AetherWarning,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                Spacer(modifier = Modifier.height(10.dp))
                                val cloudText = if (snapshot.configuredCloudProviders.isEmpty()) {
                                    "Configured AI providers: none"
                                } else {
                                    "Configured AI providers: ${snapshot.configuredCloudProviders.joinToString(", ")}"
                                }
                                Text(cloudText, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                            }
                        }

                        item(key = "ps_signals_header") {
                            Text(
                                text = "Privacy Activity Signals",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = AetherTextPrimary
                            )
                        }

                        items(snapshot.activitySignals, key = { it.id }) { signal ->
                            PrivacySignalCard(
                                signal = signal,
                                onAction = signal.actionDestination?.let { dest -> { openDestination(dest) } }
                            )
                        }

                        item(key = "ps_shortcuts_header") {
                            Text(
                                text = "User Controls & Settings Shortcuts",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = AetherTextPrimary
                            )
                        }

                        item(key = "ps_shortcuts_card") {
                            AetherSurfaceCard {
                                Text(
                                    text = "Kairos never silently revokes permissions or modifies security settings. Open the relevant Android page directly below:",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AetherTextSecondary
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    listOf(
                                        SettingsDestination.APP_DETAILS,
                                        SettingsDestination.ACCESSIBILITY,
                                        SettingsDestination.NOTIFICATION_LISTENER,
                                        SettingsDestination.USAGE_ACCESS,
                                        SettingsDestination.VPN_SETTINGS,
                                        SettingsDestination.BATTERY_OPTIMIZATION,
                                        SettingsDestination.SYSTEM_PRIVACY,
                                        SettingsDestination.KAIROS_PRIVACY_SETTINGS
                                    ).forEach { dest ->
                                        OutlinedButton(
                                            onClick = { openDestination(dest) },
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .testTag("sentinel_shortcut_${dest.name.lowercase()}")
                                        ) {
                                            Icon(
                                                imageVector = if (dest == SettingsDestination.KAIROS_PRIVACY_SETTINGS) Icons.Outlined.Settings else Icons.AutoMirrored.Outlined.OpenInNew,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(modifier = Modifier.size(6.dp))
                                            Text(dest.label, maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    1 -> {
                        val grouped = snapshot.permissions.groupBy { it.category }
                        PermissionCategory.entries.forEach { category ->
                            val itemsInCat = grouped[category].orEmpty()
                            if (itemsInCat.isNotEmpty()) {
                                item(key = "cat_${category.name}") {
                                    Text(
                                        text = category.label,
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = AetherAccentBright,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                }
                                items(itemsInCat, key = { "perm_${it.id}" }) { perm ->
                                    PermissionAuditCard(
                                        item = perm,
                                        onOpenSettings = { openDestination(perm.destination) }
                                    )
                                }
                            }
                        }
                    }

                    2 -> {
                        item(key = "ps_services_note") {
                            AetherSurfaceCard(contentPadding = 14.dp) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Icon(Icons.Outlined.Security, contentDescription = null, tint = AetherAccentBright, modifier = Modifier.size(18.dp))
                                    Text(
                                        text = "States reflect explicit lifecycle callbacks in KairosServiceRegistry and live bindings — never manifest registration alone.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = AetherTextSecondary
                                    )
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = onOpenServiceDiagnostics,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("sentinel_open_service_diagnostics_btn")
                                ) {
                                    Text("Open Full Service Diagnostics")
                                }
                            }
                        }
                        items(snapshot.services, key = { "svc_${it.id}" }) { service ->
                            ServiceAuditCard(
                                item = service,
                                onOpenSettings = service.destination?.let { dest -> { openDestination(dest) } }
                            )
                        }
                    }

                    3 -> {
                        items(snapshot.disclosures, key = { "disc_${it.title}" }) { section ->
                            DisclosureCard(section = section)
                        }
                        item(key = "ps_kairos_settings_btn") {
                            OutlinedButton(
                                onClick = onOpenKairosSettings,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("sentinel_open_kairos_settings")
                            ) {
                                Icon(Icons.Outlined.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.size(8.dp))
                                Text("Open Kairos Settings & Local-Only Mode")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SentinelMetric(value: String, label: String, color: Color, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(value, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"), color = color)
        Text(label, style = MaterialTheme.typography.labelSmall, color = AetherTextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun PrivacySignalCard(
    signal: PrivacyActivityItem,
    onAction: (() -> Unit)? = null
) {
    val sourceColor = when (signal.source) {
        PrivacySignalSource.ANDROID_SYSTEM -> AetherSuccess
        PrivacySignalSource.KAIROS_RUNTIME -> AetherAccentBright
        PrivacySignalSource.OS_RESTRICTED -> AetherWarning
    }
    AetherSurfaceCard(contentPadding = 14.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = signal.title,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
                color = AetherTextPrimary,
                modifier = Modifier.weight(1f)
            )
            ToolTag(text = signal.source.label.uppercase(), accent = sourceColor)
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = signal.value,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = when {
                signal.source == PrivacySignalSource.OS_RESTRICTED -> AetherWarning
                signal.isActiveNow -> AetherSuccess
                else -> AetherTextSecondary
            }
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(signal.detail, style = MaterialTheme.typography.bodySmall, color = AetherTextMuted)
        if (onAction != null && !signal.actionLabel.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = onAction,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("sentinel_signal_action_${signal.id}")
            ) {
                Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.size(6.dp))
                Text(signal.actionLabel)
            }
        }
    }
}

@Composable
private fun PermissionAuditCard(
    item: PermissionAuditItem,
    onOpenSettings: () -> Unit
) {
    val stateColor = when (item.state) {
        PermissionState.GRANTED, PermissionState.SPECIAL_ENABLED -> AetherSuccess
        PermissionState.DENIED, PermissionState.SPECIAL_DISABLED -> AetherWarning
        PermissionState.NOT_DECLARED, PermissionState.NOT_APPLICABLE -> AetherTextMuted
    }
    AetherSurfaceCard(contentPadding = 14.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(item.name, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = AetherTextPrimary)
                Text(item.manifestPermission, style = MaterialTheme.typography.labelSmall, color = AetherTextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            ToolTag(text = item.state.label.uppercase(), accent = stateColor)
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text("Why: ${item.whyNeeded}", style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
        Text("Used by: ${item.dependentFeatures}", style = MaterialTheme.typography.bodySmall, color = AetherTextMuted)
        Text("Settings path: ${item.settingsHint}", style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
        if (item.isDeclared) {
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = onOpenSettings,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("sentinel_perm_btn_${item.id}")
            ) {
                Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.size(6.dp))
                Text("Open Settings")
            }
        }
    }
}

@Composable
private fun ServiceAuditCard(
    item: ServiceAuditItem,
    onOpenSettings: (() -> Unit)?
) {
    val stateColor = when (item.state) {
        ServiceState.ACTIVE -> AetherSuccess
        ServiceState.INACTIVE -> AetherAccent
        ServiceState.PERMISSION_REQUIRED -> AetherWarning
        ServiceState.RESTRICTED_BY_ANDROID -> AetherError
        ServiceState.NOT_AVAILABLE -> AetherTextMuted
    }
    AetherSurfaceCard(contentPadding = 14.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(item.name, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = AetherTextPrimary)
                Text(item.componentClass, style = MaterialTheme.typography.labelSmall, color = AetherTextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            ToolTag(text = item.state.label.uppercase(), accent = stateColor)
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(item.statusDetail, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
        Text(
            text = "Registry: ${item.lifecycleState.label} · Event: ${item.lastLifecycleEvent} · Restarts: ${item.restartCount}",
            style = MaterialTheme.typography.labelSmall,
            color = AetherTextMuted
        )
        Text(
            text = "Last success: ${item.lastSuccessfulOperation}",
            style = MaterialTheme.typography.labelSmall,
            color = AetherTextMuted
        )
        if (!item.failureReason.isNullOrBlank()) {
            Text(
                text = "Failure: ${item.failureReason}",
                style = MaterialTheme.typography.labelSmall,
                color = AetherError
            )
        }
        Text("Features: ${item.dependentFeatures}", style = MaterialTheme.typography.bodySmall, color = AetherTextMuted)
        if (onOpenSettings != null) {
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = onOpenSettings,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("sentinel_svc_btn_${item.id}")
            ) {
                Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.size(6.dp))
                Text("Manage in Settings")
            }
        }
    }
}

@Composable
private fun DisclosureCard(section: PrivacyDisclosureSection) {
    AetherSurfaceCard(contentPadding = 16.dp) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = if (section.staysLocal) Icons.Outlined.VerifiedUser else Icons.Outlined.Lock,
                contentDescription = null,
                tint = if (section.staysLocal) AetherSuccess else AetherWarning,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = section.title,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = AetherTextPrimary
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(section.body, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
    }
}
