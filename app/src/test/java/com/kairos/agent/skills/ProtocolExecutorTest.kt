package com.kairos.agent.skills

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProtocolExecutorTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ProtocolExecutor.resetSavedAudioStateForTest()
    }

    @Test
    fun focusReportsHonestStepTelemetryWithoutFakingPermissions() {
        val res = ProtocolExecutor.executeFocus(context)
        assertEquals("focus", res.protocol)
        assertEquals(ProtocolExecutor.HUD_IDLE_TEAL, res.hudState)
        assertTrue(res.steps.containsKey("spotify"))
        assertEquals("needs_permission", res.steps["cam"])
        assertEquals("needs_permission", res.steps["dnd"])
        assertTrue(res.telemetryLine().contains("dnd=needs_permission"))
        assertTrue(res.telemetryLine().contains("cam=needs_permission"))
    }

    @Test
    fun lockdownSetsAlertCrimsonAndLogsTimestamp() {
        val res = ProtocolExecutor.executeLockdown(context)
        assertEquals("lockdown", res.protocol)
        assertEquals(ProtocolExecutor.HUD_ALERT_CRIMSON, res.hudState)
        assertTrue(res.steps.containsKey("ts"))
        assertTrue(res.steps["ts"]!!.toLong() > 0L)
        assertEquals("needs_permission", res.steps["cam"])
    }

    @Test
    fun standDownRestoresIdleTealCleanly() {
        val res = ProtocolExecutor.executeStandDown(context)
        assertEquals("stand_down", res.protocol)
        assertEquals(ProtocolExecutor.HUD_IDLE_TEAL, res.hudState)
        assertEquals("unchanged", res.steps["dnd"])
    }
}
