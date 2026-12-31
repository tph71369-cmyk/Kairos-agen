package com.kairos.agent.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.skills.BlockingProfile
import com.kairos.agent.skills.DomainAddResult
import com.kairos.agent.skills.FirewallMode
import com.kairos.agent.skills.MorningWakeupScheduler
import com.kairos.agent.skills.NightShieldManager
import com.kairos.agent.skills.PlanPriority
import com.kairos.agent.skills.ProtocolExecutor
import com.kairos.agent.skills.StudyDnsFirewallService
import com.kairos.agent.skills.TomorrowPlanStore
import com.kairos.agent.skills.WebsiteCategory
import com.kairos.agent.skills.WebsitePolicyStore
import com.kairos.agent.ui.components.AetherSurfaceCard
import com.kairos.agent.ui.components.AetherToggleSwitch
import com.kairos.agent.ui.components.KairosUnderlineTabs
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherAccentBright
import com.kairos.agent.ui.theme.AetherBgPrimary
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherError
import com.kairos.agent.ui.theme.AetherOnAccent
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherTextMuted
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import com.kairos.agent.ui.theme.AetherWarning

private enum class CompanionTab(val label: String, val tag: String) {
    FIREWALL("Firewall", "companion_tab_firewall"),
    NIGHT_SHIELD("Night Shield", "companion_tab_night_shield"),
    TOMORROW("Tomorrow", "companion_tab_tomorrow"),
    MOVIE("Movie", "companion_tab_movie"),
    ROUTINE("Routine", "companion_tab_routine")
}

