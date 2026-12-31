package com.kairos.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.core.BackupBundleCodec
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.memory.KairosWikiStore
import com.kairos.agent.proactive.AutonomyActionType
import com.kairos.agent.proactive.AutonomyRuleEngine
import com.kairos.agent.proactive.AutonomyTier
import com.kairos.agent.proactive.AutonomyTriggerType
import com.kairos.agent.proactive.NaturalLanguageAutonomyBuilder
import com.kairos.agent.research.ResearchBriefEngine
import com.kairos.agent.research.ResearchOutcome
import com.kairos.agent.tasks.TaskRepository
import com.kairos.agent.workflow.WorkflowComposer
import com.kairos.agent.workflow.WorkflowStep
import com.kairos.agent.workflow.WorkflowStepKind
import com.kairos.agent.workflow.WorkflowTemplate
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage6ResearchWorkflowTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(ResearchBriefEngine.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(WorkflowComposer.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("kairos_autonomy_engine", Context.MODE_PRIVATE).edit().clear().commit()
        ResearchBriefEngine.invalidateCache()
        WorkflowComposer.invalidateCache()
        AutonomyRuleEngine.invalidateCache()
    }

    @After
    fun tearDown() {
        ResearchBriefEngine.invalidateCache()
        WorkflowComposer.invalidateCache()
        AutonomyRuleEngine.invalidateCache()
    }

    @Test
    fun researchParsersBriefSynthesisAndWikiExportWorkCleanly() = runBlocking {
        val localBlocked = ResearchBriefEngine.runResearch(
            context = context,
            topic = "Carnot cycle",
            settings = KairosSettings(localOnlyMode = true)
        )
        assertTrue(localBlocked is ResearchOutcome.Unavailable)

        val tavilySources = ResearchBriefEngine.parseTavilyResults(
            """{"results":[{"title":"Carnot Theorem","url":"https://example.edu/carnot","content":"Efficiency depends only on hot and cold reservoir temperatures."}]}"""
        )
        assertEquals(1, tavilySources.size)

        val ddgSources = ResearchBriefEngine.parseDuckDuckGoResults(
            """{"Heading":"Thermodynamics","AbstractText":"Study of heat and work.","AbstractURL":"https://en.wikipedia.org/wiki/Thermodynamics","RelatedTopics":[{"Text":"Entropy - Measure of disorder","FirstURL":"https://en.wikipedia.org/wiki/Entropy"}]}""",
            fallbackTopic = "Thermodynamics"
        )
        assertEquals(2, ddgSources.size)

        val brief = ResearchBriefEngine.synthesizeBrief("Carnot cycle", tavilySources, "Tavily")
        assertTrue(brief.keyFindings.first().contains("[1]"))
        val slug = ResearchBriefEngine.saveBriefToWiki(context, brief)
        assertTrue(slug.endsWith(".md"))
        assertTrue(KairosWikiStore.getInstance(context).retrieveTopSnippets("Carnot", limit = 2).isNotEmpty())
    }

    @Test
    fun workflowComposerPersistsExecutesWithApprovalGateAndConvertsToMission() {
        val custom = WorkflowComposer.saveCustomWorkflow(
            context,
            WorkflowTemplate(
                name = "Exam Task Chain",
                description = "Create task + gated firewall",
                steps = listOf(
                    WorkflowStep(id = "t1", kind = WorkflowStepKind.CREATE_TASK, label = "Review physics", param = "Review optics formula sheet"),
                    WorkflowStep(id = "t2", kind = WorkflowStepKind.FIREWALL, label = "Enable firewall", param = "ON", requiresApproval = true)
                )
            )
        )

        val res = WorkflowComposer.runWorkflow(context, custom)
        assertEquals(listOf("Review physics"), res.completedSteps)
        assertEquals(listOf("Enable firewall"), res.awaitingApprovalSteps)
        assertTrue(TaskRepository.getInstance(context).tasks.value.any { it.title == "Review optics formula sheet" })

        val mission = WorkflowComposer.toMission(custom)
        assertEquals(2, mission.steps.size)
        assertEquals(listOf("wf_1"), mission.steps[1].dependsOnStepIds)

        // Backup round-trip
        val backup = BackupBundleCodec.enrichBackup(context, JSONObject())
        assertTrue(backup.has("workflows"))
        context.getSharedPreferences(WorkflowComposer.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        WorkflowComposer.invalidateCache()
        val restored = BackupBundleCodec.restoreExtensions(context, backup)
        assertTrue("workflows" in restored.sectionsRestored)
        WorkflowComposer.invalidateCache()
        WorkflowComposer.load(context)
        assertTrue(WorkflowComposer.workflows.value.any { it.name == "Exam Task Chain" })
    }

    @Test
    fun naturalLanguageAutonomyBuilderParsesAndCommitsRules() {
        val d1 = NaturalLanguageAutonomyBuilder.parse("When focus starts play brown noise")
        assertNotNull(d1)
        assertEquals(AutonomyTriggerType.FOCUS_STARTED, d1?.trigger)
        assertEquals(AutonomyActionType.START_BROWN_NOISE, d1?.action)
        assertEquals(AutonomyTier.AUTO_SAFE, d1?.tier)

        val d2 = NaturalLanguageAutonomyBuilder.parse("If I get blocked 3 times turn on firewall, ask me first")
        assertNotNull(d2)
        assertEquals(AutonomyTriggerType.REPEATED_BLOCK, d2?.trigger)
        assertEquals(AutonomyActionType.START_FIREWALL, d2?.action)
        assertEquals(AutonomyTier.APPROVE_1TAP, d2?.tier)

        val d3 = NaturalLanguageAutonomyBuilder.parse("If exam is soon enable exam mode require pin")
        assertNotNull(d3)
        assertEquals(AutonomyTier.PIN_REQUIRED, d3?.tier)

        assertNull(NaturalLanguageAutonomyBuilder.parse("hello world"))

        val beforeCount = AutonomyRuleEngine.rules.value.size
        NaturalLanguageAutonomyBuilder.commitDraft(context, d1!!)
        assertEquals(beforeCount + 1, AutonomyRuleEngine.rules.value.size)
    }
}
