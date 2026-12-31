package com.kairos.agent.skills

import android.content.Context
import com.kairos.agent.core.DebugLog
import com.kairos.agent.tasks.DailyTask
import com.kairos.agent.tasks.StudySessionRecord
import com.kairos.agent.tasks.TaskRepository
import com.kairos.agent.ui.LiveAssistantOverlayService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class StudyMode {
    IDLE,
    FOCUS,
    BREAK
}

data class StudyTimerState(
    val mode: StudyMode = StudyMode.IDLE,
    val isPaused: Boolean = false,
    val remainingSeconds: Int = 25 * 60,
    val plannedSeconds: Int = 25 * 60,
    val activeTaskId: String? = null,
    val activeTaskTitle: String = "",
    val startedAtMs: Long = 0L,
    val appSwitchCount: Int = 0,
    val distractionCount: Int = 0,
    val lastCoachMessage: String = "",
    val stuckHintStage: Int = 0,
    val activeHintText: String = "",
    val sessionOwnsLock: Boolean = false
) {
    val isRunning: Boolean get() = mode != StudyMode.IDLE && !isPaused

    fun formattedRemaining(): String {
        val m = (remainingSeconds / 60).coerceAtLeast(0)
        val s = (remainingSeconds % 60).coerceAtLeast(0)
        return "%02d:%02d".format(m, s)
    }
}

/**
 * Single source of truth for the Study/Break timer, intelligent Study Instructor coaching,
 * excessive app-switching & inactivity detection, task breakdown, and step-by-step "I'm stuck" hints.
 * Shared across UI, Voice commands, Hand Gestures, Eye Gestures, and ProtocolExecutor.
 */
object StudySessionManager {
    const val DEFAULT_FOCUS_MINUTES = 25
    const val DEFAULT_BREAK_MINUTES = 5
    private const val APP_SWITCH_ALERT_THRESHOLD = 4
    private const val APP_SWITCH_WINDOW_MS = 2 * 60_000L
    private const val INACTIVITY_NUDGE_MS = 12 * 60_000L
    private const val COACH_COOLDOWN_MS = 3 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var tickJob: Job? = null

    private val _state = MutableStateFlow(StudyTimerState())
    val state: StateFlow<StudyTimerState> = _state.asStateFlow()

    @Volatile private var lastActivityAtMs: Long = System.currentTimeMillis()
    @Volatile private var lastForegroundPkg: String = ""
    @Volatile private var lastCoachNudgeAtMs: Long = 0L
    @Volatile private var lastCoachTemplateIdx: Int = -1
    @Volatile private var lastAppContext: Context? = null

    private const val PREFS_NAME = "kairos_study_timer_state"
    private const val KEY_MODE = "mode"
    private const val KEY_IS_PAUSED = "is_paused"
    private const val KEY_PLANNED_SEC = "planned_sec"
    private const val KEY_REMAINING_SEC = "remaining_sec"
    private const val KEY_STARTED_MS = "started_ms"
    private const val KEY_UPDATED_MS = "updated_ms"
    private const val KEY_TASK_ID = "task_id"
    private const val KEY_TASK_TITLE = "task_title"
    private const val KEY_OWNS_LOCK = "owns_lock"
    private const val KEY_SWITCHES = "switches"
    private const val KEY_DISTRACTIONS = "distractions"

    private val appSwitchCoachLines = listOf(
        "You switched apps %d times in 2 minutes. Pick one tab for \"%s\" and lock in for 5 minutes.",
        "Quick reset: %d app switches detected. Close the extra app and write just the next line for \"%s\".",
        "Momentum check — bouncing between apps breaks recall. Stay inside your study app for 10 quiet minutes."
    )

    private val inactivityCoachLines = listOf(
        "Quiet stretch detected. Stuck on \"%s\"? Show thumbs down or say \"I'm stuck\" for a step-by-step hint.",
        "Still with \"%s\"? Try explaining the current line out loud in one sentence, or take a 2-minute stretch.",
        "Looks paused mentally on \"%s\". Break it down to a 5-minute micro-step and finish just that piece."
    )