@Composable
fun StudyCompanionScreen(
    assistantName: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var activeTab by remember { mutableStateOf(CompanionTab.FIREWALL) }
    var banner by remember { mutableStateOf<String?>(null) }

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
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("companion_back_button")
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
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Study Companion Hub",
                        style = MaterialTheme.typography.titleLarge,
                        color = AetherTextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Managed by $assistantName · Honest on-device protection",
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherTextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            KairosUnderlineTabs(
                items = CompanionTab.entries,
                selected = activeTab,
                labelOf = { it.label },
                tagOf = { it.tag },
                onSelect = {
                    activeTab = it
                    banner = null
                },
                modifier = Modifier.padding(horizontal = 12.dp)
            )

            if (!banner.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = AetherAccent.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, AetherAccent.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = banner.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = AetherTextPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { banner = null }) {
                            Text("OK", color = AetherAccentBright)
                        }
                    }
                }
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when (activeTab) {
                    CompanionTab.FIREWALL -> item("tab_firewall") {
                        FirewallPolicyTab(context = context, onBanner = { banner = it })
                    }
                    CompanionTab.NIGHT_SHIELD -> item("tab_night_shield") {
                        NightShieldTab(context = context, onBanner = { banner = it })
                    }
                    CompanionTab.TOMORROW -> item("tab_tomorrow") {
                        TomorrowSetupTab(context = context, onBanner = { banner = it })
                    }
                    CompanionTab.MOVIE -> item("tab_movie") {
                        PersonalMovieTab(context = context, onBanner = { banner = it })
                    }
                    CompanionTab.ROUTINE -> item("tab_routine") {
                        MedicationRoutineTab(context = context, onBanner = { banner = it })
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FirewallPolicyTab(context: Context, onBanner: (String) -> Unit) {
    val vpnState by StudyDnsFirewallService.state.collectAsStateWithLifecycle()
    var policy by remember { mutableStateOf(WebsitePolicyStore.load(context)) }
    var domainInput by remember { mutableStateOf("") }
    var labelInput by remember { mutableStateOf("") }
    var addAsAllow by remember { mutableStateOf(true) }
    var showImportDialog by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf("") }

    val vpnPrepareLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            StudyDnsFirewallService.start(context)
            onBanner("VPN DNS Firewall started.")
        } else {
            onBanner("VPN permission denied — firewall cannot run until granted.")
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AetherSurfaceCard(highlighted = vpnState.active) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (vpnState.active) "DNS Firewall Active" else "DNS Firewall Stopped",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = AetherTextPrimary
                    )
                    Text(
                        text = "Forwarded: ${vpnState.forwardedCount} · Cache: ${vpnState.cacheHits} · Blocked: ${vpnState.blockedCount}",
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherTextSecondary
                    )
                    if (vpnState.lastBlockedDomain.isNotBlank()) {
                        Text(
                            text = "Last blocked: ${vpnState.lastBlockedDomain}",
                            style = MaterialTheme.typography.labelSmall,
                            color = AetherWarning
                        )
                    }
                    if (vpnState.lastError.isNotBlank()) {
                        Text(
                            text = "Error: ${vpnState.lastError}",
                            style = MaterialTheme.typography.labelSmall,
                            color = AetherError
                        )
                    }
                }
                ToolTag(
                    text = if (vpnState.active) "ON" else "OFF",
                    accent = if (vpnState.active) AetherSuccess else AetherTextMuted
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        if (vpnState.active) {
                            StudyDnsFirewallService.stop(context)
                            onBanner("DNS Firewall stopped.")
                        } else {
                            val prep = StudyDnsFirewallService.prepareIntent(context)
                            if (prep != null) vpnPrepareLauncher.launch(prep)
                            else {
                                StudyDnsFirewallService.start(context)
                                onBanner("DNS Firewall started.")
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AetherAccent, contentColor = AetherOnAccent),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("firewall_toggle_vpn")
                ) {
                    Icon(Icons.Outlined.Shield, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (vpnState.active) "Stop Firewall" else "Start Firewall")
                }
                OutlinedButton(
                    onClick = {
                        val added = WebsitePolicyStore.applyEducationalPresets(context)
                        policy = WebsitePolicyStore.load(context)
                        onBanner(if (added > 0) "Added $added educational presets." else "All educational presets already added.")
                    },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("firewall_apply_presets")
                ) { Text("Presets") }
            }
        }

        AetherSurfaceCard {
            Text("Firewall Mode", style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FirewallMode.entries.forEach { mode ->
                    FilterChip(
                        selected = policy.mode == mode,
                        onClick = {
                            policy = WebsitePolicyStore.setMode(context, mode)
                            onBanner("Switched to ${mode.label}.")
                        },
                        label = { Text(mode.label) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("firewall_mode_${mode.name.lowercase()}")
                    )
                }
            }
            Text(policy.mode.summary, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
            Spacer(modifier = Modifier.height(8.dp))
            Text("Blocked Categories", style = MaterialTheme.typography.labelMedium, color = AetherTextSecondary)
            Spacer(modifier = Modifier.height(4.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    WebsiteCategory.SOCIAL_MEDIA,
                    WebsiteCategory.SHORT_FORM,
                    WebsiteCategory.GENERAL_DISTRACTION
                ).forEach { cat ->
                    val on = cat in policy.enabledCategories
                    FilterChip(
                        selected = on,
                        onClick = { policy = WebsitePolicyStore.toggleCategory(context, cat, !on) },
                        label = { Text(cat.label) },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
            }
        }

        AetherSurfaceCard {
            Text("Add Website Rule", style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
            Spacer(modifier = Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = addAsAllow, onClick = { addAsAllow = true }, label = { Text("Allowlist") }, modifier = Modifier.heightIn(min = 48.dp))
                FilterChip(selected = !addAsAllow, onClick = { addAsAllow = false }, label = { Text("Blocklist") }, modifier = Modifier.heightIn(min = 48.dp))
            }
            OutlinedTextField(
                value = domainInput,
                onValueChange = { domainInput = it },
                label = { Text("Domain (e.g. ncert.nic.in)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("firewall_domain_input")
            )
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = labelInput,
                onValueChange = { labelInput = it },
                label = { Text("Label (optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        when (val res = WebsitePolicyStore.addDomain(context, domainInput, addAsAllow, labelInput)) {
                            is DomainAddResult.Added -> {
                                policy = WebsitePolicyStore.load(context)
                                domainInput = ""
                                labelInput = ""
                                onBanner("Added ${res.rule.domain} to ${if (addAsAllow) "Allowlist" else "Blocklist"}.")
                            }
                            is DomainAddResult.Duplicate -> onBanner("${res.domain} is already listed.")
                            is DomainAddResult.Invalid -> onBanner(res.reason)
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("firewall_add_domain")
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Add Domain")
                }
                OutlinedButton(
                    onClick = {
                        val json = WebsitePolicyStore.exportJson(context)
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("kairos-website-policy", json))
                        onBanner("Policy JSON copied to clipboard.")
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("Export") }
                OutlinedButton(
                    onClick = { showImportDialog = true },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("Import") }
            }
        }

        val shownRules = if (addAsAllow) policy.allowlist else policy.blocklist
        AetherSurfaceCard {
            Text(
                text = if (addAsAllow) "Allowlist (${policy.allowlist.size})" else "Blocklist (${policy.blocklist.size})",
                style = MaterialTheme.typography.titleSmall,
                color = AetherTextPrimary
            )
            Spacer(modifier = Modifier.height(6.dp))
            shownRules.forEachIndexed { idx, rule ->
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(rule.domain, style = MaterialTheme.typography.bodyMedium, color = AetherTextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${rule.label} · ${rule.category.label}", style = MaterialTheme.typography.labelSmall, color = AetherTextMuted, maxLines = 1)
                    }
                    AetherToggleSwitch(
                        checked = rule.enabled,
                        onCheckedChange = { enabled ->
                            policy = WebsitePolicyStore.toggleRule(context, rule.domain, rule.isAllowlist, enabled)
                        }
                    )
                    IconButton(onClick = {
                        policy = WebsitePolicyStore.removeDomain(context, rule.domain, rule.isAllowlist)
                    }) {
                        Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete ${rule.domain}", tint = AetherError)
                    }
                }
                if (idx < shownRules.lastIndex) HorizontalDivider(color = AetherBorder.copy(alpha = 0.6f))
            }
        }

        AetherSurfaceCard(borderColor = AetherWarning.copy(alpha = 0.45f)) {
            Text("Honest DNS Limitation", style = MaterialTheme.typography.labelMedium, color = AetherWarning)
            Spacer(modifier = Modifier.height(4.dp))
            Text(WebsitePolicyStore.DOH_DOT_QUIC_LIMITATION_NOTE, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
        }
    }

    if (showImportDialog) {
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            title = { Text("Import Website Policy JSON") },
            text = {
                OutlinedTextField(
                    value = importText,
                    onValueChange = { importText = it },
                    label = { Text("Paste JSON") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp)
                )
            },
            confirmButton = {
                Button(onClick = {
                    val res = WebsitePolicyStore.importJson(context, importText)
                    policy = WebsitePolicyStore.load(context)
                    onBanner(res.fold({ "Imported $it domain rules." }, { "Invalid JSON: ${it.message}" }))
                    showImportDialog = false
                }) { Text("Import") }
            },
            dismissButton = { TextButton(onClick = { showImportDialog = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun NightShieldTab(context: Context, onBanner: (String) -> Unit) {
    var cfg by remember { mutableStateOf(NightShieldManager.loadConfig(context)) }
    var startText by remember(cfg) { mutableStateOf(cfg.formattedStart()) }
    var endText by remember(cfg) { mutableStateOf(cfg.formattedEnd()) }
    val protectedCount = remember { NightShieldManager.resolvePermanentProtectedPackages(context).size }
    val activeNow = NightShieldManager.isInCurfewWindow(cfg)

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AetherSurfaceCard(highlighted = activeNow) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Automatic Night Shield", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = AetherTextPrimary)
                    Text(
                        text = if (activeNow) "Curfew ACTIVE (${cfg.formattedStart()}–${cfg.formattedEnd()})"
                        else "Scheduled ${cfg.formattedStart()}–${cfg.formattedEnd()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (activeNow) AetherAccentBright else AetherTextSecondary
                    )
                }
                AetherToggleSwitch(
                    checked = cfg.enabled,
                    onCheckedChange = { enabled ->
                        val next = cfg.copy(enabled = enabled)
                        NightShieldManager.saveConfig(context, next)
                        cfg = next
                        onBanner(if (enabled) "Night Shield armed." else "Night Shield disabled.")
                    },
                    modifier = Modifier.testTag("night_shield_enable_switch")
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = startText,
                    onValueChange = { startText = it },
                    label = { Text("Start (HH:MM)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = endText,
                    onValueChange = { endText = it },
                    label = { Text("End (HH:MM)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val s = parseHm(startText)
                        val e = parseHm(endText)
                        if (s == null || e == null) {
                            onBanner("Use HH:MM format (e.g. 21:30 and 05:00).")
                        } else {
                            val next = cfg.copy(startHour = s.first, startMinute = s.second, endHour = e.first, endMinute = e.second)
                            NightShieldManager.saveConfig(context, next)
                            cfg = next
                            onBanner("Saved curfew ${next.formattedStart()}–${next.formattedEnd()}.")
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("night_shield_save")
                ) { Text("Save Schedule") }
                OutlinedButton(
                    onClick = {
                        val res = ProtocolExecutor.executeNightShield(context, active = !activeNow)
                        onBanner(res.summary)
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text(if (activeNow) "End Now" else "Run Now") }
            }
        }

        AetherSurfaceCard {
            Text("Permanently Protected Apps ($protectedCount resolved)", style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Clock/Alarms, WhatsApp, Phone Dialer, Emergency UI, and Kairos Agent are dynamically resolved and stay reachable during Night Shield.",
                style = MaterialTheme.typography.bodySmall,
                color = AetherTextSecondary
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        NightShieldManager.grantEmergencyOverride(context, minutes = 15)
                        cfg = NightShieldManager.loadConfig(context)
                        onBanner("15-minute emergency override granted.")
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("15m Emergency Override") }
                if (cfg.emergencyOverrideUntilMs > System.currentTimeMillis()) {
                    TextButton(onClick = {
                        NightShieldManager.clearEmergencyOverride(context)
                        cfg = NightShieldManager.loadConfig(context)
                        onBanner("Emergency override cleared.")
                    }) { Text("Clear Override") }
                }
            }
        }

        AetherSurfaceCard(borderColor = AetherWarning.copy(alpha = 0.45f)) {
            Text("Third-Party Blocker Limitation", style = MaterialTheme.typography.labelMedium, color = AetherWarning)
            Spacer(modifier = Modifier.height(4.dp))
            Text(NightShieldManager.THIRD_PARTY_LIMITATION_NOTE, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TomorrowSetupTab(context: Context, onBanner: (String) -> Unit) {
    var plan by remember { mutableStateOf(TomorrowPlanStore.load(context)) }
    var rawPlanDraft by remember { mutableStateOf("") }
    var wakeTimeDraft by remember(plan) { mutableStateOf("%02d:%02d".format(plan.wakeAlarmHour, plan.wakeAlarmMinute)) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AetherSurfaceCard {
            Text("Tomorrow Setup (Night Planning)", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = AetherTextPrimary)
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Type or dictate tomorrow's plan. Kairos parses tasks and only explicitly stated times — never invented deadlines.",
                style = MaterialTheme.typography.bodySmall,
                color = AetherTextSecondary
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = rawPlanDraft,
                onValueChange = { rawPlanDraft = it },
                label = { Text("e.g. Finish Physics chapter 3 at 6am; solve 10 maths problems") },
                minLines = 2,
                modifier = Modifier.fillMaxWidth().testTag("tomorrow_raw_input")
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val parsed = TomorrowPlanStore.parseNaturalPlan(rawPlanDraft, plan.dateKey)
                        if (parsed.isEmpty()) onBanner("Write at least one task to parse.")
                        else {
                            val next = plan.copy(tasks = plan.tasks + parsed)
                            TomorrowPlanStore.save(context, next)
                            plan = next
                            rawPlanDraft = ""
                            onBanner("Added ${parsed.size} planned task(s).")
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("tomorrow_parse_btn")
                ) { Text("Parse Plan") }
                OutlinedButton(
                    onClick = {
                        val res = ProtocolExecutor.executeMorningFocus(context, triggerSource = "manual", force = true)
                        onBanner(res.summary)
                    },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("tomorrow_run_morning_focus")
                ) { Text("Start Morning Focus") }
            }
        }

        AetherSurfaceCard {
            Text("Wake Alarm & Blocking Profile", style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = wakeTimeDraft,
                onValueChange = { wakeTimeDraft = it },
                label = { Text("Wake Alarm (HH:MM)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BlockingProfile.entries.forEach { profile ->
                    FilterChip(
                        selected = plan.blockingProfile == profile,
                        onClick = { plan = plan.copy(blockingProfile = profile) },
                        label = { Text(profile.label) },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = {
                    val hm = parseHm(wakeTimeDraft)
                    if (hm == null) onBanner("Use HH:MM format (e.g. 05:00).")
                    else {
                        val next = plan.copy(wakeAlarmHour = hm.first, wakeAlarmMinute = hm.second)
                        TomorrowPlanStore.save(context, next)
                        MorningWakeupScheduler.scheduleDaily(context, hm.first, hm.second)
                        plan = next
                        onBanner("Saved plan & armed Morning Focus alarm for %02d:%02d.".format(hm.first, hm.second))
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("tomorrow_save_alarm")
            ) { Text("Save Plan & Arm Morning Alarm") }
        }

        AetherSurfaceCard {
            Text("Planned Tasks (${plan.tasks.size})", style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
            if (plan.tasks.isEmpty()) {
                Text("No tasks planned for ${plan.dateKey} yet.", style = MaterialTheme.typography.bodySmall, color = AetherTextMuted, modifier = Modifier.padding(top = 6.dp))
            } else {
                Spacer(modifier = Modifier.height(6.dp))
                plan.tasks.forEachIndexed { idx, task ->
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        IconButton(onClick = {
                            val nextTasks = plan.tasks.map { if (it.id == task.id) it.copy(completed = !it.completed) else it }
                            val next = plan.copy(tasks = nextTasks)
                            TomorrowPlanStore.save(context, next)
                            plan = next
                        }) {
                            Icon(
                                imageVector = if (task.completed) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                                contentDescription = "Toggle task done",
                                tint = if (task.completed) AetherSuccess else AetherTextSecondary
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = task.title,
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    textDecoration = if (task.completed) TextDecoration.LineThrough else TextDecoration.None
                                ),
                                color = if (task.completed) AetherTextMuted else AetherTextPrimary
                            )
                            val meta = listOfNotNull(
                                task.priority.label,
                                task.subject.takeIf { it.isNotBlank() },
                                task.suggestedSlot.takeIf { it.isNotBlank() }
                            ).joinToString(" · ")
                            Text(meta, style = MaterialTheme.typography.labelSmall, color = if (task.priority == PlanPriority.HIGH) AetherAccentBright else AetherTextMuted)
                        }
                        IconButton(onClick = {
                            val next = plan.copy(tasks = plan.tasks.filterNot { it.id == task.id })
                            TomorrowPlanStore.save(context, next)
                            plan = next
                        }) {
                            Icon(Icons.Outlined.DeleteOutline, contentDescription = "Remove task", tint = AetherError)
                        }
                    }
                    if (idx < plan.tasks.lastIndex) HorizontalDivider(color = AetherBorder.copy(alpha = 0.5f))
                }
            }
        }
    }
}

private fun parseHm(raw: String): Pair<Int, Int>? {
    val parts = raw.trim().split(":")
    if (parts.size != 2) return null
    val h = parts[0].trim().toIntOrNull() ?: return null
    val m = parts[1].trim().toIntOrNull() ?: return null
    if (h !in 0..23 || m !in 0..59) return null
    return h to m
}
