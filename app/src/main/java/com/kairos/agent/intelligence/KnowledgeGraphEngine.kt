package com.kairos.agent.intelligence

import android.content.Context
import com.kairos.agent.files.VisualQaEngine
import com.kairos.agent.memory.KairosWikiStore
import com.kairos.agent.memory.MemoryRepository
import com.kairos.agent.research.ResearchBriefEngine
import com.kairos.agent.tasks.FlashcardRepository
import com.kairos.agent.tasks.TaskRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.min

enum class GraphNodeKind(val label: String, val shortTag: String) {
    MEMORY_FACT("Memory", "MEM"),
    WIKI("Wiki", "WIKI"),
    RESEARCH("Research", "RES"),
    VISUAL("Visual", "VIS"),
    TASK("Task", "TASK"),
    DECISION("Decision", "DEC"),
    LEARNING("Learning", "LRN"),
    FLASHCARD_DECK("Deck", "DECK")
}

data class GraphNode(
    val id: String,
    val kind: GraphNodeKind,
    val title: String,
    val snippet: String,
    val terms: Set<String>,
    val tsMs: Long = 0L,
    val degree: Int = 0
)

data class GraphEdge(
    val fromId: String,
    val toId: String,
    val weight: Int,
    val sharedTerms: List<String>,
    val explicitRef: Boolean = false
) {
    val label: String
        get() = when {
            explicitRef -> "references"
            sharedTerms.isNotEmpty() -> sharedTerms.take(2).joinToString(" · ")
            else -> "related"
        }
}

data class TopicCluster(
    val topic: String,
    val nodeIds: List<String>,
    val kinds: Set<GraphNodeKind>
)

data class KnowledgeGraphSnapshot(
    val nodes: List<GraphNode>,
    val edges: List<GraphEdge>,
    val clusters: List<TopicCluster>,
    val isolatedNodeIds: List<String>,
    val topBridgeNodeIds: List<String>,
    val builtAtMs: Long = System.currentTimeMillis()
) {
    fun neighborsOf(nodeId: String): List<Pair<GraphNode, GraphEdge>> {
        val byId = nodes.associateBy { it.id }
        return edges.mapNotNull { edge ->
            when {
                edge.fromId == nodeId -> byId[edge.toId]?.let { it to edge }
                edge.toId == nodeId -> byId[edge.fromId]?.let { it to edge }
                else -> null
            }
        }.sortedByDescending { it.second.weight }
    }
}

/**
 * Offline, read-only cross-store Knowledge Graph connecting Kairos' existing local stores:
 * Memory Facts, Markdown Wiki, Research Briefs, Visual Notes, Tasks, Decisions, Learned Patterns,
 * and Flashcard Decks — without copying or migrating any underlying data.
 */
