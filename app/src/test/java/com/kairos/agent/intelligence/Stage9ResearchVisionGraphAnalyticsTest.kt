package com.kairos.agent.intelligence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.core.BackupBundleCodec
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.files.VisualQaEngine
import com.kairos.agent.files.VisualQaResult
import com.kairos.agent.memory.KairosWikiStore
import com.kairos.agent.mission.Mission
import com.kairos.agent.mission.MissionStatus
import com.kairos.agent.mission.MissionStore
import com.kairos.agent.research.ResearchBriefEngine
import com.kairos.agent.research.ResearchOutcome
import com.kairos.agent.research.ResearchSource
import com.kairos.agent.tasks.FlashcardRepository
import com.kairos.agent.tasks.StudyFlashcard
import com.kairos.agent.tasks.TaskRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage9ResearchVisionGraphAnalyticsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ResearchBriefEngine.invalidateCache()
        VisualQaEngine.invalidateCache()
        DecisionJournalStore.invalidateCache()
        LearningEngineStore.invalidateCache()
        MissionStore.invalidateCache()
        context.getSharedPreferences(ResearchBriefEngine.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(VisualQaEngine.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(DecisionJournalStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(LearningEngineStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(MissionStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    // --- 1. Autonomous Personal Researcher ---

    @Test
    fun researchBriefEngine_buildsPlanComparesSourcesDetectsGapsAndFormatsReport() {
        val sources = listOf(
            ResearchSource(
                title = "Carnot Cycle Overview",
                url = "https://physics.example.org/carnot",
                snippet = "The Carnot cycle is a theoretical thermodynamic cycle giving maximum efficiency formula eta = 1 - Tc/Th."
            ),
            ResearchSource(
                title = "Efficiency Comparison",
                url = "https://engineering.example.com/cycles",
                snippet = "Unlike real engines, the thermodynamic Carnot cycle ignores friction and heat transfer limits."
            )
        )

        val brief = ResearchBriefEngine.synthesizeBrief(
            topic = "Carnot cycle efficiency",
            sources = sources,
            engineUsed = "Tavily",
            nowMs = 1_000L
        )

        assertEquals(4, brief.subQuestions.size)
        assertEquals(2, brief.sourceComparison.size)
        assertEquals("physics.example.org", brief.sourceComparison[0].domain)
        assertEquals("engineering.example.com", brief.sourceComparison[1].domain)
        assertTrue(brief.sourceComparison[0].sharedTerms.contains("carnot"))
        assertTrue(brief.practiceQuestions.isNotEmpty())
        assertTrue(brief.assumptionsNote.contains("heuristically generated"))

        val md = ResearchBriefEngine.formatMarkdownReport(brief)
        assertTrue(md.contains("## Research Plan"))
        assertTrue(md.contains("## Cited Findings (Retrieved Facts)"))
        assertTrue(md.contains("## Source Comparison"))
        assertTrue(md.contains("## Fact vs. Synthesis Note"))
        assertTrue(md.contains("https://physics.example.org/carnot"))

        // Round-trip export/import preserves Stage 9 fields
        val json = JSONObject().put(
            "briefs",
            JSONArray().put(
                JSONObject()
                    .put("id", "legacy-1")
                    .put("topic", "Legacy Topic")
                    .put("summary", "Old summary without Stage 9 fields")
                    .put("keyFindings", JSONArray().put("[1] snippet"))
                    .put("sources", JSONArray())
                    .put("engineUsed", "DuckDuckGo")
            )
        )
        ResearchBriefEngine.importJson(context, json)
        assertEquals(1, ResearchBriefEngine.briefs.value.size)
        assertEquals("Legacy Topic", ResearchBriefEngine.briefs.value.first().topic)
        assertTrue(ResearchBriefEngine.briefs.value.first().sourceComparison.isEmpty())

        // Single-source brief flags cross-check gap
        val singleBrief = ResearchBriefEngine.synthesizeBrief(
            topic = "Entropy",
            sources = listOf(ResearchSource("Note", "https://a.example.org/e", "Brief note only")),
            engineUsed = "DuckDuckGo"
        )
        assertTrue(singleBrief.knowledgeGaps.any { it.contains("additional independent source") })
    }

    @Test
    fun researchBriefEngine_localOnlyModeBlocksNetworkWithoutFabricating() = runBlocking {
        val out = ResearchBriefEngine.runResearch(
            context = context,
            topic = "Quantum tunneling",
            settings = KairosSettings(localOnlyMode = true)
        )
        assertTrue(out is ResearchOutcome.Unavailable)
        assertTrue(ResearchBriefEngine.briefs.value.isEmpty())
    }

    // --- 2. Visual Intelligence ---

    @Test
    fun visualQaEngine_infersSubjectPersistsHistorySavesMistakeAndWiki() {
        assertEquals("Mathematics", VisualQaEngine.detectSuggestedSubject("Solve this integral equation", "Apply integration by parts"))
        assertEquals("Physics", VisualQaEngine.detectSuggestedSubject("Check Carnot cycle velocity", "Apply thermodynamic law"))
        assertEquals("CS", VisualQaEngine.detectSuggestedSubject("Why NullPointerException?", "Check Kotlin nullable type"))

        val answer = VisualQaResult.Answer(
            text = "Remember to add the constant of integration + C when solving indefinite integrals.",
            providerName = "Gemini",
            modelUsed = "gemini-2.5-flash"
        )
        val record = VisualQaEngine.recordAnalysis(
            context = context,
            question = "Solve integral of x^2 dx",
            answer = answer,
            imageMeta = "800x600 · 42 KB"
        )
        assertEquals("Mathematics", record.subject)
        assertFalse(record.savedToMistakes)

        val wikiFile = VisualQaEngine.saveAnalysisToWiki(context, record)
        assertTrue(wikiFile.endsWith(".md"))
        assertTrue(File(KairosWikiStore.getInstance(context).wikiDir, wikiFile).exists())

        val card = VisualQaEngine.saveQuestionToMistakes(
            context = context,
            topic = "Mathematics",
            question = record.question,
            explanation = record.answer,
            recordId = record.id
        )
        assertNotNull(card)
        assertEquals("Mathematics", card?.deck)
        assertTrue(VisualQaEngine.history.value.first().savedToMistakes)

        // BackupBundleCodec round-trips visual history cleanly
        val root = BackupBundleCodec.enrichBackup(context, JSONObject())
        VisualQaEngine.invalidateCache()
        context.getSharedPreferences(VisualQaEngine.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val summary = BackupBundleCodec.restoreExtensions(context, root)
        assertTrue("visual qa history" in summary.sectionsRestored)
        assertEquals(1, VisualQaEngine.history.value.size)
        assertEquals("Mathematics", VisualQaEngine.history.value.first().subject)
    }

    // --- 3. Knowledge Graph ---

    @Test
    fun knowledgeGraphEngine_linksAcrossSourcesFindsClustersBridgesAndIsolatedNodes() {
        val raw = listOf(
            GraphNode("wiki:thermo", GraphNodeKind.WIKI, "Thermodynamics Notes", "Carnot cycle efficiency laws", KnowledgeGraphEngine.extractConcepts("Thermodynamics Carnot cycle efficiency laws"), tsMs = 500),
            GraphNode("res:carnot", GraphNodeKind.RESEARCH, "Carnot Research", "See [[thermo]] for Carnot efficiency equations", KnowledgeGraphEngine.extractConcepts("Carnot efficiency equations thermodynamics"), tsMs = 400),
            GraphNode("deck:physics", GraphNodeKind.FLASHCARD_DECK, "Physics (4)", "Carnot cycle heat engine efficiency", KnowledgeGraphEngine.extractConcepts("Physics Carnot cycle efficiency"), tsMs = 300),
            GraphNode("dec:alone", GraphNodeKind.DECISION, "Weekend Travel", "Book train ticket Friday evening", KnowledgeGraphEngine.extractConcepts("Weekend travel train ticket Friday"), tsMs = 200)
        )
        val snap = KnowledgeGraphEngine.buildGraphFromNodes(raw)

        assertEquals(4, snap.nodes.size)
        assertTrue(snap.edges.isNotEmpty())
        assertTrue(snap.edges.any { it.explicitRef || it.sharedTerms.contains("carnot") })
        assertTrue(snap.clusters.any { it.topic == "carnot" && it.kinds.size >= 2 })
        assertTrue("dec:alone" in snap.isolatedNodeIds)
        assertFalse("wiki:thermo" in snap.isolatedNodeIds)
        assertTrue(snap.topBridgeNodeIds.isNotEmpty())
    }

    @Test
    fun knowledgeGraphEngine_buildFromStoresIntegratesStage9Stores() = runBlocking {
        val brief = ResearchBriefEngine.synthesizeBrief(
            topic = "Optics Refraction",
            sources = listOf(ResearchSource("Snell Law", "https://phys.example.org/snell", "Optics refraction follows Snell law n1 sin theta1 = n2 sin theta2.")),
            engineUsed = "Tavily"
        )
        ResearchBriefEngine.saveBriefToWiki(context, brief)
        VisualQaEngine.recordAnalysis(
            context = context,
            question = "Optics refraction diagram check",
            answer = VisualQaResult.Answer("Refraction bends light toward the normal.", "Gemini", "gemini-2.5-flash"),
            imageMeta = "640x480 · 30 KB"
        )
        DecisionJournalStore.addDecision(
            context = context,
            title = "Optics revision plan",
            contextNote = "Focus on refraction problems first",
            chosenOption = "Do 10 Snell law problems",
            expectedOutcome = "Master optics refraction"
        )

        val snap = KnowledgeGraphEngine.buildFromStores(context, memoryRepository = null)
        assertTrue(snap.nodes.any { it.kind == GraphNodeKind.WIKI })
        assertTrue(snap.nodes.any { it.kind == GraphNodeKind.VISUAL })
        assertTrue(snap.nodes.any { it.kind == GraphNodeKind.DECISION })
        assertTrue(snap.edges.isNotEmpty())
    }

    // --- 4. Knowledge & Productivity Analytics ---

    @Test
    fun knowledgeAnalyticsEngine_computesMasteryAndHonestInsightsWithoutVanityScores() = runBlocking {
        val now = 10_000_000L
        val cards = listOf(
            StudyFlashcard(deck = "Physics", front = "Q1", back = "A1", intervalDays = 6, easeFactor = 2.6f, reps = 3, nextReviewAtMs = now + 86_400_000L),
            StudyFlashcard(deck = "Physics", front = "Q2", back = "A2", intervalDays = 0, easeFactor = 1.9f, reps = 0, nextReviewAtMs = now - 1000L),
            StudyFlashcard(deck = "Math", front = "Q3", back = "A3", intervalDays = 5, easeFactor = 2.5f, reps = 2, nextReviewAtMs = now + 86_400_000L)
        )
        val rows = KnowledgeAnalyticsEngine.computeDeckMastery(cards, now)
        assertEquals(2, rows.size)
        val physics = rows.first { it.deck == "Physics" }
        assertEquals(1, physics.masteredCards)
        assertEquals(1, physics.weakCards)
        assertEquals(1, physics.dueCards)

        // Empty snapshot yields honest insufficient-data notice
        val emptyInsights = KnowledgeAnalyticsEngine.buildInsights(KnowledgeAnalyticsSnapshot())
        assertTrue(emptyInsights.first().contains("Insufficient activity"))

        // Populate real stores and verify end-to-end collection
        MissionStore.upsert(
            context,
            Mission(id = "m-paused", title = "Paused Study Mission", goal = "Revise", status = MissionStatus.PAUSED)
        )
        DecisionJournalStore.addDecision(
            context = context,
            title = "Pick study block",
            chosenOption = "Morning slot"
        )
        FlashcardRepository.getInstance(context).addCard("Sample Q", "Sample A", deck = "Chemistry", nowMs = now)
        TaskRepository.getInstance(context).addTask(title = "Overdue drill", dueAtMs = now - 60_000L)

        val snap = KnowledgeAnalyticsEngine.collect(context, memoryRepository = null, nowMs = now)
        assertEquals(1, snap.pausedMissions)
        assertEquals(1, snap.decisionOpenCount)
        assertTrue(snap.overdueTasks >= 1)
        assertTrue(snap.insights.any { it.contains("paused") })
        assertTrue(snap.insights.any { it.contains("open decision") })
    }
}
