package com.kairos.agent.skills

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import com.kairos.agent.brain.ScreenAgentLoop
import com.kairos.agent.core.DebugLog
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

data class InstalledAppInfo(
    val packageName: String,
    val label: String
)

enum class BlockingProfile(val label: String, val summary: String) {
    CUSTOM("Custom", "Your manual blocked apps & rules"),
    EXAM("Exam Mode", "Strict immediate block • 0 temp unlocks"),
    READING("Reading Mode", "Blocks social/video • allows docs & browser"),
    CHILL("Chill Mode", "Tracks distraction stats only (no hard block)")
}

data class LockdownConfig(
    val blockerPackage: String = "",
    val lockdownUri: String = LockdownPolicyEngine.DEFAULT_LOCKDOWN_URI,
    val unlockUri: String = LockdownPolicyEngine.DEFAULT_UNLOCK_URI,
    val studyWindows: String = "",
    val blockedPackages: Set<String> = emptySet(),
    val moviePackages: Set<String> = LockdownPolicyEngine.DEFAULT_MOVIE_PACKAGES,
    val blockedKeywords: Set<String> = emptySet(),
    val blockedDomains: Set<String> = emptySet(),
    val mediaDailyLimitMinutes: Int = 60,
    val lockdownCooldownSeconds: Int = 300,
    val pinSha256: String = "",
    val immediateBlockEnabled: Boolean = false,
    val defaultTempUnlockMinutes: Int = 5,
    val blockingProfile: BlockingProfile = BlockingProfile.CUSTOM,
    val dailyTempUnlockLimit: Int = 2,
    val impulseWaitSeconds: Int = 15
)

enum class PolicyAction {
    ALLOW,
    KICK_TAMPER,
    KICK_MOVIE,
    KICK_BLOCKED_APP,
    KICK_QUOTA,
    KICK_CONTENT
}

data class PolicyDecision(
    val action: PolicyAction,
    val packageName: String,
    val reason: String,
    val coachingLine: String = "",
    val strikes: Int = 0
)

/**
 * Hardened lockdown, tamper protection, Mom-comms unconditional exemption, per-app media quotas,
 * normalized `<untrusted_screen_text>` keyword/domain checks (no continuous video-frame/clothing ML),
 * capped `violation_log`, and Accessibility crash-burst auto-disarm.
 *
 * Uses an in-memory volatile cache backed by SharedPreferences and async single-thread persistence
 * so `AccessibilityService.onAccessibilityEvent()` NEVER blocks the main thread on disk I/O or JSON parsing.
 */
object LockdownPolicyEngine {
    const val KAIROS_PKG = "com.kairos.mggzbg"
    const val DEFAULT_LOCKDOWN_URI = "kairos://lockdown"
    const val DEFAULT_UNLOCK_URI = "kairos://unlock"

    private const val PREFS_NAME = "kairos_lockdown_policy"
    private const val KEY_BLOCKER_PKG = "blocker_package"
    private const val KEY_LOCKDOWN_URI = "lockdown_uri"
    private const val KEY_UNLOCK_URI = "unlock_uri"
    private const val KEY_STUDY_WINDOWS = "study_windows"
    private const val KEY_BLOCKED_PKGS = "blocked_packages"
    private const val KEY_MOVIE_PKGS = "movie_packages"
    private const val KEY_BLOCKED_KEYWORDS = "blocked_keywords"
    private const val KEY_BLOCKED_DOMAINS = "blocked_domains"
    private const val KEY_MEDIA_LIMIT_MIN = "media_daily_limit_minutes"
    private const val KEY_COOLDOWN_SEC = "lockdown_cooldown_seconds"
    private const val KEY_PIN_SHA256 = "pin_sha256"
    private const val KEY_IMMEDIATE_BLOCK = "immediate_block_enabled"
    private const val KEY_TEMP_UNLOCK_MIN = "default_temp_unlock_minutes"
    private const val KEY_BLOCKING_PROFILE = "blocking_profile"
    private const val KEY_DAILY_UNLOCK_LIMIT = "daily_temp_unlock_limit"
    private const val KEY_IMPULSE_WAIT_SEC = "impulse_wait_seconds"
    private const val KEY_UNLOCK_TOKENS_DAY = "unlock_tokens_day"
    private const val KEY_UNLOCK_TOKENS_USED = "unlock_tokens_used"

    private const val KEY_LOCKDOWN_ACTIVE = "lockdown_active"
    private const val KEY_LOCKDOWN_STARTED_MS = "lockdown_started_at_ms"
    private const val KEY_TAMPER_ATTEMPTS = "tamper_attempts"
    private const val KEY_STRIKE_COUNT = "strike_count"
    private const val KEY_MEDIA_DAY = "media_usage_day"
    private const val KEY_MEDIA_USED_BY_PKG = "media_used_by_pkg"
    private const val KEY_VIOLATION_LOG = "violation_log"
    private const val KEY_A11Y_CRASH_TIMESTAMPS = "a11y_crash_ts"
    private const val KEY_TEMP_UNLOCK_UNTIL_MS = "temp_unlock_until_ms"
    private const val KEY_OVERRIDE_LOG = "emergency_override_log"

    private const val MAX_VIOLATION_LOG_ENTRIES = 50
    private const val A11Y_CRASH_WINDOW_MS = 15_000L
    private const val A11Y_CRASH_THRESHOLD = 3
    private const val INSTALLED_APPS_CACHE_TTL_MS = 60_000L

