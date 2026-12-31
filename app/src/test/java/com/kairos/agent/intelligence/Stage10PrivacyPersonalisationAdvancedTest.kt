package com.kairos.agent.intelligence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.core.BackupBundleCodec
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.ui.CoreVisualState
import com.kairos.agent.ui.OverlayContextMode
import com.kairos.agent.ui.OverlayContextResolver
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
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
@Config(sdk = [34])
class Stage10PrivacyPersonalisationAdvancedTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PermissionDriftTracker.invalidateCache()
        LearningEngineStore.invalidateCache()
        DecisionJournalStore.invalidateCache()
        context.getSharedPreferences(PermissionDriftTracker.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(LearningEngineStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(DecisionJournalStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        PermissionDriftTracker.invalidateCache()
        LearningEngineStore.invalidateCache()
        DecisionJournalStore.invalidateCache()
    }

    private fun sampleSnapshot(
        micGranted: Boolean,
        usageEnabled: Boolean,
        localOnly: Boolean,
        checkedAtMs: Long
    ): PrivacySentinelSnapshot = PrivacySentinelSnapshot(
        checkedAtMs = checkedAtMs,
        permissions = listOf(
            PermissionAuditItem(
                id = "mic",
                name = "Microphone",
                manifestPermission = "android.permission.RECORD_AUDIO",
                category = PermissionCategory.SENSORS,
                state = if (micGranted) PermissionState.GRANTED else PermissionState.DENIED,
                whyNeeded = "Voice",
                dependentFeatures = "Voice",
                settingsHint = "App info",
                destination = SettingsDestination.APP_DETAILS,
                isDeclared = true
            ),
            PermissionAuditItem(
                id = "usage",
                name = "Usage Access",
                manifestPermission = "android.permission.PACKAGE_USAGE_STATS",
                category = PermissionCategory.DEVICE_ACCESS,
                state = if (usageEnabled) PermissionState.SPECIAL_ENABLED else PermissionState.SPECIAL_DISABLED,
                whyNeeded = "Time tracking",
                dependentFeatures = "Time Archaeologist",
                settingsHint = "Usage access",
                destination = SettingsDestination.USAGE_ACCESS,
                isDeclared = true
            )
        ),
        services = emptyList(),
        activitySignals = emptyList(),
        disclosures = emptyList(),
        localOnlyModeEnabled = localOnly,
        configuredCloudProviders = emptyList(),
        grantedOrEnabledCount = (if (micGranted) 1 else 0) + (if (usageEnabled) 1 else 0),
        declaredActionableCount = 2,
        activeServicesCount = 0
    )

    @Test
    fun permissionDriftDetectsInitialBaselineAndSensitiveTransitionsAndBackupRoundTrip() {
        val r1 = PermissionDriftTracker.recordSnapshot(
            context,
            sampleSnapshot(micGranted = false, usageEnabled = false, localOnly = true, checkedAtMs = 1_000L)
        )
        assertFalse(r1.isBaselineInitialized)
        assertTrue(r1.newChanges.isEmpty())

        val r2 = PermissionDriftTracker.recordSnapshot(
            context,
            sampleSnapshot(micGranted = true, usageEnabled = true, localOnly = false, checkedAtMs = 2_000L)
        )
        assertTrue(r2.isBaselineInitialized)
        assertEquals(3, r2.newChanges.size)
        assertTrue(r2.newChanges.all { it.unusual })

        val backup = BackupBundleCodec.enrichBackup(context, JSONObject())
        PermissionDriftTracker.invalidateCache()
        context.getSharedPreferences(PermissionDriftTracker.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()

        val restored = BackupBundleCodec.restoreExtensions(context, backup)
        assertTrue("permission drift history" in restored.sectionsRestored)
        assertEquals(3, PermissionDriftTracker.events.value.size)

        PermissionDriftTracker.clearHistory(context)
        assertTrue(PermissionDriftTracker.events.value.isEmpty())
    }

    @Test
    fun personalisationProfilePersistsGatesPromptHintsAndResetsCleanly() {
        LearningEngineStore.updateProfile(context) {
            it.copy(
                explanationLength = ExplanationLength.CONCISE,
                taskBreakdownStyle = TaskBreakdownStyle.MICRO_STEPS,
                reminderTiming = ReminderTiming.EARLY,
                interruptionFrequency = InterruptionFrequency.QUIET,
                studySuggestionStyle = StudySuggestionStyle.DIRECT
            )
        }
        LearningEngineStore.recordCorrection(context, "Style", "Long essay", "Short bullets")

        val hintsOn = LearningEngineStore.buildPromptHints(context)
        assertTrue(hintsOn.contains("concise bullet", ignoreCase = true))
        assertTrue(hintsOn.contains("Short bullets"))

        // Global disable gates prompt hints immediately.
        LearningEngineStore.setLearningEnabled(context, false)
        assertEquals("", LearningEngineStore.buildPromptHints(context))

        // Backup round-trip preserves profile preferences.
        val exported = LearningEngineStore.exportJson(context)
        LearningEngineStore.invalidateCache()
        LearningEngineStore.importJson(context, exported)
        assertFalse(LearningEngineStore.profile.value.learningEnabled)
        assertEquals(ExplanationLength.CONCISE, LearningEngineStore.profile.value.explanationLength)

        LearningEngineStore.resetAll(context)
        assertTrue(LearningEngineStore.patterns.value.isEmpty())
        assertTrue(LearningEngineStore.corrections.value.isEmpty())
        assertTrue(LearningEngineStore.profile.value.learningEnabled)
        assertEquals(ExplanationLength.BALANCED, LearningEngineStore.profile.value.explanationLength)
    }

    @Test
    fun parallelLifeSimulatorProducesTransparentComparisonsAndUncertainties() {
        val report = ParallelLifeSimulator.simulate(
            SimulationInput(
                remainingTopics = 8,
                minutesPerTopic = 45,
                daysUntilDeadline = 4,
                dailyStudyMinutes = 90,
                wakeShiftMinutes = -60,
                missedSessions = 2,
                sessionLengthMinutes = 50,
                revisionStrategy = RevisionStrategy.MIXED
            )
        )
        assertEquals(4, report.scenarios.size)
        val wake = report.scenarios.first { it.id == "wake_shift" }
        val missed = report.scenarios.first { it.id == "missed_sessions" }
        assertTrue(wake.totalAvailableMinutes > missed.totalAvailableMinutes)
        assertEquals(ScenarioFeasibility.AT_RISK, missed.feasibility)
        assertTrue(report.assumptions.isNotEmpty())
        assertTrue(report.uncertainties.any { it.contains("not guaranteed", ignoreCase = true) })
        assertNotNull(report.scenarios.firstOrNull { it.id == report.bestFitScenarioId })
    }

    @Test
    fun conversationBridgeDetectsMalayalamManglishEnglishAndHonorsLocalOnlyMode() = runTest {
        assertEquals(DetectedLanguage.MALAYALAM, ConversationBridgeEngine.detectLanguage("നാളെ നമുക്ക് പഠിക്കാം"))
        assertEquals(DetectedLanguage.MANGLISH, ConversationBridgeEngine.detectLanguage("Naale exam padikkan ready aano?"))
        assertEquals(DetectedLanguage.ENGLISH, ConversationBridgeEngine.detectLanguage("Could you explain Newton's laws?"))
        assertEquals(BridgeIntentCue.STUDY_HELP, ConversationBridgeEngine.detectIntentCue("Naale physics exam explain cheyyamo?"))
        assertEquals(BridgeIntentCue.APOLOGY, ConversationBridgeEngine.detectIntentCue("Sorry for the late reply"))

        val offline = ConversationBridgeEngine.analyzeOffline(
            input = "Naale physics revise cheyyam",
            targetLanguage = BridgeTargetLanguage.ENGLISH,
            tone = BridgeTone.POLITE
        )
        assertNotNull(offline.requiresLiveLlmNote)
        assertTrue(offline.draftOutline.contains("Naale physics revise cheyyam"))

        val blocked = ConversationBridgeEngine.transformWithLlm(
            input = "Hello",
            targetLanguage = BridgeTargetLanguage.MALAYALAM,
            tone = BridgeTone.FORMAL,
            settings = KairosSettings(localOnlyMode = true),
            providerChain = null
        )
        assertFalse(blocked.ok)
        assertFalse(blocked.usedLiveLlm)
        assertEquals("local_only_guard", blocked.providerLabel)
    }

    @Test
    fun decisionJournalSearchAndRetrospectiveComparisonWorkOnResolvedEntries() {
        val e1 = DecisionJournalStore.addDecision(
            context,
            title = "Morning Physics Block",
            expectedOutcome = "Finish optics chapter and practice problems",
            confidencePercent = 80,
            tags = listOf("physics")
        )
        val e2 = DecisionJournalStore.addDecision(
            context,
            title = "Late Night Cramming",
            expectedOutcome = "Complete chemistry revision before midnight",
            confidencePercent = 90,
            tags = listOf("chemistry")
        )
        DecisionJournalStore.recordOutcome(context, e1.id, "Finished optics chapter and practice problems easily")
        DecisionJournalStore.recordOutcome(context, e2.id, "Missed revision completely and slept late")

        assertEquals(1, DecisionJournalStore.search(query = "optics").size)
        assertEquals(2, DecisionJournalStore.search(statusFilter = DecisionStatus.RESOLVED).size)

        val retro = DecisionJournalStore.computeRetrospective()
        assertEquals(2, retro.resolvedCount)
        assertEquals(1, retro.matchedCount)
        assertEquals(1, retro.divergedCount)
        assertEquals(85, retro.avgResolvedConfidencePercent)
    }

    @Test
    fun overlayContextResolverSelectsModesAndQuickActionsAppropriately() {
        assertEquals(OverlayContextMode.RECOVERY, OverlayContextResolver.resolve(coreState = CoreVisualState.THREAT))
        assertEquals(OverlayContextMode.STUDY, OverlayContextResolver.resolve(focusSessionActive = true))
        assertEquals(OverlayContextMode.MISSION, OverlayContextResolver.resolve(activeMissionActive = true))
        assertEquals(OverlayContextMode.MEDIA, OverlayContextResolver.resolve(recentAppPackage = "com.google.android.youtube"))
        assertEquals(OverlayContextMode.FILES, OverlayContextResolver.resolve(recentAppPackage = "com.google.android.apps.docs"))
        assertEquals(OverlayContextMode.GENERAL, OverlayContextResolver.resolve())
        OverlayContextMode.entries.forEach { mode ->
            assertEquals(3, OverlayContextResolver.quickActions(mode).size)
        }
    }
}
