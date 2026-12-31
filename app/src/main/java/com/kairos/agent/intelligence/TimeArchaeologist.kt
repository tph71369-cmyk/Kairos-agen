package com.kairos.agent.intelligence

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.graphics.drawable.Drawable
import com.kairos.agent.core.UsageAccessHelper
import com.kairos.agent.skills.DistractionMonitor
import com.kairos.agent.skills.LockdownPolicyEngine
import com.kairos.agent.tasks.StudySessionRecord
import com.kairos.agent.tasks.TaskDbHelper
import com.kairos.agent.tasks.TaskRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

enum class TimeRangePreset(val label: String) {
    TODAY("Today"),
    YESTERDAY("Yesterday"),
    LAST_7_DAYS("Last 7 Days"),
    CUSTOM("Custom")
}

data class TimeRange(
    val preset: TimeRangePreset,
    val startMs: Long,
    val endMs: Long,
    val label: String
)

enum class TimeDataSource(val label: String) {
    USAGE_STATS("Android UsageStats"),
    KAIROS_DISTRACTION_MONITOR("Distraction Monitor"),
    KAIROS_STUDY_SESSIONS("Study Sessions")
}

enum class UsageCategoryEstimate(val label: String) {
    FOCUS_ESTIMATE("Focus (est.)"),
    DISTRACTION_ESTIMATE("Distraction (est.)"),
    NEUTRAL_ESTIMATE("Neutral (est.)")
}

enum class UsageStatsQueryStatus(val label: String) {
    NOT_CHECKED("Not queried yet"),
    AVAILABLE("Records returned"),
    PERMISSION_DENIED("Access denied"),
    EMPTY_HISTORY("Empty history"),
    SERVICE_UNAVAILABLE("Service unavailable"),
    QUERY_NULL("Null OS response"),
    QUERY_FAILED("Query failed")
}

data class UsageStatsDiagnosticSnapshot(
    val lastQueryAttemptMs: Long = 0L,
    val lastSuccessfulQueryMs: Long = 0L,
    val usageAccessGranted: Boolean = false,
    val queryStatus: UsageStatsQueryStatus = UsageStatsQueryStatus.NOT_CHECKED,
    val rawEventCount: Int = 0,
    val dailyStatsCount: Int = 0,
    val pairedSessionCount: Int = 0,
    val eventsChronological: Boolean? = null,
    val usedFallbackIntervalStats: Boolean = false,
    val lastRangeLabel: String = "",
    val dataAvailabilityNote: String = "No UsageStats query has run yet.",
    val errorDetail: String? = null
)

data class RawAppEvent(
    val packageName: String,
    val timestampMs: Long,
    val isForeground: Boolean,
    val appLabel: String = ""
)

data class AppUsageSession(
    val packageName: String,
    val appLabel: String,
    val startMs: Long,
    val endMs: Long,
    val durationMs: Long,
    val dayKey: String,
    val isLongSession: Boolean,
    val source: TimeDataSource
)

data class AppUsageAggregate(
    val packageName: String,
    val appLabel: String,
    val totalMs: Long,
    val sessionCount: Int,
    val longestSessionMs: Long,
    val sharePercent: Float,
    val categoryEstimate: UsageCategoryEstimate,
    val lastUsedMs: Long,
    val source: TimeDataSource
)

data class DayUsageBucket(
    val dayKey: String,
    val dayLabel: String,
    val totalMs: Long,
    val focusEstimateMs: Long,
    val distractionEstimateMs: Long,
    val sessionCount: Int,
    val sessions: List<AppUsageSession>
)

data class HourlyActivityBucket(
    val hour: Int,
    val totalMs: Long
)

data class AppSwitchBurst(
    val windowStartMs: Long,
    val windowEndMs: Long,
    val switchCount: Int,
    val involvedApps: List<String>
)

enum class InsightSeverity { INFO, POSITIVE, WATCH }

enum class InsightActionTarget {
    STUDY_COMPANION,
    STUDY_TIMER,
    APP_BLOCKING,
    DAILY_PLANNER,
    ANALYTICS,
    USAGE_ACCESS_SETTINGS
}

data class ArchaeologistInsight(
    val id: String,
    val title: String,
    val detail: String,
    val severity: InsightSeverity,
    val actionLabel: String? = null,
    val actionTarget: InsightActionTarget? = null,
    val isEstimate: Boolean = false
)

data class PeriodComparison(
    val currentPeriodMs: Long,
    val previousPeriodMs: Long,
    val deltaMs: Long,
    val deltaPercent: Float?
)

data class TimeArchaeologistReport(
    val range: TimeRange,
    val usageAccessGranted: Boolean,
    val dataAvailable: Boolean,
    val dataSourcesUsed: Set<TimeDataSource>,
    val totalScreenTimeMs: Long,
    val focusEstimateMs: Long,
    val distractionEstimateMs: Long,
    val neutralEstimateMs: Long,
    val kairosFocusRecordedMs: Long,
    val dayBuckets: List<DayUsageBucket>,
    val hourlyBuckets: List<HourlyActivityBucket>,
    val topApps: List<AppUsageAggregate>,
    val timelineSessions: List<AppUsageSession>,
    val longSessions: List<AppUsageSession>,
    val switchBursts: List<AppSwitchBurst>,
    val totalSwitchCount: Int,
    val comparison: PeriodComparison?,
    val insights: List<ArchaeologistInsight>,
    val generatedAtMs: Long,
    val privacyNote: String
)

