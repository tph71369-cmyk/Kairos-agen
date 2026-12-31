package com.kairos.agent.brain

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DialogAndSlotFillingTest {

    @Test
    fun dialogTestRunner_allNineCasesPass() = runBlocking {
        val runner = DialogTestRunner()
        val results = runner.runAll()
        assertEquals(9, results.size)
        val report = runner.formatReport(results)
        assertTrue("Expected all 9 dialog tests to pass:\n$report", results.all { it.passed })
        assertTrue(report.contains("9/9 PASS"))
    }

    @Test
    fun questionTemplates_provideBothEnglishAndMalayalamWording() {
        val qMode = QuestionTemplates.forMissingSlot(FrameIntent.SEND_VOICE_MESSAGE, "audioMode")
        assertTrue(qMode.promptFor("en").isNotBlank())
        assertTrue(qMode.promptFor("ml").isNotBlank())
        assertTrue(qMode.options.size in 2..4)
        assertEquals("q_send_voice_message_audioMode", qMode.id)

        val qContact = QuestionTemplates.forMissingSlot(
            intent = FrameIntent.SEND_MESSAGE,
            slotKey = "contact",
            contactCandidates = listOf(
                ContactCandidate("Hamraz K", "111"),
                ContactCandidate("Hamraz M", "222")
            )
        )
        assertEquals(2, qContact.options.size)
        assertTrue(qContact.promptFor("en").contains("Multiple contacts", ignoreCase = true))
        assertTrue(qContact.promptFor("ml").isNotBlank())
    }

    @Test
    fun singleContactMatch_autoFillsWithoutAsking() = runBlocking {
        val mgr = PendingTaskManager(
            contactLookup = { query ->
                if (query.contains("hamraz", ignoreCase = true)) {
                    listOf(ContactCandidate("Hamraz Ali", "+910000000001"))
                } else emptyList()
            }
        )
        val d = mgr.handleInput("send a voice message on whatsapp to hamraz saying hello")
        assertTrue("Expected Run without asking, got $d", d is DialogDecision.Run)
        val task = (d as DialogDecision.Run).task
        assertEquals(0, task.questionCount)
        assertEquals("Hamraz Ali", task.slot("contact"))
        assertEquals(SlotSource.CONTACT_LOOKUP, task.slots["contact"]?.source)
    }

    @Test
    fun pendingTask_summaryAndTraceMetadataFormatCorrectly() {
        val task = PendingTask(
            intent = FrameIntent.SEND_VOICE_MESSAGE,
            state = PendingState.READY,
            language = "en",
            originalText = "send a voice message on whatsapp to hamraz saying hi this is a test",
            slots = mapOf(
                "app" to SlotValue("WhatsApp", SlotSource.USER_TEXT),
                "contact" to SlotValue("Hamraz", SlotSource.CONTACT_LOOKUP),
                "audioMode" to SlotValue(AudioMode.TTS_TEXT.wireName, SlotSource.ANSWER),
                "text" to SlotValue("hi this is a test", SlotSource.ANSWER)
            )
        )
        val summary = task.summaryLine()
        assertTrue(summary.contains("Send voice message"))
        assertTrue(summary.contains("WhatsApp"))
        assertTrue(summary.contains("Hamraz"))
        assertTrue(summary.contains("hi this is a test"))

        assertEquals("send_voice_message [READY]", task.frameTraceSummary())
        val slotsTrace = task.slotsTraceSummary()
        assertTrue(slotsTrace.contains("app=WhatsApp (user_text)"))
        assertTrue(slotsTrace.contains("contact=Hamraz (contact_lookup)"))

        val spec = task.toTaskSpec()
        assertEquals(1, spec.subgoals.size)
        assertFalse(spec.subgoals.first().successCriterion.isBlank())

        val assumptionEn = QuestionTemplates.assumptionLine(task)
        assertEquals("Sending to Hamraz on WhatsApp, say stop to cancel", assumptionEn)

        val assumptionMl = QuestionTemplates.assumptionLine(task.copy(language = "ml"))
        assertTrue(assumptionMl.contains("WhatsApp"))
        assertTrue(assumptionMl.contains("Hamraz"))
    }

    @Test
    fun tryAgainRetriesLastFailedTask_andControlPhrasesAskBeforeSending() = runBlocking {
        val mgr = PendingTaskManager(
            contactLookup = { q ->
                if (q.contains("hamraz", ignoreCase = true)) {
                    listOf(ContactCandidate("Hamraz Ali", "+910000000001"))
                } else emptyList()
            }
        )

        // 1. Failed task retried via "try again" keeps the exact same slots
        val failed = PendingTask(
            intent = FrameIntent.SEND_VOICE_MESSAGE,
            state = PendingState.EXECUTING,
            originalText = "send good evening as voice message to hamraz in whatsapp",
            slots = mapOf(
                "app" to SlotValue("WhatsApp", SlotSource.USER_TEXT),
                "contact" to SlotValue("Hamraz Ali", SlotSource.CONTACT_LOOKUP),
                "audioMode" to SlotValue(AudioMode.TTS_TEXT.wireName, SlotSource.USER_TEXT),
                "text" to SlotValue("good evening", SlotSource.USER_TEXT)
            )
        )
        mgr.recordFailedTask(failed)
        val retryDecision = mgr.handleInput("try again")
        assertTrue("Expected Run retry, got $retryDecision", retryDecision is DialogDecision.Run)
        val retried = (retryDecision as DialogDecision.Run).task
        assertEquals("Hamraz Ali", retried.slot("contact"))
        assertEquals("good evening", retried.slot("text"))
        assertEquals("WhatsApp", retried.slot("app"))

        // 2. Unquoted control phrase asks for literal confirmation
        val askLiteral = mgr.handleInput("send try again to hamraz in WhatsApp")
        assertTrue("Expected Ask literal confirmation, got $askLiteral", askLiteral is DialogDecision.Ask)
        assertTrue((askLiteral as DialogDecision.Ask).replyText.contains("literally", ignoreCase = true))
        mgr.cancelTask()

        // 3. Quoted control phrase proceeds directly with allowLiteral=true
        val quoted = mgr.handleInput("send \"try again\" to hamraz in WhatsApp")
        assertTrue("Expected Run for quoted control phrase, got $quoted", quoted is DialogDecision.Run)
        assertEquals("try again", (quoted as DialogDecision.Run).task.slot("text"))
        assertEquals("true", quoted.task.slot("allowLiteral"))
    }

    @Test
    fun multilingualVoiceAndTextParser_extractsBodyContactAndAppAcrossEightPhrasings() = runBlocking {
        // 1. EN body-first before "as voice message"
        val s1 = PendingTaskManager.extractMultiSlots(
            "send good Evening as voice message to hamraz in WhatsApp",
            FrameIntent.SEND_VOICE_MESSAGE
        )
        assertEquals("WhatsApp", s1["app"])
        assertEquals("Hamraz", s1["contact"])
        assertEquals("good Evening", s1["text"])

        // 2. EN long body before "to <contact> in WhatsApp as voice message"
        val s2 = PendingTaskManager.extractMultiSlots(
            "send who are you explain about Kairos to hamraz in WhatsApp as voice message",
            FrameIntent.SEND_VOICE_MESSAGE
        )
        assertEquals("WhatsApp", s2["app"])
        assertEquals("Hamraz", s2["contact"])
        assertEquals("who are you explain about Kairos", s2["text"])

        // 3. EN "saying" phrasing
        val s3 = PendingTaskManager.extractMultiSlots(
            "send a voice message on telegram to Rahul saying I reached home",
            FrameIntent.SEND_VOICE_MESSAGE
        )
        assertEquals("Telegram", s3["app"])
        assertEquals("Rahul", s3["contact"])
        assertEquals("I reached home", s3["text"])

        // 4. EN missing body -> text must stay absent so dialog asks "What should the voice message say?"
        val s4 = PendingTaskManager.extractMultiSlots(
            "send voice message to hamraz on whatsapp",
            FrameIntent.SEND_VOICE_MESSAGE
        )
        assertEquals("WhatsApp", s4["app"])
        assertEquals("Hamraz", s4["contact"])
        assertTrue(s4["text"].isNullOrBlank())

        // 5. EN "that" content cue
        val s5 = PendingTaskManager.extractMultiSlots(
            "send a voice note to Amma on WhatsApp that dinner is ready",
            FrameIntent.SEND_VOICE_MESSAGE
        )
        assertEquals("Amma", s5["contact"])
        assertEquals("dinner is ready", s5["text"])

        // 6. Manglish voice message
        val s6 = PendingTaskManager.extractMultiSlots(
            "hamraz nu good morning ennu voice message ayakku whatsapp il",
            FrameIntent.SEND_VOICE_MESSAGE
        )
        assertEquals("WhatsApp", s6["app"])
        assertEquals("Hamraz", s6["contact"])
        assertEquals("good morning", s6["text"])

        // 7. Manglish without "ennu"
        val s7 = PendingTaskManager.extractMultiSlots(
            "Rahul kku njan vannu voice message ayakku whatsapp il",
            FrameIntent.SEND_VOICE_MESSAGE
        )
        assertEquals("WhatsApp", s7["app"])
        assertEquals("Rahul", s7["contact"])
        assertEquals("njan vannu", s7["text"])

        // 8. Malayalam voice message
        val s8 = PendingTaskManager.extractMultiSlots(
            "ഹംറാസിന് സുപ്രഭാതം വോയ്സ് മെസ്സേജ് വാട്ട്‌സ്ആപ്പിൽ അയയ്ക്കുക",
            FrameIntent.SEND_VOICE_MESSAGE
        )
        assertEquals("WhatsApp", s8["app"])
        assertTrue("Expected non-blank Malayalam text, got $s8", !s8["text"].isNullOrBlank())
        assertTrue("Expected non-blank Malayalam contact, got $s8", !s8["contact"].isNullOrBlank())
    }
}
