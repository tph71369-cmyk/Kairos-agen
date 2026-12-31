package com.kairos.agent.skills

import android.content.Context

data class RewardGateSnapshot(
    val completedTasks: Int,
    val examScorePct: Int,
    val movieWindowEndsAtMs: Long,
    val isMovieUnlocked: Boolean
)

/**
 * Gates `movie_packages` during study/lockdown windows using strictly persisted
 * `completed_tasks` and `exam_score_pct`. Auto-locks immediately when the window expires.
 */
object RewardGateEngine {
    private const val PREFS_NAME = "kairos_reward_gate"
    private const val KEY_COMPLETED_TASKS = "completed_tasks"
    private const val KEY_EXAM_SCORE_PCT = "exam_score_pct"
    private const val KEY_MOVIE_ENDS_AT_MS = "movie_window_ends_at_ms"

    const val MIN_TASKS_TO_UNLOCK = 1
    const val MIN_EXAM_SCORE_PCT = 60
    const val MAX_REWARD_MINUTES = 120

    /** Pure deterministic reward-minutes formula for tests and runtime gating. */
    fun computeRewardMinutes(completedTasks: Int, examScorePct: Int): Int {
        val tasks = completedTasks.coerceAtLeast(0)
        val score = examScorePct.coerceIn(0, 100)
        if (tasks < MIN_TASKS_TO_UNLOCK || score < MIN_EXAM_SCORE_PCT) return 0
        val raw = (tasks * 10) + (((score - MIN_EXAM_SCORE_PCT) / 10) * 10)
        return raw.coerceIn(0, MAX_REWARD_MINUTES)
    }

    fun getSnapshot(context: Context, nowMs: Long = System.currentTimeMillis()): RewardGateSnapshot {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val tasks = prefs.getInt(KEY_COMPLETED_TASKS, 0)
        val score = prefs.getInt(KEY_EXAM_SCORE_PCT, 0)
        var endsAt = prefs.getLong(KEY_MOVIE_ENDS_AT_MS, 0L)
        val unlocked = endsAt > nowMs
        if (!unlocked && endsAt > 0L) {
            // Auto-lock on expiry.
            prefs.edit().putLong(KEY_MOVIE_ENDS_AT_MS, 0L).apply()
            endsAt = 0L
        }
        return RewardGateSnapshot(
            completedTasks = tasks,
            examScorePct = score,
            movieWindowEndsAtMs = endsAt,
            isMovieUnlocked = unlocked
        )
    }

    fun isMovieWindowActive(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean =
        getSnapshot(context, nowMs).isMovieUnlocked

    fun recordProgressAndRecompute(
        context: Context,
        completedTasks: Int,
        examScorePct: Int,
        nowMs: Long = System.currentTimeMillis()
    ): RewardGateSnapshot {
        val tasks = completedTasks.coerceAtLeast(0)
        val score = examScorePct.coerceIn(0, 100)
        val rewardMinutes = computeRewardMinutes(tasks, score)
        val endsAt = if (rewardMinutes > 0) nowMs + (rewardMinutes * 60_000L) else 0L
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_COMPLETED_TASKS, tasks)
            .putInt(KEY_EXAM_SCORE_PCT, score)
            .putLong(KEY_MOVIE_ENDS_AT_MS, endsAt)
            .apply()
        return RewardGateSnapshot(
            completedTasks = tasks,
            examScorePct = score,
            movieWindowEndsAtMs = endsAt,
            isMovieUnlocked = endsAt > nowMs
        )
    }

    fun lockMoviesNow(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_MOVIE_ENDS_AT_MS, 0L)
            .apply()
    }
}
