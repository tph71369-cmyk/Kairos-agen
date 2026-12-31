package com.kairos.agent.memory

import android.content.Context
import java.io.File
import java.util.Locale

data class WikiSnippet(
    val slug: String,
    val title: String,
    val excerpt: String,
    val score: Int
)

/**
 * Three-layer markdown context store under `filesDir/kairos_wiki/`:
 * - `AGENTS.md`: compact rules schema injected into every planner system prompt.
 * - `raw/`: immutable user-dropped notes, transcripts, or syllabus snippets.
 * - `wiki/`: concise curated markdown concept pages indexed lexically in SQLite (`wiki_index`).
 */
class KairosWikiStore(
    private val context: Context,
    private val agentDb: AgentDb = AgentDb.getInstance(context)
) {
    val rootDir: File = File(context.filesDir, ROOT_DIR_NAME)
    val agentsFile: File = File(rootDir, AGENTS_FILE_NAME)
    val rawDir: File = File(rootDir, RAW_DIR_NAME)
    val wikiDir: File = File(rootDir, WIKI_DIR_NAME)

    init {
        ensureLayout()
    }

    fun ensureLayout() {
        rawDir.mkdirs()
        wikiDir.mkdirs()
        if (!agentsFile.exists() || agentsFile.length() == 0L) {
            agentsFile.writeText(DEFAULT_AGENTS_MD)
        }
    }

    fun readAgentsSchema(maxChars: Int = 900): String {
        ensureLayout()
        return runCatching { agentsFile.readText().trim().take(maxChars) }.getOrDefault(DEFAULT_AGENTS_MD)
    }

    fun updateAgentsSchema(markdown: String) {
        ensureLayout()
        agentsFile.writeText(markdown.trim())
    }

    /**
     * Saves an immutable file under `raw/`. Refuses to overwrite if the slug already exists.
     * Returns true if newly created, false if already existed.
     */
    fun saveRawNote(slug: String, content: String): Boolean {
        ensureLayout()
        val file = File(rawDir, "${sanitizeSlug(slug)}.md")
        if (file.exists()) return false
        file.writeText(content.trim())
        return true
    }

    fun readRawNote(slug: String): String? {
        val file = File(rawDir, "${sanitizeSlug(slug)}.md")
        return if (file.exists()) file.readText() else null
    }

    /** Writes/updates a concise curated markdown concept page under `wiki/` and updates `wiki_index`. */
    fun saveWikiPage(slug: String, title: String, keywords: String, markdown: String): File {
        ensureLayout()
        val cleanSlug = sanitizeSlug(slug)
        val file = File(wikiDir, "$cleanSlug.md")
        file.writeText(markdown.trim())
        agentDb.upsertWikiIndex(
            slug = cleanSlug,
            title = title.ifBlank { cleanSlug },
            keywords = keywords.ifBlank { title }
        )
        return file
    }

    /** Strictly lexical SQLite-indexed retrieval; reads only top-K matching markdown files. */
    fun retrieveTopSnippets(query: String, limit: Int = 2, maxCharsPerSnippet: Int = 480): List<WikiSnippet> {
        ensureLayout()
        val entries = agentDb.searchWikiIndex(query, limit = limit)
        if (entries.isEmpty()) return emptyList()
        return entries.mapNotNull { entry ->
            val file = File(wikiDir, "${sanitizeSlug(entry.slug)}.md")
            if (!file.exists()) return@mapNotNull null
            val excerpt = runCatching {
                file.readText().trim().replace(Regex("\\n{3,}"), "\n\n").take(maxCharsPerSnippet)
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            WikiSnippet(
                slug = entry.slug,
                title = entry.title,
                excerpt = excerpt,
                score = entry.score
            )
        }
    }

    fun formatRagBlock(snippets: List<WikiSnippet>): String {
        if (snippets.isEmpty()) return ""
        return buildString {
            appendLine("WIKI_RAG (top ${snippets.size} local markdown matches):")
            snippets.forEach { s ->
                appendLine("## ${s.title} (${s.slug}.md)")
                appendLine(s.excerpt)
            }
        }.trim()
    }

    companion object {
        const val ROOT_DIR_NAME = "kairos_wiki"
        const val AGENTS_FILE_NAME = "AGENTS.md"
        const val RAW_DIR_NAME = "raw"
        const val WIKI_DIR_NAME = "wiki"

        val DEFAULT_AGENTS_MD = """
            # AGENTS.md — Kairos Local Policy Schema
            - Study focus: protect JEE study windows; prefer concise formulas/hints over chatter.
            - Mom-Comms allowlist (NEVER block/strike): com.kairos.mggzbg, blocker_package, com.whatsapp, dialer/telecom.
            - Active tools: frame.serpapi_search (google_maps for serapi/google map/nearby), frame.web_search, TelegramTo1DmSkill, protocol.focus, protocol.lockdown, protocol.stand_down, spotify.play, whatsapp.direct.
            - Retrieval: lexical wiki_index only (top-2 markdown snippets); flat RAM budget (4GB+4GB).
            - Error handling: single-shot Reflexion retry only when last matching run ended with status=err.
        """.trimIndent()

        fun sanitizeSlug(raw: String): String = raw
            .trim()
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9_-]+"), "_")
            .trim('_', '-')
            .take(64)
            .ifBlank { "note" }

        @Volatile
        private var instance: KairosWikiStore? = null

        fun getInstance(context: Context): KairosWikiStore =
            instance ?: synchronized(this) {
                instance ?: KairosWikiStore(context.applicationContext).also { instance = it }
            }
    }
}
