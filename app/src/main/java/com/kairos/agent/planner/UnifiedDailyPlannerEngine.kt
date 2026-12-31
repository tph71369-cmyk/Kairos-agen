package com.kairos.agent.planner

import android.content.Context
import com.kairos.agent.intelligence.DecisionJournalStore
import com.kairos.agent.mission.MissionStore
import com.kairos.agent.skills.CalendarStudySync
import com.kairos.agent.skills.PlanPriority
import com.kairos.agent.skills.TomorrowPlanStore
import com.kairos.agent.tasks.TaskPriority
import com.kairos.agent.tasks.TaskRepository
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class PlannerItemKind(val label: String) {
    TASK("Task"),
    TOMORROW_PLAN("Plan"),
    MISSION("Mission"),
    DECISION_REVIEW("Review")
}

data class UnifiedPlanItem(
    val id: String,
    val kind: PlannerItemKind,
    val title: String,
    val subtitle: String,
    val priorityWeight: Int,
    val estimatedMinutes: Int,
    val completed: Boolean,
    val sourceId: String
)

data class DailyScheduleBlock(
    val startLabel: String,
    val endLabel: String,
    val title: String,
    val kind: PlannerItemKind,
    val minutes: Int
)

data class UnifiedDayPlan(
    val dateKey: String,
    val goal: String,
    val nextSmallAction: String,
    val wakeTimeLabel: String,
    val calendarSummary: String,
    val items: List<UnifiedPlanItem>,
    val scheduleBlocks: List<DailyScheduleBlock>,
    val totalPlannedMinutes: Int,
    val completedCount: Int,
    val openDecisionReviews: Int,
    val activeMissions: Int
)

/**
 * Read-only aggregator uniting Tasks, Tomorrow Plan, Calendar summary,
 * active Missions, and Decision Reviews due today — without migrating or
 * duplicating any underlying store.
 */
object UnifiedDailyPlannerEngine {
    private const val BREAK_BETWEEN_BLOCKS_MIN = 10
    private const val MAX_BLOCKS = 8