    /** Restores an in-progress study/break timer accurately after process kill or screen recreation. */
    fun restoreIfNeeded(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val appCtx = context.applicationContext
        lastAppContext = appCtx
        if (_state.value.mode != StudyMode.IDLE) return
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawMode = prefs.getString(KEY_MODE, StudyMode.IDLE.name).orEmpty()
        val mode = runCatching { StudyMode.valueOf(rawMode) }.getOrDefault(StudyMode.IDLE)
        if (mode == StudyMode.IDLE) return
        val isPaused = prefs.getBoolean(KEY_IS_PAUSED, false)
        val planned = prefs.getInt(KEY_PLANNED_SEC, DEFAULT_FOCUS_MINUTES * 60).coerceAtLeast(60)
        val savedRem = prefs.getInt(KEY_REMAINING_SEC, planned).coerceAtLeast(0)
        val startedMs = prefs.getLong(KEY_STARTED_MS, 0L)
        val updatedMs = prefs.getLong(KEY_UPDATED_MS, nowMs)
        val elapsedSec = if (isPaused) 0 else ((nowMs - updatedMs).coerceAtLeast(0L) / 1000L).toInt()
        val actualRem = (savedRem - elapsedSec).coerceAtLeast(0)
        val restored = StudyTimerState(
            mode = mode,
            isPaused = isPaused,
            remainingSeconds = actualRem,
            plannedSeconds = planned,
            activeTaskId = prefs.getString(KEY_TASK_ID, null)?.takeIf { it.isNotBlank() },
            activeTaskTitle = prefs.getString(KEY_TASK_TITLE, "").orEmpty(),
            startedAtMs = startedMs,
            appSwitchCount = prefs.getInt(KEY_SWITCHES, 0),
            distractionCount = prefs.getInt(KEY_DISTRACTIONS, 0),
            lastCoachMessage = if (isPaused) "Timer restored (paused)." else "Timer resumed from background.",
            sessionOwnsLock = prefs.getBoolean(KEY_OWNS_LOCK, false)
        )
        _state.value = restored
        if (actualRem == 0) {
            endSession(appCtx, completed = true, nowMs = nowMs)
        } else if (!isPaused) {
            startTicker()
        }
    }

