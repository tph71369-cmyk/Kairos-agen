package com.kairos.agent.skills

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LockdownAndStudyCoachTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("kairos_lockdown_policy", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("kairos_reward_gate", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("kairos_study_coach", Context.MODE_PRIVATE).edit().clear().commit()
        ProtocolExecutor.resetSavedAudioStateForTest()
    }

    @Test
    fun unconditionalAllowlistNeverBlocksOrStrikesMomComms() {
        LockdownPolicyEngine.saveConfig(
            ctx,
            LockdownConfig(
                blockerPackage = "com.example.blocker",
                studyWindows = "00:00-23:59",
                blockedPackages = setOf("com.whatsapp", "com.android.dialer", "com.kairos.mggzbg")
            )
        )
        LockdownPolicyEngine.setLockdownActive(ctx, true)
        listOf(
            "com.kairos.mggzbg",
            "com.example.blocker",
            "com.whatsapp",
            "com.google.android.dialer",
            "com.android.incallui",
            "com.android.server.telecom"
        ).forEach { pkg ->
            val decision = LockdownPolicyEngine.evaluateWindow(ctx, pkg, "movie trailer")
            assertEquals(PolicyAction.ALLOW, decision.action)
        }
        assertEquals(0, LockdownPolicyEngine.getStrikeCount(ctx))
    }

    @Test
    fun tamperAndMovieGateEnforceStrikesAndCoachingLine() {
        LockdownPolicyEngine.setLockdownActive(ctx, true)
        val tamper = LockdownPolicyEngine.evaluateWindow(
            ctx,
            "com.android.settings",
            "App info Kairos Agent Force stop Uninstall"
        )
        assertEquals(PolicyAction.KICK_TAMPER, tamper.action)
        assertEquals(1, LockdownPolicyEngine.getTamperAttempts(ctx))

        val movieKick = LockdownPolicyEngine.evaluateWindow(
            ctx,
            "com.netflix.mediaclient",
            "Browse Movies"
        )
        assertEquals(PolicyAction.KICK_MOVIE, movieKick.action)
        assertEquals("Back to problem sets; movie window is locked.", movieKick.coachingLine)
    }

    @Test
    fun rewardGateComputesWindowAndAutoLocksOnExpiry() {
        assertEquals(0, RewardGateEngine.computeRewardMinutes(0, 90))
        assertEquals(0, RewardGateEngine.computeRewardMinutes(2, 55))
        assertEquals(40, RewardGateEngine.computeRewardMinutes(2, 80))

        val now = 1_000_000L
        val unlocked = RewardGateEngine.recordProgressAndRecompute(ctx, completedTasks = 2, examScorePct = 80, nowMs = now)
        assertTrue(unlocked.isMovieUnlocked)
        assertTrue(RewardGateEngine.isMovieWindowActive(ctx, now + 10_000L))
        assertFalse(RewardGateEngine.isMovieWindowActive(ctx, unlocked.movieWindowEndsAtMs + 1L))
        assertEquals(0L, RewardGateEngine.getSnapshot(ctx, unlocked.movieWindowEndsAtMs + 1L).movieWindowEndsAtMs)
    }

    @Test
    fun standDownEnforcesCooldownAndPinAndA11yCrashAutoDisarms() {
        val now = System.currentTimeMillis()
        LockdownPolicyEngine.saveConfig(
            ctx,
            LockdownConfig(
                studyWindows = "00:00-23:59",
                lockdownCooldownSeconds = 300,
                pinSha256 = LockdownPolicyEngine.sha256Hex("4321")
            )
        )
        LockdownPolicyEngine.setLockdownActive(ctx, true, nowMs = now)
        assertNotNull(LockdownPolicyEngine.checkStandDownGate(ctx, pinInput = "4321", nowMs = now + 5_000L))
        assertEquals("pin_required", LockdownPolicyEngine.checkStandDownGate(ctx, pinInput = "0000", nowMs = now + 400_000L))
        assertNull(LockdownPolicyEngine.checkStandDownGate(ctx, pinInput = "4321", nowMs = now + 400_000L))

        val blockedRes = ProtocolExecutor.executeStandDown(ctx, pinInput = "0000")
        assertFalse(blockedRes.ok)
        assertEquals(ProtocolExecutor.HUD_ALERT_CRIMSON, blockedRes.hudState)

        // > 3 crashes within 15s auto-disarms lockdown.
        assertFalse(LockdownPolicyEngine.recordA11yCrashOrRestart(ctx, now + 1_000L))
        assertFalse(LockdownPolicyEngine.recordA11yCrashOrRestart(ctx, now + 2_000L))
        assertFalse(LockdownPolicyEngine.recordA11yCrashOrRestart(ctx, now + 3_000L))
        assertTrue(LockdownPolicyEngine.recordA11yCrashOrRestart(ctx, now + 4_000L))
        assertFalse(LockdownPolicyEngine.isLockdownActive(ctx))
    }

    @Test
    fun sleepPostureAndRoomNoiseDetectorsRespectDebounceAndCooldown() {
        val sleep = SleepPostureTracker(debounceMs = 17_000L, cooldownMs = 120_000L)
        assertFalse(sleep.onFaceSample(0.1f, 0.1f, 0f, 0f, 1_000L))
        assertFalse(sleep.onFaceSample(0.1f, 0.1f, 0f, 0f, 10_000L))
        assertTrue(sleep.onFaceSample(0.1f, 0.1f, 0f, 0f, 18_500L))
        assertFalse(sleep.onFaceSample(0.1f, 0.1f, 0f, 0f, 40_000L)) // cooldown active

        val noise = RoomNoiseDetector(sustainMs = 5_000L, cooldownMs = 90_000L)
        for (i in 0 until 12) assertFalse(noise.onRmsSample(300.0, i * 250L))
        assertFalse(noise.onRmsSample(3_000.0, 5_000L))
        assertFalse(noise.onRmsSample(3_000.0, 8_000L))
        assertTrue(noise.onRmsSample(3_000.0, 10_500L))
        assertFalse(noise.onRmsSample(3_000.0, 20_000L)) // cooldown active
    }

    @Test
    fun frontGestureWatcherTracksShotErrTelemetry() {
        FrontGestureWatcher.recordScreenshotResult(false, "code_2")
        val stats = FrontGestureWatcher.debugStatsLine()
        assertTrue(stats.contains("g_shot_err="))
        assertTrue(stats.contains("g_dropped="))
        assertTrue(stats.contains("g_last_hand_ms="))
        assertTrue(stats.contains("g_snips="))
    }
}
