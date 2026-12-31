package com.kairos.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.core.BackupBundleCodec
import com.kairos.agent.core.PersonalIntelligenceState
import com.kairos.agent.intelligence.DecisionJournalStore
import com.kairos.agent.intelligence.DecisionStatus
import com.kairos.agent.intelligence.LearningEngineStore
import com.kairos.agent.intelligence.MemoryPalaceSearchEngine
import com.kairos.agent.intelligence.PalaceSource
import com.kairos.agent.intelligence.PatternCategory
import com.kairos.agent.memory.KairosWikiStore
import com.kairos.agent.tasks.TaskPriority
import com.kairos.agent.tasks.TaskRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage4MemoryPalaceTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(LearningEngineStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences(DecisionJournalStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        LearningEngineStore.invalidateCache()
        DecisionJournalStore.invalidateCache()
    }

    @After
    fun tearDown() {
        LearningEngineStore.invalidateCache()
        DecisionJournalStore.invalidateCache()
    }

    @Test
    fun learningEngineDeduplicatesObservationsAndPromotesCorrections() {
        val first = LearningEngineStore.recordObservation(
            context = context,
            category = PatternCategory.STUDY_HABIT,
            summary = "Prefers morning physics blocks",
            detail = "Best focus between 6am and 9am",
            nowMs = 1_700_000_001_000L
        )
        val second = LearningEngineStore.recordObservation(
            context = context,
            category = PatternCategory.STUDY_HABIT,
            summary = "Prefers morning physics blocks",
            nowMs = 1_700_000_002_000L
        )
        assertEquals(first.id, second.id)
        assertEquals(2, second.evidenceCount)
        assertTrue(second.confidence > first.confidence)

        LearningEngineStore.recordCorrection(
            context = context,
            topic = "Briefings",
            originalBehavior = "Long bullet paragraphs",
            preferredBehavior = "Keep morning briefings under 3 lines",
            nowMs = 1_700_000_003_000L
        )

        // Simulate restart.
        LearningEngineStore.invalidateCache()
        LearningEngineStore.load(context)
        val top = LearningEngineStore.topRelevantPatterns(context, limit = 5)
        assertEquals(2, top.size)
        // Pinned correction ranks first.
        assertEquals(PatternCategory.CORRECTION, top.first().category)
        assertTrue(top.first().pinned)
        assertTrue(LearningEngineStore.buildPromptHints(context).contains("under 3 lines"))
    }

    @Test
    fun decisionJournalTracksOpenDueReviewsAndOutcomes() {
        val baseNow = 1_700_000_000_000L
        val due = DecisionJournalStore.addDecision(
            context = context,
            title = "Switch evening block to organic chemistry",
            options = listOf("Organic Chem", "Vectors"),
            chosenOption = "Organic Chem",
            expectedOutcome = "Complete 2 chapters before Sunday",
            confidencePercent = 80,
            reviewAtMs = baseNow - 60_000L,
            tags = listOf("study", "jee"),
            nowMs = baseNow - 100_000L
        )
        DecisionJournalStore.addDecision(
            context = context,
            title = "Take full mock test Saturday",
            chosenOption = "Yes",
            confidencePercent = 60,
            reviewAtMs = baseNow + 86_400_000L,
            nowMs = baseNow
        )

        val dueList = DecisionJournalStore.dueForReview(context, nowMs = baseNow)
        assertEquals(1, dueList.size)
        assertEquals(due.id, dueList.first().id)

        val beforeInsights = DecisionJournalStore.computeInsights(nowMs = baseNow)
        assertEquals(2, beforeInsights.totalDecisions)
        assertEquals(2, beforeInsights.openCount)
        assertEquals(1, beforeInsights.dueForReviewCount)
        assertEquals(70, beforeInsights.avgConfidencePercent)

        val resolved = DecisionJournalStore.recordOutcome(
            context = context,
            id = due.id,
            actualOutcome = "Finished 2 chapters and improved recall",
            status = DecisionStatus.RESOLVED,
            nowMs = baseNow + 10_000L
        )
        assertEquals(DecisionStatus.RESOLVED, resolved?.status)

        DecisionJournalStore.invalidateCache()
        DecisionJournalStore.load(context)
        val afterInsights = DecisionJournalStore.computeInsights(nowMs = baseNow)
        assertEquals(1, afterInsights.openCount)
        assertEquals(1, afterInsights.resolvedCount)
        assertEquals(0, afterInsights.dueForReviewCount)
    }

    @Test
    fun unifiedSearchRanksAcrossWikiTasksDecisionsAndLearning() = runBlocking {
        KairosWikiStore.getInstance(context).saveWikiPage(
            slug = "optics_notes",
            title = "Geometric Optics Summary",
            keywords = "optics mirror lens formula",
            markdown = "# Geometric Optics Summary\nMirror formula: 1/f = 1/v + 1/u"
        )
        TaskRepository.getInstance(context).addTask(
            title = "Solve optics numericals",
            notes = "Focus on concave mirror problems",
            priority = TaskPriority.HIGH
        )
        DecisionJournalStore.addDecision(
            context = context,
            title = "Prioritize optics revision",
            chosenOption = "Start with mirror derivation",
            expectedOutcome = "Higher accuracy in mock"
        )
        LearningEngineStore.recordObservation(
            context = context,
            category = PatternCategory.STUDY_HABIT,
            summary = "Draw ray diagrams for optics",
            detail = "Prevents sign-convention mistakes"
        )

        val hits = MemoryPalaceSearchEngine.search(
            context = context,
            memoryRepository = null,
            query = "optics",
            limit = 20
        )
        val sources = hits.map { it.source }.toSet()
        assertTrue(PalaceSource.WIKI in sources)
        assertTrue(PalaceSource.TASK in sources)
        assertTrue(PalaceSource.DECISION in sources)
        assertTrue(PalaceSource.LEARNING in sources)

        // Filtering restricts results to selected source only.
        val onlyDecisions = MemoryPalaceSearchEngine.search(
            context = context,
            memoryRepository = null,
            query = "optics",
            sources = setOf(PalaceSource.DECISION)
        )
        assertEquals(1, onlyDecisions.size)
        assertEquals(PalaceSource.DECISION, onlyDecisions.first().source)
        assertFalse(hits.isEmpty())
    }

    @Test
    fun backupBundleAndIntelligenceStateIncludeStage4Stores() {
        LearningEngineStore.recordObservation(
            context = context,
            category = PatternCategory.PREFERENCE,
            summary = "Short step-by-step hints"
        )
        DecisionJournalStore.addDecision(
            context = context,
            title = "Use 45-minute focus blocks",
            confidencePercent = 75
        )

        val snapshot = PersonalIntelligenceState.refresh(context)
        assertEquals(1, snapshot.learnedPatternCount)
        assertEquals(1, snapshot.openDecisionCount)

        val backup = BackupBundleCodec.enrichBackup(context, JSONObject())
        assertTrue(backup.has("learning_engine"))
        assertTrue(backup.has("decision_journal"))

        // Wipe and restore.
        context.getSharedPreferences(LearningEngineStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences(DecisionJournalStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        LearningEngineStore.invalidateCache()
        DecisionJournalStore.invalidateCache()

        val summary = BackupBundleCodec.restoreExtensions(context, backup)
        assertTrue("learning engine" in summary.sectionsRestored)
        assertTrue("decision journal" in summary.sectionsRestored)

        LearningEngineStore.invalidateCache()
        DecisionJournalStore.invalidateCache()
        LearningEngineStore.load(context)
        DecisionJournalStore.load(context)
        assertEquals(1, LearningEngineStore.patterns.value.size)
        assertEquals(1, DecisionJournalStore.entries.value.size)
    }
}
