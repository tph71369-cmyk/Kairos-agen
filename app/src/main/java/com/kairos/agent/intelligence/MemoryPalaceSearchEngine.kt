package com.kairos.agent.intelligence

import android.content.Context
import com.kairos.agent.memory.KairosWikiStore
import com.kairos.agent.memory.MemoryRepository
import com.kairos.agent.tasks.TaskRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

enum class PalaceSource(val label: String) {
    MEMORY_FACT("Memory"),
    EPISODE("Episode"),
    WIKI("Wiki"),
    TASK("Task"),
    DECISION("Decision"),
    LEARNING("Learning")
}

data class PalaceSearchResult(
    val id: String,
    val source: PalaceSource,
    val title: String,
    val snippet: String,
    val score: Int,
    val metaTag: String = "",
    val tsMs: Long = 0L
)

data class PalaceCounts(
    val facts: Int = 0,
    val episodes: Int = 0,
    val wikiPages: Int = 0,
    val tasks: Int = 0,
    val decisions: Int = 0,
    val patterns: Int = 0
) {
    val total: Int get() = facts + episodes + wikiPages + tasks + decisions + patterns
}

/**
 * Unified read-only search layer spanning Kairos' existing Room memory, local markdown
 * wiki, SQLite tasks, Decision Journal, and Learning Engine — without copying or
 * migrating any underlying store.
 */
object MemoryPalaceSearchEngine {

    fun scoreMatch(
        query: String,
        title: String,
        body: String,
        extra: String = "",
        pinned: Boolean = false
    ): Int {
        val clean = query.trim().lowercase(Locale.US)
        if (clean.isEmpty()) return if (pinned) 20 else 10

        val tokens = clean.split(Regex("\\s+")).filter { it.length >= 2 }
        if (tokens.isEmpty()) return if (pinned) 20 else 10

        val t = title.lowercase(Locale.US)
        val b = body.lowercase(Locale.US)
        val e = extra.lowercase(Locale.US)

        var score = 0
        if (t.contains(clean)) score += 30
        if (b.contains(clean)) score += 16
        if (e.contains(clean)) score += 10

        var matchedTokens = 0
        tokens.forEach { tok ->
            var hit = false
            if (t.contains(tok)) {
                score += 14
                hit = true
            }
            if (b.contains(tok)) {
                score += 7
                hit = true
            }
            if (e.contains(tok)) {
                score += 4
                hit = true
            }
            if (hit) matchedTokens++
        }

        if (matchedTokens == 0) return 0
        if (matchedTokens == tokens.size && tokens.size > 1) score += 12
        if (pinned) score += 8
        return score
    }

