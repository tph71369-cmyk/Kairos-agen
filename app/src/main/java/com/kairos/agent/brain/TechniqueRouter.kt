package com.kairos.agent.brain

import com.kairos.agent.memory.AgentDb
import com.kairos.agent.memory.AgentRunRecord
import com.kairos.agent.memory.KairosWikiStore
import com.kairos.agent.memory.WikiSnippet
import com.kairos.agent.skills.SerpApiClient
import com.kairos.agent.teach.TelegramTo1DmSkill
import java.util.Locale

enum class Technique(val label: String) {
    RAG("RAG"),
    REACT("ReAct"),
    REFLEXION("Reflexion")
}

data class RouteCandidate(
    val tool: String,
    val technique: String,
    val reason: String,
    val score: Int
)

data class TechniqueDecision(
    val technique: Technique,
    val selectedTool: String,
    val ragSnippets: List<WikiSnippet> = emptyList(),
    val reflexionNote: String = "",
    val reason: String = ""
)

/**
 * Lightweight zero-ML router selecting between:
 * - Reflexion: single-shot retry only when the most recent run for the same query returned `err`.
 * - RAG: factual/formula/note lookup matching local SQLite `wiki_index` (top-2 markdown snippets).
 * - ReAct: multi-step device/tool actions and general tool turns.
 *
 * Also powers side-effect-free `dryRunRoute(query)` ranking top-3 candidate routes.
 */
object TechniqueRouter {

    private val FACTUAL_LOOKUP_REGEX = Regex(
        """\b(?:formula|equation|theorem|law|definition|notes?|syllabus|jee|physics|chemistry|maths|calculus|error\s+log|playbook|explain|what\s+is|who\s+is|derive)\b""",
        RegexOption.IGNORE_CASE
    )
    private val WEB_WEATHER_REGEX = Regex(
        """\b(?:weather|temperature|rain|forecast|news|price|score|today|latest|search|google|wiki|lookup)\b""",
        RegexOption.IGNORE_CASE
    )
    private val PROTOCOL_REGEX = Regex(
        """\bprotocol\s+(focus|lockdown|stand\s*down|study|normal)\b""",
        RegexOption.IGNORE_CASE
    )
    private val SPOTIFY_REGEX = Regex(
        """\b(?:spotify|play\s+music|focus\s+playlist|study\s+playlist)\b""",
        RegexOption.IGNORE_CASE
    )
    private val WHATSAPP_REGEX = Regex(
        """\b(?:whatsapp|wa\b|text\s+mom|message\s+mom)\b""",
        RegexOption.IGNORE_CASE
    )
    private val EMAIL_REGEX = Regex(
        """\b(?:email|gmail|mail\s+to|draft\s+email)\b""",
        RegexOption.IGNORE_CASE
    )