/**
 * Local-only personal time-analysis engine backed by Android UsageStatsManager when the user
 * grants optional PACKAGE_USAGE_STATS access, falling back gracefully to Kairos-local
 * study sessions and DistractionMonitor records when denied.
 *
 * Zero network calls, zero background polling, and zero personal usage logging.
 */
class TimeArchaeologist(private val context: Context? = null) {

    private val iconCache = ConcurrentHashMap<String, Drawable?>()
    private val _lastDiagnostic = MutableStateFlow(UsageStatsDiagnosticSnapshot())
    val lastDiagnostic: StateFlow<UsageStatsDiagnosticSnapshot> = _lastDiagnostic.asStateFlow()

    fun isUsageAccessGranted(): Boolean {
        val ctx = context ?: return false
        return UsageAccessHelper.isUsageAccessGranted(ctx)
    }

    fun buildReport(
        preset: TimeRangePreset,
        customStartMs: Long? = null,
        customEndMs: Long? = null,
        nowMs: Long = System.currentTimeMillis()
    ): TimeArchaeologistReport {
        val range = buildRange(preset, nowMs, customStartMs, customEndMs)
        val ctx = context?.applicationContext
            ?: return analyze(
                range = range,
                usageAccessGranted = false,
                sessions = emptyList(),
                previousPeriodTotalMs = null,
                trackedDistractionPkgs = emptySet(),
                blockedPkgs = emptySet(),
                studySessions = emptyList(),
                nowMs = nowMs
            )

        val granted = UsageAccessHelper.isUsageAccessGranted(ctx)
        val lockCfg = runCatching { LockdownPolicyEngine.loadConfig(ctx) }.getOrNull()
        val distCfg = runCatching { DistractionMonitor.loadConfig(ctx) }.getOrNull()
        val trackedPkgs = distCfg?.trackedPackages.orEmpty()
        val blockedPkgs = (lockCfg?.blockedPackages.orEmpty() + lockCfg?.moviePackages.orEmpty())
        val studySessions = runCatching {
            TaskRepository.getInstance(ctx).recentSessions.value
                .filter { it.endedAtMs in range.startMs..range.endMs || it.startedAtMs in range.startMs..range.endMs }
        }.getOrDefault(emptyList())

        val durationMs = (range.endMs - range.startMs).coerceAtLeast(DAY_MS)
        val prevRange = TimeRange(
            preset = range.preset,
            startMs = range.startMs - durationMs,
            endMs = range.startMs - 1L,
            label = "Previous period"
        )

        val collectedSessions = mutableListOf<AppUsageSession>()
        var previousTotalMs: Long? = null

        if (granted) {
            val queryOutcome = queryUsageStatsWithDiagnostics(ctx, range, nowMs)
            _lastDiagnostic.value = queryOutcome.diagnostic.copy(
                lastSuccessfulQueryMs = if (
                    queryOutcome.diagnostic.queryStatus == UsageStatsQueryStatus.AVAILABLE ||
                    queryOutcome.diagnostic.queryStatus == UsageStatsQueryStatus.EMPTY_HISTORY
                ) nowMs else _lastDiagnostic.value.lastSuccessfulQueryMs
            )
            collectedSessions.addAll(queryOutcome.sessions)
            val prevOutcome = queryUsageStatsWithDiagnostics(ctx, prevRange, nowMs)
            previousTotalMs = prevOutcome.sessions.sumOf { it.durationMs }
        } else {
            _lastDiagnostic.value = UsageStatsDiagnosticSnapshot(
                lastQueryAttemptMs = nowMs,
                lastSuccessfulQueryMs = _lastDiagnostic.value.lastSuccessfulQueryMs,
                usageAccessGranted = false,
                queryStatus = UsageStatsQueryStatus.PERMISSION_DENIED,
                lastRangeLabel = range.label,
                dataAvailabilityNote = "PACKAGE_USAGE_STATS is not granted. Showing only Kairos-local Study and Distraction Monitor records."
            )
            // Strictly local fallback from existing Kairos data — never invents system app usage.
            val distSnap = runCatching {
                DistractionMonitor.refreshNow(ctx)
                DistractionMonitor.snapshot.value
            }.getOrNull()
            if (distSnap != null && distSnap.perAppStats.isNotEmpty()) {
                val todayKey = TaskDbHelper.dayKeyFor(nowMs)
                if (rangeCoversDayKey(range, todayKey)) {
                    distSnap.perAppStats.filter { it.totalMs > 0L }.forEach { stat ->
                        val safeDur = stat.totalMs.coerceAtMost(MAX_SINGLE_SESSION_MS)
                        collectedSessions += AppUsageSession(
                            packageName = stat.packageName,
                            appLabel = stat.appLabel.ifBlank { resolveAppLabel(ctx, stat.packageName) },
                            startMs = range.startMs,
                            endMs = (range.startMs + safeDur).coerceAtMost(range.endMs),
                            durationMs = safeDur,
                            dayKey = todayKey,
                            isLongSession = safeDur >= LONG_SESSION_THRESHOLD_MS,
                            source = TimeDataSource.KAIROS_DISTRACTION_MONITOR
                        )
                    }
                }
            }
        }

        // Also surface completed Kairos study sessions when Usage Access is denied or no study app appeared.
        studySessions.filter { it.durationMinutes > 0 }.forEach { rec ->
            val durMs = rec.durationMinutes * 60_000L
            val start = rec.startedAtMs.coerceIn(range.startMs, range.endMs)
            val end = rec.endedAtMs.coerceIn(start, range.endMs)
            val effectiveDur = if (end > start) end - start else durMs
            val dayKey = TaskDbHelper.dayKeyFor(start)
            if (!granted || collectedSessions.none { it.source == TimeDataSource.USAGE_STATS && it.packageName == ctx.packageName }) {
                collectedSessions += AppUsageSession(
                    packageName = ctx.packageName,
                    appLabel = if (rec.taskTitle.isNotBlank()) "Kairos Study · ${rec.taskTitle}" else "Kairos Study Session",
                    startMs = start,
                    endMs = (start + effectiveDur).coerceAtMost(range.endMs),
                    durationMs = effectiveDur,
                    dayKey = dayKey,
                    isLongSession = effectiveDur >= LONG_SESSION_THRESHOLD_MS,
                    source = TimeDataSource.KAIROS_STUDY_SESSIONS
                )
            }
        }

        return analyze(
            range = range,
            usageAccessGranted = granted,
            sessions = collectedSessions,
            previousPeriodTotalMs = previousTotalMs,
            trackedDistractionPkgs = trackedPkgs,
            blockedPkgs = blockedPkgs,
            studySessions = studySessions,
            nowMs = nowMs
        )
    }

