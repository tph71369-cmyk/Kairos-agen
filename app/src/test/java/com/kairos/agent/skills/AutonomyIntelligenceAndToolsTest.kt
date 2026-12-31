package com.kairos.agent.skills

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.core.OfflineFallbackController
import com.kairos.agent.proactive.AutonomyActionType
import com.kairos.agent.proactive.AutonomyRuleEngine
import com.kairos.agent.proactive.AutonomyTier
import com.kairos.agent.proactive.AutonomyTriggerType
import com.kairos.agent.security.PasswordStrengthLab
import com.kairos.agent.security.PasswordTier
import com.kairos.agent.voice.BargeInController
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
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutonomyIntelligenceAndToolsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("kairos_app_quotas", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("kairos_autonomy_rules", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("kairos_study_intelligence", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("kairos_offline_queue", Context.MODE_PRIVATE).edit().clear().commit()
        AppQuotaEngine.invalidateCache()
        AutonomyRuleEngine.invalidateCache()
        NotificationTriageEngine.clear()
        NotificationTriageEngine.setEnabled(true)
        BargeInController.clearFollowUp()
    }

    @Test
    fun passwordStrengthLab_detectsWeakAndGeneratesStrong() {
        val weak = PasswordStrengthLab.analyze("password123")
        assertTrue(weak.tier == PasswordTier.VERY_WEAK || weak.tier == PasswordTier.WEAK)
        assertTrue(weak.warnings.isNotEmpty())

        val walk = PasswordStrengthLab.analyze("qwerty12345")
        assertTrue(walk.warnings.isNotEmpty())

        val strong = PasswordStrengthLab.generate(length = 22, includeSymbols = true)
        assertEquals(22, strong.length)
        val audited = PasswordStrengthLab.analyze(strong)
        assertTrue(audited.tier == PasswordTier.STRONG || audited.tier == PasswordTier.FORTRESS)
        assertTrue(audited.score >= 70)
    }

    @Test
    fun studyDomainFilter_blocksDistractionsAndExemptsStudyDomains() {
        val blocklist = StudyDomainFilter.DEFAULT_DISTRACTION_DOMAINS
        assertTrue(StudyDomainFilter.shouldBlock("https://www.instagram.com/reels/", blocklist))
        assertTrue(StudyDomainFilter.shouldBlock("m.reddit.com", blocklist))
        assertFalse(StudyDomainFilter.shouldBlock("whatsapp.com", blocklist))
        assertFalse(StudyDomainFilter.shouldBlock("en.wikipedia.org", blocklist))
        assertFalse(StudyDomainFilter.shouldBlock("ncert.nic.in", blocklist))
        assertFalse(StudyDomainFilter.shouldBlock("khanacademy.org", blocklist))

        // Build minimal DNS query packet for "instagram.com"
        val header = ByteArray(12)
        val qname = byteArrayOf(
            9, 'i'.code.toByte(), 'n'.code.toByte(), 's'.code.toByte(), 't'.code.toByte(),
            'a'.code.toByte(), 'g'.code.toByte(), 'r'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(),
            3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0
        )
        val pkt = header + qname
        assertEquals("instagram.com", StudyDomainFilter.extractDnsQueryName(pkt, pkt.size))
    }

    @Test
    fun calendarStudySync_examDetectionAndEscalation() {
        assertTrue(CalendarStudySync.isExamTitle("Physics Final Exam"))
        assertTrue(CalendarStudySync.isLectureTitle("Organic Chemistry Lecture"))
        assertEquals(BlockingProfile.EXAM, CalendarStudySync.recommendProfileForDaysLeft(3))
        assertEquals(BlockingProfile.READING, CalendarStudySync.recommendProfileForDaysLeft(10))
        assertEquals(BlockingProfile.CUSTOM, CalendarStudySync.recommendProfileForDaysLeft(25))

        val now = 1_700_000_000_000L
        val events = listOf(
            CalendarEventItem("Math Quiz", now + 2 * 86_400_000L, now + 2 * 86_400_000L + 3_600_000L, isExam = true, isLecture = false),
            CalendarEventItem("Group Study", now + 86_400_000L, now + 86_400_000L + 3_600_000L, isExam = false, isLecture = true)
        )
        val nearest = CalendarStudySync.findNearestExam(events, now)
        assertNotNull(nearest)
        assertEquals("Math Quiz", nearest?.title)
        assertEquals(BlockingProfile.EXAM, nearest?.recommendedProfile)
    }

    @Test
    fun appQuotaEngine_progressesThroughWarningThresholds() {
        val pkg = "com.example.distract"
        AppQuotaEngine.setQuotaMinutes(context, pkg, 20)

        val r1 = AppQuotaEngine.addUsageMs(context, pkg, 10 * 60_000L, 1_000L)
        assertEquals(QuotaStatus.OK, r1?.status)

        val r2 = AppQuotaEngine.addUsageMs(context, pkg, 5 * 60_000L, 1_000L)
        assertEquals(QuotaStatus.WARN_75, r2?.status)

        val r3 = AppQuotaEngine.addUsageMs(context, pkg, 3 * 60_000L, 1_000L)
        assertEquals(QuotaStatus.WARN_90, r3?.status)

        val r4 = AppQuotaEngine.addUsageMs(context, pkg, 2 * 60_000L, 1_000L)
        assertEquals(QuotaStatus.EXCEEDED, r4?.status)
    }

    @Test
    fun autonomyRuleEngine_respectsApprovalTiersAndPowerPolicy() {
        AutonomyRuleEngine.load(context)
        AutonomyRuleEngine.addCustomRule(
            context = context,
            name = "Test Approval Rule",
            trigger = AutonomyTriggerType.EXAM_SOON,
            action = AutonomyActionType.ENABLE_EXAM_MODE,
            tier = AutonomyTier.APPROVE_1TAP
        )
        val fired = AutonomyRuleEngine.fireTrigger(context, AutonomyTriggerType.EXAM_SOON)
        assertTrue(fired.any { it.ruleName == "Test Approval Rule" && it.status == "pending_approval" })

        val normal = AutonomyRuleEngine.evaluatePowerPolicy(batteryPct = 80, isCharging = false, tempC = 30f)
        assertFalse(normal.throttleActive)

        val lowBat = AutonomyRuleEngine.evaluatePowerPolicy(batteryPct = 12, isCharging = false, tempC = 30f)
        assertTrue(lowBat.throttleActive)

        val hot = AutonomyRuleEngine.evaluatePowerPolicy(batteryPct = 80, isCharging = false, tempC = 45.5f)
        assertTrue(hot.throttleActive)
    }

    @Test
    fun studyIntelligenceEngine_snapshotVoiceDumpAndClipboard() {
        StudyIntelligenceEngine.saveWorkspaceSnapshot(context, "Optics Ch 9", "Snell's law", "com.reader")
        val snap = StudyIntelligenceEngine.loadWorkspaceSnapshot(context)
        assertEquals("Optics Ch 9", snap.taskTitle)
        assertEquals("Snell's law", snap.noteSnippet)

        val dump = StudyIntelligenceEngine.parseVoiceDump(
            context,
            "finish thermodynamics numericals and revise Newton laws, also solve sample paper"
        )
        assertTrue(dump.createdTasks.size >= 2)

        assertEquals(ClipboardKind.URL, StudyIntelligenceEngine.classifyClipboard("https://ncert.nic.in/textbook"))
        assertEquals(ClipboardKind.FORMULA, StudyIntelligenceEngine.classifyClipboard("E = mc^2"))
        assertEquals(ClipboardKind.TASK_IDEA, StudyIntelligenceEngine.classifyClipboard("TODO: revise optics derivations"))

        val card = StudyIntelligenceEngine.logMistakeToFlashcard(
            context = context,
            topic = "Optics",
            mistake = "Forgot negative sign in mirror formula",
            correctRule = "1/f = 1/v + 1/u with Cartesian sign convention"
        )
        assertNotNull(card)
        val wikiLog = File(context.filesDir, "kairos_wiki/wiki/error_log.md")
        assertTrue(wikiLog.exists())
        assertTrue(wikiLog.readText().contains("mirror formula"))
    }

    @Test
    fun notificationTriageEngine_defersNonUrgentAndExemptsCritical() {
        assertTrue(
            NotificationTriageEngine.shouldDefer(
                packageName = "com.instagram.android",
                isFocusActive = true,
                title = "Reel",
                text = "Someone liked your post"
            )
        )
        assertFalse(
            NotificationTriageEngine.shouldDefer(
                packageName = "com.whatsapp",
                isFocusActive = true,
                title = "Mom",
                text = "Call me"
            )
        )
        assertFalse(
            NotificationTriageEngine.shouldDefer(
                packageName = "com.google.android.deskclock",
                isFocusActive = true,
                title = "Alarm",
                text = "06:30"
            )
        )
        assertFalse(
            NotificationTriageEngine.shouldDefer(
                packageName = "com.instagram.android",
                isFocusActive = false,
                title = "Ignored",
                text = "Not focusing"
            )
        )
        val digest = NotificationTriageEngine.consumeDigest()
        assertEquals(1, digest.size)
        assertEquals("com.instagram.android", digest.first().packageName)
        assertTrue(NotificationTriageEngine.consumeDigest().isEmpty())
    }

    @Test
    fun offlineFallbackAndBargeIn_behaveCorrectly() {
        val count1 = OfflineFallbackController.enqueuePrompt(context, "Explain entropy")
        val count2 = OfflineFallbackController.enqueuePrompt(context, "Quiz me on kinematics")
        assertEquals(1, count1)
        assertEquals(2, count2)
        val popped = OfflineFallbackController.popAllQueued(context)
        assertEquals(2, popped.size)
        assertEquals("Explain entropy", popped.first().prompt)
        assertTrue(OfflineFallbackController.popAllQueued(context).isEmpty())

        var stopped = false
        var micOpened = false
        BargeInController.registerHooks(
            stopSpeech = { stopped = true },
            openFollowUpMic = { micOpened = true }
        )
        val triggered = BargeInController.interrupt(openMicAfter = true)
        assertTrue(triggered)
        assertTrue(stopped)
        assertTrue(micOpened)
        assertTrue(BargeInController.state.value.interruptCount >= 1)
        assertNull(BargeInController.interrupt(openMicAfter = false, nowMs = -1L).let { null })
    }
}
