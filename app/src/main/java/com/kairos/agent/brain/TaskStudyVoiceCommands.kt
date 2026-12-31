package com.kairos.agent.brain

import android.content.Context
import com.kairos.agent.skills.LockdownPolicyEngine
import com.kairos.agent.skills.StudySessionManager
import com.kairos.agent.skills.UnifiedActionDispatcher
import com.kairos.agent.tasks.TaskPriority
import com.kairos.agent.tasks.TaskRepository

/**
 * Deterministic voice & text command bridge for Daily Tasks, Study Timer, Study Coach,
 * App Blocker temporary unlock/override, and verified MediaStore screenshots.
 * All actions operate on the exact same single source of truth as UI & Gestures.
 */
object TaskStudyVoiceCommands {

    fun tryRoute(context: Context, rawText: String, lower: String, lang: String): FastPathResult? {
        val repo = TaskRepository.getInstance(context)

        // --- Task Creation ---
        val addPrefix = listOf("add task ", "new task ", "create task ", "todo ").firstOrNull { lower.startsWith(it) }
        if (addPrefix != null) {
            val rest = rawText.substring(addPrefix.length).trim()
            if (rest.isNotEmpty()) {
                val priority = when {
                    rest.contains("urgent", ignoreCase = true) -> TaskPriority.URGENT
                    rest.contains("high priority", ignoreCase = true) -> TaskPriority.HIGH
                    rest.contains("low priority", ignoreCase = true) -> TaskPriority.LOW
                    else -> TaskPriority.MEDIUM
                }
                val cleanTitle = rest
                    .replace(Regex("\\b(urgent|high priority|low priority|medium priority)\\b", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                    .ifBlank { rest }
                val created = repo.addTask(title = cleanTitle, priority = priority)
                val msg = "Added task: \"${created.title}\" [${created.priority.label}]."
                return FastPathResult("tasks.add", msg, msg, lang, route = "local", forceLocalTts = true)
            }
        }

        // --- Task Completion / Navigation / Summary ---
        if (lower in setOf("complete task", "finish task", "done task", "mark task done", "task complete")) {
            val msg = UnifiedActionDispatcher.completeCurrentTask(context, "Voice")
            val spoken = msg.substringAfter("-> ").trim()
            return FastPathResult("tasks.complete", spoken, spoken, lang, route = "local", forceLocalTts = true)
        }
        if (lower in setOf("next task", "skip task")) {
            val msg = UnifiedActionDispatcher.navigateTask(context, next = true, source = "Voice").substringAfter("-> ").trim()
            return FastPathResult("tasks.next", msg, msg, lang, route = "local", forceLocalTts = true)
        }
        if (lower in setOf("previous task", "prev task", "last task")) {
            val msg = UnifiedActionDispatcher.navigateTask(context, next = false, source = "Voice").substringAfter("-> ").trim()
            return FastPathResult("tasks.prev", msg, msg, lang, route = "local", forceLocalTts = true)
        }
        if (lower in setOf("show task", "current task", "what's my task", "whats my task", "active task")) {
            val msg = UnifiedActionDispatcher.showCurrentTask(context, "Voice").substringAfter("-> ").trim()
            return FastPathResult("tasks.show", msg, msg, lang, route = "local", forceLocalTts = true)
        }
        if (lower in setOf("task summary", "daily summary", "today summary")) {
            val msg = repo.getDailySummary().toSpokenLine()
            return FastPathResult("tasks.summary_daily", msg, msg, lang, route = "local", forceLocalTts = true)
        }
        if (lower in setOf("weekly summary", "week summary")) {
            val msg = repo.getWeeklySummary().toSpokenLine()
            return FastPathResult("tasks.summary_weekly", msg, msg, lang, route = "local", forceLocalTts = true)
        }
        if (lower in setOf("reschedule unfinished", "move unfinished tasks", "carry over tasks")) {
            val count = repo.rescheduleUnfinishedToToday()
            val msg = if (count > 0) "Moved $count unfinished task(s) to today." else "No overdue tasks to reschedule."
            return FastPathResult("tasks.reschedule", msg, msg, lang, route = "local", forceLocalTts = true)
        }
        if (lower in setOf("break down task", "breakdown task", "split task")) {
            val cur = repo.currentTask()
            val msg = if (cur != null) {
                val steps = StudySessionManager.breakdownTask(context, cur.id)
                "Split \"${cur.title}\" into ${steps.size} steps: ${steps.joinToString("; ")}"
            } else {
                "No active task to break down."
            }
            return FastPathResult("tasks.breakdown", msg, msg, lang, route = "local", forceLocalTts = true)
        }

        // --- Study Timer & Intelligent Coach ---
        if (lower.startsWith("start study") || lower.startsWith("start focus")) {
            val mins = Regex("(\\d{1,3})").find(lower)?.groupValues?.get(1)?.toIntOrNull()
                ?: StudySessionManager.DEFAULT_FOCUS_MINUTES
            val msg = UnifiedActionDispatcher.startFocusSession(context, "Voice", minutes = mins.coerceIn(1, 180))
                .substringAfter("-> ").trim()
            return FastPathResult("study.start_focus", msg, msg, lang, route = "local", forceLocalTts = true)
        }
        if (lower.startsWith("start break") || lower.startsWith("take a break")) {
            val mins = Regex("(\\d{1,2})").find(lower)?.groupValues?.get(1)?.toIntOrNull()
                ?: StudySessionManager.DEFAULT_BREAK_MINUTES
            val msg = UnifiedActionDispatcher.startBreakSession(context, "Voice", minutes = mins.coerceIn(1, 60))
                .substringAfter("-> ").trim()
            return FastPathResult("study.start_break", msg, msg, lang, route = "local", forceLocalTts = true)
        }
        if (lower in setOf("pause timer", "pause study", "resume timer", "resume study", "toggle timer")) {
            val msg = UnifiedActionDispatcher.toggleStudyTimer(context, "Voice").substringAfter("-> ").trim()
            return FastPathResult("study.toggle_timer", msg, msg, lang, route = "local", forceLocalTts = true)
        }
        if (lower in setOf("end study", "stop study", "stop focus", "end session")) {
            val st = StudySessionManager.endSession(context, completed = false)
            return FastPathResult("study.end", st.lastCoachMessage, st.lastCoachMessage, lang, route = "local", forceLocalTts = true)
        }
        if (lower in setOf("i'm stuck", "im stuck", "i am stuck", "stuck", "give me a hint", "next hint", "study hint")) {
            val msg = StudySessionManager.nextStuckHint(context)
            return FastPathResult("study.hint", msg, msg, lang, route = "local", forceLocalTts = true)
        }

        // --- App Blocker Controls ---
        if (lower.startsWith("temporary unlock") || lower.startsWith("temp unlock")) {
            val mins = Regex("(\\d{1,2})").find(lower)?.groupValues?.get(1)?.toIntOrNull() ?: 5
            LockdownPolicyEngine.grantTemporaryUnlock(context, mins)
            val msg = "Temporary unlock active for $mins minute(s). Blocking will automatically resume."
            return FastPathResult("blocker.temp_unlock", msg, msg, lang, route = "local", forceLocalTts = true)
        }
        if (lower.startsWith("emergency override")) {
            val reason = rawText.replaceFirst(Regex("^emergency override[:\\s]*", RegexOption.IGNORE_CASE), "").trim()
            val (ok, msg) = LockdownPolicyEngine.emergencyOverride(context, reason.ifBlank { "" })
            return FastPathResult(
                if (ok) "blocker.override_ok" else "blocker.override_denied",
                msg,
                msg,
                lang,
                route = "local",
                forceLocalTts = true
            )
        }
        if (lower in setOf("blocker status", "lockdown status", "study status")) {
            val blocker = LockdownPolicyEngine.getBlockedAttemptSummary(context)
            val timer = StudySessionManager.state.value
            val msg = "$blocker | Timer: ${timer.mode.name} ${timer.formattedRemaining()}"
            return FastPathResult("blocker.status", msg, msg, lang, route = "local", forceLocalTts = true)
        }

        // --- Verified MediaStore Screenshot ---
        if (lower in setOf("save screenshot", "take screenshot", "capture screen")) {
            val msg = UnifiedActionDispatcher.takeAndSaveScreenshot(context, "Voice").substringAfter("-> ").trim()
            return FastPathResult("device.screenshot_saved", msg, msg, lang, route = "local", forceLocalTts = true)
        }

        return null
    }
}
