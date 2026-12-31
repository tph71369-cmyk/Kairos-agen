package com.kairos.agent.intelligence

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

enum class PatternCategory(val label: String) {
    STUDY_HABIT("Study Habit"),
    PREFERENCE("Preference"),
    CORRECTION("Correction"),
    SHORTCUT("Shortcut"),
    FOCUS_TRIGGER("Focus Trigger")
}

enum class ExplanationLength(val label: String, val promptDirective: String) {
    CONCISE("Concise", "Prefer concise bullet answers."),
    BALANCED("Balanced", "Use clear, moderately detailed explanations."),
    DETAILED("Detailed", "Give thorough step-by-step explanations with examples.")
}

enum class TaskBreakdownStyle(val label: String, val promptDirective: String) {
    MICRO_STEPS("Micro-steps", "Break tasks into small 5–10 minute steps."),
    STANDARD("Standard", "Break tasks into clear sequential steps."),
    HIGH_LEVEL("High-level", "Summarize tasks as high-level milestones.")
}

enum class ReminderTiming(val label: String, val promptDirective: String) {
    EARLY("Early", "Surface reminders well ahead of deadlines."),
    JUST_IN_TIME("Just-in-time", "Time reminders right before action is needed."),
    MINIMAL("Minimal", "Keep reminders minimal and only for urgent items.")
}

enum class InterruptionFrequency(val label: String, val promptDirective: String) {
    QUIET("Quiet", "Avoid proactive interruptions unless urgent."),
    BALANCED("Balanced", "Allow occasional helpful nudges."),
    PROACTIVE("Proactive", "Offer frequent progress check-ins and reminders.")
}

enum class StudySuggestionStyle(val label: String, val promptDirective: String) {
    HINTS_FIRST("Hints first", "Guide with hints before giving full solutions."),
    MIXED("Mixed", "Combine short hints with concise worked examples."),
    DIRECT("Direct", "Show the direct solution and key takeaway immediately.")
}

data class PersonalisationProfile(
    val learningEnabled: Boolean = true,
    val explanationLength: ExplanationLength = ExplanationLength.BALANCED,
    val taskBreakdownStyle: TaskBreakdownStyle = TaskBreakdownStyle.STANDARD,
    val reminderTiming: ReminderTiming = ReminderTiming.JUST_IN_TIME,
    val interruptionFrequency: InterruptionFrequency = InterruptionFrequency.BALANCED,
    val studySuggestionStyle: StudySuggestionStyle = StudySuggestionStyle.HINTS_FIRST,
    val updatedAtMs: Long = 0L
)

data class LearnedPattern(
    val id: String = UUID.randomUUID().toString(),
    val category: PatternCategory = PatternCategory.PREFERENCE,
    val summary: String,
    val detail: String = "",
    val evidenceCount: Int = 1,
    val confidence: Float = 0.6f,
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val source: String = "observed",
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis()
)

data class CorrectionFeedback(
    val id: String = UUID.randomUUID().toString(),
    val topic: String,
    val originalBehavior: String,
    val preferredBehavior: String,
    val tsMs: Long = System.currentTimeMillis()
)

/**
 * Persistent Learning Engine storing observed user patterns, preferences, explicit
 * corrections, and structured user-approved personalisation settings in its own
 * dedicated SharedPreferences store (`kairos_learning_engine`).
 */
object LearningEngineStore {
    const val PREFS_NAME = "kairos_learning_engine"
    private const val KEY_PATTERNS = "patterns_v1"
    private const val KEY_CORRECTIONS = "corrections_v1"
    private const val KEY_PROFILE = "profile_v1"
    private const val MAX_PATTERNS = 120
    private const val MAX_CORRECTIONS = 80

    private val _patterns = MutableStateFlow<List<LearnedPattern>>(emptyList())
    val patterns: StateFlow<List<LearnedPattern>> = _patterns.asStateFlow()

    private val _corrections = MutableStateFlow<List<CorrectionFeedback>>(emptyList())
    val corrections: StateFlow<List<CorrectionFeedback>> = _corrections.asStateFlow()

    private val _profile = MutableStateFlow(PersonalisationProfile())
    val profile: StateFlow<PersonalisationProfile> = _profile.asStateFlow()

