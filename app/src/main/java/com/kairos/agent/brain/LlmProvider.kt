package com.kairos.agent.brain

import android.util.Base64
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.core.isLoopbackUrl
import com.kairos.agent.voice.RateLimitManager
import com.kairos.agent.voice.defaultVoiceHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

sealed interface LlmOutcome {
    data class Action(
        val action: AgentAction,
        val providerName: String,
        val usedVision: Boolean,
        val modelUsed: String = "",
        val latencyMs: Long = 0L,
        val rawJson: String = "",
        val promptTokens: Int = 0,
        val completionTokens: Int = 0
    ) : LlmOutcome
    data class Unavailable(val reason: String) : LlmOutcome
    data class RateLimited(val retryAfterSec: Int) : LlmOutcome
    data class Failed(val reason: String) : LlmOutcome
}

sealed interface TextChatOutcome {
    data class Reply(
        val content: String,
        val providerName: String,
        val modelUsed: String = ""
    ) : TextChatOutcome
    data class Unavailable(val reason: String) : TextChatOutcome
    data class RateLimited(val retryAfterSec: Int) : TextChatOutcome
    data class Failed(val reason: String) : TextChatOutcome
}

data class LlmEngineTestReport(
    val providerName: String,
    val passed: Boolean,
    val modelUsed: String,
    val detail: String,
    val elapsedMs: Long
)

data class ChatTurnMessage(
    val role: String, // "system", "user", "assistant"
    val content: String
)

interface LlmProvider {
    val providerId: String
    val displayName: String
    suspend fun decideNextAction(
        systemPrompt: String,
        userPrompt: String,
        jpegFrame: ByteArray?,
        settings: KairosSettings
    ): LlmOutcome

    suspend fun chatCompletion(
        messages: List<ChatTurnMessage>,
        jsonMode: Boolean,
        settings: KairosSettings
    ): TextChatOutcome
}

/**
 * Shared OpenAI-compatible LLM provider supporting Cerebras, Mistral, Groq, OpenRouter,
 * and custom endpoints. Enforces session-disable on HTTP 401/403/404 (bad key / model_not_found),
 * respects Retry-After / 60s transient cooldowns on HTTP 429, and never retries storms on 5xx/timeouts.
 */
open class OpenAiCompatibleLlmProvider(
    override val providerId: String,
    override val displayName: String,
    private val client: OkHttpClient,
    private val rateLimitManager: RateLimitManager,
    private val isEnabled: (KairosSettings) -> Boolean,
    private val apiKeyProvider: (KairosSettings) -> String,
    private val baseUrlProvider: (KairosSettings) -> String,
    private val modelProvider: (KairosSettings) -> String,
    private val fallbackModels: (KairosSettings) -> List<String> = { emptyList() },
    private val visionModelProvider: (KairosSettings) -> String = { "" },
    private val isOpenRouter: Boolean = false
) : LlmProvider {

    private fun fingerprint(baseUrl: String, model: String, key: String): String =
        "$baseUrl|$model|${key.hashCode()}"

    override suspend fun decideNextAction(
        systemPrompt: String,
        userPrompt: String,
        jpegFrame: ByteArray?,
        settings: KairosSettings
    ): LlmOutcome = withContext(Dispatchers.IO) {
        if (!isEnabled(settings)) {
            return@withContext LlmOutcome.Unavailable("$displayName disabled in Settings")
        }
        val key = apiKeyProvider(settings).trim()
        val baseUrl = baseUrlProvider(settings).trimEnd('/')
        val visionModel = visionModelProvider(settings).trim()
        val useVision = jpegFrame != null && visionModel.isNotBlank()
        val primaryModel = (if (useVision) visionModel else modelProvider(settings)).trim()
        if (key.isEmpty() || baseUrl.isEmpty() || primaryModel.isEmpty()) {
            return@withContext LlmOutcome.Unavailable("$displayName key/base URL/model not configured")
        }
        val fp = fingerprint(baseUrl, primaryModel, key)
        if (rateLimitManager.isSessionDisabled(providerId, fp)) {
            return@withContext LlmOutcome.Unavailable("$displayName disabled for session: ${rateLimitManager.sessionDisabledReason(providerId).orEmpty()}")
        }
        if (rateLimitManager.isBlocked(providerId)) {
            return@withContext LlmOutcome.RateLimited(rateLimitManager.remainingSeconds(providerId))
        }

        val url = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"
        val models = if (useVision) {
            listOf(primaryModel)
        } else {
            (listOf(primaryModel) + fallbackModels(settings)).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        }

        val userContent: Any = if (useVision && jpegFrame != null) {
            val b64 = Base64.encodeToString(jpegFrame, Base64.NO_WRAP)
            JSONArray()
                .put(JSONObject().put("type", "text").put("text", userPrompt))
                .put(
                    JSONObject()
                        .put("type", "image_url")
                        .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64"))
                )
        } else {
            userPrompt
        }

        var lastOut: LlmOutcome = LlmOutcome.Failed("No $displayName model succeeded")
        for ((index, model) in models.withIndex()) {
            val messages = JSONArray()
                .put(JSONObject().put("role", "system").put("content", systemPrompt))
                .put(JSONObject().put("role", "user").put("content", userContent))
            val out = executeOpenAiActionWithRetries(
                client = client,
                rateLimitManager = rateLimitManager,
                providerId = providerId,
                displayName = displayName,
                modelName = model,
                url = url,
                key = key,
                messages = messages,
                temperature = 0.1,
                useJsonFormat = true,
                usedVision = useVision,
                isOpenRouter = isOpenRouter
            )
            when (out) {
                is LlmOutcome.Action -> return@withContext out
                is LlmOutcome.RateLimited -> {
                    lastOut = out
                    if (isOpenRouter && index < models.lastIndex) {
                        DebugLog.warn(displayName, "$model rate-limited — falling back to ${models[index + 1]}")
                        continue
                    }
                    return@withContext out
                }
                is LlmOutcome.Failed -> {
                    lastOut = out
                    if (isAuthForbiddenError(out.reason)) {
                        rateLimitManager.disableForSession(providerId, fp, out.reason)
                        return@withContext out
                    }
                    val canTryFallback = index < models.lastIndex && (
                        isModelNotFoundOrDeprecated(out.reason) ||
                            (isOpenRouter && shouldFallbackOpenRouterModel(out.reason))
                        )
                    if (canTryFallback) {
                        DebugLog.warn(displayName, "Model $model unavailable (${out.reason.take(90)}) — trying ${models[index + 1]}")
                        continue
                    }
                    if (isModelNotFoundOrDeprecated(out.reason)) {
                        rateLimitManager.disableForSession(providerId, fp, out.reason)
                    }
                    return@withContext out
                }
                is LlmOutcome.Unavailable -> lastOut = out
            }
        }
        lastOut
    }

    override suspend fun chatCompletion(
        messages: List<ChatTurnMessage>,
        jsonMode: Boolean,
        settings: KairosSettings
    ): TextChatOutcome = withContext(Dispatchers.IO) {
        if (!isEnabled(settings)) {
            return@withContext TextChatOutcome.Unavailable("$displayName disabled in Settings")
        }
        val key = apiKeyProvider(settings).trim()
        val baseUrl = baseUrlProvider(settings).trimEnd('/')
        val primaryModel = modelProvider(settings).trim()
        if (key.isEmpty() || baseUrl.isEmpty() || primaryModel.isEmpty()) {
            return@withContext TextChatOutcome.Unavailable("$displayName text model/key not configured")
        }
        val fp = fingerprint(baseUrl, primaryModel, key)
        if (rateLimitManager.isSessionDisabled(providerId, fp)) {
            return@withContext TextChatOutcome.Unavailable("$displayName disabled for session: ${rateLimitManager.sessionDisabledReason(providerId).orEmpty()}")
        }
        if (rateLimitManager.isBlocked(providerId)) {
            return@withContext TextChatOutcome.RateLimited(rateLimitManager.remainingSeconds(providerId))
        }

        val url = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"
        val models = (listOf(primaryModel) + fallbackModels(settings)).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val msgArray = JSONArray().apply {
            messages.forEach { put(JSONObject().put("role", it.role).put("content", it.content)) }
        }

        var lastOut: TextChatOutcome = TextChatOutcome.Failed("No $displayName model succeeded")
        for ((index, model) in models.withIndex()) {
            val out = executeOpenAiChatWithRetries(
                client = client,
                rateLimitManager = rateLimitManager,
                providerId = providerId,
                displayName = displayName,
                modelName = model,
                url = url,
                key = key,
                messages = msgArray,
                temperature = 0.2,
                useJsonFormat = jsonMode,
                isOpenRouter = isOpenRouter
            )
            when (out) {
                is TextChatOutcome.Reply -> return@withContext out
                is TextChatOutcome.RateLimited -> {
                    lastOut = out
                    if (isOpenRouter && index < models.lastIndex) {
                        DebugLog.warn(displayName, "$model rate-limited — falling back to ${models[index + 1]}")
                        continue
                    }
                    return@withContext out
                }
                is TextChatOutcome.Failed -> {
                    lastOut = out
                    if (isAuthForbiddenError(out.reason)) {
                        rateLimitManager.disableForSession(providerId, fp, out.reason)
                        return@withContext out
                    }
                    val canTryFallback = index < models.lastIndex && (
                        isModelNotFoundOrDeprecated(out.reason) ||
                            (isOpenRouter && shouldFallbackOpenRouterModel(out.reason))
                        )
                    if (canTryFallback) {
                        DebugLog.warn(displayName, "Chat model $model unavailable (${out.reason.take(90)}) — trying ${models[index + 1]}")
                        continue
                    }
                    if (isModelNotFoundOrDeprecated(out.reason)) {
                        rateLimitManager.disableForSession(providerId, fp, out.reason)
                    }
                    return@withContext out
                }
                is TextChatOutcome.Unavailable -> lastOut = out
            }
        }
        lastOut
    }
}

