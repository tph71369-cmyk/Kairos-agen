package com.kairos.agent

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.brain.AgentAction
import com.kairos.agent.brain.Persona
import com.kairos.agent.brain.ToolCategory
import com.kairos.agent.brain.ToolExecResult
import com.kairos.agent.brain.ToolMetadataCatalog
import com.kairos.agent.brain.ToolRiskLevel
import com.kairos.agent.brain.VoiceMacroStore
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.BackupBundleCodec
import com.kairos.agent.core.ConversationContextManager
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.core.PersonalIntelligenceState
import com.kairos.agent.core.PersonaStyle
import com.kairos.agent.core.UsageAccessHelper
import com.kairos.agent.proactive.AutonomyRuleEngine
import com.kairos.agent.skills.AllowedAppCatalog
import com.kairos.agent.skills.MedicationRoutineConfig
import com.kairos.agent.skills.MedicationRoutineStore
import com.kairos.agent.skills.NightShieldConfig
import com.kairos.agent.skills.NightShieldManager
import com.kairos.agent.skills.PersonalMovieProtocol
import com.kairos.agent.skills.PlannedTaskItem
import com.kairos.agent.skills.TomorrowPlan
import com.kairos.agent.skills.TomorrowPlanStore
import com.kairos.agent.skills.WebsitePolicyStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage1AndAllowedAppPickerTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        listOf(
            "kairos_website_policy",
            "kairos_night_shield",
            "kairos_tomorrow_plan",
            "kairos_personal_movie_protocol",
            "kairos_medication_routine",
            "kairos_autonomy_engine",
            "kairos_voice_macros",
            "kairos_conversation_context"
        ).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        WebsitePolicyStore.invalidateCache()
        NightShieldManager.invalidateCache()
        PersonalMovieProtocol.invalidateCache()
        AutonomyRuleEngine.invalidateCache()
    }

    @Test
    fun defaultAssistantNameIsOrin_andCustomSavedNameIsPreserved() {
        assertEquals("ORIN", AgentConfig.DEFAULT_ASSISTANT_NAME)
        assertEquals("ORIN", KairosSettings().effectiveAssistantName())
        assertEquals("Atlas", KairosSettings(assistantName = "Atlas").effectiveAssistantName())
        assertEquals("ORIN", KairosSettings(assistantName = "   ").effectiveAssistantName())

        val defaultPrompt = Persona.chatSystemPrompt(PersonaStyle.CONCISE, "en")
        val customPrompt = Persona.chatSystemPrompt(PersonaStyle.CONCISE, "en", assistantName = "Atlas")
        assertTrue(defaultPrompt.contains("ORIN"))
        assertTrue(customPrompt.contains("Atlas"))
    }

    @Test
    fun usageAccessHelper_exposesExplanationAndSettingsIntent() {
        assertTrue(UsageAccessHelper.EXPLANATION.contains("Optional"))
        assertEquals(
            Settings.ACTION_USAGE_ACCESS_SETTINGS,
            UsageAccessHelper.buildSettingsIntent().action
        )
    }

    @Test
    fun toolMetadataCatalog_exposesRiskLevelsAndTimeoutProtection() = runBlocking {
        val smsSpec = ToolMetadataCatalog.specFor("send_sms")
        assertEquals(ToolCategory.COMMUNICATION, smsSpec.category)
        assertEquals(ToolRiskLevel.HIGH, smsSpec.risk)

        val memSpec = ToolMetadataCatalog.specFor("save_memory")
        assertEquals(ToolCategory.MEMORY, memSpec.category)
        assertEquals(ToolRiskLevel.LOW, memSpec.risk)
        assertTrue(memSpec.supportsIdempotency)

        assertTrue(ToolMetadataCatalog.allSpecs().size >= 50)

        val okRes = ToolMetadataCatalog.runWithMetadata(AgentAction(tool = "done", summary = "ok")) {
            ToolExecResult(true, "completed", isTerminal = true)
        }
        assertTrue(okRes.result.ok)
        assertFalse(okRes.timedOut)

        val timeoutRes = ToolMetadataCatalog.runWithMetadata(AgentAction(tool = "done")) {
            delay(5_000L)
            ToolExecResult(true, "late")
        }
        assertTrue(timeoutRes.timedOut)
        assertFalse(timeoutRes.result.ok)
    }

    @Test
    fun backupBundleCodec_v2RoundTripPreservesAllOmittedStores() {
        val today = PersonalMovieProtocol.dateKey()
        WebsitePolicyStore.addDomain(context, "ncert.nic.in", isAllowlist = true, label = "NCERT")
        NightShieldManager.saveConfig(context, NightShieldConfig(enabled = true, startHour = 22, startMinute = 15, endHour = 6, endMinute = 0))
        TomorrowPlanStore.save(
            context,
            TomorrowPlan(
                dateKey = "2026-12-31",
                tasks = listOf(PlannedTaskItem(title = "Revise Electrostatics")),
                wakeAlarmHour = 5,
                wakeAlarmMinute = 30
            )
        )
        PersonalMovieProtocol.confirmForDate(context, today, "archive.org", "com.dv.adm", "org.videolan.vlc")
        PersonalMovieProtocol.addAllowedPackages(context, listOf("idm.internet.download.manager", "is.xyz.mpv"))
        MedicationRoutineStore.save(context, MedicationRoutineConfig(enabled = true, morningHour = 7, morningMinute = 15))
        AutonomyRuleEngine.load(context)
        AutonomyRuleEngine.toggleRule(context, "r_batt", enabled = false)
        VoiceMacroStore(context).addOrUpdate("focus lab", listOf("wifi on"))
        ConversationContextManager(context).recordUserTurn("Explain Ohm's law")

        val exported = BackupBundleCodec.enrichBackup(context, JSONObject())
        assertEquals(BackupBundleCodec.FORMAT_NAME, exported.getString("format"))
        assertEquals(BackupBundleCodec.CURRENT_VERSION, exported.getInt("version"))

        // Clear all prefs to simulate fresh install restore
        setUp()
        val summary = BackupBundleCodec.restoreExtensions(context, exported)
        assertEquals(2, summary.formatVersion)
        assertTrue(summary.sectionsRestored.contains("website policy"))
        assertTrue(summary.sectionsRestored.contains("night shield"))
        assertTrue(summary.sectionsRestored.contains("tomorrow plan"))
        assertTrue(summary.sectionsRestored.contains("movie protocol"))
        assertTrue(summary.sectionsRestored.contains("medication routine"))
        assertTrue(summary.sectionsRestored.contains("autonomy rules"))
        assertTrue(summary.sectionsRestored.contains("voice macros"))
        assertTrue(summary.sectionsRestored.contains("conversation history"))

        assertTrue(WebsitePolicyStore.load(context).allowlist.any { it.domain == "ncert.nic.in" })
        assertEquals(22, NightShieldManager.loadConfig(context).startHour)
        assertEquals("Revise Electrostatics", TomorrowPlanStore.load(context).tasks.first().title)
        val restoredMovie = PersonalMovieProtocol.load(context)
        assertEquals("com.dv.adm", restoredMovie.selectedDownloaderPackage)
        assertTrue(restoredMovie.additionalAllowedPackages.contains("idm.internet.download.manager"))
        assertTrue(restoredMovie.additionalAllowedPackages.contains("is.xyz.mpv"))
        assertTrue(MedicationRoutineStore.load(context).enabled)
        assertFalse(AutonomyRuleEngine.rules.value.first { it.id == "r_batt" }.enabled)
        assertEquals("focus lab", VoiceMacroStore(context).findMatch("focus lab")?.triggerPhrase)
        assertEquals("Explain Ohm's law", ConversationContextManager(context).getRecentTurns().first().content)
    }

    @Test
    fun backupBundleCodec_v1WithoutExtensionKeysRestoresGracefully() {
        WebsitePolicyStore.addDomain(context, "khanacademy.org", isAllowlist = true, label = "Khan")
        val legacyV1 = JSONObject()
            .put("format", "kairos-full-backup")
            .put("version", 1)
            .put("settings", JSONObject().put("assistant_name", "CustomBot"))

        val summary = BackupBundleCodec.restoreExtensions(context, legacyV1)
        assertEquals(1, summary.formatVersion)
        assertTrue(summary.sectionsRestored.isEmpty())
        assertTrue(WebsitePolicyStore.load(context).allowlist.any { it.domain == "khanacademy.org" })
    }

    @Test
    fun personalIntelligenceState_reflectsLiveStores() {
        WebsitePolicyStore.addDomain(context, "nptel.ac.in", isAllowlist = true, label = "NPTEL")
        TomorrowPlanStore.save(
            context,
            TomorrowPlan(
                dateKey = TomorrowPlanStore.tomorrowKey(),
                tasks = listOf(
                    PlannedTaskItem(title = "Task A", completed = true),
                    PlannedTaskItem(title = "Task B", completed = false)
                )
            )
        )
        MedicationRoutineStore.save(context, MedicationRoutineConfig(enabled = true))

        val snap = PersonalIntelligenceState.refresh(context, assistantName = "ORIN")
        assertEquals("ORIN", snap.effectiveAssistantName)
        assertTrue(snap.allowlistCount >= 1)
        assertEquals(2, snap.tomorrowTaskCount)
        assertEquals(1, snap.tomorrowCompletedCount)
        assertTrue(snap.medicationRoutineEnabled)
    }

    @Test
    fun allowedAppCatalog_formatsKnownDownloadersAndMediaPlayers() {
        assertEquals("1DM", AllowedAppCatalog.fallbackReadableName("idm.internet.download.manager"))
        assertEquals("1DM+", AllowedAppCatalog.fallbackReadableName("idm.internet.download.manager.plus"))
        assertEquals("ADM", AllowedAppCatalog.fallbackReadableName("com.dv.adm"))
        assertEquals("VLC", AllowedAppCatalog.fallbackReadableName("org.videolan.vlc"))
        assertEquals("Download Manager", AllowedAppCatalog.inferCategoryHint("com.dv.adm"))
        assertEquals("Download Manager", AllowedAppCatalog.inferCategoryHint("idm.internet.download.manager"))
        assertEquals("Media Player", AllowedAppCatalog.inferCategoryHint("org.videolan.vlc"))
        assertEquals("Media Player", AllowedAppCatalog.inferCategoryHint("com.mxtech.videoplayer.ad"))
    }

    @Test
    fun movieAllowance_addRemoveDeduplicatePreserveLegacyAndRespectStreamingBlock() {
        // Simulate legacy manually saved state without additionalAllowedPackages
        val legacyJson = JSONObject()
            .put("selectedDownloadDomain", "archive.org")
            .put("selectedDownloaderPackage", "com.custom.legacy.downloader")
            .put("vlcPackage", "org.videolan.vlc")
            .put("confirmedForDate", PersonalMovieProtocol.dateKey())
            .put("downloadManagerAllowed", true)
            .put("vlcPlaybackAllowed", true)
        context.getSharedPreferences("kairos_personal_movie_protocol", Context.MODE_PRIVATE)
            .edit().putString("movie_state_v1", legacyJson.toString()).commit()
        PersonalMovieProtocol.invalidateCache()

        val initial = PersonalMovieProtocol.load(context)
        assertTrue(initial.allAllowedPackages().contains("com.custom.legacy.downloader"))
        assertTrue(initial.allAllowedPackages().contains("org.videolan.vlc"))

        // Add multiple apps including duplicate and forbidden streaming service
        val (addedCount, _) = PersonalMovieProtocol.addAllowedPackages(
            context,
            listOf(
                "IDM.INTERNET.DOWNLOAD.MANAGER",
                "com.dv.adm",
                "org.videolan.vlc", // duplicate
                "com.netflix.mediaclient", // forbidden streaming
                "in.startv.hotstar" // forbidden streaming
            )
        )
        assertEquals(2, addedCount)

        // Force reload from SharedPreferences to verify persistence
        PersonalMovieProtocol.invalidateCache()
        val afterAdd = PersonalMovieProtocol.load(context)
        val all = afterAdd.allAllowedPackages()
        assertEquals(4, all.size)
        assertTrue(all.contains("com.custom.legacy.downloader"))
        assertTrue(all.contains("org.videolan.vlc"))
        assertTrue(all.contains("idm.internet.download.manager"))
        assertTrue(all.contains("com.dv.adm"))
        assertFalse(all.contains("com.netflix.mediaclient"))

        // Confirming for date preserves additional allowed apps
        PersonalMovieProtocol.confirmForDate(
            context,
            PersonalMovieProtocol.dateKey(),
            "archive.org",
            afterAdd.selectedDownloaderPackage,
            afterAdd.vlcPackage
        )
        assertEquals(4, PersonalMovieProtocol.load(context).allAllowedPackages().size)

        // Policy enforcement still allows configured non-streaming apps and blocks streaming apps
        assertTrue(PersonalMovieProtocol.isPackageAllowedByMovieProtocol(context, "idm.internet.download.manager"))
        assertFalse(PersonalMovieProtocol.isPackageAllowedByMovieProtocol(context, "com.netflix.mediaclient"))

        // Remove VLC and ensure reload does NOT resurrect default org.videolan.vlc
        PersonalMovieProtocol.removeAllowedPackage(context, "org.videolan.vlc")
        PersonalMovieProtocol.invalidateCache()
        val afterRemove = PersonalMovieProtocol.load(context)
        assertFalse(afterRemove.allAllowedPackages().contains("org.videolan.vlc"))
        assertEquals("", afterRemove.vlcPackage)
        assertEquals(3, afterRemove.allAllowedPackages().size)

        // Readable fallback preserved even for legacy/uninstalled packages
        val legacyDisplay = AllowedAppCatalog.resolveAppDisplay(context, "com.custom.legacy.downloader")
        assertEquals("Downloader", legacyDisplay.label)
        assertEquals("Download Manager", legacyDisplay.categoryHint)
    }
}