    @Volatile
    private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _patterns.value = prefs.getString(KEY_PATTERNS, null)?.let { parsePatterns(it) }.orEmpty()
        _corrections.value = prefs.getString(KEY_CORRECTIONS, null)?.let { parseCorrections(it) }.orEmpty()
        _profile.value = prefs.getString(KEY_PROFILE, null)?.let { parseProfile(it) } ?: PersonalisationProfile()
        loaded = true
    }

    fun invalidateCache() {
        loaded = false
        _patterns.value = emptyList()
        _corrections.value = emptyList()
        _profile.value = PersonalisationProfile()
    }

    fun updateProfile(
        context: Context,
        transform: (PersonalisationProfile) -> PersonalisationProfile
    ): PersonalisationProfile {
        load(context)
        val updated = transform(_profile.value).copy(updatedAtMs = System.currentTimeMillis())
        _profile.value = updated
        persist(context)
        return updated
    }

    fun setLearningEnabled(context: Context, enabled: Boolean): PersonalisationProfile =
        updateProfile(context) { it.copy(learningEnabled = enabled) }

    fun resetAll(context: Context) {
        _patterns.value = emptyList()
        _corrections.value = emptyList()
        _profile.value = PersonalisationProfile(updatedAtMs = System.currentTimeMillis())
        loaded = true
        persist(context)
    }

    fun recordObservation(
        context: Context,
        category: PatternCategory,
        summary: String,
        detail: String = "",
        source: String = "observed",
        pinned: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): LearnedPattern {
        load(context)
        val cleanSummary = summary.trim().take(140)
        val cleanDetail = detail.trim().take(360)
        require(cleanSummary.isNotEmpty()) { "Observation summary cannot be blank." }

        val normKey = normalizeKey(category, cleanSummary)
        val existing = _patterns.value.firstOrNull {
            !it.archived && normalizeKey(it.category, it.summary) == normKey
        }

        val result = if (existing != null) {
            val nextCount = existing.evidenceCount + 1
            val nextConf = (existing.confidence + 0.08f).coerceAtMost(0.99f)
            existing.copy(
                detail = cleanDetail.ifBlank { existing.detail },
                evidenceCount = nextCount,
                confidence = nextConf,
                pinned = existing.pinned || pinned,
                source = source.ifBlank { existing.source },
                updatedAtMs = nowMs
            )
        } else {
            LearnedPattern(
                category = category,
                summary = cleanSummary,
                detail = cleanDetail,
                evidenceCount = 1,
                confidence = if (category == PatternCategory.CORRECTION) 0.85f else 0.60f,
                pinned = pinned,
                archived = false,
                source = source.ifBlank { "observed" },
                createdAtMs = nowMs,
                updatedAtMs = nowMs
            )
        }

        val updatedList = (listOf(result) + _patterns.value.filterNot { it.id == result.id })
            .sortedByDescending { it.updatedAtMs }
            .take(MAX_PATTERNS)
        _patterns.value = updatedList
        persist(context)
        return result
    }

    fun recordCorrection(
        context: Context,
        topic: String,
        originalBehavior: String,
        preferredBehavior: String,
        nowMs: Long = System.currentTimeMillis()
    ): CorrectionFeedback {
        load(context)
        val cleanTopic = topic.trim().take(80).ifBlank { "General" }
        val cleanOriginal = originalBehavior.trim().take(180)
        val cleanPreferred = preferredBehavior.trim().take(220)
        require(cleanPreferred.isNotEmpty()) { "Preferred behavior cannot be blank." }

        val feedback = CorrectionFeedback(
            topic = cleanTopic,
            originalBehavior = cleanOriginal,
            preferredBehavior = cleanPreferred,
            tsMs = nowMs
        )
        _corrections.value = (listOf(feedback) + _corrections.value).take(MAX_CORRECTIONS)

        // Promote explicit correction into an actionable learned pattern immediately.
        val detail = if (cleanOriginal.isNotBlank()) {
            "Instead of: $cleanOriginal → Prefer: $cleanPreferred"
        } else {
            cleanPreferred
        }
        recordObservation(
            context = context,
            category = PatternCategory.CORRECTION,
            summary = "$cleanTopic: $cleanPreferred".take(140),
            detail = detail,
            source = "user_correction",
            pinned = true,
            nowMs = nowMs
        )
        persist(context)
        return feedback
    }

    fun togglePin(context: Context, id: String) {
        load(context)
        _patterns.value = _patterns.value.map {
            if (it.id == id) it.copy(pinned = !it.pinned, updatedAtMs = System.currentTimeMillis()) else it
        }
        persist(context)
    }

    fun setArchived(context: Context, id: String, archived: Boolean) {
        load(context)
        _patterns.value = _patterns.value.map {
            if (it.id == id) it.copy(archived = archived, updatedAtMs = System.currentTimeMillis()) else it
        }
        persist(context)
    }

    fun deletePattern(context: Context, id: String) {
        load(context)
        _patterns.value = _patterns.value.filterNot { it.id == id }
        persist(context)
    }

    fun topRelevantPatterns(
        context: Context,
        limit: Int = 5,
        includeArchived: Boolean = false
    ): List<LearnedPattern> {
        load(context)
        return _patterns.value
            .filter { includeArchived || !it.archived }
            .sortedWith(
                compareByDescending<LearnedPattern> { it.pinned }
                    .thenByDescending { it.confidence }
                    .thenByDescending { it.evidenceCount }
                    .thenByDescending { it.updatedAtMs }
            )
            .take(limit)
    }

    /**
     * Builds concise prompt personalization guidance when learning is enabled.
     * Returns empty string when disabled globally by the user.
     */
    fun buildPromptHints(context: Context, maxChars: Int = 620): String {
        load(context)
        val prof = _profile.value
        if (!prof.learningEnabled) return ""
        val top = topRelevantPatterns(context, limit = 6)
        return buildString {
            appendLine("LEARNED_PREFERENCES:")
            appendLine("- Style: ${prof.explanationLength.promptDirective}")
            appendLine("- Breakdown: ${prof.taskBreakdownStyle.promptDirective}")
            appendLine("- Reminders: ${prof.reminderTiming.promptDirective}")
            appendLine("- Check-ins: ${prof.interruptionFrequency.promptDirective}")
            appendLine("- Study help: ${prof.studySuggestionStyle.promptDirective}")
            for (p in top) {
                val line = "- [${p.category.label}] ${p.summary}"
                if (length + line.length + 1 > maxChars) break
                appendLine(line)
            }
        }.trim()
    }

    fun exportJson(context: Context): JSONObject {
        load(context)
        return JSONObject().apply {
            put("patterns", encodePatterns(_patterns.value))
            put("corrections", encodeCorrections(_corrections.value))
            put("profile", encodeProfile(_profile.value))
        }
    }

    fun importJson(context: Context, obj: JSONObject) {
        _patterns.value = obj.optJSONArray("patterns")?.let { decodePatterns(it) }.orEmpty().take(MAX_PATTERNS)
        _corrections.value = obj.optJSONArray("corrections")?.let { decodeCorrections(it) }.orEmpty().take(MAX_CORRECTIONS)
        _profile.value = obj.optJSONObject("profile")?.let { decodeProfile(it) } ?: PersonalisationProfile()
        loaded = true
        persist(context)
    }

    fun hasPersistedData(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.contains(KEY_PATTERNS) || prefs.contains(KEY_CORRECTIONS) || prefs.contains(KEY_PROFILE)
    }

    private fun normalizeKey(category: PatternCategory, summary: String): String =
        "${category.name}:${summary.lowercase(Locale.US).replace(Regex("\\s+"), " ").trim()}"

    private fun persist(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_PATTERNS, encodePatterns(_patterns.value).toString())
            .putString(KEY_CORRECTIONS, encodeCorrections(_corrections.value).toString())
            .putString(KEY_PROFILE, encodeProfile(_profile.value).toString())
            .apply()
    }

    private fun encodeProfile(p: PersonalisationProfile): JSONObject = JSONObject().apply {
        put("learningEnabled", p.learningEnabled)
        put("explanationLength", p.explanationLength.name)
        put("taskBreakdownStyle", p.taskBreakdownStyle.name)
        put("reminderTiming", p.reminderTiming.name)
        put("interruptionFrequency", p.interruptionFrequency.name)
        put("studySuggestionStyle", p.studySuggestionStyle.name)
        put("updatedAtMs", p.updatedAtMs)
    }

    private fun decodeProfile(o: JSONObject): PersonalisationProfile = PersonalisationProfile(
        learningEnabled = o.optBoolean("learningEnabled", true),
        explanationLength = runCatching { ExplanationLength.valueOf(o.optString("explanationLength")) }.getOrDefault(ExplanationLength.BALANCED),
        taskBreakdownStyle = runCatching { TaskBreakdownStyle.valueOf(o.optString("taskBreakdownStyle")) }.getOrDefault(TaskBreakdownStyle.STANDARD),
        reminderTiming = runCatching { ReminderTiming.valueOf(o.optString("reminderTiming")) }.getOrDefault(ReminderTiming.JUST_IN_TIME),
        interruptionFrequency = runCatching { InterruptionFrequency.valueOf(o.optString("interruptionFrequency")) }.getOrDefault(InterruptionFrequency.BALANCED),
        studySuggestionStyle = runCatching { StudySuggestionStyle.valueOf(o.optString("studySuggestionStyle")) }.getOrDefault(StudySuggestionStyle.HINTS_FIRST),
        updatedAtMs = o.optLong("updatedAtMs", 0L)
    )

    private fun parseProfile(raw: String): PersonalisationProfile? =
        runCatching { decodeProfile(JSONObject(raw)) }.getOrNull()

    private fun encodePatterns(list: List<LearnedPattern>): JSONArray = JSONArray().apply {
        list.take(MAX_PATTERNS).forEach { p ->
            put(
                JSONObject().apply {
                    put("id", p.id)
                    put("category", p.category.name)
                    put("summary", p.summary)
                    put("detail", p.detail)
                    put("evidenceCount", p.evidenceCount)
                    put("confidence", p.confidence.toDouble())
                    put("pinned", p.pinned)
                    put("archived", p.archived)
                    put("source", p.source)
                    put("createdAtMs", p.createdAtMs)
                    put("updatedAtMs", p.updatedAtMs)
                }
            )
        }
    }

    private fun decodePatterns(arr: JSONArray): List<LearnedPattern> = buildList {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val cat = runCatching {
                PatternCategory.valueOf(o.optString("category", PatternCategory.PREFERENCE.name))
            }.getOrDefault(PatternCategory.PREFERENCE)
            val summary = o.optString("summary").trim()
            if (summary.isEmpty()) continue
            add(
                LearnedPattern(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                    category = cat,
                    summary = summary,
                    detail = o.optString("detail"),
                    evidenceCount = o.optInt("evidenceCount", 1).coerceAtLeast(1),
                    confidence = o.optDouble("confidence", 0.6).toFloat().coerceIn(0f, 1f),
                    pinned = o.optBoolean("pinned", false),
                    archived = o.optBoolean("archived", false),
                    source = o.optString("source", "observed"),
                    createdAtMs = o.optLong("createdAtMs", 0L),
                    updatedAtMs = o.optLong("updatedAtMs", 0L)
                )
            )
        }
    }

    private fun parsePatterns(raw: String): List<LearnedPattern>? =
        runCatching { decodePatterns(JSONArray(raw)) }.getOrNull()

    private fun encodeCorrections(list: List<CorrectionFeedback>): JSONArray = JSONArray().apply {
        list.take(MAX_CORRECTIONS).forEach { c ->
            put(
                JSONObject().apply {
                    put("id", c.id)
                    put("topic", c.topic)
                    put("originalBehavior", c.originalBehavior)
                    put("preferredBehavior", c.preferredBehavior)
                    put("tsMs", c.tsMs)
                }
            )
        }
    }

    private fun decodeCorrections(arr: JSONArray): List<CorrectionFeedback> = buildList {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val pref = o.optString("preferredBehavior").trim()
            if (pref.isEmpty()) continue
            add(
                CorrectionFeedback(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                    topic = o.optString("topic", "General"),
                    originalBehavior = o.optString("originalBehavior"),
                    preferredBehavior = pref,
                    tsMs = o.optLong("tsMs", 0L)
                )
            )
        }
    }

    private fun parseCorrections(raw: String): List<CorrectionFeedback>? =
        runCatching { decodeCorrections(JSONArray(raw)) }.getOrNull()
}
