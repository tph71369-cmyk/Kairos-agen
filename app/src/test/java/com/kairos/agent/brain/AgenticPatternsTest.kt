package com.kairos.agent.brain

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.memory.AgentDb
import com.kairos.agent.memory.KairosWikiStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgenticPatternsTest {

    private lateinit var context: Context
    private lateinit var db: AgentDb
    private lateinit var wiki: KairosWikiStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val testDbName = "test_kairos_agent_${System.nanoTime()}.db"
        db = AgentDb(context, dbName = testDbName)
        File(context.filesDir, KairosWikiStore.ROOT_DIR_NAME).deleteRecursively()
        wiki = KairosWikiStore(context, db)
    }

    @After
    fun tearDown() {
        db.close()
        File(context.filesDir, KairosWikiStore.ROOT_DIR_NAME).deleteRecursively()
    }

    @Test
    fun agentDbRecordsRunsFeedbackAndWal() {
        assertTrue(db.isWalEnabled())
        val runId = db.recordRun(
            userQuery = "nearby coffee shops",
            selectedTool = "serpapi:google_maps",
            technique = "ReAct",
            status = "ok",
            latencyMs = 142L,
            detail = "Found 3 cafes"
        )
        assertTrue(runId > 0)
        db.recordFeedback(runId, "up", "accurate")
        val runs = db.getRecentRuns(5)
        assertEquals(1, runs.size)
        assertEquals("serpapi:google_maps", runs.first().selectedTool)
        val fb = db.getFeedbackForRun(runId)
        assertEquals(1, fb.size)
        assertEquals("up", fb.first().rating)

        db.recordRunAsync("dry check", "brain.chat", "ReAct", "dry", 2L, "dry run")
        db.flushWriterForTest()
        assertEquals(2, db.getRunCount())
    }

    @Test
    fun wikiStoreSeedsAgentsEnforcesImmutableRawAndIndexesLexically() {
        val agents = wiki.readAgentsSchema()
        assertTrue(agents.contains("AGENTS.md"))
        assertTrue(agents.contains("Mom-Comms"))

        assertTrue(wiki.saveRawNote("syllabus_ch1", "Kinematics v1"))
        assertFalse(wiki.saveRawNote("syllabus_ch1", "Overwritten attempt"))
        assertEquals("Kinematics v1", wiki.readRawNote("syllabus_ch1"))

        wiki.saveWikiPage(
            slug = "jee_kinematics",
            title = "JEE Kinematics Equations",
            keywords = "jee kinematics velocity acceleration formula",
            markdown = "v = u + at; s = ut + 1/2 at^2; v^2 = u^2 + 2as"
        )
        wiki.saveWikiPage(
            slug = "jee_optics",
            title = "Ray Optics Mirror Formula",
            keywords = "jee optics mirror focal length formula",
            markdown = "1/f = 1/v + 1/u"
        )
        wiki.saveWikiPage(
            slug = "grocery_list",
            title = "Grocery List",
            keywords = "milk eggs bread",
            markdown = "buy milk"
        )

        val hits = wiki.retrieveTopSnippets("jee kinematics formula", limit = 2)
        assertEquals(2, hits.size)
        assertEquals("jee_kinematics", hits.first().slug)
        assertTrue(hits.first().excerpt.contains("v = u + at"))
    }

    @Test
    fun dryRunRanksTopThreeWithoutSideEffects() {
        val mapTop = TechniqueRouter.dryRunRoute("nearby biryani", wiki, db)
        assertEquals(3, mapTop.size)
        assertEquals("serpapi:google_maps", mapTop.first().tool)
        assertEquals("ReAct", mapTop.first().technique)

        val tgTop = TechniqueRouter.dryRunRoute("download Dune 720p from telegram to 1dm", wiki, db)
        assertEquals(3, tgTop.size)
        assertEquals("TelegramTo1DmSkill", tgTop.first().tool)

        val lockTop = TechniqueRouter.dryRunRoute("protocol lockdown", wiki, db)
        assertEquals("protocol.lockdown", lockTop.first().tool)

        assertEquals("nearby hospital", TechniqueRouter.stripDryPrefix("--dry nearby hospital"))
        assertEquals("", TechniqueRouter.stripDryPrefix("--dry"))
        assertNull(TechniqueRouter.stripDryPrefix("nearby hospital"))
    }

    @Test
    fun techniqueRouterSelectsRagReactAndSingleShotReflexion() {
        wiki.saveWikiPage(
            slug = "jee_thermo",
            title = "Thermodynamics First Law",
            keywords = "jee thermodynamics first law formula delta u",
            markdown = "dQ = dU + dW"
        )

        val rag = TechniqueRouter.select("jee thermodynamics formula", wiki, db)
        assertEquals(Technique.RAG, rag.technique)
        assertEquals(1, rag.ragSnippets.size)

        val react = TechniqueRouter.select("nearby pharmacy", wiki, db)
        assertEquals(Technique.REACT, react.technique)
        assertEquals("serpapi:google_maps", react.selectedTool)

        db.recordRun(
            userQuery = "nearby pharmacy",
            selectedTool = "serpapi:google_maps",
            technique = "ReAct",
            status = "err",
            latencyMs = 80L,
            detail = "serpapi_http_401"
        )
        val reflexion = TechniqueRouter.select("nearby pharmacy", wiki, db)
        assertEquals(Technique.REFLEXION, reflexion.technique)
        assertTrue(reflexion.reflexionNote.contains("serpapi_http_401"))
        assertNotNull(db.getLastErrorForQuery("nearby pharmacy"))

        db.recordRun(
            userQuery = "nearby pharmacy",
            selectedTool = "serpapi:google_maps",
            technique = "Reflexion",
            status = "ok",
            latencyMs = 110L,
            detail = "Found Apollo Pharmacy"
        )
        val backToReact = TechniqueRouter.select("nearby pharmacy", wiki, db)
        assertEquals(Technique.REACT, backToReact.technique)
        assertNull(db.getLastErrorForQuery("nearby pharmacy"))
    }
}
