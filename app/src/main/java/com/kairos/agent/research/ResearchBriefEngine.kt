package com.kairos.agent.research

import android.content.Context
import com.kairos.agent.core.ApiKeyProvider
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.memory.KairosWikiStore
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
import java.net.URLEncoder
import java.util.UUID

data class ResearchSource(
    val title: String,
    val url: String,
    val snippet: String
)

data class ResearchBrief(
    val id: String = UUID.randomUUID().toString(),
    val topic: String,
    val summary: String,
    val keyFindings: List<String>,
    val sources: List<ResearchSource>,
    val engineUsed: String,
    val createdAtMs: Long = System.currentTimeMillis()
)

sealed interface ResearchOutcome {
    data class Success(val brief: ResearchBrief) : ResearchOutcome
    data class Unavailable(val reason: String) : ResearchOutcome
    data class Failed(val reason: String) : ResearchOutcome
}

/**
 * Autonomous Researcher reusing existing Tavily API key resolution with automatic
 * zero-key DuckDuckGo Instant Answer fallback.
 *
 * Strictly honors `settings.localOnlyMode` and never fabricates citations or mock answers.
 */
object ResearchBriefEngine {
    const val PREFS_NAME = "kairos_research_briefs"
    private const val KEY_BRIEFS = "briefs_v1"
    private const val MAX_BRIEFS = 30
    private const val TAVILY_URL = "https://api.tavily.com/search"
    private val JSON_MEDIA = "application/json".toMediaType()

    private val _briefs = MutableStateFlow<List<ResearchBrief>>(emptyList())
    val briefs: StateFlow<List<ResearchBrief>> = _briefs.asStateFlow()

