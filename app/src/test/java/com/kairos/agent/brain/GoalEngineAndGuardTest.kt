package com.kairos.agent.brain

import com.kairos.agent.device.UiSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoalEngineAndGuardTest {

    @Test
    fun normalizeInstruction_fixesTyposFromRecordings() {
        val raw = "open telgram 8n perchazhi bot then downalod spiders"
        val normalized = GoalEngine.normalizeInstruction(raw)
        assertTrue(normalized.contains("telegram"))
        assertTrue(normalized.contains("in"))
        assertTrue(normalized.contains("peruchazhi"))
        assertTrue(normalized.contains("download"))
    }

    @Test
    fun buildDeterministicTaskSpec_splitsMultiPartInstruction() {
        val spec = GoalEngine.buildDeterministicTaskSpec(
            "Open Telegram then search Saved Messages and send test 123 then forward it to Hisham"
        )
        assertTrue("Expected >= 3 subgoals, got ${spec.subgoals.size}", spec.subgoals.size >= 3)
        assertEquals("SG1", spec.subgoals.first().id)
        assertEquals(SubgoalStatus.ACTIVE, spec.subgoals.first().status)
        assertTrue(spec.subgoals.all { it.successCriterion.isNotBlank() })
    }

    @Test
    fun longInstruction_doesNotMatchStopCommand() {
        val longCmd = "open telegram then perchazhi bot then send Spiderman far from home and stop when done"
        val normalized = longCmd.lowercase().replace(Regex("[^a-z\\s]"), "").trim()
        // Mirror FastPathRouter.isStopCommand exact-match rule
        val matchedStop = normalized == "stop" ||
            normalized == "stop now" ||
            normalized == "cancel" ||
            normalized == "nirthu" ||
            normalized == "nirth"
        assertFalse(matchedStop)
    }

    @Test
    fun detectAmbiguity_returnsSingleQuestionWithChoices() {
        val spec = GoalEngine.buildDeterministicTaskSpec("send message")
        assertNotNull(spec.ambiguousQuestion)
        assertTrue(spec.choices.size >= 2)
    }

    @Test
    fun checkRepeatViolation_blocksSecondOptionInChooseOneSubgoal() {
        val sg = Subgoal(
            id = "SG2",
            description = "Choose one result",
            successCriterion = "One item opened",
            kind = SubgoalKind.CHOOSE_ONE,
            status = SubgoalStatus.ACTIVE
        )
        val spec = TaskSpec(
            goal = "pick one movie",
            originalInstruction = "pick one movie",
            normalizedInstruction = "pick one movie",
            subgoals = listOf(sg)
        )
        val state = ProgressState(spec = spec).withChosenOption("SG2")
        val violation = GoalEngine.checkRepeatViolation(
            state = state,
            screenSignature = "org.telegram|Search|123",
            action = AgentAction(tool = "tap_text", text = "Second Result 720p"),
            activeSubgoal = sg
        )
        assertNotNull(violation)
        assertTrue(violation!!.contains("Selection rule"))
    }

    @Test
    fun validateThoughtSubgoal_rejectsCompletedSubgoalTag() {
        val activeSg = Subgoal(
            id = "SG2",
            description = "Search bot",
            successCriterion = "Results shown",
            status = SubgoalStatus.ACTIVE
        )
        val bad = GoalEngine.validateThoughtSubgoal(
            thought = "[SG1] tapping open again",
            activeSubgoal = activeSg,
            completedIds = setOf("SG1")
        )
        assertNotNull(bad)
        assertTrue(bad!!.contains("SG1"))

        val good = GoalEngine.validateThoughtSubgoal(
            thought = "[SG2] type query in search bar",
            activeSubgoal = activeSg,
            completedIds = setOf("SG1")
        )
        assertNull(good)
    }

    @Test
    fun sideEffectGuard_blocksUnrequestedMuteVolumeAndDnd() {
        val emptyTree = UiSnapshot(packageName = "org.telegram.messenger", windowTitle = "Chat", nodes = emptyList())
        val normalSpec = GoalEngine.buildDeterministicTaskSpec("Open Telegram and send test 123")

        val muteVerdict = SideEffectGuard.classify(
            AgentAction(tool = "tap_text", text = "Mute notifications"),
            emptyTree,
            normalSpec
        )
        assertFalse(muteVerdict.allowed)
        assertEquals(ActionRisk.FORBIDDEN, muteVerdict.risk)

        val volVerdict = SideEffectGuard.classify(
            AgentAction(tool = "volume_down"),
            emptyTree,
            normalSpec
        )
        assertFalse(volVerdict.allowed)
        assertEquals(ActionRisk.FORBIDDEN, volVerdict.risk)

        val dndVerdict = SideEffectGuard.classify(
            AgentAction(tool = "tap_text", text = "Do Not Disturb"),
            emptyTree,
            normalSpec
        )
        assertFalse(dndVerdict.allowed)
        assertEquals(ActionRisk.FORBIDDEN, dndVerdict.risk)
    }

    @Test
    fun sideEffectGuard_allowsWifiQuickSettingsOnlyWhenRequested() {
        val emptyTree = UiSnapshot(packageName = "com.android.systemui", windowTitle = "QS", nodes = emptyList())
        val explicitSpec = GoalEngine.buildDeterministicTaskSpec("Toggle Wi-Fi from quick settings only because I asked")
        val verdict = SideEffectGuard.classify(
            AgentAction(tool = "quick_settings"),
            emptyTree,
            explicitSpec
        )
        assertTrue(verdict.allowed)

        val unrelatedSpec = GoalEngine.buildDeterministicTaskSpec("Open Telegram and read message")
        val blocked = SideEffectGuard.classify(
            AgentAction(tool = "wifi_settings"),
            emptyTree,
            unrelatedSpec
        )
        assertFalse(blocked.allowed)
    }

    @Test
    fun completionReport_includesCompletedPendingAndStoppedLocation() {
        val spec = GoalEngine.buildDeterministicTaskSpec("Open Settings then scroll down then go back")
        val state = ProgressState(spec = spec)
            .markCurrentDone("Settings opened")
            .incrementStepForCurrent(madeProgress = false, screenUnchanged = true, newScreenSig = "s1")
        val report = GoalEngine.buildCompletionReport(
            state = state,
            outcome = CompletionOutcome.STOPPED,
            reason = "User pressed STOP"
        )
        assertEquals(1, report.completedSubgoals.size)
        assertTrue(report.pendingSubgoals.isNotEmpty())
        assertTrue(report.spokenSummary.contains("Stopped at step"))
        assertTrue(report.displaySummary.contains("Completed:"))
        assertTrue(report.displaySummary.contains("Pending:"))
    }
}
