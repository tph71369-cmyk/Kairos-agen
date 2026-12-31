package com.kairos.agent.skills

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import java.util.concurrent.TimeUnit

data class CalendarEventItem(
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val isExam: Boolean,
    val isLecture: Boolean
)

data class ExamCountdownResult(
    val title: String,
    val daysRemaining: Int,
    val recommendedProfile: BlockingProfile
)

/**
 * Reads upcoming calendar events (least-privilege `READ_CALENDAR`) to detect lectures,
 * build study windows automatically, and escalate blocking strictness before exams.
 */
object CalendarStudySync {
    private val EXAM_KEYWORDS = listOf("exam", "test", "quiz", "midterm", "final", "jee", "neet", "viva", "board")
    private val LECTURE_KEYWORDS = listOf("lecture", "class", "lab", "study", "revision", "coaching", "tuition", "seminar")

    fun recommendProfileForDaysLeft(daysLeft: Int): BlockingProfile = when {
        daysLeft <= 5 -> BlockingProfile.EXAM
        daysLeft <= 14 -> BlockingProfile.READING
        else -> BlockingProfile.CUSTOM
    }

    fun isExamTitle(title: String): Boolean {
        val t = title.lowercase()
        return EXAM_KEYWORDS.any { t.contains(it) }
    }

    fun isLectureTitle(title: String): Boolean {
        val t = title.lowercase()
        return LECTURE_KEYWORDS.any { t.contains(it) }
    }

    fun hasCalendarPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** Returns upcoming calendar events for the next [daysAhead] days (empty if permission missing). */
    fun fetchUpcomingEvents(
        context: Context,
        daysAhead: Int = 30,
        nowMs: Long = System.currentTimeMillis()
    ): List<CalendarEventItem> {
        if (!hasCalendarPermission(context)) return emptyList()
        val endMs = nowMs + TimeUnit.DAYS.toMillis(daysAhead.toLong())
        val out = mutableListOf<CalendarEventItem>()
        runCatching {
            val projection = arrayOf(
                CalendarContract.Events.TITLE,
                CalendarContract.Events.DTSTART,
                CalendarContract.Events.DTEND
            )
            val sel = "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} <= ?"
            val args = arrayOf(nowMs.toString(), endMs.toString())
            context.contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                projection,
                sel,
                args,
                "${CalendarContract.Events.DTSTART} ASC"
            )?.use { cursor ->
                while (cursor.moveToNext() && out.size < 40) {
                    val title = cursor.getString(0)?.trim().orEmpty()
                    val start = cursor.getLong(1)
                    val end = cursor.getLong(2).takeIf { it > start } ?: (start + 3_600_000L)
                    if (title.isNotEmpty()) {
                        out.add(
                            CalendarEventItem(
                                title = title,
                                startMs = start,
                                endMs = end,
                                isExam = isExamTitle(title),
                                isLecture = isLectureTitle(title)
                            )
                        )
                    }
                }
            }
        }
        return out
    }

    fun findNearestExam(events: List<CalendarEventItem>, nowMs: Long = System.currentTimeMillis()): ExamCountdownResult? {
        val next = events.filter { it.isExam && it.startMs >= nowMs }.minByOrNull { it.startMs } ?: return null
        val days = TimeUnit.MILLISECONDS.toDays((next.startMs - nowMs).coerceAtLeast(0L)).toInt()
        return ExamCountdownResult(
            title = next.title,
            daysRemaining = days,
            recommendedProfile = recommendProfileForDaysLeft(days)
        )
    }

    /** Formats today's study/lecture summary line for briefings. */
    fun summarizeToday(context: Context, nowMs: Long = System.currentTimeMillis()): String {
        if (!hasCalendarPermission(context)) return "Calendar permission not granted."
        val events = fetchUpcomingEvents(context, daysAhead = 1, nowMs = nowMs)
        if (events.isEmpty()) return "No scheduled events in the next 24 hours."
        val nearestExam = findNearestExam(fetchUpcomingEvents(context, daysAhead = 30, nowMs = nowMs), nowMs)
        val examPart = nearestExam?.let { " • Next exam: ${it.title} in ${it.daysRemaining}d" }.orEmpty()
        return "${events.size} event(s) upcoming (next: ${events.first().title})$examPart."
    }
}
