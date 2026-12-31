package com.kairos.agent.proactive

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import com.kairos.agent.device.NotificationHub
import com.kairos.agent.device.SystemStatus
import com.kairos.agent.voice.RateLimitManager
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Generates Good Morning briefings, clean notification triage ("anything important?"),
 * and today's calendar summaries. Never prints package names.
 */
object Briefings {

    fun buildMorningBriefing(context: Context, rateLimitManager: RateLimitManager): String {
        val snap = SystemStatus.snapshot(context, rateLimitManager)
        val events = readTodayCalendarTitles(context)
        val triage = buildNotificationTriageShort()

        return buildString {
            append("Good morning, Hisham. ")
            append("Battery ${snap.batteryPercent}%${if (snap.isCharging) " charging" else ""}, ${snap.networkLabel}. ")
            if (events.isNotEmpty()) {
                append("${events.size} calendar item(s) today: ${events.take(3).joinToString(", ")}. ")
            } else {
                append("No calendar events today. ")
            }
            append(triage)
        }.trim()
    }

    fun buildNotificationTriage(): String {
        val notifs = NotificationHub.notifications.value
        if (notifs.isEmpty()) {
            return if (NotificationHub.isConnected.value) {
                "Nothing important right now."
            } else {
                "Notification Hub isn't enabled yet. Turn it on in Readiness."
            }
        }
        return buildNotificationTriageShort()
    }

    private fun buildNotificationTriageShort(): String {
        val notifs = NotificationHub.notifications.value
        if (notifs.isEmpty()) return "No new messages."

        // Group by sender title (falling back to clean app label, never package name)
        val grouped = notifs.groupBy { n ->
            n.title.ifBlank { n.appLabel }.trim()
        }.entries.sortedByDescending { it.value.size }

        val topParts = grouped.take(4).mapIndexed { index, (sender, items) ->
            val count = items.size
            val noun = if (items.any { it.hasReplyAction }) {
                if (count == 1) "message" else "messages"
            } else {
                if (count == 1) "alert" else "alerts"
            }
            if (index == 0) {
                "$count $noun from $sender"
            } else {
                "$count from $sender"
            }
        }

        val extraSenders = grouped.size - topParts.size
        val summary = topParts.joinToString(", ")
        return if (extraSenders > 0) {
            "$summary, and $extraSenders more."
        } else {
            "$summary."
        }
    }

    fun readTodayCalendarTitles(context: Context): List<String> {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CALENDAR
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return emptyList()

        val startOfDay = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
        }.timeInMillis
        val endOfDay = startOfDay + 24L * 60L * 60L * 1_000L

        return runCatching {
            val result = mutableListOf<String>()
            val projection = arrayOf(
                CalendarContract.Events.TITLE,
                CalendarContract.Events.DTSTART
            )
            val selection = "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} <= ?"
            val args = arrayOf(startOfDay.toString(), endOfDay.toString())
            val fmt = SimpleDateFormat("HH:mm", Locale.US)

            context.contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                projection,
                selection,
                args,
                "${CalendarContract.Events.DTSTART} ASC"
            )?.use { cursor ->
                while (cursor.moveToNext() && result.size < 6) {
                    val title = cursor.getString(0).orEmpty()
                    val startMs = cursor.getLong(1)
                    if (title.isNotBlank()) result += "${fmt.format(Date(startMs))} $title"
                }
            }
            result
        }.getOrDefault(emptyList())
    }
}
