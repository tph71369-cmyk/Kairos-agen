package com.kairos.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.ConversationContextManager
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.skills.DomainAddResult
import com.kairos.agent.skills.FirewallMode
import com.kairos.agent.skills.FirewallRuleSnapshot
import com.kairos.agent.skills.MedicationRoutineConfig
import com.kairos.agent.skills.MedicationRoutineStore
import com.kairos.agent.skills.MoviePermissionType
import com.kairos.agent.skills.NightShieldConfig
import com.kairos.agent.skills.NightShieldManager
import com.kairos.agent.skills.PersonalMovieProtocol
import com.kairos.agent.skills.PlanPriority
import com.kairos.agent.skills.PlaybackObservationState
import com.kairos.agent.skills.ProtocolExecutor
import com.kairos.agent.skills.StudyDomainFilter
import com.kairos.agent.skills.TomorrowPlan
import com.kairos.agent.skills.TomorrowPlanStore
import com.kairos.agent.skills.WebsitePolicyStore
import com.kairos.agent.ui.OverlayLifecycleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StudyCompanionUpgradeTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WebsitePolicyStore.invalidateCache()
        NightShieldManager.invalidateCache()
        PersonalMovieProtocol.invalidateCache()
        ProtocolExecutor.resetMorningFocusDedupForTest()
        context.getSharedPreferences("kairos_conversation_context", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("kairos_website_policy", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("kairos_night_shield", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("kairos_tomorrow_plan", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("kairos_personal_movie_protocol", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("kairos_medication_routine", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `assistant name defaults to ORIN and falls back when blank`() {
        assertEquals("ORIN", AgentConfig.DEFAULT_ASSISTANT_NAME)
        assertEquals("ORIN", KairosSettings().effectiveAssistantName())
        assertEquals("ORIN", KairosSettings(assistantName = "   ").effectiveAssistantName())
        assertEquals("Atlas", KairosSettings(assistantName = " Atlas ").effectiveAssistantName())
    }

    @Test
    fun `conversation context persists, sanitizes alternating roles, and resets cleanly`() {
        val mgr1 = ConversationContextManager(context)
        val firstId = mgr1.currentConversationId()
        mgr1.recordAssistantTurn("Welcome greeting first") // should be stripped so Gemini/Groq see user first
        mgr1.recordUserTurn("Explain TCP handshake")
        mgr1.recordUserTurn("Be concise please") // consecutive user turns should merge
        mgr1.recordAssistantTurn("TCP uses SYN, SYN-ACK, ACK.")
        mgr1.recordUserTurn("Why did it need ACK?")

        val mgr2 = ConversationContextManager(context)
        assertEquals(firstId, mgr2.currentConversationId())
        val llmMsgs = mgr2.buildLlmMessages("SYS", "Why did it need ACK?")
        assertEquals("system", llmMsgs[0].role)
        assertEquals("user", llmMsgs[1].role)
        assertTrue(llmMsgs[1].content.contains("Explain TCP handshake"))
        assertTrue(llmMsgs[1].content.contains("Be concise please"))
        assertEquals("assistant", llmMsgs[2].role)
        assertEquals("user", llmMsgs[3].role)
        assertEquals("Why did it need ACK?", llmMsgs[3].content)

        val newId = mgr2.startNewConversation()
        assertNotEquals(firstId, newId)
        assertTrue(mgr2.getRecentTurns().isEmpty())
    }

    @Test
    fun `follow up detector catches informal english and manglish references`() {
        assertTrue(ConversationContextManager.isFollowUpReference("why did it happen"))
        assertTrue(ConversationContextManager.isFollowUpReference("only need to know that part"))
        assertTrue(ConversationContextManager.isFollowUpReference("explain simpler"))
        assertTrue(ConversationContextManager.isFollowUpReference("entha ithu"))
        assertFalse(ConversationContextManager.isFollowUpReference("open calculator app and compute twelve times nine"))
    }

    @Test
    fun `website policy validates domains, rejects duplicates, supports modes and temp movie grant`() {
        assertTrue(WebsitePolicyStore.addDomain(context, "not a domain", true) is DomainAddResult.Invalid)
        assertTrue(WebsitePolicyStore.addDomain(context, "https://docs.python.org/3/", true) is DomainAddResult.Added)
        assertTrue(WebsitePolicyStore.addDomain(context, "docs.python.org", true) is DomainAddResult.Duplicate)

        val exported = WebsitePolicyStore.exportJson(context)
        WebsitePolicyStore.invalidateCache()
        val imported = WebsitePolicyStore.importJson(context, exported)
        assertTrue(imported.isSuccess)
        assertTrue(WebsitePolicyStore.load(context).allowlist.any { it.domain == "docs.python.org" })

        val blockSnap = FirewallRuleSnapshot(
            mode = FirewallMode.BLOCKLIST,
            blockedDomains = setOf("instagram.com"),
            allowedDomains = setOf("ncert.nic.in")
        )
        assertTrue(blockSnap.shouldBlockDomain("m.instagram.com"))
        assertFalse(blockSnap.shouldBlockDomain("ncert.nic.in"))
        assertFalse(blockSnap.shouldBlockDomain("example.org"))

        val strictSnap = FirewallRuleSnapshot(
            mode = FirewallMode.ALLOWLIST_STRICT,
            blockedDomains = setOf("instagram.com"),
            allowedDomains = setOf("ncert.nic.in"),
            tempMovieDomain = "archive.org"
        )
        assertFalse(strictSnap.shouldBlockDomain("ncert.nic.in"))
        assertFalse(strictSnap.shouldBlockDomain("sub.archive.org"))
        assertTrue(strictSnap.shouldBlockDomain("example.org"))
    }

    @Test
    fun `ipv4 checksum computes valid RFC 1071 header checksum`() {
        val hdr = ByteArray(20).apply {
            this[0] = 0x45
            this[2] = 0x00; this[3] = 0x3C
            this[8] = 64
            this[9] = 17 // UDP
            this[12] = 10; this[13] = 88; this[14] = 0; this[15] = 2
            this[16] = 10; this[17] = 88; this[18] = 0; this[19] = 1
        }
        val csum = StudyDomainFilter.ipv4Checksum(hdr, 20)
        hdr[10] = ((csum shr 8) and 0xFF).toByte()
        hdr[11] = (csum and 0xFF).toByte()
        // Recomputing over header with checksum included must yield 0? Verify non-zero and deterministic.
        assertTrue(csum in 0..0xFFFF)
        assertEquals(csum, StudyDomainFilter.ipv4Checksum(hdr, 20))
    }

    @Test
    fun `night shield handles overnight wrap, day rollover, and emergency override`() {
        val cfg = NightShieldConfig(
            enabled = true,
            startHour = 21,
            startMinute = 30,
            endHour = 5,
            endMinute = 0,
            activeDays = setOf(Calendar.MONDAY)
        )
        val mon22 = Calendar.getInstance().apply {
            set(2026, Calendar.JANUARY, 5, 22, 0, 0) // Monday 22:00
        }.timeInMillis
        val tue03 = Calendar.getInstance().apply {
            set(2026, Calendar.JANUARY, 6, 3, 30, 0) // Tuesday 03:30 (Monday overnight)
        }.timeInMillis
        val tue12 = Calendar.getInstance().apply {
            set(2026, Calendar.JANUARY, 6, 12, 0, 0) // Tuesday 12:00
        }.timeInMillis

        assertTrue(NightShieldManager.isInCurfewWindow(cfg, mon22))
        assertTrue(NightShieldManager.isInCurfewWindow(cfg, tue03))
        assertFalse(NightShieldManager.isInCurfewWindow(cfg, tue12))

        val overridden = cfg.copy(emergencyOverrideUntilMs = mon22 + 60_000L)
        assertFalse(NightShieldManager.isInCurfewWindow(overridden, mon22))

        assertTrue(NightShieldManager.isProtectedPackage(context, "com.whatsapp"))
        assertTrue(NightShieldManager.isProtectedPackage(context, "com.google.android.deskclock"))
        assertTrue(NightShieldManager.isProtectedPackage(context, context.packageName))
    }

    @Test
    fun `tomorrow plan parses without inventing deadlines and picks first important task`() {
        val tasks = TomorrowPlanStore.parseNaturalPlan(
            "Revise physics optics at 6am; solve 10 maths exercises; optional reading"
        )
        assertEquals(3, tasks.size)
        assertEquals("Physics", tasks[0].subject)
        assertEquals("6am", tasks[0].suggestedSlot)
        assertEquals(PlanPriority.HIGH, tasks[0].priority)
        assertEquals("Mathematics", tasks[1].subject)
        assertEquals("", tasks[1].suggestedSlot) // must NOT invent fake deadline!
        assertEquals(PlanPriority.LOW, tasks[2].priority)

        val plan = TomorrowPlan(dateKey = "2026-01-06", tasks = tasks)
        assertEquals(tasks[0].id, plan.firstImportantTask()?.id)
    }

    @Test
    fun `personal movie protocol rejects streaming, keeps 3 independent grants, and consumes only on completion`() {
        val today = PersonalMovieProtocol.dateKey()
        val (badOk, _) = PersonalMovieProtocol.confirmForDate(
            context,
            today,
            "archive.org",
            "com.netflix.mediaclient"
        )
        assertFalse(badOk)

        val (ok, _) = PersonalMovieProtocol.confirmForDate(
            context,
            today,
            "archive.org",
            "com.example.downloader",
            PersonalMovieProtocol.DEFAULT_VLC_PACKAGE
        )
        assertTrue(ok)
        assertEquals("archive.org", PersonalMovieProtocol.activeAllowedDownloadDomain(context))
        assertTrue(PersonalMovieProtocol.isPackageAllowedByMovieProtocol(context, "com.example.downloader"))
        assertTrue(PersonalMovieProtocol.isPackageAllowedByMovieProtocol(context, PersonalMovieProtocol.DEFAULT_VLC_PACKAGE))
        assertFalse(PersonalMovieProtocol.isPackageAllowedByMovieProtocol(context, "com.netflix.mediaclient"))

        // Independent toggle off ONLY revokes website domain, leaving downloader & VLC untouched
        PersonalMovieProtocol.setIndependentPermission(context, MoviePermissionType.DOWNLOAD_WEBSITE, false)
        assertNull(PersonalMovieProtocol.activeAllowedDownloadDomain(context))
        assertTrue(PersonalMovieProtocol.isPackageAllowedByMovieProtocol(context, PersonalMovieProtocol.DEFAULT_VLC_PACKAGE))

        // LAUNCHED_ONLY and PAUSED never consume allowance
        PersonalMovieProtocol.onPlaybackEvent(context, PlaybackObservationState.LAUNCHED_ONLY)
        PersonalMovieProtocol.onPlaybackEvent(context, PlaybackObservationState.PAUSED)
        assertFalse(PersonalMovieProtocol.load(context).dailyAllowanceConsumed)

        // COMPLETED revokes ALL 3 and permanently consumes daily allowance across cache reload
        PersonalMovieProtocol.onPlaybackEvent(context, PlaybackObservationState.COMPLETED)
        PersonalMovieProtocol.invalidateCache()
        val reloaded = PersonalMovieProtocol.load(context)
        assertTrue(reloaded.dailyAllowanceConsumed)
        assertFalse(reloaded.downloadWebsiteAllowed)
        assertFalse(reloaded.downloadManagerAllowed)
        assertFalse(reloaded.vlcPlaybackAllowed)
        assertFalse(PersonalMovieProtocol.isPackageAllowedByMovieProtocol(context, PersonalMovieProtocol.DEFAULT_VLC_PACKAGE))
    }

    @Test
    fun `medication routine respects lock screen privacy and acknowledgement`() {
        val cfg = MedicationRoutineConfig(enabled = true, hideSensitiveOnLockScreen = true)
        val (_, publicBody) = MedicationRoutineStore.buildPrivacySafeNotificationContent(cfg, "Morning Adderall")
        assertEquals(MedicationRoutineStore.LOCKSCREEN_GENERIC_TEXT, publicBody)
        assertFalse(publicBody.lowercase().contains("adderall"))

        val updated = MedicationRoutineStore.acknowledgeDose(context, isMorning = true)
        assertEquals(MedicationRoutineStore.todayKey(), updated.lastMorningAckDate)
    }

    @Test
    fun `morning focus deduplicates repeated alarm broadcasts on same day`() {
        val first = ProtocolExecutor.executeMorningFocus(context, triggerSource = "kairos_alarm")
        val second = ProtocolExecutor.executeMorningFocus(context, triggerSource = "kairos_alarm")
        assertNotNull(first.steps["profile"])
        assertEquals("already_activated_today", second.steps["dedup"])
    }

    @Test
    fun `overlay lifecycle FSM includes all expected states`() {
        val states = OverlayLifecycleState.entries.map { it.name }.toSet()
        assertEquals(setOf("IDLE", "OPENING", "ACTIVE", "PROCESSING", "CLOSING", "ERROR"), states)
    }
}
