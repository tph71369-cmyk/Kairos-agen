package com.kairos.agent.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.AccessTime
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.skills.BlockingProfile
import com.kairos.agent.skills.DistractionMonitor
import com.kairos.agent.skills.InstalledAppInfo
import com.kairos.agent.skills.LockdownConfig
import com.kairos.agent.skills.LockdownPolicyEngine
import com.kairos.agent.ui.components.AetherStatusStrip
import com.kairos.agent.ui.components.AetherSurfaceCard
import com.kairos.agent.ui.components.AetherToggleSwitch
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherAccentBright
import com.kairos.agent.ui.theme.AetherBgPrimary
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherError
import com.kairos.agent.ui.theme.AetherOnAccent
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherSurface
import com.kairos.agent.ui.theme.AetherSurfaceElevated
import com.kairos.agent.ui.theme.AetherTextMuted
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import com.kairos.agent.ui.theme.AetherWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dedicated App Blocking screen matching the KAIROS AETHER visual reference:
 * Protection Active master card, sleek Blocked Applications list with capsule toggles,
 * and expandable Schedule Blocking & Focus Profile rules.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppBlockingScreen(
    onBack: () -> Unit,
    onOpenStudyCompanion: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val a11yConnected by AgentAccessibilityService.isConnected.collectAsStateWithLifecycle()

    var lockCfg by remember { mutableStateOf(LockdownConfig()) }
    var tokensLeft by remember { mutableStateOf(0) }
    var windowsDraft by remember { mutableStateOf("") }
    var installedApps by remember { mutableStateOf<List<InstalledAppInfo>>(emptyList()) }
    var loadingApps by remember { mutableStateOf(true) }
    var searchQuery by remember { mutableStateOf("") }
    var showOnlyBlocked by remember { mutableStateOf(false) }
    var scheduleExpanded by remember { mutableStateOf(false) }
    var feedbackBanner by remember { mutableStateOf<String?>(null) }
    var showOverrideDialog by remember { mutableStateOf(false) }
    var overrideReason by remember { mutableStateOf("") }
    var overridePin by remember { mutableStateOf("") }

    suspend fun reloadConfigAsync() {
        val (cfg, tokens) = withContext(Dispatchers.IO) {
            LockdownPolicyEngine.loadConfig(context) to LockdownPolicyEngine.getRemainingTempUnlockTokens(context)
        }
        lockCfg = cfg
        tokensLeft = tokens
        if (!scheduleExpanded) windowsDraft = cfg.studyWindows
    }

    LaunchedEffect(Unit) {
        reloadConfigAsync()
        installedApps = withContext(Dispatchers.IO) {
            LockdownPolicyEngine.getInstalledLaunchableApps(context, forceRefresh = false)
        }
        withContext(Dispatchers.IO) { DistractionMonitor.loadConfig(context) }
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

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(AetherBgPrimary)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp)
                .align(Alignment.TopCenter)
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("app_blocking_back")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = "Back",
                        tint = AetherTextPrimary
                    )
                }
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(AetherAccent.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.VerifiedUser,
                        contentDescription = null,
                        tint = AetherAccentBright,
                        modifier = Modifier.size(21.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "App Blocking",
                        style = MaterialTheme.typography.titleLarge,
                        color = AetherTextPrimary
                    )
                    Text(
                        text = "Control Distractions. Stay Focused.",
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherTextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = {
                        scope.launch {
                            loadingApps = true
                            installedApps = withContext(Dispatchers.IO) {
                                LockdownPolicyEngine.getInstalledLaunchableApps(context, forceRefresh = true)
                            }
                            reloadConfigAsync()
                            loadingApps = false
                        }
                    },
                    modifier = Modifier.testTag("app_blocking_refresh")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = "Refresh apps",
                        tint = AetherTextSecondary
                    )
                }
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (!feedbackBanner.isNullOrBlank()) {
                    item(key = "blocking_feedback") {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = AetherAccent.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, AetherAccent.copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = feedbackBanner.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AetherTextPrimary,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = { feedbackBanner = null }) {
                                    Text("OK", color = AetherAccentBright)
                                }
                            }
                        }
                    }
                }

                // 1. Master "Protection Active" Card
                item(key = "protection_master") {
                    val active = lockCfg.immediateBlockEnabled
                    AetherSurfaceCard(highlighted = active && a11yConnected) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(RoundedCornerShape(13.dp))
                                    .background((if (active) AetherSuccess else AetherWarning).copy(alpha = 0.14f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Shield,
                                    contentDescription = null,
                                    tint = if (active) AetherSuccess else AetherWarning,
                                    modifier = Modifier.size(23.dp)
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (active) "Protection Active" else "Protection Standby",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = AetherTextPrimary
                                )
                                Text(
                                    text = when {
                                        !a11yConnected -> "Enable Accessibility to intercept apps"
                                        active -> "Blocking ${lockCfg.blockedPackages.size} apps"
                                        else -> "${lockCfg.blockedPackages.size} apps ready · tap switch"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (!a11yConnected) AetherWarning else AetherTextSecondary
                                )
                            }
                            AetherToggleSwitch(
                                checked = active,
                                onCheckedChange = { enabled ->
                                    LockdownPolicyEngine.setImmediateBlockEnabled(context, enabled)
                                    scope.launch {
                                        reloadConfigAsync()
                                        feedbackBanner = if (enabled) {
                                            "Protection ON for ${lockCfg.blockedPackages.size} app(s)."
                                        } else {
                                            "Immediate protection paused."
                                        }
                                    }
                                },
                                modifier = Modifier.testTag("app_blocking_master_switch")
                            )
                        }

                        if (!a11yConnected) {
                            Spacer(modifier = Modifier.height(12.dp))
                            Button(
                                onClick = {
                                    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    runCatching { context.startActivity(intent) }
                                        .onFailure { feedbackBanner = "Could not open Accessibility Settings." }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = AetherAccent, contentColor = AetherOnAccent),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("app_blocking_enable_a11y")
                            ) {
                                Text("Enable Accessibility Service")
                            }
                        }
                    }
                }

                // 1b. Website Allowlist / VPN Firewall & Night Shield shortcut
                item(key = "study_companion_strip") {
                    AetherStatusStrip(
                        title = "Website Allowlist, VPN & Night Shield",
                        subtitle = "Configure DNS firewall domains, curfew & Movie Protocol",
                        icon = Icons.Outlined.VerifiedUser,
                        iconTint = AetherAccentBright,
                        onClick = onOpenStudyCompanion,
                        trailing = {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                                contentDescription = "Open Study Companion Hub",
                                tint = AetherTextSecondary
                            )
                        },
                        modifier = Modifier.testTag("app_blocking_open_companion")
                    )
                }

                // 2. Blocked Applications Card
                item(key = "blocked_apps_list") {
                    AetherSurfaceCard(contentPadding = 16.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Blocked Applications",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = AetherTextPrimary
                                )
                                Text(
                                    text = "Manage apps to block during study sessions",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AetherTextSecondary
                                )
                            }
                            ToolTag(
                                text = "${lockCfg.blockedPackages.size}",
                                accent = if (lockCfg.blockedPackages.isNotEmpty()) AetherAccent else AetherTextMuted
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, tint = AetherTextSecondary) },
                            placeholder = { Text("Search installed apps…", color = AetherTextMuted) },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = AetherSurfaceElevated,
                                unfocusedContainerColor = AetherSurfaceElevated,
                                focusedBorderColor = AetherAccent,
                                unfocusedBorderColor = AetherBorder
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("app_blocking_search")
                        )

                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilterChip(
                                selected = showOnlyBlocked,
                                onClick = { showOnlyBlocked = !showOnlyBlocked },
                                label = { Text("Blocked only") },
                                modifier = Modifier.heightIn(min = 48.dp)
                            )
                            TextButton(
                                enabled = filteredApps.isNotEmpty(),
                                onClick = {
                                    val merged = lockCfg.blockedPackages + filteredApps.map { it.packageName }
                                    LockdownPolicyEngine.setBlockedPackages(context, merged)
                                    scope.launch {
                                        reloadConfigAsync()
                                        feedbackBanner = "Blocked ${filteredApps.size} visible app(s)."
                                    }
                                },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) {
                                Text("Block Shown", color = AetherAccentBright)
                            }
                            if (lockCfg.blockedPackages.isNotEmpty()) {
                                TextButton(
                                    onClick = {
                                        LockdownPolicyEngine.setBlockedPackages(context, emptySet())
                                        scope.launch {
                                            reloadConfigAsync()
                                            feedbackBanner = "Cleared blocked list."
                                        }
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) {
                                    Text("Clear", color = AetherError)
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))
                        if (loadingApps) {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth(),
                                color = AetherAccent
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Scanning installed apps…",
                                style = MaterialTheme.typography.bodySmall,
                                color = AetherTextSecondary
                            )
                        } else if (filteredApps.isEmpty()) {
                            Text(
                                text = if (showOnlyBlocked) "No blocked apps match your search." else "No launchable apps found.",
                                style = MaterialTheme.typography.bodySmall,
                                color = AetherTextSecondary,
                                modifier = Modifier.padding(vertical = 12.dp)
                            )
                        } else {
                            val displayList = filteredApps.take(50)
                            displayList.forEachIndexed { idx, app ->
                                val isBlocked = app.packageName in lockCfg.blockedPackages
                                val badgeColor = remember(app.packageName) { badgeTintForPackage(app.packageName) }
                                val initial = app.label.trim().firstOrNull()?.uppercase() ?: "A"
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 56.dp)
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(36.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(badgeColor.copy(alpha = 0.18f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = initial,
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                            color = badgeColor
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = app.label,
                                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                            color = AetherTextPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = if (isBlocked) "Blocked during focus" else app.packageName,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (isBlocked) AetherAccentBright else AetherTextMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    AetherToggleSwitch(
                                        checked = isBlocked,
                                        onCheckedChange = { checked ->
                                            LockdownPolicyEngine.setPackageBlocked(context, app.packageName, checked)
                                            scope.launch { reloadConfigAsync() }
                                        }
                                    )
                                }
                                if (idx < displayList.lastIndex) {
                                    HorizontalDivider(thickness = 1.dp, color = AetherBorder.copy(alpha = 0.65f))
                                }
                            }
                            if (filteredApps.size > displayList.size) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "Showing ${displayList.size} of ${filteredApps.size} apps. Use search to find more.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = AetherTextMuted
                                )
                            }
                        }
                    }
                }

                // 3. Schedule Blocking Strip (expandable rules + profile + unlock tokens)
                item(key = "schedule_blocking") {
                    AetherStatusStrip(
                        title = "Schedule Blocking",
                        subtitle = lockCfg.studyWindows.ifBlank { "Tap to set daily study windows" },
                        icon = Icons.Outlined.AccessTime,
                        iconTint = AetherAccentBright,
                        onClick = { scheduleExpanded = !scheduleExpanded },
                        trailing = {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                                contentDescription = "Configure schedule",
                                tint = AetherTextSecondary
                            )
                        },
                        modifier = Modifier.testTag("app_blocking_schedule_row")
                    )

                    AnimatedVisibility(visible = scheduleExpanded) {
                        AetherSurfaceCard(modifier = Modifier.padding(top = 10.dp)) {
                            OutlinedTextField(
                                value = windowsDraft,
                                onValueChange = { windowsDraft = it },
                                label = { Text("Scheduled windows (HH:MM-HH:MM)") },
                                placeholder = { Text("09:00-12:00, 14:00-17:00") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        LockdownPolicyEngine.saveConfig(context, lockCfg.copy(studyWindows = windowsDraft.trim()))
                                        scope.launch {
                                            reloadConfigAsync()
                                            feedbackBanner = if (windowsDraft.isBlank()) "Schedule cleared."
                                            else "Schedule saved: ${windowsDraft.trim()}"
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = AetherAccent, contentColor = AetherOnAccent),
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) { Text("Save Schedule") }
                                if (windowsDraft.isNotBlank()) {
                                    TextButton(
                                        onClick = {
                                            windowsDraft = ""
                                            LockdownPolicyEngine.saveConfig(context, lockCfg.copy(studyWindows = ""))
                                            scope.launch {
                                                reloadConfigAsync()
                                                feedbackBanner = "Schedule cleared."
                                            }
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    ) { Text("Clear") }
                                }
                            }

                            Spacer(modifier = Modifier.height(14.dp))
                            Text("Blocking Profile", style = MaterialTheme.typography.labelMedium, color = AetherTextSecondary)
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
                                            scope.launch {
                                                reloadConfigAsync()
                                                feedbackBanner = "${profile.label}: ${profile.summary}"
                                            }
                                        },
                                        label = { Text(profile.label) },
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(12.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Daily Unlock Tokens", style = MaterialTheme.typography.labelMedium, color = AetherTextSecondary)
                                ToolTag(text = "$tokensLeft LEFT", accent = if (tokensLeft > 0) AetherSuccess else AetherError)
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        val until = LockdownPolicyEngine.grantTemporaryUnlock(context, lockCfg.defaultTempUnlockMinutes)
                                        scope.launch {
                                            reloadConfigAsync()
                                            feedbackBanner = if (until > 0L) "Temp unlock active (${lockCfg.defaultTempUnlockMinutes}m)."
                                            else "Unlock denied — Exam Mode or 0 tokens left."
                                        }
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) {
                                    Icon(Icons.Outlined.LockOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Unlock ${lockCfg.defaultTempUnlockMinutes}m")
                                }
                                OutlinedButton(
                                    onClick = {
                                        LockdownPolicyEngine.clearTemporaryUnlock(context)
                                        scope.launch {
                                            reloadConfigAsync()
                                            feedbackBanner = "Re-locked immediately."
                                        }
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) {
                                    Icon(Icons.Outlined.Shield, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Re-lock")
                                }
                                OutlinedButton(
                                    onClick = { showOverrideDialog = true },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) {
                                    Icon(Icons.Outlined.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Override")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showOverrideDialog) {
        AlertDialog(
            onDismissRequest = { showOverrideDialog = false },
            title = { Text("Audited Emergency Override") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Override is permanently logged. Enter a brief reason and PIN (if set).",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = overrideReason,
                        onValueChange = { overrideReason = it },
                        label = { Text("Reason") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = overridePin,
                        onValueChange = { overridePin = it },
                        label = { Text("PIN (if configured)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val (_, msg) = LockdownPolicyEngine.emergencyOverride(context, overrideReason, overridePin)
                        feedbackBanner = msg
                        overrideReason = ""
                        overridePin = ""
                        showOverrideDialog = false
                        scope.launch { reloadConfigAsync() }
                    }
                ) { Text("Confirm") }
            },
            dismissButton = {
                TextButton(onClick = { showOverrideDialog = false }) { Text("Cancel") }
            }
        )
    }
}

private fun badgeTintForPackage(pkg: String): Color {
    val palette = listOf(
        Color(0xFF56B0FF),
        Color(0xFF4CD6A9),
        Color(0xFFE47D83),
        Color(0xFFE8BA72),
        Color(0xFF9E8CFF),
        Color(0xFF63D2FF)
    )
    val idx = (pkg.hashCode() and 0x7FFFFFFF) % palette.size
    return palette[idx]
}
