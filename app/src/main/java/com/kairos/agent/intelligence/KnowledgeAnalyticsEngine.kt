package com.kairos.agent.intelligence

import android.content.Context
import com.kairos.agent.files.VisualQaEngine
import com.kairos.agent.memory.KairosWikiStore
import com.kairos.agent.memory.MemoryRepository
import com.kairos.agent.mission.MissionStatus
import com.kairos.agent.mission.MissionStore
import com.kairos.agent.planner.WorkspaceResumeEngine
import com.kairos.agent.research.ResearchBriefEngine
import com.kairos.agent.tasks.FlashcardRepository
import com.kairos.agent.tasks.StudyFlashcard
import com.kairos.agent.tasks.TaskRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class DeckMasteryRow(
    val deck: String,
    val totalCards: Int,
    val dueCards: Int,
    val weakCards: Int,
    val masteredCards: Int
) {
    val masteryRatio: Float
        get() = if (totalCards == 0) 0f else (masteredCards.toFloat() / totalCards.toFloat()).coerceIn(0f, 1f)
}

data class KnowledgeAnalyticsSnapshot(
    // Commitments & Missions
    val totalMissions: Int = 0,
    val completedMissions: Int = 0,
    val activeMissions: Int = 0,
    val pausedMissions: Int = 0,
    val failedMissions: Int = 0,
    val pendingTasks: Int = 0,
    val completedTasks: Int = 0,
    val overdueTasks: Int = 0,
    // Study & Deck Mastery
    val totalFlashcards: Int = 0,
    val dueFlashcards: Int = 0,
    val weakFlashcards: Int = 0,
    val deckRows: List<DeckMasteryRow> = emptyList(),
    // Knowledge & Research Pulse
    val wikiPageCount: Int = 0,
    val researchBriefCount: Int = 0,
    val visualNoteCount: Int = 0,
    val decisionOpenCount: Int = 0,
    val decisionResolvedCount: Int = 0,
    val learnedPatternCount: Int = 0,
    val graphNodeCount: Int = 0,
    val graphEdgeCount: Int = 0,
    val isolatedNoteCount: Int = 0,
    // Interruptions & Recovery
    val savedCheckpoints: Int = 0,
    // Honest rule-based insights (never fabricated)
    val insights: List<String> = emptyList()
)

/**
 * Real, honest Knowledge & Productivity Analytics aggregating existing Kairos stores
 * without invented scores or fabricated history.
 */
object KnowledgeAnalyticsEngine {

    fun computeDeckMastery(
        cards: List<StudyFlashcard>,
        nowMs: Long = System.currentTimeMillis()
    ): List<DeckMasteryRow> {
        if (cards.isEmpty()) return emptyList()
        return cards.groupBy { it.deck.ifBlank { "General" } }
            .map { (deck, list) ->
                val due = list.count { it.nextReviewAtMs <= nowMs }
                val weak = list.count { it.easeFactor < 2.2f || (it.reps == 0 && it.intervalDays == 0) }
                val mastered = list.count { it.reps >= 2 && it.intervalDays >= 3 && it.easeFactor >= 2.2f }
                DeckMasteryRow(
                    deck = deck,
                    totalCards = list.size,
                    dueCards = due,
                    weakCards = weak,
                    masteredCards = mastered
                )
            }
            .sortedWith(compareByDescending<DeckMasteryRow> { it.weakCards }.thenByDescending { it.dueCards }.thenBy { it.deck })
    }

    fun buildInsights(snapshot: KnowledgeAnalyticsSnapshot): List<String> = buildList {
        val weakestDeck = snapshot.deckRows.firstOrNull { it.weakCards > 0 }
        if (weakestDeck != null) {
            add("\"${weakestDeck.deck}\" has ${weakestDeck.weakCards} weak card(s) out of ${weakestDeck.totalCards} — good target for a focused drill.")
        }
        if (snapshot.overdueTasks > 0) {
            add("${snapshot.overdueTasks} task(s) are past their due date. Reschedule or break down the smallest next step.")
        }
        if (snapshot.pausedMissions > 0) {
            add("${snapshot.pausedMissions} mission(s) are paused mid-flight — resume or cancel stale ones to reduce mental clutter.")
        }
        if (snapshot.isolatedNoteCount >= 3) {
            add("${snapshot.isolatedNoteCount} knowledge item(s) are unlinked in your graph. Open Memory Palace → Graph to review them.")
        }
        if (snapshot.decisionOpenCount > 0) {
            add("${snapshot.decisionOpenCount} open decision(s) await reflection in your Decision Journal.")
        }
        if (snapshot.savedCheckpoints > 0) {
            add("${snapshot.savedCheckpoints} workspace checkpoint(s) saved for one-tap interruption recovery.")
        }
        if (isEmpty()) {
            add("Insufficient activity yet for trend insights. Complete a study session, mission, or research brief to populate real metrics.")
        }
    }