class GroqLlmProvider(
    client: OkHttpClient,
    rateLimitManager: RateLimitManager
) : OpenAiCompatibleLlmProvider(
    providerId = "groq_llm",
    displayName = "Groq",
    client = client,
    rateLimitManager = rateLimitManager,
    isEnabled = { it.groqEnabled },
    apiKeyProvider = { it.groqApiKey },
    baseUrlProvider = { it.effectiveGroqBaseUrl() },
    modelProvider = { it.effectiveGroqTextModel() },
    fallbackModels = { listOf(AgentConfig.DEFAULT_GROQ_TEXT_MODEL) },
    visionModelProvider = { it.effectiveGroqVisionModel() },
    isOpenRouter = false
)

class GeminiLlmProvider(
    private val client: OkHttpClient,
    private val rateLimitManager: RateLimitManager
) : LlmProvider {
    override val providerId: String = "gemini_llm"
    override val displayName: String = "Gemini"

    override suspend fun decideNextAction(
        systemPrompt: String,
        userPrompt: String,
        jpegFrame: ByteArray?,
        settings: KairosSettings
    ): LlmOutcome = withContext(Dispatchers.IO) {
        if (!settings.geminiEnabled) {
            return@withContext LlmOutcome.Unavailable("Gemini disabled in Settings")
        }
        val key = settings.geminiApiKey.trim()
        val baseUrl = settings.effectiveGeminiBaseUrl().trimEnd('/')
        val primaryModel = settings.effectiveGeminiPlannerModel()
            .ifBlank { settings.effectiveGeminiVisionModel() }
            .ifBlank { settings.effectiveGeminiTextModel() }
            .trim()
        val useVision = jpegFrame != null
        if (key.isEmpty() || baseUrl.isEmpty() || primaryModel.isEmpty()) {
            return@withContext LlmOutcome.Unavailable("Gemini key/endpoint/planner model not configured")
        }
        val fp = "$baseUrl|$primaryModel|${key.hashCode()}"
        if (rateLimitManager.isSessionDisabled(providerId, fp)) {
            return@withContext LlmOutcome.Unavailable("Gemini disabled for session: ${rateLimitManager.sessionDisabledReason(providerId).orEmpty()}")
        }
        if (rateLimitManager.isBlocked(providerId)) {
            return@withContext LlmOutcome.RateLimited(rateLimitManager.remainingSeconds(providerId))
        }

        val candidates = listOf(primaryModel, AgentConfig.DEFAULT_GEMINI_PLANNER_MODEL, AgentConfig.DEFAULT_GEMINI_VISION_MODEL).distinct()
        val parts = JSONArray().put(JSONObject().put("text", "$systemPrompt\n\n$userPrompt"))
        if (useVision && jpegFrame != null) {
            val b64 = Base64.encodeToString(jpegFrame, Base64.NO_WRAP)
            parts.put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", b64)
                )
            )
        }

        var lastOut: LlmOutcome = LlmOutcome.Failed("No Gemini planner model succeeded")
        for (model in candidates) {
            val out = callGeminiAction(baseUrl, model, key, parts, useJsonMime = true, useVision = useVision)
            when (out) {
                is LlmOutcome.Action, is LlmOutcome.RateLimited -> return@withContext out
                is LlmOutcome.Failed -> {
                    lastOut = out
                    if (isAuthForbiddenError(out.reason)) {
                        rateLimitManager.disableForSession(providerId, fp, out.reason)
                        return@withContext out
                    }
                    if (isModelNotFoundOrDeprecated(out.reason) || isTransientOverloadError(out.reason)) {
                        DebugLog.warn("GeminiLLM", "Planner model $model unavailable/overloaded (${out.reason.take(80)}) — rotating immediately")
                        continue
                    }
                    return@withContext lastOut
                }
                is LlmOutcome.Unavailable -> lastOut = out
            }
        }
        if (lastOut is LlmOutcome.Failed && isModelNotFoundOrDeprecated(lastOut.reason)) {
            rateLimitManager.disableForSession(providerId, fp, lastOut.reason)
        }
        lastOut
    }

    private suspend fun callGeminiAction(
        baseUrl: String,
        model: String,
        key: String,
        parts: JSONArray,
        useJsonMime: Boolean,
        useVision: Boolean
    ): LlmOutcome {
        val url = "$baseUrl/models/$model:generateContent?key=$key"
        val genCfg = JSONObject().put("temperature", 0.1)
        if (useJsonMime) genCfg.put("responseMimeType", "application/json")
        val payload = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put("generationConfig", genCfg)
        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val startMs = System.currentTimeMillis()
        return try {
            client.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 429) {
                    rateLimitManager.recordRateLimit(providerId, resp.header("Retry-After"), raw)
                    return LlmOutcome.RateLimited(rateLimitManager.remainingSeconds(providerId))
                }
                if (!resp.isSuccessful) {
                    return LlmOutcome.Failed("HTTP ${resp.code} ($model): ${raw.take(200)}")
                }
                val text = extractGeminiCandidateTextOrCall(raw)
                val action = parseActionJson(text)
                    ?: return LlmOutcome.Failed("Invalid JSON action: ${text.take(100)}")
                val (inTok, outTok) = extractGeminiUsageTokens(raw)
                val elapsed = System.currentTimeMillis() - startMs
                DebugLog.info("GeminiLLM", "model=$model latency=${elapsed}ms tok=${inTok}in/${outTok}out vision=$useVision")
                LlmOutcome.Action(
                    action = action,
                    providerName = displayName,
                    usedVision = useVision,
                    modelUsed = model,
                    latencyMs = elapsed,
                    rawJson = text.trim(),
                    promptTokens = inTok,
                    completionTokens = outTok
                )
            }
        } catch (t: Throwable) {
            LlmOutcome.Failed(t.message ?: "Network error")
        }
    }

    override suspend fun chatCompletion(
        messages: List<ChatTurnMessage>,
        jsonMode: Boolean,
        settings: KairosSettings
    ): TextChatOutcome = withContext(Dispatchers.IO) {
        if (!settings.geminiEnabled) {
            return@withContext TextChatOutcome.Unavailable("Gemini disabled in Settings")
        }
        val key = settings.geminiApiKey.trim()
        val baseUrl = settings.effectiveGeminiBaseUrl().trimEnd('/')
        val primaryModel = settings.effectiveGeminiTextModel().trim()
        if (key.isEmpty() || baseUrl.isEmpty() || primaryModel.isEmpty()) {
            return@withContext TextChatOutcome.Unavailable("Gemini text model/key not configured")
        }
        val fp = "$baseUrl|$primaryModel|${key.hashCode()}"
        if (rateLimitManager.isSessionDisabled(providerId, fp)) {
            return@withContext TextChatOutcome.Unavailable("Gemini disabled for session: ${rateLimitManager.sessionDisabledReason(providerId).orEmpty()}")
        }
        if (rateLimitManager.isBlocked(providerId)) {
            return@withContext TextChatOutcome.RateLimited(rateLimitManager.remainingSeconds(providerId))
        }

        val candidates = listOf(primaryModel, AgentConfig.DEFAULT_GEMINI_TEXT_MODEL).distinct()
        val systemText = messages.filter { it.role == "system" }.joinToString("\n\n") { it.content }
        val nonSystem = mutableListOf<Pair<String, String>>()
        for (msg in messages.filter { it.role != "system" && it.content.isNotBlank() }) {
            val geminiRole = if (msg.role == "assistant") "model" else "user"
            val prev = nonSystem.lastOrNull()
            if (prev != null && prev.first == geminiRole) {
                nonSystem[nonSystem.lastIndex] = geminiRole to "${prev.second}\n${msg.content}"
            } else {
                nonSystem.add(geminiRole to msg.content)
            }
        }
        while (nonSystem.isNotEmpty() && nonSystem.first().first != "user") {
            nonSystem.removeAt(0)
        }
        val contents = JSONArray().apply {
            nonSystem.forEach { (role, text) ->
                put(
                    JSONObject()
                        .put("role", role)
                        .put("parts", JSONArray().put(JSONObject().put("text", text)))
                )
            }
        }

        var lastOut: TextChatOutcome = TextChatOutcome.Failed("No Gemini text model succeeded")
        for (model in candidates) {
            val out = callGeminiChat(baseUrl, model, key, systemText, contents, useJsonMime = jsonMode)
            when (out) {
                is TextChatOutcome.Reply, is TextChatOutcome.RateLimited -> return@withContext out
                is TextChatOutcome.Failed -> {
                    if (isAuthForbiddenError(out.reason)) {
                        rateLimitManager.disableForSession(providerId, fp, out.reason)
                        return@withContext out
                    }
                    if (jsonMode && shouldRetryWithoutResponseFormat(out.reason)) {
                        DebugLog.warn("GeminiLLM", "Retrying chat $model without responseMimeType")
                        val retry = callGeminiChat(baseUrl, model, key, systemText, contents, useJsonMime = false)
                        if (retry is TextChatOutcome.Reply || retry is TextChatOutcome.RateLimited) return@withContext retry
                        lastOut = retry
                    } else {
                        lastOut = out
                    }
                    if (isModelNotFoundOrDeprecated(out.reason) || isTransientOverloadError(out.reason)) {
                        DebugLog.warn("GeminiLLM", "Chat model $model unavailable/overloaded (${out.reason.take(80)}) — rotating immediately")
                        continue
                    }
                    return@withContext lastOut
                }
                is TextChatOutcome.Unavailable -> lastOut = out
            }
        }
        if (lastOut is TextChatOutcome.Failed && isModelNotFoundOrDeprecated(lastOut.reason)) {
            rateLimitManager.disableForSession(providerId, fp, lastOut.reason)
        }
        lastOut
    }

    private suspend fun callGeminiChat(
        baseUrl: String,
        model: String,
        key: String,
        systemText: String,
        contents: JSONArray,
        useJsonMime: Boolean
    ): TextChatOutcome {
        val url = "$baseUrl/models/$model:generateContent?key=$key"
        val genCfg = JSONObject().put("temperature", 0.2)
        if (useJsonMime) genCfg.put("responseMimeType", "application/json")
        val payload = JSONObject()
            .put("contents", contents)
            .put("generationConfig", genCfg)
        if (systemText.isNotBlank()) {
            payload.put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemText)))
            )
        }
        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return try {
            client.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 429) {
                    rateLimitManager.recordRateLimit(providerId, resp.header("Retry-After"), raw)
                    return TextChatOutcome.RateLimited(rateLimitManager.remainingSeconds(providerId))
                }
                if (!resp.isSuccessful) {
                    return TextChatOutcome.Failed("HTTP ${resp.code} ($model): ${raw.take(200)}")
                }
                val text = cleanModelText(extractGeminiCandidateTextOrCall(raw))
                if (text.isBlank()) TextChatOutcome.Failed("Empty Gemini reply")
                else TextChatOutcome.Reply(text, displayName, modelUsed = model)
            }
        } catch (t: Throwable) {
            TextChatOutcome.Failed(t.message ?: "Network error")
        }
    }

    suspend fun webGroundedQuery(
        userPrompt: String,
        language: String,
        settings: KairosSettings
    ): TextChatOutcome = withContext(Dispatchers.IO) {
        if (rateLimitManager.isBlocked(providerId)) {
            return@withContext TextChatOutcome.RateLimited(rateLimitManager.remainingSeconds(providerId))
        }
        val key = settings.geminiApiKey.trim()
        val baseUrl = settings.effectiveGeminiBaseUrl().trimEnd('/')
        val primaryModel = settings.effectiveGeminiTextModel().trim()
        if (key.isEmpty() || baseUrl.isEmpty() || primaryModel.isEmpty()) {
            return@withContext TextChatOutcome.Unavailable("Configure Gemini API key & text model for web-grounded answers.")
        }

        val langRule = if (language == "ml") {
            "Answer clearly in Malayalam only."
        } else {
            "Answer clearly in English (concise first sentence suitable to be spoken aloud)."
        }
        val payload = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(
                        JSONObject().put(
                            "text",
                            "You are Kairos, a helpful tablet assistant. Use Google Search to answer accurately with up-to-date info. $langRule Keep the answer crisp (1-3 short sentences)."
                        )
                    )
                )
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                )
            )
            .put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
            .put("generationConfig", JSONObject().put("temperature", 0.2))

        val candidates = listOf(primaryModel, "gemini-2.5-flash", "gemini-2.5-flash-lite").distinct()
        var lastOut: TextChatOutcome = TextChatOutcome.Failed("Web search failed")
        for (model in candidates) {
            val url = "$baseUrl/models/$model:generateContent?key=$key"
            val request = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            try {
                client.newCall(request).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (resp.code == 429) {
                        rateLimitManager.recordRateLimit(providerId, resp.header("Retry-After"), raw)
                        return@withContext TextChatOutcome.RateLimited(rateLimitManager.remainingSeconds(providerId))
                    }
                    if (resp.code == 404 || resp.code == 503 || resp.code == 502 || resp.code == 504) {
                        DebugLog.warn("GeminiSearch", "Model $model HTTP ${resp.code} — rotating to fallback")
                        lastOut = TextChatOutcome.Failed("HTTP ${resp.code} ($model): ${raw.take(160)}")
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        DebugLog.warn("GeminiSearch", "HTTP ${resp.code} ($model) body=${raw.take(280)}")
                        return@withContext TextChatOutcome.Failed("HTTP ${resp.code}: ${raw.take(160)}")
                    }
                    val text = cleanModelText(extractGeminiCandidateTextOrCall(raw))
                    if (text.isBlank()) {
                        return@withContext TextChatOutcome.Failed("Empty grounded reply")
                    } else {
                        return@withContext TextChatOutcome.Reply(text, "Gemini Web", modelUsed = model)
                    }
                }
            } catch (t: Throwable) {
                return@withContext TextChatOutcome.Failed(t.message ?: "Network error")
            }
        }
        lastOut
    }
}

