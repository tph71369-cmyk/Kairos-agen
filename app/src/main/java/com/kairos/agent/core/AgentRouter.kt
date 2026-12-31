package com.kairos.agent.core

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import com.kairos.agent.brain.AgentAction
import com.kairos.agent.brain.AppMatchResult
import com.kairos.agent.brain.AppMatcher
import com.kairos.agent.brain.ChatTurnMessage
import com.kairos.agent.brain.ProviderChain
import com.kairos.agent.brain.TextChatOutcome
import com.kairos.agent.brain.ToolRegistry
import com.kairos.agent.device.DeviceIntents
import com.kairos.agent.skills.AskInstalledAiSkill
import com.kairos.agent.skills.MorningBriefSkill
import com.kairos.agent.skills.MorningWakeupScheduler
import com.kairos.agent.skills.SpotifyAutoPlaySkill
import com.kairos.agent.skills.WebSearchSpeakSkill
import com.kairos.agent.teach.DownloadMovieSlots
import com.kairos.agent.teach.TeachReplayer
import com.kairos.agent.voice.TtsChain
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.util.Locale

data class AgentToolCall(
    val tool: String,
    val args: JSONObject
)

data class AgentDispatchResult(
    val tool: String,
    val ok: Boolean,
    val statusText: String,
    val spokenText: String = statusText,
    val headline: String = "",
    val sourceUrl: String = ""
)

