package com.kairos.agent.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kairos.agent.skills.MedicationRoutineStore
import com.kairos.agent.skills.MoviePermissionType
import com.kairos.agent.skills.PersonalMovieProtocol
import com.kairos.agent.skills.TomorrowPlanStore
import com.kairos.agent.ui.components.AetherSurfaceCard
import com.kairos.agent.ui.components.AetherToggleSwitch
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherAccentBright
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherError
import com.kairos.agent.ui.theme.AetherOnAccent
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherTextMuted
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import com.kairos.agent.ui.theme.AetherWarning

@Composable
internal fun PersonalMovieTab(context: Context, onBanner: (String) -> Unit) {
    var st by remember { mutableStateOf(PersonalMovieProtocol.load(context)) }
    var domainDraft by remember { mutableStateOf(st.selectedDownloadDomain) }
    var showAppPicker by remember { mutableStateOf(false) }
    val today = remember { PersonalMovieProtocol.dateKey() }
    val tomorrow = remember { TomorrowPlanStore.tomorrowKey() }
    val activeToday = st.hasActiveGrant(today)

    val allowedPackages = remember(st) { st.allAllowedPackages() }
    val allowedEntries = remember(allowedPackages) {
        allowedPackages.map { pkg ->
            val role = when {
                pkg == st.selectedDownloaderPackage.trim().lowercase() && st.selectedDownloaderPackage.isNotBlank() -> "Download Manager"
                pkg == st.vlcPackage.trim().lowercase() && st.vlcPackage.isNotBlank() -> "Media Player"
                else -> ""
            }
            com.kairos.agent.skills.AllowedAppCatalog.resolveAppDisplay(context, pkg, role)
        }
    }
    val downloaderLabel = remember(st.selectedDownloaderPackage) {
        if (st.selectedDownloaderPackage.isBlank()) "No downloader selected"
        else com.kairos.agent.skills.AllowedAppCatalog.resolveAppDisplay(context, st.selectedDownloaderPackage).label
    }
    val playerLabel = remember(st.vlcPackage) {
        if (st.vlcPackage.isBlank()) "No media player selected"
        else com.kairos.agent.skills.AllowedAppCatalog.resolveAppDisplay(context, st.vlcPackage).label
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AetherSurfaceCard(highlighted = activeToday) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Personal Movie Protocol",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = AetherTextPrimary
                    )
                    Text(
                        text = "Playback state: ${st.playbackState.name}",
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherAccentBright
                    )
                }
                ToolTag(
                    text = if (st.dailyAllowanceConsumed && st.consumedDate == today) "USED TODAY"
                    else if (activeToday) "ARMED" else "LOCKED",
                    accent = if (st.dailyAllowanceConsumed && st.consumedDate == today) AetherError
                    else if (activeToday) AetherSuccess else AetherTextMuted
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(st.lastStatusNote, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
        }

        AetherSurfaceCard(borderColor = AetherWarning.copy(alpha = 0.45f)) {
            Text("No Streaming Services Allowed", style = MaterialTheme.typography.labelMedium, color = AetherWarning)
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Netflix, Prime Video, Disney+, Hotstar, JioCinema, and SonyLIV are never auto-allowed. Only an explicit previous-night choice grants independent site, download manager, and VLC playback permissions.",
                style = MaterialTheme.typography.bodySmall,
                color = AetherTextSecondary
            )
        }

        AetherSurfaceCard {
            Text("Allowed Apps (${allowedEntries.size})", style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Select download managers (1DM, ADM, etc.), media players (VLC, MX, mpv), or other non-streaming apps. Existing saved rules are preserved.",
                style = MaterialTheme.typography.bodySmall,
                color = AetherTextSecondary
            )
            Spacer(modifier = Modifier.height(8.dp))
            if (allowedEntries.isEmpty()) {
                Text(
                    text = "No allowed apps selected yet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = AetherTextMuted
                )
            } else {
                allowedEntries.forEachIndexed { idx, entry ->
                    AllowedAppRow(
                        item = entry,
                        onRemove = {
                            st = PersonalMovieProtocol.removeAllowedPackage(context, entry.packageName)
                            onBanner("Removed ${entry.label} from allowed apps.")
                        }
                    )
                    if (idx < allowedEntries.lastIndex) {
                        HorizontalDivider(color = AetherBorder.copy(alpha = 0.5f))
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            AddAllowedAppButton(onClick = { showAppPicker = true })
        }

        AetherSurfaceCard {
            Text("Previous-Night Confirmation", style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = domainDraft,
                onValueChange = { domainDraft = it },
                label = { Text("Selected download website domain") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("movie_domain_input")
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val (ok, msg) = PersonalMovieProtocol.confirmForDate(
                            context,
                            tomorrow,
                            domainDraft,
                            st.selectedDownloaderPackage,
                            st.vlcPackage
                        )
                        st = PersonalMovieProtocol.load(context)
                        onBanner(if (ok) "Confirmed for tomorrow ($tomorrow)." else msg)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AetherAccent, contentColor = AetherOnAccent),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("movie_confirm_tomorrow")
                ) { Text("Confirm Tomorrow") }
                OutlinedButton(
                    onClick = {
                        val (ok, msg) = PersonalMovieProtocol.confirmForDate(
                            context,
                            today,
                            domainDraft,
                            st.selectedDownloaderPackage,
                            st.vlcPackage
                        )
                        st = PersonalMovieProtocol.load(context)
                        onBanner(if (ok) "Confirmed for today ($today)." else msg)
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("Today") }
            }
        }

        AetherSurfaceCard {
            Text("3 Independent Permissions", style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
            Spacer(modifier = Modifier.height(6.dp))
            MoviePermissionRow(
                title = "1. Download Website",
                subtitle = st.selectedDownloadDomain.ifBlank { "No domain selected" },
                checked = st.downloadWebsiteAllowed
            ) { allowed ->
                val (_, msg) = PersonalMovieProtocol.setIndependentPermission(context, MoviePermissionType.DOWNLOAD_WEBSITE, allowed)
                st = PersonalMovieProtocol.load(context)
                onBanner(msg)
            }
            HorizontalDivider(color = AetherBorder.copy(alpha = 0.6f))
            MoviePermissionRow(
                title = "2. Download Manager App",
                subtitle = downloaderLabel,
                checked = st.downloadManagerAllowed
            ) { allowed ->
                val (_, msg) = PersonalMovieProtocol.setIndependentPermission(context, MoviePermissionType.DOWNLOAD_MANAGER_APP, allowed)
                st = PersonalMovieProtocol.load(context)
                onBanner(msg)
            }
            HorizontalDivider(color = AetherBorder.copy(alpha = 0.6f))
            MoviePermissionRow(
                title = "3. VLC Playback",
                subtitle = playerLabel,
                checked = st.vlcPlaybackAllowed
            ) { allowed ->
                val (_, msg) = PersonalMovieProtocol.setIndependentPermission(context, MoviePermissionType.VLC_PLAYBACK, allowed)
                st = PersonalMovieProtocol.load(context)
                onBanner(msg)
            }
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = {
                    st = PersonalMovieProtocol.revokeAllAndConsume(context, today, "All 3 permissions manually revoked and allowance consumed.")
                    onBanner("Revoked all 3 permissions for today.")
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("movie_revoke_all")
            ) { Text("Revoke All & Consume Allowance", color = AetherError) }
        }
    }

    if (showAppPicker) {
        InstalledAppPickerDialog(
            context = context,
            alreadyAllowed = allowedPackages.toSet(),
            onDismiss = { showAppPicker = false },
            onConfirmSelection = { picked ->
                val (_, msg) = PersonalMovieProtocol.addAllowedPackages(context, picked)
                st = PersonalMovieProtocol.load(context)
                showAppPicker = false
                onBanner(msg)
            }
        )
    }
}

@Composable
private fun MoviePermissionRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = AetherTextPrimary)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
        }
        AetherToggleSwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MedicationRoutineTab(context: Context, onBanner: (String) -> Unit) {
    var cfg by remember { mutableStateOf(MedicationRoutineStore.load(context)) }
    val today = remember { MedicationRoutineStore.todayKey() }
    val morningDone = cfg.lastMorningAckDate == today
    val afternoonDone = cfg.lastAfternoonAckDate == today

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AetherSurfaceCard(borderColor = AetherWarning.copy(alpha = 0.45f)) {
            Text("Clinician-Guided Safety Note", style = MaterialTheme.typography.labelMedium, color = AetherWarning)
            Spacer(modifier = Modifier.height(4.dp))
            Text(MedicationRoutineStore.SAFETY_DISCLAIMER, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
        }

        AetherSurfaceCard(highlighted = cfg.enabled) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Medication-Aware Routine", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = AetherTextPrimary)
                    Text(
                        text = "Morning ${cfg.morningTimeLabel()} · Afternoon ${cfg.afternoonTimeLabel()} · Wind-down ${cfg.windDownTimeLabel()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherTextSecondary
                    )
                }
                AetherToggleSwitch(
                    checked = cfg.enabled,
                    onCheckedChange = { enabled ->
                        val next = cfg.copy(enabled = enabled)
                        MedicationRoutineStore.save(context, next)
                        cfg = next
                        onBanner(if (enabled) "Routine reminders enabled." else "Routine reminders paused.")
                    },
                    modifier = Modifier.testTag("routine_enable_switch")
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Hide Sensitive Text on Lock Screen", style = MaterialTheme.typography.bodyMedium, color = AetherTextPrimary)
                    Text("Uses VISIBILITY_PRIVATE generic notification text.", style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                }
                AetherToggleSwitch(
                    checked = cfg.hideSensitiveOnLockScreen,
                    onCheckedChange = { hide ->
                        val next = cfg.copy(hideSensitiveOnLockScreen = hide)
                        MedicationRoutineStore.save(context, next)
                        cfg = next
                    }
                )
            }
        }

        AetherSurfaceCard {
            Text("Daily Check-Ins", style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        cfg = MedicationRoutineStore.acknowledgeDose(context, isMorning = true)
                        onBanner("Morning check-in acknowledged.")
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (morningDone) AetherSuccess else AetherAccent,
                        contentColor = AetherOnAccent
                    ),
                    modifier = Modifier.heightIn(min = 48.dp).testTag("routine_ack_morning")
                ) { Text(if (morningDone) "Morning Done" else "Acknowledge Morning") }

                Button(
                    onClick = {
                        cfg = MedicationRoutineStore.acknowledgeDose(context, isMorning = false)
                        onBanner("Afternoon check-in acknowledged.")
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (afternoonDone) AetherSuccess else AetherAccent,
                        contentColor = AetherOnAccent
                    ),
                    modifier = Modifier.heightIn(min = 48.dp).testTag("routine_ack_afternoon")
                ) { Text(if (afternoonDone) "Afternoon Done" else "Acknowledge Afternoon") }
            }
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Last wake: ${cfg.lastWakeTimeLabel.ifBlank { "not logged" }} · Last sleep: ${cfg.lastSleepTimeLabel.ifBlank { "not logged" }}",
                style = MaterialTheme.typography.bodySmall,
                color = AetherTextSecondary
            )
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        cfg = MedicationRoutineStore.recordWakeTime(context)
                        onBanner("Wake time logged (${cfg.lastWakeTimeLabel}).")
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("Log Wake") }
                OutlinedButton(
                    onClick = {
                        cfg = MedicationRoutineStore.recordSleepTime(context)
                        onBanner("Sleep time logged (${cfg.lastSleepTimeLabel}).")
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("Log Sleep") }
                OutlinedButton(
                    onClick = {
                        MedicationRoutineStore.postReminderNotification(context, 7701, "Morning")
                        onBanner(if (cfg.enabled) "Posted privacy-safe routine notification." else "Enable routine reminders first.")
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("Test Notification") }
            }
        }
    }
}
