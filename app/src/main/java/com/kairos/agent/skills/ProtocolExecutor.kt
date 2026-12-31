package com.kairos.agent.skills

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import com.kairos.agent.core.DebugLog
import com.kairos.agent.ui.LiveAssistantOverlayService

data class ProtocolExecutionResult(
    val ok: Boolean,
    val protocol: String,
    val hudState: String,
    val steps: Map<String, String>,
    val summary: String,
    val timestampMs: Long = System.currentTimeMillis()
) {
    fun telemetryLine(): String = steps.entries.joinToString(", ") { "${it.key}=${it.value}" }
}

/**
 * Executes named Kairos protocols (`focus`, `lockdown`, `stand_down`) against real Android
 * services (Spotify, CameraGuardForegroundService, NotificationManager DND, AudioManager)
 * and emits honest per-step telemetry instead of fake confirmations.
 */
object ProtocolExecutor {
    const val HUD_IDLE_TEAL = "IDLE_TEAL"
    const val HUD_ALERT_CRIMSON = "ALERT_CRIMSON"

    @Volatile private var prevInterruptionFilter: Int? = null
    @Volatile private var prevRingerMode: Int? = null
    @Volatile private var prevNotifVolume: Int? = null
    @Volatile var lastResult: ProtocolExecutionResult? = null
        private set

    internal fun resetSavedAudioStateForTest() {
        prevInterruptionFilter = null
        prevRingerMode = null
        prevNotifVolume = null
        lastResult = null
    }