    fun loadAppIcon(packageName: String): Drawable? {
        if (packageName.isBlank()) return null
        val ctx = context?.applicationContext ?: return null
        if (iconCache.containsKey(packageName)) return iconCache[packageName]
        val icon = runCatching { ctx.packageManager.getApplicationIcon(packageName) }.getOrNull()
        iconCache[packageName] = icon
        return icon
    }

    private data class UsageQueryOutcome(
        val sessions: List<AppUsageSession>,
        val diagnostic: UsageStatsDiagnosticSnapshot
    )

    private fun queryUsageStatsWithDiagnostics(
        ctx: Context,
        range: TimeRange,
        nowMs: Long
    ): UsageQueryOutcome {
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return UsageQueryOutcome(
                sessions = emptyList(),
                diagnostic = UsageStatsDiagnosticSnapshot(
                    lastQueryAttemptMs = nowMs,
                    usageAccessGranted = true,
                    queryStatus = UsageStatsQueryStatus.SERVICE_UNAVAILABLE,
                    lastRangeLabel = range.label,
                    dataAvailabilityNote = "Android UsageStatsManager system service is unavailable on this device."
                )
            )

        val effectiveEnd = minOf(range.endMs, nowMs).coerceAtLeast(range.startMs)
        val rawEvents = mutableListOf<RawAppEvent>()
        var eventsCallWasNull = false
        var queryError: String? = null

        val events = try {
            usm.queryEvents(range.startMs, effectiveEnd)
        } catch (t: Throwable) {
            queryError = "${t::class.simpleName}: ${t.message ?: "queryEvents failed"}"
            null
        }

        if (events == null) {
            eventsCallWasNull = true
        } else {
            try {
                val ev = UsageEvents.Event()
                while (events.hasNextEvent()) {
                    events.getNextEvent(ev)
                    val pkg = ev.packageName.orEmpty().trim()
                    if (pkg.isEmpty() || pkg in IGNORED_NOISE_PACKAGES) continue
                    when (ev.eventType) {
                        UsageEvents.Event.ACTIVITY_RESUMED -> rawEvents += RawAppEvent(
                            packageName = pkg,
                            timestampMs = ev.timeStamp,
                            isForeground = true,
                            appLabel = resolveAppLabel(ctx, pkg)
                        )
                        UsageEvents.Event.ACTIVITY_PAUSED,
                        UsageEvents.Event.ACTIVITY_STOPPED -> rawEvents += RawAppEvent(
                            packageName = pkg,
                            timestampMs = ev.timeStamp,
                            isForeground = false,
                            appLabel = resolveAppLabel(ctx, pkg)
                        )
                    }
                }
            } catch (t: Throwable) {
                queryError = "${t::class.simpleName}: ${t.message ?: "reading UsageEvents failed"}"
            }
        }

        val chronological = if (rawEvents.isEmpty()) null else areEventsChronological(rawEvents)
        val paired = pairEventsIntoSessions(rawEvents, range, effectiveEnd)
        if (paired.isNotEmpty()) {
            return UsageQueryOutcome(
                sessions = paired,
                diagnostic = UsageStatsDiagnosticSnapshot(
                    lastQueryAttemptMs = nowMs,
                    lastSuccessfulQueryMs = nowMs,
                    usageAccessGranted = true,
                    queryStatus = UsageStatsQueryStatus.AVAILABLE,
                    rawEventCount = rawEvents.size,
                    pairedSessionCount = paired.size,
                    eventsChronological = chronological,
                    usedFallbackIntervalStats = false,
                    lastRangeLabel = range.label,
                    dataAvailabilityNote = "Returned ${paired.size} session(s) from ${rawEvents.size} Android UsageEvents."
                )
            )
        }

        // Fallback to daily aggregated UsageStats when OEM omits granular UsageEvents.
        var statsCallWasNull = false
        val stats = try {
            val res = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, range.startMs, effectiveEnd)
            if (res == null) {
                statsCallWasNull = true
                emptyList()
            } else {
                res
            }
        } catch (t: Throwable) {
            if (queryError == null) {
                queryError = "${t::class.simpleName}: ${t.message ?: "queryUsageStats failed"}"
            }
            emptyList()
        }

