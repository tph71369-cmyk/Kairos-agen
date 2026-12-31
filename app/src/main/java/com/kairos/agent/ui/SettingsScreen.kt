package com.kairos.agent.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.kairos.agent.brain.DialogTestResult
import com.kairos.agent.brain.DialogTestRunner
import com.kairos.agent.core.CallSpeakMode
import com.kairos.agent.core.CloudCallProvider
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.core.PersonaStyle
import com.kairos.agent.core.ProviderOrderMode
import com.kairos.agent.core.SettingBoolKey
import com.kairos.agent.core.SettingStringKey
import com.kairos.agent.core.SttLanguage
import com.kairos.agent.core.WakeWordMode
import com.kairos.agent.device.DeviceIntents
import com.kairos.agent.ui.components.HudCard
import com.kairos.agent.ui.theme.StateLimitedCoral
import com.kairos.agent.ui.theme.StateListeningGreen
import com.kairos.agent.voice.SttEngineTestReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(
    settings: KairosSettings,
    voskStatus: String,
    sttTestRunning: Boolean,
    sttTestReports: List<SttEngineTestReport>,
    llmTestRunning: Boolean,
    llmTestReports: List<com.kairos.agent.brain.LlmEngineTestReport>,
    micCalRunning: Boolean,
    micCalStatus: String,
    wakeTestRunning: Boolean,
    wakeTestResult: String,
    onUpdateString: (SettingStringKey, String) -> Unit,
    onUpdateBool: (SettingBoolKey, Boolean) -> Unit,
    onUpdatePersona: (PersonaStyle) -> Unit,
    onUpdateSttLanguage: (SttLanguage) -> Unit,
    onUpdateWakeWordMode: (WakeWordMode) -> Unit,
    onUpdateFollowUpWindowSec: (Int) -> Unit,
    onUpdateWakeIdleMinutes: (Int) -> Unit,
    onRunSttEngineTest: () -> Unit,
    onRunLlmEngineTest: () -> Unit,
    onRunWakeWordTest: () -> Unit,
    onRunMicCalibration: () -> Unit,
    onResetModelDefaults: () -> Unit,
    onBuildBackupJson: suspend () -> String,
    onRestoreBackupJson: suspend (String) -> String,
    onOpenReadiness: () -> Unit,
    onOpenLogs: () -> Unit,
    dialogTestResults: List<DialogTestResult> = emptyList(),
    onRunDialogTests: () -> Unit = {},
    skills: List<com.kairos.agent.memory.SkillEntity> = emptyList(),
    onToggleSkill: (com.kairos.agent.memory.SkillEntity, Boolean) -> Unit = { _, _ -> },
    onDeleteSkill: (Long) -> Unit = {},
    onEditSkill: (com.kairos.agent.memory.SkillEntity) -> Unit = {},
    onReRecordSkill: (com.kairos.agent.memory.SkillEntity) -> Unit = {},
    onTestRunSkill: (com.kairos.agent.memory.SkillEntity) -> Unit = {},
    onStartTeachMode: () -> Unit = {},
    activeTtsModel: String = "",
    lastTtsError: String = "",
    onClearTtsCache: () -> Unit = {},
    providerHealthPills: List<Pair<String, String>> = emptyList(),
    routingTestResults: List<com.kairos.agent.voice.VoiceCoordinator.RoutingSampleResult> = emptyList(),
    onRunRoutingTests: () -> Unit = {},
    onUpdateProviderOrderMode: (ProviderOrderMode) -> Unit = {},
    onUpdateCallSpeakMode: (CallSpeakMode) -> Unit = {},
    onUpdateCloudCallProvider: (CloudCallProvider) -> Unit = {},
    onUpdateSpeakerSettleDelayMs: (Int) -> Unit = {},
    onUpdateSpeakerVolumePercent: (Int) -> Unit = {},
    cloudAuthTokenInitial: String = "",
    onSaveCloudAuthToken: (String) -> Unit = {},
    onTestCloudCallEndpoint: suspend (String, String) -> Pair<Boolean, String> = { _, _ -> false to "Not configured" },
    onOpenStudyCompanion: () -> Unit = {},
    onOpenTimeArchaeologist: () -> Unit = {},
    onOpenPrivacySentinel: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var backupStatus by remember { mutableStateOf("") }
    var backupIsError by remember { mutableStateOf(false) }
    var dialogCopiedNotice by remember { mutableStateOf("") }
    var cloudTokenDraft by remember(cloudAuthTokenInitial) { mutableStateOf(cloudAuthTokenInitial) }
    var cloudTestRunning by remember { mutableStateOf(false) }
    var cloudTestStatus by remember { mutableStateOf("") }
    var cloudTestOk by remember { mutableStateOf(false) }

    val exportBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val json = onBuildBackupJson()
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                    } ?: error("Could not open file for writing")
                }
            }.onSuccess {
                backupIsError = false
                backupStatus = "Backup saved (settings, API keys & memories)."
            }.onFailure { err ->
                backupIsError = true
                backupStatus = "Export failed: ${err.message ?: "unknown error"}"
            }
        }
    }

    val importBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val raw = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: error("Could not open file for reading")
                }
                onRestoreBackupJson(raw)
            }.onSuccess { summary ->
                backupIsError = false
                backupStatus = summary
            }.onFailure { err ->
                backupIsError = true
                backupStatus = "Import failed: ${err.message ?: "invalid backup file"}"
            }
        }
    }

    var query by remember { mutableStateOf("") }
    val expanded = remember {
        mutableStateMapOf(
            "assistant_identity" to true,
            "ai_search" to true,
            "spotify_playlists" to true,
            "protocols" to true,
            "diagnostics" to true,
            "backup" to true,
            "voice" to true,
            "models" to true,
            "skills" to true,
            "memory" to false,
            "device" to false,
            "routines" to false,
            "advanced" to true
        )
    }

    fun matches(vararg terms: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        return terms.any { it.lowercase().contains(q) }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 760.dp)
            .padding(horizontal = 16.dp)
    ) {
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.settings_title),
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = stringResource(R.string.settings_saved_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(12.dp))

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
            placeholder = { Text(stringResource(R.string.settings_search_hint)) },
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("settings_search_input")
        )

        Spacer(modifier = Modifier.height(12.dp))

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (matches("assistant", "name", "orin", "nyro", "kairos", "jarvis", "identity", "study", "companion", "firewall", "allowlist", "night", "shield", "movie", "tomorrow", "medication", "routine", "usage", "archaeologist")) {
                item(key = "section_assistant_identity") {
                    var nameDraft by remember(settings.assistantName) {
                        mutableStateOf(settings.effectiveAssistantName())
                    }
                    var nameSavedNote by remember { mutableStateOf("") }
                    CollapsibleSettingsCard(
                        icon = Icons.Outlined.Tune,
                        title = "Assistant Identity & Companion",
                        isExpanded = query.isNotBlank() || (expanded["assistant_identity"] == true),
                        onToggle = { expanded["assistant_identity"] = !(expanded["assistant_identity"] ?: false) }
                    ) {
                        Text(
                            text = "Customize your assistant's display and persona name (default: ${com.kairos.agent.core.AgentConfig.DEFAULT_ASSISTANT_NAME}). Updates chat, overlay, home tile, and AI system prompts.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        EditableSettingField(
                            label = "Assistant Name",
                            value = nameDraft,
                            onCommit = { nameDraft = it },
                            tag = "setting_assistant_name"
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Button(
                                onClick = {
                                    val clean = nameDraft.trim().ifBlank { com.kairos.agent.core.AgentConfig.DEFAULT_ASSISTANT_NAME }
                                    nameDraft = clean
                                    onUpdateString(SettingStringKey.ASSISTANT_NAME, clean)
                                    nameSavedNote = "Saved as \"$clean\"."
                                },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("setting_assistant_name_save")
                            ) { Text("Save Name") }
                            TextButton(
                                onClick = {
                                    val def = com.kairos.agent.core.AgentConfig.DEFAULT_ASSISTANT_NAME
                                    nameDraft = def
                                    onUpdateString(SettingStringKey.ASSISTANT_NAME, def)
                                    nameSavedNote = "Reset to \"$def\"."
                                },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) { Text("Reset (${com.kairos.agent.core.AgentConfig.DEFAULT_ASSISTANT_NAME})") }
                        }
                        if (nameSavedNote.isNotBlank()) {
                            Text(
                                text = nameSavedNote,
                                style = MaterialTheme.typography.labelSmall,
                                color = StateListeningGreen
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        HorizontalDivider(color = com.kairos.agent.ui.theme.AetherBorder)
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "Study Companion Hub",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Manage VPN Website Allowlist, Night Shield curfew, Tomorrow Setup & Morning Focus, Personal Movie Protocol, and optional Medication-Aware Routine.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(
                            onClick = onOpenStudyCompanion,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("settings_open_study_companion")
                        ) {
                            Icon(Icons.Outlined.VerifiedUser, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Open Study Companion Hub")
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        HorizontalDivider(color = com.kairos.agent.ui.theme.AetherBorder)
                        Spacer(modifier = Modifier.height(10.dp))
                        val settingsLifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
                        var usageRefreshTick by remember { androidx.compose.runtime.mutableIntStateOf(0) }
                        androidx.compose.runtime.DisposableEffect(settingsLifecycleOwner) {
                            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                                if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                                    usageRefreshTick++
                                }
                            }
                            settingsLifecycleOwner.lifecycle.addObserver(observer)
                            onDispose { settingsLifecycleOwner.lifecycle.removeObserver(observer) }
                        }
                        val usageGranted = remember(context, usageRefreshTick) {
                            com.kairos.agent.core.UsageAccessHelper.isUsageAccessGranted(context)
                        }
                        Text(
                            text = "Optional Usage Access (Time Archaeologist)",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = com.kairos.agent.core.UsageAccessHelper.EXPLANATION,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedButton(
                            onClick = { com.kairos.agent.core.UsageAccessHelper.openUsageAccessSettings(context) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("settings_usage_access_button")
                        ) {
                            Text(if (usageGranted) "Usage Access Granted (Manage)" else "Open Usage Access Settings")
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onOpenTimeArchaeologist,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("settings_open_time_archaeologist")
                            ) {
                                Text("Time Archaeologist")
                            }
                            OutlinedButton(
                                onClick = onOpenPrivacySentinel,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("settings_open_privacy_sentinel")
                            ) {
                                Text("Privacy Sentinel")
                            }
                        }
                    }
                }
            }
            if (matches("ai", "search", "serpapi", "google", "maps", "news", "lens", "key")) {
                item(key = "section_ai_search") {
                    var serpApiKeyDraft by remember {
                        mutableStateOf(com.kairos.agent.core.ApiKeyProvider.getSerpApiKey(context))
                    }
                    var serpApiSaved by remember {
                        mutableStateOf(com.kairos.agent.core.ApiKeyProvider.hasSerpApiKey(context))
                    }
                    CollapsibleSettingsCard(
                        icon = Icons.Outlined.Search,
                        title = "AI & Search",
                        isExpanded = query.isNotBlank() || (expanded["ai_search"] == true),
                        onToggle = { expanded["ai_search"] = !(expanded["ai_search"] ?: false) }
                    ) {
                        Text(
                            text = "SerpApi Key (${if (serpApiSaved) "saved" else "not set"}) · 1 key for Google, Maps, News, Lens, Images, Shopping, YouTube & Scholar.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        EditableSettingField(
                            label = "SerpApi Key",
                            value = serpApiKeyDraft,
                            isSecret = true,
                            onCommit = { serpApiKeyDraft = it.trim() },
                            tag = "setting_serpapi_key"
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    com.kairos.agent.core.ApiKeyProvider.setSerpApiKey(context, serpApiKeyDraft)
                                    serpApiKeyDraft = com.kairos.agent.core.ApiKeyProvider.getSerpApiKey(context)
                                    serpApiSaved = com.kairos.agent.core.ApiKeyProvider.hasSerpApiKey(context)
                                },
                                modifier = Modifier.testTag("setting_serpapi_save")
                            ) { Text("Save") }
                            if (serpApiSaved) {
                                TextButton(
                                    onClick = {
                                        com.kairos.agent.core.ApiKeyProvider.clearSerpApiKey(context)
                                        serpApiKeyDraft = ""
                                        serpApiSaved = false
                                    },
                                    modifier = Modifier.testTag("setting_serpapi_clear")
                                ) { Text("Clear") }
                            }
                        }
                    }
                }
            }

            if (matches("spotify", "playlist", "music", "focus", "uri", "link")) {
                item(key = "section_spotify_playlists") {
                    var playlists by remember {
                        mutableStateOf(com.kairos.agent.skills.SpotifyUriConfig.getSavedPlaylists(context))
                    }
                    var nameInput by remember { mutableStateOf("") }
                    var uriInput by remember { mutableStateOf("") }
                    CollapsibleSettingsCard(
                        icon = Icons.Outlined.MusicNote,
                        title = "Spotify Playlists",
                        isExpanded = query.isNotBlank() || (expanded["spotify_playlists"] == true),
                        onToggle = { expanded["spotify_playlists"] = !(expanded["spotify_playlists"] ?: false) }
                    ) {
                        Text(
                            text = "Accepts https://open.spotify.com/playlist/... or spotify:playlist:<ID>. Say \"play <name>\" or \"list playlists\".",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        EditableSettingField(
                            label = "Name",
                            value = nameInput,
                            onCommit = { nameInput = it },
                            tag = "setting_spotify_name"
                        )
                        EditableSettingField(
                            label = "Spotify link / URI",
                            value = uriInput,
                            onCommit = { uriInput = it },
                            tag = "setting_spotify_uri"
                        )
                        Button(
                            onClick = {
                                if (nameInput.isNotBlank() && uriInput.isNotBlank()) {
                                    playlists = com.kairos.agent.skills.SpotifyUriConfig.addOrUpdatePlaylist(
                                        context, nameInput, uriInput
                                    )
                                    nameInput = ""
                                    uriInput = ""
                                }
                            },
                            modifier = Modifier.testTag("setting_spotify_add")
                        ) { Text("Add") }
                        Spacer(modifier = Modifier.height(8.dp))
                        playlists.forEach { pl ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(pl.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                                    Text(
                                        com.kairos.agent.skills.SpotifyUriConfig.normalizePlaylistUri(pl.uriOrUrl),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                                TextButton(
                                    onClick = {
                                        playlists = com.kairos.agent.skills.SpotifyUriConfig.deletePlaylist(context, pl.name)
                                    },
                                    modifier = Modifier.testTag("setting_spotify_delete_${pl.name.lowercase()}")
                                ) { Text("Delete") }
                            }
                        }
                    }
                }
            }

            if (matches("protocol", "focus", "lockdown", "stand down", "guard", "threat", "camera", "blocker", "pin", "study", "movie", "noise", "roommate", "coach")) {
                item(key = "section_protocols") {
                    CollapsibleSettingsCard(
                        icon = Icons.Outlined.Security,
                        title = "Protocols & Guard",
                        isExpanded = query.isNotBlank() || (expanded["protocols"] == true),
                        onToggle = { expanded["protocols"] = !(expanded["protocols"] ?: false) }
                    ) {
                        var cfg by remember { mutableStateOf(com.kairos.agent.skills.LockdownPolicyEngine.loadConfig(context)) }
                        var pinDraft by remember { mutableStateOf("") }
                        var protocolTelemetry by remember {
                            mutableStateOf(com.kairos.agent.skills.ProtocolExecutor.lastResult?.telemetryLine().orEmpty())
                        }
                        var noiseEnabled by remember {
                            mutableStateOf(com.kairos.agent.skills.StudyCoachMonitor.isRoomNoiseEnabled(context))
                        }
                        var noisePhrase by remember {
                            mutableStateOf(com.kairos.agent.skills.StudyCoachMonitor.getAnnouncePhrase(context))
                        }
                        val rewardSnap = remember(protocolTelemetry) {
                            com.kairos.agent.skills.RewardGateEngine.getSnapshot(context)
                        }

                        Text(
                            text = "Say \"protocol focus\", \"protocol lockdown\", or \"protocol stand down\". Kairos, blocker, WhatsApp & dialer/incall are unconditionally allowed.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    protocolTelemetry = com.kairos.agent.skills.ProtocolExecutor.executeFocus(context).telemetryLine()
                                },
                                modifier = Modifier.testTag("protocol_focus_btn")
                            ) { Text("Focus") }
                            Button(
                                onClick = {
                                    protocolTelemetry = com.kairos.agent.skills.ProtocolExecutor.executeLockdown(context).telemetryLine()
                                },
                                modifier = Modifier.testTag("protocol_lockdown_btn")
                            ) { Text("Lockdown") }
                            TextButton(
                                onClick = {
                                    protocolTelemetry = com.kairos.agent.skills.ProtocolExecutor.executeStandDown(context, pinDraft.ifBlank { null }).telemetryLine()
                                },
                                modifier = Modifier.testTag("protocol_stand_down_btn")
                            ) { Text("Stand Down") }
                        }
                        if (protocolTelemetry.isNotBlank()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = protocolTelemetry,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        EditableSettingField(
                            label = "blocker_package",
                            value = cfg.blockerPackage,
                            onCommit = {
                                cfg = cfg.copy(blockerPackage = it.trim())
                                com.kairos.agent.skills.LockdownPolicyEngine.saveConfig(context, cfg)
                            },
                            tag = "setting_blocker_package"
                        )
                        EditableSettingField(
                            label = "lockdown_uri",
                            value = cfg.lockdownUri,
                            onCommit = {
                                cfg = cfg.copy(lockdownUri = it.trim().ifBlank { com.kairos.agent.skills.LockdownPolicyEngine.DEFAULT_LOCKDOWN_URI })
                                com.kairos.agent.skills.LockdownPolicyEngine.saveConfig(context, cfg)
                            },
                            tag = "setting_lockdown_uri"
                        )
                        EditableSettingField(
                            label = "unlock_uri",
                            value = cfg.unlockUri,
                            onCommit = {
                                cfg = cfg.copy(unlockUri = it.trim().ifBlank { com.kairos.agent.skills.LockdownPolicyEngine.DEFAULT_UNLOCK_URI })
                                com.kairos.agent.skills.LockdownPolicyEngine.saveConfig(context, cfg)
                            },
                            tag = "setting_unlock_uri"
                        )
                        EditableSettingField(
                            label = "study_windows (e.g. 06:00-09:00,18:00-22:00)",
                            value = cfg.studyWindows,
                            onCommit = {
                                cfg = cfg.copy(studyWindows = it.trim())
                                com.kairos.agent.skills.LockdownPolicyEngine.saveConfig(context, cfg)
                            },
                            tag = "setting_study_windows"
                        )
                        EditableSettingField(
                            label = "blocked_packages (comma-separated)",
                            value = cfg.blockedPackages.joinToString(","),
                            onCommit = {
                                cfg = cfg.copy(blockedPackages = it.split(",").map { s -> s.trim().lowercase() }.filter { s -> s.isNotEmpty() }.toSet())
                                com.kairos.agent.skills.LockdownPolicyEngine.saveConfig(context, cfg)
                            },
                            tag = "setting_blocked_packages"
                        )
                        EditableSettingField(
                            label = "movie_packages (comma-separated)",
                            value = cfg.moviePackages.joinToString(","),
                            onCommit = {
                                cfg = cfg.copy(moviePackages = it.split(",").map { s -> s.trim().lowercase() }.filter { s -> s.isNotEmpty() }.toSet())
                                com.kairos.agent.skills.LockdownPolicyEngine.saveConfig(context, cfg)
                            },
                            tag = "setting_movie_packages"
                        )
                        EditableSettingField(
                            label = "blocked_keywords (comma-separated)",
                            value = cfg.blockedKeywords.joinToString(","),
                            onCommit = {
                                cfg = cfg.copy(blockedKeywords = it.split(",").map { s -> s.trim().lowercase() }.filter { s -> s.isNotEmpty() }.toSet())
                                com.kairos.agent.skills.LockdownPolicyEngine.saveConfig(context, cfg)
                            },
                            tag = "setting_blocked_keywords"
                        )
                        EditableSettingField(
                            label = "blocked_domains (comma-separated)",
                            value = cfg.blockedDomains.joinToString(","),
                            onCommit = {
                                cfg = cfg.copy(blockedDomains = it.split(",").map { s -> s.trim().lowercase() }.filter { s -> s.isNotEmpty() }.toSet())
                                com.kairos.agent.skills.LockdownPolicyEngine.saveConfig(context, cfg)
                            },
                            tag = "setting_blocked_domains"
                        )
                        EditableSettingField(
                            label = "media_daily_limit_minutes",
                            value = cfg.mediaDailyLimitMinutes.toString(),
                            onCommit = {
                                cfg = cfg.copy(mediaDailyLimitMinutes = (it.trim().toIntOrNull() ?: 60).coerceIn(1, 720))
                                com.kairos.agent.skills.LockdownPolicyEngine.saveConfig(context, cfg)
                            },
                            tag = "setting_media_daily_limit"
                        )
                        EditableSettingField(
                            label = "lockdown_cooldown_seconds",
                            value = cfg.lockdownCooldownSeconds.toString(),
                            onCommit = {
                                cfg = cfg.copy(lockdownCooldownSeconds = (it.trim().toIntOrNull() ?: 300).coerceIn(0, 3600))
                                com.kairos.agent.skills.LockdownPolicyEngine.saveConfig(context, cfg)
                            },
                            tag = "setting_lockdown_cooldown"
                        )
                        EditableSettingField(
                            label = "Stand Down / Lockdown PIN (hashed to pin_sha256)",
                            value = pinDraft,
                            isSecret = true,
                            onCommit = {
                                pinDraft = it.trim()
                                com.kairos.agent.skills.LockdownPolicyEngine.setPin(context, pinDraft)
                                cfg = com.kairos.agent.skills.LockdownPolicyEngine.loadConfig(context)
                            },
                            tag = "setting_lockdown_pin"
                        )
                        Text(
                            text = "Reward gate: tasks=${rewardSnap.completedTasks}, exam=${rewardSnap.examScorePct}%, movie=${if (rewardSnap.isMovieUnlocked) "UNLOCKED" else "LOCKED"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        SettingsToggleRow(
                            title = "room_noise_announce_enabled",
                            subtitle = "Default OFF until mic permission granted · speaks aloud on sustained noise spike (~5s, 90s cooldown)",
                            checked = noiseEnabled,
                            onCheckedChange = { want ->
                                com.kairos.agent.skills.StudyCoachMonitor.setRoomNoiseEnabled(context, want)
                                noiseEnabled = com.kairos.agent.skills.StudyCoachMonitor.isRoomNoiseEnabled(context)
                            }
                        )
                        EditableSettingField(
                            label = "room_announce_phrase",
                            value = noisePhrase,
                            onCommit = {
                                noisePhrase = it.trim().ifBlank { com.kairos.agent.skills.StudyCoachMonitor.DEFAULT_ANNOUNCE_PHRASE }
                                com.kairos.agent.skills.StudyCoachMonitor.setAnnouncePhrase(context, noisePhrase)
                            },
                            tag = "setting_room_announce_phrase"
                        )
                    }
                }
            }

            if (matches("diagnostics", "telemetry", "debug", "ram", "camera", "gesture", "frames", "dns", "tamper", "coach", "dry", "wiki", "wal")) {
                item(key = "section_diagnostics") {
                    CollapsibleSettingsCard(
                        icon = Icons.Outlined.BugReport,
                        title = "Diagnostics",
                        isExpanded = query.isNotBlank() || (expanded["diagnostics"] == true),
                        onToggle = { expanded["diagnostics"] = !(expanded["diagnostics"] ?: false) }
                    ) {
                        val serpState = if (com.kairos.agent.core.ApiKeyProvider.hasSerpApiKey(context)) "OK" else "MISSING"
                        val camState = if (com.kairos.agent.skills.FrontGestureWatcher.isRunning()) "ON" else "OFF"
                        val dnsState = com.kairos.agent.skills.LockdownPolicyEngine.isDnsFilterActive(context)
                        val tampers = com.kairos.agent.skills.LockdownPolicyEngine.getTamperAttempts(context)
                        val strikes = com.kairos.agent.skills.LockdownPolicyEngine.getStrikeCount(context)
                        val sleepNudges = com.kairos.agent.skills.StudyCoachMonitor.getSleepNudgeCount(context)
                        val noiseAlerts = com.kairos.agent.skills.StudyCoachMonitor.getNoiseAnnouncementsCount(context)
                        val agentDb = remember(context) { runCatching { com.kairos.agent.memory.AgentDb.getInstance(context) }.getOrNull() }
                        val wikiStore = remember(context) { runCatching { com.kairos.agent.memory.KairosWikiStore.getInstance(context) }.getOrNull() }
                        val walLabel = if (agentDb?.isWalEnabled() == true) "WAL" else "STD"
                        val runCount = remember(expanded["diagnostics"]) { agentDb?.getRunCount() ?: 0 }
                        val wikiCount = remember(expanded["diagnostics"]) { agentDb?.getWikiIndexCount() ?: 0 }
                        var showDryRun by remember { mutableStateOf(false) }
                        var dryRunQuery by remember { mutableStateOf("nearby coffee shops") }
                        var dryRunResults by remember { mutableStateOf<List<com.kairos.agent.brain.RouteCandidate>>(emptyList()) }
                        Text(
                            text = "CAM:$camState | SERP:$serpState | dns_filter_active:$dnsState\n" +
                                "DB:$walLabel runs=$runCount wiki=$wikiCount | tamper_attempts=$tampers strikes=$strikes\n" +
                                "sleep_nudge_count=$sleepNudges noise_announcements=$noiseAlerts\n" +
                                com.kairos.agent.skills.FrontGestureWatcher.debugStatsLine(),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Dry Run Route Inspector",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Switch(
                                checked = showDryRun,
                                onCheckedChange = { showDryRun = it },
                                modifier = Modifier.testTag("diagnostics_dry_run_toggle")
                            )
                        }
                        AnimatedVisibility(visible = showDryRun) {
                            Column(modifier = Modifier.padding(top = 8.dp)) {
                                OutlinedTextField(
                                    value = dryRunQuery,
                                    onValueChange = { dryRunQuery = it },
                                    label = { Text("Query (no side effects)") },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("diagnostics_dry_run_input")
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Button(
                                    onClick = {
                                        val ranked = com.kairos.agent.brain.TechniqueRouter.dryRunRoute(dryRunQuery, wikiStore, agentDb)
                                        dryRunResults = ranked
                                        val top = ranked.firstOrNull()
                                        agentDb?.recordRunAsync(
                                            userQuery = dryRunQuery,
                                            selectedTool = top?.tool ?: "brain.chat",
                                            technique = top?.technique ?: "ReAct",
                                            status = "dry",
                                            latencyMs = 1L,
                                            detail = com.kairos.agent.brain.TechniqueRouter.formatDryRunSummary(dryRunQuery, ranked)
                                        )
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("diagnostics_dry_run_button")
                                ) {
                                    Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Dry Run")
                                }
                                if (dryRunResults.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = dryRunResults.mapIndexed { idx, c ->
                                            "${idx + 1}. ${c.tool} [${c.technique}] (${c.score})\n   ${c.reason}"
                                        }.joinToString("\n"),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.testTag("diagnostics_dry_run_output")
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (matches("backup", "restore", "export", "import", "save", "uninstall", "upgrade", "keys", "api", "memory", "settings")) {
                item(key = "section_backup") {
                    CollapsibleSettingsCard(
                        icon = Icons.Outlined.Backup,
                        title = "Backup & Restore",
                        isExpanded = query.isNotBlank() || (expanded["backup"] == true),
                        onToggle = { expanded["backup"] = !(expanded["backup"] ?: false) }
                    ) {
                        Text(
                            text = "Save all API keys, model IDs, wake/mic calibration, and memories to a JSON file before uninstalling or switching devices.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = { exportBackupLauncher.launch("kairos-backup.json") },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("export_backup_button")
                            ) {
                                Icon(Icons.Outlined.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Export")
                            }
                            OutlinedButton(
                                onClick = { importBackupLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("import_backup_button")
                            ) {
                                Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Import")
                            }
                        }
                        if (backupStatus.isNotBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = backupStatus,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (backupIsError) StateLimitedCoral else StateListeningGreen
                            )
                        }
                    }
                }
            }

            if (matches("voice", "audio", "wake", "follow", "barge", "persona", "calibration", "mic", "stt", "vosk", "test", "language", "variant", "phrase", "lenient")) {
                item(key = "section_voice") {
                    CollapsibleSettingsCard(
                        icon = Icons.Outlined.Mic,
                        title = stringResource(R.string.settings_section_voice),
                        isExpanded = query.isNotBlank() || (expanded["voice"] == true),
                        onToggle = { expanded["voice"] = !(expanded["voice"] ?: false) }
                    ) {
                        Text(
                            text = "Wake word mode",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Off never ignores speech. Idle N min allows fast commands (stop, open, call).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            WakeWordMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = settings.wakeWordMode == mode,
                                    onClick = { onUpdateWakeWordMode(mode) },
                                    label = { Text(mode.label, maxLines = 1) },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("wake_mode_${mode.name.lowercase()}")
                                )
                            }
                        }

                        if (settings.wakeWordMode == WakeWordMode.IDLE_N_MINUTES) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Require wake word after idle (minutes)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                listOf(1, 5, 10, 15).forEach { mins ->
                                    FilterChip(
                                        selected = settings.wakeIdleMinutes == mins,
                                        onClick = { onUpdateWakeIdleMinutes(mins) },
                                        label = { Text("${mins}m") },
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Follow-up window (seconds after reply / command)",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf(10, 30, 60, 120).forEach { sec ->
                                FilterChip(
                                    selected = settings.followUpWindowSec == sec,
                                    onClick = { onUpdateFollowUpWindowSec(sec) },
                                    label = { Text("${sec}s") },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("followup_${sec}s")
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))
                        SettingsToggleRow(
                            title = "Allow barge-in",
                            subtitle = "Default OFF · when ON, requires >max(gate×3, leak×2.5) for 600ms after 800ms grace",
                            checked = settings.bargeInEnabled,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.BARGE_IN, it) }
                        )

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )

                        Text(
                            text = "STT Language",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Groq whisper-large-v3 is primary (passes \"en\" or \"ml\" when selected) with Android SpeechRecognizer fallback. Vosk is not used for commands.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            SttLanguage.entries.forEach { lang ->
                                FilterChip(
                                    selected = settings.sttLanguage == lang,
                                    onClick = { onUpdateSttLanguage(lang) },
                                    label = { Text(lang.label, maxLines = 1) },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("stt_lang_${lang.code}")
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        EditableSettingField(
                            label = "Whisper spelling hints (names, towns, custom words)",
                            value = settings.sttCustomWords,
                            onCommit = { onUpdateString(SettingStringKey.STT_CUSTOM_WORDS, it) },
                            tag = "setting_stt_custom_words"
                        )

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )

                        Text(
                            text = "Wake phrase & Vosk tuning",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        EditableSettingField(
                            label = "Wake phrase",
                            value = settings.wakePhrase,
                            onCommit = { onUpdateString(SettingStringKey.WAKE_PHRASE, it) },
                            tag = "setting_wake_phrase"
                        )
                        EditableSettingField(
                            label = "Wake variants (comma-separated)",
                            value = settings.wakeVariants,
                            onCommit = { onUpdateString(SettingStringKey.WAKE_VARIANTS, it) },
                            tag = "setting_wake_variants"
                        )
                        SettingsToggleRow(
                            title = "Lenient wake mode (accept \"hey okay\")",
                            subtitle = "Default ON · helps when Vosk small model hears \"kairos\" as \"okay\"",
                            checked = settings.wakeLenientMode,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.WAKE_LENIENT, it) }
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedButton(
                            enabled = !wakeTestRunning && !sttTestRunning && !micCalRunning,
                            onClick = onRunWakeWordTest,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("test_wake_word_button")
                        ) {
                            Icon(Icons.Outlined.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (wakeTestRunning) "Listening 5s for raw Vosk…" else "Test wake word (5s raw Vosk)")
                        }
                        if (wakeTestResult.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = wakeTestResult,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )

                        // Mic Calibration Wizard
                        Text(
                            text = "Microphone Calibration",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Active: ${settings.micAudioSource.label} · Gate=${"%.0f".format(settings.calibratedStartGate)} · Gain=${"%.1f".format(settings.calibratedGain)}x",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (micCalStatus.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = micCalStatus,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedButton(
                            enabled = !micCalRunning && !sttTestRunning,
                            onClick = onRunMicCalibration,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("mic_calibration_button")
                        ) {
                            Icon(Icons.Outlined.GraphicEq, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (micCalRunning) "Calibrating… (speak 5s, silence 3s)" else "Mic calibration wizard")
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )

                        // Test STT Engines (3s clip across Groq, Gemini, Vosk)
                        Text(
                            text = "Offline Vosk: $voskStatus",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Button(
                            enabled = !sttTestRunning && !micCalRunning,
                            onClick = onRunSttEngineTest,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("test_stt_engines_button")
                        ) {
                            Text(if (sttTestRunning) "Recording 3s & testing engines…" else "Test STT engines (Groq, Gemini, Vosk)")
                        }
                        if (sttTestReports.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            sttTestReports.forEach { rep ->
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.background,
                                    border = BorderStroke(
                                        1.dp,
                                        if (rep.passed) StateListeningGreen.copy(alpha = 0.45f)
                                        else StateLimitedCoral.copy(alpha = 0.45f)
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 3.dp)
                                ) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        Text(
                                            text = "${rep.engineName}: ${rep.detail}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (rep.passed) StateListeningGreen else StateLimitedCoral
                                        )
                                        if (rep.transcript.isNotBlank()) {
                                            Text(
                                                text = "Transcript: \"${rep.transcript}\"",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "Persona",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PersonaStyle.entries.forEach { style ->
                                FilterChip(
                                    selected = settings.personaStyle == style,
                                    onClick = { onUpdatePersona(style) },
                                    label = { Text(style.label) },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                )
                            }
                        }
                    }
                }
            }

            if (matches("models", "keys", "cerebras", "mistral", "groq", "gemini", "openrouter", "api", "stt", "tts", "vision", "embedding", "live", "url", "local", "loopback", "127.0.0.1", "ollama", "failover")) {
                item(key = "section_models") {
                    CollapsibleSettingsCard(
                        icon = Icons.Outlined.Key,
                        title = stringResource(R.string.settings_section_models),
                        isExpanded = query.isNotBlank() || (expanded["models"] == true),
                        onToggle = { expanded["models"] = !(expanded["models"] ?: false) }
                    ) {
                        Text(
                            text = "Saved locally in DataStore. Default failover: Cerebras → Mistral → Groq → Gemini → OpenRouter. Blank fields fall back to AgentConfig.kt defaults.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        SettingsToggleRow(
                            title = "1. Cerebras (fast OpenAI-compatible)",
                            subtitle = "Default: gpt-oss-120b · 8s chat / 12s planner",
                            checked = settings.cerebrasEnabled,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.CEREBRAS_ENABLED, it) }
                        )
                        EditableSettingField(
                            label = "Cerebras API Key",
                            value = settings.cerebrasApiKey,
                            isSecret = true,
                            onCommit = { onUpdateString(SettingStringKey.CEREBRAS_API_KEY, it) },
                            tag = "setting_cerebras_key"
                        )
                        EditableSettingField(
                            label = "Cerebras Base URL",
                            value = settings.cerebrasBaseUrl,
                            onCommit = { onUpdateString(SettingStringKey.CEREBRAS_BASE_URL, it) }
                        )
                        EditableSettingField(
                            label = "Cerebras Model",
                            value = settings.cerebrasModel,
                            onCommit = { onUpdateString(SettingStringKey.CEREBRAS_MODEL, it) }
                        )
                        ModelPresetRow(
                            presets = listOf("gpt-oss-120b", "qwen-3-8-27b", "llama3.1-8b"),
                            selected = settings.cerebrasModel,
                            onSelect = { onUpdateString(SettingStringKey.CEREBRAS_MODEL, it) }
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        SettingsToggleRow(
                            title = "2. Mistral (OpenAI-compatible)",
                            subtitle = "Default: mistral-small-latest",
                            checked = settings.mistralEnabled,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.MISTRAL_ENABLED, it) }
                        )
                        EditableSettingField(
                            label = "Mistral API Key",
                            value = settings.mistralApiKey,
                            isSecret = true,
                            onCommit = { onUpdateString(SettingStringKey.MISTRAL_API_KEY, it) },
                            tag = "setting_mistral_key"
                        )
                        EditableSettingField(
                            label = "Mistral Base URL",
                            value = settings.mistralBaseUrl,
                            onCommit = { onUpdateString(SettingStringKey.MISTRAL_BASE_URL, it) }
                        )
                        EditableSettingField(
                            label = "Mistral Model",
                            value = settings.mistralModel,
                            onCommit = { onUpdateString(SettingStringKey.MISTRAL_MODEL, it) }
                        )
                        ModelPresetRow(
                            presets = listOf("mistral-small-latest", "open-mistral-nemo", "mistral-large-latest"),
                            selected = settings.mistralModel,
                            onSelect = { onUpdateString(SettingStringKey.MISTRAL_MODEL, it) }
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        SettingsToggleRow(
                            title = "3. Groq (STT + OpenAI-compatible)",
                            subtitle = "Default: openai/gpt-oss-120b",
                            checked = settings.groqEnabled,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.GROQ_ENABLED, it) }
                        )
                        EditableSettingField(
                            label = "Groq API Key",
                            value = settings.groqApiKey,
                            isSecret = true,
                            onCommit = { onUpdateString(SettingStringKey.GROQ_API_KEY, it) },
                            tag = "setting_groq_key"
                        )
                        SettingsToggleRow(
                            title = "4. Gemini (respects daily quota cooldown)",
                            subtitle = "Planner / Vision / TTS / STT",
                            checked = settings.geminiEnabled,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.GEMINI_ENABLED, it) }
                        )
                        EditableSettingField(
                            label = "Gemini API Key",
                            value = settings.geminiApiKey,
                            isSecret = true,
                            onCommit = { onUpdateString(SettingStringKey.GEMINI_API_KEY, it) },
                            tag = "setting_gemini_key"
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        EditableSettingField(
                            label = "Groq Base URL",
                            value = settings.groqBaseUrl,
                            onCommit = { onUpdateString(SettingStringKey.GROQ_BASE_URL, it) }
                        )
                        EditableSettingField(
                            label = "Groq STT Model",
                            value = settings.groqSttModel,
                            onCommit = { onUpdateString(SettingStringKey.GROQ_STT_MODEL, it) }
                        )
                        ModelPresetRow(
                            presets = listOf("whisper-large-v3-turbo", "whisper-large-v3"),
                            selected = settings.groqSttModel,
                            onSelect = { onUpdateString(SettingStringKey.GROQ_STT_MODEL, it) }
                        )
                        EditableSettingField(
                            label = "Groq Text Model",
                            value = settings.groqTextModel,
                            onCommit = { onUpdateString(SettingStringKey.GROQ_TEXT_MODEL, it) }
                        )
                        ModelPresetRow(
                            presets = listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b"),
                            selected = settings.groqTextModel,
                            onSelect = { onUpdateString(SettingStringKey.GROQ_TEXT_MODEL, it) }
                        )
                        EditableSettingField(
                            label = "Groq Vision Model",
                            value = settings.groqVisionModel,
                            onCommit = { onUpdateString(SettingStringKey.GROQ_VISION_MODEL, it) }
                        )
                        EditableSettingField(
                            label = "Gemini Base URL",
                            value = settings.geminiBaseUrl,
                            onCommit = { onUpdateString(SettingStringKey.GEMINI_BASE_URL, it) }
                        )
                        EditableSettingField(
                            label = "Gemini Text Model",
                            value = settings.geminiTextModel,
                            onCommit = { onUpdateString(SettingStringKey.GEMINI_TEXT_MODEL, it) }
                        )
                        ModelPresetRow(
                            presets = listOf("gemini-2.5-flash", "gemini-2.5-flash-lite"),
                            selected = settings.geminiTextModel,
                            onSelect = { onUpdateString(SettingStringKey.GEMINI_TEXT_MODEL, it) }
                        )
                        EditableSettingField(
                            label = "Gemini Vision Model",
                            value = settings.geminiVisionModel,
                            onCommit = { onUpdateString(SettingStringKey.GEMINI_VISION_MODEL, it) }
                        )
                        EditableSettingField(
                            label = "Gemini Planner Model (screen steps)",
                            value = settings.geminiPlannerModel,
                            onCommit = { onUpdateString(SettingStringKey.GEMINI_PLANNER_MODEL, it) },
                            tag = "setting_gemini_planner_model"
                        )
                        ModelPresetRow(
                            presets = listOf("gemini-3.5-flash", "gemini-2.5-flash", "gemini-2.5-flash-lite"),
                            selected = settings.geminiPlannerModel,
                            onSelect = { onUpdateString(SettingStringKey.GEMINI_PLANNER_MODEL, it) }
                        )
                        EditableSettingField(
                            label = "Gemini STT Model",
                            value = settings.geminiSttModel,
                            onCommit = { onUpdateString(SettingStringKey.GEMINI_STT_MODEL, it) }
                        )
                        EditableSettingField(
                            label = "Gemini TTS Model",
                            value = settings.geminiTtsModel,
                            onCommit = { onUpdateString(SettingStringKey.GEMINI_TTS_MODEL, it) }
                        )
                        ModelPresetRow(
                            presets = listOf("gemini-3.8-flash-tts", "gemini-3.8-flash-lite-tts", "gemini-2.5-flash-preview-tts"),
                            selected = settings.geminiTtsModel,
                            onSelect = { onUpdateString(SettingStringKey.GEMINI_TTS_MODEL, it) }
                        )
                        if (activeTtsModel.isNotBlank() || lastTtsError.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (lastTtsError.isNotBlank()) {
                                    com.kairos.agent.ui.theme.StateLimitedCoral.copy(alpha = 0.12f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLow
                                },
                                border = BorderStroke(
                                    1.dp,
                                    if (lastTtsError.isNotBlank()) {
                                        com.kairos.agent.ui.theme.StateLimitedCoral.copy(alpha = 0.45f)
                                    } else {
                                        MaterialTheme.colorScheme.outlineVariant
                                    }
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                                    .testTag("settings_tts_status_card")
                            ) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Text(
                                        text = "Active TTS model: ${activeTtsModel.ifBlank { settings.geminiTtsModel }}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    if (lastTtsError.isNotBlank()) {
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = "Last TTS error: $lastTtsError",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = com.kairos.agent.ui.theme.StateLimitedCoral
                                        )
                                        Spacer(modifier = Modifier.height(4.dp))
                                        OutlinedButton(
                                            onClick = onClearTtsCache,
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .testTag("settings_clear_tts_cache_button")
                                        ) {
                                            Text("Reset TTS cache")
                                        }
                                    }
                                }
                            }
                        }
                        EditableSettingField(
                            label = "Gemini Embedding Model",
                            value = settings.geminiEmbeddingModel,
                            onCommit = { onUpdateString(SettingStringKey.GEMINI_EMBEDDING_MODEL, it) }
                        )
                        EditableSettingField(
                            label = "Gemini Live Model (exp)",
                            value = settings.geminiLiveModel,
                            onCommit = { onUpdateString(SettingStringKey.GEMINI_LIVE_MODEL, it) }
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        Text(
                            text = "OpenRouter (fallback LLM · auto-retries schema errors)",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Use openrouter/free — it auto-picks a free model supporting tools & JSON. If a specific model throws a schema/tool error, Kairos retries without strict json_object and falls back to openrouter/free.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        EditableSettingField(
                            label = "OpenRouter API Key",
                            value = settings.openRouterApiKey,
                            isSecret = true,
                            onCommit = { onUpdateString(SettingStringKey.OPENROUTER_API_KEY, it) },
                            tag = "setting_openrouter_key"
                        )
                        SettingsToggleRow(
                            title = "5. OpenRouter (:free fallback)",
                            subtitle = "Default: openrouter/free",
                            checked = settings.openRouterEnabled,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.OPENROUTER_ENABLED, it) }
                        )
                        EditableSettingField(
                            label = "OpenRouter Base URL",
                            value = settings.openRouterBaseUrl,
                            onCommit = { onUpdateString(SettingStringKey.OPENROUTER_BASE_URL, it) }
                        )
                        EditableSettingField(
                            label = "OpenRouter Model",
                            value = settings.openRouterModel,
                            onCommit = { onUpdateString(SettingStringKey.OPENROUTER_MODEL, it) }
                        )
                        ModelPresetRow(
                            presets = listOf("openrouter/free", "nvidia/nemotron-3-ultra-550b-a55b:free", "scaledown/toolcall:free"),
                            selected = settings.openRouterModel,
                            onSelect = { onUpdateString(SettingStringKey.OPENROUTER_MODEL, it) }
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        var tavilyKeyDraft by remember {
                            mutableStateOf(com.kairos.agent.core.ApiKeyProvider.getTavilyKey(context))
                        }
                        var tavilySource by remember {
                            mutableStateOf(com.kairos.agent.core.ApiKeyProvider.getTavilyKeySource(context))
                        }
                        Text(
                            text = "Tavily Search API Key (source: $tavilySource)",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "SharedPreferences override takes precedence over BuildConfig.TAVILY_API_KEY (.env). Leave blank to fall back to DuckDuckGo Instant Answer.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        EditableSettingField(
                            label = "Tavily API Key Override",
                            value = tavilyKeyDraft,
                            isSecret = true,
                            onCommit = {
                                tavilyKeyDraft = it.trim()
                                com.kairos.agent.core.ApiKeyProvider.setTavilyKeyOverride(context, it)
                                tavilySource = com.kairos.agent.core.ApiKeyProvider.getTavilyKeySource(context)
                            },
                            tag = "setting_tavily_key"
                        )
                        if (tavilySource == "override") {
                            TextButton(
                                onClick = {
                                    com.kairos.agent.core.ApiKeyProvider.clearTavilyKeyOverride(context)
                                    tavilyKeyDraft = com.kairos.agent.core.ApiKeyProvider.getTavilyKey(context)
                                    tavilySource = com.kairos.agent.core.ApiKeyProvider.getTavilyKeySource(context)
                                },
                                modifier = Modifier.testTag("setting_tavily_clear")
                            ) {
                                Text("Clear override (use BuildConfig / DDG)")
                            }
                        }
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        Text(
                            text = "Provider Ordering & Hedging (6s backup race)",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ProviderOrderMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = settings.providerOrderMode == mode,
                                    onClick = { onUpdateProviderOrderMode(mode) },
                                    label = { Text(mode.label, style = MaterialTheme.typography.labelSmall) },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("provider_order_${mode.name.lowercase()}")
                                )
                            }
                        }
                        if (settings.providerOrderMode == ProviderOrderMode.MANUAL) {
                            EditableSettingField(
                                label = "Manual order CSV (e.g. cerebras,mistral,groq,gemini,openrouter)",
                                value = settings.manualProviderOrder,
                                onCommit = { onUpdateString(SettingStringKey.MANUAL_PROVIDER_ORDER, it) },
                                tag = "setting_manual_provider_order"
                            )
                        }
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        Text(
                            text = "Local Loopback Fallback (optional)",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        SettingsToggleRow(
                            title = "Enable loopback fallback LLM",
                            subtitle = "Off by default · last-resort text reply after cloud cooldowns (127.0.0.1 only, short timeout, zero retries)",
                            checked = settings.localLlmEnabled,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.LOCAL_LLM_ENABLED, it) }
                        )
                        EditableSettingField(
                            label = "Local LLM Base URL (loopback only)",
                            value = settings.localLlmBaseUrl,
                            onCommit = { onUpdateString(SettingStringKey.LOCAL_LLM_BASE_URL, it) },
                            tag = "setting_local_llm_base_url"
                        )
                        EditableSettingField(
                            label = "Local LLM Model",
                            value = settings.localLlmModel,
                            onCommit = { onUpdateString(SettingStringKey.LOCAL_LLM_MODEL, it) },
                            tag = "setting_local_llm_model"
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            enabled = !llmTestRunning,
                            onClick = onRunLlmEngineTest,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("test_llm_models_button")
                        ) {
                            Text(if (llmTestRunning) "Testing Cerebras, Mistral, Groq, Gemini & OpenRouter…" else "Test AI Providers (Cerebras, Mistral, Groq, Gemini, OpenRouter)")
                        }
                        if (llmTestReports.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            llmTestReports.forEach { rep ->
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.background,
                                    border = BorderStroke(
                                        1.dp,
                                        if (rep.passed) StateListeningGreen.copy(alpha = 0.45f)
                                        else StateLimitedCoral.copy(alpha = 0.45f)
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 3.dp)
                                ) {
                                    Text(
                                        text = "${rep.providerName}: ${rep.detail}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (rep.passed) StateListeningGreen else StateLimitedCoral,
                                        modifier = Modifier.padding(10.dp)
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = onResetModelDefaults,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("reset_defaults_button")
                        ) {
                            Icon(Icons.Outlined.RestartAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.settings_reset_defaults))
                        }
                    }
                }
            }

            if (matches("skills", "teach", "automation", "macro", "replay", "record", "passive")) {
                item(key = "section_skills") {
                    CollapsibleSettingsCard(
                        icon = Icons.Outlined.PlayArrow,
                        title = "Skills & Teach Mode (${skills.size})",
                        isExpanded = query.isNotBlank() || (expanded["skills"] == true),
                        onToggle = { expanded["skills"] = !(expanded["skills"] ?: false) }
                    ) {
                        SettingsToggleRow(
                            title = "Passive skill suggestions",
                            subtitle = "Off by default · suggest saving after 3 identical repeats (never records without consent)",
                            checked = settings.passiveSkillSuggestions,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.PASSIVE_SKILL_SUGGESTIONS, it) }
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Button(
                            onClick = onStartTeachMode,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("settings_start_teach_button")
                        ) {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Start Teach Mode")
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        if (skills.isEmpty()) {
                            Text(
                                text = "No learned or taught skills yet. Start Teach Mode or repeat a safe task twice.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            skills.forEach { skill ->
                                val totalRuns = skill.successCount + skill.failureCount
                                val ratePct = if (totalRuns > 0) (skill.successCount * 100 / totalRuns) else 0
                                val isTeach = com.kairos.agent.brain.AutomationLearner.isTeachSkill(skill)
                                val teachPayload = if (isTeach) {
                                    com.kairos.agent.teach.TeachSkillPayload.fromJsonString(skill.stepsJson)
                                } else null
                                val lastAgo = if (skill.lastUsedAt > 0L) {
                                    val mins = ((System.currentTimeMillis() - skill.lastUsedAt) / 60_000L).coerceAtLeast(0L)
                                    if (mins < 60) "${mins}m ago" else "${mins / 60}h ago"
                                } else "never"
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.background,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp)
                                        .testTag("skill_item_${skill.id}")
                                ) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                                Text(
                                                    text = skill.intentKey,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                                Text(
                                                    text = buildString {
                                                        append(if (isTeach) "Taught" else skill.verificationSteps)
                                                        append(" · $ratePct% (${skill.successCount}/$totalRuns) · last $lastAgo")
                                                        if (teachPayload != null) {
                                                            append(" · ${teachPayload.steps.size} steps")
                                                        }
                                                    },
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                if (!teachPayload?.lastOutcome.isNullOrBlank()) {
                                                    Text(
                                                        text = "Last result: ${teachPayload?.lastOutcome}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.primary
                                                    )
                                                }
                                            }
                                            Switch(
                                                checked = skill.enabled,
                                                onCheckedChange = { onToggleSkill(skill, it) }
                                            )
                                        }
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            if (isTeach) {
                                                Button(
                                                    onClick = { onTestRunSkill(skill) },
                                                    modifier = Modifier
                                                        .heightIn(min = 48.dp)
                                                        .testTag("skill_test_run_${skill.id}")
                                                ) {
                                                    Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                                    Spacer(modifier = Modifier.width(4.dp))
                                                    Text("Test run")
                                                }
                                                OutlinedButton(
                                                    onClick = { onEditSkill(skill) },
                                                    modifier = Modifier.heightIn(min = 48.dp)
                                                ) {
                                                    Text("Edit")
                                                }
                                                OutlinedButton(
                                                    onClick = { onReRecordSkill(skill) },
                                                    modifier = Modifier.heightIn(min = 48.dp)
                                                ) {
                                                    Text("Re-record")
                                                }
                                            }
                                            OutlinedButton(
                                                onClick = { onDeleteSkill(skill.id) },
                                                modifier = Modifier.heightIn(min = 48.dp)
                                            ) {
                                                Text("Delete")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (matches("memory", "facts", "auto-save", "autosave", "episodes")) {
                item(key = "section_memory") {
                    CollapsibleSettingsCard(
                        icon = Icons.Outlined.Memory,
                        title = stringResource(R.string.settings_section_memory),
                        isExpanded = query.isNotBlank() || (expanded["memory"] == true),
                        onToggle = { expanded["memory"] = !(expanded["memory"] ?: false) }
                    ) {
                        SettingsToggleRow(
                            title = "Memory active",
                            subtitle = "Inject profile card, top 8 facts & 3 episodes into prompts",
                            checked = settings.memoryEnabled,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.MEMORY_ENABLED, it) }
                        )
                        SettingsToggleRow(
                            title = "Auto-save high-confidence facts",
                            subtitle = "Low-confidence facts wait in Suggestions tab",
                            checked = settings.autoSaveMemory,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.AUTO_SAVE_MEMORY, it) }
                        )
                    }
                }
            }

            if (matches("device", "control", "screen", "live", "shizuku", "accessibility", "overlay")) {
                item(key = "section_device") {
                    CollapsibleSettingsCard(
                        icon = Icons.Outlined.Devices,
                        title = stringResource(R.string.settings_section_device),
                        isExpanded = query.isNotBlank() || (expanded["device"] == true),
                        onToggle = { expanded["device"] = !(expanded["device"] ?: false) }
                    ) {
                        SettingsToggleRow(
                            title = "Live Screen Perception",
                            subtitle = "720p 5 fps MediaProjection ring buffer during tasks",
                            checked = settings.liveScreenEnabled,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.LIVE_SCREEN, it) }
                        )
                        SettingsToggleRow(
                            title = "Experimental Gemini Live session",
                            subtitle = "Default OFF · falls back to keyframe sampling",
                            checked = settings.geminiLiveExperimental,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.GEMINI_LIVE_EXP, it) }
                        )
                        SettingsToggleRow(
                            title = "Experimental Shizuku power mode",
                            subtitle = "Default OFF · optional shell bridge",
                            checked = settings.shizukuExperimental,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.SHIZUKU_EXP, it) }
                        )
                        val camPermLauncher = rememberLauncherForActivityResult(
                            ActivityResultContracts.RequestPermission()
                        ) { granted ->
                            if (granted) {
                                val ok = com.kairos.agent.skills.CameraGuardForegroundService.start(
                                    context = context,
                                    alwaysOn = settings.alwaysOnGuardianEnabled
                                )
                                onUpdateBool(SettingBoolKey.GESTURE_SCREENSHOT, ok)
                            } else {
                                onUpdateBool(SettingBoolKey.GESTURE_SCREENSHOT, false)
                                com.kairos.agent.skills.FrontGestureWatcher.reportCameraError("CAMERA permission denied")
                            }
                        }
                        SettingsToggleRow(
                            title = "Gesture Screenshot",
                            subtitle = "Front camera (320×240, ~6 FPS) scissor/cut gesture -> screenshot",
                            checked = settings.gestureScreenshotEnabled,
                            onCheckedChange = { enabled ->
                                if (enabled) {
                                    val granted = ContextCompat.checkSelfPermission(
                                        context,
                                        android.Manifest.permission.CAMERA
                                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                    if (granted) {
                                        val ok = com.kairos.agent.skills.CameraGuardForegroundService.start(
                                            context = context,
                                            alwaysOn = settings.alwaysOnGuardianEnabled
                                        )
                                        onUpdateBool(SettingBoolKey.GESTURE_SCREENSHOT, ok)
                                    } else {
                                        camPermLauncher.launch(android.Manifest.permission.CAMERA)
                                    }
                                } else {
                                    onUpdateBool(SettingBoolKey.GESTURE_SCREENSHOT, false)
                                    com.kairos.agent.skills.CameraGuardForegroundService.stop(context)
                                }
                            }
                        )
                        SettingsToggleRow(
                            title = "Always-On Guardian",
                            subtitle = "Keep low-frequency threat heartbeat instead of 15s idle camera close",
                            checked = settings.alwaysOnGuardianEnabled,
                            onCheckedChange = { enabled ->
                                onUpdateBool(SettingBoolKey.ALWAYS_ON_GUARDIAN, enabled)
                                com.kairos.agent.skills.FrontGestureWatcher.setAlwaysOnGuardian(enabled)
                            }
                        )
                        EditableSettingField(
                            label = "Default Calling App (sim, whatsapp, telegram, signal, meet)",
                            value = settings.defaultCallApp,
                            onCommit = { onUpdateString(SettingStringKey.DEFAULT_CALL_APP, it) }
                        )
                        EditableSettingField(
                            label = "Default SIM Slot (0 = SIM 1, 1 = SIM 2, blank = ask)",
                            value = settings.defaultSimSlot,
                            onCommit = { onUpdateString(SettingStringKey.DEFAULT_SIM_SLOT, it) }
                        )
                        SettingsToggleRow(
                            title = "Shizuku / Accessibility call fallback",
                            subtitle = "Default OFF · used only if OEM blocks direct ACTION_CALL/VoIP dispatch",
                            checked = settings.callShizukuFallback,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.CALL_SHIZUKU_FALLBACK, it) }
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        Text(
                            text = "Call Speaking Mode (\"call X and say Y\")",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Plain \"call <name>\" always stays silent (Call only).",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            CallSpeakMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = settings.callSpeakMode == mode,
                                    onClick = { onUpdateCallSpeakMode(mode) },
                                    label = { Text(mode.label, style = MaterialTheme.typography.labelSmall) },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("call_speak_mode_${mode.wire}")
                                )
                            }
                        }
                        EditableSettingField(
                            label = "Speakerphone settle delay ms (default 2500)",
                            value = settings.speakerSettleDelayMs.toString(),
                            onCommit = { raw ->
                                raw.trim().toIntOrNull()?.coerceIn(500, 10_000)?.let(onUpdateSpeakerSettleDelayMs)
                            },
                            tag = "setting_speaker_settle_ms"
                        )
                        EditableSettingField(
                            label = "Speakerphone call volume % (20-100, default 80)",
                            value = settings.speakerVolumePercent.toString(),
                            onCommit = { raw ->
                                raw.trim().toIntOrNull()?.coerceIn(20, 100)?.let(onUpdateSpeakerVolumePercent)
                            },
                            tag = "setting_speaker_volume_pct"
                        )
                        SettingsToggleRow(
                            title = "Auto-end one-way speakerphone call",
                            subtitle = "Default OFF · requires ANSWER_PHONE_CALLS permission",
                            checked = settings.autoEndOneWayCall,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.AUTO_END_ONE_WAY_CALL, it) }
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Cloud TTS Silent Relay (no provider keys in app)",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            CloudCallProvider.entries.forEach { prov ->
                                FilterChip(
                                    selected = settings.cloudCallProvider == prov,
                                    onClick = { onUpdateCloudCallProvider(prov) },
                                    label = { Text(prov.label, style = MaterialTheme.typography.labelSmall) },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("cloud_call_provider_${prov.wire}")
                                )
                            }
                        }
                        EditableSettingField(
                            label = "Cloud Relay Base URL (https:// required)",
                            value = settings.cloudCallBaseUrl,
                            onCommit = { onUpdateString(SettingStringKey.CLOUD_CALL_BASE_URL, it) },
                            tag = "setting_cloud_call_base_url"
                        )
                        EditableSettingField(
                            label = "Relay Bearer Auth Token (encrypted via Keystore)",
                            value = cloudTokenDraft,
                            isSecret = true,
                            onCommit = {
                                cloudTokenDraft = it
                                onSaveCloudAuthToken(it)
                            },
                            tag = "setting_cloud_call_token"
                        )
                        EditableSettingField(
                            label = "Optional Caller ID / From number (E.164)",
                            value = settings.cloudCallFromNumber,
                            onCommit = { onUpdateString(SettingStringKey.CLOUD_CALL_FROM_NUMBER, it) },
                            tag = "setting_cloud_call_from"
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Button(
                            enabled = !cloudTestRunning,
                            onClick = {
                                cloudTestRunning = true
                                cloudTestStatus = "Testing relay /health…"
                                scope.launch {
                                    val (ok, msg) = onTestCloudCallEndpoint(settings.cloudCallBaseUrl, cloudTokenDraft)
                                    cloudTestOk = ok
                                    cloudTestStatus = msg
                                    cloudTestRunning = false
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("test_cloud_call_endpoint_button")
                        ) {
                            Text(if (cloudTestRunning) "Testing Cloud Endpoint…" else "Test Cloud Endpoint")
                        }
                        if (cloudTestStatus.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = cloudTestStatus,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (cloudTestOk) StateListeningGreen else StateLimitedCoral
                            )
                        }
                    }
                }
            }

            if (matches("routines", "smart home", "webhook", "home assistant")) {
                item(key = "section_routines") {
                    CollapsibleSettingsCard(
                        icon = Icons.Outlined.Schedule,
                        title = stringResource(R.string.settings_section_routines),
                        isExpanded = query.isNotBlank() || (expanded["routines"] == true),
                        onToggle = { expanded["routines"] = !(expanded["routines"] ?: false) }
                    ) {
                        EditableSettingField(
                            label = "Smart Home Webhook URL",
                            value = settings.webhookUrl,
                            onCommit = { onUpdateString(SettingStringKey.WEBHOOK_URL, it) }
                        )
                        EditableSettingField(
                            label = "Webhook Bearer Token",
                            value = settings.webhookToken,
                            isSecret = true,
                            onCommit = { onUpdateString(SettingStringKey.WEBHOOK_TOKEN, it) }
                        )
                    }
                }
            }

            if (matches("advanced", "motion", "reduce", "logs", "readiness", "hyperos", "debug", "ui test", "simulator", "orb", "dialog", "slot", "test")) {
                item(key = "section_advanced") {
                    CollapsibleSettingsCard(
                        icon = Icons.Outlined.Tune,
                        title = stringResource(R.string.settings_section_advanced),
                        isExpanded = query.isNotBlank() || (expanded["advanced"] == true),
                        onToggle = { expanded["advanced"] = !(expanded["advanced"] ?: false) }
                    ) {
                        SettingsToggleRow(
                            title = "UI test mode",
                            subtitle = "Show Orb State Simulator on Home (default OFF)",
                            checked = settings.uiTestMode,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.UI_TEST_MODE, it) }
                        )
                        SettingsToggleRow(
                            title = "Reduce Motion",
                            subtitle = "Freeze orb rotation & shorten UI transitions",
                            checked = settings.reduceMotion,
                            onCheckedChange = { onUpdateBool(SettingBoolKey.REDUCE_MOTION, it) }
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = onOpenReadiness,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                            ) {
                                Icon(Icons.Outlined.VerifiedUser, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Readiness")
                            }
                            OutlinedButton(
                                onClick = onOpenLogs,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                            ) {
                                Icon(Icons.Outlined.BugReport, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Debug Logs")
                            }
                        }
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 12.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        Text(
                            text = "Dialog tests",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Runs all 9 isolated slot-filling, memory firewall, and loop-breaker checks (a)–(i).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    dialogCopiedNotice = ""
                                    onRunDialogTests()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("run_dialog_tests_button")
                            ) {
                                Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Run dialog tests")
                            }
                            OutlinedButton(
                                enabled = dialogTestResults.isNotEmpty(),
                                onClick = {
                                    val report = DialogTestRunner().formatReport(dialogTestResults)
                                    DeviceIntents.writeClipboard(context, report)
                                    dialogCopiedNotice = "Copied report (${dialogTestResults.count { it.passed }}/${dialogTestResults.size} PASS)."
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("copy_dialog_tests_report_button")
                            ) {
                                Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Copy report")
                            }
                        }
                        if (dialogCopiedNotice.isNotBlank()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = dialogCopiedNotice,
                                style = MaterialTheme.typography.labelSmall,
                                color = StateListeningGreen
                            )
                        }
                        if (dialogTestResults.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            val passCount = dialogTestResults.count { it.passed }
                            Text(
                                text = "$passCount/${dialogTestResults.size} PASS",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (passCount == dialogTestResults.size) StateListeningGreen else StateLimitedCoral
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            dialogTestResults.forEach { res ->
                                val tint = if (res.passed) StateListeningGreen else StateLimitedCoral
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.background,
                                    border = BorderStroke(1.dp, tint.copy(alpha = 0.45f)),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 3.dp)
                                        .testTag("dialog_test_${res.id}")
                                ) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        Text(
                                            text = "[${if (res.passed) "PASS" else "FAIL"}] (${res.id}) ${res.title}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = tint
                                        )
                                        Text(
                                            text = res.detail,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 12.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        Text(
                            text = "Provider health & Routing trace",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (providerHealthPills.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                providerHealthPills.forEach { (name, state) ->
                                    val pillTint = when {
                                        state == "ok" -> StateListeningGreen
                                        state.startsWith("down") || state.startsWith("cooldown") -> StateLimitedCoral
                                        state.startsWith("slow") -> com.kairos.agent.ui.theme.StateActingAmber
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.background,
                                        border = BorderStroke(1.dp, pillTint.copy(alpha = 0.5f))
                                    ) {
                                        Text(
                                            text = "$name: $state",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = pillTint,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(
                            onClick = onRunRoutingTests,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("test_routing_button")
                        ) {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Test routing (3 sample commands)")
                        }
                        if (routingTestResults.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            routingTestResults.forEach { res ->
                                val tint = if (res.passed) StateListeningGreen else StateLimitedCoral
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.background,
                                    border = BorderStroke(1.dp, tint.copy(alpha = 0.45f)),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 3.dp)
                                ) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        Text(
                                            text = "[${if (res.passed) "PASS" else "FAIL"}] ${res.route} (${res.durationMs}ms)",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = tint
                                        )
                                        Text(
                                            text = "\"${res.input}\" · ${res.slots}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CollapsibleSettingsCard(
    icon: ImageVector,
    title: String,
    isExpanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit
) {
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .clickable {
                    haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                    onToggle()
                }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (isExpanded) com.kairos.agent.ui.theme.AetherAccent else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Icon(
                imageVector = if (isExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = if (isExpanded) "Collapse $title" else "Expand $title",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
        AnimatedVisibility(visible = isExpanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 14.dp)
            ) {
                content()
            }
        }
        HorizontalDivider(thickness = 1.dp, color = com.kairos.agent.ui.theme.AetherBorder)
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 54.dp)
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange
            )
        }
        HorizontalDivider(thickness = 1.dp, color = com.kairos.agent.ui.theme.AetherBorder)
    }
}

@Composable
private fun EditableSettingField(
    label: String,
    value: String,
    isSecret: Boolean = false,
    onCommit: (String) -> Unit,
    tag: String? = null
) {
    var draft by remember { mutableStateOf(value) }
    var visible by remember { mutableStateOf(!isSecret) }

    LaunchedEffect(value) {
        if (draft != value) draft = value
    }

    OutlinedTextField(
        value = draft,
        onValueChange = {
            draft = it
            onCommit(it)
        },
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (isSecret && !visible) PasswordVisualTransformation() else VisualTransformation.None,
        trailingIcon = if (isSecret) {
            {
                IconButton(onClick = { visible = !visible }) {
                    Icon(
                        imageVector = if (visible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        contentDescription = stringResource(R.string.cd_toggle_secret)
                    )
                }
            }
        } else null,
        shape = RoundedCornerShape(12.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = com.kairos.agent.ui.theme.AetherSurfaceElevated,
            unfocusedContainerColor = com.kairos.agent.ui.theme.AetherSurfaceElevated,
            focusedBorderColor = com.kairos.agent.ui.theme.AetherAccent,
            unfocusedBorderColor = com.kairos.agent.ui.theme.AetherBorder
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .then(if (tag != null) Modifier.testTag(tag) else Modifier)
    )
}

@Composable
private fun ModelPresetRow(
    presets: List<String>,
    selected: String,
    onSelect: (String) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        presets.forEach { preset ->
            com.kairos.agent.ui.components.KairosChipButton(
                label = preset,
                selected = selected.equals(preset, ignoreCase = true),
                onClick = { onSelect(preset) }
            )
        }
    }
}

