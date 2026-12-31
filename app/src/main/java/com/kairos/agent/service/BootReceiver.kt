package com.kairos.agent.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kairos.agent.core.DebugLog
import com.kairos.agent.proactive.RoutineEngine
import com.kairos.agent.proactive.RoutineScheduler
import com.kairos.agent.skills.LockdownPolicyEngine
import com.kairos.agent.skills.MorningWakeupScheduler
import com.kairos.agent.skills.NightShieldManager
import com.kairos.agent.skills.PersonalMovieProtocol
import com.kairos.agent.skills.StudyDnsFirewallService
import com.kairos.agent.skills.TomorrowPlanStore
import com.kairos.agent.tasks.TaskRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * Receives BOOT_COMPLETED / TIME_SET / TIMEZONE_CHANGED so Kairos restores enabled routines,
 * Night Shield curfew transitions, Morning Focus alarm, pending task reminders, movie protocol
 * recovery, and active blocker/VPN persistence across device restarts and clock changes.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_TIME_CHANGED &&
            action != Intent.ACTION_TIMEZONE_CHANGED
        ) return
        val pending = goAsync()
        val appContext = context.applicationContext
        Thread {
            try {
                val routines = runBlocking {
                    RoutineEngine(appContext).routines.first()
                }
                var routineCount = 0
                routines.filter { it.enabled }.forEach {
                    RoutineScheduler.scheduleDaily(appContext, it)
                    routineCount++
                }
                val reminderCount = TaskRepository.getInstance(appContext).rescheduleAllPendingReminders()
                val lockdownActive = LockdownPolicyEngine.isLockdownActive(appContext)
                NightShieldManager.scheduleTransitions(appContext)
                val plan = TomorrowPlanStore.load(appContext)
                MorningWakeupScheduler.scheduleDaily(appContext, plan.wakeAlarmHour, plan.wakeAlarmMinute)
                PersonalMovieProtocol.checkUnexpectedCloseRecovery(appContext)
                StudyDnsFirewallService.reloadPolicyFromDisk(appContext)
                DebugLog.info(
                    "Boot",
                    "Recovery ($action): routines=$routineCount, taskReminders=$reminderCount, lockdownActive=$lockdownActive, nightShield=${NightShieldManager.isNightShieldActive(appContext)}"
                )
            } catch (t: Throwable) {
                DebugLog.warn("Boot", "Recovery error: ${t.message}")
            } finally {
                runCatching { pending.finish() }
            }
        }.start()
    }
}
