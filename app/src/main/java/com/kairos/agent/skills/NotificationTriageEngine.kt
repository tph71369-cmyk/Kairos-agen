package com.kairos.agent.skills

import android.content.Context
import com.kairos.agent.tasks.DailyTask
import com.kairos.agent.tasks.TaskPriority
import com.kairos.agent.tasks.TaskRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class TriagedPriority(val label: String) {
    URGENT("Urgent"),
    NORMAL("Normal"),
    LOW("Low")
}

data class NotificationTriageRuleConfig(
    val enabled: Boolean = true,
    val deferSocial: Boolean = true,
    val deferPromotions: Boolean = true,
    val autoSummarize: Boolean = true,
    val alwaysAllowKeywords: Set<String> = NotificationTriageEngine.DEFAULT_ALWAYS_ALLOW_KEYWORDS
)

data class TriagedNotification(
    val packageName: String,
    val title: String,
    val text: String,
    val tsMs: Long = System.currentTimeMillis(),
    val appLabel: String = "",
    val priority: TriagedPriority = TriagedPriority.NORMAL,
    val convertedToTaskId: String? = null
)

/**
 * Holds low-priority notifications into a persistent post-study digest during focus sessions.
 * Calls, WhatsApp, Mom-Comms, Clock/Alarms, and Kairos itself are unconditionally exempt.
 *
 * Uses its own dedicated SharedPreferences store (`kairos_notification_triage`) without
 * migrating or modifying any existing SharedPreferences files.
 */
object NotificationTriageEngine {
    const val PREFS_NAME = "kairos_notification_triage"
    private const val KEY_CONFIG = "config_v1"
    private const val KEY_DIGEST = "digest_v1"
    private const val MAX_DIGEST = 50
    private const val REMINDER_OFFSET_MS = 60L * 60L * 1000L

    val DEFAULT_ALWAYS_ALLOW_KEYWORDS = setOf(
        "otp", "verification", "emergency", "exam", "deadline", "mom", "dad", "hospital"
    )

    private val SOCIAL_PACKAGE_HINTS = listOf(
        "instagram", "facebook", "snapchat", "twitter", "x.android", "reddit",
        "tiktok", "musically", "pinterest", "tumblr", "threads", "discord", "telegram"
    )

    private val URGENT_KEYWORDS = listOf(
        "urgent", "emergency", "deadline", "exam", "otp", "verification",
        "missed call", "due today", "due tonight", "hospital", "alert", "assignment due"
    )

    private val PROMO_KEYWORDS = listOf(
        "sale", "discount", "offer", "promo", "coupon", "deal", "cashback",
        "newsletter", "liked your", "started following", "commented on",
        "trending", "new reel", "short video", "digest", "unsubscribe", "flash sale"
    )

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _config = MutableStateFlow(NotificationTriageRuleConfig())
    val config: StateFlow<NotificationTriageRuleConfig> = _config.asStateFlow()

    private val _digest = MutableStateFlow<List<TriagedNotification>>(emptyList())
    val digest: StateFlow<List<TriagedNotification>> = _digest.asStateFlow()

    @Volatile
    private var loadedFromPrefs = false

    fun load(context: Context) {
        if (loadedFromPrefs) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val parsedConfig = prefs.getString(KEY_CONFIG, null)?.let { parseConfig(it) } ?: NotificationTriageRuleConfig()
        val parsedDigest = prefs.getString(KEY_DIGEST, null)?.let { parseDigest(it) } ?: emptyList()
        _config.value = parsedConfig
        _enabled.value = parsedConfig.enabled
        _digest.value = parsedDigest.take(MAX_DIGEST)
        loadedFromPrefs = true
    }

    fun invalidateCache() {
        loadedFromPrefs = false
        _config.value = NotificationTriageRuleConfig()
        _enabled.value = true
        _digest.value = emptyList()
    }

    fun setEnabled(on: Boolean) {
        val next = _config.value.copy(enabled = on)
        _config.value = next
        _enabled.value = on
    }

