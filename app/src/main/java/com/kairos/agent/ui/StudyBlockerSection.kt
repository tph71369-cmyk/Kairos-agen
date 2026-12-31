package com.kairos.agent.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.outlined.AccessibilityNew
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.skills.BlockingProfile
import com.kairos.agent.skills.DistractionMonitor
import com.kairos.agent.skills.InstalledAppInfo
import com.kairos.agent.skills.LockdownConfig
import com.kairos.agent.skills.LockdownPolicyEngine
import com.kairos.agent.ui.components.HudCard
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.StateActingAmber
import com.kairos.agent.ui.theme.StateLimitedCoral
import com.kairos.agent.ui.theme.StateListeningGreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StudyBlockerSection(
    onFeedback: (String) -> Unit,
    onOpenOverrideDialog: () -> Unit,
    onChanged: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val a11yConnected by AgentAccessibilityService.isConnected.collectAsStateWithLifecycle()
    val distractionCfg by DistractionMonitor.config.collectAsStateWithLifecycle()

    var lockCfg by remember { mutableStateOf(LockdownPolicyEngine.loadConfig(context)) }
    var tokensLeft by remember { mutableStateOf(LockdownPolicyEngine.getRemainingTempUnlockTokens(context)) }
    var windowsDraft by remember(lockCfg.studyWindows) { mutableStateOf(lockCfg.studyWindows) }
    var installedApps by remember { mutableStateOf<List<InstalledAppInfo>>(emptyList()) }
    var loadingApps by remember { mutableStateOf(true) }
    var searchQuery by remember { mutableStateOf("") }
    var showOnlyBlocked by remember { mutableStateOf(false) }

    fun reloadConfig() {
        lockCfg = LockdownPolicyEngine.loadConfig(context)
        tokensLeft = LockdownPolicyEngine.getRemainingTempUnlockTokens(context)
        onChanged()
    }

    LaunchedEffect(Unit) {
        loadingApps = true
        installedApps = withContext(Dispatchers.IO) {
            LockdownPolicyEngine.getInstalledLaunchableApps(context, forceRefresh = false)
        }
        DistractionMonitor.loadConfig(context)
        loadingApps = false
    }

    val filteredApps = remember(installedApps, searchQuery, showOnlyBlocked, lockCfg.blockedPackages) {
        val q = searchQuery.trim().lowercase()
        installedApps.filter { app ->
            val matchText = q.isEmpty() ||
                app.label.lowercase().contains(q) ||
                app.packageName.lowercase().contains(q)
            val matchBlocked = !showOnlyBlocked || app.packageName in lockCfg.blockedPackages
            matchText && matchBlocked
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // 1. Live Accessibility Status & Controls
        HudCard(
            borderColor = if (a11yConnected) StateListeningGreen.copy(alpha = 0.45f)
            else StateLimitedCoral.copy(alpha = 0.55f)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Icon(
                        imageVector = Icons.Outlined.AccessibilityNew,
                        contentDescription = null,
                        tint = if (a11yConnected) StateListeningGreen else StateLimitedCoral,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        Text(
                            text = "App Blocking Service",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (a11yConnected) "Accessibility active • real-time blocking ON"
                            else "Accessibility OFF • blocking cannot intercept apps",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                ToolTag(
                    text = if (a11yConnected) "ACTIVE" else "OFF",
                    accent = if (a11yConnected) StateListeningGreen else StateLimitedCoral
                )
            }
            if (!a11yConnected) {
                Spacer(modifier = Modifier.height(10.dp))
                Button(
                    onClick = {
                        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { context.startActivity(intent) }
                            .onFailure { onFeedback("Could not open Accessibility Settings.") }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("blocker_enable_accessibility")
                ) {
                    Text("Enable Accessibility Permission")
                }
            }
        }

        // 2. Immediate & Scheduled Blocking + Temp Unlock Settings
        HudCard {
            Text(
                text = "Blocking Modes & Schedule",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Immediate Block",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Block selected apps right now even outside focus timer",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = lockCfg.immediateBlockEnabled,
                    onCheckedChange = { enabled ->
                        LockdownPolicyEngine.setImmediateBlockEnabled(context, enabled)
                        reloadConfig()
                        onFeedback(
                            if (enabled) "Immediate blocking ENABLED for ${lockCfg.blockedPackages.size} app(s)."
                            else "Immediate blocking disabled."
                        )
                    },
                    modifier = Modifier.testTag("blocker_immediate_switch")
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            OutlinedTextField(
                value = windowsDraft,
                onValueChange = { windowsDraft = it },
                label = { Text("Scheduled windows (HH:MM-HH:MM)") },
                placeholder = { Text("09:00-12:00, 14:00-17:00") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("blocker_schedule_input")
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        LockdownPolicyEngine.saveConfig(context, lockCfg.copy(studyWindows = windowsDraft.trim()))
                        reloadConfig()
                        onFeedback(
                            if (windowsDraft.isBlank()) "Scheduled blocking cleared."
                            else "Saved schedule: ${windowsDraft.trim()}"
                        )
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("blocker_save_schedule")
                ) {
                    Text("Save Schedule")
                }
                if (windowsDraft.isNotBlank()) {
                    TextButton(
                        onClick = {
                            windowsDraft = ""
                            LockdownPolicyEngine.saveConfig(context, lockCfg.copy(studyWindows = ""))
                            reloadConfig()
                            onFeedback("Scheduled blocking cleared.")
                        },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text("Clear")
                    }
                }
            }

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 10.dp),
                color = MaterialTheme.colorScheme.outlineVariant
            )

            Text(
                text = "Context-Aware Blocking Profile",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                BlockingProfile.entries.forEach { profile ->
                    FilterChip(
                        selected = lockCfg.blockingProfile == profile,
                        onClick = {
                            LockdownPolicyEngine.applyBlockingProfile(context, profile)
                            reloadConfig()
                            onFeedback("Profile: ${profile.label} — ${profile.summary}")
                        },
                        label = { Text(profile.label) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("blocker_profile_${profile.name.lowercase()}")
                    )
                }
            }
            Text(
                text = lockCfg.blockingProfile.summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Daily Unlock Tokens",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                ToolTag(
                    text = "$tokensLeft LEFT TODAY",
                    accent = if (tokensLeft > 0) StateListeningGreen else StateLimitedCoral
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(0, 1, 2, 5).forEach { limit ->
                    FilterChip(
                        selected = lockCfg.dailyTempUnlockLimit == limit,
                        onClick = {
                            LockdownPolicyEngine.saveConfig(
                                context,
                                lockCfg.copy(
                                    dailyTempUnlockLimit = limit,
                                    blockingProfile = BlockingProfile.CUSTOM
                                )
                            )
                            reloadConfig()
                        },
                        label = { Text(if (limit == 0) "0 (Strict)" else "$limit / day") },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Impulse-Control Countdown",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(0, 15, 30).forEach { secs ->
                    FilterChip(
                        selected = lockCfg.impulseWaitSeconds == secs,
                        onClick = {
                            LockdownPolicyEngine.saveConfig(context, lockCfg.copy(impulseWaitSeconds = secs))
                            reloadConfig()
                        },
                        label = { Text("${secs}s") },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
            }

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 10.dp),
                color = MaterialTheme.colorScheme.outlineVariant
            )

            Text(
                text = "Temporary Unlock Duration",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(5, 10, 15, 30).forEach { mins ->
                    FilterChip(
                        selected = lockCfg.defaultTempUnlockMinutes == mins,
                        onClick = {
                            LockdownPolicyEngine.saveConfig(context, lockCfg.copy(defaultTempUnlockMinutes = mins))
                            reloadConfig()
                        },
                        label = { Text("${mins}m") },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        val until = LockdownPolicyEngine.grantTemporaryUnlock(context, lockCfg.defaultTempUnlockMinutes)
                        reloadConfig()
                        if (until > 0L) {
                            onFeedback("Temp unlock active for ${lockCfg.defaultTempUnlockMinutes}m (auto re-lock). $tokensLeft token(s) left.")
                        } else {
                            onFeedback("Unlock denied — Exam Mode or 0 tokens left today.")
                        }
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("blocker_temp_unlock")
                ) {
                    Icon(Icons.Outlined.LockOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Unlock ${lockCfg.defaultTempUnlockMinutes}m")
                }
                OutlinedButton(
                    onClick = {
                        LockdownPolicyEngine.clearTemporaryUnlock(context)
                        onFeedback("Temporary unlock ended — blocking active.")
                        onChanged()
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Outlined.Shield, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Re-lock Now")
                }
                OutlinedButton(
                    onClick = onOpenOverrideDialog,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("blocker_emergency_override")
                ) {
                    Icon(Icons.Outlined.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Override")
                }
            }
        }

        // 3. Installed Launchable Apps Picker (Single & Multi-Select Block + Track)
        HudCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Installed Apps (${lockCfg.blockedPackages.size} blocked)",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Calls, WhatsApp & Kairos are always exempt",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = {
                        scope.launch {
                            loadingApps = true
                            installedApps = withContext(Dispatchers.IO) {
                                LockdownPolicyEngine.getInstalledLaunchableApps(context, forceRefresh = true)
                            }
                            loadingApps = false
                        }
                    },
                    modifier = Modifier.testTag("blocker_refresh_apps")
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Refresh installed apps")
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                label = { Text("Search apps") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("blocker_search_apps")
            )
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = showOnlyBlocked,
                    onClick = { showOnlyBlocked = !showOnlyBlocked },
                    label = { Text("Blocked only (${lockCfg.blockedPackages.size})") },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
                OutlinedButton(
                    enabled = filteredApps.isNotEmpty(),
                    onClick = {
                        val merged = lockCfg.blockedPackages + filteredApps.map { it.packageName }
                        LockdownPolicyEngine.setBlockedPackages(context, merged)
                        reloadConfig()
                        onFeedback("Blocked ${filteredApps.size} visible app(s).")
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("blocker_select_all_visible")
                ) {
                    Text("Block Shown")
                }
                OutlinedButton(
                    enabled = lockCfg.blockedPackages.isNotEmpty(),
                    onClick = {
                        LockdownPolicyEngine.setBlockedPackages(context, emptySet())
                        reloadConfig()
                        onFeedback("Cleared blocked apps list.")
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("blocker_clear_all")
                ) {
                    Text("Clear All")
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            if (loadingApps) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Loading installed launchable apps…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else if (filteredApps.isEmpty()) {
                Text(
                    text = if (showOnlyBlocked) "No blocked apps match your filter."
                    else "No launchable apps found.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                val activelyBlockingNow = a11yConnected && (lockCfg.immediateBlockEnabled || LockdownPolicyEngine.isLockdownActive(context))
                val displayList = filteredApps.take(60)
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        com.kairos.agent.ui.components.KairosStatusDot(
                            color = if (activelyBlockingNow) com.kairos.agent.ui.theme.AetherError
                            else com.kairos.agent.ui.theme.AetherWarning
                        )
                        Text(
                            text = if (activelyBlockingNow) {
                                "${lockCfg.blockedPackages.size} app(s) actively ENFORCED right now"
                            } else {
                                "${lockCfg.blockedPackages.size} app(s) SELECTED (waiting for Accessibility or active block mode)"
                            },
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = if (activelyBlockingNow) com.kairos.agent.ui.theme.AetherError
                            else com.kairos.agent.ui.theme.AetherWarning
                        )
                    }
                    HorizontalDivider(thickness = 1.dp, color = com.kairos.agent.ui.theme.AetherBorder)
                    displayList.forEach { app ->
                        val isBlocked = app.packageName in lockCfg.blockedPackages
                        val isTracked = app.packageName in distractionCfg.trackedPackages
                        val enforced = isBlocked && activelyBlockingNow
                        val initial = app.label.trim().firstOrNull()?.uppercase() ?: "A"
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 56.dp)
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Checkbox(
                                    checked = isBlocked,
                                    onCheckedChange = { checked ->
                                        LockdownPolicyEngine.setPackageBlocked(context, app.packageName, checked)
                                        reloadConfig()
                                    }
                                )
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = when {
                                        enforced -> com.kairos.agent.ui.theme.AetherError.copy(alpha = 0.14f)
                                        isBlocked -> com.kairos.agent.ui.theme.AetherWarning.copy(alpha = 0.14f)
                                        else -> com.kairos.agent.ui.theme.AetherSurfaceElevated
                                    },
                                    border = BorderStroke(1.dp, com.kairos.agent.ui.theme.AetherBorder),
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    androidx.compose.foundation.layout.Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = initial,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = when {
                                                enforced -> com.kairos.agent.ui.theme.AetherError
                                                isBlocked -> com.kairos.agent.ui.theme.AetherWarning
                                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                                            }
                                        )
                                    }
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = app.label,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (isBlocked) {
                                            Text(
                                                text = if (enforced) "ENFORCED" else "SELECTED",
                                                style = com.kairos.agent.ui.theme.AetherType.SectionMicro,
                                                color = if (enforced) com.kairos.agent.ui.theme.AetherError
                                                else com.kairos.agent.ui.theme.AetherWarning
                                            )
                                        }
                                    }
                                    Text(
                                        text = app.packageName,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                FilterChip(
                                    selected = isTracked || isBlocked,
                                    onClick = {
                                        DistractionMonitor.setTrackedPackage(context, app.packageName, !isTracked)
                                        onChanged()
                                    },
                                    label = { Text(if (isTracked || isBlocked) "Track" else "Watch") },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                )
                            }
                            HorizontalDivider(thickness = 1.dp, color = com.kairos.agent.ui.theme.AetherBorder)
                        }
                    }
                    if (filteredApps.size > displayList.size) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Showing first ${displayList.size} of ${filteredApps.size} apps. Use search to narrow.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
