package com.kairos.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.NetworkType
import com.kairos.agent.brain.ToolRiskLevel
import com.kairos.agent.core.BackupBundleCodec
import com.kairos.agent.core.PersonalIntelligenceState
import com.kairos.agent.mission.MissionExecutionOutcome
import com.kairos.agent.mission.MissionOrchestrator
import com.kairos.agent.mission.MissionPriority
import com.kairos.agent.mission.MissionStatus
import com.kairos.agent.mission.MissionStep
import com.kairos.agent.mission.MissionStepExecutionResult
import com.kairos.agent.mission.MissionStepStatus
import com.kairos.agent.mission.MissionStore
import com.kairos.agent.mission.MissionWorker
import com.kairos.agent.mission.RecoveryOrchestrator
import com.kairos.agent.mission.RecoverySeverity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
class Stage2MissionControlTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(MissionStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        MissionStore.invalidateCache()
    }

    @Test
    fun dagDependenciesRunInOrder_andCheckpointPersistsAcrossReload() = runBlocking {
        val executedOrder = mutableListOf<String>()
        val stepA = MissionStep(id = "a", title = "Prepare", toolName = "refresh_intelligence")
        val stepB = MissionStep(id = "b", title = "Log", toolName = "log", dependsOnStepIds = listOf("a"))
        val stepC = MissionStep(id = "c", title = "Finish", toolName = "checkpoint", dependsOnStepIds = listOf("b"))

        val mission = MissionOrchestrator.createAndQueueMission(
            context = context,
            title = "Study Prep DAG",
            steps = listOf(stepC, stepB, stepA), // intentionally scrambled
            priority = MissionPriority.HIGH,
            scheduleBackground = false
        )

        val outcome = MissionOrchestrator.executeMission(context, mission.id) { _, _, step ->
            executedOrder.add(step.id)
            MissionStepExecutionResult(ok = true, summary = "Ran ${step.id}")
        }

        assertEquals(MissionExecutionOutcome.COMPLETED, outcome)
        assertEquals(listOf("a", "b", "c"), executedOrder)

        // Force disk reload
        MissionStore.invalidateCache()
        val reloaded = MissionStore.getById(context, mission.id)!!
        assertEquals(MissionStatus.COMPLETED, reloaded.status)
        assertEquals(3, reloaded.checkpointIndex)
        assertEquals(1f, reloaded.progressFraction(), 0.001f)
    }

    @Test
    fun highRiskStep_pausesForApprovalThenCompletesAfterUserApproves() = runBlocking {
        val step1 = MissionStep(id = "prep", title = "Draft note", toolName = "log")
        val step2 = MissionStep(
            id = "sms",
            title = "Send reminder SMS",
            toolName = "send_sms",
            dependsOnStepIds = listOf("prep")
        )
        assertEquals(ToolRiskLevel.HIGH, step2.riskLevel)
        assertTrue(step2.requiresApproval)

        val mission = MissionOrchestrator.createAndQueueMission(
            context = context,
            title = "Approval Gated",
            steps = listOf(step1, step2),
            scheduleBackground = false
        )

        val firstOutcome = MissionOrchestrator.executeMission(context, mission.id) { _, _, step ->
            MissionStepExecutionResult(ok = true, summary = "OK ${step.id}")
        }
        assertEquals(MissionExecutionOutcome.WAITING_APPROVAL, firstOutcome)

        val waiting = MissionStore.getById(context, mission.id)!!
        assertEquals(MissionStatus.WAITING_APPROVAL, waiting.status)
        assertEquals(MissionStepStatus.COMPLETED, waiting.steps.first { it.id == "prep" }.status)
        assertEquals(MissionStepStatus.WAITING_APPROVAL, waiting.steps.first { it.id == "sms" }.status)

        val snap = PersonalIntelligenceState.refresh(context, "ORIN")
        assertEquals(1, snap.activeMissionCount)
        assertEquals(1, snap.pendingApprovalMissionCount)

        MissionOrchestrator.approvePendingStep(context, mission.id, "sms", scheduleBackground = false)
        val secondOutcome = MissionOrchestrator.executeMission(context, mission.id) { _, _, step ->
            MissionStepExecutionResult(ok = true, summary = "Sent ${step.id}")
        }
        assertEquals(MissionExecutionOutcome.COMPLETED, secondOutcome)
    }

    @Test
    fun pauseResumeCancel_andRetryExhaustionWorkCleanly() = runBlocking {
        val step = MissionStep(id = "s1", title = "Flaky step", toolName = "log", maxRetries = 1)
        val mission = MissionOrchestrator.createAndQueueMission(
            context = context,
            title = "Retry Test",
            steps = listOf(step),
            scheduleBackground = false
        )

        val paused = MissionOrchestrator.pauseMission(context, mission.id)!!
        assertEquals(MissionStatus.PAUSED, paused.status)
        assertEquals(
            MissionExecutionOutcome.PAUSED,
            MissionOrchestrator.executeMission(context, mission.id)
        )

        val resumed = MissionOrchestrator.resumeMission(context, mission.id, scheduleBackground = false)!!
        assertEquals(MissionStatus.QUEUED, resumed.status)

        val firstFail = MissionOrchestrator.executeMission(context, mission.id) { _, _, _ ->
            MissionStepExecutionResult(ok = false, summary = "Transient error", retryable = true)
        }
        assertEquals(MissionExecutionOutcome.RETRYABLE_FAILURE, firstFail)
        assertEquals(1, MissionStore.getById(context, mission.id)!!.steps.first().retryCount)

        val exhausted = MissionOrchestrator.executeMission(context, mission.id) { _, _, _ ->
            MissionStepExecutionResult(ok = false, summary = "Still failing", retryable = true)
        }
        assertEquals(MissionExecutionOutcome.FAILED, exhausted)
        assertEquals(MissionStatus.FAILED, MissionStore.getById(context, mission.id)!!.status)

        val m2 = MissionOrchestrator.createAndQueueMission(
            context = context,
            title = "Cancel Test",
            steps = listOf(MissionStep(id = "c1", title = "Wait")),
            scheduleBackground = false
        )
        val cancelled = MissionOrchestrator.cancelMission(context, m2.id)!!
        assertEquals(MissionStatus.CANCELLED, cancelled.status)
    }

    @Test
    fun missionWorkerRequest_appliesConstraintsAndMissionIdInput() {
        val mission = MissionOrchestrator.createAndQueueMission(
            context = context,
            title = "Charging Sync",
            steps = listOf(MissionStep(title = "Check")),
            requiresNetwork = true,
            requiresCharging = true,
            scheduleBackground = false
        )
        val request = MissionWorker.buildWorkRequest(mission)
        assertEquals(mission.id, request.workSpec.input.getString(MissionWorker.KEY_MISSION_ID))
        assertEquals(NetworkType.CONNECTED, request.workSpec.constraints.requiredNetworkType)
        assertTrue(request.workSpec.constraints.requiresCharging())
    }

    @Test
    fun recoveryOrchestrator_requeuesInterruptedRunningMissionsWithoutTouchingPaused() {
        val interrupted = MissionOrchestrator.createAndQueueMission(
            context = context,
            title = "Interrupted Mission",
            steps = listOf(
                MissionStep(id = "s1", title = "Done", status = MissionStepStatus.COMPLETED),
                MissionStep(id = "s2", title = "Next", dependsOnStepIds = listOf("s1"))
            ),
            scheduleBackground = false
        )
        MissionStore.updateMission(context, interrupted.id) { it.copy(status = MissionStatus.RUNNING) }

        val paused = MissionOrchestrator.createAndQueueMission(
            context = context,
            title = "Paused Mission",
            steps = listOf(MissionStep(id = "p1", title = "Hold")),
            scheduleBackground = false
        )
        MissionOrchestrator.pauseMission(context, paused.id)

        val inspected = RecoveryOrchestrator.inspect(context)
        assertTrue(inspected.items.any { it.severity == RecoverySeverity.RECOVERABLE })

        val recovered = RecoveryOrchestrator.recoverAllSafe(context, scheduleBackground = false)
        assertTrue(recovered.summary.contains("Recovered 1 mission"))
        assertEquals(MissionStatus.QUEUED, MissionStore.getById(context, interrupted.id)!!.status)
        assertEquals(MissionStatus.PAUSED, MissionStore.getById(context, paused.id)!!.status)
    }

    @Test
    fun backupBundleCodec_roundTripsMissionsAndKeepsLegacyCompatibility() {
        val created = MissionOrchestrator.createAndQueueMission(
            context = context,
            title = "Backup Mission",
            goal = "Survive export/import",
            steps = listOf(MissionStep(id = "b1", title = "Step 1")),
            scheduleBackground = false
        )

        val exported = BackupBundleCodec.enrichBackup(context, JSONObject())
        assertTrue(exported.has("missions"))

        // Clear store and restore
        setUp()
        val summary = BackupBundleCodec.restoreExtensions(context, exported)
        assertTrue(summary.sectionsRestored.contains("missions"))
        assertEquals("Backup Mission", MissionStore.getById(context, created.id)?.title)

        // Legacy backup missing missions key does not crash or wipe
        val legacy = JSONObject().put("format", "kairos-full-backup").put("version", 1)
        val legacySummary = BackupBundleCodec.restoreExtensions(context, legacy)
        assertFalse(legacySummary.sectionsRestored.contains("missions"))
        assertEquals("Backup Mission", MissionStore.getById(context, created.id)?.title)
    }
}