    fun setEnabled(context: Context, on: Boolean) {
        load(context)
        updateConfig(context, _config.value.copy(enabled = on))
    }

    fun updateConfig(context: Context, newConfig: NotificationTriageRuleConfig) {
        load(context)
        val cleaned = newConfig.copy(
            alwaysAllowKeywords = newConfig.alwaysAllowKeywords
                .map { it.trim().lowercase(Locale.US) }
                .filter { it.isNotEmpty() }
                .toSet()
        )
        _config.value = cleaned
        _enabled.value = cleaned.enabled
        persist(context)
    }

    /**
     * Backward-compatible in-memory overload preserved for existing callers and tests.
     */
    fun shouldDefer(
        packageName: String,
        isFocusActive: Boolean,
        blockerPackage: String = "",
        nowMs: Long = System.currentTimeMillis(),
        title: String = "",
        text: String = ""
    ): Boolean = evaluateAndRecord(
        context = null,
        packageName = packageName,
        isFocusActive = isFocusActive,
        blockerPackage = blockerPackage,
        nowMs = nowMs,
        title = title,
        text = text,
        appLabel = ""
    )

    /**
     * Persistent overload used by NotificationHub so deferred previews survive process restarts.
     */
    fun shouldDefer(
        context: Context,
        packageName: String,
        isFocusActive: Boolean,
        blockerPackage: String = "",
        nowMs: Long = System.currentTimeMillis(),
        title: String = "",
        text: String = "",
        appLabel: String = ""
    ): Boolean {
        load(context)
        return evaluateAndRecord(
            context = context,
            packageName = packageName,
            isFocusActive = isFocusActive,
            blockerPackage = blockerPackage,
            nowMs = nowMs,
            title = title,
            text = text,
            appLabel = appLabel
        )
    }

    fun classifyPriority(title: String, text: String, packageName: String = ""): TriagedPriority {
        val combined = "$title $text".lowercase(Locale.US)
        if (URGENT_KEYWORDS.any { combined.contains(it) }) return TriagedPriority.URGENT
        if (PROMO_KEYWORDS.any { combined.contains(it) }) return TriagedPriority.LOW
        val pkg = packageName.lowercase(Locale.US)
        if (SOCIAL_PACKAGE_HINTS.any { pkg.contains(it) }) return TriagedPriority.LOW
        return TriagedPriority.NORMAL
    }

    fun buildDigestSummary(items: List<TriagedNotification> = _digest.value): String {
        if (items.isEmpty()) return "No notifications held in the digest."
        val urgentItems = items.filter { it.priority == TriagedPriority.URGENT }
        val grouped = items
            .groupBy { it.appLabel.ifBlank { readableAppFallback(it.packageName) } }
            .entries
            .sortedByDescending { it.value.size }
            .take(4)
            .joinToString(", ") { "${it.key} (${it.value.size})" }

        val header = if (urgentItems.isNotEmpty()) {
            "${items.size} held (${urgentItems.size} urgent) · $grouped."
        } else {
            "${items.size} held · $grouped."
        }

        val topUrgent = urgentItems.firstOrNull()?.let { u ->
            val snippet = u.title.ifBlank { u.text }.take(50)
            if (snippet.isNotBlank()) " Priority: $snippet." else ""
        }.orEmpty()
        return header + topUrgent
    }

