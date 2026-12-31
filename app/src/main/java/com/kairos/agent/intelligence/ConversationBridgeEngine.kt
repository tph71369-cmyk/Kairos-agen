package com.kairos.agent.intelligence

import com.kairos.agent.brain.ChatTurnMessage
import com.kairos.agent.brain.ProviderChain
import com.kairos.agent.brain.TextChatOutcome
import com.kairos.agent.core.KairosSettings
import java.util.Locale

enum class DetectedLanguage(val label: String) {
    ENGLISH("English"),
    MALAYALAM("Malayalam"),
    MANGLISH("Malayalam-English (Manglish)"),
    UNKNOWN("Unspecified")
}

enum class BridgeTone(val label: String, val instruction: String) {
    CASUAL("Casual", "Friendly, relaxed, natural everyday phrasing."),
    POLITE("Polite", "Warm, respectful, and considerate phrasing."),
    CONCISE("Concise", "Short, direct, minimal words while staying clear."),
    FORMAL("Formal", "Professional and well-structured phrasing."),
    STUDY("Study Helper", "Clear, accurate academic phrasing suitable for classmates or teachers.")
}

enum class BridgeTargetLanguage(val label: String) {
    ENGLISH("English"),
    MALAYALAM("Malayalam"),
    MANGLISH("Manglish (Malayalam in Latin script)")
}

enum class BridgeIntentCue(val label: String) {
    GREETING("Greeting / Check-in"),
    STUDY_HELP("Study or Explanation Request"),
    SCHEDULING("Scheduling / Reminder"),
    FOLLOW_UP("Follow-up / Status Update"),
    REQUEST("Action / Help Request"),
    APOLOGY("Apology / Delay Notice"),
    GENERAL("General Message")
}

data class QuickPhrase(
    val category: String,
    val english: String,
    val malayalam: String,
    val manglish: String
)

data class BridgeAnalysis(
    val input: String,
    val detectedLanguage: DetectedLanguage,
    val intentCue: BridgeIntentCue,
    val tone: BridgeTone,
    val targetLanguage: BridgeTargetLanguage,
    val draftOutline: String,
    val requiresLiveLlmNote: String? = null
)

data class BridgeTransformResult(
    val ok: Boolean,
    val outputText: String,
    val providerLabel: String,
    val usedLiveLlm: Boolean,
    val errorReason: String? = null
)

/**
 * Universal Conversation Bridge supporting English, Malayalam, and mixed
 * Malayalam-English (Manglish).
 *
 * Offline: provides honest script/intent detection, curated phrasebook cues, and
 * structured tone-aware drafting prompts without fabricating translations.
 * Online (when Local-Only Mode is OFF and a provider is configured): routes live
 * translation/rewriting through the existing [ProviderChain].
 */
object ConversationBridgeEngine {

    private val MANGLISH_MARKERS = setOf(
        "enth", "entha", "enthu", "engane", "evide", "eppo", "eppol", "aano", "aanu",
        "illa", "undo", "und", "vendam", "venda", "paray", "parayu", "cheyy", "cheythu",
        "cheyyam", "nokk", "nokku", "namaskaram", "nanni", "sugham", "sugam", "njan",
        "nee", "nammal", "ningal", "oru", "koodi", "kurachu", "innu", "naale", "innale",
        "samayam", "padikkan", "padikkam", "ariyaamo", "ariyam", "manassilayo", "theernnu",
        "kazhinju", "poy", "varam", "vanno", "sheri", "sari", "mathi", "pinne"
    )

