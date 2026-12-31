package com.kairos.agent.skills

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import com.kairos.agent.core.ApiKeyProvider
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.voice.TtsChain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class StudyBlock(
    val title: String,
    val startLabel: String
)

data class MorningBriefResult(
    val ok: Boolean,
    val spokenText: String,
    val blocksCount: Int,
    val batteryPercent: Int,
    val weatherSummary: String,
    val spotifyTriggered: Boolean
)

/**
 * Generates and speaks a concise (< 45s) morning briefing:
 * 1. Current time and greeting.
 * 2. Today's calendar / study blocks (read-only `CalendarContract`, falling back to `study_plan.json`).
 * 3. Battery level + Open-Meteo weather summary (no API key required).
 * 4. Automatically fires `SpotifyAutoPlaySkill.play(context, "focus")` if installed, or asks
 *    "Ready for your first block?".
 */
class MorningBriefSkill(
    private val context: Context,
    private val ttsChain: TtsChain? = null,
    private val httpClient: OkHttpClient = defaultHttpClient
) {
    companion object {
        const val STUDY_PLAN_FILE = "study_plan.json"

        private val defaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .build()
        }

        internal fun wmoWeatherDescription(code: Int): String = when (code) {
            0 -> "clear skies"
            1, 2 -> "partly cloudy"
            3 -> "overcast"
            45, 48 -> "foggy"
            51, 53, 55 -> "light drizzle"
            61, 63, 65 -> "rain"
            71, 73, 75 -> "snow"
            80, 81, 82 -> "rain showers"
            95, 96, 99 -> "thunderstorms"
            else -> "mild conditions"
        }

        /** Limits spoken output to stay comfortably under ~45 seconds (~100 words). */
        internal fun clampTo45Seconds(text: String, maxWords: Int = 95): String {
            val words = text.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
            if (words.size <= maxWords) return words.joinToString(" ")
            return words.take(maxWords).joinToString(" ").trimEnd(',', ';') + "."
        }
    }

    suspend fun runBrief(
        settings: KairosSettings,
        autoPlayFocusMusic: Boolean = true,
        speakResult: Boolean = true
    ): MorningBriefResult {
        val now = Calendar.getInstance()
        val timeLabel = SimpleDateFormat("h:mm a", Locale.US).format(now.time)
        val greeting = when (now.get(Calendar.HOUR_OF_DAY)) {
            in 4..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            else -> "Good evening"
        }

        val blocks = loadTodayBlocks(now)
        val batteryPct = readBatteryPercent()
        val weather = fetchOpenMeteoWeather()

        val spotifyAvailable = autoPlayFocusMusic && SpotifyAutoPlaySkill.isSpotifyInstalled(context)
        val closing = if (spotifyAvailable) {
            "Starting your focus music now."
        } else {
            "Ready for your first block?"
        }

        val blocksSentence = if (blocks.isEmpty()) {
            "You have no scheduled study or calendar blocks yet today."
        } else {
            val topBlocks = blocks.take(3).joinToString(", ") { b ->
                if (b.startLabel.isNotBlank()) "${b.title} at ${b.startLabel}" else b.title
            }
            "Today you have ${blocks.size} block${if (blocks.size == 1) "" else "s"}: $topBlocks."
        }

        val batterySentence = if (batteryPct in 0..100) "Battery is at $batteryPct percent." else ""
        val weatherSentence = if (weather.isNotBlank()) "$weather." else ""

        val script = clampTo45Seconds(
            "$greeting. It is $timeLabel. $blocksSentence $batterySentence $weatherSentence $closing"
        )

        DebugLog.info("MorningBrief", "blocks=${blocks.size} battery=$batteryPct% weather=\"$weather\"")

        if (speakResult && ttsChain != null) {
            ttsChain.speak(script, "en", settings)
        }

        val spotifyStarted = if (spotifyAvailable) {
            SpotifyAutoPlaySkill.play(context, "focus").ok
        } else {
            false
        }

        return MorningBriefResult(
            ok = true,
            spokenText = script,
            blocksCount = blocks.size,
            batteryPercent = batteryPct,
            weatherSummary = weather,
            spotifyTriggered = spotifyStarted
        )
    }

    private suspend fun loadTodayBlocks(now: Calendar): List<StudyBlock> = withContext(Dispatchers.IO) {
        val calBlocks = if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR)
            == PackageManager.PERMISSION_GRANTED
        ) {
            queryTodayCalendarBlocks(now)
        } else {
            emptyList()
        }
        if (calBlocks.isNotEmpty()) return@withContext calBlocks
        readLocalStudyPlan()
    }

    private fun queryTodayCalendarBlocks(now: Calendar): List<StudyBlock> = runCatching {
        val startOfDay = (now.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val endOfDay = startOfDay + 24L * 60L * 60L * 1000L

        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(startOfDay.toString())
            .appendPath(endOfDay.toString())
            .build()
        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.ALL_DAY
        )
        val out = mutableListOf<StudyBlock>()
        val timeFmt = SimpleDateFormat("h:mm a", Locale.US)
        context.contentResolver.query(
            uri,
            projection,
            null,
            null,
            "${CalendarContract.Instances.BEGIN} ASC"
        )?.use { cursor ->
            while (cursor.moveToNext() && out.size < 6) {
                val title = cursor.getString(0)?.trim().orEmpty()
                val beginMs = cursor.getLong(1)
                val allDay = cursor.getInt(2) == 1
                if (title.isNotEmpty()) {
                    val label = if (allDay) "all day" else timeFmt.format(Date(beginMs))
                    out.add(StudyBlock(title = title, startLabel = label))
                }
            }
        }
        out
    }.getOrElse { err ->
        DebugLog.warn("MorningBrief", "Calendar query failed: ${err.message}")
        emptyList()
    }

    private fun readLocalStudyPlan(): List<StudyBlock> = runCatching {
        val file = File(context.filesDir, STUDY_PLAN_FILE)
        if (!file.exists()) return@runCatching emptyList()
        val raw = file.readText(Charsets.UTF_8).trim()
        if (raw.isEmpty()) return@runCatching emptyList()
        val array = if (raw.startsWith("[")) {
            JSONArray(raw)
        } else {
            JSONObject(raw).optJSONArray("blocks") ?: JSONArray()
        }
        val out = mutableListOf<StudyBlock>()
        for (i in 0 until array.length().coerceAtMost(6)) {
            val obj = array.optJSONObject(i) ?: continue
            val title = obj.optString("title").trim()
            val time = obj.optString("time").ifBlank { obj.optString("start") }.trim()
            if (title.isNotEmpty()) out.add(StudyBlock(title = title, startLabel = time))
        }
        out
    }.getOrElse { err ->
        DebugLog.warn("MorningBrief", "study_plan.json read failed: ${err.message}")
        emptyList()
    }

    private fun readBatteryPercent(): Int = runCatching {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }.getOrDefault(-1)

    private suspend fun fetchOpenMeteoWeather(): String = withContext(Dispatchers.IO) {
        val (lat, lon, city) = ApiKeyProvider.getWeatherLocation(context)
        val url = String.format(
            Locale.US,
            "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current=temperature_2m,weather_code&daily=temperature_2m_max&timezone=auto",
            lat,
            lon
        )
        runCatching {
            val request = Request.Builder().url(url).get().build()
            httpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext ""
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) return@withContext ""
                val json = JSONObject(body)
                val current = json.optJSONObject("current") ?: return@withContext ""
                val tempC = current.optDouble("temperature_2m", Double.NaN)
                val code = current.optInt("weather_code", -1)
                val desc = wmoWeatherDescription(code)
                val maxArr = json.optJSONObject("daily")?.optJSONArray("temperature_2m_max")
                val highC = maxArr?.optDouble(0, Double.NaN) ?: Double.NaN
                buildString {
                    append("Weather in ").append(city).append(" is ")
                    if (!tempC.isNaN()) append(tempC.toInt()).append(" degrees with ")
                    append(desc)
                    if (!highC.isNaN()) append(", high of ").append(highC.toInt())
                }
            }
        }.getOrElse { err ->
            DebugLog.warn("MorningBrief", "Open-Meteo unavailable: ${err.message}")
            ""
        }
    }
}