class OpenRouterLlmProvider(
    client: OkHttpClient,
    rateLimitManager: RateLimitManager
) : OpenAiCompatibleLlmProvider(
    providerId = "openrouter_llm",
    displayName = "OpenRouter",
    client = client,
    rateLimitManager = rateLimitManager,
    isEnabled = { it.openRouterEnabled },
    apiKeyProvider = { it.openRouterApiKey },
    baseUrlProvider = { it.effectiveOpenRouterBaseUrl() },
    modelProvider = { it.effectiveOpenRouterModel() },
    fallbackModels = { listOf(AgentConfig.DEFAULT_OPENROUTER_MODEL) },
    isOpenRouter = true
)

class CerebrasLlmProvider(
    client: OkHttpClient,
    rateLimitManager: RateLimitManager
) : OpenAiCompatibleLlmProvider(
    providerId = "cerebras_llm",
    displayName = "Cerebras",
    client = client,
    rateLimitManager = rateLimitManager,
    isEnabled = { it.cerebrasEnabled },
    apiKeyProvider = { it.cerebrasApiKey },
    baseUrlProvider = { it.effectiveCerebrasBaseUrl() },
    modelProvider = { it.effectiveCerebrasModel() },
    fallbackModels = { listOf(AgentConfig.DEFAULT_CEREBRAS_MODEL) },
    isOpenRouter = false
)

class MistralLlmProvider(
    client: OkHttpClient,
    rateLimitManager: RateLimitManager
) : OpenAiCompatibleLlmProvider(
    providerId = "mistral_llm",
    displayName = "Mistral",
    client = client,
    rateLimitManager = rateLimitManager,
    isEnabled = { it.mistralEnabled },
    apiKeyProvider = { it.mistralApiKey },
    baseUrlProvider = { it.effectiveMistralBaseUrl() },
    modelProvider = { it.effectiveMistralModel() },
    fallbackModels = { listOf(AgentConfig.DEFAULT_MISTRAL_MODEL) },
    isOpenRouter = false
)

/**
 * Optional last-resort OpenAI-compatible loopback LLM provider (default 127.0.0.1).
 * Disabled unless explicitly toggled ON; enforces loopback host, short timeouts,
 * retryOnConnectionFailure(false), single attempt, and a brief cooldown on errors
 * to eliminate retry storms when no local server is running.
 */
