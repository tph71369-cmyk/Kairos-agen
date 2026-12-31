package com.kairos.agent.brain

import android.util.Base64
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.voice.RateLimitManager
import com.kairos.agent.voice.defaultVoiceHttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject

enum class LiveSessionState(val label: String) {
    OFF("Off (default)"),
    CONNECTING("Connecting…"),
    CONNECTED("Live"),
    DEGRADED("Degraded → frame sampling")
}

/**
 * Experimental Gemini Live WebSocket session (gated OFF by default in Settings).
 *
 * - Reads endpoint URL (AgentConfig.DEFAULT_GEMINI_LIVE_WS_URL), model ID (settings.geminiLiveModel),
 *   and API key (settings.geminiApiKey). Zero URLs or model IDs are hardcoded.
 * - Immediately degrades back to Planner keyframe sampling on missing config, HTTP 429, or socket failure.
 */
class GeminiLiveSession(
    private val rateLimitManager: RateLimitManager,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val client: OkHttpClient = defaultVoiceHttpClient()
) {
    private val engineId = "gemini_live"

    private val _state = MutableStateFlow(LiveSessionState.OFF)
    val state: StateFlow<LiveSessionState> = _state.asStateFlow()

    private val _statusDetail = MutableStateFlow("Disabled (default OFF · Planner uses keyframe sampling)")
    val statusDetail: StateFlow<String> = _statusDetail.asStateFlow()

    @Volatile
    private var activeSocket: WebSocket? = null

    @Volatile
    var onDegradeToFrameSampling: ((String) -> Unit)? = null

    @Volatile
    var onServerMessage: ((String) -> Unit)? = null

    fun connect(settings: KairosSettings): Boolean {
        if (!settings.geminiLiveExperimental) {
            degrade("Experimental Gemini Live toggle is OFF in Settings", notifyCallback = false)
            _state.value = LiveSessionState.OFF
            return false
        }
        if (rateLimitManager.isBlocked(engineId)) {
            val sec = rateLimitManager.remainingSeconds(engineId)
            degrade("Gemini Live rate-limited (${sec}s) — using frame sampling")
            return false
        }
        val baseUrl = AgentConfig.DEFAULT_GEMINI_LIVE_WS_URL.trim()
        val model = settings.effectiveGeminiLiveModel()
        val apiKey = settings.geminiApiKey.trim()
        if (baseUrl.isEmpty() || model.isEmpty() || apiKey.isEmpty()) {
            degrade("Set WS URL in AgentConfig.kt + Gemini Live model & key in Settings")
            return false
        }

        disconnect(quiet = true)
        _state.value = LiveSessionState.CONNECTING
        _statusDetail.value = "Opening WebSocket…"

        val sep = if (baseUrl.contains("?")) "&" else "?"
        val request = try {
            Request.Builder()
                .url("$baseUrl${sep}key=$apiKey")
                .build()
        } catch (t: Throwable) {
            degrade("Invalid WS URL: ${t.message}")
            return false
        }

        activeSocket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    _state.value = LiveSessionState.CONNECTED
                    _statusDetail.value = "Live WebSocket connected ($model)"
                    DebugLog.info("GeminiLive", "Connected model=$model")
                    val setupMsg = JSONObject().put(
                        "setup",
                        JSONObject().put("model", model)
                    )
                    webSocket.send(setupMsg.toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    DebugLog.info("GeminiLive", "RX ${text.take(120)}")
                    onServerMessage?.invoke(text)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val code = response?.code
                    if (code == 429) {
                        val retryAfter = response.header("Retry-After")
                        scope.launch {
                            rateLimitManager.recordRateLimit(engineId, retryAfter)
                        }
                        degrade("HTTP 429 rate-limited — degraded to frame sampling")
                    } else {
                        val reason = t.message ?: "HTTP ${code ?: "?"}"
                        degrade("Socket error ($reason) — degraded to frame sampling")
                    }
                    activeSocket = null
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    activeSocket = null
                    if (_state.value != LiveSessionState.DEGRADED) {
                        _state.value = LiveSessionState.OFF
                        _statusDetail.value = "Closed ($code) ${reason.ifBlank { "" }}".trim()
                    }
                    DebugLog.info("GeminiLive", "Closed code=$code reason=$reason")
                }
            }
        )
        return true
    }

    /**
     * Sends a periodic JPEG keyframe over the live socket when connected.
     * Returns false if not live so caller can fall back to standard Planner sampling.
     */
    fun sendKeyframeJpeg(jpegBytes: ByteArray): Boolean {
        val ws = activeSocket ?: return false
        if (_state.value != LiveSessionState.CONNECTED) return false
        val payload = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "mediaChunks",
                JSONArray().put(
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))
                )
            )
        )
        return ws.send(payload.toString())
    }

    fun disconnect(quiet: Boolean = false) {
        val ws = activeSocket
        activeSocket = null
        runCatching { ws?.close(1000, "user_stop") }
        if (!quiet) {
            _state.value = LiveSessionState.OFF
            _statusDetail.value = "Disconnected · Planner uses keyframe sampling"
            DebugLog.info("GeminiLive", "Disconnected by user")
        }
    }

    private fun degrade(reason: String, notifyCallback: Boolean = true) {
        _state.value = LiveSessionState.DEGRADED
        _statusDetail.value = reason
        DebugLog.warn("GeminiLive", reason)
        if (notifyCallback) {
            onDegradeToFrameSampling?.invoke(reason)
        }
    }
}