        val fallbackSessions = stats
            .filter { it.totalTimeInForeground >= MIN_SESSION_DURATION_MS && it.packageName !in IGNORED_NOISE_PACKAGES }
            .filter { it.lastTimeUsed >= range.startMs }
            .map { stat ->
                val endTs = stat.lastTimeUsed.coerceIn(range.startMs, effectiveEnd)
                val dur = stat.totalTimeInForeground.coerceAtMost(range.endMs - range.startMs)
                val startTs = (endTs - dur).coerceAtLeast(range.startMs)
                AppUsageSession(
                    packageName = stat.packageName,
                    appLabel = resolveAppLabel(ctx, stat.packageName),
                    startMs = startTs,
                    endMs = endTs,
                    durationMs = dur,
                    dayKey = TaskDbHelper.dayKeyFor(endTs),
                    isLongSession = dur >= LONG_SESSION_THRESHOLD_MS,
                    source = TimeDataSource.USAGE_STATS
                )
            }

        val status = when {
            fallbackSessions.isNotEmpty() -> UsageStatsQueryStatus.AVAILABLE
            queryError != null -> UsageStatsQueryStatus.QUERY_FAILED
            eventsCallWasNull && statsCallWasNull -> UsageStatsQueryStatus.QUERY_NULL
            else -> UsageStatsQueryStatus.EMPTY_HISTORY
        }
        val note = when (status) {
            UsageStatsQueryStatus.AVAILABLE ->
                "Returned ${fallbackSessions.size} record(s) from daily UsageStats fallback (granular events empty)."
            UsageStatsQueryStatus.QUERY_FAILED ->
                "UsageStatsManager query failed: ${queryError.orEmpty()}"
            UsageStatsQueryStatus.QUERY_NULL ->
                "UsageStatsManager returned null for both UsageEvents and daily UsageStats."
            else ->
                "Usage Access is granted, but Android returned no app usage records for ${range.label}."
        }
        return UsageQueryOutcome(
            sessions = fallbackSessions,
            diagnostic = UsageStatsDiagnosticSnapshot(
                lastQueryAttemptMs = nowMs,
                lastSuccessfulQueryMs = if (status == UsageStatsQueryStatus.AVAILABLE || status == UsageStatsQueryStatus.EMPTY_HISTORY) nowMs else 0L,
                usageAccessGranted = true,
                queryStatus = status,
                rawEventCount = rawEvents.size,
                dailyStatsCount = stats.size,
                pairedSessionCount = fallbackSessions.size,
                eventsChronological = chronological,
                usedFallbackIntervalStats = fallbackSessions.isNotEmpty(),
                lastRangeLabel = range.label,
                dataAvailabilityNote = note,
                errorDetail = queryError
            )
        )
    }

    private fun resolveAppLabel(ctx: Context, packageName: String): String = runCatching {
        val info = ctx.packageManager.getApplicationInfo(packageName, 0)
        ctx.packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(packageName.substringAfterLast('.').replaceFirstChar { it.titlecase(Locale.US) })

    private fun rangeCoversDayKey(range: TimeRange, dayKey: String): Boolean {
        val startKey = TaskDbHelper.dayKeyFor(range.startMs)
        val endKey = TaskDbHelper.dayKeyFor(range.endMs)
        return dayKey >= startKey && dayKey <= endKey
    }

    companion object {
        const val DAY_MS = 24L * 60L * 60L * 1_000L
        const val MIN_SESSION_DURATION_MS = 5_000L
        const val LONG_SESSION_THRESHOLD_MS = 20L * 60L * 1_000L
        const val MAX_SINGLE_SESSION_MS = 4L * 60L * 60L * 1_000L
        const val SWITCH_WINDOW_MS = 5L * 60L * 1_000L
        const val SWITCH_BURST_THRESHOLD = 6

        const val PRIVACY_NOTICE =
            "App usage history is processed strictly on this device. Kairos never uploads UsageStats records and never logs your app usage history."

        private val IGNORED_NOISE_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.google.android.inputmethod.latin",
            "com.android.inputmethod.latin"
        )

        private val FOCUS_PACKAGE_HINTS = listOf(
            "kairos", "notion", "obsidian", "anki", "docs", "slides", "sheets",
            "pdf", "reader", "kindle", "coursera", "khanacademy", "duolingo",
            "quizlet", "academia", "notes", "keep", "onenote", "evernote",
            "calendar", "classroom", "teams", "zoom", "meet", "github", "studio"
        )

        private val DISTRACTION_PACKAGE_HINTS = listOf(
            "instagram", "tiktok", "musically", "snapchat", "facebook", "twitter",
            "reddit", "netflix", "hotstar", "primevideo", "disney", "twitch",
            "youtube", "shorts", "reels", "pubg", "bgmi", "freefire", "roblox",
            "clash", "candycrush", "game", "telegram", "whatsapp", "discord"
        )

        fun buildRange(
            preset: TimeRangePreset,
            nowMs: Long = System.currentTimeMillis(),
            customStartMs: Long? = null,
            customEndMs: Long? = null
        ): TimeRange {
            val todayStart = startOfDayMs(nowMs)
            return when (preset) {
                TimeRangePreset.TODAY -> TimeRange(
                    preset = preset,
                    startMs = todayStart,
                    endMs = endOfDayMs(nowMs),
                    label = "Today"
                )
                TimeRangePreset.YESTERDAY -> {
                    val yStart = todayStart - DAY_MS
                    TimeRange(
                        preset = preset,
                        startMs = yStart,
                        endMs = yStart + DAY_MS - 1L,
                        label = "Yesterday"
                    )
                }
                TimeRangePreset.LAST_7_DAYS -> TimeRange(
                    preset = preset,
                    startMs = todayStart - 6L * DAY_MS,
                    endMs = endOfDayMs(nowMs),
                    label = "Last 7 Days"
                )
                TimeRangePreset.CUSTOM -> {
                    val rawStart = customStartMs ?: (todayStart - 2L * DAY_MS)
                    val rawEnd = customEndMs ?: nowMs
                    val orderedStart = startOfDayMs(minOf(rawStart, rawEnd))
                    val orderedEnd = endOfDayMs(maxOf(rawStart, rawEnd))
                    val fmt = SimpleDateFormat("MMM d", Locale.US)
                    val label = "${fmt.format(Date(orderedStart))} – ${fmt.format(Date(orderedEnd))}"
                    TimeRange(
                        preset = preset,
                        startMs = orderedStart,
                        endMs = orderedEnd,
                        label = label
                    )
                }
            }
        }

        fun areEventsChronological(events: List<RawAppEvent>): Boolean {
            if (events.size < 2) return true
            for (i in 1 until events.size) {
                if (events[i].timestampMs < events[i - 1].timestampMs) return false
            }
            return true
        }

        fun pairEventsIntoSessions(
            events: List<RawAppEvent>,
            range: TimeRange,
            capEndMs: Long = range.endMs,
            labelResolver: (String) -> String = { pkg ->
                pkg.substringAfterLast('.').replaceFirstChar { it.titlecase(Locale.US) }
            }
        ): List<AppUsageSession> {
            if (events.isEmpty()) return emptyList()
            val sorted = events.sortedBy { it.timestampMs }
            val activeStarts = LinkedHashMap<String, Pair<Long, String>>()
            val sessions = mutableListOf<AppUsageSession>()

            fun emitSession(pkg: String, rawStart: Long, rawEnd: Long, label: String) {
                val start = maxOf(rawStart, range.startMs)
                val end = minOf(rawEnd, capEndMs, range.endMs)
                val rawDur = end - start
                if (rawDur < MIN_SESSION_DURATION_MS) return
                val dur = rawDur.coerceAtMost(MAX_SINGLE_SESSION_MS)
                val boundedEnd = start + dur
                sessions += AppUsageSession(
                    packageName = pkg,
                    appLabel = label.ifBlank { labelResolver(pkg) },
                    startMs = start,
                    endMs = boundedEnd,
                    durationMs = dur,
                    dayKey = TaskDbHelper.dayKeyFor(start),
                    isLongSession = dur >= LONG_SESSION_THRESHOLD_MS,
                    source = TimeDataSource.USAGE_STATS
                )
            }

            for (ev in sorted) {
                val pkg = ev.packageName.trim()
                if (pkg.isEmpty()) continue
                if (ev.isForeground) {
                    // Close any previously open app at the new foreground hand-off to avoid overlapping double-counting.
                    if (activeStarts.isNotEmpty() && !activeStarts.containsKey(pkg)) {
                        val toClose = activeStarts.entries.toList()
                        activeStarts.clear()
                        toClose.forEach { (prevPkg, pair) ->
                            emitSession(prevPkg, pair.first, ev.timestampMs, pair.second)
                        }
                    }
                    if (!activeStarts.containsKey(pkg)) {
                        activeStarts[pkg] = ev.timestampMs to ev.appLabel
                    }
                } else {
                    val open = activeStarts.remove(pkg) ?: continue
                    emitSession(pkg, open.first, ev.timestampMs, open.second.ifBlank { ev.appLabel })
                }
            }

            // Close any session still open at the end of the range.
            activeStarts.forEach { (pkg, pair) ->
                emitSession(pkg, pair.first, capEndMs, pair.second)
            }

            return sessions.sortedByDescending { it.startMs }
        }

        fun classifyPackageEstimate(
            packageName: String,
            trackedDistractionPkgs: Set<String>,
            blockedPkgs: Set<String>,
            source: TimeDataSource
        ): UsageCategoryEstimate {
            if (source == TimeDataSource.KAIROS_STUDY_SESSIONS) return UsageCategoryEstimate.FOCUS_ESTIMATE
            val pkg = packageName.trim().lowercase(Locale.US)
            if (source == TimeDataSource.KAIROS_DISTRACTION_MONITOR ||
                pkg in trackedDistractionPkgs ||
                pkg in blockedPkgs ||
                DISTRACTION_PACKAGE_HINTS.any { pkg.contains(it) }
            ) {
                return UsageCategoryEstimate.DISTRACTION_ESTIMATE
            }
            if (FOCUS_PACKAGE_HINTS.any { pkg.contains(it) }) {
                return UsageCategoryEstimate.FOCUS_ESTIMATE
            }
            return UsageCategoryEstimate.NEUTRAL_ESTIMATE
        }

        fun detectSwitchBursts(sessions: List<AppUsageSession>): Pair<Int, List<AppSwitchBurst>> {
            val ordered = sessions.sortedBy { it.startMs }
            if (ordered.size < 2) return 0 to emptyList()

            val switchTimestamps = mutableListOf<Pair<Long, String>>()
            var lastPkg = ordered.first().packageName
            for (i in 1 until ordered.size) {
                val cur = ordered[i]
                if (cur.packageName != lastPkg) {
                    switchTimestamps += cur.startMs to cur.appLabel
                    lastPkg = cur.packageName
                }
            }
            val totalSwitches = switchTimestamps.size
            val bursts = mutableListOf<AppSwitchBurst>()
            var idx = 0
            while (idx < switchTimestamps.size) {
                val winStart = switchTimestamps[idx].first
                var endIdx = idx
                val apps = linkedSetOf(switchTimestamps[idx].second)
                while (endIdx + 1 < switchTimestamps.size &&
                    switchTimestamps[endIdx + 1].first - winStart <= SWITCH_WINDOW_MS
                ) {
                    endIdx++
                    apps.add(switchTimestamps[endIdx].second)
                }
                val count = endIdx - idx + 1
                if (count >= SWITCH_BURST_THRESHOLD) {
                    bursts += AppSwitchBurst(
                        windowStartMs = winStart,
                        windowEndMs = switchTimestamps[endIdx].first,
                        switchCount = count,
                        involvedApps = apps.toList()
                    )
                    idx = endIdx + 1
                } else {
                    idx++
                }
            }
            return totalSwitches to bursts
        }

        fun analyze(
            range: TimeRange,
            usageAccessGranted: Boolean,
            sessions: List<AppUsageSession>,
            previousPeriodTotalMs: Long? = null,
            trackedDistractionPkgs: Set<String> = emptySet(),
            blockedPkgs: Set<String> = emptySet(),
            studySessions: List<StudySessionRecord> = emptyList(),
            nowMs: Long = System.currentTimeMillis()
        ): TimeArchaeologistReport {
            val inRange = sessions
                .filter { it.durationMs > 0L && it.startMs <= range.endMs && it.endMs >= range.startMs }
                .sortedByDescending { it.startMs }

            val totalMs = inRange.sumOf { it.durationMs }
            val sourcesUsed = inRange.map { it.source }.toSet()
            var focusMs = 0L
            var distractionMs = 0L
            var neutralMs = 0L

            val byPkg = linkedMapOf<String, MutableList<AppUsageSession>>()
            val hourlyTotals = LongArray(24)
            val byDay = sortedMapOf<String, MutableList<AppUsageSession>>()

            val cal = Calendar.getInstance()
            for (s in inRange) {
                val cat = classifyPackageEstimate(s.packageName, trackedDistractionPkgs, blockedPkgs, s.source)
                when (cat) {
                    UsageCategoryEstimate.FOCUS_ESTIMATE -> focusMs += s.durationMs
                    UsageCategoryEstimate.DISTRACTION_ESTIMATE -> distractionMs += s.durationMs
                    UsageCategoryEstimate.NEUTRAL_ESTIMATE -> neutralMs += s.durationMs
                }
                byPkg.getOrPut(s.packageName) { mutableListOf() }.add(s)
                byDay.getOrPut(s.dayKey) { mutableListOf() }.add(s)
                distributeAcrossHours(s.startMs, s.endMs, s.durationMs, hourlyTotals, cal)
            }

            val topApps = byPkg.map { (pkg, pkgSessions) ->
                val pkgTotal = pkgSessions.sumOf { it.durationMs }
                val primarySource = pkgSessions.first().source
                AppUsageAggregate(
                    packageName = pkg,
                    appLabel = pkgSessions.first().appLabel,
                    totalMs = pkgTotal,
                    sessionCount = pkgSessions.size,
                    longestSessionMs = pkgSessions.maxOfOrNull { it.durationMs } ?: 0L,
                    sharePercent = if (totalMs > 0L) (pkgTotal * 100f) / totalMs.toFloat() else 0f,
                    categoryEstimate = classifyPackageEstimate(pkg, trackedDistractionPkgs, blockedPkgs, primarySource),
                    lastUsedMs = pkgSessions.maxOfOrNull { it.endMs } ?: 0L,
                    source = primarySource
                )
            }.sortedByDescending { it.totalMs }

            val dayLabelFmt = SimpleDateFormat("EEE, MMM d", Locale.US)
            val dayBuckets = byDay.entries.sortedByDescending { it.key }.map { (dayKey, daySessions) ->
                var dFocus = 0L
                var dDist = 0L
                daySessions.forEach { ds ->
                    when (classifyPackageEstimate(ds.packageName, trackedDistractionPkgs, blockedPkgs, ds.source)) {
                        UsageCategoryEstimate.FOCUS_ESTIMATE -> dFocus += ds.durationMs
                        UsageCategoryEstimate.DISTRACTION_ESTIMATE -> dDist += ds.durationMs
                        UsageCategoryEstimate.NEUTRAL_ESTIMATE -> Unit
                    }
                }
                val sampleStart = daySessions.minOf { it.startMs }
                DayUsageBucket(
                    dayKey = dayKey,
                    dayLabel = dayLabelFmt.format(Date(sampleStart)),
                    totalMs = daySessions.sumOf { it.durationMs },
                    focusEstimateMs = dFocus,
                    distractionEstimateMs = dDist,
                    sessionCount = daySessions.size,
                    sessions = daySessions.sortedByDescending { it.startMs }
                )
            }

            val hourlyBuckets = (0..23).map { h -> HourlyActivityBucket(h, hourlyTotals[h]) }
            val longSessions = inRange.filter { it.isLongSession || it.durationMs >= LONG_SESSION_THRESHOLD_MS }
            val (switchCount, switchBursts) = detectSwitchBursts(inRange)
            val comparison = previousPeriodTotalMs?.let { prev ->
                val delta = totalMs - prev
                val pct = if (prev > 0L) (delta * 100f) / prev.toFloat() else null
                PeriodComparison(
                    currentPeriodMs = totalMs,
                    previousPeriodMs = prev,
                    deltaMs = delta,
                    deltaPercent = pct
                )
            }
            val kairosFocusMs = studySessions.sumOf { it.durationMinutes.coerceAtLeast(0) * 60_000L }

            val insights = buildInsights(
                usageAccessGranted = usageAccessGranted,
                totalMs = totalMs,
                focusMs = focusMs,
                distractionMs = distractionMs,
                topApps = topApps,
                hourlyBuckets = hourlyBuckets,
                longSessions = longSessions,
                switchBursts = switchBursts,
                comparison = comparison,
                range = range
            )

            return TimeArchaeologistReport(
                range = range,
                usageAccessGranted = usageAccessGranted,
                dataAvailable = inRange.isNotEmpty(),
                dataSourcesUsed = sourcesUsed,
                totalScreenTimeMs = totalMs,
                focusEstimateMs = focusMs,
                distractionEstimateMs = distractionMs,
                neutralEstimateMs = neutralMs,
                kairosFocusRecordedMs = kairosFocusMs,
                dayBuckets = dayBuckets,
                hourlyBuckets = hourlyBuckets,
                topApps = topApps,
                timelineSessions = inRange,
                longSessions = longSessions,
                switchBursts = switchBursts,
                totalSwitchCount = switchCount,
                comparison = comparison,
                insights = insights,
                generatedAtMs = nowMs,
                privacyNote = PRIVACY_NOTICE
            )
        }

        fun filterReportByQuery(report: TimeArchaeologistReport, query: String): TimeArchaeologistReport {
            val q = query.trim().lowercase(Locale.US)
            if (q.isEmpty()) return report
            val filteredSessions = report.timelineSessions.filter {
                it.appLabel.lowercase(Locale.US).contains(q) || it.packageName.lowercase(Locale.US).contains(q)
            }
            val filteredApps = report.topApps.filter {
                it.appLabel.lowercase(Locale.US).contains(q) || it.packageName.lowercase(Locale.US).contains(q)
            }
            val filteredDays = report.dayBuckets.mapNotNull { day ->
                val matches = day.sessions.filter {
                    it.appLabel.lowercase(Locale.US).contains(q) || it.packageName.lowercase(Locale.US).contains(q)
                }
                if (matches.isEmpty()) null else day.copy(
                    sessions = matches,
                    totalMs = matches.sumOf { it.durationMs },
                    sessionCount = matches.size
                )
            }
            return report.copy(
                topApps = filteredApps,
                timelineSessions = filteredSessions,
                dayBuckets = filteredDays
            )
        }

        private fun buildInsights(
            usageAccessGranted: Boolean,
            totalMs: Long,
            focusMs: Long,
            distractionMs: Long,
            topApps: List<AppUsageAggregate>,
            hourlyBuckets: List<HourlyActivityBucket>,
            longSessions: List<AppUsageSession>,
            switchBursts: List<AppSwitchBurst>,
            comparison: PeriodComparison?,
            range: TimeRange
        ): List<ArchaeologistInsight> {
            val out = mutableListOf<ArchaeologistInsight>()
            if (!usageAccessGranted) {
                out += ArchaeologistInsight(
                    id = "usage_access_off",
                    title = "Usage Access is off",
                    detail = if (totalMs > 0L) {
                        "Showing only Kairos-local Study and Distraction Monitor records. Grant optional Usage Access for full device app timelines."
                    } else {
                        "No Kairos-local records for ${range.label}. Grant optional Usage Access in Android Settings to build a device activity timeline."
                    },
                    severity = InsightSeverity.INFO,
                    actionLabel = "Usage Access Settings",
                    actionTarget = InsightActionTarget.USAGE_ACCESS_SETTINGS
                )
            }

            if (totalMs <= 0L) {
                out += ArchaeologistInsight(
                    id = "empty_history",
                    title = "No recorded activity for ${range.label}",
                    detail = "Kairos only reports observed usage and completed study sessions. Start a focus timer or choose another date range.",
                    severity = InsightSeverity.INFO,
                    actionLabel = "Open Study Timer",
                    actionTarget = InsightActionTarget.STUDY_TIMER
                )
                return out
            }

            topApps.firstOrNull()?.let { top ->
                out += ArchaeologistInsight(
                    id = "top_app",
                    title = "${top.appLabel} leads ${range.label}",
                    detail = "${formatDurationHuman(top.totalMs)} (${top.sharePercent.toInt()}% of recorded time across ${top.sessionCount} session(s)).",
                    severity = if (top.categoryEstimate == UsageCategoryEstimate.DISTRACTION_ESTIMATE) InsightSeverity.WATCH else InsightSeverity.INFO,
                    actionLabel = if (top.categoryEstimate == UsageCategoryEstimate.DISTRACTION_ESTIMATE) "Block or Limit Apps" else "Open Analytics",
                    actionTarget = if (top.categoryEstimate == UsageCategoryEstimate.DISTRACTION_ESTIMATE) InsightActionTarget.APP_BLOCKING else InsightActionTarget.ANALYTICS
                )
            }

            val peakHour = hourlyBuckets.maxByOrNull { it.totalMs }?.takeIf { it.totalMs > 0L }
            if (peakHour != null) {
                val windowLabel = "%02d:00–%02d:00".format(Locale.US, peakHour.hour, (peakHour.hour + 1) % 24)
                out += ArchaeologistInsight(
                    id = "peak_hour",
                    title = "Peak activity around $windowLabel",
                    detail = "${formatDurationHuman(peakHour.totalMs)} occurred in this hour. Consider scheduling deep study blocks away from heavy distraction hours.",
                    severity = InsightSeverity.INFO,
                    actionLabel = "Open Daily Planner",
                    actionTarget = InsightActionTarget.DAILY_PLANNER
                )
            }

            if (switchBursts.isNotEmpty()) {
                val maxBurst = switchBursts.maxByOrNull { it.switchCount }!!
                out += ArchaeologistInsight(
                    id = "switch_bursts",
                    title = "${switchBursts.size} rapid app-switching burst(s) detected",
                    detail = "Up to ${maxBurst.switchCount} switches inside 5 minutes (${maxBurst.involvedApps.take(3).joinToString(", ")}). A short Focus session can reduce context switching.",
                    severity = InsightSeverity.WATCH,
                    actionLabel = "Open Study Companion",
                    actionTarget = InsightActionTarget.STUDY_COMPANION
                )
            }

            if (distractionMs > 0L) {
                val distShare = ((distractionMs * 100f) / totalMs.toFloat()).toInt()
                val focusShare = ((focusMs * 100f) / totalMs.toFloat()).toInt()
                out += ArchaeologistInsight(
                    id = "focus_vs_distraction_est",
                    title = "Estimated distraction share: $distShare%",
                    detail = "Estimate only (based on app categories and your blocked/tracked list): ${formatDurationHuman(focusMs)} focus ($focusShare%) vs ${formatDurationHuman(distractionMs)} distraction.",
                    severity = if (distShare >= 40) InsightSeverity.WATCH else InsightSeverity.POSITIVE,
                    actionLabel = "App Blocking",
                    actionTarget = InsightActionTarget.APP_BLOCKING,
                    isEstimate = true
                )
            }

            if (longSessions.isNotEmpty()) {
                val longest = longSessions.maxByOrNull { it.durationMs }!!
                out += ArchaeologistInsight(
                    id = "long_sessions",
                    title = "${longSessions.size} long session(s) (20m+)",
                    detail = "Longest: ${longest.appLabel} for ${formatDurationHuman(longest.durationMs)}. Consider short breaks to keep retention sharp.",
                    severity = InsightSeverity.INFO,
                    actionLabel = "Study Timer",
                    actionTarget = InsightActionTarget.STUDY_TIMER
                )
            }

            if (comparison != null && comparison.previousPeriodMs > 0L) {
                val deltaAbs = formatDurationHuman(abs(comparison.deltaMs))
                val pctStr = comparison.deltaPercent?.let { " (${abs(it).toInt()}%)" }.orEmpty()
                val direction = when {
                    comparison.deltaMs > 0L -> "up $deltaAbs$pctStr"
                    comparison.deltaMs < 0L -> "down $deltaAbs$pctStr"
                    else -> "unchanged"
                }
                out += ArchaeologistInsight(
                    id = "period_comparison",
                    title = "Usage is $direction vs previous period",
                    detail = "Current: ${formatDurationHuman(comparison.currentPeriodMs)} vs previous: ${formatDurationHuman(comparison.previousPeriodMs)}.",
                    severity = if (comparison.deltaMs < 0L) InsightSeverity.POSITIVE else InsightSeverity.INFO
                )
            }

            return out
        }

        private fun distributeAcrossHours(
            startMs: Long,
            endMs: Long,
            totalDurationMs: Long,
            buckets: LongArray,
            cal: Calendar
        ) {
            if (totalDurationMs <= 0L) return
            val effectiveEnd = maxOf(startMs + 1L, minOf(endMs, startMs + totalDurationMs))
            var cursor = startMs
            var remaining = totalDurationMs
            while (cursor < effectiveEnd && remaining > 0L) {
                cal.timeInMillis = cursor
                val hour = cal.get(Calendar.HOUR_OF_DAY)
                cal.set(Calendar.MINUTE, 0)
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
                cal.add(Calendar.HOUR_OF_DAY, 1)
                val nextHourStart = cal.timeInMillis
                val chunk = minOf(effectiveEnd - cursor, nextHourStart - cursor, remaining)
                if (chunk <= 0L) break
                buckets[hour] += chunk
                cursor += chunk
                remaining -= chunk
            }
        }

        fun formatDurationHuman(ms: Long): String {
            val totalSec = (ms / 1_000L).coerceAtLeast(0L)
            val h = totalSec / 3_600L
            val m = (totalSec % 3_600L) / 60L
            val s = totalSec % 60L
            return when {
                h > 0L && m > 0L -> "${h}h ${m}m"
                h > 0L -> "${h}h"
                m > 0L -> "${m}m"
                else -> "${s}s"
            }
        }

        fun startOfDayMs(timestampMs: Long): Long = Calendar.getInstance().apply {
            timeInMillis = timestampMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        fun endOfDayMs(timestampMs: Long): Long = startOfDayMs(timestampMs) + DAY_MS - 1L
    }
}
