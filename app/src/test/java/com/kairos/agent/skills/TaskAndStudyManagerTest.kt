package com.kairos.agent.skills

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.brain.TaskStudyVoiceCommands
import com.kairos.agent.tasks.TaskPriority
import com.kairos.agent.tasks.TaskRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TaskAndStudyManagerTest {

    private lateinit var context: Context
    private lateinit var repo: TaskRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        repo = TaskRepository.getInstance(context)
        repo.tasks.value.forEach { repo.deleteTask(it.id) }
        StudySessionManager.endSession(context, completed = false)
        LockdownPolicyEngine.setLockdownActive(context, false)
        LockdownPolicyEngine.clearTemporaryUnlock(context)
    }

    @Test
    fun taskCrudSubtasksSummariesAndJsonRoundTrip() {
        val created = repo.addTask(
            title = "Solve Physics Chapter 4",
            notes = "Focus on numericals",
            priority = TaskPriority.HIGH,
            estimatedMinutes = 40,
            subtasks = listOf("Review formulas", "Do 3 problems")
        )
        assertEquals(1, repo.tasks.value.size)
        assertEquals(2, created.subtasks.size)

        val steps = StudySessionManager.breakdownTask(context, created.id)
        assertTrue(steps.size >= 3)
        assertTrue(repo.currentTask()!!.subtasks.size >= 5)

        val exported = repo.exportJson()
        repo.deleteTask(created.id)
        assertEquals(0, repo.tasks.value.size)

        val restoredCount = repo.importJson(exported)
        assertEquals(1, restoredCount)
        assertEquals("Solve Physics Chapter 4", repo.currentTask()?.title)

        val done = repo.completeCurrentTask()
        assertNotNull(done)
        assertTrue(done!!.isCompleted)

        val summary = repo.getDailySummary()
        assertEquals(1, summary.completedTasks)
        assertEquals(0, summary.pendingTasks)
    }

    @Test
    fun studyTimerSyncsBlockerAndReleasesOnEnd() {
        repo.addTask("Write lab report", priority = TaskPriority.MEDIUM)
        val started = StudySessionManager.startFocus(context, minutes = 25, activateBlocker = true)
        assertEquals(StudyMode.FOCUS, started.mode)
        assertTrue(LockdownPolicyEngine.isLockdownActive(context))

        val paused = StudySessionManager.togglePauseResume(context)
        assertTrue(paused.isPaused)

        val resumed = StudySessionManager.togglePauseResume(context)
        assertFalse(resumed.isPaused)

        val breakState = StudySessionManager.startBreak(context, minutes = 5)
        assertEquals(StudyMode.BREAK, breakState.mode)
        assertFalse(LockdownPolicyEngine.isLockdownActive(context))

        val ended = StudySessionManager.endSession(context, completed = true)
        assertEquals(StudyMode.IDLE, ended.mode)
    }

    @Test
    fun stuckCoachProgressesStepByStepBeforeWalkthrough() {
        repo.addTask("Recursion homework")
        val h1 = StudySessionManager.nextStuckHint(context)
        val h2 = StudySessionManager.nextStuckHint(context)
        val h3 = StudySessionManager.nextStuckHint(context)
        val h4 = StudySessionManager.nextStuckHint(context)
        assertTrue(h1.contains("Hint 1/4"))
        assertTrue(h2.contains("Hint 2/4"))
        assertTrue(h3.contains("Hint 3/4"))
        assertTrue(h4.contains("Step 4/4"))
    }

    @Test
    fun voiceCommandsRouteDirectlyToUnifiedStore() {
        val add = TaskStudyVoiceCommands.tryRoute(context, "add task Prepare slides urgent", "add task prepare slides urgent", "en")
        assertNotNull(add)
        assertEquals("tasks.add", add!!.toolTag)

        val hint = TaskStudyVoiceCommands.tryRoute(context, "I'm stuck", "i'm stuck", "en")
        assertNotNull(hint)
        assertEquals("study.hint", hint!!.toolTag)

        val status = TaskStudyVoiceCommands.tryRoute(context, "blocker status", "blocker status", "en")
        assertNotNull(status)
        assertEquals("blocker.status", status!!.toolTag)
    }
}
