package com.kairos.agent.skills

import android.content.ContentValues
import android.content.Context
import com.kairos.agent.core.DebugLog
import com.kairos.agent.tasks.TaskDbHelper
import com.kairos.agent.tasks.TaskRepository
import com.kairos.agent.ui.LiveAssistantOverlayService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.Executors

data class DistractionAppStat(
    val packageName: String,
    val appLabel: String,
    val totalMs: Long,
    val openCount: Int,
    val leftStudyCount: Int
)

data class DistractionConfig(
    val monitoringEnabled: Boolean = true,
    val alertOnLeaveStudy: Boolean = true,
    val dailyLimitMinutes: Int = 45,
    val maxSwitchesPer5Min: Int = 6,
    val trackedPackages: Set<String> = emptySet(),
    val dailyStudyGoalMinutes: Int = 120,
    val sessionGoalMinutes: Int = 25
)

data class DistractionSnapshot(
    val dayKey: String = TaskDbHelper.dayKeyFor(System.currentTimeMillis()),
    val todayTotalMs: Long = 0L,
    val todayOpens: Int = 0,
    val leftStudyCount: Int = 0,
    val perAppStats: List<DistractionAppStat> = emptyList(),
    val lastAlertMessage: String = "",
    val lastAlertAtMs: Long = 0L,
    val activeDistractingPkg: String = ""
) {
    fun formattedTotalTime(): String {
        val totalSec = (todayTotalMs / 1000L).coerceAtLeast(0L)
        val hrs = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return when {
            hrs > 0L -> "${hrs}h ${mins}m"
            mins > 0L -> "${mins}m ${secs}s"
            else -> "${secs}s"
        }
    }
}

/**
 * Low-overhead, event-driven distraction monitoring engine backed by `distraction_daily_usage`
 * in SQLite WAL (`kairos_tasks.db`).
 *
 * Zero polling battery drain: elapsed duration is computed strictly on app-switch events
 * and when a UI refresh requests a flush. All SQLite writes happen on a single daemon executor.
 */
object DistractionMonitor {
    private const val PREFS_NAME = "kairos_distraction_monitor"
    private const val KEY_MONITORING_ENABLED = "monitoring_enabled"
    private const val KEY_ALERT_ON_LEAVE_STUDY = "alert_on_leave_study"
    private const val KEY_DAILY_LIMIT_MIN = "daily_distraction_limit_min"
    private const val KEY_MAX_SWITCHES_5M = "max_switches_5m"
    private const val KEY_TRACKED_PKGS = "tracked_distracting_pkgs"
    private const val KEY_STUDY_GOAL_DAILY = "study_goal_daily_min"
    private const val KEY_STUDY_GOAL_SESSION = "study_goal_session_min"