class LocalLoopbackLlmProvider(
    baseClient: OkHttpClient
) : LlmProvider {
    override val providerId: String = "local_loopback"
    override val displayName: String = "Local Loopback"

    private val localClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(AgentConfig.LOCAL_LLM_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(AgentConfig.LOCAL_LLM_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(AgentConfig.LOCAL_LLM_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(AgentConfig.LOCAL_LLM_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val cooldownUntilMs = AtomicLong(0L)
    @Volatile
    private var lastBaseUrl: String = ""

    fun clearCooldown() {
        cooldownUntilMs.set(0L)
    }

    private fun remainingCooldownSec(baseUrl: String): Int {
        if (baseUrl != lastBaseUrl) {
            lastBaseUrl = baseUrl
            cooldownUntilMs.set(0L)
            return 0
        }
        val remMs = cooldownUntilMs.get() - System.currentTimeMillis()
        return if (remMs <= 0L) 0 else ((remMs + 999L) / 1000L).toInt()
    }

    private fun tripCooldown() {
        cooldownUntilMs.set(System.currentTimeMillis() + AgentConfig.LOCAL_LLM_FAILURE_COOLDOWN_MS)
    }

    override suspend fun decideNextAction(
        systemPrompt: String,
        userPrompt: String,
        jpegFrame: ByteArray?,
        settings: KairosSettings
    ): LlmOutcome = withContext(Dispatchers.IO) {
        if (jpegFrame != null) {
            return@withContext LlmOutcome.Unavailable("Local loopback is text-only fallback")
        }
        val chatOut = chatCompletion(
            messages = listOf(
                ChatTurnMessage("system", systemPrompt),
                ChatTurnMessage("user", userPrompt)
            ),
            jsonMode = true,
            settings = settings
        )
        when (chatOut) {
            is TextChatOutcome.Reply -> {
                val action = parseActionJson(chatOut.content)
                    ?: return@withContext LlmOutcome.Failed("Invalid JSON action from loopback: ${chatOut.content.take(100)}")
                LlmOutcome.Action(
                    action = action,
                    providerName = displayName,
                    usedVision = false,
                    modelUsed = chatOut.modelUsed,
                    rawJson = chatOut.content.trim()
                )
            }
            is TextChatOutcome.Unavailable -> LlmOutcome.Unavailable(chatOut.reason)
            is TextChatOutcome.RateLimited -> LlmOutcome.RateLimited(chatOut.retryAfterSec)
            is TextChatOutcome.Failed -> LlmOutcome.Failed(chatOut.reason)
        }
    }

    override suspend fun chatCompletion(
        messages: List<ChatTurnMessage>,
        jsonMode: Boolean,
        settings: KairosSettings
    ): TextChatOutcome = withContext(Dispatchers.IO) {
        if (!settings.localLlmEnabled) {
            return@withContext TextChatOutcome.Unavailable("Local loopback LLM disabled")
        }
        val baseUrl = settings.effectiveLocalLlmBaseUrl().trimEnd('/')
        if (!isLoopbackUrl(baseUrl)) {
            return@withContext TextChatOutcome.Unavailable("Local LLM URL must use 127.0.0.1, localhost, or ::1")
        }
        val waitSec = remainingCooldownSec(baseUrl)
        if (waitSec > 0) {
            return@withContext TextChatOutcome.RateLimited(waitSec)
        }
        val model = settings.effectiveLocalLlmModel()
        val url = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"
        val msgArray = JSONArray().apply {
            messages.forEach { put(JSONObject().put("role", it.role).put("content", it.content)) }
        }
        // Zero retries and no strict response_format retry loop to avoid hammering local server
        val body = buildOpenAiBody(
            modelName = model,
            messages = msgArray,
            temperature = 0.2,
            useJsonFormat = jsonMode
        )
        val request = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        try {
            localClient.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    tripCooldown()
                    return@withContext TextChatOutcome.Failed("Loopback HTTP ${resp.code}: ${raw.take(160)}")
                }
                val content = extractOpenAiMessageContent(raw)
                if (content.isBlank()) {
                    tripCooldown()
                    TextChatOutcome.Failed("Empty reply from local loopback")
                } else {
                    clearCooldown()
                    TextChatOutcome.Reply(content, displayName, modelUsed = model)
                }
            }
        } catch (t: Throwable) {
            tripCooldown()
            DebugLog.warn("LocalLLM", "Loopback unreachable (cooldown ${AgentConfig.LOCAL_LLM_FAILURE_COOLDOWN_MS / 1000}s): ${t.message}")
            TextChatOutcome.Failed(t.message ?: "Local loopback unreachable")
        }
    }
}

class ProviderChain(
    private val rateLimitManager: RateLimitManager,
    client: OkHttpClient = defaultVoiceHttpClient(),
    val latencyTracker: ProviderLatencyTracker = ProviderLatencyTracker()
) {
    // Free-tier failover timeouts: 8s fast routing/chat, 12s complex planning/vision
    private val textClient: OkHttpClient = client.newBuilder()
        .connectTimeout(AgentConfig.HTTP_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(AgentConfig.TEXT_PROVIDER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(AgentConfig.TEXT_PROVIDER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(AgentConfig.TEXT_PROVIDER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    private val plannerClient: OkHttpClient = client.newBuilder()
        .connectTimeout(AgentConfig.HTTP_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(AgentConfig.PLANNER_PROVIDER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(AgentConfig.PLANNER_PROVIDER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(AgentConfig.PLANNER_PROVIDER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    private val visionClient: OkHttpClient = client.newBuilder()
        .connectTimeout(AgentConfig.HTTP_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(AgentConfig.VISION_PROVIDER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(AgentConfig.VISION_PROVIDER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(AgentConfig.VISION_PROVIDER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    var lastActiveProvider: String = "unstarted"
        private set

    @Volatile
    var lastStage: String = "planner"
        private set

    @Volatile
    var lastHttpStatus: String = "none"
        private set

    @Volatile
    var lastAttemptedProviders: List<String> = emptyList()
        private set

    @Volatile
    var lastTurnStartedAtMs: Long = 0L
        private set

    private val cerebrasChatProvider = CerebrasLlmProvider(textClient, rateLimitManager)
    private val cerebrasPlannerProvider = CerebrasLlmProvider(plannerClient, rateLimitManager)
    private val mistralChatProvider = MistralLlmProvider(textClient, rateLimitManager)
    private val mistralPlannerProvider = MistralLlmProvider(plannerClient, rateLimitManager)
    private val groqChatProvider = GroqLlmProvider(textClient, rateLimitManager)
    private val groqPlannerProvider = GroqLlmProvider(plannerClient, rateLimitManager)
    private val groqVisionProvider = GroqLlmProvider(visionClient, rateLimitManager)
    private val geminiProvider = GeminiLlmProvider(textClient, rateLimitManager)
    private val geminiPlannerProvider = GeminiLlmProvider(plannerClient, rateLimitManager)
    private val geminiVisionProvider = GeminiLlmProvider(visionClient, rateLimitManager)
    private val openRouterChatProvider = OpenRouterLlmProvider(textClient, rateLimitManager)
    private val openRouterPlannerProvider = OpenRouterLlmProvider(plannerClient, rateLimitManager)
    private val localLoopbackProvider = LocalLoopbackLlmProvider(textClient)

    // Default ordered failover chain: Cerebras -> Mistral -> Groq -> Gemini -> OpenRouter
    private val plannerProviders: List<LlmProvider> = listOf(
        cerebrasPlannerProvider,
        mistralPlannerProvider,
        groqPlannerProvider,
        geminiPlannerProvider,
        openRouterPlannerProvider
    )

    private val chatProviders: List<LlmProvider> = listOf(
        cerebrasChatProvider,
        mistralChatProvider,
        groqChatProvider,
        geminiProvider,
        openRouterChatProvider
    )

    private val _activePlannerModel = MutableStateFlow("Cerebras (standby)")
    val activePlannerModel: StateFlow<String> = _activePlannerModel.asStateFlow()

    private val _fallbackBanner = MutableStateFlow<String?>(null)
    val fallbackBanner: StateFlow<String?> = _fallbackBanner.asStateFlow()

    fun beginTurn(stage: String = "planner") {
        lastStage = stage
        lastHttpStatus = "none"
        lastAttemptedProviders = emptyList()
        lastActiveProvider = "unstarted"
        lastTurnStartedAtMs = System.currentTimeMillis()
    }

    fun buildTimeoutMessage(elapsedMs: Long, showedCard: Boolean = false): String {
        val elapsedSec = ((elapsedMs + 500L) / 1000L).coerceAtLeast(1L)
        val attempted = lastAttemptedProviders.filter { it.isNotBlank() && it != "none" && it != "unstarted" }
        val namedProvider = when {
            attempted.isNotEmpty() -> attempted.joinToString(" → ")
            lastActiveProvider.isNotBlank() && lastActiveProvider != "none" && lastActiveProvider != "unstarted" -> lastActiveProvider
            else -> "no configured provider"
        }
        val statusPart = if (lastHttpStatus.isNotBlank() && lastHttpStatus != "none") ", last status $lastHttpStatus" else ""
        val core = "Timed out waiting for $namedProvider ($lastStage, ${elapsedSec}s$statusPart)"
        return if (showedCard) {
            "$core. Review the card below to Run or Cancel."
        } else {
            "$core. Please try again or reorder providers in Settings."
        }
    }

    private fun noteAttempt(provider: LlmProvider, stage: String) {
        lastActiveProvider = provider.displayName
        lastStage = stage
        val cur = lastAttemptedProviders
        if (provider.displayName !in cur) {
            lastAttemptedProviders = cur + provider.displayName
        }
    }

    private fun captureHttpStatus(reason: String) {
        val m = Regex("""HTTP\s+\d{3}""").find(reason)
        if (m != null) {
            lastHttpStatus = m.value
        } else if ("timeout" in reason.lowercase() || "timed out" in reason.lowercase()) {
            lastHttpStatus = "timeout"
        }
    }

    private fun orderedProviders(
        base: List<LlmProvider>,
        settings: KairosSettings,
        stage: String,
        useVision: Boolean = false
    ): List<LlmProvider> {
        val orderedIds = latencyTracker.orderIds(
            availableIds = base.map { it.providerId },
            mode = settings.providerOrderMode,
            manualOrderCsv = settings.manualProviderOrder,
            stage = stage
        )
        val map = base.associateBy { it.providerId }
        return orderedIds.mapNotNull { id ->
            val p = map[id] ?: return@mapNotNull null
            if (useVision) {
                when (p.providerId) {
                    "gemini_llm" -> geminiVisionProvider
                    "groq_llm" -> groqVisionProvider
                    else -> p
                }
            } else p
        }
    }

    /** Public helper exposing the active ordered failover chain for diagnostics & unit tests. */
    fun orderedChainIds(
        settings: KairosSettings,
        stage: String = "planner",
        useVision: Boolean = false
    ): List<String> {
        val base = if (stage == "chat") chatProviders else plannerProviders
        return orderedProviders(base, settings, stage, useVision)
            .filter { isProviderConfigured(it, settings) }
            .map { it.providerId }
    }

    private fun configFingerprintFor(providerId: String, settings: KairosSettings): String = when (providerId) {
        "cerebras_llm" -> "${settings.effectiveCerebrasBaseUrl().trimEnd('/')}|${settings.effectiveCerebrasModel()}|${settings.cerebrasApiKey.trim().hashCode()}"
        "mistral_llm" -> "${settings.effectiveMistralBaseUrl().trimEnd('/')}|${settings.effectiveMistralModel()}|${settings.mistralApiKey.trim().hashCode()}"
        "groq_llm" -> "${settings.effectiveGroqBaseUrl().trimEnd('/')}|${settings.effectiveGroqTextModel()}|${settings.groqApiKey.trim().hashCode()}"
        "gemini_llm" -> "${settings.effectiveGeminiBaseUrl().trimEnd('/')}|${settings.effectiveGeminiPlannerModel()}|${settings.geminiApiKey.trim().hashCode()}"
        "openrouter_llm" -> "${settings.effectiveOpenRouterBaseUrl().trimEnd('/')}|${settings.effectiveOpenRouterModel()}|${settings.openRouterApiKey.trim().hashCode()}"
        else -> ""
    }

    private fun isProviderConfigured(provider: LlmProvider, settings: KairosSettings): Boolean {
        val enabledAndKeyed = when (provider.providerId) {
            "cerebras_llm" -> settings.cerebrasEnabled && settings.cerebrasApiKey.isNotBlank()
            "mistral_llm" -> settings.mistralEnabled && settings.mistralApiKey.isNotBlank()
            "groq_llm" -> settings.groqEnabled && settings.groqApiKey.isNotBlank()
            "gemini_llm" -> settings.geminiEnabled && settings.geminiApiKey.isNotBlank()
            "openrouter_llm" -> settings.openRouterEnabled && settings.openRouterApiKey.isNotBlank()
            else -> settings.localLlmEnabled
        }
        if (!enabledAndKeyed) return false
        val fp = configFingerprintFor(provider.providerId, settings)
        return !rateLimitManager.isSessionDisabled(provider.providerId, fp.ifEmpty { null })
    }

    private fun recordPlannerHealth(provider: LlmProvider, modelUsed: String) {
        val label = "${provider.displayName}/$modelUsed"
        _activePlannerModel.value = label
        val demotion = latencyTracker.activeDemotionNote()
        _fallbackBanner.value = when {
            demotion != null -> demotion
            provider.providerId != "cerebras_llm" -> "Planner answered by: $label"
            else -> null
        }
    }

    fun clearFallbackBannerIfHealthy() {
        val demotion = latencyTracker.activeDemotionNote()
        if (demotion != null) {
            _fallbackBanner.value = demotion
            return
        }
        if (!rateLimitManager.isBlocked("cerebras_llm") && _fallbackBanner.value != null) {
            _fallbackBanner.value = null
            if (!_activePlannerModel.value.startsWith("Cerebras")) {
                _activePlannerModel.value = "Cerebras (ready)"
            }
        }
    }

    suspend fun decideNextAction(
        systemPrompt: String,
        userPrompt: String,
        jpegFrame: ByteArray?,
        settings: KairosSettings,
        skipProviderId: String? = null
    ): LlmOutcome {
        val useVision = jpegFrame != null
        val stage = if (useVision) "vision" else "planner"
        lastStage = stage
        val ordered = orderedProviders(plannerProviders, settings, stage, useVision)
            .filter { it.providerId != skipProviderId }
            .ifEmpty { orderedProviders(plannerProviders, settings, stage, useVision) }
        val configured = ordered.filter { isProviderConfigured(it, settings) }
        val pool = configured.ifEmpty { ordered }

        // Phase 6d: Hedged request when >=2 providers are configured (start backup after 6s)
        if (pool.size >= 2) {
            val primary = pool[0]
            val backup = pool[1]
            noteAttempt(primary, stage)
            val race = runHedgedRace(
                primaryName = primary.displayName,
                backupName = backup.displayName,
                hedgeDelayMs = AgentConfig.HEDGE_DELAY_MS,
                isValid = { it is LlmOutcome.Action && it.action.tool.isNotBlank() },
                primaryCall = {
                    val t0 = System.currentTimeMillis()
                    val out = primary.decideNextAction(systemPrompt, userPrompt, jpegFrame, settings)
                    val dt = System.currentTimeMillis() - t0
                    when (out) {
                        is LlmOutcome.Action -> {
                            latencyTracker.record(primary.providerId, stage, dt, true, out.modelUsed)
                            lastHttpStatus = "HTTP 200"
                        }
                        is LlmOutcome.Failed -> {
                            captureHttpStatus(out.reason)
                            latencyTracker.record(primary.providerId, stage, dt, false)
                        }
                        is LlmOutcome.RateLimited -> {
                            lastHttpStatus = "HTTP 429"
                            latencyTracker.record(primary.providerId, stage, dt, false)
                        }
                        else -> Unit
                    }
                    out
                },
                backupCall = {
                    noteAttempt(backup, stage)
                    val t0 = System.currentTimeMillis()
                    val out = backup.decideNextAction(systemPrompt, userPrompt, jpegFrame, settings)
                    val dt = System.currentTimeMillis() - t0
                    when (out) {
                        is LlmOutcome.Action -> {
                            latencyTracker.record(backup.providerId, stage, dt, true, out.modelUsed)
                            lastHttpStatus = "HTTP 200"
                        }
                        is LlmOutcome.Failed -> {
                            captureHttpStatus(out.reason)
                            latencyTracker.record(backup.providerId, stage, dt, false)
                        }
                        is LlmOutcome.RateLimited -> {
                            lastHttpStatus = "HTTP 429"
                            latencyTracker.record(backup.providerId, stage, dt, false)
                        }
                        else -> Unit
                    }
                    out
                },
                onHedge = { p, b, w, ms ->
                    DebugLog.logHedge(p, b, w, ms, stage)
                }
            )
            if (race.value is LlmOutcome.Action) {
                val winnerProv = if (race.winnerName == backup.displayName) backup else primary
                rateLimitManager.recordSuccess(winnerProv.providerId, race.elapsedMs)
                recordPlannerHealth(winnerProv, race.value.modelUsed)
                DebugLog.info(
                    "LLM",
                    "${race.value.providerName}(${race.value.modelUsed}) -> ${race.value.action.tool} (vision=${race.value.usedVision}, ${race.value.latencyMs}ms, tok=${race.value.promptTokens}in/${race.value.completionTokens}out, hedged=${race.hedged})"
                )
                return race.value
            }
            // Fall through to remaining providers if both primary and backup failed
            val remaining = pool.drop(2)
            if (remaining.isEmpty()) return race.value
            return trySequentialActionProviders(remaining, systemPrompt, userPrompt, jpegFrame, settings, stage, race.value)
        }

        return trySequentialActionProviders(pool, systemPrompt, userPrompt, jpegFrame, settings, stage, LlmOutcome.Unavailable("No LLM providers configured"))
    }

    private suspend fun trySequentialActionProviders(
        providers: List<LlmProvider>,
        systemPrompt: String,
        userPrompt: String,
        jpegFrame: ByteArray?,
        settings: KairosSettings,
        stage: String,
        initialLast: LlmOutcome
    ): LlmOutcome {
        var last: LlmOutcome = initialLast
        for (provider in providers) {
            noteAttempt(provider, stage)
            val t0 = System.currentTimeMillis()
            val out = provider.decideNextAction(systemPrompt, userPrompt, jpegFrame, settings)
            val elapsed = System.currentTimeMillis() - t0
            when (out) {
                is LlmOutcome.Action -> {
                    if (provider.providerId == "openrouter_llm" && out.action.tool.isBlank()) {
                        val repairPrompt = "$userPrompt\n\nREPAIR: Output EXACTLY one valid JSON object matching {\"thought\":\"[SG1] ...\",\"action\":\"<tool>\",\"args\":{...}}."
                        val repaired = provider.decideNextAction(systemPrompt, repairPrompt, jpegFrame, settings)
                        if (repaired is LlmOutcome.Action && repaired.action.tool.isNotBlank()) {
                            latencyTracker.record(provider.providerId, stage, System.currentTimeMillis() - t0, true, repaired.modelUsed)
                            rateLimitManager.recordSuccess(provider.providerId, System.currentTimeMillis() - t0)
                            recordPlannerHealth(provider, repaired.modelUsed)
                            return repaired
                        }
                        latencyTracker.record(provider.providerId, stage, elapsed, false)
                        rateLimitManager.recordFailure(provider.providerId, "OpenRouter schema invalid after repair retry")
                        last = LlmOutcome.Failed("OpenRouter schema invalid after repair retry")
                        continue
                    }
                    lastHttpStatus = "HTTP 200"
                    latencyTracker.record(provider.providerId, stage, elapsed, true, out.modelUsed)
                    rateLimitManager.recordSuccess(provider.providerId, elapsed)
                    recordPlannerHealth(provider, out.modelUsed)
                    DebugLog.info(
                        "LLM",
                        "${out.providerName}(${out.modelUsed}) -> ${out.action.tool} (vision=${out.usedVision}, ${out.latencyMs}ms, tok=${out.promptTokens}in/${out.completionTokens}out)"
                    )
                    return out
                }
                is LlmOutcome.Failed -> {
                    captureHttpStatus(out.reason)
                    val isJsonError = out.reason.startsWith("Invalid JSON")
                    if (isJsonError) {
                        DebugLog.warn("LLM", "${provider.displayName} invalid JSON — retrying once with repair prompt")
                        val repairPrompt = "$userPrompt\n\nERROR: Your last response was invalid JSON. Respond with EXACTLY one valid JSON object matching {\"thought\":\"...\",\"action\":\"...\",\"args\":{...},\"expect\":{...}}."
                        val retry = provider.decideNextAction(systemPrompt, repairPrompt, jpegFrame, settings)
                        if (retry is LlmOutcome.Action) {
                            latencyTracker.record(provider.providerId, stage, System.currentTimeMillis() - t0, true, retry.modelUsed)
                            rateLimitManager.recordSuccess(provider.providerId, System.currentTimeMillis() - t0)
                            recordPlannerHealth(provider, retry.modelUsed)
                            return retry
                        }
                        latencyTracker.record(provider.providerId, stage, elapsed, false)
                        rateLimitManager.recordFailure(provider.providerId, (retry as? LlmOutcome.Failed)?.reason ?: "invalid JSON")
                        last = retry
                    } else {
                        latencyTracker.record(provider.providerId, stage, elapsed, false)
                        if (isTransientOverloadError(out.reason)) {
                            DebugLog.warn("LLM", "${provider.displayName} transient overload (${out.reason.take(80)}) — non-fatal, skipping/rotating")
                        } else {
                            rateLimitManager.recordFailure(provider.providerId, out.reason)
                            DebugLog.warn("LLM", "${provider.displayName} failed: ${out.reason}")
                        }
                        last = out
                    }
                }
                is LlmOutcome.RateLimited -> {
                    lastHttpStatus = "HTTP 429"
                    latencyTracker.record(provider.providerId, stage, elapsed, false)
                    DebugLog.warn("LLM", "${provider.displayName} rate-limited ${out.retryAfterSec}s")
                    last = out
                }
                is LlmOutcome.Unavailable -> {
                    last = out
                }
            }
        }
        return last
    }

    /**
     * Phase 5d intent-frame extractor: LLM ONLY returns JSON {intent, slots, confidence}.
     * Code owns missing-slot checks, state transitions, and EN/ML question templates.
     */
    suspend fun extractIntentFrame(
        userText: String,
        pendingTask: PendingTask?,
        settings: KairosSettings
    ): IntentFrameResult? {
        val pool = orderedProviders(chatProviders, settings, stage = "chat")
            .filter { isProviderConfigured(it, settings) }
        if (pool.isEmpty()) return null

        val sys = """
            Extract the user's intent frame as STRICT JSON ONLY:
            {"intent":"send_voice_message|draft_message|send_message|call|create_event|set_alarm|set_timer|open_app|forward_message|web_search|play_media_search|share_item|chat","slots":{},"confidence":0.0}
            Rules:
            - Do NOT write questions or explanations.
            - Supported slot keys: app, contact, audioMode (tts_text|record_now|file), text, title, date, time, allDay, seconds, label, query, selectionCriteria, video.
            - An "event", "meeting", "appointment", or "calendar" item MUST be create_event, NEVER set_alarm or open_app.
            - A "draft", "compose", or "prepare" message MUST be draft_message, NEVER send_message.
            - If the user asks for multiple steps (e.g., "search X and save it to notes", "open A then do B") or anything unclear, return {"intent":"chat","slots":{},"confidence":0.0} so the full planner handles it.
            - Include ONLY slots explicitly present in the user's message or the existing PendingTask.
            - Never invent apps, bots, or contacts from memory.
        """.trimIndent()
        val usr = buildString {
            appendLine("USER_MESSAGE: $userText")
            if (pendingTask != null) {
                appendLine("PENDING_TASK: intent=${pendingTask.intent.toolName}, slots=${pendingTask.slotsTraceSummary()}")
            } else {
                appendLine("PENDING_TASK: none")
            }
        }.trim()

        val msgs = listOf(ChatTurnMessage("system", sys), ChatTurnMessage("user", usr))
        for (provider in pool) {
            val out = if (provider.providerId == "gemini_llm" && settings.geminiApiKey.isNotBlank()) {
                provider.chatCompletion(msgs, jsonMode = true, settings = settings.copy(geminiTextModel = settings.effectiveGeminiPlannerModel()))
            } else {
                provider.chatCompletion(msgs, jsonMode = true, settings = settings)
            }
            if (out is TextChatOutcome.Reply) {
                val parsed = IntentFrameResult.fromJson(out.content)
                if (parsed != null) {
                    recordPlannerHealth(provider, out.modelUsed)
                    return parsed
                }
                if (provider.providerId == "openrouter_llm") {
                    val repair = provider.chatCompletion(
                        msgs + ChatTurnMessage("user", "Repair to valid JSON: {\"intent\":\"...\",\"slots\":{},\"confidence\":0.8}"),
                        jsonMode = true,
                        settings = settings
                    )
                    if (repair is TextChatOutcome.Reply) {
                        val reparsed = IntentFrameResult.fromJson(repair.content)
                        if (reparsed != null) {
                            recordPlannerHealth(provider, repair.modelUsed)
                            return reparsed
                        }
                    }
                }
            }
        }
        return null
    }

    suspend fun chatCompletion(
        messages: List<ChatTurnMessage>,
        jsonMode: Boolean,
        settings: KairosSettings
    ): TextChatOutcome {
        val ordered = orderedProviders(chatProviders, settings, stage = "chat")
        val pool = ordered.filter { isProviderConfigured(it, settings) }.ifEmpty { ordered }
        var last: TextChatOutcome = TextChatOutcome.Unavailable("No LLM providers configured")
        for (provider in pool) {
            noteAttempt(provider, "chat")
            val t0 = System.currentTimeMillis()
            when (val out = provider.chatCompletion(messages, jsonMode, settings)) {
                is TextChatOutcome.Reply -> {
                    lastHttpStatus = "HTTP 200"
                    val dt = System.currentTimeMillis() - t0
                    latencyTracker.record(provider.providerId, "chat", dt, true, out.modelUsed)
                    rateLimitManager.recordSuccess(provider.providerId, dt)
                    recordPlannerHealth(provider, out.modelUsed)
                    DebugLog.info("LLM", "${out.providerName}(${out.modelUsed}) chat ok (${out.content.length} chars, ${dt}ms)")
                    return out
                }
                is TextChatOutcome.RateLimited -> {
                    lastHttpStatus = "HTTP 429"
                    latencyTracker.record(provider.providerId, "chat", System.currentTimeMillis() - t0, false)
                    DebugLog.warn("LLM", "${provider.displayName} rate-limited ${out.retryAfterSec}s — trying next provider")
                    last = out
                }
                is TextChatOutcome.Unavailable -> {
                    last = out
                }
                is TextChatOutcome.Failed -> {
                    captureHttpStatus(out.reason)
                    latencyTracker.record(provider.providerId, "chat", System.currentTimeMillis() - t0, false)
                    if (!isSessionDisablingHttpError(out.reason) && !isTransientOverloadError(out.reason)) {
                        rateLimitManager.recordFailure(provider.providerId, out.reason)
                    }
                    DebugLog.warn("LLM", "${provider.displayName} failed (${if (isTransientOverloadError(out.reason)) "non-fatal 503/overload" else "error"}): ${out.reason} — trying next provider")
                    last = out
                }
            }
        }
        // Last-resort text fallback after cloud circuit breakers / failures (disabled unless toggled ON)
        if (settings.isLocalLlmConfigured()) {
            when (val local = localLoopbackProvider.chatCompletion(messages, jsonMode, settings)) {
                is TextChatOutcome.Reply -> {
                    recordPlannerHealth(localLoopbackProvider, local.modelUsed)
                    DebugLog.info("LLM", "${local.providerName}(${local.modelUsed}) fallback ok (${local.content.length} chars)")
                    return local
                }
                else -> last = local
            }
        }
        return last
    }

    /**
     * Single-shot last-resort text reply against the optional loopback endpoint.
     * Used right after cloud circuit breakers trip; never retries.
     */
    suspend fun askLocalLoopbackFallback(
        userText: String,
        language: String,
        settings: KairosSettings
    ): TextChatOutcome {
        if (!settings.isLocalLlmConfigured()) {
            return TextChatOutcome.Unavailable("Local loopback LLM disabled")
        }
        val sys = Persona.chatSystemPrompt(settings.personaStyle, language)
        val out = localLoopbackProvider.chatCompletion(
            messages = listOf(
                ChatTurnMessage("system", sys),
                ChatTurnMessage("user", userText)
            ),
            jsonMode = false,
            settings = settings
        )
        if (out is TextChatOutcome.Reply) {
            recordPlannerHealth(localLoopbackProvider, out.modelUsed)
        }
        return out
    }

    suspend fun askWebGroundedGemini(
        userPrompt: String,
        language: String,
        settings: KairosSettings
    ): TextChatOutcome {
        return geminiProvider.webGroundedQuery(userPrompt, language, settings)
    }

    /**
     * Generates a structured Phase 5c TaskSpec JSON using the Planner model first,
     * falling back to deterministic parsing if offline / unconfigured / rate-limited.
     */
    suspend fun generateTaskSpec(
        rawInstruction: String,
        memoryBlock: String,
        currentPkg: String,
        settings: KairosSettings
    ): TaskSpec {
        val normalized = GoalEngine.normalizeInstruction(rawInstruction)
        val deterministic = GoalEngine.buildDeterministicTaskSpec(normalized)
        // Skip LLM call if instruction is obviously empty or already flagged ambiguous
        if (normalized.isBlank() || !deterministic.ambiguousQuestion.isNullOrBlank()) {
            return deterministic
        }
        val trimmedMemory = UiTreePromptTrimmer.trimPromptText(memoryBlock, maxChars = 1_600)
        val prompt = UiTreePromptTrimmer.trimPromptText(
            GoalEngine.taskSpecPrompt(normalized, trimmedMemory, currentPkg),
            maxChars = 2_800
        )
        val messages = listOf(
            ChatTurnMessage("system", "You are Kairos TaskSpec planner. Output ONLY valid JSON matching the requested schema."),
            ChatTurnMessage("user", prompt)
        )
        // Phase 6d: order by adaptive latency tracker / manual order & hedge if >=2 providers configured
        val ordered = orderedProviders(plannerProviders, settings, stage = "planner")
        val configured = ordered.filter { isProviderConfigured(it, settings) }
        val pool = configured.ifEmpty { ordered }

        suspend fun callSpec(provider: LlmProvider): TextChatOutcome {
            noteAttempt(provider, "planner")
            val t0 = System.currentTimeMillis()
            val out = if (provider.providerId == "gemini_llm" && settings.geminiApiKey.isNotBlank()) {
                val plannerSettings = settings.copy(geminiTextModel = settings.effectiveGeminiPlannerModel())
                provider.chatCompletion(messages, jsonMode = true, settings = plannerSettings)
            } else {
                provider.chatCompletion(messages, jsonMode = true, settings = settings)
            }
            val dt = System.currentTimeMillis() - t0
            when (out) {
                is TextChatOutcome.Reply -> {
                    lastHttpStatus = "HTTP 200"
                    latencyTracker.record(provider.providerId, "planner", dt, true, out.modelUsed)
                }
                is TextChatOutcome.Failed -> {
                    captureHttpStatus(out.reason)
                    latencyTracker.record(provider.providerId, "planner", dt, false)
                }
                is TextChatOutcome.RateLimited -> {
                    lastHttpStatus = "HTTP 429"
                    latencyTracker.record(provider.providerId, "planner", dt, false)
                }
                else -> Unit
            }
            return out
        }

        if (pool.size >= 2) {
            val primary = pool[0]
            val backup = pool[1]
            val race = runHedgedRace(
                primaryName = primary.displayName,
                backupName = backup.displayName,
                hedgeDelayMs = AgentConfig.HEDGE_DELAY_MS,
                isValid = { it is TextChatOutcome.Reply },
                primaryCall = { callSpec(primary) },
                backupCall = { callSpec(backup) },
                onHedge = { p, b, w, ms -> DebugLog.logHedge(p, b, w, ms, "planner") }
            )
            if (race.value is TextChatOutcome.Reply) {
                val winnerProv = if (race.winnerName == backup.displayName) backup else primary
                recordPlannerHealth(winnerProv, race.value.modelUsed)
                val parsed = GoalEngine.parseTaskSpecJson(race.value.content, normalized)
                DebugLog.info("TaskSpec", "Generated via ${race.value.providerName}(${race.value.modelUsed}): ${parsed.subgoals.size} subgoals (hedged=${race.hedged}, ${race.elapsedMs}ms)")
                return parsed
            }
        }

        for (provider in pool) {
            val out = callSpec(provider)
            if (out is TextChatOutcome.Reply) {
                recordPlannerHealth(provider, out.modelUsed)
                val parsed = GoalEngine.parseTaskSpecJson(out.content, normalized)
                DebugLog.info("TaskSpec", "Generated via ${out.providerName}(${out.modelUsed}): ${parsed.subgoals.size} subgoals")
                return parsed
            }
        }
        DebugLog.warn("TaskSpec", "Using deterministic TaskSpec fallback (${deterministic.subgoals.size} subgoals)")
        return deterministic
    }

    suspend fun testAllProviders(settings: KairosSettings): List<LlmEngineTestReport> {
        val sys = "You are Kairos. Return ONE JSON object: {\"thought\":\"ok\",\"action\":\"done\",\"args\":{\"summary\":\"ok\"}}"
        val usr = "Self-test. Reply with action=done and summary=ok."
        val reports = mutableListOf<LlmEngineTestReport>()
        val providersToTest = buildList {
            add(cerebrasPlannerProvider)
            add(mistralPlannerProvider)
            add(groqPlannerProvider)
            add(geminiPlannerProvider)
            add(openRouterPlannerProvider)
            if (settings.localLlmEnabled) {
                localLoopbackProvider.clearCooldown()
                add(localLoopbackProvider)
            }
        }
        for (provider in providersToTest) {
            val t0 = System.currentTimeMillis()
            val out = provider.decideNextAction(sys, usr, jpegFrame = null, settings = settings)
            val elapsed = System.currentTimeMillis() - t0
            val report = when (out) {
                is LlmOutcome.Action -> LlmEngineTestReport(
                    providerName = provider.displayName,
                    passed = true,
                    modelUsed = out.modelUsed,
                    detail = "PASS (${out.modelUsed}, ${elapsed}ms)",
                    elapsedMs = elapsed
                )
                is LlmOutcome.Unavailable -> LlmEngineTestReport(
                    providerName = provider.displayName,
                    passed = false,
                    modelUsed = "",
                    detail = "SKIPPED: ${out.reason}",
                    elapsedMs = elapsed
                )
                is LlmOutcome.RateLimited -> LlmEngineTestReport(
                    providerName = provider.displayName,
                    passed = false,
                    modelUsed = "",
                    detail = "RATE LIMITED (${out.retryAfterSec}s)",
                    elapsedMs = elapsed
                )
                is LlmOutcome.Failed -> LlmEngineTestReport(
                    providerName = provider.displayName,
                    passed = false,
                    modelUsed = "",
                    detail = "FAIL: ${out.reason.take(180)}",
                    elapsedMs = elapsed
                )
            }
            DebugLog.info("LlmTest", "${report.providerName}: ${report.detail}")
            reports.add(report)
        }
        return reports
    }
}

private suspend fun executeOpenAiActionWithRetries(
    client: OkHttpClient,
    rateLimitManager: RateLimitManager,
    providerId: String,
    displayName: String,
    modelName: String,
    url: String,
    key: String,
    messages: JSONArray,
    temperature: Double,
    useJsonFormat: Boolean,
    usedVision: Boolean,
    isOpenRouter: Boolean
): LlmOutcome {
    val firstBody = buildOpenAiBody(modelName, messages, temperature, useJsonFormat)
    val first = executeOpenAiActionRequest(client, rateLimitManager, providerId, displayName, modelName, url, key, firstBody, usedVision, isOpenRouter)
    if (first is LlmOutcome.Failed && useJsonFormat && shouldRetryWithoutResponseFormat(first.reason)) {
        DebugLog.warn(displayName, "$modelName rejected json_object/schema — retrying WITHOUT response_format")
        val plainBody = buildOpenAiBody(modelName, messages, temperature, useJsonFormat = false)
        return executeOpenAiActionRequest(client, rateLimitManager, providerId, displayName, modelName, url, key, plainBody, usedVision, isOpenRouter)
    }
    return first
}

private suspend fun executeOpenAiChatWithRetries(
    client: OkHttpClient,
    rateLimitManager: RateLimitManager,
    providerId: String,
    displayName: String,
    modelName: String,
    url: String,
    key: String,
    messages: JSONArray,
    temperature: Double,
    useJsonFormat: Boolean,
    isOpenRouter: Boolean
): TextChatOutcome {
    val firstBody = buildOpenAiBody(modelName, messages, temperature, useJsonFormat)
    val first = executeOpenAiChatRequest(client, rateLimitManager, providerId, displayName, modelName, url, key, firstBody, isOpenRouter)
    if (first is TextChatOutcome.Failed && useJsonFormat && shouldRetryWithoutResponseFormat(first.reason)) {
        DebugLog.warn(displayName, "$modelName rejected json_object/schema — retrying WITHOUT response_format")
        val plainBody = buildOpenAiBody(modelName, messages, temperature, useJsonFormat = false)
        return executeOpenAiChatRequest(client, rateLimitManager, providerId, displayName, modelName, url, key, plainBody, isOpenRouter)
    }
    return first
}

internal fun isGroqGptOssModel(modelName: String): Boolean =
    modelName.contains("gpt-oss", ignoreCase = true)

internal fun buildOpenAiBody(
    modelName: String,
    messages: JSONArray,
    temperature: Double,
    useJsonFormat: Boolean
): JSONObject = JSONObject().apply {
    put("model", modelName)
    put("temperature", temperature)
    put("messages", messages)
    if (isGroqGptOssModel(modelName)) {
        // Phase 6d: Cap reasoning effort & completion tokens for fast Groq gpt-oss planner calls
        put("reasoning_effort", "low")
        put("max_completion_tokens", AgentConfig.GROQ_PLANNER_MAX_COMPLETION_TOKENS)
    }
    if (useJsonFormat) {
        put("response_format", JSONObject().put("type", "json_object"))
    }
}

private fun Request.Builder.addProviderHeaders(key: String, isOpenRouter: Boolean): Request.Builder {
    header("Authorization", "Bearer $key")
    if (isOpenRouter) {
        header("HTTP-Referer", "https://kairos-agent.local")
        header("X-Title", "Kairos Agent")
    }
    return this
}

private suspend fun executeOpenAiActionRequest(
    client: OkHttpClient,
    rateLimitManager: RateLimitManager,
    providerId: String,
    displayName: String,
    modelName: String,
    url: String,
    key: String,
    body: JSONObject,
    usedVision: Boolean,
    isOpenRouter: Boolean
): LlmOutcome {
    val request = Request.Builder()
        .url(url)
        .addProviderHeaders(key, isOpenRouter)
        .post(body.toString().toRequestBody("application/json".toMediaType()))
        .build()
    val startMs = System.currentTimeMillis()
    return try {
        client.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code == 429) {
                rateLimitManager.recordRateLimit(providerId, resp.header("Retry-After"), raw)
                return LlmOutcome.RateLimited(rateLimitManager.remainingSeconds(providerId))
            }
            if (!resp.isSuccessful) {
                return LlmOutcome.Failed("HTTP ${resp.code} ($modelName): ${raw.take(220)}")
            }
            val embeddedError = extractOpenAiEmbeddedError(raw)
            if (embeddedError != null) {
                if (embeddedError.first == 429) {
                    rateLimitManager.recordRateLimit(providerId, null, embeddedError.second)
                    return LlmOutcome.RateLimited(rateLimitManager.remainingSeconds(providerId))
                }
                return LlmOutcome.Failed("HTTP ${embeddedError.first} ($modelName): ${embeddedError.second.take(220)}")
            }
            val content = extractOpenAiMessageContent(raw)
            val action = parseActionJson(content)
                ?: return LlmOutcome.Failed("Invalid JSON action: ${content.take(100)}")
            val (inTok, outTok) = extractOpenAiUsageTokens(raw)
            val elapsed = System.currentTimeMillis() - startMs
            DebugLog.info(displayName, "model=$modelName latency=${elapsed}ms tok=${inTok}in/${outTok}out vision=$usedVision")
            LlmOutcome.Action(
                action = action,
                providerName = displayName,
                usedVision = usedVision,
                modelUsed = modelName,
                latencyMs = elapsed,
                rawJson = content.trim(),
                promptTokens = inTok,
                completionTokens = outTok
            )
        }
    } catch (t: Throwable) {
        LlmOutcome.Failed(t.message ?: "Network error")
    }
}

private suspend fun executeOpenAiChatRequest(
    client: OkHttpClient,
    rateLimitManager: RateLimitManager,
    providerId: String,
    displayName: String,
    modelName: String,
    url: String,
    key: String,
    body: JSONObject,
    isOpenRouter: Boolean
): TextChatOutcome {
    val request = Request.Builder()
        .url(url)
        .addProviderHeaders(key, isOpenRouter)
        .post(body.toString().toRequestBody("application/json".toMediaType()))
        .build()
    return try {
        client.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code == 429) {
                rateLimitManager.recordRateLimit(providerId, resp.header("Retry-After"), raw)
                return TextChatOutcome.RateLimited(rateLimitManager.remainingSeconds(providerId))
            }
            if (!resp.isSuccessful) {
                return TextChatOutcome.Failed("HTTP ${resp.code} ($modelName): ${raw.take(220)}")
            }
            val embeddedError = extractOpenAiEmbeddedError(raw)
            if (embeddedError != null) {
                if (embeddedError.first == 429) {
                    rateLimitManager.recordRateLimit(providerId, null, embeddedError.second)
                    return TextChatOutcome.RateLimited(rateLimitManager.remainingSeconds(providerId))
                }
                return TextChatOutcome.Failed("HTTP ${embeddedError.first} ($modelName): ${embeddedError.second.take(220)}")
            }
            val content = extractOpenAiMessageContent(raw)
            if (content.isEmpty()) TextChatOutcome.Failed("Empty reply ($modelName)")
            else TextChatOutcome.Reply(content, displayName, modelUsed = modelName)
        }
    } catch (t: Throwable) {
        TextChatOutcome.Failed(t.message ?: "Network error")
    }
}

private fun extractOpenAiEmbeddedError(raw: String): Pair<Int, String>? = runCatching {
    val root = JSONObject(raw)
    val err = root.optJSONObject("error") ?: return null
    val code = err.optInt("code", 400)
    val msg = err.optString("message").ifBlank { err.toString() }
    val rawMeta = err.optJSONObject("metadata")?.optString("raw").orEmpty()
    code to if (rawMeta.isNotBlank()) "$msg ($rawMeta)" else msg
}.getOrNull()

private fun extractOpenAiMessageContent(raw: String): String = runCatching {
    val msg = JSONObject(raw)
        .optJSONArray("choices")
        ?.optJSONObject(0)
        ?.optJSONObject("message") ?: return ""

    // 1. If the model returned OpenAI function tool_calls, convert directly into Kairos action JSON
    val toolCalls = msg.optJSONArray("tool_calls")
    if (toolCalls != null && toolCalls.length() > 0) {
        val fn = toolCalls.optJSONObject(0)?.optJSONObject("function")
        val fnName = fn?.optString("name").orEmpty()
        if (fnName.isNotBlank()) {
            val rawArgs = fn?.optString("arguments").orEmpty().ifBlank { "{}" }
            val argsObj = runCatching { JSONObject(rawArgs) }.getOrDefault(JSONObject())
            return JSONObject()
                .put("action", fnName)
                .put("args", argsObj)
                .toString()
        }
    }

    // 2. Standard string content or array-of-parts content
    val rawContent = when (val c = msg.opt("content")) {
        is String -> c
        is JSONArray -> buildString {
            for (i in 0 until c.length()) {
                append(c.optJSONObject(i)?.optString("text").orEmpty())
            }
        }
        else -> ""
    }
    val cleaned = cleanModelText(rawContent)
    if (cleaned.isNotBlank()) return cleaned

    // 3. Last resort for reasoning models that emit JSON inside reasoning_content
    val reasoning = msg.optString("reasoning_content").ifBlank { msg.optString("reasoning") }
    if (reasoning.contains("{") && reasoning.contains("}")) {
        val start = reasoning.lastIndexOf('{')
        val end = reasoning.lastIndexOf('}')
        if (start in 0 until end) return reasoning.substring(start, end + 1).trim()
    }
    ""
}.getOrDefault("")

private fun extractGeminiCandidateTextOrCall(raw: String): String = runCatching {
    val parts = JSONObject(raw)
        .optJSONArray("candidates")
        ?.optJSONObject(0)
        ?.optJSONObject("content")
        ?.optJSONArray("parts") ?: return ""
    val textBuilder = StringBuilder()
    for (i in 0 until parts.length()) {
        val p = parts.optJSONObject(i) ?: continue
        val fc = p.optJSONObject("functionCall")
        if (fc != null && fc.optString("name").isNotBlank()) {
            return JSONObject()
                .put("action", fc.optString("name"))
                .put("args", fc.optJSONObject("args") ?: JSONObject())
                .toString()
        }
        textBuilder.append(p.optString("text"))
    }
    cleanModelText(textBuilder.toString())
}.getOrDefault("")

internal fun cleanModelText(raw: String): String {
    var s = raw.trim()
    // Strip <think>...</think> reasoning blocks emitted by R1/Qwen/reasoning models
    s = s.replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "").trim()
    if (s.contains("<think>", ignoreCase = true)) {
        s = s.substringBefore("<think>").trim()
    }
    // Strip wrapping markdown code fences (```json ... ```)
    val fenceMatch = Regex("^```(?:json)?\\s*([\\s\\S]*?)\\s*```$", RegexOption.IGNORE_CASE).find(s)
    if (fenceMatch != null) {
        s = fenceMatch.groupValues[1].trim()
    }
    return s.trim()
}

private fun shouldRetryWithoutResponseFormat(reason: String): Boolean {
    val lower = reason.lowercase()
    return "http 400" in lower ||
        "http 422" in lower ||
        "response_format" in lower ||
        "responsemimetype" in lower ||
        "json_object" in lower ||
        "json_schema" in lower ||
        "schema" in lower ||
        "structured" in lower ||
        "not support" in lower ||
        "unsupported" in lower ||
        "tool" in lower ||
        "provider returned error" in lower
}

private fun shouldFallbackOpenRouterModel(reason: String): Boolean {
    val lower = reason.lowercase()
    return "http 400" in lower ||
        "http 404" in lower ||
        "http 422" in lower ||
        "http 429" in lower ||
        "http 502" in lower ||
        "http 503" in lower ||
        "schema" in lower ||
        "tool" in lower ||
        "no endpoints" in lower ||
        "not support" in lower ||
        "unsupported" in lower ||
        "provider returned error" in lower ||
        "invalid model" in lower
}

private fun isAuthForbiddenError(reason: String): Boolean {
    val lower = reason.lowercase()
    return "http 401" in lower ||
        "http 403" in lower ||
        "invalid api key" in lower ||
        "unauthorized" in lower ||
        "forbidden" in lower
}

private fun isSessionDisablingHttpError(reason: String): Boolean =
    isAuthForbiddenError(reason) || isModelNotFoundOrDeprecated(reason)

internal fun isTransientOverloadError(reason: String): Boolean {
    val lower = reason.lowercase()
    return "http 503" in lower ||
        "http 502" in lower ||
        "http 504" in lower ||
        "service unavailable" in lower ||
        "temporarily unavailable" in lower ||
        "overloaded" in lower
}

private fun isModelNotFoundOrDeprecated(reason: String): Boolean {
    val lower = reason.lowercase()
    return "http 404" in lower ||
        "model_not_found" in lower ||
        "not found" in lower ||
        "decommission" in lower ||
        "deprecated" in lower ||
        "does not exist" in lower ||
        "invalid model" in lower
}

internal fun extractOpenAiUsageTokens(raw: String): Pair<Int, Int> = runCatching {
    val usage = JSONObject(raw).optJSONObject("usage") ?: return 0 to 0
    val inTok = usage.optInt("prompt_tokens", 0)
    val outTok = usage.optInt("completion_tokens", 0)
    inTok to outTok
}.getOrDefault(0 to 0)

internal fun extractGeminiUsageTokens(raw: String): Pair<Int, Int> = runCatching {
    val meta = JSONObject(raw).optJSONObject("usageMetadata") ?: return 0 to 0
    val inTok = meta.optInt("promptTokenCount", 0)
    val outTok = meta.optInt("candidatesTokenCount", 0)
    inTok to outTok
}.getOrDefault(0 to 0)

internal fun parseActionJson(raw: String): AgentAction? = runCatching {
    val cleaned = cleanModelText(raw)
    val start = cleaned.indexOf('{')
    val end = cleaned.lastIndexOf('}')
    if (start < 0 || end <= start) return null
    AgentAction.fromJson(JSONObject(cleaned.substring(start, end + 1)))
}.getOrNull()
