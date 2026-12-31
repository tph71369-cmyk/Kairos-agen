package com.kairos.agent.proactive

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kairos.agent.KairosApplication
import com.kairos.agent.core.DebugLog
import java.util.Calendar

/**
 * Schedules daily routine alarms via AlarmManager (safe inexact fallback on Android 13+/14+).
 */
object RoutineScheduler {

    private const val EXTRA_COMMAND = "routine_command"
    private const val EXTRA_NAME = "routine_name"

    fun scheduleDaily(context: Context, routine: AgentRoutine) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, RoutineAlarmReceiver::class.java).apply {
            putExtra(EXTRA_COMMAND, routine.command)
            putExtra(EXTRA_NAME, routine.name)
        }
        val pending = PendingIntent.getBroadcast(
            context,
            routine.id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, routine.triggerHour)
            set(Calendar.MINUTE, routine.triggerMinute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }

        am.setInexactRepeating(
            AlarmManager.RTC_WAKEUP,
            cal.timeInMillis,
            AlarmManager.INTERVAL_DAY,
            pending
        )
        DebugLog.info("Scheduler", "Scheduled \"${routine.name}\" daily at ${routine.triggerHour}:${"%02d".format(routine.triggerMinute)}")
    }

    fun cancel(context: Context, routineId: String) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, RoutineAlarmReceiver::class.java)
        val pending = PendingIntent.getBroadcast(
            context,
            routineId.hashCode(),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        am.cancel(pending)
        pending.cancel()
        DebugLog.info("Scheduler", "Cancelled routine $routineId")
    }
}

class RoutineAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val command = intent.getStringExtra("routine_command").orEmpty()
        val name = intent.getStringExtra("routine_name").orEmpty().ifBlank { "Routine" }
        DebugLog.info("Scheduler", "Routine fired: $name -> \"$command\"")
        if (command.isBlank()) return

        val pending = goAsync()
        val appContext = context.applicationContext
        Thread {
            try {
                val app = appContext as? KairosApplication
                if (app != null) {
                    app.container.voiceCoordinator.submitTextTurn(command, speakReply = true)
                } else {
                    postFallbackNotification(appContext, name, command)
                }
            } catch (t: Throwable) {
                DebugLog.warn("Scheduler", "Routine execution failed: ${t.message}")
                postFallbackNotification(appContext, name, command)
            } finally {
                runCatching { pending.finish() }
            }
        }.start()
    }

    private fun postFallbackNotification(context: Context, title: String, command: String) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            val channelId = "kairos_routines"
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val ch = android.app.NotificationChannel(
                    channelId,
                    "Kairos Routines",
                    android.app.NotificationManager.IMPORTANCE_DEFAULT
                )
                nm.createNotificationChannel(ch)
            }
            val n = androidx.core.app.NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle("Kairos: $title")
                .setContentText("Scheduled command: $command")
                .setAutoCancel(true)
                .build()
            nm.notify(title.hashCode(), n)
        }
    }
}