    private const val ALERT_COOLDOWN_MS = 2 * 60_000L
    private const val SWITCH_WINDOW_MS = 5 * 60_000L
    private const val MAX_SINGLE_SPAN_MS = 30 * 60_000L

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "KairosDistractionIO").apply { isDaemon = true }
    }

    private val _snapshot = MutableStateFlow(DistractionSnapshot())
    val snapshot: StateFlow<DistractionSnapshot> = _snapshot.asStateFlow()

    private val _config = MutableStateFlow(DistractionConfig())
    val config: StateFlow<DistractionConfig> = _config.asStateFlow()

    @Volatile private var configLoadedForKey: String = ""
    @Volatile private var currentPkg: String = ""
    @Volatile private var currentPkgLabel: String = ""
    @Volatile private var currentPkgEnteredAtMs: Long = 0L
    @Volatile private var lastAlertAtMs: Long = 0L
    private val recentSwitchTimestamps = ArrayDeque<Long>()

    private val IGNORED_SYSTEM_PKGS = setOf(
        "com.android.systemui",
        "com.miui.home",
        "com.google.android.apps.nexuslauncher",
        "com.android.launcher",
        "com.android.launcher3",
        "com.google.android.inputmethod.latin",
        "com.android.inputmethod.latin",
        "android"
    )

    fun loadConfig(context: Context): DistractionConfig {
        val appCtx = context.applicationContext
        val key = "${appCtx.packageName}:${System.identityHashCode(appCtx)}"
        if (configLoadedForKey == key) return _config.value
        synchronized(this) {
            if (configLoadedForKey == key) return _config.value
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val cfg = DistractionConfig(
                monitoringEnabled = prefs.getBoolean(KEY_MONITORING_ENABLED, true),
                alertOnLeaveStudy = prefs.getBoolean(KEY_ALERT_ON_LEAVE_STUDY, true),
                dailyLimitMinutes = prefs.getInt(KEY_DAILY_LIMIT_MIN, 45).coerceIn(5, 480),
                maxSwitchesPer5Min = prefs.getInt(KEY_MAX_SWITCHES_5M, 6).coerceIn(2, 50),
                trackedPackages = parseCsvSet(prefs.getString(KEY_TRACKED_PKGS, "")),
                dailyStudyGoalMinutes = prefs.getInt(KEY_STUDY_GOAL_DAILY, 120).coerceIn(15, 720),
                sessionGoalMinutes = prefs.getInt(KEY_STUDY_GOAL_SESSION, 25).coerceIn(5, 180)
            )
            _config.value = cfg
            configLoadedForKey = key
            return cfg
        }
    }

    fun saveConfig(context: Context, cfg: DistractionConfig) {
        val normalized = cfg.copy(
            dailyLimitMinutes = cfg.dailyLimitMinutes.coerceIn(5, 480),
            maxSwitchesPer5Min = cfg.maxSwitchesPer5Min.coerceIn(2, 50),
            trackedPackages = cfg.trackedPackages.map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }.toSet(),
            dailyStudyGoalMinutes = cfg.dailyStudyGoalMinutes.coerceIn(15, 720),
            sessionGoalMinutes = cfg.sessionGoalMinutes.coerceIn(5, 180)
        )
        _config.value = normalized
        val appCtx = context.applicationContext
        configLoadedForKey = "${appCtx.packageName}:${System.identityHashCode(appCtx)}"
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_MONITORING_ENABLED, normalized.monitoringEnabled)
            .putBoolean(KEY_ALERT_ON_LEAVE_STUDY, normalized.alertOnLeaveStudy)
            .putInt(KEY_DAILY_LIMIT_MIN, normalized.dailyLimitMinutes)
            .putInt(KEY_MAX_SWITCHES_5M, normalized.maxSwitchesPer5Min)
            .putString(KEY_TRACKED_PKGS, normalized.trackedPackages.joinToString(","))
            .putInt(KEY_STUDY_GOAL_DAILY, normalized.dailyStudyGoalMinutes)
            .putInt(KEY_STUDY_GOAL_SESSION, normalized.sessionGoalMinutes)
            .apply()
    }

    fun invalidateCache() {
        synchronized(this) {
            configLoadedForKey = ""
            currentPkg = ""
            currentPkgLabel = ""
            currentPkgEnteredAtMs = 0L
            recentSwitchTimestamps.clear()
        }
    }

    fun setTrackedPackage(context: Context, packageName: String, tracked: Boolean) {
        val pkg = packageName.trim().lowercase(Locale.US)
        if (pkg.isEmpty()) return
        val cfg = loadConfig(context)
        val next = cfg.trackedPackages.toMutableSet()
        if (tracked) next.add(pkg) else next.remove(pkg)
        saveConfig(context, cfg.copy(trackedPackages = next))
    }

    fun isTrackedDistraction(context: Context, packageName: String): Boolean {
        val pkg = packageName.trim().lowercase(Locale.US)
        if (pkg.isEmpty() || pkg in IGNORED_SYSTEM_PKGS) return false
        val lockCfg = LockdownPolicyEngine.loadConfig(context)
        if (LockdownPolicyEngine.isUnconditionallyAllowed(pkg, lockCfg.blockerPackage)) return false
        val cfg = loadConfig(context)
        return pkg in cfg.trackedPackages || pkg in lockCfg.blockedPackages || pkg in lockCfg.moviePackages
    }

    /**
     * Records a foreground transition. Safe to invoke on a background thread (`Dispatchers.IO`).
     * Computes elapsed duration for the previous distracting app, increments open counts,
     * detects leaving the Study screen during active focus, and triggers throttled alerts.
     */
    fun onForegroundAppChanged(
        context: Context,
        newPackage: String,
        inFocusSession: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        val appCtx = context.applicationContext
        val cfg = loadConfig(appCtx)
        if (!cfg.monitoringEnabled) return null
        val pkg = newPackage.trim().lowercase(Locale.US)
        if (pkg.isEmpty() || pkg == currentPkg) return null
        if (pkg in IGNORED_SYSTEM_PKGS) return null

        val prevPkg = currentPkg
        val prevLabel = currentPkgLabel
        val prevEntered = currentPkgEnteredAtMs
        val leftStudyNow = inFocusSession &&
            (prevPkg == appCtx.packageName.lowercase(Locale.US) || LockdownPolicyEngine.isStudyScreenActive()) &&
            pkg != appCtx.packageName.lowercase(Locale.US) &&
            !LockdownPolicyEngine.isUnconditionallyAllowed(pkg, LockdownPolicyEngine.loadConfig(appCtx).blockerPackage)

        // Commit elapsed duration for previous distracting app
        if (prevPkg.isNotEmpty() && prevEntered > 0L && isTrackedDistraction(appCtx, prevPkg)) {
            val delta = (nowMs - prevEntered).coerceIn(0L, MAX_SINGLE_SPAN_MS)
            if (delta >= 1_000L) {
                persistDeltaSync(
                    context = appCtx,
                    dayKey = TaskDbHelper.dayKeyFor(nowMs),
                    pkg = prevPkg,
                    appLabel = prevLabel.ifBlank { LockdownPolicyEngine.resolveAppLabel(appCtx, prevPkg) },
                    addMs = delta,
                    addOpen = 0,
                    addLeftStudy = 0
                )
            }
        }

        val nowTracked = isTrackedDistraction(appCtx, pkg)
        val newLabel = if (nowTracked || leftStudyNow) LockdownPolicyEngine.resolveAppLabel(appCtx, pkg) else pkg
        currentPkg = pkg
        currentPkgLabel = newLabel
        currentPkgEnteredAtMs = nowMs

        if (nowTracked || leftStudyNow) {
            persistDeltaSync(
                context = appCtx,
                dayKey = TaskDbHelper.dayKeyFor(nowMs),
                pkg = pkg,
                appLabel = newLabel,
                addMs = 0L,
                addOpen = if (nowTracked) 1 else 0,
                addLeftStudy = if (leftStudyNow) 1 else 0
            )
        }

        // Track switch frequency in a bounded 5-minute window
        var alertMsg: String? = null
        if (inFocusSession && pkg != appCtx.packageName.lowercase(Locale.US) &&
            !LockdownPolicyEngine.isUnconditionallyAllowed(pkg, LockdownPolicyEngine.loadConfig(appCtx).blockerPackage)
        ) {
            recentSwitchTimestamps.addLast(nowMs)
            while (recentSwitchTimestamps.isNotEmpty() && (nowMs - recentSwitchTimestamps.first()) > SWITCH_WINDOW_MS) {
                recentSwitchTimestamps.removeFirst()
            }
            if (leftStudyNow && cfg.alertOnLeaveStudy && (nowMs - lastAlertAtMs) >= ALERT_COOLDOWN_MS) {
                alertMsg = "Left Study screen for $newLabel — tap back to stay on your focus goal."
            } else if (recentSwitchTimestamps.size >= cfg.maxSwitchesPer5Min && (nowMs - lastAlertAtMs) >= ALERT_COOLDOWN_MS) {
                alertMsg = "${recentSwitchTimestamps.size} app switches in 5m — pause distractions and finish one block."
            }
        }

        val snap = loadTodaySnapshot(appCtx, nowMs).let { base ->
            val nextAlert = alertMsg ?: base.lastAlertMessage
            val nextAlertAt = if (alertMsg != null) nowMs else base.lastAlertAtMs
            if (alertMsg != null) lastAlertAtMs = nowMs
            base.copy(
                lastAlertMessage = nextAlert,
                lastAlertAtMs = nextAlertAt,
                activeDistractingPkg = if (nowTracked) pkg else ""
            )
        }

        if (alertMsg != null) {
            val limitMs = cfg.dailyLimitMinutes * 60_000L
            val fullMsg = if (snap.todayTotalMs >= limitMs) {
                "$alertMsg (Daily distraction limit ${cfg.dailyLimitMinutes}m reached.)"
            } else {
                alertMsg
            }
            _snapshot.value = snap.copy(lastAlertMessage = fullMsg)
            LiveAssistantOverlayService.postExternalStatus(fullMsg)
            StudyCoachMonitor.speakText(appCtx, fullMsg)
            DebugLog.info("DistractionMonitor", fullMsg)
            return fullMsg
        } else {
            // Check daily distraction budget crossing once per cooldown
            val limitMs = cfg.dailyLimitMinutes * 60_000L
            if (nowTracked && snap.todayTotalMs >= limitMs && (nowMs - lastAlertAtMs) >= ALERT_COOLDOWN_MS) {
                lastAlertAtMs = nowMs
                val msg = "Daily distraction limit (${cfg.dailyLimitMinutes}m) reached. Back to study!"
                _snapshot.value = snap.copy(lastAlertMessage = msg, lastAlertAtMs = nowMs)
                LiveAssistantOverlayService.postExternalStatus(msg)
                return msg
            }
            _snapshot.value = snap
        }
        return null
    }

    /** Flushes any elapsed time for the currently active distracting app and refreshes snapshot on IO executor. */
    fun refreshAsync(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val appCtx = context.applicationContext
        ioExecutor.execute {
            refreshNow(appCtx, nowMs)
        }
    }

    fun refreshNow(context: Context, nowMs: Long = System.currentTimeMillis()): DistractionSnapshot {
        val appCtx = context.applicationContext
        loadConfig(appCtx)
        val activePkg = currentPkg
        val activeEntered = currentPkgEnteredAtMs
        if (activePkg.isNotEmpty() && activeEntered > 0L && isTrackedDistraction(appCtx, activePkg)) {
            val delta = (nowMs - activeEntered).coerceIn(0L, MAX_SINGLE_SPAN_MS)
            if (delta >= 1_000L) {
                currentPkgEnteredAtMs = nowMs
                persistDeltaSync(
                    context = appCtx,
                    dayKey = TaskDbHelper.dayKeyFor(nowMs),
                    pkg = activePkg,
                    appLabel = currentPkgLabel.ifBlank { LockdownPolicyEngine.resolveAppLabel(appCtx, activePkg) },
                    addMs = delta,
                    addOpen = 0,
                    addLeftStudy = 0
                )
            }
        }
        val fresh = loadTodaySnapshot(appCtx, nowMs)
        _snapshot.value = fresh.copy(
            lastAlertMessage = _snapshot.value.lastAlertMessage,
            lastAlertAtMs = _snapshot.value.lastAlertAtMs,
            activeDistractingPkg = if (activePkg.isNotEmpty() && isTrackedDistraction(appCtx, activePkg)) activePkg else ""
        )
        return _snapshot.value
    }

    fun loadTodaySnapshot(context: Context, nowMs: Long = System.currentTimeMillis()): DistractionSnapshot {
        val dayKey = TaskDbHelper.dayKeyFor(nowMs)
        val list = mutableListOf<DistractionAppStat>()
        var totalMs = 0L
        var totalOpens = 0
        var totalLeft = 0
        runCatching {
            val db = TaskRepository.getInstance(context).databaseHelper().readableDatabase
            db.rawQuery(
                """
                SELECT pkg, app_label, total_ms, open_count, left_study_count
                FROM distraction_daily_usage
                WHERE day_key = ?
                ORDER BY total_ms DESC, open_count DESC
                """.trimIndent(),
                arrayOf(dayKey)
            ).use { c ->
                while (c.moveToNext()) {
                    val ms = c.getLong(2)
                    val opens = c.getInt(3)
                    val left = c.getInt(4)
                    totalMs += ms
                    totalOpens += opens
                    totalLeft += left
                    list.add(
                        DistractionAppStat(
                            packageName = c.getString(0),
                            appLabel = c.getString(1).ifBlank { c.getString(0).substringAfterLast('.') },
                            totalMs = ms,
                            openCount = opens,
                            leftStudyCount = left
                        )
                    )
                }
            }
        }
        return DistractionSnapshot(
            dayKey = dayKey,
            todayTotalMs = totalMs,
            todayOpens = totalOpens,
            leftStudyCount = totalLeft,
            perAppStats = list
        )
    }

    fun getAppStatToday(packageName: String): DistractionAppStat? {
        val pkg = packageName.trim().lowercase(Locale.US)
        return _snapshot.value.perAppStats.firstOrNull { it.packageName == pkg }
    }

    private fun persistDeltaSync(
        context: Context,
        dayKey: String,
        pkg: String,
        appLabel: String,
        addMs: Long,
        addOpen: Int,
        addLeftStudy: Int
    ) {
        runCatching {
            val db = TaskRepository.getInstance(context).databaseHelper().writableDatabase
            db.beginTransaction()
            try {
                var existingMs = 0L
                var existingOpens = 0
                var existingLeft = 0
                var exists = false
                db.rawQuery(
                    "SELECT total_ms, open_count, left_study_count FROM distraction_daily_usage WHERE day_key = ? AND pkg = ?",
                    arrayOf(dayKey, pkg)
                ).use { c ->
                    if (c.moveToFirst()) {
                        exists = true
                        existingMs = c.getLong(0)
                        existingOpens = c.getInt(1)
                        existingLeft = c.getInt(2)
                    }
                }
                val cv = ContentValues().apply {
                    put("day_key", dayKey)
                    put("pkg", pkg)
                    put("app_label", appLabel.take(80))
                    put("total_ms", existingMs + addMs)
                    put("open_count", existingOpens + addOpen)
                    put("left_study_count", existingLeft + addLeftStudy)
                }
                if (exists) {
                    db.update("distraction_daily_usage", cv, "day_key = ? AND pkg = ?", arrayOf(dayKey, pkg))
                } else {
                    db.insert("distraction_daily_usage", null, cv)
                }
                // Prune rows older than 30 days periodically isn't expensive here if done lazily.
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }.onFailure {
            DebugLog.warn("DistractionMonitor", "SQLite upsert failed: ${it.message}")
        }
    }

    private fun parseCsvSet(raw: String?): Set<String> = raw.orEmpty()
        .split(",", "\n")
        .map { it.trim().lowercase(Locale.US) }
        .filter { it.isNotEmpty() }
        .toSet()
}