class AgentRouter(
    private val context: Context,
    private val providerChain: ProviderChain,
    private val preferencesRepository: PreferencesRepository,
    private val toolRegistry: ToolRegistry,
    private val ttsChain: TtsChain? = null,
    private val teachReplayer: TeachReplayer? = null,
    private val webSearchSpeakSkill: WebSearchSpeakSkill = WebSearchSpeakSkill(
        context = context,
        providerChain = providerChain,
        ttsChain = ttsChain
    ),
    private val morningBriefSkill: MorningBriefSkill = MorningBriefSkill(
        context = context,
        ttsChain = ttsChain
    ),
    @Volatile var fastPathRouter: com.kairos.agent.brain.FastPathRouter? = null
) {
    companion object {
        const val ROUTER_SYSTEM_PROMPT =
            "Return ONLY one JSON object matching {\"tool\":\"<name>\",\"args\":{...}}. No markdown.\n" +
                "Tools:\n" +
                "whatsapp_send(contact, message)\n" +
                "play_favorite_music(mood: focus|alarm|intense|default)\n" +
                "web_search_and_speak(query)\n" +
                "download_movie_telegram_1dm(query, preferred_quality)\n" +
                "morning_brief()\n" +
                "start_wakeup_checker()\n" +
                "set_alarm(hour, minute, label)\n" +
                "open_app(name)\n" +
                "open_url(url)\n" +
                "system_status()\n" +
                "ask_installed_ai(target: gemini|claude, prompt) — route heavy reasoning, coding, long doubts, or \"ask Gemini\"/\"ask Claude\" requests here instead of burning API credits"

        fun parseToolCallJson(raw: String): AgentToolCall? {
            val trimmed = raw.trim()
            val start = trimmed.indexOf('{')
            val end = trimmed.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            return runCatching {
                val obj = JSONObject(trimmed.substring(start, end + 1))
                val tool = obj.optString("tool")
                    .ifBlank { obj.optString("action") }
                    .trim()
                    .lowercase(Locale.US)
                if (tool.isEmpty()) return null
                val args = obj.optJSONObject("args") ?: JSONObject()
                AgentToolCall(tool = tool, args = args)
            }.getOrNull()
        }

        fun fastMatchLocal(rawQuery: String): AgentToolCall? {
            val clean = rawQuery.trim().trimEnd('.', '!', '?')
            val low = clean.lowercase(Locale.US)
            return when {
                low == "morning brief" || low == "morning summary" || low == "daily brief" ->
                    AgentToolCall("morning_brief", JSONObject())
                low == "start wakeup checker" || low == "wake up checker" || low == "wakeup checker" || low == "test wakeup" ->
                    AgentToolCall("start_wakeup_checker", JSONObject())
                low in setOf("system status", "status", "battery status", "ram status", "check status") ->
                    AgentToolCall("system_status", JSONObject())
                low.startsWith("play ") && (low.contains("music") || low.contains("focus") || low.contains("intense") || low.contains("workout") || low.contains("spotify") || low.contains("favorite")) -> {
                    val mood = when {
                        "alarm" in low || "wake" in low -> "alarm"
                        "intense" in low || "workout" in low || "heavy" in low -> "intense"
                        "focus" in low || "study" in low -> "focus"
                        else -> "default"
                    }
                    AgentToolCall("play_favorite_music", JSONObject().put("mood", mood))
                }
                low.startsWith("search ") || low.startsWith("google ") -> {
                    val q = clean.substringAfter(" ").trim()
                    if (q.isNotEmpty()) AgentToolCall("web_search_and_speak", JSONObject().put("query", q)) else null
                }
                low.startsWith("download movie ") || low.startsWith("download_movie_telegram_1dm ") -> {
                    val q = clean.substringAfter(" ").removePrefix("movie ").trim()
                    val pref = if ("small" in low || "720" in low || "480" in low) "smaller" else "best"
                    if (q.isNotEmpty()) {
                        AgentToolCall(
                            "download_movie_telegram_1dm",
                            JSONObject().put("query", q).put("preferred_quality", pref)
                        )
                    } else null
                }
                low.startsWith("ask gemini") -> {
                    val prompt = clean.removePrefixIgnoreCase("ask gemini")
                        .trimStart(':', ',', '-', ' ')
                        .removePrefixIgnoreCase("to ")
                        .trim()
                    AgentToolCall(
                        "ask_installed_ai",
                        JSONObject().put("target", "gemini").put("prompt", prompt)
                    )
                }
                low.startsWith("ask claude") -> {
                    val prompt = clean.removePrefixIgnoreCase("ask claude")
                        .trimStart(':', ',', '-', ' ')
                        .removePrefixIgnoreCase("to ")
                        .trim()
                    AgentToolCall(
                        "ask_installed_ai",
                        JSONObject().put("target", "claude").put("prompt", prompt)
                    )
                }
                low == "open gemini" ->
                    AgentToolCall("ask_installed_ai", JSONObject().put("target", "gemini").put("prompt", ""))
                low == "open claude" ->
                    AgentToolCall("ask_installed_ai", JSONObject().put("target", "claude").put("prompt", ""))
                low.startsWith("open https://") || low.startsWith("open http://") ->
                    AgentToolCall("open_url", JSONObject().put("url", clean.substringAfter(" ").trim()))
                else -> null
            }
        }

        private fun String.removePrefixIgnoreCase(prefix: String): String {
            return if (startsWith(prefix, ignoreCase = true)) substring(prefix.length) else this
        }
    }

    suspend fun dispatch(
        userQuery: String,
        onStatus: (String) -> Unit = {}
    ): AgentDispatchResult {
        val clean = userQuery.trim()
        if (clean.isEmpty()) {
            return AgentDispatchResult("none", false, "Empty query.")
        }

        val settings = preferencesRepository.settings.first()
        val unifiedRouter = fastPathRouter
        if (unifiedRouter != null) {
            return try {
                val fpRes = unifiedRouter.route(
                    rawInput = clean,
                    detectedLanguage = if (clean.any { it.code in 0x0D00..0x0D7F }) "ml" else "en",
                    settings = settings,
                    onProgress = onStatus
                )
                val isErr = fpRes.toolTag.endsWith(".failed") ||
                    fpRes.toolTag.endsWith(".miss") ||
                    fpRes.toolTag.endsWith(".accessibility_off") ||
                    fpRes.toolTag == "turn.timeout"
                AgentDispatchResult(
                    tool = fpRes.toolTag,
                    ok = !isErr,
                    statusText = fpRes.replyText,
                    spokenText = fpRes.spokenText
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (err: Throwable) {
                AgentDispatchResult(
                    tool = "route.error",
                    ok = false,
                    statusText = "Route error (${err::class.simpleName}): ${err.message ?: "unknown"}."
                )
            }
        }
        val call = fastMatchLocal(clean) ?: resolveViaLlm(clean, settings)
            ?: return AgentDispatchResult(
                tool = "fallback",
                ok = false,
                statusText = "Route fallback: no matching skill or active provider for \"$clean\"."
            )

        onStatus("Running: ${call.tool}")
        DebugLog.info("AgentRouter", "Dispatch tool=${call.tool} args=${call.args}")

        return when (call.tool) {
            "whatsapp_send" -> {
                val contact = call.args.optString("contact").trim()
                val message = call.args.optString("message").trim()
                val action = AgentAction(tool = "send_whatsapp", contact = contact, text = message)
                val exec = toolRegistry.execute(action)
                AgentDispatchResult("whatsapp_send", exec.ok, exec.detail, exec.detail)
            }

            "play_favorite_music" -> {
                val mood = call.args.optString("mood", "default")
                val res = SpotifyAutoPlaySkill.play(context, mood)
                AgentDispatchResult("play_favorite_music", res.ok, res.detail, res.detail)
            }

            "web_search_and_speak" -> {
                val query = call.args.optString("query").trim()
                val res = webSearchSpeakSkill.searchAndSpeak(
                    query = query,
                    settings = settings,
                    speakResult = true,
                    language = "en"
                )
                AgentDispatchResult(
                    tool = "web_search_and_speak",
                    ok = res.ok,
                    statusText = res.spokenAnswer,
                    spokenText = res.spokenAnswer,
                    headline = res.headline,
                    sourceUrl = res.sourceUrl
                )
            }

            "download_movie_telegram_1dm" -> {
                val query = call.args.optString("query").trim()
                val quality = call.args.optString("preferred_quality", "best").lowercase(Locale.US)
                val preferSmaller = "small" in quality || "480" in quality || "720" in quality || "compact" in quality
                val replayer = teachReplayer
                    ?: return AgentDispatchResult("download_movie_telegram_1dm", false, "TeachReplayer not initialized.")
                val res = replayer.runTelegramTo1Dm(
                    slots = DownloadMovieSlots(query = query, preferSmaller = preferSmaller),
                    onProgress = onStatus
                )
                AgentDispatchResult("download_movie_telegram_1dm", res.ok, res.summary, res.summary)
            }

            "morning_brief" -> {
                val res = morningBriefSkill.runBrief(settings = settings, autoPlayFocusMusic = true, speakResult = true)
                AgentDispatchResult("morning_brief", res.ok, res.spokenText, res.spokenText)
            }

            "start_wakeup_checker" -> {
                MorningWakeupScheduler.launchNow(context)
                AgentDispatchResult("start_wakeup_checker", true, "Wake-up checker launched.")
            }

            "set_alarm" -> {
                val hour = call.args.optInt("hour", 5).coerceIn(0, 23)
                val minute = call.args.optInt("minute", 0).coerceIn(0, 59)
                val label = call.args.optString("label", "Kairos Alarm").ifBlank { "Kairos Alarm" }
                val ok = DeviceIntents.setAlarm(context, hour, minute, label)
                val timeStr = String.format(Locale.US, "%02d:%02d", hour, minute)
                val msg = if (ok) "Alarm set for $timeStr ($label)." else "Could not set alarm."
                AgentDispatchResult("set_alarm", ok, msg)
            }

            "open_app" -> {
                val name = call.args.optString("name").trim()
                val match = AppMatcher.match(name, AppMatcher.listLaunchableApps(context))
                val ok = if (match is AppMatchResult.Exact) {
                    DeviceIntents.openApp(context, match.app.packageName)
                } else {
                    false
                }
                val msg = if (ok && match is AppMatchResult.Exact) {
                    "Opened ${match.app.label}."
                } else {
                    "App \"$name\" not found."
                }
                AgentDispatchResult("open_app", ok, msg)
            }

            "open_url" -> {
                val url = call.args.optString("url").trim()
                val ok = DeviceIntents.openUrl(context, url)
                AgentDispatchResult("open_url", ok, if (ok) "Opened $url." else "Could not open URL.")
            }

            "system_status" -> {
                val summary = readSystemStatusSummary()
                if (ttsChain != null) {
                    ttsChain.speak(summary, "en", settings)
                }
                AgentDispatchResult("system_status", true, summary, summary)
            }

            "ask_installed_ai" -> {
                val target = call.args.optString("target", AskInstalledAiSkill.TARGET_GEMINI)
                val prompt = call.args.optString("prompt", "").trim()
                val res = AskInstalledAiSkill.sendToApp(context, target, prompt)
                if (ttsChain != null && res.ok) {
                    ttsChain.speak(res.detail, "en", settings)
                }
                AgentDispatchResult("ask_installed_ai", res.ok, res.detail, res.detail)
            }

            else -> AgentDispatchResult(call.tool, false, "Unknown tool: ${call.tool}")
        }
    }

    private suspend fun resolveViaLlm(userQuery: String, settings: KairosSettings): AgentToolCall? {
        if (settings.localOnlyMode) return null
        val messages = listOf(
            ChatTurnMessage(role = "system", content = ROUTER_SYSTEM_PROMPT),
            ChatTurnMessage(role = "user", content = userQuery)
        )
        return when (val out = providerChain.chatCompletion(messages, jsonMode = true, settings = settings)) {
            is TextChatOutcome.Reply -> parseToolCallJson(out.content)
            else -> null
        }
    }

    fun readSystemStatusSummary(): String {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val battery = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val freeMb = memInfo.availMem / (1024L * 1024L)
        val totalMb = memInfo.totalMem / (1024L * 1024L)

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val netLabel = when {
            caps == null -> "Offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Connected"
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val dndLabel = when (nm.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> "DND off"
            NotificationManager.INTERRUPTION_FILTER_NONE -> "DND total silence"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "DND priority"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "DND alarms only"
            else -> "DND unknown"
        }

        return "Battery $battery%, RAM ${freeMb}MB free of ${totalMb}MB, $netLabel, $dndLabel."
    }
}
