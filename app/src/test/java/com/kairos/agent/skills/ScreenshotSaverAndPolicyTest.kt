package com.kairos.agent.skills

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.device.ScreenshotSaveResult
import com.kairos.agent.device.ScreenshotSaver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenshotSaverAndPolicyTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ScreenshotSaver.resetDebounceForTests()
        ScreenshotSaver.clockMs = { 1_700_000_000_000L }
        LockdownPolicyEngine.setPin(context, "")
        LockdownPolicyEngine.setLockdownActive(context, false)
        LockdownPolicyEngine.clearTemporaryUnlock(context)
    }

    @Test
    fun screenshotSaverRejectsRecycledAndDebouncesDuplicates() {
        val recycled = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        recycled.recycle()
        val err = ScreenshotSaver.saveBitmap(context, recycled)
        assertTrue(err is ScreenshotSaveResult.Error)
        assertTrue(ScreenshotSaver.status.value.lastError != null)

        val valid = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        // First call attempts MediaStore insert (may succeed or error under Robolectric), either way records attempt timestamp
        val first = ScreenshotSaver.saveBitmap(context, valid, tag = "test")
        assertTrue(first is ScreenshotSaveResult.Saved || first is ScreenshotSaveResult.Error)

        // Immediate second call within debounce window must be debounced
        ScreenshotSaver.clockMs = { 1_700_000_000_500L }
        val second = ScreenshotSaver.saveBitmap(context, valid, tag = "test")
        assertTrue(second is ScreenshotSaveResult.Debounced)
        valid.recycle()
    }

    @Test
    fun temporaryUnlockAllowsAndAutomaticallyExpires() {
        val baseNow = 1_700_000_000_000L
        LockdownPolicyEngine.saveConfig(
            context,
            LockdownConfig(blockedPackages = setOf("com.instagram.android"))
        )
        LockdownPolicyEngine.setLockdownActive(context, true, nowMs = baseNow)
        assertEquals(
            PolicyAction.KICK_BLOCKED_APP,
            LockdownPolicyEngine.evaluateWindow(context, "com.instagram.android", "", baseNow).action
        )

        LockdownPolicyEngine.grantTemporaryUnlock(context, minutes = 5, nowMs = baseNow)
        assertEquals(
            PolicyAction.ALLOW,
            LockdownPolicyEngine.evaluateWindow(context, "com.instagram.android", "", baseNow + 60_000L).action
        )
        assertTrue(LockdownPolicyEngine.getTempUnlockRemainingSeconds(context, baseNow + 60_000L) > 0L)

        // After 6 minutes, blocking automatically resumes!
        assertEquals(
            PolicyAction.KICK_BLOCKED_APP,
            LockdownPolicyEngine.evaluateWindow(context, "com.instagram.android", "", baseNow + 6 * 60_000L).action
        )
    }

    @Test
    fun auditedEmergencyOverrideEnforcesPinAndLogsReason() {
        LockdownPolicyEngine.setPin(context, "1234")
        LockdownPolicyEngine.setLockdownActive(context, true)

        val (shortDenied, _) = LockdownPolicyEngine.emergencyOverride(context, "x", "1234")
        assertFalse(shortDenied)
        assertTrue(LockdownPolicyEngine.isLockdownActive(context))

        val (pinDenied, _) = LockdownPolicyEngine.emergencyOverride(context, "Urgent call from college", "9999")
        assertFalse(pinDenied)
        assertTrue(LockdownPolicyEngine.isLockdownActive(context))

        val (ok, _) = LockdownPolicyEngine.emergencyOverride(context, "Urgent call from college", "1234")
        assertTrue(ok)
        assertFalse(LockdownPolicyEngine.isLockdownActive(context))
        assertTrue(LockdownPolicyEngine.getOverrideLogJson(context).contains("Urgent call from college"))
    }
}
