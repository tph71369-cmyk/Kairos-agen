package com.kairos.agent.intelligence

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class DecisionStatus(val label: String) {
    OPEN("Open"),
    REVIEWED("Reviewed"),
    RESOLVED("Resolved")
}

data class DecisionEntry(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val contextNote: String = "",
    val options: List<String> = emptyList(),
    val chosenOption: String = "",
    val expectedOutcome: String = "",
    val actualOutcome: String = "",
    val confidencePercent: Int = 70,
    val reviewAtMs: Long = 0L,
    val status: DecisionStatus = DecisionStatus.OPEN,
    val tags: List<String> = emptyList(),
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis()
)

enum class DecisionOutcomeMatch(val label: String) {
    MATCHED("Matched expectation"),
    PARTIAL("Partially matched"),
    DIVERGED("Diverged"),
    UNCOMPARED("Missing expected/actual text")
}

data class DecisionInsights(
    val totalDecisions: Int = 0,
    val openCount: Int = 0,
    val dueForReviewCount: Int = 0,
    val resolvedCount: Int = 0,
    val avgConfidencePercent: Int = 0
)

data class DecisionRetrospectiveSummary(
    val resolvedCount: Int = 0,
    val avgResolvedConfidencePercent: Int = 0,
    val matchedCount: Int = 0,
    val partialCount: Int = 0,
    val divergedCount: Int = 0,
    val uncomparedCount: Int = 0,
    val calibrationNote: String = "No resolved decisions with recorded outcomes yet."
)

/**
 * Persistent Decision Journal tracking important choices, rationale, confidence,
 * review schedule, and actual outcomes in its own dedicated SharedPreferences store
 * (`kairos_decision_journal`).
 */
object DecisionJournalStore {
    const val PREFS_NAME = "kairos_decision_journal"
    private const val KEY_ENTRIES = "entries_v1"
    private const val MAX_ENTRIES = 150
    private const val DEFAULT_REVIEW_DAYS_MS = 7L * 24L * 60L * 60L * 1000L

    private val _entries = MutableStateFlow<List<DecisionEntry>>(emptyList())
    val entries: StateFlow<List<DecisionEntry>> = _entries.asStateFlow()

