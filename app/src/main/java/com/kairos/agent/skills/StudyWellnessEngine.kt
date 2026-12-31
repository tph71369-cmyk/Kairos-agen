package com.kairos.agent.skills

import android.content.Context
import com.kairos.agent.core.DebugLog
import com.kairos.agent.tasks.TaskDbHelper
import com.kairos.agent.tasks.TaskRepository
import com.kairos.agent.ui.LiveAssistantOverlayService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Calendar
import java.util.concurrent.TimeUnit

data class WellnessConfig(
    val smartAutoPauseEnabled: Boolean = true,
    val presenceTimeoutSec: Int = 75,
    val eyeCare2020Enabled: Boolean = true,
    val postureDistanceNudgeEnabled: Boolean = true
)

data class WellnessStats(
    val totalXp: Int = 0,
    val currentStreakDays: Int = 0,
    val bestStreakDays: Int = 0,
    val lastGoalDayKey: String = "",
    val autoPausedByPresence: Boolean = false,
    val eyeCareNudgeCount: Int = 0,
    val postureNudgeCount: Int = 0,
    val lastWellnessNote: String = ""
) {
    val level: Int get() = (totalXp / 100) + 1
    val xpIntoLevel: Int get() = totalXp % 100
}

/**
 * Combines Smart Presence Auto-Pause, Streaks/XP Gamification, Daily Scorecard,
 * 20-20-20 Eye-Strain Timer, and Tablet Viewing Distance / Posture Coach.
 */
object StudyWellnessEngine {
    private const val PREFS_NAME = "kairos_study_wellness"
    private const val KEY_AUTO_PAUSE = "smart_auto_pause_enabled"
    private const val KEY_PRESENCE_TIMEOUT = "presence_timeout_sec"
    private const val KEY_EYE_CARE = "eye_care_2020_enabled"
    private const val KEY_POSTURE = "posture_nudge_enabled"

    private const val KEY_TOTAL_XP = "total_xp"
    private const val KEY_STREAK = "streak_days"
    private const val KEY_BEST_STREAK = "best_streak_days"
    private const val KEY_LAST_GOAL_DAY = "last_goal_day_key"
    private const val KEY_EYE_CARE_COUNT = "eye_care_nudge_count"
    private const val KEY_POSTURE_COUNT = "posture_nudge_count"

    private const val EYE_CARE_INTERVAL_MS = 20 * 60_000L
    private const val POSTURE_COOLDOWN_MS = 4 * 60_000L
    private const val CLOSE_FACE_WIDTH_RATIO = 0.56f

    private val _config = MutableStateFlow(WellnessConfig())
    val config: StateFlow<WellnessConfig> = _config.asStateFlow()

    private val _stats = MutableStateFlow(WellnessStats())
    val stats: StateFlow<WellnessStats> = _stats.asStateFlow()

    @Volatile private var loadedKey: String = ""
    @Volatile private var lastFaceSeenMs: Long = 0L
    @Volatile private var lastEyeCareAtMs: Long = 0L
    @Volatile private var lastPostureNudgeAtMs: Long = 0L
    @Volatile private var autoPausedByUs: Boolean = false

    fun load(context: Context): WellnessStats {
        val appCtx = context.applicationContext
        val key = "${appCtx.packageName}:${System.identityHashCode(appCtx)}"
        if (loadedKey == key) return _stats.value
        val p = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _config.value = WellnessConfig(
            smartAutoPauseEnabled = p.getBoolean(KEY_AUTO_PAUSE, true),
            presenceTimeoutSec = p.getInt(KEY_PRESENCE_TIMEOUT, 75).coerceIn(30, 300),
            eyeCare2020Enabled = p.getBoolean(KEY_EYE_CARE, true),
            postureDistanceNudgeEnabled = p.getBoolean(KEY_POSTURE, true)
        )
        _stats.value = WellnessStats(
            totalXp = p.getInt(KEY_TOTAL_XP, 0),
            currentStreakDays = p.getInt(KEY_STREAK, 0),
            bestStreakDays = p.getInt(KEY_BEST_STREAK, 0),
            lastGoalDayKey = p.getString(KEY_LAST_GOAL_DAY, "").orEmpty(),
            autoPausedByPresence = autoPausedByUs,
            eyeCareNudgeCount = p.getInt(KEY_EYE_CARE_COUNT, 0),
            postureNudgeCount = p.getInt(KEY_POSTURE_COUNT, 0)
        )
        loadedKey = key
        return _stats.value
    }