    /**
     * Converts a held notification preview into a real [DailyTask] in [TaskRepository].
     * Calling it twice on the same notification returns the existing task instead of duplicating.
     */
    fun convertToReminder(
        context: Context,
        item: TriagedNotification,
        nowMs: Long = System.currentTimeMillis()
    ): DailyTask {
        load(context)
        val repo = TaskRepository.getInstance(context)
        val existingId = _digest.value.firstOrNull { isSameItem(it, item) }?.convertedToTaskId
        if (!existingId.isNullOrBlank()) {
            repo.tasks.value.firstOrNull { it.id == existingId }?.let { return it }
        }

        val appName = item.appLabel.ifBlank { readableAppFallback(item.packageName) }
        val headline = item.title.ifBlank { item.text }.trim().take(110).ifBlank { "Follow up" }
        val taskTitle = "Follow up ($appName): $headline".take(150)
        val taskNotes = buildString {
            append("From notification preview ($appName)")
            if (item.text.isNotBlank()) {
                append("\n")
                append(item.text.take(400))
            }
        }
        val mappedPriority = when (item.priority) {
            TriagedPriority.URGENT -> TaskPriority.URGENT
            TriagedPriority.NORMAL -> TaskPriority.MEDIUM
            TriagedPriority.LOW -> TaskPriority.LOW
        }

        val created = repo.addTask(
            title = taskTitle,
            notes = taskNotes,
            priority = mappedPriority,
            dueAtMs = nowMs + REMINDER_OFFSET_MS,
            reminderAtMs = nowMs + REMINDER_OFFSET_MS,
            estimatedMinutes = 10,
            nowMs = nowMs
        )

        _digest.value = _digest.value.map { entry ->
            if (isSameItem(entry, item)) entry.copy(convertedToTaskId = created.id) else entry
        }
        persist(context)
        return created
    }

    fun removeItem(context: Context, item: TriagedNotification) {
        load(context)
        _digest.value = _digest.value.filterNot { isSameItem(it, item) }
        persist(context)
    }

    fun consumeDigest(): List<TriagedNotification> {
        val out = _digest.value
        _digest.value = emptyList()
        return out
    }

    fun consumeDigest(context: Context): List<TriagedNotification> {
        load(context)
        val out = _digest.value
        _digest.value = emptyList()
        persist(context)
        return out
    }

    fun clear() {
        _digest.value = emptyList()
    }

    fun clear(context: Context) {
        load(context)
        _digest.value = emptyList()
        persist(context)
    }

    fun exportJson(context: Context): JSONObject {
        load(context)
        return JSONObject().apply {
            put("config", encodeConfig(_config.value))
            put("digest", encodeDigest(_digest.value))
        }
    }

    fun importJson(context: Context, obj: JSONObject) {
        val importedConfig = obj.optJSONObject("config")?.let { decodeConfig(it) }
            ?: NotificationTriageRuleConfig()
        val importedDigest = obj.optJSONArray("digest")?.let { decodeDigest(it) }
            ?: emptyList()
        _config.value = importedConfig
        _enabled.value = importedConfig.enabled
        _digest.value = importedDigest.take(MAX_DIGEST)
        loadedFromPrefs = true
        persist(context)
    }

    fun hasPersistedData(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.contains(KEY_CONFIG) || prefs.contains(KEY_DIGEST)
    }

    private fun evaluateAndRecord(
        context: Context?,
        packageName: String,
        isFocusActive: Boolean,
        blockerPackage: String,
        nowMs: Long,
        title: String,
        text: String,
        appLabel: String
    ): Boolean {
        val cfg = _config.value
        if (!cfg.enabled || !_enabled.value || !isFocusActive) return false
        if (LockdownPolicyEngine.isUnconditionallyAllowed(packageName, blockerPackage)) return false
        val pkg = packageName.lowercase(Locale.US)
        if (pkg.contains("alarm") || pkg.contains("clock") || pkg.contains("deskclock")) return false

        val combined = "$title $text".lowercase(Locale.US)
        // Only apply keyword bypass when the notification text actually contains one of the user keywords.
        if (title.isNotBlank() || text.isNotBlank()) {
            if (cfg.alwaysAllowKeywords.any { kw -> kw.isNotBlank() && combined.contains(kw) }) {
                return false
            }
        }

        val isSocial = SOCIAL_PACKAGE_HINTS.any { pkg.contains(it) }
        val isPromo = PROMO_KEYWORDS.any { combined.contains(it) }
        if (isSocial && !cfg.deferSocial) return false
        if (isPromo && !cfg.deferPromotions) return false

        if (title.isNotBlank() || text.isNotBlank()) {
            val priority = classifyPriority(title, text, packageName)
            val entry = TriagedNotification(
                packageName = packageName,
                title = title.take(80),
                text = text.take(160),
                tsMs = nowMs,
                appLabel = appLabel.trim().take(48),
                priority = priority
            )
            _digest.value = (listOf(entry) + _digest.value).take(MAX_DIGEST)
            if (context != null) persist(context)
        }
        return true
    }