    fun buildDayPlan(
        context: Context,
        startHour: Int = 8,
        startMinute: Int = 0,
        nowMs: Long = System.currentTimeMillis()
    ): UnifiedDayPlan {
        val appCtx = context.applicationContext
        val dateKey = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))

        val tomorrow = runCatching { TomorrowPlanStore.load(appCtx) }.getOrNull()
        val tasks = runCatching { TaskRepository.getInstance(appCtx).tasks.value }.getOrDefault(emptyList())
        val missions = runCatching { MissionStore.load(appCtx) }.getOrDefault(emptyList())
        val dueDecisions = runCatching { DecisionJournalStore.dueForReview(appCtx, nowMs) }.getOrDefault(emptyList())
        val calendarSummary = runCatching { CalendarStudySync.summarizeToday(appCtx, nowMs) }
            .getOrDefault("Calendar access not granted.")

        val items = mutableListOf<UnifiedPlanItem>()

        tasks.forEach { t ->
            items += UnifiedPlanItem(
                id = "task:${t.id}",
                kind = PlannerItemKind.TASK,
                title = t.title,
                subtitle = t.notes.ifBlank { "${t.estimatedMinutes}m · ${t.priority.label}" },
                priorityWeight = t.priority.level * 10,
                estimatedMinutes = t.estimatedMinutes.coerceIn(5, 180),
                completed = t.isCompleted,
                sourceId = t.id
            )
        }

        val existingTaskTitles = tasks.map { it.title.trim().lowercase(Locale.US) }.toSet()
        tomorrow?.tasks?.forEach { p ->
            if (p.title.trim().lowercase(Locale.US) !in existingTaskTitles) {
                val weight = when (p.priority) {
                    PlanPriority.HIGH -> 30
                    PlanPriority.MEDIUM -> 20
                    PlanPriority.LOW -> 10
                }
                items += UnifiedPlanItem(
                    id = "plan:${p.id}",
                    kind = PlannerItemKind.TOMORROW_PLAN,
                    title = p.title,
                    subtitle = listOf(p.subject, p.suggestedSlot, p.firstSmallStep)
                        .filter { it.isNotBlank() }.joinToString(" · ")
                        .ifBlank { "${p.priority.label} priority" },
                    priorityWeight = weight,
                    estimatedMinutes = 30,
                    completed = p.completed,
                    sourceId = p.id
                )
            }
        }

        missions.filter { it.status.isActive() }.forEach { m ->
            items += UnifiedPlanItem(
                id = "mission:${m.id}",
                kind = PlannerItemKind.MISSION,
                title = m.title,
                subtitle = "${m.status.label} · ${m.completedStepCount()}/${m.steps.size} steps",
                priorityWeight = 25,
                estimatedMinutes = 20,
                completed = false,
                sourceId = m.id
            )
        }

        dueDecisions.forEach { d ->
            items += UnifiedPlanItem(
                id = "decision:${d.id}",
                kind = PlannerItemKind.DECISION_REVIEW,
                title = "Review: ${d.title}",
                subtitle = "Confidence ${d.confidencePercent}% · Due for outcome check",
                priorityWeight = 22,
                estimatedMinutes = 10,
                completed = false,
                sourceId = d.id
            )
        }

        val sorted = items.sortedWith(
            compareBy<UnifiedPlanItem> { it.completed }
                .thenByDescending { it.priorityWeight }
        )

        val blocks = buildSuggestedTimeBlocks(sorted, startHour, startMinute)
        val wakeLabel = tomorrow?.let {
            String.format(Locale.US, "%02d:%02d", it.wakeAlarmHour, it.wakeAlarmMinute)
        } ?: "06:30"

        return UnifiedDayPlan(
            dateKey = dateKey,
            goal = tomorrow?.dailyGoal.orEmpty().ifBlank { "Protect deep focus and finish top priority first." },
            nextSmallAction = tomorrow?.nextSmallAction()
                ?: sorted.firstOrNull { !it.completed }?.let { "Start 5 minutes on: ${it.title}" }
                ?: "Add one small task to get started.",
            wakeTimeLabel = wakeLabel,
            calendarSummary = calendarSummary,
            items = sorted,
            scheduleBlocks = blocks,
            totalPlannedMinutes = sorted.filterNot { it.completed }.sumOf { it.estimatedMinutes },
            completedCount = sorted.count { it.completed },
            openDecisionReviews = dueDecisions.size,
            activeMissions = missions.count { it.status.isActive() }
        )
    }

    fun buildSuggestedTimeBlocks(
        items: List<UnifiedPlanItem>,
        startHour: Int = 8,
        startMinute: Int = 0
    ): List<DailyScheduleBlock> {
        var cursorMinutes = (startHour.coerceIn(0, 23) * 60) + startMinute.coerceIn(0, 59)
        val blocks = mutableListOf<DailyScheduleBlock>()
        items.filterNot { it.completed }.take(MAX_BLOCKS).forEach { item ->
            val dur = item.estimatedMinutes.coerceIn(10, 120)
            val endMinutes = cursorMinutes + dur
            if (endMinutes > 24 * 60) return@forEach
            blocks += DailyScheduleBlock(
                startLabel = formatMinuteOfDay(cursorMinutes),
                endLabel = formatMinuteOfDay(endMinutes),
                title = item.title,
                kind = item.kind,
                minutes = dur
            )
            cursorMinutes = endMinutes + BREAK_BETWEEN_BLOCKS_MIN
        }
        return blocks
    }

    /** Promotes uncompleted TomorrowPlan items into real TaskRepository tasks without duplicates. */
    fun promoteTomorrowPlanToTasks(context: Context): Int {
        val appCtx = context.applicationContext
        val tomorrow = runCatching { TomorrowPlanStore.load(appCtx) }.getOrNull() ?: return 0
        val repo = TaskRepository.getInstance(appCtx)
        val existingTitles = repo.tasks.value.map { it.title.trim().lowercase(Locale.US) }.toMutableSet()
        var created = 0
        tomorrow.tasks.filterNot { it.completed }.forEach { p ->
            val key = p.title.trim().lowercase(Locale.US)
            if (key.isEmpty() || key in existingTitles) return@forEach
            val prio = when (p.priority) {
                PlanPriority.HIGH -> TaskPriority.HIGH
                PlanPriority.MEDIUM -> TaskPriority.MEDIUM
                PlanPriority.LOW -> TaskPriority.LOW
            }
            repo.addTask(
                title = p.title,
                notes = listOf(p.subject, p.firstSmallStep).filter { it.isNotBlank() }.joinToString(" · "),
                priority = prio,
                estimatedMinutes = 30
            )
            existingTitles.add(key)
            created++
        }
        return created
    }

    private fun formatMinuteOfDay(totalMinutes: Int): String {
        val clamped = totalMinutes.coerceIn(0, 23 * 60 + 59)
        val h = clamped / 60
        val m = clamped % 60
        return String.format(Locale.US, "%02d:%02d", h, m)
    }
}
