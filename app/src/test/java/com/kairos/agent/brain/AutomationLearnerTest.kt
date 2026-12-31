package com.kairos.agent.brain

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.memory.KairosDatabase
import com.kairos.agent.memory.MemoryRepository
import com.kairos.agent.memory.SkillEntity
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
class AutomationLearnerTest {

    private lateinit var db: KairosDatabase
    private lateinit var repo: MemoryRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, KairosDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun normalizeTrigger_cleansWhitespaceCaseAndPunctuation() {
        val a = AutomationLearner.normalizeTrigger("  Open   YouTube  Music! ")
        val b = AutomationLearner.normalizeTrigger("open youtube music")
        assertEquals(b, a)
    }

    @Test
    fun isLearnable_acceptsDeterministicToolsAndRejectsUnsafeOrEphemeral() {
        val valid = listOf(
            AgentAction(tool = "open_app", appName = "YouTube"),
            AgentAction(tool = "tap_text", text = "Downloads")
        )
        assertTrue(AutomationLearner.isLearnable("open youtube downloads", valid))

        assertFalse(AutomationLearner.isLearnable("ok", valid))
        assertFalse(AutomationLearner.isLearnable("send voice note", listOf(AgentAction(tool = "send_voice_message", contact = "Mom", text = "hi"))))
        assertFalse(AutomationLearner.isLearnable("finish task", listOf(AgentAction(tool = "done", summary = "ok"))))
        assertFalse(AutomationLearner.isLearnable("delete fact", listOf(AgentAction(tool = "delete_fact", key = "k"))))
        assertFalse(AutomationLearner.isLearnable("tap button", listOf(AgentAction(tool = "tap_text", id = 42))))
    }