    fun select(
        query: String,
        wikiStore: KairosWikiStore? = null,
        agentDb: AgentDb? = null,
        isExplicitToolAction: Boolean = false
    ): TechniqueDecision {
        val clean = query.trim()
        val lastErr = runCatching { agentDb?.getLastErrorForQuery(clean) }.getOrNull()
        val ranked = dryRunRoute(clean, wikiStore, agentDb)
        val topTool = ranked.firstOrNull()?.tool ?: "brain.chat"

        if (lastErr != null) {
            val detail = lastErr.detail.ifBlank { lastErr.selectedTool }.take(200)
            return TechniqueDecision(
                technique = Technique.REFLEXION,
                selectedTool = topTool,
                reflexionNote = "REFLEXION (previous run failed on ${lastErr.selectedTool}): $detail. Avoid repeating that failure.",
                reason = "prior run status=err (${lastErr.selectedTool})"
            )
        }

        val wikiSnippets = if (!isExplicitToolAction && !isMultiStepDeviceAction(clean)) {
            runCatching { wikiStore?.retrieveTopSnippets(clean, limit = 2).orEmpty() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        if (wikiSnippets.isNotEmpty() && !isMultiStepDeviceAction(clean)) {
            return TechniqueDecision(
                technique = Technique.RAG,
                selectedTool = if (topTool == "brain.chat") "wiki.rag" else topTool,
                ragSnippets = wikiSnippets,
                reason = "matched ${wikiSnippets.size} wiki_index page(s)"
            )
        }

        return TechniqueDecision(
            technique = Technique.REACT,
            selectedTool = topTool,
            reason = ranked.firstOrNull()?.reason ?: "tool/action execution"
        )
    }

    /**
     * Pure read-only route inspector. Never executes Accessibility actions, HTTP calls, or protocols.
     * Always returns up to 3 scored candidates sorted highest score first.
     */
    fun dryRunRoute(
        query: String,
        wikiStore: KairosWikiStore? = null,
        agentDb: AgentDb? = null
    ): List<RouteCandidate> {
        val trimmed = query.trim()
        val low = trimmed.lowercase(Locale.US)
        if (trimmed.isBlank()) {
            return listOf(RouteCandidate("brain.chat", Technique.REACT.label, "empty query", 10))
        }

        val lastErr: AgentRunRecord? = runCatching { agentDb?.getLastErrorForQuery(trimmed) }.getOrNull()
        val errTech = Technique.REFLEXION.label
        val wikiHits = runCatching { wikiStore?.retrieveTopSnippets(trimmed, limit = 2).orEmpty() }.getOrDefault(emptyList())

        val candidates = mutableListOf<RouteCandidate>()

        val serpIntent = SerpApiClient.resolveSearchIntent(trimmed)
        if (serpIntent != null) {
            val tag = "serpapi:${serpIntent.engine}"
            val tech = if (lastErr != null) errTech else Technique.REACT.label
            val reason = when {
                lastErr != null -> "prior error (${lastErr.detail.take(40)}); retry via $tag"
                serpIntent.engine == "google_maps" -> "matched serapi/google map/nearby intent"
                else -> "matched explicit SerpApi engine ${serpIntent.engine}"
            }
            candidates.add(RouteCandidate(tag, tech, reason, 96))
        }

        val tgSlots = TelegramTo1DmSkill.parseCommand(trimmed)
        if (tgSlots != null) {
            val tech = if (lastErr != null) errTech else Technique.REACT.label
            candidates.add(
                RouteCandidate(
                    tool = "TelegramTo1DmSkill",
                    technique = tech,
                    reason = if (lastErr != null) "retry after ${lastErr.detail.take(40)}" else "matched Telegram->1DM download command",
                    score = 95
                )
            )
        } else if ("telegram" in low || "1dm" in low) {
            candidates.add(
                RouteCandidate(
                    tool = "TelegramTo1DmSkill",
                    technique = if (lastErr != null) errTech else Technique.REACT.label,
                    reason = "mentions Telegram/1DM workflow",
                    score = 62
                )
            )
        }

        val protoMatch = PROTOCOL_REGEX.find(low)
        if (protoMatch != null) {
            val name = protoMatch.groupValues[1].replace(Regex("\\s+"), "_")
            candidates.add(
                RouteCandidate(
                    tool = "protocol.$name",
                    technique = if (lastErr != null) errTech else Technique.REACT.label,
                    reason = "named protocol command ($name)",
                    score = 94
                )
            )
        }

        if (SPOTIFY_REGEX.containsMatchIn(low)) {
            candidates.add(
                RouteCandidate(
                    tool = "spotify.play",
                    technique = if (lastErr != null) errTech else Technique.REACT.label,
                    reason = "media/playlist playback intent",
                    score = 88
                )
            )
        }

        if (WHATSAPP_REGEX.containsMatchIn(low)) {
            candidates.add(
                RouteCandidate(
                    tool = "whatsapp.direct",
                    technique = if (lastErr != null) errTech else Technique.REACT.label,
                    reason = "direct WhatsApp messaging intent",
                    score = 86
                )
            )
        }

        if (EMAIL_REGEX.containsMatchIn(low)) {
            candidates.add(
                RouteCandidate(
                    tool = "email.compose",
                    technique = if (lastErr != null) errTech else Technique.REACT.label,
                    reason = "email compose/read intent",
                    score = 82
                )
            )
        }

        if (wikiHits.isNotEmpty()) {
            val baseScore = if (FACTUAL_LOOKUP_REGEX.containsMatchIn(low)) 92 else 84
            val tech = if (lastErr != null) errTech else Technique.RAG.label
            candidates.add(
                RouteCandidate(
                    tool = "wiki.rag",
                    technique = tech,
                    reason = "lexical wiki_index match: ${wikiHits.joinToString(",") { it.slug }}",
                    score = baseScore
                )
            )
        } else if (FACTUAL_LOOKUP_REGEX.containsMatchIn(low)) {
            candidates.add(
                RouteCandidate(
                    tool = "wiki.rag",
                    technique = Technique.RAG.label,
                    reason = "formula/note lookup (no wiki_index hit yet)",
                    score = 52
                )
            )
        }

        if (WEB_WEATHER_REGEX.containsMatchIn(low)) {
            candidates.add(
                RouteCandidate(
                    tool = "frame.web_search",
                    technique = if (lastErr != null) errTech else Technique.REACT.label,
                    reason = "live web/weather query keywords",
                    score = if (serpIntent != null) 58 else 78
                )
            )
        } else {
            candidates.add(
                RouteCandidate(
                    tool = "frame.web_search",
                    technique = Technique.REACT.label,
                    reason = "fallback web search option",
                    score = 25
                )
            )
        }

        candidates.add(
            RouteCandidate(
                tool = "brain.chat",
                technique = when {
                    lastErr != null -> errTech
                    wikiHits.isNotEmpty() -> Technique.RAG.label
                    else -> Technique.REACT.label
                },
                reason = "general LLM reply fallback",
                score = 30
            )
        )

        return candidates
            .distinctBy { it.tool }
            .sortedByDescending { it.score }
            .take(3)
    }

    fun formatDryRunSummary(query: String, candidates: List<RouteCandidate>): String = buildString {
        appendLine("DRY RUN · \"${query.trim().take(60)}\" (no actions executed)")
        candidates.forEachIndexed { idx, c ->
            appendLine("${idx + 1}. ${c.tool} [${c.technique}] score=${c.score} — ${c.reason}")
        }
    }.trim()

    fun stripDryPrefix(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.equals("--dry", ignoreCase = true)) return ""
        return if (trimmed.startsWith("--dry ", ignoreCase = true)) {
            trimmed.drop(6).trim()
        } else null
    }

    private fun isMultiStepDeviceAction(raw: String): Boolean {
        val low = raw.lowercase(Locale.US)
        return SerpApiClient.resolveSearchIntent(raw) != null ||
            TelegramTo1DmSkill.parseCommand(raw) != null ||
            PROTOCOL_REGEX.containsMatchIn(low) ||
            SPOTIFY_REGEX.containsMatchIn(low) ||
            WHATSAPP_REGEX.containsMatchIn(low) ||
            EMAIL_REGEX.containsMatchIn(low)
    }
}
