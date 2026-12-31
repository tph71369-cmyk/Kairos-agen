package com.kairos.agent.brain

import com.kairos.agent.core.DebugLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

sealed class OpenMeteoResult {
    data class Success(val placeLabel: String, val summary: String) : OpenMeteoResult()
    data class PlaceNotFound(val queriedPlace: String) : OpenMeteoResult()
    data class Failed(val errorDetail: String) : OpenMeteoResult()
}

/**
 * Free, no-API-key weather fallback using Open-Meteo Geocoding + Forecast APIs.
 * Used when Gemini Search grounding is rate-limited, unconfigured, or fails.
 */
class OpenMeteoWeatherClient(
    private val httpGet: (String) -> Pair<Int, String> = { url -> defaultHttpGet(url) }
) {
    suspend fun fetchWeatherForQuery(rawQuery: String): OpenMeteoResult = withContext(Dispatchers.IO) {
        val place = extractPlaceFromQuery(rawQuery)
        if (place.isNullOrBlank()) {
            return@withContext OpenMeteoResult.PlaceNotFound(rawQuery.trim())
        }
        fetchWeatherForPlace(place)
    }

    suspend fun fetchWeatherForPlace(place: String): OpenMeteoResult = withContext(Dispatchers.IO) {
        val cleanPlace = place.trim()
        if (cleanPlace.isBlank()) return@withContext OpenMeteoResult.PlaceNotFound("")
        try {
            val encoded = URLEncoder.encode(cleanPlace, "UTF-8")
            val geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=3&language=en&format=json"
            val (geoCode, geoBody) = httpGet(geoUrl)
            if (geoCode !in 200..299) {
                val err = "Open-Meteo geocoding HTTP $geoCode: ${geoBody.take(140)}"
                DebugLog.warn("OpenMeteo", err)
                return@withContext OpenMeteoResult.Failed(err)
            }
            val geoJson = JSONObject(geoBody)
            val results = geoJson.optJSONArray("results")
            if (results == null || results.length() == 0) {
                DebugLog.warn("OpenMeteo", "Place not found: \"$cleanPlace\"")
                return@withContext OpenMeteoResult.PlaceNotFound(cleanPlace)
            }
            val top = results.getJSONObject(0)
            val name = top.optString("name", cleanPlace)
            val region = listOf(top.optString("admin1"), top.optString("country"))
                .filter { it.isNotBlank() }
                .joinToString(", ")
            val placeLabel = if (region.isNotBlank()) "$name, $region" else name
            val lat = top.optDouble("latitude")
            val lon = top.optDouble("longitude")
            if (lat.isNaN() || lon.isNaN()) {
                return@withContext OpenMeteoResult.PlaceNotFound(cleanPlace)
            }

            val fcUrl = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                "&current=temperature_2m,relative_humidity_2m,apparent_temperature,precipitation,weather_code,wind_speed_10m&timezone=auto"
            val (fcCode, fcBody) = httpGet(fcUrl)
            if (fcCode !in 200..299) {
                val err = "Open-Meteo forecast HTTP $fcCode: ${fcBody.take(140)}"
                DebugLog.warn("OpenMeteo", err)
                return@withContext OpenMeteoResult.Failed(err)
            }
            val current = JSONObject(fcBody).optJSONObject("current")
                ?: return@withContext OpenMeteoResult.Failed("Open-Meteo returned no current weather data.")
            val temp = current.optDouble("temperature_2m")
            val feels = current.optDouble("apparent_temperature")
            val humidity = current.optInt("relative_humidity_2m", -1)
            val wind = current.optDouble("wind_speed_10m")
            val precip = current.optDouble("precipitation", 0.0)
            val condition = describeWmoCode(current.optInt("weather_code", -1))

            val parts = mutableListOf<String>()
            parts.add("$placeLabel: ${String.format(Locale.US, "%.1f", temp)}°C, $condition")
            if (!feels.isNaN()) parts.add("feels like ${String.format(Locale.US, "%.1f", feels)}°C")
            if (humidity >= 0) parts.add("humidity $humidity%")
            if (!wind.isNaN()) parts.add("wind ${String.format(Locale.US, "%.1f", wind)} km/h")
            if (precip > 0.0) parts.add("precip ${String.format(Locale.US, "%.1f", precip)} mm")
            val summary = "${parts.joinToString(", ")} (via Open-Meteo)."
            DebugLog.info("OpenMeteo", "Fetched weather: $summary")
            OpenMeteoResult.Success(placeLabel = name, summary = summary)
        } catch (t: Throwable) {
            val err = "Open-Meteo error: ${t.message ?: t::class.java.simpleName}"
            DebugLog.warn("OpenMeteo", err)
            OpenMeteoResult.Failed(err)
        }
    }

    companion object {
        private val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .build()
        }

        private fun defaultHttpGet(url: String): Pair<Int, String> {
            val req = Request.Builder().url(url).get().build()
            defaultClient.newCall(req).execute().use { resp ->
                return resp.code to resp.body?.string().orEmpty()
            }
        }

        fun extractPlaceFromQuery(raw: String): String? {
            var cleaned = raw.trim()
                .replace(Regex("""\b(?:and\s+)?save\s+(?:it\s+|this\s+|that\s+|the\s+result\s+)?(?:to|in|into)\s+(?:my\s+)?(?:notes?|memory)\b""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""^(?:please\s+)?(?:search|google|look\s+up|find|check|get|what(?:'s|\s+is))\s+(?:the\s+)?""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\b(?:weather|forecast|temperature|climate|rain|humidity)\b""", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("""\b(?:today|tomorrow|tonight|right\s+now|now|current|currently|live|report|update|please)\b""", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("""^(?:in|at|for|of|near)\s+""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s+(?:in|at|for|of|near)$""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s+"""), " ")
                .trim(' ', '.', ',', '?', '!', ':', '-', '"', '\'')
            if (cleaned.isBlank()) return null
            // Strip leading "for " / "in " if revealed after removing "weather"
            cleaned = cleaned.replace(Regex("""^(?:in|at|for|of|near)\s+""", RegexOption.IGNORE_CASE), "").trim()
            return cleaned.takeIf { it.length >= 2 }
        }

        fun describeWmoCode(code: Int): String = when (code) {
            0 -> "clear sky"
            1 -> "mainly clear"
            2 -> "partly cloudy"
            3 -> "overcast"
            45, 48 -> "foggy"
            51, 53, 55 -> "drizzle"
            56, 57 -> "freezing drizzle"
            61 -> "light rain"
            63 -> "moderate rain"
            65 -> "heavy rain"
            66, 67 -> "freezing rain"
            71, 73, 75 -> "snow"
            77 -> "snow grains"
            80, 81, 82 -> "rain showers"
            85, 86 -> "snow showers"
            95 -> "thunderstorm"
            96, 99 -> "thunderstorm with hail"
            else -> "code $code"
        }
    }
}