    fun saveConfig(context: Context, cfg: WellnessConfig) {
        load(context)
        val norm = cfg.copy(presenceTimeoutSec = cfg.presenceTimeoutSec.coerceIn(30, 300))
        _config.value = norm
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO_PAUSE, norm.smartAutoPauseEnabled)
            .putInt(KEY_PRESENCE_TIMEOUT, norm.presenceTimeoutSec)
            .putBoolean(KEY_EYE_CARE, norm.eyeCare2020Enabled)
            .putBoolean(KEY_POSTURE, norm.postureDistanceNudgeEnabled)
            .apply()
    }

    fun invalidateCache() {
        loadedKey = ""
        lastFaceSeenMs = 0L
        lastEyeCareAtMs = 0L
        lastPostureNudgeAtMs = 0L
        autoPausedByUs = false
    }

    /** Called by FrontGestureWatcher whenever a face is detected (with normalized face width 0..1). */
    fun onFaceDetected(context: Context, faceWidthRatio: Float, nowMs: Long = System.currentTimeMillis()): String? {
        load(context)
        lastFaceSeenMs = nowMs
        val timer = StudySessionManager.state.value

        // Auto-resume if previously auto-paused by presence timeout
        if (autoPausedByUs && timer.mode == StudyMode.FOCUS && timer.isPaused && _config.value.smartAutoPauseEnabled) {
            autoPausedByUs = false
            StudySessionManager.togglePauseResume(context)
            val msg = "Welcome back — focus timer resumed."
            _stats.value = _stats.value.copy(autoPausedByPresence = false, lastWellnessNote = msg)
            LiveAssistantOverlayService.postExternalStatus(msg)
            return msg
        }

        // Tablet viewing distance / posture coach
        if (_config.value.postureDistanceNudgeEnabled &&
            timer.mode == StudyMode.FOCUS && !timer.isPaused &&
            faceWidthRatio >= CLOSE_FACE_WIDTH_RATIO &&
            (nowMs - lastPostureNudgeAtMs) >= POSTURE_COOLDOWN_MS
        ) {
            lastPostureNudgeAtMs = nowMs
            val next = _stats.value.postureNudgeCount + 1
            _stats.value = _stats.value.copy(
                postureNudgeCount = next,
                lastWellnessNote = "Screen looks very close — lean back slightly to protect your eyes."
            )
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putInt(KEY_POSTURE_COUNT, next).apply()
            LiveAssistantOverlayService.postExternalStatus(_stats.value.lastWellnessNote)
            return _stats.value.lastWellnessNote
        }
        return null
    }

    /** Called periodically during active FOCUS when no face is seen (or from Study timer ticks). */
    fun checkPresenceAndEyeCare(context: Context, nowMs: Long = System.currentTimeMillis()): String? {
        load(context)
        val timer = StudySessionManager.state.value
        if (timer.mode != StudyMode.FOCUS || timer.isPaused) return null

        // 1. Smart Auto-Pause when no face seen for timeout window (only after camera saw a face at least once)
        val timeoutMs = _config.value.presenceTimeoutSec * 1_000L
        if (_config.value.smartAutoPauseEnabled && lastFaceSeenMs > 0L && (nowMs - lastFaceSeenMs) >= timeoutMs) {
            autoPausedByUs = true
            StudySessionManager.togglePauseResume(context)
            val msg = "No face detected for ${_config.value.presenceTimeoutSec}s — timer auto-paused."
            _stats.value = _stats.value.copy(autoPausedByPresence = true, lastWellnessNote = msg)
            LiveAssistantOverlayService.postExternalStatus(msg)
            DebugLog.info("Wellness", msg)
            return msg
        }

        // 2. 20-20-20 eye-strain reminder
        if (_config.value.eyeCare2020Enabled) {
            val anchor = if (lastEyeCareAtMs == 0L) timer.startedAtMs else lastEyeCareAtMs
            if (anchor > 0L && (nowMs - anchor) >= EYE_CARE_INTERVAL_MS) {
                lastEyeCareAtMs = nowMs
                val next = _stats.value.eyeCareNudgeCount + 1
                _stats.value = _stats.value.copy(
                    eyeCareNudgeCount = next,
                    lastWellnessNote = "20-20-20 eye break: look 20 feet away for 20 seconds."
                )
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putInt(KEY_EYE_CARE_COUNT, next).apply()
                LiveAssistantOverlayService.postExternalStatus(_stats.value.lastWellnessNote)
                StudyCoachMonitor.speakText(context, _stats.value.lastWellnessNote)
                return _stats.value.lastWellnessNote
            }
        }
        return null
    }

    /** Awards XP & updates streak if today's daily study goal is met. */
    fun awardStudyXp(
        context: Context,
        xpDelta: Int,
        todayFocusMinutes: Int,
        dailyGoalMinutes: Int,
        nowMs: Long = System.currentTimeMillis()
    ) {
        load(context)
        val cur = _stats.value
        val newXp = (cur.totalXp + xpDelta.coerceAtLeast(0)).coerceAtLeast(0)
        var streak = cur.currentStreakDays
        var best = cur.bestStreakDays
        var lastDay = cur.lastGoalDayKey
        val todayKey = TaskDbHelper.dayKeyFor(nowMs)

        if (todayFocusMinutes >= dailyGoalMinutes.coerceAtLeast(15) && lastDay != todayKey) {
            val yesterdayCal = Calendar.getInstance().apply {
                timeInMillis = nowMs
                add(Calendar.DAY_OF_YEAR, -1)
            }
            val yesterdayKey = TaskDbHelper.dayKeyFor(yesterdayCal.timeInMillis)
            streak = if (lastDay == yesterdayKey) streak + 1 else 1
            if (streak > best) best = streak
            lastDay = todayKey
        }

        val updated = cur.copy(
            totalXp = newXp,
            currentStreakDays = streak,
            bestStreakDays = best,
            lastGoalDayKey = lastDay
        )
        _stats.value = updated
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt(KEY_TOTAL_XP, newXp)
            .putInt(KEY_STREAK, streak)
            .putInt(KEY_BEST_STREAK, best)
            .putString(KEY_LAST_GOAL_DAY, lastDay)
            .apply()
    }

    /** Generates an honest End-of-Day Scorecard summarizing focus, tasks, distractions & streak. */
    fun buildEndOfDaySummary(context: Context, nowMs: Long = System.currentTimeMillis()): String {
        val w = load(context)
        val daily = TaskRepository.getInstance(context).getDailySummary(nowMs)
        val dist = DistractionMonitor.loadTodaySnapshot(context, nowMs)
        val topDistraction = dist.perAppStats.maxByOrNull { it.totalMs }
        val topText = if (topDistraction != null && topDistraction.totalMs > 0L) {
            val min = TimeUnit.MILLISECONDS.toMinutes(topDistraction.totalMs)
            "Top distraction: ${topDistraction.appLabel} (${min}m)."
        } else "No distracting app usage logged today."
        return "Daily Scorecard — ${daily.focusMinutes}m focused across ${daily.completedSessions} session(s), " +
            "${daily.completedTasks}/${daily.totalTasks} tasks done. " +
            "Streak: ${w.currentStreakDays} day(s) • Level ${w.level} (${w.totalXp} XP). $topText"
    }
}