    @Volatile
    private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_BRIEFS, null)
        _briefs.value = raw?.let { parseBriefs(it) }.orEmpty()
        loaded = true
    }

    fun invalidateCache() {
        loaded = false
        _briefs.value = emptyList()
    }

    fun parseTavilyResults(body: String, maxSources: Int = 5): List<ResearchSource> = runCatching {
        val root = JSONObject(body)
        val arr = root.optJSONArray("results") ?: return@runCatching emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                if (size >= maxSources) break
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url").trim()
                val title = o.optString("title").trim().ifBlank { url }
                val snippet = o.optString("content").trim().replace(Regex("\\s+"), " ").take(260)
                if (snippet.isNotBlank() || url.isNotBlank()) {
                    add(ResearchSource(title = title.take(120), url = url, snippet = snippet))
                }
            }
        }
    }.getOrDefault(emptyList())

    fun parseDuckDuckGoResults(body: String, fallbackTopic: String, maxSources: Int = 5): List<ResearchSource> = runCatching {
        val root = JSONObject(body)
        val out = mutableListOf<ResearchSource>()
        val abstractText = root.optString("AbstractText").trim()
        val abstractUrl = root.optString("AbstractURL").trim()
        val heading = root.optString("Heading").trim().ifBlank { fallbackTopic }
        if (abstractText.isNotBlank()) {
            out += ResearchSource(
                title = heading.take(120),
                url = abstractUrl,
                snippet = abstractText.take(260)
            )
        }
        val related = root.optJSONArray("RelatedTopics")
        if (related != null) {
            for (i in 0 until related.length()) {
                if (out.size >= maxSources) break
                val item = related.optJSONObject(i) ?: continue
                val text = item.optString("Text").trim()
                val url = item.optString("FirstURL").trim()
                if (text.isNotBlank()) {
                    out += ResearchSource(
                        title = text.substringBefore(" - ").take(100),
                        url = url,
                        snippet = text.take(260)
                    )
                }
            }
        }
        out
    }.getOrDefault(emptyList())

    fun synthesizeBrief(
        topic: String,
        sources: List<ResearchSource>,
        engineUsed: String,
        nowMs: Long = System.currentTimeMillis()
    ): ResearchBrief {
        val findings = sources.mapIndexed { idx, src ->
            val excerpt = src.snippet.ifBlank { src.title }.take(200)
            "[${idx + 1}] $excerpt"
        }
        val summary = if (sources.isEmpty()) {
            "No cited snippets were returned for \"$topic\"."
        } else {
            val lead = sources.first().snippet.ifBlank { sources.first().title }.take(240)
            "$lead (${sources.size} source${if (sources.size == 1) "" else "s"} via $engineUsed)"
        }
        return ResearchBrief(
            topic = topic.trim().take(140),
            summary = summary,
            keyFindings = findings,
            sources = sources,
            engineUsed = engineUsed,
            createdAtMs = nowMs
        )
    }

    suspend fun runResearch(
        context: Context,
        topic: String,
        settings: KairosSettings,
        client: OkHttpClient = defaultVoiceHttpClient()
    ): ResearchOutcome = withContext(Dispatchers.IO) {
        load(context)
        val cleanTopic = topic.trim()
        if (cleanTopic.isEmpty()) {
            return@withContext ResearchOutcome.Failed("Enter a research topic first.")
        }
        if (settings.localOnlyMode) {
            return@withContext ResearchOutcome.Unavailable(
                "Local-only mode is ON — turn it off in Settings to run web research."
            )
        }

        // 1. Existing Tavily key if configured.
        val tavilyKey = ApiKeyProvider.getTavilyKey(context)
        if (tavilyKey.isNotBlank()) {
            val tavilyRes = runCatching {
                val body = JSONObject()
                    .put("api_key", tavilyKey)
                    .put("query", cleanTopic)
                    .put("search_depth", "basic")
                    .put("max_results", 5)
                val req = Request.Builder()
                    .url(TAVILY_URL)
                    .post(body.toString().toRequestBody(JSON_MEDIA))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    parseTavilyResults(resp.body?.string().orEmpty())
                }
            }.getOrNull()
            if (!tavilyRes.isNullOrEmpty()) {
                val brief = synthesizeBrief(cleanTopic, tavilyRes, "Tavily")
                saveBrief(context, brief)
                return@withContext ResearchOutcome.Success(brief)
            }
        }

        // 2. Zero-key DuckDuckGo Instant Answer fallback.
        val ddgRes = runCatching {
            val encoded = URLEncoder.encode(cleanTopic, "UTF-8")
            val req = Request.Builder()
                .url("https://api.duckduckgo.com/?q=$encoded&format=json&no_html=1&skip_disambig=1")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                parseDuckDuckGoResults(resp.body?.string().orEmpty(), cleanTopic)
            }
        }
        if (ddgRes.isFailure) {
            return@withContext ResearchOutcome.Failed(
                "Research request failed: ${ddgRes.exceptionOrNull()?.message ?: "network error"}"
            )
        }
        val sources = ddgRes.getOrDefault(emptyList())
        if (sources.isEmpty()) {
            return@withContext ResearchOutcome.Unavailable(
                "No instant-answer results found for \"$cleanTopic\". Configure a Tavily key in Settings for broader web research."
            )
        }
        val brief = synthesizeBrief(cleanTopic, sources, "DuckDuckGo")
        saveBrief(context, brief)
        ResearchOutcome.Success(brief)
    }

    fun saveBriefToWiki(context: Context, brief: ResearchBrief): String {
        val slug = KairosWikiStore.sanitizeSlug("research_${brief.topic}")
        val md = buildString {
            appendLine("# ${brief.topic}")
            appendLine()
            appendLine("Engine: ${brief.engineUsed}")
            appendLine()
            appendLine(brief.summary)
            if (brief.keyFindings.isNotEmpty()) {
                appendLine()
                appendLine("## Findings")
                brief.keyFindings.forEach { appendLine("- $it") }
            }
            if (brief.sources.isNotEmpty()) {
                appendLine()
                appendLine("## Sources")
                brief.sources.forEachIndexed { idx, s ->
                    val link = if (s.url.isNotBlank()) "[${s.title}](${s.url})" else s.title
                    appendLine("${idx + 1}. $link")
                }
            }
        }.trim()
        KairosWikiStore.getInstance(context).saveWikiPage(
            slug = slug,
            title = "Research: ${brief.topic}",
            keywords = "${brief.topic} research ${brief.engineUsed}",
            markdown = md
        )
        return "$slug.md"
    }

    fun deleteBrief(context: Context, id: String) {
        load(context)
        _briefs.value = _briefs.value.filterNot { it.id == id }
        persist(context)
    }

    fun exportJson(context: Context): JSONObject {
        load(context)
        return JSONObject().put("briefs", encodeBriefs(_briefs.value))
    }

    fun importJson(context: Context, obj: JSONObject) {
        _briefs.value = obj.optJSONArray("briefs")?.let { decodeBriefs(it) }.orEmpty().take(MAX_BRIEFS)
        loaded = true
        persist(context)
    }

    fun hasPersistedData(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).contains(KEY_BRIEFS)

    private fun saveBrief(context: Context, brief: ResearchBrief) {
        _briefs.value = (listOf(brief) + _briefs.value).take(MAX_BRIEFS)
        persist(context)
    }

    private fun persist(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BRIEFS, encodeBriefs(_briefs.value).toString())
            .apply()
    }

    private fun encodeBriefs(list: List<ResearchBrief>): JSONArray = JSONArray().apply {
        list.take(MAX_BRIEFS).forEach { b ->
            put(
                JSONObject().apply {
                    put("id", b.id)
                    put("topic", b.topic)
                    put("summary", b.summary)
                    put("keyFindings", JSONArray(b.keyFindings))
                    put(
                        "sources",
                        JSONArray().apply {
                            b.sources.forEach { s ->
                                put(JSONObject().put("title", s.title).put("url", s.url).put("snippet", s.snippet))
                            }
                        }
                    )
                    put("engineUsed", b.engineUsed)
                    put("createdAtMs", b.createdAtMs)
                }
            )
        }
    }

    private fun decodeBriefs(arr: JSONArray): List<ResearchBrief> = buildList {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val topic = o.optString("topic").trim()
            if (topic.isEmpty()) continue
            val fArr = o.optJSONArray("keyFindings")
            val findings = buildList {
                if (fArr != null) {
                    for (j in 0 until fArr.length()) {
                        fArr.optString(j).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }
            val sArr = o.optJSONArray("sources")
            val sources = buildList {
                if (sArr != null) {
                    for (j in 0 until sArr.length()) {
                        val so = sArr.optJSONObject(j) ?: continue
                        add(
                            ResearchSource(
                                title = so.optString("title"),
                                url = so.optString("url"),
                                snippet = so.optString("snippet")
                            )
                        )
                    }
                }
            }
            add(
                ResearchBrief(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                    topic = topic,
                    summary = o.optString("summary"),
                    keyFindings = findings,
                    sources = sources,
                    engineUsed = o.optString("engineUsed", "DuckDuckGo"),
                    createdAtMs = o.optLong("createdAtMs", 0L)
                )
            )
        }
    }

    private fun parseBriefs(raw: String): List<ResearchBrief>? =
        runCatching { decodeBriefs(JSONArray(raw)) }.getOrNull()
}