    val QUICK_PHRASES: List<QuickPhrase> = listOf(
        QuickPhrase(
            category = "Greeting",
            english = "Hi, how are you doing?",
            malayalam = "ഹായ്, സുഖമാണോ?",
            manglish = "Hi, sugham aano?"
        ),
        QuickPhrase(
            category = "Study",
            english = "Could you explain this topic simply?",
            malayalam = "ഈ വിഷയം ലളിതമായി ഒന്ന് പറഞ്ഞുതരാമോ?",
            manglish = "Ee vishayam lalithamayi onnu paranju tharamo?"
        ),
        QuickPhrase(
            category = "Schedule",
            english = "Let's revise together tomorrow evening.",
            malayalam = "നാളെ വൈകുന്നേരം നമുക്ക് ഒരുമിച്ച് റിവൈസ് ചെയ്യാം.",
            manglish = "Naale vaikunneram namukku orumichu revise cheyyam."
        ),
        QuickPhrase(
            category = "Delay",
            english = "Sorry for the late reply, I'll check soon.",
            malayalam = "മറുപടി വൈകിയതിൽ ക്ഷമിക്കണം, ഉടൻ നോക്കാം.",
            manglish = "Marupadi vaikiyathil kshamikkanam, udan nokkaam."
        ),
        QuickPhrase(
            category = "Thanks",
            english = "Thanks a lot for your help!",
            malayalam = "സഹായിച്ചതിന് ഒരുപാട് നന്ദി!",
            manglish = "Sahayichathinu orupaad nanni!"
        )
    )

    fun detectLanguage(raw: String): DetectedLanguage {
        val text = raw.trim()
        if (text.isEmpty()) return DetectedLanguage.UNKNOWN
        val hasMalayalamScript = text.any { it in '\u0D00'..'\u0D7F' }
        if (hasMalayalamScript) return DetectedLanguage.MALAYALAM

        val tokens = text.lowercase(Locale.US)
            .split(Regex("[^a-z]+"))
            .filter { it.isNotBlank() }
        if (tokens.isEmpty()) return DetectedLanguage.UNKNOWN

        val manglishHits = tokens.count { tok ->
            tok in MANGLISH_MARKERS || MANGLISH_MARKERS.any { m -> m.length >= 5 && tok.startsWith(m) }
        }
        return if (manglishHits >= 1) DetectedLanguage.MANGLISH else DetectedLanguage.ENGLISH
    }

    fun detectIntentCue(raw: String): BridgeIntentCue {
        val lower = raw.lowercase(Locale.US)
        return when {
            lower.isBlank() -> BridgeIntentCue.GENERAL
            listOf("sorry", "apolog", "late", "delay", "kshamikkanam", "vaiki", "ക്ഷമ").any { it in lower } ->
                BridgeIntentCue.APOLOGY
            listOf("study", "explain", "chapter", "exam", "revision", "quiz", "physics", "maths", "padik", "പഠി", "പറഞ്ഞുതര").any { it in lower } ->
                BridgeIntentCue.STUDY_HELP
            listOf("tomorrow", "today", "meeting", "schedule", "remind", "time", "naale", "innu", "samayam", "നാളെ", "സമയം").any { it in lower } ->
                BridgeIntentCue.SCHEDULING
            listOf("hi", "hello", "hey", "namaskaram", "sugham", "sugam", "ഹായ്", "നമസ്കാരം").any { it in lower } ->
                BridgeIntentCue.GREETING
            listOf("update", "status", "done", "progress", "finished", "kazhinju", "theernnu", "കഴിഞ്ഞു").any { it in lower } ->
                BridgeIntentCue.FOLLOW_UP
            listOf("please", "can you", "could you", "help", "send", "share", "tharamo", "cheyyamo", "സഹായ").any { it in lower } ->
                BridgeIntentCue.REQUEST
            else -> BridgeIntentCue.GENERAL
        }
    }