    private fun persistTimerState(context: Context, st: StudyTimerState, nowMs: Long = System.currentTimeMillis()) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_MODE, st.mode.name)
            .putBoolean(KEY_IS_PAUSED, st.isPaused)
            .putInt(KEY_PLANNED_SEC, st.plannedSeconds)
            .putInt(KEY_REMAINING_SEC, st.remainingSeconds)
            .putLong(KEY_STARTED_MS, st.startedAtMs)
            .putLong(KEY_UPDATED_MS, nowMs)
            .putString(KEY_TASK_ID, st.activeTaskId.orEmpty())
            .putString(KEY_TASK_TITLE, st.activeTaskTitle)
            .putBoolean(KEY_OWNS_LOCK, st.sessionOwnsLock)
            .putInt(KEY_SWITCHES, st.appSwitchCount)
            .putInt(KEY_DISTRACTIONS, st.distractionCount)
            .apply()
    }

    fun startFocus(
        context: Context,
        minutes: Int = DEFAULT_FOCUS_MINUTES,
        task: DailyTask? = null,
        activateBlocker: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): StudyTimerState {
        lastAppContext = context.applicationContext
        val repo = TaskRepository.getInstance(context)
        val chosenTask = task ?: repo.currentTask()
        val secs = minutes.coerceIn(1, 180) * 60
        lastActivityAtMs = nowMs

        if (activateBlocker && !LockdownPolicyEngine.isLockdownActive(context)) {
            LockdownPolicyEngine.setLockdownActive(context, true, nowMs = nowMs)
        }

        val next = StudyTimerState(
            mode = StudyMode.FOCUS,
            isPaused = false,
            remainingSeconds = secs,
            plannedSeconds = secs,
            activeTaskId = chosenTask?.id,
            activeTaskTitle = chosenTask?.title.orEmpty(),
            startedAtMs = nowMs,
            appSwitchCount = 0,
            distractionCount = 0,
            lastCoachMessage = if (chosenTask != null) {
                "Focus started (${minutes}m) on \"${chosenTask.title}\"."
            } else {
                "Focus started (${minutes}m). Distraction guard active."
            },
            stuckHintStage = 0,
            activeHintText = "",
            sessionOwnsLock = activateBlocker
        )
        _state.value = next
        persistTimerState(context, next, nowMs)
        startTicker()
        LiveAssistantOverlayService.postExternalStatus("Focus ${next.formattedRemaining()} — ${chosenTask?.title ?: "Active"}")
        DebugLog.info("StudySession", next.lastCoachMessage)
        return next
    }

    fun startBreak(
        context: Context,
        minutes: Int = DEFAULT_BREAK_MINUTES,
        nowMs: Long = System.currentTimeMillis()
    ): StudyTimerState {
        lastAppContext = context.applicationContext
        val cur = _state.value
        if (cur.mode == StudyMode.FOCUS && cur.startedAtMs > 0L) {
            persistCurrentSession(context, completed = cur.remainingSeconds <= 0, nowMs = nowMs)
        }
        // Automatically pause session-owned blocking during break
        if (cur.sessionOwnsLock) {
            LockdownPolicyEngine.setLockdownActive(context, false, nowMs = nowMs)
        }
        val secs = minutes.coerceIn(1, 60) * 60
        lastActivityAtMs = nowMs
        val next = StudyTimerState(
            mode = StudyMode.BREAK,
            isPaused = false,
            remainingSeconds = secs,
            plannedSeconds = secs,
            activeTaskId = cur.activeTaskId,
            activeTaskTitle = cur.activeTaskTitle,
            startedAtMs = nowMs,
            lastCoachMessage = "Break started (${minutes}m). Rest your eyes away from the screen.",
            sessionOwnsLock = false
        )
        _state.value = next
        persistTimerState(context, next, nowMs)
        startTicker()
        LiveAssistantOverlayService.postExternalStatus("Break ${next.formattedRemaining()}")
        DebugLog.info("StudySession", next.lastCoachMessage)
        return next
    }

    fun togglePauseResume(context: Context): StudyTimerState {
        lastAppContext = context.applicationContext
        val cur = _state.value
        if (cur.mode == StudyMode.IDLE) {
            return startFocus(context)
        }
        val nowPaused = !cur.isPaused
        val nowMs = System.currentTimeMillis()
        lastActivityAtMs = nowMs
        val msg = if (nowPaused) "${cur.mode.name.lowercase().replaceFirstChar { it.uppercase() }} timer paused at ${cur.formattedRemaining()}."
        else "${cur.mode.name.lowercase().replaceFirstChar { it.uppercase() }} timer resumed (${cur.formattedRemaining()} left)."
        val updated = cur.copy(isPaused = nowPaused, lastCoachMessage = msg)
        _state.value = updated
        persistTimerState(context, updated, nowMs)
        if (!nowPaused) startTicker() else tickJob?.cancel()
        LiveAssistantOverlayService.postExternalStatus(msg)
        DebugLog.info("StudySession", msg)
        return updated
    }

    fun endSession(context: Context, completed: Boolean = false, nowMs: Long = System.currentTimeMillis()): StudyTimerState {
        lastAppContext = context.applicationContext
        tickJob?.cancel()
        val cur = _state.value
        if (cur.mode != StudyMode.IDLE && cur.startedAtMs > 0L) {
            persistCurrentSession(context, completed = completed, nowMs = nowMs)
        }
        if (cur.sessionOwnsLock) {
            LockdownPolicyEngine.setLockdownActive(context, false, nowMs = nowMs)
        }
        val msg = if (completed) "Session complete. Nice work — blocking released." else "Study session ended."
        val next = StudyTimerState(mode = StudyMode.IDLE, lastCoachMessage = msg)
        _state.value = next
        persistTimerState(context, next, nowMs)
        LiveAssistantOverlayService.postExternalStatus(msg)
        DebugLog.info("StudySession", msg)
        return next
    }

    fun markUserActivity(nowMs: Long = System.currentTimeMillis()) {
        lastActivityAtMs = nowMs
    }

    /**
     * Records a foreground app switch from AccessibilityService.
     * Detects excessive switching during active FOCUS sessions and issues non-repetitive coaching.
     */
    fun onForegroundAppChanged(
        context: Context,
        newPackage: String,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        val pkg = newPackage.trim()
        if (pkg.isEmpty() || pkg == lastForegroundPkg) return null
        val prev = lastForegroundPkg
        lastForegroundPkg = pkg
        lastActivityAtMs = nowMs

        val cur = _state.value
        val inFocus = cur.mode == StudyMode.FOCUS && !cur.isPaused
        val cfg = LockdownPolicyEngine.loadConfig(context)
        val allowlisted = LockdownPolicyEngine.isUnconditionallyAllowed(pkg, cfg.blockerPackage)

        if (prev.isNotEmpty() && !allowlisted) {
            runCatching {
                TaskRepository.getInstance(context).recordAppSwitch(prev, pkg, inStudy = inFocus, nowMs = nowMs)
            }
        }
        if (!inFocus || allowlisted) return null

        val repo = TaskRepository.getInstance(context)
        val recentSwitches = repo.countRecentAppSwitches(APP_SWITCH_WINDOW_MS, nowMs)
        val updated = cur.copy(appSwitchCount = cur.appSwitchCount + 1)
        _state.value = updated

        if (recentSwitches >= APP_SWITCH_ALERT_THRESHOLD && (nowMs - lastCoachNudgeAtMs) >= COACH_COOLDOWN_MS) {
            lastCoachNudgeAtMs = nowMs
            val line = pickNextTemplate(appSwitchCoachLines)
                .format(recentSwitches, cur.activeTaskTitle.ifBlank { "your task" })
            _state.value = _state.value.copy(
                distractionCount = _state.value.distractionCount + 1,
                lastCoachMessage = line
            )
            LiveAssistantOverlayService.postExternalStatus(line)
            return line
        }
        return null
    }

    fun checkInactivity(context: Context, nowMs: Long = System.currentTimeMillis()): String? {
        val cur = _state.value
        if (cur.mode != StudyMode.FOCUS || cur.isPaused) return null
        if ((nowMs - lastActivityAtMs) < INACTIVITY_NUDGE_MS) return null
        if ((nowMs - lastCoachNudgeAtMs) < COACH_COOLDOWN_MS) return null
        lastCoachNudgeAtMs = nowMs
        val line = pickNextTemplate(inactivityCoachLines)
            .format(cur.activeTaskTitle.ifBlank { "your study task" })
        _state.value = cur.copy(lastCoachMessage = line)
        LiveAssistantOverlayService.postExternalStatus(line)
        return line
    }

    /**
     * Step-by-step "I'm stuck" hint engine: gives progressively deeper hints BEFORE full solutions.
     * Stage 1 -> Restate goal / identify constraint
     * Stage 2 -> First concrete micro-action
     * Stage 3 -> Worked template / structure
     * Stage 4 -> Full guided solution walkthrough
     */
    fun nextStuckHint(context: Context, topicOverride: String? = null): String {
        val repo = TaskRepository.getInstance(context)
        val task = repo.currentTask()
        val topic = topicOverride?.trim().takeUnless { it.isNullOrBlank() }
            ?: task?.title?.ifBlank { null }
            ?: _state.value.activeTaskTitle.ifBlank { "this problem" }
        val nextStage = (_state.value.stuckHintStage % 4) + 1
        val hint = when (nextStage) {
            1 -> "Hint 1/4 (Clarify): For \"$topic\", write down only what is given and what exact output you need. Ignore everything else for 60 seconds."
            2 -> "Hint 2/4 (First step): Start with the smallest piece of \"$topic\" you already know how to do — even a rough outline, formula name, or blank skeleton."
            3 -> "Hint 3/4 (Pattern): Check if \"$topic\" matches an example you solved earlier. List 2 differences and adjust the template step by step."
            else -> "Step 4/4 (Walkthrough): Let's finish \"$topic\" completely: (1) break into 3 concrete subtasks, (2) complete step 1 in 5 min, (3) verify your output, (4) ask Kairos to explain any specific error line."
        }
        _state.value = _state.value.copy(
            stuckHintStage = nextStage,
            activeHintText = hint,
            lastCoachMessage = hint
        )
        LiveAssistantOverlayService.postExternalStatus(hint)
        return hint
    }

    /** Breaks a large task into actionable subtasks and stores them on the task. */
    fun breakdownTask(context: Context, taskId: String): List<String> {
        val repo = TaskRepository.getInstance(context)
        val task = repo.tasks.value.firstOrNull { it.id == taskId } ?: return emptyList()
        val titleLower = task.title.lowercase()
        val steps = when {
            titleLower.contains("essay") || titleLower.contains("report") || titleLower.contains("write") -> listOf(
                "Outline 3 main points for \"${task.title.take(36)}\"",
                "Draft rough first paragraph (no editing)",
                "Write body points with 1 example each",
                "Proofread and finalize conclusion"
            )
            titleLower.contains("math") || titleLower.contains("physics") || titleLower.contains("solve") || titleLower.contains("chapter") -> listOf(
                "Read concepts & list key formulas",
                "Walk through 1 solved example",
                "Solve 3 practice questions without notes",
                "Review mistakes & summarize rules"
            )
            titleLower.contains("code") || titleLower.contains("build") || titleLower.contains("fix") || titleLower.contains("app") -> listOf(
                "Reproduce / specify exact expected behavior",
                "Sketch minimal change or function contract",
                "Implement & verify core path",
                "Test edge cases and clean up"
            )
            else -> listOf(
                "Define \"done\" for \"${task.title.take(36)}\"",
                "Gather notes / materials needed",
                "Complete the first 10-minute milestone",
                "Review output and check off task"
            )
        }
        steps.forEach { repo.addSubtask(taskId, it) }
        return steps
    }

    /** Advances tick deterministically (also callable directly from unit tests). */
    internal fun tickOneSecond(context: Context? = lastAppContext, nowMs: Long = System.currentTimeMillis()) {
        val cur = _state.value
        if (cur.mode == StudyMode.IDLE || cur.isPaused) return
        val nextSec = (cur.remainingSeconds - 1).coerceAtLeast(0)
        if (nextSec == 0) {
            if (context != null) {
                endSession(context, completed = true, nowMs = nowMs)
                val msg = if (cur.mode == StudyMode.FOCUS) {
                    "Focus block done! Take a 5-minute break."
                } else {
                    "Break complete! Ready for your next focus session."
                }
                StudyCoachMonitor.speakText(context, msg)
            } else {
                _state.value = StudyTimerState(mode = StudyMode.IDLE)
                tickJob?.cancel()
            }
        } else {
            _state.value = cur.copy(remainingSeconds = nextSec)
            if (context != null && nextSec % 15 == 0) {
                StudyWellnessEngine.checkPresenceAndEyeCare(context, nowMs)
            }
            if (context != null && nextSec % 30 == 0) {
                persistTimerState(context, _state.value, nowMs)
            }
            if (context != null && nextSec % 60 == 0) {
                checkInactivity(context, nowMs)
            }
        }
    }

    private fun startTicker() {
        tickJob?.cancel()
        tickJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                tickOneSecond()
            }
        }
    }

    private fun persistCurrentSession(context: Context, completed: Boolean, nowMs: Long) {
        val cur = _state.value
        val elapsedMin = (((cur.plannedSeconds - cur.remainingSeconds).coerceAtLeast(0)) / 60)
        if (elapsedMin <= 0 && !completed) return
        val finalMin = elapsedMin.coerceAtLeast(1)
        runCatching {
            val repo = TaskRepository.getInstance(context)
            repo.recordStudySession(
                StudySessionRecord(
                    mode = cur.mode.name,
                    taskId = cur.activeTaskId,
                    taskTitle = cur.activeTaskTitle,
                    startedAtMs = cur.startedAtMs,
                    endedAtMs = nowMs,
                    durationMinutes = finalMin,
                    completed = completed,
                    appSwitchCount = cur.appSwitchCount,
                    distractionCount = cur.distractionCount
                )
            )
            if (cur.mode == StudyMode.FOCUS) {
                val xp = finalMin + if (completed) 15 else 0
                val todayMin = repo.getDailySummary(nowMs).focusMinutes
                val goalMin = DistractionMonitor.loadConfig(context).dailyStudyGoalMinutes
                StudyWellnessEngine.awardStudyXp(context, xp, todayMin, goalMin, nowMs)
            }
        }
    }

    private fun pickNextTemplate(lines: List<String>): String {
        if (lines.isEmpty()) return ""
        lastCoachTemplateIdx = (lastCoachTemplateIdx + 1) % lines.size
        return lines[lastCoachTemplateIdx]
    }
}