    private fun isSameItem(a: TriagedNotification, b: TriagedNotification): Boolean =
        a.tsMs == b.tsMs && a.packageName == b.packageName && a.title == b.title

    private fun readableAppFallback(packageName: String): String {
        val clean = packageName.trim()
        if (clean.isEmpty()) return "App"
        val seg = clean.substringAfterLast('.').ifBlank { clean }
        return seg.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
    }

    private fun persist(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_CONFIG, encodeConfig(_config.value).toString())
            .putString(KEY_DIGEST, encodeDigest(_digest.value).toString())
            .apply()
    }

    private fun encodeConfig(cfg: NotificationTriageRuleConfig): JSONObject = JSONObject().apply {
        put("enabled", cfg.enabled)
        put("deferSocial", cfg.deferSocial)
        put("deferPromotions", cfg.deferPromotions)
        put("autoSummarize", cfg.autoSummarize)
        put("alwaysAllowKeywords", JSONArray(cfg.alwaysAllowKeywords.sorted()))
    }

    private fun decodeConfig(obj: JSONObject): NotificationTriageRuleConfig {
        val kwArr = obj.optJSONArray("alwaysAllowKeywords")
        val kws = if (kwArr != null) {
            buildSet {
                for (i in 0 until kwArr.length()) {
                    val v = kwArr.optString(i).trim().lowercase(Locale.US)
                    if (v.isNotEmpty()) add(v)
                }
            }
        } else {
            DEFAULT_ALWAYS_ALLOW_KEYWORDS
        }
        return NotificationTriageRuleConfig(
            enabled = obj.optBoolean("enabled", true),
            deferSocial = obj.optBoolean("deferSocial", true),
            deferPromotions = obj.optBoolean("deferPromotions", true),
            autoSummarize = obj.optBoolean("autoSummarize", true),
            alwaysAllowKeywords = kws
        )
    }

    private fun parseConfig(raw: String): NotificationTriageRuleConfig? =
        runCatching { decodeConfig(JSONObject(raw)) }.getOrNull()

    private fun encodeDigest(items: List<TriagedNotification>): JSONArray = JSONArray().apply {
        items.take(MAX_DIGEST).forEach { n ->
            put(
                JSONObject().apply {
                    put("packageName", n.packageName)
                    put("title", n.title)
                    put("text", n.text)
                    put("tsMs", n.tsMs)
                    put("appLabel", n.appLabel)
                    put("priority", n.priority.name)
                    if (!n.convertedToTaskId.isNullOrBlank()) {
                        put("convertedToTaskId", n.convertedToTaskId)
                    }
                }
            )
        }
    }

    private fun decodeDigest(arr: JSONArray): List<TriagedNotification> = buildList {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val pkg = o.optString("packageName")
            val prio = runCatching {
                TriagedPriority.valueOf(o.optString("priority", TriagedPriority.NORMAL.name))
            }.getOrDefault(TriagedPriority.NORMAL)
            val taskId = o.optString("convertedToTaskId").takeIf { it.isNotBlank() }
            add(
                TriagedNotification(
                    packageName = pkg,
                    title = o.optString("title"),
                    text = o.optString("text"),
                    tsMs = o.optLong("tsMs", 0L),
                    appLabel = o.optString("appLabel"),
                    priority = prio,
                    convertedToTaskId = taskId
                )
            )
        }
    }

    private fun parseDigest(raw: String): List<TriagedNotification>? =
        runCatching { decodeDigest(JSONArray(raw)) }.getOrNull()
}
