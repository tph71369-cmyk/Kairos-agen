package com.kairos.agent.skills

import android.content.Context
import com.kairos.agent.brain.ChatTurnMessage
import com.kairos.agent.brain.ProviderChain
import com.kairos.agent.brain.TextChatOutcome
import com.kairos.agent.core.ApiKeyProvider
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.voice.TtsChain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class SearchSnippet(
    val title: String,
    val content: String,
    val url: String
)

data class WebSearchSpeakResult(
    val ok: Boolean,
    val query: String,
    val headline: String,
    val spokenAnswer: String,
    val sourceUrl: String,
    val engineUsed: String,
    val httpErrorSummary: String = ""
)

/**
 * Lightweight HTTP web search + 2-sentence spoken summary skill.
 * - Uses Tavily Search (`https://api.tavily.com/search`) when [ApiKeyProvider.getTavilyKey] is set.
 * - Falls back automatically to DuckDuckGo Instant Answer API when no key is configured or Tavily fails.
 * - Summarizes top snippets through the existing [ProviderChain] failover chain with a strict
 *   2-sentence spoken-only system prompt (no markdown), then speaks via [TtsChain].
 */
class WebSearchSpeakSkill(
    private val context: Context,
    private val providerChain: ProviderChain? = null,
    private val ttsChain: TtsChain? = null,
    private val httpClient: OkHttpClient = defaultHttpClient
) {
    companion object {
        private const val TAVILY_URL = "https://api.tavily.com/search"
        private const val SPOKEN_SYSTEM_PROMPT =
            "Answer in at most 2 concise spoken sentences. No markdown."

        private val defaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(8, TimeUnit.SECONDS)
                .build()
        }

        internal fun stripMarkdown(raw: String): String = raw
            .replace(Regex("""```[\s\S]*?```"""), " ")
            .replace(Regex("""[*_`#~]+"""), "")
            .replace(Regex("""\[([^\]]+)\]\(([^)]+)\)"""), "$1")
            .replace(Regex("""\s+"""), " ")
            .trim()

        internal fun trimToTwoSentences(raw: String): String {
            val clean = stripMarkdown(raw)
            if (clean.isEmpty()) return ""
            val sentences = clean.split(Regex("""(?<=[.!?])\s+"""))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            return sentences.take(2).joinToString(" ")
        }
    }

    suspend fun searchAndSpeak(
        query: String,
        settings: KairosSettings,
        speakResult: Boolean = true,
        language: String = "en"
    ): WebSearchSpeakResult {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return WebSearchSpeakResult(
                ok = false,
                query = "",
                headline = "Empty search query",
                spokenAnswer = "Please tell me what you want to search for.",
                sourceUrl = "",
                engineUsed = "none"
            )
        }

        val tavilyKey = ApiKeyProvider.getTavilyKey(context)
        val errorNotes = mutableListOf<String>()
        var engineUsed = "tavily"
        var snippets = if (tavilyKey.isNotBlank()) {
            val (rows, err) = searchTavily(cleanQuery, tavilyKey)
            if (err.isNotBlank()) errorNotes.add(err)
            rows
        } else {
            emptyList()
        }

        if (snippets.isEmpty() && ApiKeyProvider.hasSerpApiKey(context)) {
            engineUsed = "serpapi"
            val serp = SerpApiClient(context, httpClient).search(engine = "google", query = cleanQuery)
            if (serp.ok && serp.snippets.isNotEmpty()) {
                snippets = serp.snippets
            } else if (!serp.ok) {
                errorNotes.add(serp.summary)
            }
        }

        if (snippets.isEmpty()) {
            engineUsed = "duckduckgo"
            val (rows, err) = searchDuckDuckGo(cleanQuery)
            if (err.isNotBlank()) errorNotes.add(err)
            snippets = rows
        }

        val httpErrorSummary = errorNotes.joinToString("; ")

        if (snippets.isEmpty()) {
            val suffix = if (httpErrorSummary.isNotBlank()) " ($httpErrorSummary)" else ""
            val fallback = "I could not find live search results for $cleanQuery right now$suffix."
            if (speakResult && ttsChain != null) {
                ttsChain.speak(fallback, language, settings)
            }
            return WebSearchSpeakResult(
                ok = false,
                query = cleanQuery,
                headline = "No results for \"$cleanQuery\"",
                spokenAnswer = fallback,
                sourceUrl = "",
                engineUsed = engineUsed,
                httpErrorSummary = httpErrorSummary
            )
        }

        val top = snippets.first()
        val spokenAnswer = summarizeWithLlmOrFallback(cleanQuery, snippets, settings)
        val result = WebSearchSpeakResult(
            ok = true,
            query = cleanQuery,
            headline = top.title.ifBlank { cleanQuery },
            spokenAnswer = spokenAnswer,
            sourceUrl = top.url,
            engineUsed = engineUsed,
            httpErrorSummary = httpErrorSummary
        )

        DebugLog.info(
            "WebSearch",
            "engine=$engineUsed q=\"$cleanQuery\" headline=\"${result.headline.take(50)}\" url=${result.sourceUrl}"
        )

        if (speakResult && ttsChain != null && spokenAnswer.isNotBlank()) {
            ttsChain.speak(spokenAnswer, language, settings)
        }
        return result
    }

    private suspend fun searchTavily(query: String, apiKey: String): Pair<List<SearchSnippet>, String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = JSONObject()
                    .put("query", query)
                    .put("search_depth", "basic")
                    .put("max_results", 4)
                    .put("include_answer", true)
                    .toString()

                val request = Request.Builder()
                    .url(TAVILY_URL)
                    .addHeader("Authorization", "Bearer $apiKey")
                    .addHeader("Content-Type", "application/json")
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()

                httpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val err = "Tavily HTTP ${resp.code}"
                        DebugLog.warn("WebSearch", "$err; falling back to DuckDuckGo")
                        return@withContext emptyList<SearchSnippet>() to err
                    }
                    val bodyStr = resp.body?.string().orEmpty()
                    if (bodyStr.isBlank()) return@withContext emptyList<SearchSnippet>() to "Tavily empty response"
                    val json = JSONObject(bodyStr)
                    val out = mutableListOf<SearchSnippet>()
                    val results = json.optJSONArray("results") ?: JSONArray()
                    for (i in 0 until results.length().coerceAtMost(4)) {
                        val obj = results.optJSONObject(i) ?: continue
                        val title = obj.optString("title").trim()
                        val content = obj.optString("content").trim()
                        val url = obj.optString("url").trim()
                        if (content.isNotBlank() || title.isNotBlank()) {
                            out.add(SearchSnippet(title = title, content = content, url = url))
                        }
                    }
                    val answer = json.optString("answer").trim()
                    if (answer.isNotBlank() && out.isNotEmpty()) {
                        out[0] = out[0].copy(content = answer)
                    } else if (answer.isNotBlank()) {
                        out.add(SearchSnippet(title = query, content = answer, url = ""))
                    }
                    out to ""
                }
            }.getOrElse { err ->
                val msg = "Tavily error: ${err.message ?: "network"}"
                DebugLog.warn("WebSearch", msg)
                emptyList<SearchSnippet>() to msg
            }
        }

    private suspend fun searchDuckDuckGo(query: String): Pair<List<SearchSnippet>, String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val encoded = URLEncoder.encode(query, "UTF-8")
                val url = "https://api.duckduckgo.com/?q=$encoded&format=json&no_html=1&skip_disambig=1"
                val request = Request.Builder()
                    .url(url)
                    .addHeader("Accept", "application/json")
                    .addHeader("User-Agent", "KairosAgent/1.0")
                    .get()
                    .build()

                httpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val err = "DuckDuckGo HTTP ${resp.code}"
                        DebugLog.warn("WebSearch", err)
                        return@withContext emptyList<SearchSnippet>() to err
                    }
                    val bodyStr = resp.body?.string().orEmpty()
                    if (bodyStr.isBlank()) return@withContext emptyList<SearchSnippet>() to "DuckDuckGo empty response"
                    val json = JSONObject(bodyStr)
                    val out = mutableListOf<SearchSnippet>()

                    val abstractText = json.optString("AbstractText").trim()
                    val abstractUrl = json.optString("AbstractURL").trim()
                    val heading = json.optString("Heading").trim()
                    if (abstractText.isNotBlank()) {
                        out.add(
                            SearchSnippet(
                                title = heading.ifBlank { query },
                                content = abstractText,
                                url = abstractUrl
                            )
                        )
                    }

                    val answer = json.optString("Answer").trim()
                    if (answer.isNotBlank()) {
                        out.add(SearchSnippet(title = heading.ifBlank { query }, content = answer, url = abstractUrl))
                    }

                    val topics = json.optJSONArray("RelatedTopics") ?: JSONArray()
                    for (i in 0 until topics.length()) {
                        if (out.size >= 4) break
                        val topic = topics.optJSONObject(i) ?: continue
                        val txt = topic.optString("Text").trim()
                        val firstUrl = topic.optString("FirstURL").trim()
                        if (txt.isNotBlank()) {
                            out.add(SearchSnippet(title = txt.substringBefore(" - ").take(64), content = txt, url = firstUrl))
                        }
                    }
                    out to ""
                }
            }.getOrElse { err ->
                val msg = "DuckDuckGo error: ${err.message ?: "network"}"
                DebugLog.warn("WebSearch", msg)
                emptyList<SearchSnippet>() to msg
            }
        }

    private suspend fun summarizeWithLlmOrFallback(
        query: String,
        snippets: List<SearchSnippet>,
        settings: KairosSettings
    ): String {
        val chain = providerChain
        if (chain != null && !settings.localOnlyMode) {
            val contextBlock = snippets.take(4).mapIndexed { idx, s ->
                "${idx + 1}. ${s.title}: ${s.content.take(360)}"
            }.joinToString("\n")
            val messages = listOf(
                ChatTurnMessage(role = "system", content = SPOKEN_SYSTEM_PROMPT),
                ChatTurnMessage(role = "user", content = "Query: $query\n\nSearch snippets:\n$contextBlock")
            )
            when (val outcome = chain.chatCompletion(messages, jsonMode = false, settings = settings)) {
                is TextChatOutcome.Reply -> {
                    val trimmed = trimToTwoSentences(outcome.content)
                    if (trimmed.isNotBlank()) return trimmed
                }
                else -> Unit
            }
        }
        return trimToTwoSentences(snippets.first().content.ifBlank { snippets.first().title })
            .ifBlank { "I found a result for $query." }
    }
}