    suspend fun getCounts(
        context: Context,
        memoryRepository: MemoryRepository?
    ): PalaceCounts = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        LearningEngineStore.load(appCtx)
        DecisionJournalStore.load(appCtx)
        val facts = runCatching { memoryRepository?.getAllFactsSnapshot()?.size ?: 0 }.getOrDefault(0)
        val episodes = runCatching { memoryRepository?.episodes?.first()?.size ?: 0 }.getOrDefault(0)
        val wikiPages = countWikiFiles(appCtx)
        val tasks = runCatching { TaskRepository.getInstance(appCtx).tasks.value.size }.getOrDefault(0)
        val decisions = DecisionJournalStore.entries.value.size
        val patterns = LearningEngineStore.patterns.value.count { !it.archived }
        PalaceCounts(
            facts = facts,
            episodes = episodes,
            wikiPages = wikiPages,
            tasks = tasks,
            decisions = decisions,
            patterns = patterns
        )
    }

    suspend fun search(
        context: Context,
        memoryRepository: MemoryRepository?,
        query: String,
        sources: Set<PalaceSource> = PalaceSource.entries.toSet(),
        limit: Int = 40
    ): List<PalaceSearchResult> = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val results = mutableListOf<PalaceSearchResult>()
        val isBrowse = query.trim().isEmpty()

        if (PalaceSource.MEMORY_FACT in sources && memoryRepository != null) {
            runCatching {
                memoryRepository.getAllFactsSnapshot().forEach { fact ->
                    val s = scoreMatch(
                        query = query,
                        title = fact.key,
                        body = fact.value,
                        extra = fact.category,
                        pinned = fact.pinned
                    )
                    if (s > 0) {
                        results += PalaceSearchResult(
                            id = "fact:${fact.id}",
                            source = PalaceSource.MEMORY_FACT,
                            title = fact.key,
                            snippet = fact.value.take(180),
                            score = s,
                            metaTag = if (fact.pinned) "PINNED · ${fact.category}" else fact.category,
                            tsMs = fact.lastUsedAt
                        )
                    }
                }
            }
        }

        if (PalaceSource.EPISODE in sources && memoryRepository != null) {
            runCatching {
                memoryRepository.episodes.first().take(50).forEach { ep ->
                    val s = scoreMatch(
                        query = query,
                        title = ep.userRequest,
                        body = ep.summary,
                        extra = "${ep.toolsUsed} ${ep.outcome}"
                    )
                    if (s > 0) {
                        results += PalaceSearchResult(
                            id = "ep:${ep.id}",
                            source = PalaceSource.EPISODE,
                            title = ep.userRequest.take(100),
                            snippet = ep.summary.ifBlank { ep.toolsUsed }.take(180),
                            score = s,
                            metaTag = ep.outcome.uppercase(Locale.US),
                            tsMs = ep.time
                        )
                    }
                }
            }
        }

        if (PalaceSource.WIKI in sources) {
            runCatching {
                loadWikiResults(appCtx, query).forEach { results += it }
            }
        }

        if (PalaceSource.TASK in sources) {
            runCatching {
                TaskRepository.getInstance(appCtx).tasks.value.forEach { task ->
                    val s = scoreMatch(
                        query = query,
                        title = task.title,
                        body = task.notes,
                        extra = task.priority.label,
                        pinned = !task.isCompleted
                    )
                    if (s > 0) {
                        results += PalaceSearchResult(
                            id = "task:${task.id}",
                            source = PalaceSource.TASK,
                            title = task.title,
                            snippet = task.notes.ifBlank { "${task.estimatedMinutes}m · ${task.priority.label}" }.take(180),
                            score = s,
                            metaTag = if (task.isCompleted) "DONE" else task.priority.label.uppercase(Locale.US),
                            tsMs = task.createdAtMs
                        )
                    }
                }
            }
        }

        if (PalaceSource.DECISION in sources) {
            DecisionJournalStore.load(appCtx)
            DecisionJournalStore.entries.value.forEach { dec ->
                val body = listOf(dec.chosenOption, dec.expectedOutcome, dec.actualOutcome, dec.contextNote)
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
                val s = scoreMatch(
                    query = query,
                    title = dec.title,
                    body = body,
                    extra = dec.tags.joinToString(" "),
                    pinned = dec.status == DecisionStatus.OPEN
                )
                if (s > 0) {
                    results += PalaceSearchResult(
                        id = "dec:${dec.id}",
                        source = PalaceSource.DECISION,
                        title = dec.title,
                        snippet = body.ifBlank { "Confidence ${dec.confidencePercent}%" }.take(180),
                        score = s,
                        metaTag = "${dec.status.label.uppercase(Locale.US)} · ${dec.confidencePercent}%",
                        tsMs = dec.updatedAtMs
                    )
                }
            }
        }

        if (PalaceSource.LEARNING in sources) {
            LearningEngineStore.load(appCtx)
            LearningEngineStore.patterns.value
                .filter { !it.archived }
                .forEach { pat ->
                    val s = scoreMatch(
                        query = query,
                        title = pat.summary,
                        body = pat.detail,
                        extra = pat.category.label,
                        pinned = pat.pinned
                    )
                    if (s > 0) {
                        val pct = (pat.confidence * 100f).toInt()
                        results += PalaceSearchResult(
                            id = "learn:${pat.id}",
                            source = PalaceSource.LEARNING,
                            title = pat.summary,
                            snippet = pat.detail.ifBlank { "${pat.evidenceCount} observation(s)" }.take(180),
                            score = s,
                            metaTag = "${pat.category.label.uppercase(Locale.US)} · $pct%",
                            tsMs = pat.updatedAtMs
                        )
                    }
                }
        }

        val comparator = if (isBrowse) {
            compareByDescending<PalaceSearchResult> { it.score }
                .thenByDescending { it.tsMs }
        } else {
            compareByDescending<PalaceSearchResult> { it.score }
                .thenByDescending { it.tsMs }
        }

        results.sortedWith(comparator).take(limit)
    }

    private fun countWikiFiles(context: Context): Int {
        val dir = File(context.filesDir, "${KairosWikiStore.ROOT_DIR_NAME}/${KairosWikiStore.WIKI_DIR_NAME}")
        if (!dir.exists() || !dir.isDirectory) return 0
        return dir.listFiles()?.count { it.isFile && it.extension.equals("md", ignoreCase = true) } ?: 0
    }

    private fun loadWikiResults(context: Context, query: String): List<PalaceSearchResult> {
        val store = KairosWikiStore.getInstance(context)
        val out = mutableListOf<PalaceSearchResult>()
        val files = store.wikiDir.listFiles()
            ?.filter { it.isFile && it.extension.equals("md", ignoreCase = true) }
            .orEmpty()
        files.forEach { file ->
            val slug = file.nameWithoutExtension
            val content = runCatching { file.readText().trim() }.getOrDefault("")
            val firstLine = content.lineSequence().firstOrNull { it.isNotBlank() }
                ?.removePrefix("#")?.trim().orEmpty()
            val title = firstLine.ifBlank { slug.replace('_', ' ') }
            val s = scoreMatch(query = query, title = title, body = content, extra = slug)
            if (s > 0) {
                out += PalaceSearchResult(
                    id = "wiki:$slug",
                    source = PalaceSource.WIKI,
                    title = title.take(100),
                    snippet = content.replace(Regex("\\s+"), " ").take(180),
                    score = s,
                    metaTag = "${slug}.md",
                    tsMs = file.lastModified()
                )
            }
        }
        return out
    }
}
