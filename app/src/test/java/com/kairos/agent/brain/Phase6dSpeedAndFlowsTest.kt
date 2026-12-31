package com.kairos.agent.brain

import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.ProviderOrderMode
import com.kairos.agent.teach.NodeSelector
import com.kairos.agent.teach.SkillRunReport
import com.kairos.agent.teach.SkillStepRunStatus
import com.kairos.agent.teach.TeachSkillPayload
import com.kairos.agent.teach.TeachStep
import com.kairos.agent.teach.TeachStepType
import com.kairos.agent.voice.RateLimitManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class Phase6dSpeedAndFlowsTest {

    @Test
    fun timeoutMessage_namesProviderStageElapsedAndNeverSaysNone() {
        val chain = ProviderChain(
            RateLimitManager(
                context = ApplicationProvider.getApplicationContext(),
                scope = CoroutineScope(Dispatchers.Unconfined)
            )
        )
        chain.beginTurn("planner")

        val unstartedMsg = chain.buildTimeoutMessage(elapsedMs = 30_000L, showedCard = false)
        assertFalse("Must never print 'waiting for none'", unstartedMsg.contains("waiting for none", ignoreCase = true))
        assertTrue(unstartedMsg.contains("planner"))
        assertTrue(unstartedMsg.contains("30s"))

        // Simulate recorded attempt via reflection-free path: confirm format helper invariants
        assertTrue(unstartedMsg.contains("no configured provider"))
    }

    @Test
    fun hedgedRace_startsBackupAfterDelay_picksWinnerAndCancelsLoser() = runBlocking {
        var backupCancelled = false
        var primaryCancelled = false
        var loggedWinner = ""
        var loggedPrimary = ""
        var loggedBackup = ""

        val res = runHedgedRace(
            primaryName = "Groq",
            backupName = "Gemini",
            hedgeDelayMs = 40L,
            isValid = { it != null },
            primaryCall = {
                try {
                    delay(500L)
                    "primary-slow"
                } catch (e: CancellationException) {
                    primaryCancelled = true
                    throw e
                }
            },
            backupCall = {
                try {
                    delay(20L)
                    "backup-fast"
                } catch (e: CancellationException) {
                    backupCancelled = true
                    throw e
                }
            },
            onHedge = { p, b, w, _ ->
                loggedPrimary = p
                loggedBackup = b
                loggedWinner = w
            }
        )

        assertTrue(res.hedged)
        assertEquals("Gemini", res.winnerName)
        assertEquals("backup-fast", res.value)
        assertEquals("Groq", loggedPrimary)
        assertEquals("Gemini", loggedBackup)
        assertEquals("Gemini", loggedWinner)
        assertTrue("Slower primary must be cancelled", primaryCancelled)
        assertFalse(backupCancelled)
    }

    @Test
    fun latencyTracker_ordersAutoByMedian_respectsManual_andAutoDemotesSlowGroqGptOss() {
        val tracker = ProviderLatencyTracker(slowGroqMedianMs = AgentConfig.GROQ_SLOW_MEDIAN_MS)

        // Groq gpt-oss slow (>8s median)
        tracker.record("groq_llm", "planner", 9_500L, ok = true, modelTag = "openai/gpt-oss-120b")
        tracker.record("groq_llm", "planner", 10_200L, ok = true, modelTag = "openai/gpt-oss-120b")
        // Gemini fast (~1.5s)
        tracker.record("gemini", "planner", 1_400L, ok = true, modelTag = "gemini-2.5-flash")
        tracker.record("gemini", "planner", 1_600L, ok = true, modelTag = "gemini-2.5-flash")
        // OpenRouter moderate (~3.2s)
        tracker.record("openrouter", "planner", 3_200L, ok = true, modelTag = "openrouter/free")

        val autoOrder = tracker.orderIds(
            availableIds = listOf("groq_llm", "openrouter", "gemini"),
            mode = ProviderOrderMode.AUTO,
            manualOrderCsv = "",
            stage = "planner"
        )
        assertEquals(listOf("gemini", "openrouter", "groq_llm"), autoOrder)
        assertTrue(tracker.isDemoted("groq_llm", "planner"))
        val note = tracker.activeDemotionNote()
        assertNotNull(note)
        assertTrue(note!!.contains("Groq gpt-oss auto-demoted"))

        val manualOrder = tracker.orderIds(
            availableIds = listOf("groq_llm", "openrouter", "gemini"),
            mode = ProviderOrderMode.MANUAL,
            manualOrderCsv = "openrouter, groq_llm, gemini",
            stage = "planner"
        )
        assertEquals(listOf("openrouter", "groq_llm", "gemini"), manualOrder)
    }

    @Test
    fun groqGptOssBody_setsLowReasoningEffortAndTokenCap_andParsesUsageTokens() {
        val body = buildOpenAiBody(
            modelName = "openai/gpt-oss-120b",
            messages = JSONArray().put(JSONObject().put("role", "user").put("content", "hi")),
            temperature = 0.1,
            useJsonFormat = true
        )
        assertEquals("low", body.getString("reasoning_effort"))
        assertEquals(AgentConfig.GROQ_PLANNER_MAX_COMPLETION_TOKENS, body.getInt("max_completion_tokens"))

        val nonGptOss = buildOpenAiBody(
            modelName = "llama-3.3-70b-versatile",
            messages = JSONArray(),
            temperature = 0.1,
            useJsonFormat = true
        )
        assertFalse(nonGptOss.has("reasoning_effort"))

        val openAiUsage = """{"usage":{"prompt_tokens":320,"completion_tokens":84}}"""
        assertEquals(320 to 84, extractOpenAiUsageTokens(openAiUsage))

        val geminiUsage = """{"usageMetadata":{"promptTokenCount":412,"candidatesTokenCount":95}}"""
        assertEquals(412 to 95, extractGeminiUsageTokens(geminiUsage))
    }

    @Test
    fun compoundTaskSpec_andHandoffVerification_preserveAppsAndArtifacts() {
        val spec = GoalEngine.buildDeterministicTaskSpec(
            "Open Telegram, send search term to bot, copy the link, then open 1DM and paste the link"
        )
        assertTrue("Expected multi-subgoal split, got ${spec.subgoals.size}", spec.subgoals.size >= 3)
        assertTrue(spec.subgoals.any { it.outputArtifact == "{copied_link}" })
        assertTrue(spec.subgoals.any { it.inputArtifact == "{copied_link}" })

        assertTrue(GoalEngine.verifyCopyHandoff("https://example.com/file.zip", expectUrl = true))
        assertFalse(GoalEngine.verifyCopyHandoff("not a url", expectUrl = true))
        assertTrue(GoalEngine.verifyCopyHandoff("hello world", expectUrl = false))
        assertTrue(GoalEngine.verifyPasteHandoff("Download: https://example.com/file.zip", "https://example.com/file.zip"))
        assertFalse(GoalEngine.verifyPasteHandoff("empty field", "https://example.com/file.zip"))
    }

    @Test
    fun multiAppSkill_roundTripsCopyAndPasteSteps_andFormatsRunReport() {
        val payload = TeachSkillPayload(
            skillName = "Telegram to 1DM",
            triggers = listOf("download from telegram"),
            slots = emptyList(),
            steps = listOf(
                TeachStep(type = TeachStepType.OPEN_APP, packageName = "org.telegram.messenger"),
                TeachStep(type = TeachStepType.COPY_TEXT, value = "{copied_link}", slotName = "copied_link"),
                TeachStep(type = TeachStepType.OPEN_APP, packageName = "idm.internet.download.manager"),
                TeachStep(
                    type = TeachStepType.PASTE_INTO,
                    value = "{copied_link}",
                    slotName = "copied_link",
                    selector = NodeSelector(text = "URL")
                )
            ),
            primaryPackage = "org.telegram.messenger"
        )
        val restored = TeachSkillPayload.fromJsonString(payload.toJsonString())
        assertNotNull(restored)
        assertEquals(4, restored!!.steps.size)
        assertEquals(TeachStepType.COPY_TEXT, restored.steps[1].type)
        assertEquals(TeachStepType.PASTE_INTO, restored.steps[3].type)

        val report = SkillRunReport(
            skillName = "Telegram to 1DM",
            fromStep = 1,
            completed = 3,
            total = 4,
            status = "done",
            steps = listOf(
                SkillStepRunStatus(1, "Open messenger", "skipped"),
                SkillStepRunStatus(2, "Copy text into {copied_link}", "ok"),
                SkillStepRunStatus(3, "Open manager", "ok"),
                SkillStepRunStatus(4, "Paste {copied_link} into \"URL\"", "ok")
            ),
            durationMs = 1420L
        )
        val txt = report.formatReport()
        assertTrue(txt.contains("Skill run report: Telegram to 1DM"))
        assertTrue(txt.contains("from step 2"))
        assertTrue(txt.contains("[skipped]"))
        assertTrue(txt.contains("[ok]"))
    }
}
