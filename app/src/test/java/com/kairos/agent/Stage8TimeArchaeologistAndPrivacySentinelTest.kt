package com.kairos.agent

import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.intelligence.AppUsageSession
import com.kairos.agent.intelligence.InsightActionTarget
import com.kairos.agent.intelligence.PermissionState
import com.kairos.agent.intelligence.PrivacySentinel
import com.kairos.agent.intelligence.PrivacySignalSource
import com.kairos.agent.intelligence.RawAppEvent
import com.kairos.agent.intelligence.SentinelSystemInputs
import com.kairos.agent.intelligence.ServiceState
import com.kairos.agent.intelligence.TimeArchaeologist
import com.kairos.agent.intelligence.TimeDataSource
import com.kairos.agent.intelligence.TimeRangePreset
import com.kairos.agent.intelligence.UsageCategoryEstimate
import com.kairos.agent.service.AgentForegroundService
import com.kairos.agent.tasks.TaskDbHelper
import com.kairos.agent.ui.LiveAssistantOverlayService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage8TimeArchaeologistAndPrivacySentinelTest {

    private lateinit var context: Context
    private lateinit var app: Application

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context as Application
        AgentForegroundService.setRunningForTest(false)
        LiveAssistantOverlayService.setRunningForTest(false)
    }

    @After
    fun tearDown() {
        AgentForegroundService.setRunningForTest(false)
        LiveAssistantOverlayService.setRunningForTest(false)
    }

    private fun fixedTimeMs(year: Int, monthZeroBased: Int, day: Int, hour: Int, minute: Int = 0): Long =
        Calendar.getInstance().apply {
            set(year, monthZeroBased, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    @Test
    fun usageAccess_grantedAndDenied_fallBackGracefullyWithoutInventingData() {
        val archaeologist = TimeArchaeologist(context)
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val shadowOps = shadowOf(appOps)

        // Denied case
        shadowOps.setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            AppOpsManager.MODE_IGNORED
        )
        val deniedReport = archaeologist.buildReport(TimeRangePreset.TODAY)
        assertFalse(deniedReport.usageAccessGranted)
        assertTrue(deniedReport.insights.any { it.actionTarget == InsightActionTarget.USAGE_ACCESS_SETTINGS })

        // Granted case (empty UsageStatsManager in fresh test env)
        shadowOps.setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            AppOpsManager.MODE_ALLOWED
        )
        val grantedReport = archaeologist.buildReport(TimeRangePreset.TODAY)
        assertTrue(grantedReport.usageAccessGranted)
        assertFalse(grantedReport.dataAvailable)
        assertEquals(0L, grantedReport.totalScreenTimeMs)
        assertTrue(grantedReport.topApps.isEmpty())
    }

    @Test
    fun emptyUsageHistory_returnsCalmEmptyReportWithNoFabricatedApps() {
        val now = fixedTimeMs(2026, Calendar.DECEMBER, 31, 15, 0)
        val range = TimeArchaeologist.buildRange(TimeRangePreset.TODAY, nowMs = now)
        val report = TimeArchaeologist.analyze(
            range = range,
            usageAccessGranted = true,
            sessions = emptyList(),
            previousPeriodTotalMs = 0L,
            nowMs = now
        )

        assertFalse(report.dataAvailable)
        assertEquals(0L, report.totalScreenTimeMs)
        assertTrue(report.topApps.isEmpty())
        assertTrue(report.dayBuckets.isEmpty())
        assertTrue(report.hourlyBuckets.all { it.totalMs == 0L })
        assertTrue(report.insights.any { it.id == "empty_history" })
    }

    @Test
    fun multipleAppRecords_durationCalculations_longSessions_burstsAndSearch() {
        val base = fixedTimeMs(2026, Calendar.DECEMBER, 31, 9, 0)
        val range = TimeArchaeologist.buildRange(TimeRangePreset.TODAY, nowMs = base + 4L * 3_600_000L)

        // Pair foreground/background events including a 30m focus session, a 25m distraction session,
        // and an overlapping hand-off that must NOT double-count.
        val events = listOf(
            RawAppEvent("md.obsidian", base, isForeground = true, appLabel = "Obsidian"),
            RawAppEvent("md.obsidian", base + 30L * 60_000L, isForeground = false, appLabel = "Obsidian"),
            RawAppEvent("com.instagram.android", base + 35L * 60_000L, isForeground = true, appLabel = "Instagram"),
            // Hand-off directly to chrome without explicit pause -> closes Instagram at +60m (25m duration)
            RawAppEvent("com.android.chrome", base + 60L * 60_000L, isForeground = true, appLabel = "Chrome"),
            RawAppEvent("com.android.chrome", base + 70L * 60_000L, isForeground = false, appLabel = "Chrome")
        )

        val paired = TimeArchaeologist.pairEventsIntoSessions(events, range)
        assertEquals(3, paired.size)
        assertEquals(65L * 60_000L, paired.sumOf { it.durationMs })

        val report = TimeArchaeologist.analyze(
            range = range,
            usageAccessGranted = true,
            sessions = paired,
            previousPeriodTotalMs = 50L * 60_000L,
            trackedDistractionPkgs = setOf("com.instagram.android"),
            nowMs = base + 4L * 3_600_000L
        )

        assertTrue(report.dataAvailable)
        assertEquals(65L * 60_000L, report.totalScreenTimeMs)
        assertEquals(30L * 60_000L, report.focusEstimateMs)
        assertEquals(25L * 60_000L, report.distractionEstimateMs)
        assertEquals(10L * 60_000L, report.neutralEstimateMs)
        assertEquals("Obsidian", report.topApps.first().appLabel)
        assertEquals(UsageCategoryEstimate.FOCUS_ESTIMATE, report.topApps.first().categoryEstimate)
        assertEquals(2, report.longSessions.size)
        assertNotNull(report.comparison)
        assertEquals(15L * 60_000L, report.comparison!!.deltaMs)
        assertTrue(report.insights.any { it.isEstimate })
        // Hour 9 has 55m, hour 10 has 10m
        assertEquals(55L * 60_000L, report.hourlyBuckets[9].totalMs)
        assertEquals(10L * 60_000L, report.hourlyBuckets[10].totalMs)

        // Search filters apps & timeline accurately
        val filtered = TimeArchaeologist.filterReportByQuery(report, "insta")
        assertEquals(1, filtered.topApps.size)
        assertEquals("Instagram", filtered.topApps.first().appLabel)
        assertEquals(1, filtered.timelineSessions.size)

        // Repeated app switching burst detection (6 switches inside 5 minutes)
        val t0 = fixedTimeMs(2026, Calendar.DECEMBER, 31, 14, 0)
        val rapid = (0..6).map { i ->
            val pkg = if (i % 2 == 0) "com.instagram.android" else "com.android.chrome"
            val lbl = if (i % 2 == 0) "Instagram" else "Chrome"
            AppUsageSession(
                packageName = pkg,
                appLabel = lbl,
                startMs = t0 + i * 25_000L,
                endMs = t0 + i * 25_000L + 15_000L,
                durationMs = 15_000L,
                dayKey = TaskDbHelper.dayKeyFor(t0),
                isLongSession = false,
                source = TimeDataSource.USAGE_STATS
            )
        }
        val (totalSwitches, bursts) = TimeArchaeologist.detectSwitchBursts(rapid)
        assertEquals(6, totalSwitches)
        assertEquals(1, bursts.size)
    }

    @Test
    fun dateFiltering_todayYesterdayLast7DaysAndCustomRanges() {
        val now = fixedTimeMs(2026, Calendar.DECEMBER, 31, 12, 0)
        val today = TimeArchaeologist.buildRange(TimeRangePreset.TODAY, nowMs = now)
        val yesterday = TimeArchaeologist.buildRange(TimeRangePreset.YESTERDAY, nowMs = now)
        val week = TimeArchaeologist.buildRange(TimeRangePreset.LAST_7_DAYS, nowMs = now)
        val d25 = fixedTimeMs(2026, Calendar.DECEMBER, 25, 10, 0)
        val d28 = fixedTimeMs(2026, Calendar.DECEMBER, 28, 10, 0)
        // Reversed custom inputs are automatically ordered start <= end
        val custom = TimeArchaeologist.buildRange(TimeRangePreset.CUSTOM, nowMs = now, customStartMs = d28, customEndMs = d25)

        assertTrue(yesterday.endMs < today.startMs)
        assertEquals(TimeArchaeologist.DAY_MS - 1L, today.endMs - today.startMs)
        assertEquals(7L * TimeArchaeologist.DAY_MS - 1L, week.endMs - week.startMs)
        assertTrue(custom.startMs < custom.endMs)

        val inside = AppUsageSession("a", "A", d25 + 60_000L, d25 + 600_000L, 540_000L, TaskDbHelper.dayKeyFor(d25), false, TimeDataSource.USAGE_STATS)
        val outside = AppUsageSession("b", "B", now, now + 600_000L, 600_000L, TaskDbHelper.dayKeyFor(now), false, TimeDataSource.USAGE_STATS)
        val report = TimeArchaeologist.analyze(custom, usageAccessGranted = true, sessions = listOf(inside, outside), nowMs = now)
        assertEquals(1, report.timelineSessions.size)
        assertEquals("A", report.timelineSessions.first().appLabel)
    }

    @Test
    fun privacySentinel_permissionAndServiceStates_neverFakeStatusesOrLeakKeys() {
        val fakeSecret = "sk-super-secret-do-not-expose-12345"
        val inputs = SentinelSystemInputs(
            declaredPermissions = setOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.CAMERA,
                Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.SYSTEM_ALERT_WINDOW,
                Manifest.permission.PACKAGE_USAGE_STATS,
                Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Manifest.permission.SCHEDULE_EXACT_ALARM
            ),
            runtimeGranted = mapOf(
                Manifest.permission.RECORD_AUDIO to true,
                Manifest.permission.CAMERA to false
            ),
            notificationsEnabled = true,
            overlayGranted = false,
            usageAccessGranted = false,
            batteryOptimizationIgnored = true,
            exactAlarmAllowed = true,
            vpnPrepared = false,
            vpnTransportActive = false,
            accessibilitySettingEnabled = true,
            accessibilityBound = false, // Enabled in Settings but NOT bound -> RESTRICTED_BY_ANDROID
            notificationListenerSettingEnabled = false,
            notificationListenerBound = false,
            agentServiceRunning = true,
            overlayServiceRunning = false,
            firewallServiceActive = false,
            cameraServiceRunning = false,
            memoryJobScheduled = true,
            localOnlyModeEnabled = true,
            configuredCloudProviders = PrivacySentinel.configuredProviderNames(
                KairosSettings(geminiApiKey = fakeSecret, localOnlyMode = true)
            )
        )

        val snap = PrivacySentinel.evaluate(inputs)
        val byPerm = snap.permissions.associateBy { it.id }
        val bySvc = snap.services.associateBy { it.id }

        assertEquals(PermissionState.GRANTED, byPerm["microphone"]!!.state)
        assertEquals(PermissionState.DENIED, byPerm["camera"]!!.state)
        assertEquals(PermissionState.NOT_DECLARED, byPerm["location"]!!.state)
        assertEquals(PermissionState.SPECIAL_DISABLED, byPerm["usage_access"]!!.state)
        assertEquals(PermissionState.SPECIAL_ENABLED, byPerm["battery_opt"]!!.state)

        // Services reflect real runtime state, never manifest registration alone
        assertEquals(ServiceState.ACTIVE, bySvc["agent_fgs"]!!.state)
        assertEquals(ServiceState.RESTRICTED_BY_ANDROID, bySvc["a11y_service"]!!.state)
        assertEquals(ServiceState.PERMISSION_REQUIRED, bySvc["notification_hub"]!!.state)
        assertEquals(ServiceState.PERMISSION_REQUIRED, bySvc["overlay_service"]!!.state)
        assertEquals(ServiceState.PERMISSION_REQUIRED, bySvc["dns_firewall"]!!.state)
        assertEquals(ServiceState.PERMISSION_REQUIRED, bySvc["camera_guard"]!!.state)
        assertEquals(ServiceState.INACTIVE, bySvc["memory_job"]!!.state)
        assertEquals(ServiceState.NOT_AVAILABLE, bySvc["quick_tiles"]!!.state)

        // Signal source transparency
        assertTrue(snap.activitySignals.any { it.source == PrivacySignalSource.ANDROID_SYSTEM })
        assertTrue(snap.activitySignals.any { it.source == PrivacySignalSource.KAIROS_RUNTIME })
        assertTrue(snap.activitySignals.any { it.source == PrivacySignalSource.UNAVAILABLE_FROM_OS })

        // API key value must NEVER appear anywhere in snapshot text
        val serialized = buildString {
            append(snap.configuredCloudProviders.joinToString())
            snap.disclosures.forEach { append(it.title).append(it.body) }
            snap.activitySignals.forEach { append(it.title).append(it.value).append(it.detail) }
        }
        assertFalse(serialized.contains(fakeSecret))
        assertTrue(snap.configuredCloudProviders.contains("Gemini"))
        assertTrue(snap.localOnlyModeEnabled)
    }

    @Test
    fun returningFromSettings_refreshesLivePermissionsAndServices() {
        val sentinel = PrivacySentinel(context)
        val shadowApp = shadowOf(app)
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val shadowOps = shadowOf(appOps)

        // Before returning from Android Settings: denied / inactive
        shadowApp.denyPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOps.setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            AppOpsManager.MODE_IGNORED
        )
        val before = sentinel.inspect(KairosSettings())
        assertEquals(PermissionState.DENIED, before.permissions.first { it.id == "microphone" }.state)
        assertEquals(PermissionState.SPECIAL_DISABLED, before.permissions.first { it.id == "usage_access" }.state)
        assertEquals(ServiceState.PERMISSION_REQUIRED, before.services.first { it.id == "agent_fgs" }.state)

        // Simulate user granting permissions & starting service in Android Settings then returning (ON_RESUME re-inspect)
        shadowApp.grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOps.setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            AppOpsManager.MODE_ALLOWED
        )
        AgentForegroundService.setRunningForTest(true)
        val after = sentinel.inspect(KairosSettings())
        assertEquals(PermissionState.GRANTED, after.permissions.first { it.id == "microphone" }.state)
        assertEquals(PermissionState.SPECIAL_ENABLED, after.permissions.first { it.id == "usage_access" }.state)
        assertEquals(ServiceState.ACTIVE, after.services.first { it.id == "agent_fgs" }.state)

        // Location stays truthfully NOT_DECLARED
        assertEquals(PermissionState.NOT_DECLARED, after.permissions.first { it.id == "location" }.state)
    }

    @Test
    fun appContainer_wiresStage8EnginesCleanly() {
        val kairosApp = context as? com.kairos.agent.KairosApplication
        if (kairosApp != null) {
            assertNotNull(kairosApp.container.timeArchaeologist)
            assertNotNull(kairosApp.container.privacySentinel)
        }
        val pkgInfo = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        assertNotNull(pkgInfo)
        val intent = PrivacySentinel.buildSettingsIntent(context, com.kairos.agent.intelligence.SettingsDestination.USAGE_ACCESS)
        assertEquals(Settings.ACTION_USAGE_ACCESS_SETTINGS, intent.action)
    }
}
