package com.kairos.agent.voice

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.ceil

private val Context.rateLimitDataStore: DataStore<Preferences> by preferencesDataStore(name = "kairos_rate_limits")

/**
 * Independent per-provider circuit breaker (groq_llm, gemini_llm, openrouter_llm, gemini_tts).
 * - Only daily quota errors persist across app restarts; transient multi-minute locks stay
 *   in memory so stale locks are never restored after a restart.
 * - Never lets one provider (e.g. Groq) block another (Gemini/OpenRouter) or local presets.
 */
class RateLimitManager(
    private val context: Context,
    scope: CoroutineScope
) {
    private val _blockedUntilMs = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val _countdownsSec = MutableStateFlow<Map<String, Int>>(emptyMap())
    val countdownsSec: StateFlow<Map<String, Int>> = _countdownsSec.asStateFlow()

    init {
        if (!"robolectric".equals(Build.FINGERPRINT, ignoreCase = true)) {
            scope.launch {
                restoreFromDisk()
                while (isActive) {
                    refreshCountdowns()
                    delay(1_000L)
                }
            }
        }
    }

    private suspend fun restoreFromDisk() {
        val prefs = context.rateLimitDataStore.data.first()
        val now = System.currentTimeMillis()
        val restored = mutableMapOf<String, Long>()
        val staleKeys = mutableListOf<String>()

        prefs.asMap().forEach { (key, value) ->
            if (key.name.startsWith("rl_until_") && value is Long) {
                val engine = key.name.removePrefix("rl_until_")
                val isDaily = prefs[booleanPreferencesKey("rl_daily_$engine")] ?: false
                if (isDaily && value > now) {
                    restored[engine] = value
                } else {
                    staleKeys.add(engine)
                }
            }
        }

        if (staleKeys.isNotEmpty()) {
            context.rateLimitDataStore.edit { editPrefs ->
                staleKeys.forEach { engine ->
                    editPrefs.remove(longPreferencesKey("rl_until_$engine"))
                    editPrefs.remove(booleanPreferencesKey("rl_daily_$engine"))
                }
            }
            DebugLog.info("RateLimit", "Dropped non-daily/stale cooldowns on startup: $staleKeys")
        }

        _blockedUntilMs.value = restored
        refreshCountdowns()
        if (restored.isNotEmpty()) {
            DebugLog.warn("RateLimit", "Restored daily-quota cooldowns: ${restored.keys}")
        }
    }

    fun isBlocked(engineId: String): Boolean = remainingSeconds(engineId) > 0

    fun remainingSeconds(engineId: String): Int {
        val until = _blockedUntilMs.value[engineId] ?: return 0
        val diff = until - System.currentTimeMillis()
        return if (diff <= 0L) 0 else ceil(diff / 1000.0).toInt()
    }

    fun maxRemainingSeconds(): Int =
        _countdownsSec.value.values.maxOrNull() ?: 0

    /**
     * Returns true ONLY when every configured cloud LLM provider is independently cooling down.
     * Groq cooling down will NEVER make this true if Gemini or OpenRouter is available.
     */
    fun areAllConfiguredLlmsBlocked(settings: KairosSettings): Boolean {
        val configured = buildList {
            if (settings.cerebrasEnabled && settings.cerebrasApiKey.isNotBlank()) add("cerebras_llm")
            if (settings.mistralEnabled && settings.mistralApiKey.isNotBlank()) add("mistral_llm")
            if (settings.groqEnabled && settings.groqApiKey.isNotBlank()) add("groq_llm")
            if (settings.geminiEnabled && settings.geminiApiKey.isNotBlank()) add("gemini_llm")
            if (settings.openRouterEnabled && settings.openRouterApiKey.isNotBlank()) add("openrouter_llm")
        }
        return configured.isNotEmpty() && configured.all { isBlocked(it) || isSessionDisabled(it) }
    }

    fun summary(): String {
        val active = _countdownsSec.value.filterValues { it > 0 }
        val disabled = sessionDisabledReasons.keys
        val parts = buildList {
            active.entries.forEach { add("${it.key}:${formatMmSs(it.value)}") }
            disabled.forEach { add("$it:off") }
        }
        return if (parts.isEmpty()) "OK" else parts.joinToString(",")
    }

    fun primaryCooldownLabel(): String {
        val active = _countdownsSec.value.filterValues { it > 0 }
        val groqSec = active.entries.firstOrNull { it.key.startsWith("groq") }?.value
        if (groqSec != null) return "Groq ${formatMmSs(groqSec)}"
        val top = active.maxByOrNull { it.value } ?: return ""
        val label = when {
            top.key.startsWith("cerebras") -> "Cer"
            top.key.startsWith("mistral") -> "Mis"
            top.key.startsWith("gemini") -> "Gem"
            top.key.startsWith("openrouter") -> "OR"
            else -> top.key.substringBefore("_").replaceFirstChar { it.uppercase() }
        }
        return "$label ${formatMmSs(top.value)}"
    }

    fun formatMmSs(totalSec: Int): String {
        val s = totalSec.coerceAtLeast(0)
        val m = s / 60
        val rem = s % 60
        return "%d:%02d".format(Locale.US, m, rem)
    }

    suspend fun recordRateLimit(
        engineId: String,
        retryAfterHeader: String?,
        errorBody: String = ""
    ) {
        val daily = isDailyQuotaError(errorBody)
        val waitSec = parseRetryAfterSeconds(retryAfterHeader)
            ?: if (daily) DAILY_FALLBACK_COOLDOWN_SEC else AgentConfig.RATE_LIMIT_DEFAULT_FALLBACK_SEC
        val until = System.currentTimeMillis() + (waitSec * 1_000L)
        val updated = _blockedUntilMs.value.toMutableMap()
        updated[engineId] = until
        _blockedUntilMs.value = updated
        refreshCountdowns()

        // Only persist daily quota blocks across restarts; transient locks stay in RAM only.
        if (daily) {
            context.rateLimitDataStore.edit { prefs ->
                prefs[longPreferencesKey("rl_until_$engineId")] = until
                prefs[booleanPreferencesKey("rl_daily_$engineId")] = true
            }
            DebugLog.warn("RateLimit", "$engineId daily quota hit — persisted ${waitSec}s cooldown")
        } else {
            context.rateLimitDataStore.edit { prefs ->
                prefs.remove(longPreferencesKey("rl_until_$engineId"))
                prefs.remove(booleanPreferencesKey("rl_daily_$engineId"))
            }
            DebugLog.warn("RateLimit", "$engineId transient cooldown ${waitSec}s (in-memory only, Retry-After=\"${retryAfterHeader.orEmpty()}\")")
        }
    }

    private val consecutiveFailures = mutableMapOf<String, Int>()
    private val lastLatencyMs = mutableMapOf<String, Long>()
    private val lastErrorDetail = mutableMapOf<String, String>()
    private val sessionDisabledReasons = mutableMapOf<String, String>()
    private val sessionDisabledFingerprints = mutableMapOf<String, String>()

    /** Marks a provider disabled for the current app session (e.g. HTTP 401/403 bad key or 404 model_not_found). */
    fun disableForSession(engineId: String, fingerprint: String, reason: String) {
        sessionDisabledReasons[engineId] = reason.take(160)
        sessionDisabledFingerprints[engineId] = fingerprint
        lastErrorDetail[engineId] = reason.take(120)
        DebugLog.warn("RateLimit", "SESSION DISABLED: $engineId ($fingerprint) — $reason")
    }

    fun isSessionDisabled(engineId: String, fingerprint: String? = null): Boolean {
        val existing = sessionDisabledReasons[engineId] ?: return false
        if (fingerprint != null) {
            val stored = sessionDisabledFingerprints[engineId]
            if (stored != null && stored != fingerprint) {
                // User changed key or model ID — re-enable automatically!
                sessionDisabledReasons.remove(engineId)
                sessionDisabledFingerprints.remove(engineId)
                lastErrorDetail.remove(engineId)
                DebugLog.info("RateLimit", "Re-enabled $engineId after config change ($stored -> $fingerprint)")
                return false
            }
        }
        return existing.isNotBlank()
    }

    fun sessionDisabledReason(engineId: String): String? = sessionDisabledReasons[engineId]

    fun clearSessionDisabled(engineId: String? = null) {
        if (engineId == null) {
            sessionDisabledReasons.clear()
            sessionDisabledFingerprints.clear()
        } else {
            sessionDisabledReasons.remove(engineId)
            sessionDisabledFingerprints.remove(engineId)
        }
    }

    fun recordSuccess(engineId: String, latencyMs: Long = 0L) {
        consecutiveFailures.remove(engineId)
        lastErrorDetail.remove(engineId)
        if (latencyMs > 0L) lastLatencyMs[engineId] = latencyMs
    }

    fun recordFailure(engineId: String, reason: String = "") {
        val count = (consecutiveFailures[engineId] ?: 0) + 1
        consecutiveFailures[engineId] = count
        if (reason.isNotBlank()) lastErrorDetail[engineId] = reason.take(120)
        if (count >= AgentConfig.CIRCUIT_BREAKER_FAILURE_THRESHOLD) {
            val cooldownSec = AgentConfig.CIRCUIT_BREAKER_COOLDOWN_SEC
            val until = System.currentTimeMillis() + (cooldownSec * 1_000L)
            val updated = _blockedUntilMs.value.toMutableMap()
            updated[engineId] = until
            _blockedUntilMs.value = updated
            consecutiveFailures[engineId] = 0
            refreshCountdowns()
            DebugLog.warn("RateLimit", "CIRCUIT BREAKER OPEN: $engineId down for ${cooldownSec}s after $count failures (${reason.take(80)})")
        }
    }

    fun providerHealthLabel(engineId: String, configured: Boolean): String {
        if (!configured) return "off"
        if (isSessionDisabled(engineId)) return "disabled (session)"
        val rem = remainingSeconds(engineId)
        if (rem > 0) return if (lastErrorDetail.containsKey(engineId)) "down ${formatMmSs(rem)}" else "cooldown ${formatMmSs(rem)}"
        val lat = lastLatencyMs[engineId] ?: 0L
        return if (lat > 6_000L) "slow ${lat / 1000}s" else "ok"
    }

    suspend fun clearAll() {
        _blockedUntilMs.value = emptyMap()
        _countdownsSec.value = emptyMap()
        consecutiveFailures.clear()
        lastErrorDetail.clear()
        sessionDisabledReasons.clear()
        sessionDisabledFingerprints.clear()
        context.rateLimitDataStore.edit { it.clear() }
        DebugLog.info("RateLimit", "All cooldowns and session-disabled flags cleared")
    }

    private fun refreshCountdowns() {
        val now = System.currentTimeMillis()
        val active = mutableMapOf<String, Int>()
        _blockedUntilMs.value.forEach { (engine, until) ->
            val diff = until - now
            if (diff > 0L) {
                active[engine] = ceil(diff / 1000.0).toInt()
            }
        }
        _countdownsSec.value = active
    }

    private fun parseRetryAfterSeconds(header: String?): Int? {
        val trimmed = header?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        trimmed.toLongOrNull()?.let { return it.coerceIn(1L, 3600L).toInt() }
        val rfcFormat = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }
        return runCatching {
            val targetMs = rfcFormat.parse(trimmed)?.time ?: return null
            val deltaSec = ((targetMs - System.currentTimeMillis()) / 1000L).coerceIn(1L, 3600L)
            deltaSec.toInt()
        }.getOrNull()
    }

    companion object {
        private const val DAILY_FALLBACK_COOLDOWN_SEC = 1800

        fun isDailyQuotaError(errorBody: String): Boolean {
            if (errorBody.isBlank()) return false
            val low = errorBody.lowercase()
            return low.contains("per day") ||
                low.contains("daily") ||
                low.contains("rpd") ||
                low.contains("tpd") ||
                low.contains("requestsperday") ||
                low.contains("free_tier_requests") && low.contains("day") ||
                low.contains("quota exceeded") && low.contains("day")
        }
    }
}
