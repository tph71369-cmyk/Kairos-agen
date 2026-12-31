package com.kairos.agent.skills

import android.content.Context
import com.kairos.agent.core.ApiKeyProvider
import com.kairos.agent.core.DebugLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

data class SerpApiResult(
    val ok: Boolean,
    val engine: String,
    val query: String,
    val summary: String,
    val snippets: List<SearchSnippet> = emptyList(),
    val sourceUrl: String = "",
    val markdown: String? = null,
    val httpCode: Int = 0,
    val errorCode: String = ""
) {
    fun engineTag(): String = "serpapi:$engine"
}

data class SerpApiIntent(
    val engine: String,
    val query: String,
    val location: String? = null
)

/**
 * Unified Settings-only SerpApi HTTP GET client supporting all allowlisted engines with one key.
 * Never reads from BuildConfig or .env; requires `serpapi_key` saved in Settings.
 */
class SerpApiClient(
    private val context: Context,
    private val httpClient: OkHttpClient = defaultHttpClient
) {
    companion object {
        const val ERROR_KEY_MISSING = "serpapi_key_missing"
        const val MISSING_KEY_MESSAGE = "Add your SerpApi key in Settings first ($ERROR_KEY_MISSING)"
        internal const val SEARCH_ENDPOINT = "https://serpapi.com/search.json"

        private val SERAPI_REGEX = Regex("""\b(?:serapi|serpapi)\b""", RegexOption.IGNORE_CASE)
        private val GOOGLE_MAP_REGEX = Regex("""\bgoogle\s+maps?\b""", RegexOption.IGNORE_CASE)
        private val NEARBY_REGEX = Regex("""\b(?:nearby|near\s+me)\b""", RegexOption.IGNORE_CASE)
        private val KEY_MGMT_REGEX = Regex("""^(?:set|save|clear|delete|remove|update)\s+(?:my\s+)?(?:serapi|serpapi)\b""", RegexOption.IGNORE_CASE)
        private val APP_LAUNCH_ONLY_REGEX = Regex("""^(?:open|launch|start)\s+(?:the\s+)?google\s+maps?$""", RegexOption.IGNORE_CASE)
        private val STRIP_MAP_PREFIX_REGEX = Regex(
            """^(?:please\s+|can\s+you\s+)?(?:use\s+|using\s+|via\s+|on\s+|with\s+)?(?:serapi|serpapi|google\s+maps?|maps)\s*(?:to\s+)?(?:search|find|show|look\s*up)?\s*(?:for\s+)?""",
            RegexOption.IGNORE_CASE
        )
        private val STRIP_LEADING_VERB_REGEX = Regex(
            """^(?:please\s+)?(?:search|find|show(?:\s+me)?|look\s*up|check)\s+(?:for\s+)?""",
            RegexOption.IGNORE_CASE
        )
        private val STRIP_INLINE_NOISE_REGEX = Regex(
            """\b(?:using|via|on|with)\s+(?:serapi|serpapi|google\s+maps?)\b|\b(?:serapi|serpapi|google\s+maps?)\b""",
            RegexOption.IGNORE_CASE
        )

        val ALLOWED_ENGINES: Set<String> = setOf(
            "google",
            "google_maps",
            "google_local",
            "google_news",
            "google_lens",
            "google_images",
            "google_shopping",
            "youtube",
            "google_scholar"
        )

        private val defaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .writeTimeout(8, TimeUnit.SECONDS)
                .build()
        }

        internal fun normalizeEngine(raw: String): String? {
            val clean = raw.trim().lowercase(Locale.US)
            return clean.takeIf { it in ALLOWED_ENGINES }
        }

        fun resolveSearchIntent(rawInput: String): SerpApiIntent? {
            val trimmed = rawInput.trim().trimEnd('.', '!', '?')
            if (trimmed.isBlank()) return null
            val low = trimmed.lowercase(Locale.US)
            if (KEY_MGMT_REGEX.containsMatchIn(low) || APP_LAUNCH_ONLY_REGEX.matches(low)) return null
            if (low == "google map" || low == "google maps") return null
            if (low.startsWith("open ") && !SERAPI_REGEX.containsMatchIn(low) && !NEARBY_REGEX.containsMatchIn(low)) {
                return null
            }

            if (low.startsWith("frame.serpapi_search ")) {
                val rest = trimmed.drop("frame.serpapi_search".length).trim()
                val firstTok = rest.substringBefore(" ").lowercase(Locale.US)
                return if (firstTok in ALLOWED_ENGINES) {
                    SerpApiIntent(firstTok, rest.substringAfter(" ", "").trim())
                } else {
                    SerpApiIntent("google", rest)
                }
            }

            if (low.startsWith("news about ")) {
                val q = trimmed.drop("news about ".length).trim()
                if (q.isNotBlank()) return SerpApiIntent("google_news", q)
            }

            val isMapRequest = SERAPI_REGEX.containsMatchIn(low) ||
                GOOGLE_MAP_REGEX.containsMatchIn(low) ||
                NEARBY_REGEX.containsMatchIn(low) ||
                low.startsWith("maps ")
            if (!isMapRequest) return null

            var cleaned = trimmed
            cleaned = cleaned.replace(STRIP_MAP_PREFIX_REGEX, "")
            cleaned = cleaned.replace(STRIP_INLINE_NOISE_REGEX, " ")
            cleaned = cleaned.replace(STRIP_LEADING_VERB_REGEX, "")
            cleaned = cleaned.replace(Regex("""\bnear\s+me\b""", RegexOption.IGNORE_CASE), " ")
            cleaned = cleaned.replace(Regex("""^\s*nearby\s+""", RegexOption.IGNORE_CASE), "")
            cleaned = cleaned.replace(Regex("""\s+nearby\s*$""", RegexOption.IGNORE_CASE), "")
            cleaned = cleaned.replace(Regex("""\s{2,}"""), " ").trim(' ', ',', '-', ':')
            val finalQuery = cleaned.ifBlank { trimmed }
            return SerpApiIntent("google_maps", finalQuery)
        }

        internal fun buildSpokenSummary(engine: String, query: String, json: JSONObject): Triple<String, List<SearchSnippet>, String> {
            val snippets = mutableListOf<SearchSnippet>()
            var spoken = ""
            var url = ""

            val answerBox = json.optJSONObject("answer_box")
            if (answerBox != null) {
                val ans = answerBox.optString("answer")
                    .ifBlank { answerBox.optString("snippet") }
                    .ifBlank { answerBox.optString("result") }
                    .trim()
                if (ans.isNotBlank()) {
                    spoken = ans
                    url = answerBox.optString("link").trim()
                    snippets.add(SearchSnippet(answerBox.optString("title").ifBlank { query }, ans, url))
                }
            }

            if (engine == "google_maps" || engine == "google_local") {
                val places = json.optJSONArray("local_results")
                    ?: json.optJSONObject("local_results")?.optJSONArray("places")
                    ?: JSONArray()
                for (i in 0 until places.length().coerceAtMost(4)) {
                    val p = places.optJSONObject(i) ?: continue
                    val title = p.optString("title").trim()
                    val rating = p.optDouble("rating", Double.NaN)
                    val addr = p.optString("address").trim()
                    val link = p.optString("website").ifBlank { p.optString("gps_coordinates")?.takeIf { it.isNotBlank() }?.let { "" }.orEmpty() }
                    val detail = buildString {
                        if (title.isNotBlank()) append(title)
                        if (!rating.isNaN()) append(" (${rating} stars)")
                        if (addr.isNotBlank()) append(" — $addr")
                    }.trim()
                    if (detail.isNotBlank()) {
                        snippets.add(SearchSnippet(title.ifBlank { query }, detail, link))
                    }
                }
                if (spoken.isBlank() && snippets.isNotEmpty()) {
                    spoken = snippets.first().content
                    url = snippets.first().url
                }
            }

            if (engine == "google_news") {
                val news = json.optJSONArray("news_results") ?: JSONArray()
                for (i in 0 until news.length().coerceAtMost(4)) {
                    val item = news.optJSONObject(i) ?: continue
                    val title = item.optString("title").trim()
                    val source = item.optJSONObject("source")?.optString("name")
                        ?: item.optString("source").trim()
                    val snippet = item.optString("snippet").trim()
                    val link = item.optString("link").trim()
                    val text = listOfNotNull(
                        title.takeIf { it.isNotBlank() },
                        source.takeIf { it.isNotBlank() }?.let { "($it)" },
                        snippet.takeIf { it.isNotBlank() }
                    ).joinToString(" ")
                    if (text.isNotBlank()) {
                        snippets.add(SearchSnippet(title.ifBlank { query }, snippet.ifBlank { text }, link))
                        if (spoken.isBlank()) {
                            spoken = listOfNotNull(
                                title.takeIf { it.isNotBlank() },
                                source.takeIf { it.isNotBlank() }?.let { "via $it" }
                            ).joinToString(" ")
                            url = link
                        }
                    }
                }
            }

            if (engine == "youtube") {
                val videos = json.optJSONArray("video_results") ?: JSONArray()
                for (i in 0 until videos.length().coerceAtMost(4)) {
                    val v = videos.optJSONObject(i) ?: continue
                    val title = v.optString("title").trim()
                    val channel = v.optJSONObject("channel")?.optString("name").orEmpty().trim()
                    val link = v.optString("link").trim()
                    val desc = listOfNotNull(
                        title.takeIf { it.isNotBlank() },
                        channel.takeIf { it.isNotBlank() }?.let { "by $it" }
                    ).joinToString(" ")
                    if (desc.isNotBlank()) snippets.add(SearchSnippet(title, desc, link))
                }
            }

            if (engine == "google_shopping") {
                val items = json.optJSONArray("shopping_results") ?: JSONArray()
                for (i in 0 until items.length().coerceAtMost(4)) {
                    val item = items.optJSONObject(i) ?: continue
                    val title = item.optString("title").trim()
                    val price = item.optString("price").trim()
                    val link = item.optString("link").trim()
                    val desc = listOfNotNull(title.takeIf { it.isNotBlank() }, price.takeIf { it.isNotBlank() }).joinToString(" — ")
                    if (desc.isNotBlank()) snippets.add(SearchSnippet(title, desc, link))
                }
            }

            if (engine == "google_images" || engine == "google_lens") {
                val arr = json.optJSONArray("images_results")
                    ?: json.optJSONArray("visual_matches")
                    ?: JSONArray()
                for (i in 0 until arr.length().coerceAtMost(4)) {
                    val item = arr.optJSONObject(i) ?: continue
                    val title = item.optString("title").trim()
                    val link = item.optString("link").trim()
                    if (title.isNotBlank()) snippets.add(SearchSnippet(title, title, link))
                }
            }

            val organic = json.optJSONArray("organic_results") ?: JSONArray()
            for (i in 0 until organic.length().coerceAtMost(4)) {
                val item = organic.optJSONObject(i) ?: continue
                val title = item.optString("title").trim()
                val snippet = item.optString("snippet").trim()
                val link = item.optString("link").trim()
                if (title.isNotBlank() || snippet.isNotBlank()) {
                    snippets.add(SearchSnippet(title.ifBlank { query }, snippet.ifBlank { title }, link))
                }
            }

            if (spoken.isBlank() && snippets.isNotEmpty()) {
                val top = snippets.first()
                spoken = if (top.content.isNotBlank() && !top.content.equals(top.title, ignoreCase = true)) {
                    "${top.title}: ${top.content}"
                } else {
                    top.title.ifBlank { top.content }
                }
                url = top.url
            }

            val concise = WebSearchSpeakSkill.trimToTwoSentences(spoken)
            return Triple(concise, snippets, url)
        }
    }

    suspend fun search(
        engine: String,
        query: String,
        location: String? = null,
        imageUrl: String? = null,
        imageId: String? = null,
        outputMd: Boolean = false,
        ll: String? = null,
        keyOverrideForTest: String? = null
    ): SerpApiResult = withContext(Dispatchers.IO) {
        val normalizedEngine = normalizeEngine(engine)
            ?: return@withContext SerpApiResult(
                ok = false,
                engine = engine,
                query = query,
                summary = "Unsupported SerpApi engine: $engine",
                errorCode = "serpapi_unsupported_engine"
            )
        val cleanQuery = query.trim()
        val apiKey = keyOverrideForTest ?: ApiKeyProvider.getSerpApiKey(context)
        if (apiKey.isBlank()) {
            DebugLog.warn("SerpApi", "$ERROR_KEY_MISSING for engine=$normalizedEngine")
            return@withContext SerpApiResult(
                ok = false,
                engine = normalizedEngine,
                query = cleanQuery,
                summary = MISSING_KEY_MESSAGE,
                errorCode = ERROR_KEY_MISSING
            )
        }
        if (cleanQuery.isBlank() && imageUrl.isNullOrBlank() && imageId.isNullOrBlank()) {
            return@withContext SerpApiResult(
                ok = false,
                engine = normalizedEngine,
                query = "",
                summary = "Please provide a search query.",
                errorCode = "serpapi_empty_query"
            )
        }

        val (savedCity, savedLl) = if (location.isNullOrBlank() && ll.isNullOrBlank()) {
            ApiKeyProvider.getSavedLocationHint(context)
        } else {
            null to null
        }
        val effectiveLocation = location?.trim()?.takeIf { it.isNotBlank() } ?: savedCity
        val effectiveLl = ll?.trim()?.takeIf { it.isNotBlank() } ?: savedLl

        val urlBuilder = SEARCH_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("engine", normalizedEngine)
            .addQueryParameter("api_key", apiKey)
        when (normalizedEngine) {
            "youtube" -> urlBuilder.addQueryParameter("search_query", cleanQuery)
            "google_lens" -> {
                if (!imageUrl.isNullOrBlank()) urlBuilder.addQueryParameter("url", imageUrl.trim())
                if (!imageId.isNullOrBlank()) urlBuilder.addQueryParameter("image_id", imageId.trim())
                if (cleanQuery.isNotBlank()) urlBuilder.addQueryParameter("q", cleanQuery)
            }
            "google_maps" -> {
                urlBuilder.addQueryParameter("q", cleanQuery)
                urlBuilder.addQueryParameter("type", "search")
                if (!effectiveLl.isNullOrBlank()) {
                    urlBuilder.addQueryParameter("ll", effectiveLl)
                }
            }
            else -> urlBuilder.addQueryParameter("q", cleanQuery)
        }
        if (!effectiveLocation.isNullOrBlank() && normalizedEngine != "google_maps") {
            urlBuilder.addQueryParameter("location", effectiveLocation)
        } else if (!effectiveLocation.isNullOrBlank() && effectiveLl.isNullOrBlank()) {
            urlBuilder.addQueryParameter("location", effectiveLocation)
        }
        if (outputMd) {
            urlBuilder.addQueryParameter("output", "md")
        }

        val req = Request.Builder()
            .url(urlBuilder.build())
            .addHeader("Accept", if (outputMd) "text/markdown, application/json" else "application/json")
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (resp.code == 429) {
                    val code = "serpapi_http_429"
                    DebugLog.warn("SerpApi", "$code rate limited for engine=$normalizedEngine")
                    return@withContext SerpApiResult(
                        ok = false,
                        engine = normalizedEngine,
                        query = cleanQuery,
                        summary = "SerpApi rate limit reached ($code). Please try again shortly.",
                        httpCode = 429,
                        errorCode = code
                    )
                }
                if (!resp.isSuccessful) {
                    val code = "serpapi_http_${resp.code}"
                    DebugLog.warn("SerpApi", "$code for engine=$normalizedEngine")
                    return@withContext SerpApiResult(
                        ok = false,
                        engine = normalizedEngine,
                        query = cleanQuery,
                        summary = "SerpApi request failed ($code).",
                        httpCode = resp.code,
                        errorCode = code
                    )
                }
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) {
                    val code = "serpapi_empty_body"
                    return@withContext SerpApiResult(
                        ok = false,
                        engine = normalizedEngine,
                        query = cleanQuery,
                        summary = "SerpApi returned an empty response (serpapi_http_${resp.code}).",
                        httpCode = resp.code,
                        errorCode = code
                    )
                }
                if (outputMd && !body.trimStart().startsWith("{")) {
                    val concise = WebSearchSpeakSkill.trimToTwoSentences(body)
                        .ifBlank { "No SerpApi results for $cleanQuery." }
                    return@withContext SerpApiResult(
                        ok = true,
                        engine = normalizedEngine,
                        query = cleanQuery,
                        summary = concise,
                        markdown = body,
                        httpCode = resp.code
                    )
                }
                val json = JSONObject(body)
                val apiError = json.optString("error").trim()
                if (apiError.isNotBlank()) {
                    return@withContext SerpApiResult(
                        ok = false,
                        engine = normalizedEngine,
                        query = cleanQuery,
                        summary = apiError,
                        httpCode = resp.code,
                        errorCode = "serpapi_api_error"
                    )
                }
                val (summary, snippets, sourceUrl) = buildSpokenSummary(normalizedEngine, cleanQuery, json)
                if (summary.isBlank() && snippets.isEmpty()) {
                    return@withContext SerpApiResult(
                        ok = false,
                        engine = normalizedEngine,
                        query = cleanQuery,
                        summary = "No SerpApi results found for $cleanQuery.",
                        httpCode = resp.code,
                        errorCode = "serpapi_no_results"
                    )
                }
                SerpApiResult(
                    ok = true,
                    engine = normalizedEngine,
                    query = cleanQuery,
                    summary = summary.ifBlank { "Found results for $cleanQuery." },
                    snippets = snippets,
                    sourceUrl = sourceUrl,
                    httpCode = resp.code
                )
            }
        }.getOrElse { err ->
            val code = "serpapi_network_error"
            val msg = "SerpApi error ($code): ${err.message ?: "network"}"
            DebugLog.warn("SerpApi", msg)
            SerpApiResult(
                ok = false,
                engine = normalizedEngine,
                query = cleanQuery,
                summary = msg,
                errorCode = code
            )
        }
    }
}
