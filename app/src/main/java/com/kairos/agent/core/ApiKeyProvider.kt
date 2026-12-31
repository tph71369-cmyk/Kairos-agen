package com.kairos.agent.core

import android.content.Context
import com.example.BuildConfig

/**
 * Resolves third-party API keys without hardcoding secrets in Kotlin source.
 *
 * Resolution order for Tavily Search:
 * 1. User-saved `SharedPreferences` override (if configured in Settings).
 * 2. `BuildConfig.TAVILY_API_KEY` injected via the Secrets Gradle Plugin (`.env` / AI Studio Secrets / CI).
 * 3. Blank string (`""`), which signals [com.kairos.agent.skills.WebSearchSpeakSkill] to fall back
 *    to the zero-key DuckDuckGo Instant Answer API.
 */
object ApiKeyProvider {
    private const val PREFS_NAME = "kairos_api_keys"
    private const val KEY_TAVILY_OVERRIDE = "tavily_api_key"
    private const val KEY_SERPAPI = "serpapi_key"
    private const val KEY_WEATHER_LAT = "weather_lat"
    private const val KEY_WEATHER_LON = "weather_lon"
    private const val KEY_WEATHER_CITY = "weather_city"

    private val placeholderTokens = setOf(
        "tvly-your-key-here",
        "your_tavily_api_key",
        "tavily_api_key_default_value",
        "changeme",
        "none",
        "null"
    )

    fun getTavilyKey(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val override = prefs.getString(KEY_TAVILY_OVERRIDE, null)?.trim()?.trim('"', '\'').orEmpty()
        if (isUsableKey(override)) return override

        val buildKey = runCatching { BuildConfig.TAVILY_API_KEY.trim().trim('"', '\'') }.getOrDefault("")
        return if (isUsableKey(buildKey)) buildKey else ""
    }

    fun hasTavilyKey(context: Context): Boolean = getTavilyKey(context).isNotBlank()

    fun getTavilyKeySource(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val override = prefs.getString(KEY_TAVILY_OVERRIDE, null)?.trim()?.trim('"', '\'').orEmpty()
        if (isUsableKey(override)) return "override"
        val buildKey = runCatching { BuildConfig.TAVILY_API_KEY.trim().trim('"', '\'') }.getOrDefault("")
        return if (isUsableKey(buildKey)) "buildconfig" else "missing"
    }

    fun setTavilyKeyOverride(context: Context, key: String) {
        val clean = key.trim()
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (clean.isEmpty()) {
            prefs.edit().remove(KEY_TAVILY_OVERRIDE).apply()
        } else {
            prefs.edit().putString(KEY_TAVILY_OVERRIDE, clean).apply()
        }
    }

    fun clearTavilyKeyOverride(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_TAVILY_OVERRIDE)
            .apply()
    }

    /** Settings-only SerpApi key (never read from BuildConfig / .env). */
    fun getSerpApiKey(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SERPAPI, null)?.trim()?.trim('"', '\'').orEmpty()
        return if (isUsableKey(raw)) raw else ""
    }

    fun hasSerpApiKey(context: Context): Boolean = getSerpApiKey(context).isNotBlank()

    fun setSerpApiKey(context: Context, key: String) {
        val clean = key.trim()
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (clean.isEmpty()) {
            prefs.edit().remove(KEY_SERPAPI).apply()
        } else {
            prefs.edit().putString(KEY_SERPAPI, clean).apply()
        }
    }

    fun clearSerpApiKey(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_SERPAPI)
            .apply()
    }

    /** Optional saved weather coordinates for [com.kairos.agent.skills.MorningBriefSkill] (Open-Meteo). */
    fun getWeatherLocation(context: Context): Triple<Double, Double, String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lat = prefs.getFloat(KEY_WEATHER_LAT, 9.9312f).toDouble()
        val lon = prefs.getFloat(KEY_WEATHER_LON, 76.2673f).toDouble()
        val city = prefs.getString(KEY_WEATHER_CITY, "Kochi")?.takeIf { it.isNotBlank() } ?: "Kochi"
        return Triple(lat, lon, city)
    }

    fun setWeatherLocation(context: Context, lat: Double, lon: Double, city: String) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_WEATHER_LAT, lat.toFloat())
            .putFloat(KEY_WEATHER_LON, lon.toFloat())
            .putString(KEY_WEATHER_CITY, city.trim())
            .apply()
    }

    /** Returns `(city, "@lat,lon,14z")` only when explicitly saved; avoids sending hardcoded defaults. */
    fun getSavedLocationHint(context: Context): Pair<String?, String?> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val city = if (prefs.contains(KEY_WEATHER_CITY)) {
            prefs.getString(KEY_WEATHER_CITY, null)?.trim()?.takeIf { it.isNotBlank() }
        } else null
        val ll = if (prefs.contains(KEY_WEATHER_LAT) && prefs.contains(KEY_WEATHER_LON)) {
            val lat = prefs.getFloat(KEY_WEATHER_LAT, 0f).toDouble()
            val lon = prefs.getFloat(KEY_WEATHER_LON, 0f).toDouble()
            if (lat.isFinite() && lon.isFinite() && (lat != 0.0 || lon != 0.0)) "@$lat,$lon,14z" else null
        } else null
        return city to ll
    }

    internal fun isUsableKey(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.length < 8) return false
        val low = trimmed.lowercase(java.util.Locale.US)
        if (low in placeholderTokens) return false
        if (low.contains("your-key") || low.contains("your_key") || low.contains("default_value")) return false
        return true
    }
}