    val DEFAULT_MOVIE_PACKAGES = setOf(
        "com.netflix.mediaclient",
        "com.amazon.avod.thirdpartyclient",
        "in.startv.hotstar",
        "org.videolan.vlc",
        "com.mxtech.videoplayer.ad",
        "com.google.android.videos"
    )

    private val CORE_MOM_COMMS_ALLOWLIST = setOf(
        KAIROS_PKG,
        "com.whatsapp",
        "com.whatsapp.w4b",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.android.incallui",
        "com.android.server.telecom",
        "com.android.phone",
        "com.miui.phone",
        "com.android.contacts"
    )

    private val SETTINGS_PACKAGES = setOf(
        "com.android.settings",
        "com.miui.securitycenter",
        "com.google.android.packageinstaller"
    )

    private val TAMPER_TOKENS = listOf(
        "kairos",
        KAIROS_PKG,
        "force stop",
        "uninstall",
        "clear storage",
        "clear data",
        "accessibility",
        "disable"
    )

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "KairosLockdownIO").apply { isDaemon = true }
    }

    @Volatile private var cacheLoadedForAppPkg: String = ""
    @Volatile private var cachedConfig: LockdownConfig? = null
    @Volatile private var cachedLockdownActive: Boolean = false
    @Volatile private var cachedLockdownStartedMs: Long = 0L
    @Volatile private var cachedTempUnlockUntilMs: Long = 0L
    @Volatile private var cachedStrikeCount: Int = 0
    @Volatile private var cachedTamperAttempts: Int = 0
    @Volatile private var cachedMediaDay: String = ""
    private val cachedMediaUsedByPkg = ConcurrentHashMap<String, Long>()
    @Volatile private var lastMediaPersistAtMs: Long = 0L

    @Volatile private var cachedInstalledApps: List<InstalledAppInfo>? = null
    @Volatile private var cachedInstalledAppsAtMs: Long = 0L
    private val appLabelCache = ConcurrentHashMap<String, String>()

    @Volatile private var lastObservedPkg: String = ""
    @Volatile private var lastObservedAtMs: Long = 0L
    @Volatile private var studyScreenActive: Boolean = false

    private fun ensureCacheLoaded(context: Context) {
        val appCtx = context.applicationContext
        val key = "${appCtx.packageName}:${System.identityHashCode(appCtx)}"
        if (cachedConfig != null && cacheLoadedForAppPkg == key) return
        synchronized(this) {
            if (cachedConfig != null && cacheLoadedForAppPkg == key) return
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val rawMovies = prefs.getString(KEY_MOVIE_PKGS, null)
            cachedConfig = LockdownConfig(
                blockerPackage = prefs.getString(KEY_BLOCKER_PKG, "").orEmpty().trim(),
                lockdownUri = prefs.getString(KEY_LOCKDOWN_URI, DEFAULT_LOCKDOWN_URI).orEmpty()
                    .ifBlank { DEFAULT_LOCKDOWN_URI }.trim(),
                unlockUri = prefs.getString(KEY_UNLOCK_URI, DEFAULT_UNLOCK_URI).orEmpty()
                    .ifBlank { DEFAULT_UNLOCK_URI }.trim(),
                studyWindows = prefs.getString(KEY_STUDY_WINDOWS, "").orEmpty().trim(),
                blockedPackages = parseCsvSet(prefs.getString(KEY_BLOCKED_PKGS, "")),
                moviePackages = if (rawMovies == null) DEFAULT_MOVIE_PACKAGES else parseCsvSet(rawMovies),
                blockedKeywords = parseCsvSet(prefs.getString(KEY_BLOCKED_KEYWORDS, "")),
                blockedDomains = parseCsvSet(prefs.getString(KEY_BLOCKED_DOMAINS, "")),
                mediaDailyLimitMinutes = prefs.getInt(KEY_MEDIA_LIMIT_MIN, 60).coerceIn(1, 720),
                lockdownCooldownSeconds = prefs.getInt(KEY_COOLDOWN_SEC, 300).coerceIn(0, 3600),
                pinSha256 = prefs.getString(KEY_PIN_SHA256, "").orEmpty().trim().lowercase(Locale.US),
                immediateBlockEnabled = prefs.getBoolean(KEY_IMMEDIATE_BLOCK, false),
                defaultTempUnlockMinutes = prefs.getInt(KEY_TEMP_UNLOCK_MIN, 5).coerceIn(1, 60),
                blockingProfile = runCatching {
                    BlockingProfile.valueOf(prefs.getString(KEY_BLOCKING_PROFILE, BlockingProfile.CUSTOM.name).orEmpty())
                }.getOrDefault(BlockingProfile.CUSTOM),
                dailyTempUnlockLimit = prefs.getInt(KEY_DAILY_UNLOCK_LIMIT, 2).coerceIn(0, 20),
                impulseWaitSeconds = prefs.getInt(KEY_IMPULSE_WAIT_SEC, 15).coerceIn(0, 60)
            )
            cachedLockdownActive = prefs.getBoolean(KEY_LOCKDOWN_ACTIVE, false)
            cachedLockdownStartedMs = prefs.getLong(KEY_LOCKDOWN_STARTED_MS, 0L)
            cachedTempUnlockUntilMs = prefs.getLong(KEY_TEMP_UNLOCK_UNTIL_MS, 0L)
            cachedStrikeCount = prefs.getInt(KEY_STRIKE_COUNT, 0)
            cachedTamperAttempts = prefs.getInt(KEY_TAMPER_ATTEMPTS, 0)
            cachedMediaDay = prefs.getString(KEY_MEDIA_DAY, "").orEmpty()
            cachedMediaUsedByPkg.clear()
            val rawMediaJson = prefs.getString(KEY_MEDIA_USED_BY_PKG, "{}") ?: "{}"
            val obj = runCatching { JSONObject(rawMediaJson) }.getOrDefault(JSONObject())
            obj.keys().forEach { k -> cachedMediaUsedByPkg[k] = obj.optLong(k, 0L) }
            cacheLoadedForAppPkg = key
        }
    }

    /** Forces reload from SharedPreferences (useful in tests or after backup restore). */
    fun invalidateCache() {
        synchronized(this) {
            cachedConfig = null
            cacheLoadedForAppPkg = ""
            cachedInstalledApps = null
            cachedInstalledAppsAtMs = 0L
        }
    }

    fun setStudyScreenActive(active: Boolean) {
        studyScreenActive = active
    }

    fun isStudyScreenActive(): Boolean = studyScreenActive

    fun sha256Hex(raw: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(raw.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun loadConfig(context: Context): LockdownConfig {
        ensureCacheLoaded(context)
        return cachedConfig ?: LockdownConfig()
    }

    fun saveConfig(context: Context, config: LockdownConfig) {
        val normalized = config.copy(
            blockerPackage = config.blockerPackage.trim(),
            lockdownUri = config.lockdownUri.trim().ifBlank { DEFAULT_LOCKDOWN_URI },
            unlockUri = config.unlockUri.trim().ifBlank { DEFAULT_UNLOCK_URI },
            studyWindows = config.studyWindows.trim(),
            blockedPackages = config.blockedPackages.map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }.toSet(),
            moviePackages = config.moviePackages.map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }.toSet(),
            blockedKeywords = config.blockedKeywords.map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }.toSet(),
            blockedDomains = config.blockedDomains.map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }.toSet(),
            mediaDailyLimitMinutes = config.mediaDailyLimitMinutes.coerceIn(1, 720),
            lockdownCooldownSeconds = config.lockdownCooldownSeconds.coerceIn(0, 3600),
            pinSha256 = config.pinSha256.trim().lowercase(Locale.US),
            defaultTempUnlockMinutes = config.defaultTempUnlockMinutes.coerceIn(1, 60),
            dailyTempUnlockLimit = config.dailyTempUnlockLimit.coerceIn(0, 20),
            impulseWaitSeconds = config.impulseWaitSeconds.coerceIn(0, 60)
        )
        ensureCacheLoaded(context)
        cachedConfig = normalized
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_BLOCKER_PKG, normalized.blockerPackage)
            .putString(KEY_LOCKDOWN_URI, normalized.lockdownUri)
            .putString(KEY_UNLOCK_URI, normalized.unlockUri)
            .putString(KEY_STUDY_WINDOWS, normalized.studyWindows)
            .putString(KEY_BLOCKED_PKGS, normalized.blockedPackages.joinToString(","))
            .putString(KEY_MOVIE_PKGS, normalized.moviePackages.joinToString(","))
            .putString(KEY_BLOCKED_KEYWORDS, normalized.blockedKeywords.joinToString(","))
            .putString(KEY_BLOCKED_DOMAINS, normalized.blockedDomains.joinToString(","))
            .putInt(KEY_MEDIA_LIMIT_MIN, normalized.mediaDailyLimitMinutes)
            .putInt(KEY_COOLDOWN_SEC, normalized.lockdownCooldownSeconds)
            .putString(KEY_PIN_SHA256, normalized.pinSha256)
            .putBoolean(KEY_IMMEDIATE_BLOCK, normalized.immediateBlockEnabled)
            .putInt(KEY_TEMP_UNLOCK_MIN, normalized.defaultTempUnlockMinutes)
            .putString(KEY_BLOCKING_PROFILE, normalized.blockingProfile.name)
            .putInt(KEY_DAILY_UNLOCK_LIMIT, normalized.dailyTempUnlockLimit)
            .putInt(KEY_IMPULSE_WAIT_SEC, normalized.impulseWaitSeconds)
            .apply()
    }

    /** Applies a context-aware preset while preserving user's allowlist and PIN. */
    fun applyBlockingProfile(context: Context, profile: BlockingProfile) {
        val cur = loadConfig(context)
        val updated = when (profile) {
            BlockingProfile.EXAM -> cur.copy(
                blockingProfile = profile,
                immediateBlockEnabled = true,
                dailyTempUnlockLimit = 0,
                impulseWaitSeconds = 30
            )
            BlockingProfile.READING -> cur.copy(
                blockingProfile = profile,
                immediateBlockEnabled = true,
                dailyTempUnlockLimit = 2,
                impulseWaitSeconds = 15
            )
            BlockingProfile.CHILL -> cur.copy(
                blockingProfile = profile,
                immediateBlockEnabled = false,
                dailyTempUnlockLimit = 5,
                impulseWaitSeconds = 0
            )
            BlockingProfile.CUSTOM -> cur.copy(blockingProfile = profile)
        }
        saveConfig(context, updated)
    }

    /** Returns remaining daily temporary unlock tokens (Int.MAX_VALUE if unlimited). */
    fun getRemainingTempUnlockTokens(context: Context, nowMs: Long = System.currentTimeMillis()): Int {
        val cfg = loadConfig(context)
        if (cfg.blockingProfile == BlockingProfile.EXAM) return 0
        val limit = cfg.dailyTempUnlockLimit
        if (limit <= 0) return 0
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val today = dayKey(nowMs)
        val used = if (prefs.getString(KEY_UNLOCK_TOKENS_DAY, "") == today) prefs.getInt(KEY_UNLOCK_TOKENS_USED, 0) else 0
        return (limit - used).coerceAtLeast(0)
    }

    fun setPin(context: Context, rawPin: String) {
        val hash = if (rawPin.isBlank()) "" else sha256Hex(rawPin)
        val cur = loadConfig(context)
        cachedConfig = cur.copy(pinSha256 = hash)
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_PIN_SHA256, hash)
            .apply()
    }

    /** Convenience helper to add or remove packages from the persistent block list. */
    fun setBlockedPackages(context: Context, packages: Set<String>) {
        val cfg = loadConfig(context)
        val sanitized = packages
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotEmpty() && !isUnconditionallyAllowed(it, cfg.blockerPackage) }
            .toSet()
        saveConfig(context, cfg.copy(blockedPackages = sanitized))
    }

    fun setPackageBlocked(context: Context, packageName: String, blocked: Boolean): Boolean {
        val cfg = loadConfig(context)
        val pkg = packageName.trim().lowercase(Locale.US)
        if (pkg.isEmpty() || (blocked && isUnconditionallyAllowed(pkg, cfg.blockerPackage))) return false
        val next = cfg.blockedPackages.toMutableSet()
        if (blocked) next.add(pkg) else next.remove(pkg)
        saveConfig(context, cfg.copy(blockedPackages = next))
        return true
    }

    fun setImmediateBlockEnabled(context: Context, enabled: Boolean) {
        val cfg = loadConfig(context)
        saveConfig(context, cfg.copy(immediateBlockEnabled = enabled))
    }

    /**
     * Queries installed launchable apps using Android 11+ least-privilege `<queries>` launcher intent.
     * Call off the main thread (`Dispatchers.IO`). Filters out unconditionally allowed packages.
     */
    fun getInstalledLaunchableApps(context: Context, forceRefresh: Boolean = false): List<InstalledAppInfo> {
        val now = System.currentTimeMillis()
        val existing = cachedInstalledApps
        if (!forceRefresh && existing != null && (now - cachedInstalledAppsAtMs) < INSTALLED_APPS_CACHE_TTL_MS) {
            return existing
        }
        val appCtx = context.applicationContext
        val pm = appCtx.packageManager
        val cfg = loadConfig(appCtx)
        val selfPkg = appCtx.packageName.lowercase(Locale.US)
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(launchIntent, 0) }.getOrDefault(emptyList())
        val dedup = LinkedHashMap<String, InstalledAppInfo>()
        for (ri in resolved) {
            val ai = ri.activityInfo ?: continue
            val pkg = ai.packageName.trim().lowercase(Locale.US)
            if (pkg.isEmpty() || pkg == selfPkg) continue
            if (isUnconditionallyAllowed(pkg, cfg.blockerPackage)) continue
            if (dedup.containsKey(pkg)) continue
            val label = runCatching { ri.loadLabel(pm).toString().trim() }
                .getOrDefault("")
                .ifBlank { pkg.substringAfterLast('.') }
            dedup[pkg] = InstalledAppInfo(packageName = pkg, label = label)
            appLabelCache[pkg] = label
        }
        val sorted = dedup.values.sortedBy { it.label.lowercase(Locale.US) }
        cachedInstalledApps = sorted
        cachedInstalledAppsAtMs = now
        return sorted
    }

    fun resolveAppLabel(context: Context, packageName: String): String {
        val pkg = packageName.trim().lowercase(Locale.US)
        if (pkg.isEmpty()) return "App"
        appLabelCache[pkg]?.let { return it }
        val pm = context.applicationContext.packageManager
        val label = runCatching {
            val ai = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(ai).toString().trim()
        }.getOrDefault("").ifBlank { pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() } }
        appLabelCache[pkg] = label
        return label
    }

    /**
     * Unconditional allowlist (NEVER blocked, kicked, or strike-counted):
     * Kairos, configured blocker package, WhatsApp, and telecom/dialer/incall UI packages.
     */
    fun isUnconditionallyAllowed(packageName: String, blockerPackage: String): Boolean {
        val pkg = packageName.trim().lowercase(Locale.US)
        if (pkg.isEmpty()) return true
        if (pkg in CORE_MOM_COMMS_ALLOWLIST) return true
        if (blockerPackage.isNotBlank() && pkg == blockerPackage.trim().lowercase(Locale.US)) return true
        return pkg.contains(".dialer") || pkg.contains(".incallui") || pkg.contains(".telecom")
    }

    fun isLockdownActive(context: Context): Boolean {
        ensureCacheLoaded(context)
        return cachedLockdownActive
    }

    fun setLockdownActive(context: Context, active: Boolean, nowMs: Long = System.currentTimeMillis()) {
        ensureCacheLoaded(context)
        cachedLockdownActive = active
        cachedLockdownStartedMs = if (active) nowMs else 0L
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_LOCKDOWN_ACTIVE, active)
            .putLong(KEY_LOCKDOWN_STARTED_MS, cachedLockdownStartedMs)
            .apply()
    }

    fun isInStudyWindow(studyWindows: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val raw = studyWindows.trim()
        if (raw.isEmpty()) return false
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return raw.split(",").any { slot ->
            val parts = slot.trim().split("-")
            if (parts.size != 2) return@any false
            val start = parseMinuteOfDay(parts[0]) ?: return@any false
            val end = parseMinuteOfDay(parts[1]) ?: return@any false
            if (start <= end) nowMin in start..end else (nowMin >= start || nowMin <= end)
        }
    }

    fun getTempUnlockRemainingSeconds(context: Context, nowMs: Long = System.currentTimeMillis()): Long {
        ensureCacheLoaded(context)
        val untilMs = cachedTempUnlockUntilMs
        if (untilMs <= nowMs) return 0L
        return ((untilMs - nowMs) / 1000L).coerceAtLeast(0L)
    }

    /** Temporarily unlocks blocking for `minutes` (1..60); enforces Exam Mode & daily token limits. */
    fun grantTemporaryUnlock(context: Context, minutes: Int, nowMs: Long = System.currentTimeMillis()): Long {
        ensureCacheLoaded(context)
        val remainingTokens = getRemainingTempUnlockTokens(context, nowMs)
        val cfg = cachedConfig ?: LockdownConfig()
        if (cfg.blockingProfile == BlockingProfile.EXAM || remainingTokens <= 0) {
            recordViolation(context, KAIROS_PKG, "temp_unlock_denied_tokens", isTamper = false, nowMs = nowMs)
            DebugLog.warn("LockdownPolicy", "Temporary unlock denied (profile=${cfg.blockingProfile}, tokens=$remainingTokens)")
            return 0L
        }
        val clamped = minutes.coerceIn(1, 60)
        val untilMs = nowMs + clamped * 60_000L
        cachedTempUnlockUntilMs = untilMs
        val today = dayKey(nowMs)
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val usedToday = if (prefs.getString(KEY_UNLOCK_TOKENS_DAY, "") == today) prefs.getInt(KEY_UNLOCK_TOKENS_USED, 0) else 0
        prefs.edit()
            .putLong(KEY_TEMP_UNLOCK_UNTIL_MS, untilMs)
            .putString(KEY_UNLOCK_TOKENS_DAY, today)
            .putInt(KEY_UNLOCK_TOKENS_USED, usedToday + 1)
            .apply()
        recordViolation(context, KAIROS_PKG, "temp_unlock:${clamped}m", isTamper = false, nowMs = nowMs)
        DebugLog.info("LockdownPolicy", "Temporary unlock granted for ${clamped}m (until $untilMs)")
        return untilMs
    }

    fun clearTemporaryUnlock(context: Context) {
        ensureCacheLoaded(context)
        cachedTempUnlockUntilMs = 0L
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putLong(KEY_TEMP_UNLOCK_UNTIL_MS, 0L)
            .apply()
    }

    /** Audited emergency override: checks PIN when configured, logs reason, and releases lockdown. */
    fun emergencyOverride(
        context: Context,
        reason: String,
        pinInput: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<Boolean, String> {
        val cleanReason = reason.trim().take(200)
        if (cleanReason.length < 3) {
            return false to "Emergency override requires a brief reason (min 3 characters)."
        }
        val cfg = loadConfig(context)
        if (cfg.pinSha256.isNotBlank()) {
            val provided = pinInput?.trim().orEmpty()
            if (provided.isEmpty() || sha256Hex(provided) != cfg.pinSha256) {
                recordViolation(context, KAIROS_PKG, "override_pin_failed", isTamper = true, nowMs = nowMs)
                return false to "Emergency override denied: valid PIN required."
            }
        }
        cachedLockdownActive = false
        cachedLockdownStartedMs = 0L
        cachedTempUnlockUntilMs = 0L
        val nextCfg = cfg.copy(immediateBlockEnabled = false)
        cachedConfig = nextCfg
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_OVERRIDE_LOG, "[]")) }.getOrDefault(JSONArray())
        arr.put(JSONObject().put("ts", nowMs).put("reason", cleanReason))
        val capped = JSONArray()
        val start = (arr.length() - 30).coerceAtLeast(0)
        for (i in start until arr.length()) capped.put(arr.get(i))
        prefs.edit()
            .putBoolean(KEY_LOCKDOWN_ACTIVE, false)
            .putLong(KEY_LOCKDOWN_STARTED_MS, 0L)
            .putLong(KEY_TEMP_UNLOCK_UNTIL_MS, 0L)
            .putBoolean(KEY_IMMEDIATE_BLOCK, false)
            .putString(KEY_OVERRIDE_LOG, capped.toString())
            .apply()
        DebugLog.warn("LockdownPolicy", "AUDITED EMERGENCY OVERRIDE: $cleanReason")
        return true to "Emergency override logged and blocking released."
    }

    fun getOverrideLogJson(context: Context): String =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_OVERRIDE_LOG, "[]").orEmpty()

    fun getBlockedAttemptSummary(context: Context, nowMs: Long = System.currentTimeMillis()): String {
        ensureCacheLoaded(context)
        val active = cachedLockdownActive
        val cfg = cachedConfig ?: LockdownConfig()
        val scheduled = isInStudyWindow(cfg.studyWindows, nowMs)
        val immediate = cfg.immediateBlockEnabled && cfg.blockedPackages.isNotEmpty()
        val tempRemain = if (cachedTempUnlockUntilMs > nowMs) ((cachedTempUnlockUntilMs - nowMs) / 1000L) else 0L
        val strikes = cachedStrikeCount
        val tampers = cachedTamperAttempts
        return buildString {
            append(
                when {
                    tempRemain > 0L -> "Temp unlock (${tempRemain / 60}m ${tempRemain % 60}s left)"
                    active -> "Lockdown ACTIVE"
                    immediate -> "Immediate block ACTIVE"
                    scheduled -> "Study window ACTIVE"
                    else -> "Blocker IDLE"
                }
            )
            append(" • ${cfg.blockedPackages.size} blocked apps • $strikes attempts ($tampers tamper)")
        }
    }

    /** Zero-disk fast path for AccessibilityService and CameraGuard. */
    fun isGuardNeeded(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        ensureCacheLoaded(context)
        val cfg = cachedConfig ?: return false
        if (NightShieldManager.isNightShieldActive(context, nowMs)) return true
        if (cfg.blockingProfile == BlockingProfile.CHILL && !cachedLockdownActive) return false
        if (cachedTempUnlockUntilMs > nowMs) return false
        if (cachedLockdownActive) return true
        if (cfg.immediateBlockEnabled && cfg.blockedPackages.isNotEmpty()) return true
        return isInStudyWindow(cfg.studyWindows, nowMs)
    }

    /** Returns `null` when Stand Down is permitted, or an honest refusal reason during study windows. */
    fun checkStandDownGate(
        context: Context,
        pinInput: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        ensureCacheLoaded(context)
        val cfg = cachedConfig ?: LockdownConfig()
        val activeStudy = isInStudyWindow(cfg.studyWindows, nowMs)
        if (!activeStudy) return null

        val startedMs = cachedLockdownStartedMs
        if (startedMs > 0L && cfg.lockdownCooldownSeconds > 0) {
            val elapsedSec = ((nowMs - startedMs).coerceAtLeast(0L)) / 1000L
            if (elapsedSec < cfg.lockdownCooldownSeconds) {
                val remain = cfg.lockdownCooldownSeconds - elapsedSec
                return "cooldown_active:${remain}s"
            }
        }
        if (cfg.pinSha256.isNotBlank()) {
            val provided = pinInput?.trim().orEmpty()
            if (provided.isEmpty() || sha256Hex(provided) != cfg.pinSha256) {
                return "pin_required"
            }
        }
        return null
    }

    /** Auto-disarms lockdown if Accessibility crashes/restarts > 3 times within 15s (safety escape). */
    fun recordA11yCrashOrRestart(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_A11Y_CRASH_TIMESTAMPS, "[]")) }.getOrDefault(JSONArray())
        val kept = mutableListOf<Long>()
        for (i in 0 until arr.length()) {
            val ts = arr.optLong(i, 0L)
            if (nowMs - ts in 0L..A11Y_CRASH_WINDOW_MS) kept.add(ts)
        }
        kept.add(nowMs)
        val outArr = JSONArray().apply { kept.forEach { put(it) } }
        val autoDisarm = kept.size > A11Y_CRASH_THRESHOLD
        if (autoDisarm) {
            cachedLockdownActive = false
            cachedLockdownStartedMs = 0L
        }
        prefs.edit()
            .putString(KEY_A11Y_CRASH_TIMESTAMPS, outArr.toString())
            .apply {
                if (autoDisarm) {
                    putBoolean(KEY_LOCKDOWN_ACTIVE, false)
                    putLong(KEY_LOCKDOWN_STARTED_MS, 0L)
                }
            }
            .apply()
        if (autoDisarm) {
            DebugLog.warn("LockdownPolicy", "Auto-disarmed lockdown after ${kept.size} A11y restarts in 15s")
        }
        return autoDisarm
    }

    fun getTamperAttempts(context: Context): Int {
        ensureCacheLoaded(context)
        return cachedTamperAttempts
    }

    fun getStrikeCount(context: Context): Int {
        ensureCacheLoaded(context)
        return cachedStrikeCount
    }

    fun getViolationLogJson(context: Context): String =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_VIOLATION_LOG, "[]").orEmpty()

    fun getMediaUsedByPkg(context: Context, nowMs: Long = System.currentTimeMillis()): Map<String, Long> {
        ensureCacheLoaded(context)
        val today = dayKey(nowMs)
        if (cachedMediaDay != today) {
            cachedMediaDay = today
            cachedMediaUsedByPkg.clear()
            val appCtx = context.applicationContext
            ioExecutor.execute {
                appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putString(KEY_MEDIA_DAY, today)
                    .putString(KEY_MEDIA_USED_BY_PKG, "{}")
                    .apply()
            }
            return emptyMap()
        }
        return HashMap(cachedMediaUsedByPkg)
    }

    fun isDnsFilterActive(context: Context): String = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return "UNKNOWN"
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return "OFF"
        if (lp.isPrivateDnsActive) "ON" else "OFF"
    }.getOrDefault("UNKNOWN")

    /**
     * Evaluates an active window (main, split-screen, or PiP) against Mom-comms allowlist,
     * tamper guards, movie reward gate, blocked packages (immediate/scheduled/focus),
     * per-app media quota, and normalized `<untrusted_screen_text>` keyword/domain rules.
     *
     * Fast in-memory check; violation log & media quota writes happen asynchronously off the UI thread.
     */
    fun evaluateWindow(
        context: Context,
        packageName: String,
        visibleText: String,
        nowMs: Long = System.currentTimeMillis()
    ): PolicyDecision {
        ensureCacheLoaded(context)
        val cfg = cachedConfig ?: LockdownConfig()
        val pkg = packageName.trim().lowercase(Locale.US)
        if (isUnconditionallyAllowed(pkg, cfg.blockerPackage) ||
            NightShieldManager.isProtectedPackage(context, pkg)
        ) {
            return PolicyDecision(PolicyAction.ALLOW, pkg, "allowlisted")
        }

        // Personal Movie Protocol independent package grant (NEVER streaming apps!)
        if (PersonalMovieProtocol.isPackageAllowedByMovieProtocol(context, pkg, nowMs)) {
            return PolicyDecision(PolicyAction.ALLOW, pkg, "personal_movie_grant")
        }

        if (cachedTempUnlockUntilMs > nowMs) {
            return PolicyDecision(PolicyAction.ALLOW, pkg, "temp_unlock")
        }

        // Automatic Night Shield curfew (calm protection window, default 9:30 PM -> 5:00 AM)
        val nightShieldActive = NightShieldManager.isNightShieldActive(context, nowMs)
        if (nightShieldActive && (pkg in cfg.blockedPackages || pkg in cfg.moviePackages || pkg in PersonalMovieProtocol.FORBIDDEN_STREAMING_PACKAGES)) {
            val strikes = recordViolation(context, pkg, "night_shield_curfew", isTamper = false, nowMs = nowMs)
            return PolicyDecision(
                action = PolicyAction.KICK_BLOCKED_APP,
                packageName = pkg,
                reason = "night_shield_curfew",
                coachingLine = "Night Shield is active — rest up. Clock, WhatsApp, Phone, and Kairos remain available.",
                strikes = strikes
            )
        }
        val activeLockdown = cachedLockdownActive
        val activeStudy = isInStudyWindow(cfg.studyWindows, nowMs)
        val immediateActive = cfg.immediateBlockEnabled && pkg in cfg.blockedPackages
        if (!activeLockdown && !activeStudy && !immediateActive && !nightShieldActive) {
            return PolicyDecision(PolicyAction.ALLOW, pkg, "inactive")
        }

        // Fast immediate block check before any heavier text scanning
        if (immediateActive && !activeLockdown && !activeStudy) {
            val strikes = recordViolation(context, pkg, "immediate_block", isTamper = false, nowMs = nowMs)
            return PolicyDecision(
                action = PolicyAction.KICK_BLOCKED_APP,
                packageName = pkg,
                reason = "immediate_block",
                coachingLine = "${resolveAppLabel(context, pkg)} is blocked right now. Stay focused!",
                strikes = strikes
            )
        }

        // Track elapsed foreground duration for per-app media quotas (in-memory, debounced flush).
        val today = dayKey(nowMs)
        if (cachedMediaDay != today) {
            cachedMediaDay = today
            cachedMediaUsedByPkg.clear()
        }
        if (pkg == lastObservedPkg && lastObservedAtMs > 0L) {
            val delta = (nowMs - lastObservedAtMs).coerceIn(0L, 60_000L)
            if (pkg in cfg.moviePackages || pkg in cfg.blockedPackages) {
                val updated = (cachedMediaUsedByPkg[pkg] ?: 0L) + delta
                cachedMediaUsedByPkg[pkg] = updated
                if ((nowMs - lastMediaPersistAtMs) >= 15_000L) {
                    lastMediaPersistAtMs = nowMs
                    persistMediaUsageAsync(context, HashMap(cachedMediaUsedByPkg), today)
                }
            }
        }
        lastObservedPkg = pkg
        lastObservedAtMs = nowMs

        val hasTextChecks = visibleText.isNotBlank() &&
            (pkg in SETTINGS_PACKAGES || cfg.blockedKeywords.isNotEmpty() || cfg.blockedDomains.isNotEmpty())
        val safeLower = if (hasTextChecks) {
            val wrappedText = ScreenAgentLoop.wrapScreenText(visibleText.take(2500))
            wrappedText.lines()
                .filterNot { it.startsWith("<untrusted_screen_text>") || it.startsWith("</untrusted_screen_text>") }
                .joinToString(" ")
                .lowercase(Locale.US)
        } else ""

        // 1. Tamper guard (Settings / Security Center / Package Installer targeting Kairos or blocker)
        if (pkg in SETTINGS_PACKAGES && safeLower.isNotEmpty()) {
            val targetsProtected = safeLower.contains(KAIROS_PKG) ||
                safeLower.contains("kairos") ||
                (cfg.blockerPackage.isNotBlank() && safeLower.contains(cfg.blockerPackage.lowercase(Locale.US)))
            val hasTamperAction = TAMPER_TOKENS.any { it in safeLower }
            if (targetsProtected && hasTamperAction) {
                val strikes = recordViolation(context, pkg, "tamper_attempt", isTamper = true, nowMs = nowMs)
                return PolicyDecision(
                    action = PolicyAction.KICK_TAMPER,
                    packageName = pkg,
                    reason = "tamper_blocked",
                    coachingLine = "Settings lock active—stay focused on your study block.",
                    strikes = strikes
                )
            }
        }

        // 2. Movie package reward gate
        if (pkg in cfg.moviePackages && !RewardGateEngine.isMovieWindowActive(context, nowMs)) {
            val strikes = recordViolation(context, pkg, "movie_locked", isTamper = false, nowMs = nowMs)
            return PolicyDecision(
                action = PolicyAction.KICK_MOVIE,
                packageName = pkg,
                reason = "movie_window_locked",
                coachingLine = "Back to problem sets; movie window is locked.",
                strikes = strikes
            )
        }

        // 3. Explicitly blocked packages
        if (pkg in cfg.blockedPackages) {
            val reason = when {
                activeLockdown -> "focus_blocked"
                activeStudy -> "scheduled_block"
                else -> "immediate_block"
            }
            val strikes = recordViolation(context, pkg, reason, isTamper = false, nowMs = nowMs)
            return PolicyDecision(
                action = PolicyAction.KICK_BLOCKED_APP,
                packageName = pkg,
                reason = reason,
                coachingLine = "Back to study — ${resolveAppLabel(context, pkg)} is locked right now.",
                strikes = strikes
            )
        }

        // 4. Per-app media daily quota
        val limitMs = cfg.mediaDailyLimitMinutes * 60_000L
        val usedMs = cachedMediaUsedByPkg[pkg] ?: 0L
        if (pkg in cfg.moviePackages && usedMs >= limitMs) {
            val strikes = recordViolation(context, pkg, "media_quota_exceeded", isTamper = false, nowMs = nowMs)
            return PolicyDecision(
                action = PolicyAction.KICK_QUOTA,
                packageName = pkg,
                reason = "media_quota_exceeded",
                coachingLine = "Daily media limit reached—back to study.",
                strikes = strikes
            )
        }

        // 5. Normalized keyword / domain check inside <untrusted_screen_text>
        if (safeLower.isNotEmpty()) {
            val hitKeyword = cfg.blockedKeywords.firstOrNull { kw -> kw.isNotBlank() && safeLower.contains(kw) }
            val hitDomain = cfg.blockedDomains.firstOrNull { dom -> dom.isNotBlank() && safeLower.contains(dom) }
            if (hitKeyword != null || hitDomain != null) {
                val why = if (hitDomain != null) "domain:$hitDomain" else "keyword:$hitKeyword"
                val strikes = recordViolation(context, pkg, why, isTamper = false, nowMs = nowMs)
                return PolicyDecision(
                    action = PolicyAction.KICK_CONTENT,
                    packageName = pkg,
                    reason = why,
                    coachingLine = "Restricted content blocked—back to problem sets.",
                    strikes = strikes
                )
            }
        }

        return PolicyDecision(PolicyAction.ALLOW, pkg, "ok")
    }

    private fun recordViolation(
        context: Context,
        pkg: String,
        reason: String,
        isTamper: Boolean,
        nowMs: Long
    ): Int {
        ensureCacheLoaded(context)
        val strikes = cachedStrikeCount + 1
        val tampers = cachedTamperAttempts + if (isTamper) 1 else 0
        cachedStrikeCount = strikes
        cachedTamperAttempts = tampers
        val appCtx = context.applicationContext
        ioExecutor.execute {
            runCatching {
                val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val arr = runCatching { JSONArray(prefs.getString(KEY_VIOLATION_LOG, "[]")) }.getOrDefault(JSONArray())
                arr.put(
                    JSONObject()
                        .put("ts", nowMs)
                        .put("pkg", pkg)
                        .put("reason", reason)
                        .put("strikes", strikes)
                )
                val capped = JSONArray()
                val startIdx = (arr.length() - MAX_VIOLATION_LOG_ENTRIES).coerceAtLeast(0)
                for (i in startIdx until arr.length()) capped.put(arr.get(i))
                prefs.edit()
                    .putInt(KEY_STRIKE_COUNT, strikes)
                    .putInt(KEY_TAMPER_ATTEMPTS, tampers)
                    .putString(KEY_VIOLATION_LOG, capped.toString())
                    .apply()
            }
        }
        DebugLog.warn("LockdownPolicy", "Violation pkg=$pkg reason=$reason strikes=$strikes tamper=$tampers")
        return strikes
    }

    private fun persistMediaUsageAsync(context: Context, map: Map<String, Long>, today: String) {
        val appCtx = context.applicationContext
        ioExecutor.execute {
            runCatching {
                val obj = JSONObject()
                map.forEach { (k, v) -> obj.put(k, v) }
                appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putString(KEY_MEDIA_DAY, today)
                    .putString(KEY_MEDIA_USED_BY_PKG, obj.toString())
                    .apply()
            }
        }
    }

    private fun parseCsvSet(raw: String?): Set<String> = raw.orEmpty()
        .split(",", "\n")
        .map { it.trim().lowercase(Locale.US) }
        .filter { it.isNotEmpty() }
        .toSet()

    private fun parseMinuteOfDay(hhmm: String): Int? {
        val parts = hhmm.trim().split(":")
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        return h * 60 + m
    }

    private fun dayKey(nowMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))
}
