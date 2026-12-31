package com.kairos.agent.skills

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class PlanPriority(val label: String) {
    HIGH("High"),
    MEDIUM("Medium"),
    LOW("Low")
}

data class PlannedTaskItem(
    val id: String = UUID.randomUUID().toString().take(8),
    val title: String,
    val subject: String = "",
    val priority: PlanPriority = PlanPriority.MEDIUM,
    val suggestedSlot: String = "", // Never invents deadlines; optional user-entered time
    val firstSmallStep: String = "",
    val completed: Boolean = false
)

data class TomorrowPlan(
    val dateKey: String,
    val dailyGoal: String = "",
    val wakeAlarmHour: Int = MorningWakeupScheduler.DEFAULT_HOUR,
    val wakeAlarmMinute: Int = MorningWakeupScheduler.DEFAULT_MINUTE,
    val blockingProfile: BlockingProfile = BlockingProfile.EXAM,
    val tasks: List<PlannedTaskItem> = emptyList(),
    val movieConfirmedTonight: Boolean = false,
    val movieNote: String = "",
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun firstImportantTask(): PlannedTaskItem? =
        tasks.firstOrNull { !it.completed && it.priority == PlanPriority.HIGH }
            ?: tasks.firstOrNull { !it.completed }

    fun nextSmallAction(): String =
        firstImportantTask()?.let { t ->
            t.firstSmallStep.ifBlank { "Open ${t.subject.ifBlank { "your notes" }} and spend 5 minutes on: ${t.title}" }
        }.orEmpty().ifBlank { "Pick one small task to start with." }
}

/**
 * Persistent Tomorrow Setup & Night Planning store.
 * Parses natural voice/text plans into structured, editable tasks without inventing fake deadlines,
 * and feeds both the Night Shield / Morning Focus routine and the Personal Movie Protocol confirmation.
 */
object TomorrowPlanStore {
    private const val PREFS_NAME = "kairos_tomorrow_plan"
    private const val KEY_PLAN_JSON = "plan_v1"

    fun todayKey(nowMs: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))

    fun tomorrowKey(nowMs: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs + 86_400_000L))

    fun load(context: Context): TomorrowPlan {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PLAN_JSON, null)
        if (raw.isNullOrBlank()) return TomorrowPlan(dateKey = tomorrowKey())
        return runCatching { fromJson(JSONObject(raw)) }
            .getOrDefault(TomorrowPlan(dateKey = tomorrowKey()))
    }

    fun save(context: Context, plan: TomorrowPlan) {
        val stamped = plan.copy(updatedAtMs = System.currentTimeMillis())
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PLAN_JSON, toJson(stamped).toString())
            .apply()
    }

    /**
     * Parses free-form voice or typed night planning text into realistic, editable tasks.
     * Deliberately NEVER invents deadlines or fake due times.
     */
    fun parseNaturalPlan(
        rawText: String,
        targetDateKey: String = tomorrowKey()
    ): List<PlannedTaskItem> {
        val lines = rawText
            .split(Regex("""[\n;•]+|(?:\bthen\b)|(?:\band then\b)""", RegexOption.IGNORE_CASE))
            .map { it.trim().trimStart('-', '*', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', '.', ')').trim() }
            .filter { it.length >= 3 }

        return lines.take(12).mapIndexed { idx, segment ->
            val low = segment.lowercase(Locale.US)
            val priority = when {
                low.contains("urgent") || low.contains("important") || low.contains("exam") ||
                    low.contains("must") || idx == 0 -> PlanPriority.HIGH
                low.contains("optional") || low.contains("later") || low.contains("maybe") -> PlanPriority.LOW
                else -> PlanPriority.MEDIUM
            }
            val subject = when {
                "physics" in low -> "Physics"
                "math" in low || "maths" in low -> "Mathematics"
                "chem" in low -> "Chemistry"
                "bio" in low -> "Biology"
                "history" in low -> "History"
                "english" in low -> "English"
                "code" in low || "coding" in low || "python" in low -> "Computer Science"
                else -> ""
            }
            // Extract ONLY explicitly stated time expressions like "6am" or "18:30"
            val explicitTime = Regex("""\b(\d{1,2}(?::\d{2})?\s*(?:am|pm)|\d{1,2}:\d{2})\b""", RegexOption.IGNORE_CASE)
                .find(segment)?.value.orEmpty()
            val cleanedTitle = segment.replaceFirstChar { it.uppercase() }.take(120)
            PlannedTaskItem(
                title = cleanedTitle,
                subject = subject,
                priority = priority,
                suggestedSlot = explicitTime,
                firstSmallStep = "Start 5-minute warm-up on: $cleanedTitle"
            )
        }
    }

    fun toJson(p: TomorrowPlan): JSONObject = JSONObject().apply {
        put("dateKey", p.dateKey)
        put("dailyGoal", p.dailyGoal)
        put("wakeAlarmHour", p.wakeAlarmHour)
        put("wakeAlarmMinute", p.wakeAlarmMinute)
        put("blockingProfile", p.blockingProfile.name)
        put("movieConfirmedTonight", p.movieConfirmedTonight)
        put("movieNote", p.movieNote)
        put("updatedAtMs", p.updatedAtMs)
        val arr = JSONArray()
        p.tasks.forEach { t ->
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("title", t.title)
                    .put("subject", t.subject)
                    .put("priority", t.priority.name)
                    .put("suggestedSlot", t.suggestedSlot)
                    .put("firstSmallStep", t.firstSmallStep)
                    .put("completed", t.completed)
            )
        }
        put("tasks", arr)
    }

    fun fromJson(o: JSONObject): TomorrowPlan {
        val arr = o.optJSONArray("tasks") ?: JSONArray()
        val tasks = mutableListOf<PlannedTaskItem>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val title = item.optString("title", "").trim()
            if (title.isEmpty()) continue
            val prio = runCatching { PlanPriority.valueOf(item.optString("priority", PlanPriority.MEDIUM.name)) }
                .getOrDefault(PlanPriority.MEDIUM)
            tasks.add(
                PlannedTaskItem(
                    id = item.optString("id", UUID.randomUUID().toString().take(8)),
                    title = title,
                    subject = item.optString("subject", ""),
                    priority = prio,
                    suggestedSlot = item.optString("suggestedSlot", ""),
                    firstSmallStep = item.optString("firstSmallStep", ""),
                    completed = item.optBoolean("completed", false)
                )
            )
        }
        val profile = runCatching {
            BlockingProfile.valueOf(o.optString("blockingProfile", BlockingProfile.EXAM.name))
        }.getOrDefault(BlockingProfile.EXAM)
        return TomorrowPlan(
            dateKey = o.optString("dateKey", tomorrowKey()),
            dailyGoal = o.optString("dailyGoal", ""),
            wakeAlarmHour = o.optInt("wakeAlarmHour", MorningWakeupScheduler.DEFAULT_HOUR).coerceIn(0, 23),
            wakeAlarmMinute = o.optInt("wakeAlarmMinute", MorningWakeupScheduler.DEFAULT_MINUTE).coerceIn(0, 59),
            blockingProfile = profile,
            tasks = tasks,
            movieConfirmedTonight = o.optBoolean("movieConfirmedTonight", false),
            movieNote = o.optString("movieNote", ""),
            updatedAtMs = o.optLong("updatedAtMs", 0L)
        )
    }
}
