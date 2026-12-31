package com.kairos.agent

import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kairos.agent.core.KairosSensorSessionState
import com.kairos.agent.core.KairosServiceId
import com.kairos.agent.core.KairosServiceRegistry
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.core.ServiceLifecycleState
import com.kairos.agent.core.UsageAccessHelper
import com.kairos.agent.intelligence.PermissionState
import com.kairos.agent.intelligence.PrivacySentinel
import com.kairos.agent.intelligence.PrivacySignalSource
import com.kairos.agent.intelligence.SettingsDestination
import com.kairos.agent.intelligence.TimeArchaeologist
import com.kairos.agent.intelligence.TimeRangePreset
import com.kairos.agent.intelligence.UsageStatsQueryStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real Android framework instrumentation suite executed on an emulator (GitHub Actions CI)
 * or physical device via connectedDebugAndroidTest.
 *
 * Verifies real OS APIs without mocking or fabricating UsageStats / permission results.
 */
@RunWith(AndroidJUnit4::class)
class Stage8DeviceIntegrationTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        KairosServiceRegistry.resetForTest()
    }

    @After
    fun tearDown() {
        KairosServiceRegistry.resetForTest()
    }

    @Test
    fun usageStatsManager_realSystemServiceAndHonestDiagnostics() {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        assertNotNull("UsageStatsManager system service must exist on Android", usm)

        val granted = UsageAccessHelper.isUsageAccessGranted(context)
        val archaeologist = TimeArchaeologist(context)
        val report = archaeologist.buildReport(TimeRangePreset.LAST_7_DAYS)
        val diag = archaeologist.lastDiagnostic.value

        assertEquals(granted, report.usageAccessGranted)
        assertEquals(granted, diag.usageAccessGranted)
        assertTrue("Expected query attempt timestamp > 0", diag.lastQueryAttemptMs > 0L)

        if (!granted) {
            assertEquals(UsageStatsQueryStatus.PERMISSION_DENIED, diag.queryStatus)
            assertFalse(
                "Must not claim Android UsageStats data when permission is denied",
                report.dataSourcesUsed.any { it.name == "USAGE_STATS" }
            )
        } else {
            // Granted on real OS: accept AVAILABLE or honest EMPTY_HISTORY / QUERY_NULL,
            // never crash and never fabricate records.
            assertTrue(
                "Unexpected status when granted: ${diag.queryStatus}",
                diag.queryStatus == UsageStatsQueryStatus.AVAILABLE ||
                    diag.queryStatus == UsageStatsQueryStatus.EMPTY_HISTORY ||
                    diag.queryStatus == UsageStatsQueryStatus.QUERY_NULL
            )
            if (diag.queryStatus == UsageStatsQueryStatus.AVAILABLE) {
                assertTrue(report.dataAvailable)
                assertTrue(diag.lastSuccessfulQueryMs > 0L)
            }
        }
    }

    @Test
    fun privacySentinel_realPackageManagerAuditAndOsRestrictedSensorHistory() {
        val pkgInfo = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        assertNotNull(pkgInfo)

        val snapshot = PrivacySentinel(context).inspect(KairosSettings(geminiApiKey = "secret-ci-token"))
        val byPerm = snapshot.permissions.associateBy { it.id }

        assertEquals(PermissionState.NOT_DECLARED, byPerm["location"]!!.state)
        assertTrue(byPerm["usage_access"]!!.isDeclared)
        assertTrue(byPerm["microphone"]!!.isDeclared)
        assertTrue(byPerm["camera"]!!.isDeclared)

        val otherSensorSignal = snapshot.activitySignals.first { it.id == "sig_os_history" }
        assertEquals(PrivacySignalSource.OS_RESTRICTED, otherSensorSignal.source)
        assertEquals("OS_RESTRICTED", otherSensorSignal.value)
        assertEquals(SettingsDestination.SYSTEM_PRIVACY, otherSensorSignal.actionDestination)

        assertFalse(snapshot.configuredCloudProviders.joinToString().contains("secret-ci-token"))
        assertTrue(snapshot.configuredCloudProviders.contains("Gemini"))
    }

    @Test
    fun settingsDestinations_resolveRealSystemActivitiesOrFallbacks() {
        // Every destination must resolve to at least one real Android Settings Activity
        // on API 34 emulator / standard Android devices (or its safe fallback).
        SettingsDestination.entries.forEach { dest ->
            val resolved = PrivacySentinel.resolveFirstAvailableIntent(context, dest)
            assertNotNull("Expected resolvable Settings intent (or fallback) for $dest", resolved)
        }
    }

    @Test
    fun serviceStateRegistry_realRuntimeLifecycleTransitions() {
        assertEquals(ServiceLifecycleState.UNKNOWN, KairosServiceRegistry.entryFor(KairosServiceId.AGENT_FGS).state)

        val t0 = System.currentTimeMillis()
        KairosServiceRegistry.reportCreated(KairosServiceId.AGENT_FGS, nowMs = t0)
        assertEquals(ServiceLifecycleState.CREATED, KairosServiceRegistry.entryFor(KairosServiceId.AGENT_FGS, t0).state)

        KairosServiceRegistry.reportStarted(
            KairosServiceId.AGENT_FGS,
            operation = "Instrumentation check",
            nowMs = t0 + 100L
        )
        assertEquals(ServiceLifecycleState.STARTED, KairosServiceRegistry.entryFor(KairosServiceId.AGENT_FGS, t0 + 100L).state)

        val staleAt = t0 + 100L + KairosServiceId.AGENT_FGS.defaultStaleThresholdMs + 1_000L
        assertEquals(ServiceLifecycleState.STALE, KairosServiceRegistry.entryFor(KairosServiceId.AGENT_FGS, staleAt).state)

        KairosServiceRegistry.reportMicrophoneSession(
            KairosSensorSessionState.ACTIVE,
            owner = "Stage8DeviceIntegrationTest",
            detail = "Lifecycle verification"
        )
        assertEquals(KairosSensorSessionState.ACTIVE, KairosServiceRegistry.sensorStatus.value.microphone.state)

        KairosServiceRegistry.reportStopped(KairosServiceId.AGENT_FGS, nowMs = staleAt + 1_000L)
        assertEquals(ServiceLifecycleState.STOPPED, KairosServiceRegistry.entryFor(KairosServiceId.AGENT_FGS, staleAt + 1_000L).state)
    }
}