    @Volatile
    private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _entries.value = prefs.getString(KEY_ENTRIES, null)?.let { parseEntries(it) }.orEmpty()
        loaded = true
    }

    fun invalidateCache() {
        loaded = false
        _entries.value = emptyList()
    }

    fun addDecision(
        context: Context,
        title: String,
        contextNote: String = "",
        options: List<String> = emptyList(),
        chosenOption: String = "",
        expectedOutcome: String = "",
        confidencePercent: Int = 70,
        reviewAtMs: Long = 0L,
        tags: List<String> = emptyList(),
        nowMs: Long = System.currentTimeMillis()
    ): DecisionEntry {
        load(context)
        val cleanTitle = title.trim().take(120)
        require(cleanTitle.isNotEmpty()) { "Decision title cannot be blank." }
        val cleanOptions = options.map { it.trim().take(80) }.filter { it.isNotEmpty() }.take(8)
        val cleanTags = tags.map { it.trim().lowercase().take(24) }.filter { it.isNotEmpty() }.distinct().take(6)

        val entry = DecisionEntry(
            title = cleanTitle,
            contextNote = contextNote.trim().take(500),
            options = cleanOptions,
            chosenOption = chosenOption.trim().take(120),
            expectedOutcome = expectedOutcome.trim().take(360),
            confidencePercent = confidencePercent.coerceIn(0, 100),
            reviewAtMs = if (reviewAtMs > 0L) reviewAtMs else nowMs + DEFAULT_REVIEW_DAYS_MS,
            status = DecisionStatus.OPEN,
            tags = cleanTags,
            createdAtMs = nowMs,
            updatedAtMs = nowMs
        )
        _entries.value = (listOf(entry) + _entries.value).take(MAX_ENTRIES)
        persist(context)
        return entry
    }

    fun recordOutcome(
        context: Context,
        id: String,
        actualOutcome: String,
        status: DecisionStatus = DecisionStatus.RESOLVED,
        nowMs: Long = System.currentTimeMillis()
    ): DecisionEntry? {
        load(context)
        var updated: DecisionEntry? = null
        _entries.value = _entries.value.map { entry ->
            if (entry.id == id) {
                entry.copy(
                    actualOutcome = actualOutcome.trim().take(500),
                    status = status,
                    updatedAtMs = nowMs
                ).also { updated = it }
            } else entry
        }
        if (updated != null) persist(context)
        return updated
    }

    fun reopenDecision(context: Context, id: String, nowMs: Long = System.currentTimeMillis()) {
        load(context)
        _entries.value = _entries.value.map { entry ->
            if (entry.id == id) entry.copy(status = DecisionStatus.OPEN, updatedAtMs = nowMs) else entry
        }
        persist(context)
    }

    fun deleteDecision(context: Context, id: String) {
        load(context)
        _entries.value = _entries.value.filterNot { it.id == id }
        persist(context)
    }

    fun dueForReview(context: Context, nowMs: Long = System.currentTimeMillis()): List<DecisionEntry> {
        load(context)
        return _entries.value.filter {
            it.status == DecisionStatus.OPEN && it.reviewAtMs > 0L && it.reviewAtMs <= nowMs
        }.sortedBy { it.reviewAtMs }
    }

    fun search(
        items: List<DecisionEntry> = _entries.value,
        query: String = "",
        statusFilter: DecisionStatus? = null
    ): List<DecisionEntry> {
        val q = query.trim().lowercase()
        return items.filter { entry ->
            val statusOk = statusFilter == null || entry.status == statusFilter
            if (!statusOk) return@filter false
            if (q.isEmpty()) return@filter true
            entry.title.lowercase().contains(q) ||
                entry.contextNote.lowercase().contains(q) ||
                entry.chosenOption.lowercase().contains(q) ||
                entry.expectedOutcome.lowercase().contains(q) ||
                entry.actualOutcome.lowercase().contains(q) ||
                entry.tags.any { it.lowercase().contains(q) }
        }
    }

    /**
     * Lightweight lexical overlap comparison between expected and actual outcomes.
     * Clearly heuristic — never presented as an AI judgment.
     */
    fun compareExpectedVsActual(entry: DecisionEntry): DecisionOutcomeMatch {
        val exp = entry.expectedOutcome.trim()
        val act = entry.actualOutcome.trim()
        if (exp.isEmpty() || act.isEmpty()) return DecisionOutcomeMatch.UNCOMPARED

        val stopWords = setOf("the", "and", "for", "with", "that", "this", "from", "into", "will", "was", "were", "have", "had", "but", "not")
        fun tokenize(s: String): Set<String> = s.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 3 && it !in stopWords }
            .toSet()

        val expTokens = tokenize(exp)
        val actTokens = tokenize(act)
        if (expTokens.isEmpty() || actTokens.isEmpty()) return DecisionOutcomeMatch.UNCOMPARED

        val negativeCue = listOf("missed", "failed", "worse", "didn't", "didnt", "never", "unable", "cancelled", "dropped").any {
            act.lowercase().contains(it)
        }
        val overlap = expTokens.intersect(actTokens).size.toFloat() / expTokens.size.toFloat()
        return when {
            negativeCue && overlap < 0.6f -> DecisionOutcomeMatch.DIVERGED
            overlap >= 0.45f -> DecisionOutcomeMatch.MATCHED
            overlap >= 0.15f -> DecisionOutcomeMatch.PARTIAL
            else -> DecisionOutcomeMatch.DIVERGED
        }
    }

    fun computeRetrospective(items: List<DecisionEntry> = _entries.value): DecisionRetrospectiveSummary {
        val resolved = items.filter { it.status == DecisionStatus.RESOLVED || it.status == DecisionStatus.REVIEWED }
        if (resolved.isEmpty()) return DecisionRetrospectiveSummary()
        val avgConf = resolved.map { it.confidencePercent }.average().toInt()
        val buckets = resolved.groupingBy { compareExpectedVsActual(it) }.eachCount()
        val matched = buckets[DecisionOutcomeMatch.MATCHED] ?: 0
        val partial = buckets[DecisionOutcomeMatch.PARTIAL] ?: 0
        val diverged = buckets[DecisionOutcomeMatch.DIVERGED] ?: 0
        val uncompared = buckets[DecisionOutcomeMatch.UNCOMPARED] ?: 0
        val comparedTotal = matched + partial + diverged
        val note = when {
            comparedTotal == 0 -> "Add both expected and actual outcomes to see retrospective comparisons."
            diverged > matched -> "Heuristic check: $diverged/$comparedTotal resolved outcome(s) diverged from expectation (avg confidence $avgConf%). Consider calibrating assumptions."
            matched >= comparedTotal / 2 + 1 -> "Heuristic check: $matched/$comparedTotal resolved outcome(s) broadly matched expectation (avg confidence $avgConf%)."
            else -> "Heuristic check: mixed results across $comparedTotal compared decision(s) ($matched matched, $partial partial, $diverged diverged)."
        }
        return DecisionRetrospectiveSummary(
            resolvedCount = resolved.size,
            avgResolvedConfidencePercent = avgConf,
            matchedCount = matched,
            partialCount = partial,
            divergedCount = diverged,
            uncomparedCount = uncompared,
            calibrationNote = note
        )
    }

    fun computeInsights(
        items: List<DecisionEntry> = _entries.value,
        nowMs: Long = System.currentTimeMillis()
    ): DecisionInsights {
        if (items.isEmpty()) return DecisionInsights()
        val open = items.count { it.status == DecisionStatus.OPEN }
        val due = items.count { it.status == DecisionStatus.OPEN && it.reviewAtMs > 0L && it.reviewAtMs <= nowMs }
        val resolved = items.count { it.status == DecisionStatus.RESOLVED || it.status == DecisionStatus.REVIEWED }
        val avgConf = items.map { it.confidencePercent }.average().toInt()
        return DecisionInsights(
            totalDecisions = items.size,
            openCount = open,
            dueForReviewCount = due,
            resolvedCount = resolved,
            avgConfidencePercent = avgConf
        )
    }

    fun exportJson(context: Context): JSONObject {
        load(context)
        return JSONObject().put("entries", encodeEntries(_entries.value))
    }

    fun importJson(context: Context, obj: JSONObject) {
        _entries.value = obj.optJSONArray("entries")?.let { decodeEntries(it) }.orEmpty().take(MAX_ENTRIES)
        loaded = true
        persist(context)
    }

    fun hasPersistedData(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).contains(KEY_ENTRIES)

    private fun persist(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ENTRIES, encodeEntries(_entries.value).toString())
            .apply()
    }

    private fun encodeEntries(list: List<DecisionEntry>): JSONArray = JSONArray().apply {
        list.take(MAX_ENTRIES).forEach { e ->
            put(
                JSONObject().apply {
                    put("id", e.id)
                    put("title", e.title)
                    put("contextNote", e.contextNote)
                    put("options", JSONArray(e.options))
                    put("chosenOption", e.chosenOption)
                    put("expectedOutcome", e.expectedOutcome)
                    put("actualOutcome", e.actualOutcome)
                    put("confidencePercent", e.confidencePercent)
                    put("reviewAtMs", e.reviewAtMs)
                    put("status", e.status.name)
                    put("tags", JSONArray(e.tags))
                    put("createdAtMs", e.createdAtMs)
                    put("updatedAtMs", e.updatedAtMs)
                }
            )
        }
    }

    private fun decodeEntries(arr: JSONArray): List<DecisionEntry> = buildList {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.optString("title").trim()
            if (title.isEmpty()) continue
            val optsArr = o.optJSONArray("options")
            val opts = buildList {
                if (optsArr != null) {
                    for (j in 0 until optsArr.length()) {
                        optsArr.optString(j).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                    }
                }
            }
            val tagsArr = o.optJSONArray("tags")
            val tags = buildList {
                if (tagsArr != null) {
                    for (j in 0 until tagsArr.length()) {
                        tagsArr.optString(j).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                    }
                }
            }
            val status = runCatching {
                DecisionStatus.valueOf(o.optString("status", DecisionStatus.OPEN.name))
            }.getOrDefault(DecisionStatus.OPEN)
            add(
                DecisionEntry(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                    title = title,
                    contextNote = o.optString("contextNote"),
                    options = opts,
                    chosenOption = o.optString("chosenOption"),
                    expectedOutcome = o.optString("expectedOutcome"),
                    actualOutcome = o.optString("actualOutcome"),
                    confidencePercent = o.optInt("confidencePercent", 70).coerceIn(0, 100),
                    reviewAtMs = o.optLong("reviewAtMs", 0L),
                    status = status,
                    tags = tags,
                    createdAtMs = o.optLong("createdAtMs", 0L),
                    updatedAtMs = o.optLong("updatedAtMs", 0L)
                )
            )
        }
    }

    private fun parseEntries(raw: String): List<DecisionEntry>? =
        runCatching { decodeEntries(JSONArray(raw)) }.getOrNull()
}
