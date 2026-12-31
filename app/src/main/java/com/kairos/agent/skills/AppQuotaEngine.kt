package com.kairos.agent.skills

import android.content.Context
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class QuotaStatus { OK, WARN_75, WARN_90, EXCEEDED }

data class QuotaCheckResult(
    val packageName: String,
    val usedMinutes: Int,
    val limitMinutes: Int,
    val percent: Int,
    val status: QuotaStatus
)

/**
 * Per-app daily time quotas with soft warnings at 75% and 90% before hard-blocking at 100%.
 */
object AppQuotaEngine {
    private const val PREFS_NAME = "kairos_app_quotas"
    private const val KEY_LIMITS = "quota_limits_json"
    private const val KEY_USAGE = "quota_usage_json"
    private const val KEY_DAY = "quota_day"

    @Volatile private var cachedLimits: Map<String, Int>? = null
    @Volatile private var cachedUsageMs: MutableMap<String, Long>? = null
    @Volatile private var cachedDay: String = ""

    private fun today(nowMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))

    private fun ensureLoaded(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val t = today(nowMs)
        if (cachedLimits != null && cachedUsageMs != null && cachedDay == t) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val limits = mutableMapOf<String, Int>()
        runCatching {
            val obj = JSONObject(prefs.getString(KEY_LIMITS, "{}") ?: "{}")
            obj.keys().forEach { k -> limits[k] = obj.optInt(k, 0).coerceIn(0, 720) }
        }
        val usage = mutableMapOf<String, Long>()
        if (prefs.getString(KEY_DAY, "") == t) {
            runCatching {
                val obj = JSONObject(prefs.getString(KEY_USAGE, "{}") ?: "{}")
                obj.keys().forEach { k -> usage[k] = obj.optLong(k, 0L).coerceAtLeast(0L) }
            }
        }
        cachedLimits = limits
        cachedUsageMs = usage
        cachedDay = t
    }

    fun invalidateCache() {
        cachedLimits = null
        cachedUsageMs = null
        cachedDay = ""
    }

    fun setQuotaMinutes(context: Context, packageName: String, minutes: Int) {
        val pkg = packageName.trim().lowercase(Locale.US)
        if (pkg.isEmpty()) return
        ensureLoaded(context)
        val next = (cachedLimits ?: emptyMap()).toMutableMap()
        if (minutes <= 0) next.remove(pkg) else next[pkg] = minutes.coerceIn(5, 720)
        cachedLimits = next
        val obj = JSONObject().apply { next.forEach { (k, v) -> put(k, v) } }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_LIMITS, obj.toString()).apply()
    }

    fun getAllQuotas(context: Context): Map<String, Int> {
        ensureLoaded(context)
        return cachedLimits ?: emptyMap()
    }

    fun addUsageMs(context: Context, packageName: String, deltaMs: Long, nowMs: Long = System.currentTimeMillis()): QuotaCheckResult? {
        if (deltaMs <= 0L) return checkQuota(context, packageName, nowMs)
        val pkg = packageName.trim().lowercase(Locale.US)
        ensureLoaded(context, nowMs)
        val limit = cachedLimits?.get(pkg) ?: return null
        val usage = cachedUsageMs ?: mutableMapOf()
        val updated = (usage[pkg] ?: 0L) + deltaMs
        usage[pkg] = updated
        cachedUsageMs = usage
        val obj = JSONObject().apply { usage.forEach { (k, v) -> put(k, v) } }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_DAY, cachedDay)
            .putString(KEY_USAGE, obj.toString())
            .apply()
        return buildResult(pkg, updated, limit)
    }

    fun checkQuota(context: Context, packageName: String, nowMs: Long = System.currentTimeMillis()): QuotaCheckResult? {
        val pkg = packageName.trim().lowercase(Locale.US)
        ensureLoaded(context, nowMs)
        val limit = cachedLimits?.get(pkg) ?: return null
        val usedMs = cachedUsageMs?.get(pkg) ?: 0L
        return buildResult(pkg, usedMs, limit)
    }

    private fun buildResult(pkg: String, usedMs: Long, limitMin: Int): QuotaCheckResult {
        val usedMin = (usedMs / 60_000L).toInt()
        val pct = if (limitMin <= 0) 0 else ((usedMs.toDouble() / (limitMin * 60_000.0)) * 100.0).toInt().coerceAtLeast(0)
        val status = when {
            pct >= 100 -> QuotaStatus.EXCEEDED
            pct >= 90 -> QuotaStatus.WARN_90
            pct >= 75 -> QuotaStatus.WARN_75
            else -> QuotaStatus.OK
        }
        return QuotaCheckResult(pkg, usedMin, limitMin, pct, status)
    }
}