object KnowledgeGraphEngine {
    private const val MAX_NODES = 60
    private const val MAX_EDGES = 120

    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "that", "this", "from", "are", "was", "were",
        "have", "has", "had", "not", "but", "what", "when", "where", "which", "who",
        "how", "why", "can", "will", "into", "about", "more", "than", "then", "also",
        "used", "using", "between", "their", "there", "these", "those", "such", "some",
        "none", "note", "notes", "item", "items", "task", "tasks", "general", "summary",
        "save", "saved", "open", "show", "make", "need", "needs", "keep", "today", "plan",
        "source", "sources", "research", "engine", "brief", "visual", "provider", "question"
    )

    fun extractConcepts(text: String): Set<String> = text
        .lowercase(Locale.US)
        .split(Regex("[^a-z0-9]+"))
        .map { normalizeTerm(it) }
        .filter { it.length >= 4 && it !in STOP_WORDS && !it.all { ch -> ch.isDigit() } }
        .toSet()

    private fun normalizeTerm(token: String): String = when {
        token.length > 6 && token.endsWith("ing") -> token.dropLast(3)
        token.length > 6 && token.endsWith("tions") -> token.dropLast(5) + "tion"
        token.length > 5 && token.endsWith("ies") -> token.dropLast(3) + "y"
        token.length > 4 && token.endsWith("s") && !token.endsWith("ss") -> token.dropLast(1)
        else -> token
    }

    /**
     * Pure deterministic graph builder so unit tests can verify linking, clustering,
     * bridge ranking, and isolated-node detection directly without Android storage.
     */
    fun buildGraphFromNodes(
        rawNodes: List<GraphNode>,
        maxNodes: Int = MAX_NODES,
        maxEdges: Int = MAX_EDGES,
        nowMs: Long = System.currentTimeMillis()
    ): KnowledgeGraphSnapshot {
        val bounded = rawNodes
            .distinctBy { it.id }
            .sortedByDescending { it.tsMs }
            .take(maxNodes)

        if (bounded.isEmpty()) {
            return KnowledgeGraphSnapshot(
                nodes = emptyList(),
                edges = emptyList(),
                clusters = emptyList(),
                isolatedNodeIds = emptyList(),
                topBridgeNodeIds = emptyList(),
                builtAtMs = nowMs
            )
        }

        // Document frequency down-weights overly ubiquitous terms that connect everything.
        val docFreq = mutableMapOf<String, Int>()
        bounded.forEach { n ->
            n.terms.forEach { t -> docFreq[t] = (docFreq[t] ?: 0) + 1 }
        }
        val maxUsefulDf = (bounded.size * 0.7).toInt().coerceAtLeast(3)

        val candidateEdges = mutableListOf<GraphEdge>()
        for (i in bounded.indices) {
            val a = bounded[i]
            val aLower = "${a.title} ${a.snippet}".lowercase(Locale.US)
            for (j in i + 1 until bounded.size) {
                val b = bounded[j]
                val bLower = "${b.title} ${b.snippet}".lowercase(Locale.US)
                val shared = a.terms.intersect(b.terms)
                    .filter { (docFreq[it] ?: 0) <= maxUsefulDf }
                    .sorted()
                val explicitRef = isExplicitReference(a, bLower) || isExplicitReference(b, aLower)
                val weight = shared.size * 2 + if (explicitRef) 4 else 0
                if (explicitRef || shared.isNotEmpty()) {
                    // Require at least 2 shared terms for large graphs, or 1 meaningful term for compact graphs.
                    val passThreshold = explicitRef || shared.size >= 2 || (bounded.size <= 18 && shared.isNotEmpty())
                    if (passThreshold) {
                        candidateEdges += GraphEdge(
                            fromId = a.id,
                            toId = b.id,
                            weight = weight,
                            sharedTerms = shared.take(5),
                            explicitRef = explicitRef
                        )
                    }
                }
            }
        }

        val edges = candidateEdges
            .sortedWith(compareByDescending<GraphEdge> { it.weight }.thenByDescending { it.explicitRef })
            .take(maxEdges)

        val degrees = mutableMapOf<String, Int>()
        edges.forEach { e ->
            degrees[e.fromId] = (degrees[e.fromId] ?: 0) + 1
            degrees[e.toId] = (degrees[e.toId] ?: 0) + 1
        }
        val nodes = bounded.map { n -> n.copy(degree = degrees[n.id] ?: 0) }
        val isolated = nodes.filter { it.degree == 0 }.map { it.id }
        val bridges = nodes
            .filter { it.degree > 0 }
            .sortedWith(compareByDescending<GraphNode> { it.degree }.thenByDescending { it.tsMs })
            .take(5)
            .map { it.id }

        // Build topic clusters from shared terms appearing across >=2 nodes.
        val termToNodes = mutableMapOf<String, MutableList<GraphNode>>()
        nodes.forEach { node ->
            node.terms.forEach { term ->
                if ((docFreq[term] ?: 0) in 2..maxUsefulDf) {
                    termToNodes.getOrPut(term) { mutableListOf() }.add(node)
                }
            }
        }
        val clusters = termToNodes.entries
            .map { (term, members) ->
                TopicCluster(
                    topic = term,
                    nodeIds = members.map { it.id }.distinct(),
                    kinds = members.map { it.kind }.toSet()
                )
            }
            .sortedWith(
                compareByDescending<TopicCluster> { it.kinds.size }
                    .thenByDescending { it.nodeIds.size }
                    .thenBy { it.topic }
            )
            .take(6)

        return KnowledgeGraphSnapshot(
            nodes = nodes,
            edges = edges,
            clusters = clusters,
            isolatedNodeIds = isolated,
            topBridgeNodeIds = bridges,
            builtAtMs = nowMs
        )
    }

    private fun isExplicitReference(target: GraphNode, sourceTextLower: String): Boolean {
        val cleanTitle = target.title.lowercase(Locale.US).trim()
        if (cleanTitle.length >= 6 && sourceTextLower.contains(cleanTitle)) return true
        val slug = target.id.substringAfter(":", "")
        if (target.kind == GraphNodeKind.WIKI && slug.length >= 6 && sourceTextLower.contains("[[$slug]]")) {
            return true
        }
        return false
    }

    suspend fun buildFromStores(
        context: Context,
        memoryRepository: MemoryRepository?
    ): KnowledgeGraphSnapshot = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val rawNodes = mutableListOf<GraphNode>()

        // 1. Memory Facts
        if (memoryRepository != null) {
            runCatching {
                memoryRepository.getAllFactsSnapshot().take(20).forEach { fact ->
                    rawNodes += GraphNode(
                        id = "fact:${fact.id}",
                        kind = GraphNodeKind.MEMORY_FACT,
                        title = fact.key.take(60),
                        snippet = fact.value.take(140),
                        terms = extractConcepts("${fact.key} ${fact.value} ${fact.category}"),
                        tsMs = fact.lastUsedAt
                    )
                }
            }
        }

        // 2. Wiki Markdown Pages (includes saved Research, Files, Visual Notes, Mistake Log)
        runCatching {
            val wikiStore = KairosWikiStore.getInstance(appCtx)
            wikiStore.wikiDir.listFiles()
                ?.filter { it.isFile && it.extension.equals("md", ignoreCase = true) }
                ?.sortedByDescending { it.lastModified() }
                ?.take(20)
                ?.forEach { file ->
                    val slug = file.nameWithoutExtension
                    val text = runCatching { file.readText().trim() }.getOrDefault("")
                    val title = text.lineSequence().firstOrNull { it.isNotBlank() }
                        ?.removePrefix("#")?.trim().orEmpty()
                        .ifBlank { slug.replace('_', ' ') }
                    rawNodes += GraphNode(
                        id = "wiki:$slug",
                        kind = GraphNodeKind.WIKI,
                        title = title.take(64),
                        snippet = text.replace(Regex("\\s+"), " ").take(140),
                        terms = extractConcepts("$slug $title ${text.take(800)}"),
                        tsMs = file.lastModified()
                    )
                }
        }

        // 3. Research Briefs
        runCatching {
            ResearchBriefEngine.load(appCtx)
            ResearchBriefEngine.briefs.value.take(12).forEach { b ->
                val text = "${b.topic} ${b.summary} ${b.keyFindings.joinToString(" ")}"
                rawNodes += GraphNode(
                    id = "res:${b.id}",
                    kind = GraphNodeKind.RESEARCH,
                    title = b.topic.take(60),
                    snippet = b.summary.take(140),
                    terms = extractConcepts(text),
                    tsMs = b.createdAtMs
                )
            }
        }

        // 4. Visual Intelligence Notes
        runCatching {
            VisualQaEngine.loadHistory(appCtx)
            VisualQaEngine.history.value.take(10).forEach { v ->
                rawNodes += GraphNode(
                    id = "vis:${v.id}",
                    kind = GraphNodeKind.VISUAL,
                    title = v.question.take(60),
                    snippet = v.answer.take(140),
                    terms = extractConcepts("${v.subject} ${v.question} ${v.answer}"),
                    tsMs = v.createdAtMs
                )
            }
        }

        // 5. Tasks
        runCatching {
            TaskRepository.getInstance(appCtx).tasks.value.take(15).forEach { t ->
                rawNodes += GraphNode(
                    id = "task:${t.id}",
                    kind = GraphNodeKind.TASK,
                    title = t.title.take(60),
                    snippet = t.notes.ifBlank { "${t.estimatedMinutes}m · ${t.priority.label}" }.take(140),
                    terms = extractConcepts("${t.title} ${t.notes}"),
                    tsMs = t.createdAtMs
                )
            }
        }

        // 6. Decision Journal
        runCatching {
            DecisionJournalStore.load(appCtx)
            DecisionJournalStore.entries.value.take(10).forEach { d ->
                val text = "${d.title} ${d.chosenOption} ${d.expectedOutcome} ${d.contextNote} ${d.tags.joinToString(" ")}"
                rawNodes += GraphNode(
                    id = "dec:${d.id}",
                    kind = GraphNodeKind.DECISION,
                    title = d.title.take(60),
                    snippet = d.chosenOption.ifBlank { d.expectedOutcome }.take(140),
                    terms = extractConcepts(text),
                    tsMs = d.updatedAtMs
                )
            }
        }

        // 7. Learned Patterns
        runCatching {
            LearningEngineStore.load(appCtx)
            LearningEngineStore.patterns.value.filter { !it.archived }.take(10).forEach { p ->
                rawNodes += GraphNode(
                    id = "lrn:${p.id}",
                    kind = GraphNodeKind.LEARNING,
                    title = p.summary.take(60),
                    snippet = p.detail.take(140),
                    terms = extractConcepts("${p.category.label} ${p.summary} ${p.detail}"),
                    tsMs = p.updatedAtMs
                )
            }
        }

        // 8. Flashcard Decks (grouped so 100 cards never flood the graph!)
        runCatching {
            val cards = FlashcardRepository.getInstance(appCtx).cards.value
            cards.groupBy { it.deck.ifBlank { "General" } }.entries.take(10).forEach { (deck, list) ->
                val sampleFronts = list.take(6).joinToString(" ") { it.front }
                rawNodes += GraphNode(
                    id = "deck:${deck.lowercase(Locale.US)}",
                    kind = GraphNodeKind.FLASHCARD_DECK,
                    title = "$deck (${list.size})",
                    snippet = "${list.size} card(s) · avg ease ${"%.2f".format(Locale.US, list.map { it.easeFactor }.average())}",
                    terms = extractConcepts("$deck $sampleFronts"),
                    tsMs = list.maxOfOrNull { it.createdAtMs } ?: 0L
                )
            }
        }

        buildGraphFromNodes(rawNodes)
    }
}
