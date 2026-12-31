package com.kairos.agent.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.School
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.MainActivity
import com.kairos.agent.skills.BlockingProfile
import com.kairos.agent.skills.DistractionMonitor
import com.kairos.agent.skills.LockdownPolicyEngine
import com.kairos.agent.skills.StudyMode
import com.kairos.agent.skills.StudySessionManager
import com.kairos.agent.ui.components.EmblemMode
import com.kairos.agent.ui.components.HudCard
import com.kairos.agent.ui.components.KairosEmblemAnimated
import com.kairos.agent.ui.components.KairosStatusDot
import com.kairos.agent.ui.theme.AetherRadius
import com.kairos.agent.ui.theme.KairosTheme
import com.kairos.agent.ui.theme.AetherType
import com.kairos.agent.ui.theme.AetherWarning
import com.kairos.agent.ui.theme.AetherError
import com.kairos.agent.ui.theme.AetherSurfaceElevated
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.StateLimitedCoral

/**
 * Full-screen blocking shield launched by [com.kairos.agent.device.AgentAccessibilityService]
 * whenever a blocked app enters the foreground during immediate, scheduled, or focus-session blocking.
 *
 * Prevents simple bypass with Back (redirects to Home or Study) and supports configurable
 * temporary unlock + audited emergency override.
 */
class AppBlockedActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        val blockedPkg = intent.getStringExtra(EXTRA_BLOCKED_PKG).orEmpty()
        val blockedLabel = intent.getStringExtra(EXTRA_BLOCKED_LABEL).orEmpty()
            .ifBlank { LockdownPolicyEngine.resolveAppLabel(this, blockedPkg) }
        val reason = intent.getStringExtra(EXTRA_REASON).orEmpty()
        val coaching = intent.getStringExtra(EXTRA_COACHING).orEmpty()
            .ifBlank { "Stay locked in. Finish your current study step before opening $blockedLabel." }
        val defaultUnlockMin = LockdownPolicyEngine.loadConfig(this).defaultTempUnlockMinutes

        setContent {
            KairosTheme {
                AppBlockedScreen(
                    blockedPkg = blockedPkg,
                    blockedLabel = blockedLabel,
                    reason = reason,
                    coaching = coaching,
                    defaultUnlockMin = defaultUnlockMin,
                    onBackToStudy = {
                        goToStudyScreen()
                    },
                    onGoHome = {
                        goHome()
                    },
                    onTempUnlock = { minutes ->
                        val until = LockdownPolicyEngine.grantTemporaryUnlock(this, minutes)
                        if (until <= 0L) {
                            LiveAssistantOverlayService.postExternalStatus(
                                "Temporary unlock denied — Exam Mode or no unlock tokens left today."
                            )
                            return@AppBlockedScreen
                        }
                        LiveAssistantOverlayService.postExternalStatus(
                            "Temp unlock active for ${minutes}m — $blockedLabel will re-lock automatically."
                        )
                        // Re-launch the requested app smoothly once temp unlock is granted
                        val launch = packageManager.getLaunchIntentForPackage(blockedPkg)
                        if (launch != null) {
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { startActivity(launch) }
                        }
                        finish()
                    },
                    onEmergencyOverride = { overrideReason, pin ->
                        val (ok, msg) = LockdownPolicyEngine.emergencyOverride(this, overrideReason, pin)
                        if (ok) {
                            LiveAssistantOverlayService.postExternalStatus(msg)
                            finish()
                        }
                        ok to msg
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        recreate()
    }

    private fun goToStudyScreen() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_OPEN_STUDY_TAB, true)
        }
        startActivity(intent)
        finish()
    }

    private fun goHome() {
        val home = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        runCatching { startActivity(home) }
        finish()
    }

    companion object {
        const val EXTRA_BLOCKED_PKG = "blocked_pkg"
        const val EXTRA_BLOCKED_LABEL = "blocked_label"
        const val EXTRA_REASON = "block_reason"
        const val EXTRA_COACHING = "block_coaching"

        fun createIntent(
            context: Context,
            packageName: String,
            appLabel: String,
            reason: String,
            coachingLine: String
        ): Intent = Intent(context, AppBlockedActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
            putExtra(EXTRA_BLOCKED_PKG, packageName)
            putExtra(EXTRA_BLOCKED_LABEL, appLabel)
            putExtra(EXTRA_REASON, reason)
            putExtra(EXTRA_COACHING, coachingLine)
        }

        fun launch(
            context: Context,
            packageName: String,
            appLabel: String,
            reason: String,
            coachingLine: String
        ): Boolean = runCatching {
            context.startActivity(createIntent(context, packageName, appLabel, reason, coachingLine))
            true
        }.getOrDefault(false)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppBlockedScreen(
    blockedPkg: String,
    blockedLabel: String,
    reason: String,
    coaching: String,
    defaultUnlockMin: Int,
    onBackToStudy: () -> Unit,
    onGoHome: () -> Unit,
    onTempUnlock: (Int) -> Unit,
    onEmergencyOverride: (String, String) -> Pair<Boolean, String>
) {
    // Prevent Back button from dropping user right back into the blocked app.
    BackHandler { onGoHome() }

    val timerState by StudySessionManager.state.collectAsStateWithLifecycle()
    val distractionSnap by DistractionMonitor.snapshot.collectAsStateWithLifecycle()
    val appStat = remember(distractionSnap, blockedPkg) {
        distractionSnap.perAppStats.firstOrNull { it.packageName == blockedPkg }
    }

    var showOverrideDialog by remember { mutableStateOf(false) }
    var overrideReason by remember { mutableStateOf("") }
    var overridePin by remember { mutableStateOf("") }
    var overrideError by remember { mutableStateOf<String?>(null) }

    val context = androidx.compose.ui.platform.LocalContext.current
    val cfg = remember(context) { LockdownPolicyEngine.loadConfig(context) }
    val tokensLeft = remember(context) { LockdownPolicyEngine.getRemainingTempUnlockTokens(context) }
    var waitRemaining by remember { androidx.compose.runtime.mutableIntStateOf(cfg.impulseWaitSeconds) }
    androidx.compose.runtime.LaunchedEffect(waitRemaining) {
        if (waitRemaining > 0) {
            kotlinx.coroutines.delay(1_000L)
            waitRemaining--
        }
    }

    val reasonLabel = when {
        reason == "night_shield_curfew" -> "Night Shield Curfew"
        reason == "immediate_block" -> "Immediate Block Active"
        reason == "scheduled_block" -> "Scheduled Study Window"
        reason == "focus_blocked" -> "Focus Session Active"
        reason == "movie_window_locked" -> "Media Window Locked"
        reason == "media_quota_exceeded" -> "Daily Media Limit Reached"
        reason == "tamper_blocked" -> "Settings Protection Active"
        reason.startsWith("domain:") || reason.startsWith("keyword:") -> "Restricted Content Guard"
        else -> "Focus Protection Active"
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(20.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 480.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                val progress = if (timerState.mode != StudyMode.IDLE) {
                    1f - (timerState.remainingSeconds.toFloat() / timerState.plannedSeconds.coerceAtLeast(1).toFloat())
                } else 0.75f
                KairosEmblemAnimated(
                    mode = EmblemMode.FOCUS,
                    progress = progress.coerceIn(0f, 1f),
                    accentOverride = AetherError,
                    modifier = Modifier.size(104.dp)
                )

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "$blockedLabel is Blocked",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center
                    )
                    Surface(
                        shape = RoundedCornerShape(AetherRadius.Xs),
                        color = AetherSurfaceElevated,
                        border = BorderStroke(1.dp, AetherBorder)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            KairosStatusDot(color = AetherWarning)
                            Text(
                                text = reasonLabel.uppercase(),
                                style = AetherType.SectionMicro,
                                color = AetherWarning
                            )
                        }
                    }
                }

                if (timerState.mode != StudyMode.IDLE) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = timerState.formattedRemaining(),
                            style = AetherType.TimerDisplay,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "FOCUS SESSION REMAINING",
                            style = AetherType.SectionMicro,
                            color = AetherSuccess
                        )
                    }
                }

                HudCard(
                    borderColor = AetherBorder,
                    containerColor = AetherSurfaceElevated
                ) {
                    Text(
                        text = coaching,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (appStat != null && (appStat.openCount > 0 || appStat.totalMs > 0L)) {
                        Spacer(modifier = Modifier.height(10.dp))
                        val mins = (appStat.totalMs / 60_000L)
                        val secs = ((appStat.totalMs % 60_000L) / 1000L)
                        Text(
                            text = "Today: ${mins}m ${secs}s in $blockedLabel · opened ${appStat.openCount}×",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                Button(
                    onClick = onBackToStudy,
                    shape = RoundedCornerShape(AetherRadius.Sm),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .testTag("blocked_back_to_study"),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AetherAccent
                    )
                ) {
                    Icon(Icons.Outlined.School, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Back to Study")
                }

                OutlinedButton(
                    onClick = onGoHome,
                    shape = RoundedCornerShape(AetherRadius.Sm),
                    border = BorderStroke(1.dp, AetherBorder),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("blocked_go_home")
                ) {
                    Icon(Icons.Outlined.Home, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Go Home")
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    val isExamMode = cfg.blockingProfile == BlockingProfile.EXAM
                    val noTokens = tokensLeft <= 0
                    val canTempUnlock = !isExamMode && !noTokens && waitRemaining <= 0
                    val tempUnlockLabel = when {
                        isExamMode -> "Locked (Exam Mode)"
                        noTokens -> "No unlocks left"
                        waitRemaining > 0 -> "Wait ${waitRemaining}s…"
                        else -> "Unlock ${defaultUnlockMin}m ($tokensLeft left)"
                    }
                    OutlinedButton(
                        enabled = canTempUnlock,
                        onClick = { onTempUnlock(defaultUnlockMin) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("blocked_temp_unlock")
                    ) {
                        Icon(
                            if (canTempUnlock) Icons.Outlined.LockOpen else Icons.Outlined.Lock,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(tempUnlockLabel)
                    }
                    TextButton(
                        onClick = { showOverrideDialog = true },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("blocked_emergency_override")
                    ) {
                        Icon(Icons.Outlined.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Emergency Override")
                    }
                }

                Text(
                    text = "Calls, WhatsApp, and Kairos remain exempt at all times.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
    }

    if (showOverrideDialog) {
        AlertDialog(
            onDismissRequest = {
                showOverrideDialog = false
                overrideError = null
            },
            title = { Text("Audited Emergency Override") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "This override is logged. Enter a reason and PIN (if set).",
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
                    if (!overrideError.isNullOrBlank()) {
                        Text(
                            text = overrideError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = StateLimitedCoral
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val (ok, msg) = onEmergencyOverride(overrideReason, overridePin)
                        if (ok) {
                            showOverrideDialog = false
                        } else {
                            overrideError = msg
                        }
                    }
                ) {
                    Text("Release Lock")
                }
            },
            dismissButton = {
                TextButton(onClick = { showOverrideDialog = false }) { Text("Cancel") }
            }
        )
    }
}
