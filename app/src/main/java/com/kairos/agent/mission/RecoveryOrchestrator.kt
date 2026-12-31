package com.kairos.agent.mission

import android.content.Context
import com.kairos.agent.skills.NightShieldManager
import com.kairos.agent.skills.PersonalMovieProtocol
import com.kairos.agent.skills.StudyDnsFirewallService

enum class RecoverySeverity {
    OK,
    RECOVERABLE,
    INFO
}

data class RecoveryItem(
    val source: String,
    val severity: RecoverySeverity,
    val detail: String,
    val actionTaken: String = ""
)

data class RecoveryReport(
    val checkedAtMs: Long = System.currentTimeMillis(),
    val items: List<RecoveryItem> = emptyList(),
    val summary: String = "All systems healthy."
)

/**
 * Unified recovery orchestrator checking interrupted missions, Movie Protocol
 * unexpected closes, Night Shield status, and DNS firewall state.
 *
 * Never force-starts VPN or overrides explicit user pauses/cancellations.
 */
object RecoveryOrchestrator {

    fun inspect(context: Context, nowMs: Long = System.currentTimeMillis()): RecoveryReport {
        val appCtx = context.applicationContext
        val items = mutableListOf<RecoveryItem>()

        val missions = MissionStore.load(appCtx)
        val stuckRunning = missions.filter { it.status == MissionStatus.RUNNING }
        val waitingApproval = missions.filter { it.status == MissionStatus.WAITING_APPROVAL }
        if (stuckRunning.isNotEmpty()) {
            items += RecoveryItem(
                source = "Mission Queue",
                severity = RecoverySeverity.RECOVERABLE,
                detail = "${stuckRunning.size} mission(s) interrupted mid-run and ready to resume from checkpoint."
            )
        } else {
            items += RecoveryItem(
                source = "Mission Queue",
                severity = RecoverySeverity.OK,
                detail = "${missions.count { it.status.isActive() }} active, ${waitingApproval.size} waiting approval."
            )
        }

        val movieState = PersonalMovieProtocol.load(appCtx)
        val movieToday = PersonalMovieProtocol.dateKey(nowMs)
        if (movieState.hasActiveGrant(movieToday) &&
            movieState.playbackState.name == "CLOSED_UNEXPECTEDLY"
        ) {
            items += RecoveryItem(
                source = "Movie Protocol",
                severity = RecoverySeverity.RECOVERABLE,
                detail = "Playback closed unexpectedly — recovery check ready."
            )
        }

        val nightCfg = NightShieldManager.loadConfig(appCtx)
        if (nightCfg.enabled) {
            val active = NightShieldManager.isInCurfewWindow(nightCfg, nowMs)
            items += RecoveryItem(
                source = "Night Shield",
                severity = RecoverySeverity.INFO,
                detail = if (active) "Curfew active (${nightCfg.formattedStart()}–${nightCfg.formattedEnd()})."
                else "Armed for ${nightCfg.formattedStart()}–${nightCfg.formattedEnd()}."
            )
        }

        val vpn = StudyDnsFirewallService.state.value
        items += RecoveryItem(
            source = "Study Firewall",
            severity = RecoverySeverity.INFO,
            detail = if (vpn.active) "Active (blocked ${vpn.blockedCount}, forwarded ${vpn.forwardedCount})."
            else "Stopped (starts only when enabled by user)."
        )

        val recoverableCount = items.count { it.severity == RecoverySeverity.RECOVERABLE }
        val summary = if (recoverableCount == 0) {
            "No interrupted tasks found."
        } else {
            "Found $recoverableCount recoverable item(s)."
        }
        return RecoveryReport(checkedAtMs = nowMs, items = items, summary = summary)
    }

    fun recoverAllSafe(
        context: Context,
        scheduleBackground: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): RecoveryReport {
        val appCtx = context.applicationContext
        val items = mutableListOf<RecoveryItem>()

        val stuckRunning = MissionStore.load(appCtx).filter { it.status == MissionStatus.RUNNING }
        var requeued = 0
        for (mission in stuckRunning) {
            MissionStore.updateMission(appCtx, mission.id) {
                it.copy(
                    status = MissionStatus.QUEUED,
                    recoveryNote = "Recovered from interrupted run at checkpoint ${it.completedStepCount()}/${it.steps.size}."
                )
            }?.let { updated ->
                if (scheduleBackground) MissionWorker.enqueueMissionWork(appCtx, updated)
                requeued++
            }
        }
        if (requeued > 0) {
            items += RecoveryItem(
                source = "Mission Queue",
                severity = RecoverySeverity.OK,
                detail = "Recovered $requeued interrupted mission(s) back to queue.",
                actionTaken = "Re-queued from saved checkpoint"
            )
        }

        val movieRecovered = PersonalMovieProtocol.checkUnexpectedCloseRecovery(appCtx, nowMs)
        if (movieRecovered) {
            items += RecoveryItem(
                source = "Movie Protocol",
                severity = RecoverySeverity.OK,
                detail = "Finalized unexpectedly closed movie session safely.",
                actionTaken = "Revoked movie grants after grace period"
            )
        }

        val base = inspect(appCtx, nowMs)
        val combined = items + base.items.filterNot { it.source == "Mission Queue" && requeued > 0 }
        val summary = buildString {
            if (requeued > 0 || movieRecovered) {
                append("Recovered $requeued mission(s)")
                if (movieRecovered) append(" and finalized movie session")
                append(".")
            } else {
                append("System healthy — nothing needed recovery.")
            }
        }
        return RecoveryReport(checkedAtMs = nowMs, items = combined, summary = summary)
    }
}