    fun executeFocus(context: Context): ProtocolExecutionResult {
        val steps = linkedMapOf<String, String>()
        val applied = mutableListOf<String>()
        val blocked = mutableListOf<String>()

        // 1. Multi-playlist Spotify launcher ("focus", fallback to first saved playlist)
        val saved = SpotifyUriConfig.getSavedPlaylists(context)
        val targetPlaylist = saved.firstOrNull { it.name.equals("focus", ignoreCase = true) }?.name
            ?: saved.firstOrNull()?.name ?: "focus"
        val playRes = SpotifyAutoPlaySkill.play(context, targetPlaylist)
        when {
            playRes.ok -> {
                steps["spotify"] = "ok"
                applied.add("Spotify ($targetPlaylist)")
            }
            !SpotifyAutoPlaySkill.isSpotifyInstalled(context) -> {
                steps["spotify"] = "not_installed"
                blocked.add("Spotify not installed")
            }
            else -> {
                steps["spotify"] = "failed"
                blocked.add("Spotify launch failed")
            }
        }

        // 2. CameraGuardForegroundService -> ACTION_SET_GUARD_IDLE
        val camStatus = CameraGuardForegroundService.setGuardIdle(context)
        steps["cam"] = camStatus
        if (camStatus == "guard_idle") applied.add("CameraGuard idle")
        else blocked.add("CameraGuard ($camStatus)")

        // 3. Quiet mode via NotificationManager DND, falling back to AudioManager (never swallow SecurityException)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (nm != null && nm.isNotificationPolicyAccessGranted) {
            try {
                if (prevInterruptionFilter == null) {
                    prevInterruptionFilter = nm.currentInterruptionFilter
                }
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                steps["dnd"] = "ok"
                applied.add("DND priority")
            } catch (se: SecurityException) {
                DebugLog.warn("ProtocolExecutor", "DND SecurityException: ${se.message}")
                steps["dnd"] = "blocked"
                blocked.add("DND blocked (${se::class.simpleName})")
            }
        } else {
            steps["dnd"] = "needs_permission"
            blocked.add("DND needs policy access")
            if (am != null) {
                try {
                    if (prevRingerMode == null) prevRingerMode = am.ringerMode
                    if (prevNotifVolume == null) prevNotifVolume = am.getStreamVolume(AudioManager.STREAM_NOTIFICATION)
                    am.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 0, 0)
                    steps["audio"] = "ok"
                    applied.add("notification volume muted")
                } catch (se: SecurityException) {
                    DebugLog.warn("ProtocolExecutor", "AudioManager SecurityException: ${se.message}")
                    steps["audio"] = "needs_permission"
                    blocked.add("ringer quiet blocked (${se::class.simpleName})")
                }
            } else {
                steps["audio"] = "unavailable"
            }
        }

        StudySessionManager.startFocus(context, activateBlocker = false)
        LiveAssistantOverlayService.postProtocolMode(HUD_IDLE_TEAL)
        val telemetry = steps.entries.joinToString(", ") { "${it.key}=${it.value}" }
        val summary = buildString {
            append("Protocol Focus: ")
            if (applied.isNotEmpty()) append("applied ${applied.joinToString(", ")}")
            if (blocked.isNotEmpty()) {
                if (applied.isNotEmpty()) append("; ")
                append("blocked ${blocked.joinToString(", ")}")
            }
            append(" [$telemetry].")
        }
        LiveAssistantOverlayService.postExternalStatus("Focus: $telemetry")
        DebugLog.info("ProtocolExecutor", summary)
        return ProtocolExecutionResult(
            ok = applied.isNotEmpty(),
            protocol = "focus",
            hudState = HUD_IDLE_TEAL,
            steps = steps,
            summary = summary
        ).also { lastResult = it }
    }

    fun executeLockdown(context: Context): ProtocolExecutionResult {
        val ts = System.currentTimeMillis()
        val steps = linkedMapOf<String, String>()
        val cfg = LockdownPolicyEngine.loadConfig(context)
        LockdownPolicyEngine.setLockdownActive(context, true, nowMs = ts)

        val camStatus = CameraGuardForegroundService.startThreatRecording(context)
        steps["cam"] = camStatus

        val blockerStatus = dispatchBlockerUri(context, cfg.blockerPackage, cfg.lockdownUri, isLockdown = true)
        steps["blocker"] = blockerStatus

        val chimeStatus = runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_ALARM, 80)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 180)
            tg.release()
            "ok"
        }.getOrElse { err ->
            DebugLog.warn("ProtocolExecutor", "Alert chime failed: ${err.message}")
            "unavailable"
        }
        steps["chime"] = chimeStatus
        steps["ts"] = ts.toString()

        LiveAssistantOverlayService.postProtocolMode(HUD_ALERT_CRIMSON)
        val telemetry = steps.entries.joinToString(", ") { "${it.key}=${it.value}" }
        val summary = "Protocol Lockdown at $ts [$telemetry]."
        LiveAssistantOverlayService.postExternalStatus("Lockdown: $telemetry")
        DebugLog.warn("ProtocolExecutor", summary)
        return ProtocolExecutionResult(
            ok = camStatus == "recording" || blockerStatus == "ok" || blockerStatus == "guard_active",
            protocol = "lockdown",
            hudState = HUD_ALERT_CRIMSON,
            steps = steps,
            summary = summary,
            timestampMs = ts
        ).also { lastResult = it }
    }

    fun executeStandDown(context: Context, pinInput: String? = null): ProtocolExecutionResult {
        val steps = linkedMapOf<String, String>()
        val gateBlock = LockdownPolicyEngine.checkStandDownGate(context, pinInput)
        if (gateBlock != null) {
            steps["gate"] = gateBlock
            val telemetry = steps.entries.joinToString(", ") { "${it.key}=${it.value}" }
            val summary = "Stand Down refused ($gateBlock) during active study window [$telemetry]."
            LiveAssistantOverlayService.postExternalStatus("Stand down blocked: $gateBlock")
            DebugLog.warn("ProtocolExecutor", summary)
            return ProtocolExecutionResult(
                ok = false,
                protocol = "stand_down",
                hudState = HUD_ALERT_CRIMSON,
                steps = steps,
                summary = summary
            ).also { lastResult = it }
        }

        val cfg = LockdownPolicyEngine.loadConfig(context)
        LockdownPolicyEngine.setLockdownActive(context, false)
        StudySessionManager.endSession(context, completed = false)
        steps["blocker"] = dispatchBlockerUri(context, cfg.blockerPackage, cfg.unlockUri, isLockdown = false)

        val camStatus = CameraGuardForegroundService.stopThreatRecording(context)
        steps["cam"] = camStatus

        val savedFilter = prevInterruptionFilter
        if (savedFilter != null) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (nm != null && nm.isNotificationPolicyAccessGranted) {
                try {
                    nm.setInterruptionFilter(savedFilter)
                    prevInterruptionFilter = null
                    steps["dnd"] = "restored"
                } catch (se: SecurityException) {
                    DebugLog.warn("ProtocolExecutor", "DND restore SecurityException: ${se.message}")
                    steps["dnd"] = "blocked"
                }
            } else {
                steps["dnd"] = "needs_permission"
            }
        } else {
            steps["dnd"] = "unchanged"
        }

        val savedVol = prevNotifVolume
        val savedRinger = prevRingerMode
        if (savedVol != null || savedRinger != null) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                try {
                    if (savedVol != null) am.setStreamVolume(AudioManager.STREAM_NOTIFICATION, savedVol, 0)
                    if (savedRinger != null) am.ringerMode = savedRinger
                    prevNotifVolume = null
                    prevRingerMode = null
                    steps["audio"] = "restored"
                } catch (se: SecurityException) {
                    DebugLog.warn("ProtocolExecutor", "Audio restore SecurityException: ${se.message}")
                    steps["audio"] = "blocked"
                }
            }
        } else {
            steps["audio"] = "unchanged"
        }

        LiveAssistantOverlayService.postProtocolMode(HUD_IDLE_TEAL)
        val telemetry = steps.entries.joinToString(", ") { "${it.key}=${it.value}" }
        val summary = "Protocol Stand Down [$telemetry]."
        LiveAssistantOverlayService.postExternalStatus("Stand down: $telemetry")
        DebugLog.info("ProtocolExecutor", summary)
        return ProtocolExecutionResult(
            ok = true,
            protocol = "stand_down",
            hudState = HUD_IDLE_TEAL,
            steps = steps,
            summary = summary
        ).also { lastResult = it }
    }

    @Volatile private var lastMorningFocusDay: String = ""

    /**
     * Activates or ends Night Shield digital curfew through the single central coordinator.
     * Preserves Clock, WhatsApp, Kairos Agent, and Phone Dialer automatically.
     */
    fun executeNightShield(context: Context, active: Boolean): ProtocolExecutionResult {
        val steps = linkedMapOf<String, String>()
        val nowMs = System.currentTimeMillis()
        val cfg = NightShieldManager.loadConfig(context)
        if (active) {
            val today = TomorrowPlanStore.todayKey(nowMs)
            val plan = TomorrowPlanStore.load(context)
            // Keep VPN website rules armed if prepared
            if (StudyDnsFirewallService.prepareIntent(context) == null) {
                StudyDnsFirewallService.start(context)
                steps["vpn"] = "started"
            } else {
                steps["vpn"] = "needs_permission"
            }
            steps["window"] = "${cfg.formattedStart()}-${cfg.formattedEnd()}"
            steps["protected"] = "clock,whatsapp,kairos,dialer"
            steps["tomorrow_tasks"] = plan.tasks.size.toString()
            steps["date"] = today
            LiveAssistantOverlayService.postExternalStatus("Night Shield active (${cfg.formattedStart()}–${cfg.formattedEnd()})")
        } else {
            steps["curfew"] = "ended"
            // Morning transition can hand off cleanly to Morning Focus if scheduled
            LiveAssistantOverlayService.postExternalStatus("Night Shield ended")
        }
        val summary = if (active) {
            "Night Shield active (${cfg.formattedStart()}–${cfg.formattedEnd()}). Clock, WhatsApp, Phone, and Kairos remain open."
        } else {
            "Night Shield ended for the morning."
        }
        DebugLog.info("ProtocolExecutor", summary)
        return ProtocolExecutionResult(
            ok = true,
            protocol = if (active) "night_shield_on" else "night_shield_off",
            hudState = HUD_IDLE_TEAL,
            steps = steps,
            summary = summary,
            timestampMs = nowMs
        ).also { lastResult = it }
    }

    /**
     * Single-source-of-truth Morning Focus activation triggered by actual alarm ring (or late-wake recovery).
     * Deduplicates repeated alarm broadcasts within the same day unless `force` is true.
     */
    fun executeMorningFocus(
        context: Context,
        triggerSource: String = "kairos_alarm",
        force: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): ProtocolExecutionResult {
        val today = TomorrowPlanStore.todayKey(nowMs)
        val steps = linkedMapOf<String, String>()
        if (!force && lastMorningFocusDay == today && triggerSource != "manual") {
            steps["dedup"] = "already_activated_today"
            return ProtocolExecutionResult(
                ok = true,
                protocol = "morning_focus",
                hudState = HUD_IDLE_TEAL,
                steps = steps,
                summary = "Morning Focus already activated today.",
                timestampMs = nowMs
            )
        }
        lastMorningFocusDay = today
        val plan = TomorrowPlanStore.load(context)
        val firstTask = plan.firstImportantTask()

        // 1. Apply planned blocking profile + enable immediate blocking
        LockdownPolicyEngine.applyBlockingProfile(context, plan.blockingProfile)
        LockdownPolicyEngine.setImmediateBlockEnabled(context, true)
        steps["profile"] = plan.blockingProfile.name

        // 2. Start Study DNS Firewall if VPN permission is already granted (honest if missing)
        if (StudyDnsFirewallService.prepareIntent(context) == null) {
            StudyDnsFirewallService.start(context)
            steps["vpn"] = "active"
        } else {
            steps["vpn"] = "needs_permission"
        }

        // 3. Reload website rules & movie protocol grants for today
        StudyDnsFirewallService.reloadPolicyFromDisk(context)
        val movieActive = PersonalMovieProtocol.load(context).hasActiveGrant(today)
        steps["movie_protocol"] = if (movieActive) "armed_for_today" else "locked"
        steps["trigger"] = triggerSource
        steps["first_task"] = firstTask?.title?.take(48) ?: "none_planned"

        // 4. Record wake timestamp cleanly for sleep/wake awareness
        MedicationRoutineStore.recordWakeTime(context, nowMs)

        LiveAssistantOverlayService.postProtocolMode(HUD_IDLE_TEAL)
        val summary = buildString {
            append("Morning Focus active")
            if (steps["vpn"] == "needs_permission") append(" (VPN permission still needed)")
            if (firstTask != null) append(" · First task: ${firstTask.title}")
            append(".")
        }
        LiveAssistantOverlayService.postExternalStatus(summary)
        DebugLog.info("ProtocolExecutor", "$summary [${steps.entries.joinToString(", ") { "${it.key}=${it.value}" }}]")
        return ProtocolExecutionResult(
            ok = true,
            protocol = "morning_focus",
            hudState = HUD_IDLE_TEAL,
            steps = steps,
            summary = summary,
            timestampMs = nowMs
        ).also { lastResult = it }
    }

    internal fun resetMorningFocusDedupForTest() {
        lastMorningFocusDay = ""
    }

    private fun dispatchBlockerUri(
        context: Context,
        blockerPackage: String,
        rawUri: String,
        isLockdown: Boolean
    ): String {
        val pkg = blockerPackage.trim()
        if (pkg.isEmpty()) return if (isLockdown) "guard_active" else "disabled"
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(rawUri.trim())).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
            "ok"
        }.getOrElse { err ->
            DebugLog.warn("ProtocolExecutor", "Blocker URI failed ($rawUri -> $pkg): ${err::class.simpleName}: ${err.message}")
            "no_hook"
        }
    }
}