    @Test
    fun serializeDeserialize_roundTripsAndAcceptsStringifiedLegacyPlannerRows() {
        val actions = listOf(
            AgentAction(tool = "open_app", appName = "Telegram"),
            AgentAction(tool = "open_telegram_chat", username = "PeruchazhiX1bot")
        )
        val json = AutomationLearner.serializeActions(actions)
        val decoded = AutomationLearner.deserializeActions(json)
        assertEquals(2, decoded.size)
        assertEquals(AutomationLearner.sequenceFingerprint(actions), AutomationLearner.sequenceFingerprint(decoded))

        val stringifiedArray = "[\"${actions[0].toJson().toString().replace("\"", "\\\"")}\"]"
        val legacyDecoded = AutomationLearner.deserializeActions(stringifiedArray)
        assertEquals(1, legacyDecoded.size)
        assertEquals("open_app", legacyDecoded[0].tool)
        assertEquals("Telegram", legacyDecoded[0].appName)
    }

    @Test
    fun isReplayableSkill_rejectsLegacySignatureOnlyAndDisabledSkills() {
        val legacy = SkillEntity(
            appPackage = "global",
            intentKey = "open chrome",
            stepsJson = "[\"open_app:chrome\"]",
            verificationSteps = AutomationLearner.STATUS_PROMOTED,
            enabled = true
        )
        assertFalse(AutomationLearner.isReplayableSkill(legacy))

        val disabled = SkillEntity(
            appPackage = "global",
            intentKey = "open chrome",
            stepsJson = AutomationLearner.serializeActions(listOf(AgentAction(tool = "open_app", appName = "Chrome"))),
            verificationSteps = AutomationLearner.STATUS_PROMOTED,
            enabled = false
        )
        assertFalse(AutomationLearner.isReplayableSkill(disabled))
    }

    @Test
    fun recordSuccess_studiesOnFirstRunPromotesOnSecondAndAutoDemotesOnFailures() = runBlocking {
        val actions = listOf(
            AgentAction(tool = "open_app", appName = "YouTube"),
            AgentAction(tool = "web_search", text = "lo-fi beats")
        )
        val first = AutomationLearner.recordSuccess(repo, "Play focus music!", "com.google.android.youtube", actions)
        assertTrue(first is LearningOutcome.Studying)
        first as LearningOutcome.Studying
        assertEquals(1, first.count)
        assertEquals(2, first.required)
        assertNull(repo.findPromotedSkill("play focus music"))

        val second = AutomationLearner.recordSuccess(repo, "play focus music", "com.google.android.youtube", actions)
        assertTrue(second is LearningOutcome.Promoted)
        val promoted = repo.findPromotedSkill("Play Focus Music.")
        assertNotNull(promoted)
        assertEquals(AutomationLearner.STATUS_PROMOTED, promoted!!.verificationSteps)
        assertTrue(promoted.enabled)

        // Third matching run increments successCount as Updated
        val third = AutomationLearner.recordSuccess(repo, "play focus music", "com.google.android.youtube", actions)
        assertTrue(third is LearningOutcome.Updated)

        // Simulate 5 consecutive runtime failures -> drops below 40% (3/8 = 37.5%) -> auto-demoted
        var current = repo.findPromotedSkill("play focus music")!!
        repeat(5) {
            repo.recordSkillOutcome(current, success = false)
            current = repo.findSkillByIntentKey(current.intentKey)!!
        }
        assertFalse(current.enabled)
        assertNull(repo.findPromotedSkill("play focus music"))
    }

    @Test
    fun recordSuccess_resetsStudyWhenWorkflowSequenceChanges() = runBlocking {
        val workflowA = listOf(AgentAction(tool = "open_app", appName = "Chrome"))
        val workflowB = listOf(AgentAction(tool = "open_app", appName = "Firefox"))

        val r1 = AutomationLearner.recordSuccess(repo, "open browser", "global", workflowA)
        assertTrue(r1 is LearningOutcome.Studying)

        val r2 = AutomationLearner.recordSuccess(repo, "open browser", "global", workflowB)
        assertTrue(r2 is LearningOutcome.Studying)
        assertEquals(1, (r2 as LearningOutcome.Studying).count)
        assertNull(repo.findPromotedSkill("open browser"))

        val r3 = AutomationLearner.recordSuccess(repo, "open browser", "global", workflowB)
        assertTrue(r3 is LearningOutcome.Promoted)
        val promoted = repo.findPromotedSkill("open browser")
        assertNotNull(promoted)
        assertEquals("Firefox", AutomationLearner.deserializeActions(promoted!!.stepsJson).first().appName)
    }

    @Test
    fun parameterizedTemplate_storesPlaceholdersAndMatchesNewValues() = runBlocking {
        val actions = listOf(
            AgentAction(tool = "send_whatsapp", contact = "Hamraz", text = "hi")
        )
        val template = AutomationLearner.parameterize("send hi to Hamraz in WhatsApp", actions)
        assertEquals("send {text} to {contact} in whatsapp", template.triggerPattern)
        assertEquals("{contact}", template.actions.first().contact)
        assertEquals("{text}", template.actions.first().text)
        assertEquals("Hamraz", template.exampleSlots["contact"])
        assertEquals("hi", template.exampleSlots["text"])

        val r1 = AutomationLearner.recordSuccess(repo, "send hi to Hamraz in WhatsApp", "com.whatsapp", actions)
        assertTrue(r1 is LearningOutcome.Studying)
        val r2 = AutomationLearner.recordSuccess(
            repo,
            "send bye to Amma in WhatsApp",
            "com.whatsapp",
            listOf(AgentAction(tool = "send_whatsapp", contact = "Amma", text = "bye"))
        )
        assertTrue("Structurally identical runs with different slots must promote", r2 is LearningOutcome.Promoted)

        val matched = repo.findPromotedSkillWithSlots("send good morning to Rahul in WhatsApp")
        assertNotNull(matched)
        assertEquals("good morning", matched!!.second["text"])
        assertEquals("rahul", matched.second["contact"])

        val (resolved, err) = AutomationLearner.applySlots(
            AutomationLearner.deserializeActions(matched.first.stepsJson),
            matched.second
        )
        assertNull(err)
        assertEquals("rahul", resolved.first().contact)
        assertEquals("good morning", resolved.first().text)
    }
}
