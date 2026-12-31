package com.kairos.agent

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.core.KairosSensorSessionState
import com.kairos.agent.core.KairosServiceId
import com.kairos.agent.core.KairosServiceRegistry
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.core.ServiceLifecycleState
import com.kairos.agent.intelligence.PrivacySentinel
import com.kairos.agent.intelligence.PrivacySignalSource
import com.kairos.agent.intelligence.RawAppEvent
import com.kairos.agent.intelligence.SettingsDestination
import com.kairos.agent.intelligence.TimeArchaeologist
import com.kairos.agent.intelligence.TimeRangePreset
import com.kairos.agent.intelligence.UsageStatsQueryStatus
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage8RealIntegrationAndRegistryTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        KairosServiceRegistry.resetForTest()
    }

    @After
    fun tearDown() {
        KairosServiceRegistry.resetForTest()
    }

    @Test
    fun serviceRegistry_defaultsToUnknown_andTracksFullLifecycle() {
        // Fresh process: no manifest service is ever assumed active.
        val initial = KairosServiceRegistry.snapshot(nowMs = 1_000L)
        assertEquals(KairosServiceId.entries.size, initial.size)
        assertTrue(initial.all { it.state == ServiceLifecycleState.UNKNOWN })

        // CREATED -> STARTED -> heartbeat -> operation success -> RESTARTING -> STARTED -> STOPPED
        KairosServiceRegistry.reportCreated(KairosServiceId.AGENT_FGS, event = "onCreate", nowMs = 2_000L)
        assertEquals(ServiceLifecycleState.CREATED, KairosServiceRegistry.entryFor(KairosServiceId.AGENT_FGS, 2_000L).state)

        KairosServiceRegistry.reportStarted(
            KairosServiceId.AGENT_FGS,
            event = "ACTION_START",
            operation = "Voice controller ready",
            nowMs = 3_000L
        )
        val started = KairosServiceRegistry.entryFor(KairosServiceId.AGENT_FGS, 4_000L)
        assertEquals(ServiceLifecycleState.STARTED, started.state)
        assertEquals("Voice controller ready", started.lastSuccessfulOperation)
        assertEquals(3_000L, started.lastHeartbeatMs)
        assertEquals(0, started.restartCount)

        // Heartbeat exceeding staleThresholdMs flips STARTED -> STALE automatically.
        val staleThreshold = KairosServiceId.AGENT_FGS.defaultStaleThresholdMs
        val staleEntry = KairosServiceRegistry.entryFor(KairosServiceId.AGENT_FGS, 3_000L + staleThreshold + 5_000L)
        assertEquals(ServiceLifecycleState.STALE, staleEntry.state)

        // Fresh heartbeat recovers STALE -> STARTED.
        KairosServiceRegistry.reportHeartbeat(
            KairosServiceId.AGENT_FGS,
            operation = "Recovered heartbeat",
            nowMs = 3_000L + staleThreshold + 6_000L
        )
        val recovered = KairosServiceRegistry.entryFor(KairosServiceId.AGENT_FGS, 3_000L + staleThreshold + 7_000L)
        assertEquals(ServiceLifecycleState.STARTED, recovered.state)
        assertEquals("Recovered heartbeat", recovered.lastSuccessfulOperation)

        // Restarting increments restartCount and preserves reason.
        KairosServiceRegistry.reportRestarting(
            KairosServiceId.AGENT_FGS,
            event = "onStartCommand(retry)",
            reason = "Process restarted",
            nowMs = 3_000L + staleThreshold + 8_000L
        )
        val restarting = KairosServiceRegistry.entryFor(KairosServiceId.AGENT_FGS, 3_000L + staleThreshold + 8_000L)
        assertEquals(ServiceLifecycleState.RESTARTING, restarting.state)
        assertEquals(1, restarting.restartCount)
        assertEquals("Process restarted", restarting.failureReason)

        // Permission required & failure recording.
        KairosServiceRegistry.reportPermissionRequired(
            KairosServiceId.CAMERA_GUARD,
            reason = "CAMERA permission missing",
            nowMs = 10_000L
        )
        val permReq = KairosServiceRegistry.entryFor(KairosServiceId.CAMERA_GUARD, 10_000L)
        assertEquals(ServiceLifecycleState.PERMISSION_REQUIRED, permReq.state)
        assertEquals("CAMERA permission missing", permReq.failureReason)

        // Explicit stop clears active state.
        KairosServiceRegistry.reportStopped(KairosServiceId.AGENT_FGS, event = "ACTION_STOP", nowMs = 20_000L)
        assertEquals(ServiceLifecycleState.STOPPED, KairosServiceRegistry.entryFor(KairosServiceId.AGENT_FGS, 20_000L).state)
    }

    @Test
    fun sensorLifecycle_tracksKairosOwnSessionsDistinctFromOsRestrictedHistory() {
        KairosServiceRegistry.reportMicrophoneSession(
            state = KairosSensorSessionState.ACTIVE,
            owner = "AgentForegroundService",
            detail = "Listening",
            nowMs = 5_000L
        )
        KairosServiceRegistry.reportCameraSession(
            state = KairosSensorSessionState.RECORDING,
            owner = "CameraGuardForegroundService",
            detail = "Threat burst recording",
            nowMs = 6_000L
        )

        val snap = PrivacySentinel(context).inspect(KairosSettings())
        val ownMic = snap.activitySignals.first { it.id == "sig_mic_kairos" }
        val ownCam = snap.activitySignals.first { it.id == "sig_cam_kairos" }
        val otherApps = snap.activitySignals.first { it.id == "sig_os_history" }

        assertEquals(PrivacySignalSource.KAIROS_RUNTIME, ownMic.source)
        assertTrue(ownMic.isActiveNow)
        assertTrue(ownMic.value.contains("Active"))

        assertEquals(PrivacySignalSource.KAIROS_RUNTIME, ownCam.source)
        assertTrue(ownCam.isActiveNow)
        assertTrue(ownCam.value.contains("Recording"))

        // Other apps' sensor history MUST be OS_RESTRICTED with Privacy Dashboard action.
        assertEquals(PrivacySignalSource.OS_RESTRICTED, otherApps.source)
        assertEquals("OS_RESTRICTED", otherApps.value)
        assertFalse(otherApps.isActiveNow)
        assertEquals(SettingsDestination.SYSTEM_PRIVACY, otherApps.actionDestination)
        assertTrue(otherApps.detail.contains("cannot retrieve complete system-wide"))
    }

    @Test
    fun usageStatsDiagnostics_distinguishesDeniedAndEmptyAndChecksEventOrdering() {
        val archaeologist = TimeArchaeologist(context)
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val shadowOps = shadowOf(appOps)

        // Initially denied
        shadowOps.setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            AppOpsManager.MODE_IGNORED
        )
        archaeologist.buildReport(TimeRangePreset.TODAY, nowMs = 100_000L)
        val deniedDiag = archaeologist.lastDiagnostic.value
        assertEquals(UsageStatsQueryStatus.PERMISSION_DENIED, deniedDiag.queryStatus)
        assertFalse(deniedDiag.usageAccessGranted)
        assertEquals(0L, deniedDiag.lastSuccessfulQueryMs)

        // Granted but empty UsageStatsManager in JVM sandbox -> EMPTY_HISTORY (or QUERY_NULL on stub shadow)
        shadowOps.setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            AppOpsManager.MODE_ALLOWED
        )
        archaeologist.buildReport(TimeRangePreset.TODAY, nowMs = 200_000L)
        val grantedDiag = archaeologist.lastDiagnostic.value
        assertTrue(grantedDiag.usageAccessGranted)
        assertTrue(
            grantedDiag.queryStatus == UsageStatsQueryStatus.EMPTY_HISTORY ||
                grantedDiag.queryStatus == UsageStatsQueryStatus.QUERY_NULL
        )
        assertEquals(0, grantedDiag.pairedSessionCount)
        assertNull(grantedDiag.errorDetail)

        // Pure chronological event-order verification helper
        val inOrder = listOf(
            RawAppEvent("a", 1_000L, true),
            RawAppEvent("a", 2_000L, false),
            RawAppEvent("b", 2_000L, true)
        )
        val outOfOrder = listOf(
            RawAppEvent("a", 3_000L, true),
            RawAppEvent("b", 2_000L, true)
        )
        assertTrue(TimeArchaeologist.areEventsChronological(inOrder))
        assertFalse(TimeArchaeologist.areEventsChronological(outOfOrder))
    }

    @Test
    fun settingsIntentFallbackChains_coverEveryDestinationIncludingPrivacyDashboard() {
        SettingsDestination.entries.forEach { dest ->
            val candidates = PrivacySentinel.buildSettingsIntentCandidates(context, dest)
            assertTrue("Expected non-empty candidates for $dest", candidates.isNotEmpty())
            assertTrue(
                "Expected generic fallback for $dest",
                candidates.last().action == Settings.ACTION_SETTINGS ||
                    candidates.last().action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS
            )
            candidates.forEach { intent ->
                assertTrue(
                    "Expected FLAG_ACTIVITY_NEW_TASK on ${intent.action}",
                    (intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0
                )
            }
        }

        val privacyCandidates = PrivacySentinel.buildSettingsIntentCandidates(
            context,
            SettingsDestination.SYSTEM_PRIVACY
        )
        val privacyActions = privacyCandidates.map { it.action }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            assertEquals(PrivacySentinel.ACTION_PRIVACY_DASHBOARD, privacyActions.first())
        }
        assertTrue(privacyActions.contains(Settings.ACTION_PRIVACY_SETTINGS))
        assertTrue(privacyActions.contains(Settings.ACTION_SETTINGS))

        val usageCandidates = PrivacySentinel.buildSettingsIntentCandidates(
            context,
            SettingsDestination.USAGE_ACCESS
        )
        assertEquals(Settings.ACTION_USAGE_ACCESS_SETTINGS, usageCandidates.first().action)
        assertNotNull(usageCandidates.first().data)
        assertNull(usageCandidates[1].data) // package-less fallback for OEMs rejecting package URI
    }
}
