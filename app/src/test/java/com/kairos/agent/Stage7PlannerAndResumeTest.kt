package com.kairos.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.core.BackupBundleCodec
import com.kairos.agent.intelligence.DecisionJournalStore
import com.kairos.agent.planner.PlannerItemKind
import com.kairos.agent.planner.UnifiedDailyPlannerEngine
import com.kairos.agent.planner.WorkspaceResumeEngine
import com.kairos.agent.skills.PlanPriority
import com.kairos.agent.skills.PlannedTaskItem
import com.kairos.agent.skills.StudyIntelligenceEngine
import com.kairos.agent.skills.TomorrowPlan
import com.kairos.agent.skills.TomorrowPlanStore
import com.kairos.agent.tasks.TaskPriority
import com.kairos.agent.tasks.TaskRepository
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage7PlannerAndResumeTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(WorkspaceResumeEngine.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(DecisionJournalStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        WorkspaceResumeEngine.invalidateCache()
        DecisionJournalStore.invalidateCache()
    }

    @After
    fun tearDown() {
        WorkspaceResumeEngine.invalidateCache()
        DecisionJournalStore.invalidateCache()
    }

    @Test
    fun unifiedPlannerAggregatesTimeBlocksAndDeduplicatesTomorrowSync() {
        val nowMs = 1_735_000_000_000L
        TomorrowPlanStore.save(
            context,
            TomorrowPlan(
                dateKey = "2026-12-31",
                dailyGoal = "Finish Electrostatics mock prep",
                wakeAlarmHour = 6,
                wakeAlarmMinute = 15,
                tasks = listOf(
                    PlannedTaskItem(title = "Revise Gauss Law", subject = "Physics", priority = PlanPriority.HIGH)
                )
            )
        )
        TaskRepository.getInstance(context).addTask(
            title = "Complete 20 PYQs",
            priority = TaskPriority.HIGH,
            estimatedMinutes = 45
        )
        DecisionJournalStore.addDecision(
            context = context,
            title = "Take evening mock",
            reviewAtMs = nowMs - 10_000L,
            nowMs = nowMs - 20_000L
        )

        val plan = UnifiedDailyPlannerEngine.buildDayPlan(context, startHour = 8, startMinute = 0, nowMs = nowMs)
        assertEquals("06:15", plan.wakeTimeLabel)
        assertEquals("Finish Electrostatics mock prep", plan.goal)
        assertTrue(plan.items.any { it.kind == PlannerItemKind.TASK && it.title == "Complete 20 PYQs" })
        assertTrue(plan.items.any { it.kind == PlannerItemKind.TOMORROW_PLAN && it.title == "Revise Gauss Law" })
        assertTrue(plan.items.any { it.kind == PlannerItemKind.DECISION_REVIEW })
        assertTrue(plan.scheduleBlocks.isNotEmpty())
        assertEquals("08:00", plan.scheduleBlocks.first().startLabel)

        val syncedFirst = UnifiedDailyPlannerEngine.promoteTomorrowPlanToTasks(context)
        assertEquals(1, syncedFirst)
        val syncedSecond = UnifiedDailyPlannerEngine.promoteTomorrowPlanToTasks(context)
        assertEquals(0, syncedSecond)
    }

    @Test
    fun workspaceResumeCheckpointsSyncLegacySnapshotAndBackup() {
        WorkspaceResumeEngine.saveCheckpoint(
            context = context,
            label = "Optics Derivation Page 4",
            taskTitle = "Mirror Formula Proofs",
            noteSnippet = "Resume at sign convention step 3",
            fileName = "optics.pdf"
        )

        val legacy = StudyIntelligenceEngine.loadWorkspaceSnapshot(context)
        assertEquals("Mirror Formula Proofs", legacy.taskTitle)

        val briefing = WorkspaceResumeEngine.buildResumeBriefing(context)
        assertEquals("Optics Derivation Page 4", briefing.headline)
        assertEquals("optics.pdf", briefing.activeFileName)

        val backup = BackupBundleCodec.enrichBackup(context, JSONObject())
        assertTrue(backup.has("workspace_checkpoints"))

        context.getSharedPreferences(WorkspaceResumeEngine.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        WorkspaceResumeEngine.invalidateCache()

        val restored = BackupBundleCodec.restoreExtensions(context, backup)
        assertTrue("workspace checkpoints" in restored.sectionsRestored)

        WorkspaceResumeEngine.invalidateCache()
        WorkspaceResumeEngine.load(context)
        assertEquals(1, WorkspaceResumeEngine.checkpoints.value.size)
        assertEquals("Optics Derivation Page 4", WorkspaceResumeEngine.checkpoints.value.first().label)
    }
}