    suspend fun collect(
        context: Context,
        memoryRepository: MemoryRepository? = null,
        nowMs: Long = System.currentTimeMillis()
    ): KnowledgeAnalyticsSnapshot = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext

        val missions = runCatching { MissionStore.load(appCtx) }.getOrDefault(emptyList())
        val completedM = missions.count { it.status == MissionStatus.COMPLETED }
        val activeM = missions.count { it.status.isActive() }
        val pausedM = missions.count { it.status == MissionStatus.PAUSED }
        val failedM = missions.count { it.status == MissionStatus.FAILED }

        val taskRepo = runCatching { TaskRepository.getInstance(appCtx) }.getOrNull()
        val allTasks = taskRepo?.tasks?.value.orEmpty()
        val pendingT = allTasks.count { !it.isCompleted }
        val completedT = allTasks.count { it.isCompleted }
        val overdueT = allTasks.count { !it.isCompleted && it.dueAtMs in 1 until nowMs }

        val cards = runCatching { FlashcardRepository.getInstance(appCtx).cards.value }.getOrDefault(emptyList())
        val deckRows = computeDeckMastery(cards, nowMs)
        val dueC = cards.count { it.nextReviewAtMs <= nowMs }
        val weakC = cards.count { it.easeFactor < 2.2f || (it.reps == 0 && it.intervalDays == 0) }

        val wikiDir = File(appCtx.filesDir, "${KairosWikiStore.ROOT_DIR_NAME}/${KairosWikiStore.WIKI_DIR_NAME}")
        val wikiCount = if (wikiDir.isDirectory) {
            wikiDir.listFiles()?.count { it.isFile && it.extension.equals("md", ignoreCase = true) } ?: 0
        } else 0

        runCatching { ResearchBriefEngine.load(appCtx) }
        val researchCount = ResearchBriefEngine.briefs.value.size

        runCatching { VisualQaEngine.loadHistory(appCtx) }
        val visualCount = VisualQaEngine.history.value.size

        runCatching { DecisionJournalStore.load(appCtx) }
        val decisions = DecisionJournalStore.entries.value
        val decOpen = decisions.count { it.status == DecisionStatus.OPEN }
        val decResolved = decisions.count { it.status == DecisionStatus.RESOLVED || it.status == DecisionStatus.REVIEWED }

        runCatching { LearningEngineStore.load(appCtx) }
        val patternCount = LearningEngineStore.patterns.value.count { !it.archived }

        runCatching { WorkspaceResumeEngine.load(appCtx) }
        val checkpoints = WorkspaceResumeEngine.checkpoints.value.size

        val graph = runCatching {
            KnowledgeGraphEngine.buildFromStores(appCtx, memoryRepository)
        }.getOrNull()

        val base = KnowledgeAnalyticsSnapshot(
            totalMissions = missions.size,
            completedMissions = completedM,
            activeMissions = activeM,
            pausedMissions = pausedM,
            failedMissions = failedM,
            pendingTasks = pendingT,
            completedTasks = completedT,
            overdueTasks = overdueT,
            totalFlashcards = cards.size,
            dueFlashcards = dueC,
            weakFlashcards = weakC,
            deckRows = deckRows,
            wikiPageCount = wikiCount,
            researchBriefCount = researchCount,
            visualNoteCount = visualCount,
            decisionOpenCount = decOpen,
            decisionResolvedCount = decResolved,
            learnedPatternCount = patternCount,
            graphNodeCount = graph?.nodes?.size ?: 0,
            graphEdgeCount = graph?.edges?.size ?: 0,
            isolatedNoteCount = graph?.isolatedNodeIds?.size ?: 0,
            savedCheckpoints = checkpoints
        )
        base.copy(insights = buildInsights(base))
    }
}