    /**
     * Offline analysis & structured draft builder. Never fabricates translations.
     */
    fun analyzeOffline(
        input: String,
        targetLanguage: BridgeTargetLanguage,
        tone: BridgeTone
    ): BridgeAnalysis {
        val clean = input.trim()
        val detected = detectLanguage(clean)
        val intent = detectIntentCue(clean)

        val opening = when (tone) {
            BridgeTone.CASUAL -> "Hey — "
            BridgeTone.POLITE -> "Hi, hope you're doing well. "
            BridgeTone.CONCISE -> ""
            BridgeTone.FORMAL -> "Hello, "
            BridgeTone.STUDY -> "Quick study note: "
        }
        val closing = when (tone) {
            BridgeTone.CASUAL -> ""
            BridgeTone.POLITE -> " Thank you!"
            BridgeTone.CONCISE -> ""
            BridgeTone.FORMAL -> " Please let me know when convenient. Regards."
            BridgeTone.STUDY -> " Let me know if you'd like to review this together."
        }
        val body = if (clean.isBlank()) {
            "[Write your message above to frame a ${tone.label.lowercase()} draft]"
        } else {
            clean
        }

        val needsTranslation = when {
            clean.isBlank() -> false
            detected == DetectedLanguage.MALAYALAM && targetLanguage != BridgeTargetLanguage.MALAYALAM -> true
            detected == DetectedLanguage.MANGLISH && targetLanguage != BridgeTargetLanguage.MANGLISH -> true
            detected == DetectedLanguage.ENGLISH && targetLanguage != BridgeTargetLanguage.ENGLISH -> true
            else -> false
        }

        val note = if (needsTranslation) {
            "Offline mode frames tone & intent only. Enable live AI (Local-Only Mode OFF + configured provider) to translate between ${detected.label} and ${targetLanguage.label}."
        } else null

        return BridgeAnalysis(
            input = clean,
            detectedLanguage = detected,
            intentCue = intent,
            tone = tone,
            targetLanguage = targetLanguage,
            draftOutline = "$opening$body$closing".trim(),
            requiresLiveLlmNote = note
        )
    }

    /**
     * Routes live translation / tone transformation through [ProviderChain].
     * Strictly honors `settings.localOnlyMode` and never fabricates outputs.
     */
    suspend fun transformWithLlm(
        input: String,
        targetLanguage: BridgeTargetLanguage,
        tone: BridgeTone,
        settings: KairosSettings,
        providerChain: ProviderChain?
    ): BridgeTransformResult {
        val clean = input.trim()
        if (clean.isEmpty()) {
            return BridgeTransformResult(
                ok = false,
                outputText = "",
                providerLabel = "none",
                usedLiveLlm = false,
                errorReason = "Enter a message to translate or rewrite."
            )
        }
        if (settings.localOnlyMode) {
            return BridgeTransformResult(
                ok = false,
                outputText = "",
                providerLabel = "local_only_guard",
                usedLiveLlm = false,
                errorReason = "Local-Only Mode is ON. Turn it OFF in Settings to use live AI translation/rewriting."
            )
        }
        if (providerChain == null) {
            return BridgeTransformResult(
                ok = false,
                outputText = "",
                providerLabel = "unavailable",
                usedLiveLlm = false,
                errorReason = "No AI provider chain is currently attached."
            )
        }

        val systemPrompt = buildString {
            appendLine("You are a concise multilingual communication bridge for English, Malayalam, and Malayalam-English (Manglish).")
            appendLine("Task: Translate and rewrite the user's message into ${targetLanguage.label}.")
            appendLine("Tone: ${tone.label} — ${tone.instruction}")
            appendLine("Preserve exact meaning, names, numbers, and dates. Return ONLY the rewritten message text.")
        }.trim()

        val messages = listOf(
            ChatTurnMessage("system", systemPrompt),
            ChatTurnMessage("user", clean)
        )
        return when (val out = providerChain.chatCompletion(messages, jsonMode = false, settings = settings)) {
            is TextChatOutcome.Reply -> BridgeTransformResult(
                ok = true,
                outputText = out.content.trim(),
                providerLabel = "${out.providerName}/${out.modelUsed}".trimEnd('/'),
                usedLiveLlm = true
            )
            is TextChatOutcome.RateLimited -> BridgeTransformResult(
                ok = false,
                outputText = "",
                providerLabel = "rate_limited",
                usedLiveLlm = false,
                errorReason = "AI provider is rate limited. Try again in ${out.retryAfterSec}s."
            )
            is TextChatOutcome.Unavailable -> BridgeTransformResult(
                ok = false,
                outputText = "",
                providerLabel = "unavailable",
                usedLiveLlm = false,
                errorReason = out.reason
            )
            is TextChatOutcome.Failed -> BridgeTransformResult(
                ok = false,
                outputText = "",
                providerLabel = "error",
                usedLiveLlm = false,
                errorReason = out.reason
            )
        }
    }
}
