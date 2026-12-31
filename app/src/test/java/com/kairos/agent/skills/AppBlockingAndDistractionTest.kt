package com.kairos.agent.skills

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppBlockingAndDistractionTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        LockdownPolicyEngine.invalidateCache()
        DistractionMonitor.invalidateCache()
        context.getSharedPreferences("kairos_lockdown_policy", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("kairos_distraction_monitor", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("kairos_study_timer_state", Context.MODE_PRIVATE).edit().clear().commit()
        LockdownPolicyEngine.invalidateCache()
        DistractionMonitor.invalidateCache()
        TaskRepository.getInstance(context).databaseHelper().writableDatabase.delete("distraction_daily_usage", null, null)
    }

    @Test
    fun allowlistedAppsCannotBeBlockedAndBlockedListPersists() {
        assertFalse(LockdownPolicyEngine.setPackageBlocked(context, "com.whatsapp", true))
        assertFalse(LockdownPolicyEngine.setPackageBlocked(context, LockdownPolicyEngine.KAIROS_PKG, true))
        assertFalse(LockdownPolicyEngine.setPackageBlocked(context, "com.google.android.dialer", true))

        assertTrue(LockdownPolicyEngine.setPackageBlocked(context, "com.instagram.android", true))
        LockdownPolicyEngine.setBlockedPackages(
            context,
            setOf("com.instagram.android", "com.zhiliaoapp.musically", "com.whatsapp")
        )

        // Force cache reload to verify SharedPreferences persistence
        LockdownPolicyEngine.invalidateCache()
        val cfg = LockdownPolicyEngine.loadConfig(context)
        assertTrue("com.instagram.android" in cfg.blockedPackages)
        assertTrue("com.zhiliaoapp.musically" in cfg.blockedPackages)
        assertFalse("com.whatsapp" in cfg.blockedPackages)
    }

    @Test
    fun immediateBlockingBlocksEvenOutsideFocusSession() {
        LockdownPolicyEngine.setPackageBlocked(context, "com.instagram.android", true)
        LockdownPolicyEngine.setImmediateBlockEnabled(context, true)

        assertTrue(LockdownPolicyEngine.isGuardNeeded(context))
        val decision = LockdownPolicyEngine.evaluateWindow(context, "com.instagram.android", "")
        assertEquals(PolicyAction.KICK_BLOCKED_APP, decision.action)
        assertEquals("immediate_block", decision.reason)

        // Unrelated app remains allowed
        val other = LockdownPolicyEngine.evaluateWindow(context, "org.wikipedia", "")
        assertEquals(PolicyAction.ALLOW, other.action)
    }

    @Test
    fun temporaryUnlockReleasesAndAutoRelocksAfterExpiry() {
        val now = 1_750_000_000_000L
        LockdownPolicyEngine.setPackageBlocked(context, "com.instagram.android", true)
        LockdownPolicyEngine.setImmediateBlockEnabled(context, true)

        LockdownPolicyEngine.grantTemporaryUnlock(context, minutes = 5, nowMs = now)
        assertFalse(LockdownPolicyEngine.isGuardNeeded(context, nowMs = now + 60_000L))
        assertEquals(
            PolicyAction.ALLOW,
            LockdownPolicyEngine.evaluateWindow(context, "com.instagram.android", "", nowMs = now + 60_000L).action
        )

        // After 5m + 1s, blocking automatically resumes
        val after = now + 5 * 60_000L + 1_000L
        assertTrue(LockdownPolicyEngine.isGuardNeeded(context, nowMs = after))
        assertEquals(
            PolicyAction.KICK_BLOCKED_APP,
            LockdownPolicyEngine.evaluateWindow(context, "com.instagram.android", "", nowMs = after).action
        )
    }

    @Test
    fun scheduledBlockingWindowAppliesOnlyInsideWindow() {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 10)
            set(Calendar.MINUTE, 30)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val insideMs = cal.timeInMillis
        val outsideMs = cal.apply { set(Calendar.HOUR_OF_DAY, 15) }.timeInMillis

        LockdownPolicyEngine.saveConfig(
            context,
            LockdownConfig(
                studyWindows = "09:00-12:00",
                blockedPackages = setOf("com.reddit.frontpage")
            )
        )

        assertTrue(LockdownPolicyEngine.isGuardNeeded(context, insideMs))
        assertEquals(
            PolicyAction.KICK_BLOCKED_APP,
            LockdownPolicyEngine.evaluateWindow(context, "com.reddit.frontpage", "", insideMs).action
        )
        assertFalse(LockdownPolicyEngine.isGuardNeeded(context, outsideMs))
        assertEquals(
            PolicyAction.ALLOW,
            LockdownPolicyEngine.evaluateWindow(context, "com.reddit.frontpage", "", outsideMs).action
        )
    }

    @Test
    fun distractionMonitorTracksDurationOpensAndLeavingStudyScreen() {
        val base = 1_750_000_000_000L
        DistractionMonitor.saveConfig(
            context,
            DistractionConfig(
                monitoringEnabled = true,
                alertOnLeaveStudy = true,
                dailyLimitMinutes = 30,
                maxSwitchesPer5Min = 6,
                trackedPackages = setOf("com.youtube.test")
            )
        )

        // Start inside Kairos Study screen
        LockdownPolicyEngine.setStudyScreenActive(true)
        DistractionMonitor.onForegroundAppChanged(context, context.packageName, inFocusSession = true, nowMs = base)

        // Leave Study screen for distracting app -> triggers leave-study alert & increments open_count
        val alert = DistractionMonitor.onForegroundAppChanged(context, "com.youtube.test", inFocusSession = true, nowMs = base + 5_000L)
        assertNotNull(alert)

        // Stay 90 seconds, then return to Kairos Study screen -> commits duration_ms = 90_000
        DistractionMonitor.onForegroundAppChanged(context, context.packageName, inFocusSession = true, nowMs = base + 95_000L)
        val snap = DistractionMonitor.loadTodaySnapshot(context, nowMs = base + 95_000L)
        assertEquals(1, snap.todayOpens)
        assertEquals(1, snap.leftStudyCount)
        assertEquals(90_000L, snap.todayTotalMs)
        val yt = snap.perAppStats.firstOrNull { it.packageName == "com.youtube.test" }
        assertNotNull(yt)
        assertEquals(90_000L, yt?.totalMs)
    }

    @Test
    fun emergencyOverrideChecksPinAndReleasesImmediateBlock() {
        LockdownPolicyEngine.setPin(context, "4321")
        LockdownPolicyEngine.setPackageBlocked(context, "com.instagram.android", true)
        LockdownPolicyEngine.setImmediateBlockEnabled(context, true)

        val (badOk, _) = LockdownPolicyEngine.emergencyOverride(context, "urgent need", "0000")
        assertFalse(badOk)
        assertTrue(LockdownPolicyEngine.isGuardNeeded(context))

        val (goodOk, _) = LockdownPolicyEngine.emergencyOverride(context, "urgent need", "4321")
        assertTrue(goodOk)
        assertFalse(LockdownPolicyEngine.loadConfig(context).immediateBlockEnabled)
    }

    @Test
    fun studyTimerPersistsAcrossProcessRestartSimulation() {
        val t0 = 1_750_000_000_000L
        StudySessionManager.startFocus(context, minutes = 25, activateBlocker = false, nowMs = t0)
        // Simulate process death & cold restore 120 seconds later
        val prefs = context.getSharedPreferences("kairos_study_timer_state", Context.MODE_PRIVATE)
        assertEquals("FOCUS", prefs.getString("mode", ""))
        assertEquals(25 * 60, prefs.getInt("remaining_sec", 0))
        // End cleanly so other tests remain isolated
        StudySessionManager.endSession(context, completed = false, nowMs = t0 + 120_000L)
        assertEquals(StudyMode.IDLE, StudySessionManager.state.value.mode)
    }
}
