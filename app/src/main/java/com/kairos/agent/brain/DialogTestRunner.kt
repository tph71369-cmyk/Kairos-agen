package com.kairos.agent.brain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class DialogTestResult(
    val id: String,
    val title: String,
    val passed: Boolean,
    val detail: String
)

/**
 * Deterministic Phase 5d Dialog Test Suite runnable from Settings > Advanced > Dialog tests
 * and from JVM unit tests. Uses isolated in-memory managers — never touches real memory DB,
 * contacts, or messaging apps.
 */
class DialogTestRunner {
    private val _results = MutableStateFlow<List<DialogTestResult>>(emptyList())
    val results: StateFlow<List<DialogTestResult>> = _results.asStateFlow()

    suspend fun runAll(): List<DialogTestResult> {
        val list = listOf(
            testA_VoiceMessageCompleteRunsWithoutQuestions(),
            testB_VoiceMessageMissingContentAsksExactlyOneQuestion(),
            testC_DoItWithPendingTaskRunsIt(),
            testD_DoItWithNoPendingTaskSaysNothingPending(),
            testE_TelegramBotInMemoryNeverLeaksIntoWhatsApp(),
            testF_NotThisCancelsPendingTask(),
            testG_TypedFullSentenceFillsSeveralSlots(),
            testH_TwoMatchingContactsCauseExactlyOneQuestion(),
            testI_LoopBreakerTriggersAfterThreeQuestions()
        )
        _results.value = list
        return list
    }

    fun formatReport(items: List<DialogTestResult> = _results.value): String = buildString {
        val pass = items.count { it.passed }
        appendLine("=== KAIROS PHASE 5d DIALOG TESTS ($pass/${items.size} PASS) ===")
        items.forEach { r ->
            appendLine("[${if (r.passed) "PASS" else "FAIL"}] (${r.id}) ${r.title}: ${r.detail}")
        }
    }.trim()

    suspend fun testA_VoiceMessageCompleteRunsWithoutQuestions(): DialogTestResult {
        val mgr = PendingTaskManager()
        val d = mgr.handleInput("send a voice message on whatsapp to hamraz saying hi")
        val ok = d is DialogDecision.Run &&
            d.task.intent == FrameIntent.SEND_VOICE_MESSAGE &&
            d.task.slot("app") == "WhatsApp" &&
            d.task.slot("contact").equals("Hamraz", ignoreCase = true) &&
            d.task.slot("audioMode") == AudioMode.TTS_TEXT.wireName &&
            d.task.slot("text") == "hi" &&
            d.task.questionCount == 0
        return DialogTestResult(
            id = "a",
            title = "Voice msg with text runs (0 questions)",
            passed = ok,
            detail = if (ok) "READY immediately with 0 questions" else "Got $d"
        )
    }

    suspend fun testB_VoiceMessageMissingContentAsksExactlyOneQuestion(): DialogTestResult {
        val mgr = PendingTaskManager()
        val d1 = mgr.handleInput("send a voice message on whatsapp to hamraz")
        val askedOnce = d1 is DialogDecision.Ask &&
            d1.task.questionCount == 1 &&
            d1.task.slot("app") == "WhatsApp" &&
            d1.task.slot("contact").equals("Hamraz", ignoreCase = true) &&
            d1.question.slotKey in setOf("audioMode", "text")
        val d2 = mgr.handleInput("hi this is a test")
        val runsAfterOne = d2 is DialogDecision.Run &&
            d2.task.questionCount == 1 &&
            d2.task.slot("text") == "hi this is a test" &&
            d2.task.slot("audioMode") == AudioMode.TTS_TEXT.wireName
        val ok = askedOnce && runsAfterOne
        return DialogTestResult(
            id = "b",
            title = "Voice msg missing content asks 1 question",
            passed = ok,
            detail = if (ok) "Asked 1 question (${(d1 as DialogDecision.Ask).question.slotKey}), then executed" else "d1=$d1 d2=$d2"
        )
    }

    suspend fun testC_DoItWithPendingTaskRunsIt(): DialogTestResult {
        val mgr = PendingTaskManager()
        mgr.handleInput("send a voice message on whatsapp to hamraz")
        val d = mgr.handleInput("do it")
        val ok = d is DialogDecision.Run &&
            d.task.intent == FrameIntent.SEND_VOICE_MESSAGE &&
            d.task.slot("contact").equals("Hamraz", ignoreCase = true)
        return DialogTestResult(
            id = "c",
            title = "\"do it\" runs pending task",
            passed = ok,
            detail = if (ok) "Bound to pending task and ran" else "Got $d"
        )
    }

    suspend fun testD_DoItWithNoPendingTaskSaysNothingPending(): DialogTestResult {
        val mgr = PendingTaskManager()
        val d = mgr.handleInput("do it")
        val ok = d is DialogDecision.NothingPending &&
            d.replyText.equals("Nothing is pending.", ignoreCase = true)
        return DialogTestResult(
            id = "d",
            title = "\"do it\" with no pending says Nothing is pending",
            passed = ok,
            detail = if (ok) d.replyText else "Got $d"
        )
    }

    suspend fun testE_TelegramBotInMemoryNeverLeaksIntoWhatsApp(): DialogTestResult {
        // Simulate saved Telegram bot fact in memory + strict firewall filter
        val fakeMemory = listOf(
            "movie_bot" to "@my_telegram_movie_bot",
            "telegram_bot" to "@file_share_bot"
        )
        val mgr = PendingTaskManager(
            memoryAliasLookup = { entities, intent ->
                // Firewall check: only facts matching entities in this frame may pass
                val filtered = fakeMemory.filter { (k, v) ->
                    entities.any { e -> k.contains(e, ignoreCase = true) || v.contains(e, ignoreCase = true) }
                }
                if (intent == FrameIntent.SEND_VOICE_MESSAGE) {
                    filtered.toMap()
                } else emptyMap()
            }
        )
        val d = mgr.handleInput("send a voice message on whatsapp to hamraz")
        val leaked = when (d) {
            is DialogDecision.Ask -> d.replyText.contains("telegram", true) ||
                d.replyText.contains("bot", true) ||
                d.question.options.any { it.contains("telegram", true) || it.contains("bot", true) } ||
                d.task.slots.values.any { it.value.contains("bot", true) || it.value.contains("telegram", true) }
            is DialogDecision.Run -> d.task.slots.values.any { it.value.contains("bot", true) || it.value.contains("telegram", true) }
            else -> false
        }
        val ok = !leaked && d is DialogDecision.Ask
        return DialogTestResult(
            id = "e",
            title = "Memory firewall blocks Telegram bot in WhatsApp task",
            passed = ok,
            detail = if (ok) "No Telegram bot leaked into options or slots" else "LEAKED or wrong state: $d"
        )
    }

    suspend fun testF_NotThisCancelsPendingTask(): DialogTestResult {
        val mgr = PendingTaskManager()
        mgr.handleInput("send a voice message on whatsapp to hamraz")
        val d = mgr.handleInput("not this")
        val ok = d is DialogDecision.Cancelled && mgr.pendingTask.value == null
        return DialogTestResult(
            id = "f",
            title = "\"not this\" cancels pending task",
            passed = ok,
            detail = if (ok) "Cancelled and cleared PendingTask" else "Got $d pending=${mgr.pendingTask.value}"
        )
    }

    suspend fun testG_TypedFullSentenceFillsSeveralSlots(): DialogTestResult {
        val mgr = PendingTaskManager()
        val d1 = mgr.handleInput("send a voice message")
        val asked = d1 is DialogDecision.Ask
        // Provide app + contact + content all in one typed sentence answer!
        val d2 = mgr.handleInput("on whatsapp to hamraz saying good morning")
        val ok = asked && d2 is DialogDecision.Run &&
            d2.task.slot("app") == "WhatsApp" &&
            d2.task.slot("contact").equals("Hamraz", ignoreCase = true) &&
            d2.task.slot("text").equals("good morning", ignoreCase = true) &&
            d2.task.slot("audioMode") == AudioMode.TTS_TEXT.wireName
        return DialogTestResult(
            id = "g",
            title = "Full-sentence reply fills multiple slots",
            passed = ok,
            detail = if (ok) "Filled app+contact+text+audioMode in 1 reply" else "d1=$d1 d2=$d2"
        )
    }

    suspend fun testH_TwoMatchingContactsCauseExactlyOneQuestion(): DialogTestResult {
        val mgr = PendingTaskManager(
            contactLookup = { q ->
                if (q.equals("hamraz", ignoreCase = true)) {
                    listOf(
                        ContactCandidate("Hamraz Work", "+919000000001"),
                        ContactCandidate("Hamraz Home", "+919000000002")
                    )
                } else emptyList()
            }
        )
        val d1 = mgr.handleInput("send a voice message on whatsapp to hamraz saying hi")
        val askedDisambig = d1 is DialogDecision.Ask &&
            d1.question.slotKey == "contact" &&
            d1.question.options.containsAll(listOf("Hamraz Work", "Hamraz Home")) &&
            d1.task.questionCount == 1
        val d2 = mgr.handleInput("Hamraz Work", isAnswerChip = true)
        val ok = askedDisambig && d2 is DialogDecision.Run &&
            d2.task.slot("contact") == "Hamraz Work" &&
            d2.task.slot("phone") == "+919000000001" &&
            d2.task.questionCount == 1
        return DialogTestResult(
            id = "h",
            title = "Two matching contacts ask 1 disambiguation question",
            passed = ok,
            detail = if (ok) "Asked once with 2 options, then resolved phone" else "d1=$d1 d2=$d2"
        )
    }

    suspend fun testI_LoopBreakerTriggersAfterThreeQuestions(): DialogTestResult {
        val mgr = PendingTaskManager()
        val task = PendingTask(
            intent = FrameIntent.SEND_VOICE_MESSAGE,
            state = PendingState.COLLECTING,
            originalText = "send a voice message",
            slots = mapOf("contact" to SlotValue("Hamraz", SlotSource.USER_TEXT)),
            questionCount = 3,
            askedSlotCounts = mapOf("app" to 1, "audioMode" to 1, "text" to 1)
        )
        val breaksAtThree = mgr.shouldBreakLoop(task, "newSlot")
        val breaksOnRepeat = mgr.shouldBreakLoop(
            task.copy(questionCount = 1, askedSlotCounts = mapOf("contact" to 1)),
            "contact"
        )
        // Also verify end-to-end 3-question cap stops asking
        val e2e = PendingTaskManager()
        val r1 = e2e.handleInput("send a voice message") // asks app (Q1)
        val r2 = e2e.handleInput("Type the text") // non-app answer to test loop breaker
        val r3 = e2e.handleInput("still unsure")
        val r4 = e2e.handleInput("maybe")
        val neverOver3 = listOf(r1, r2, r3, r4).filterIsInstance<DialogDecision.Ask>().size <= 3
        val ok = breaksAtThree && breaksOnRepeat && neverOver3
        return DialogTestResult(
            id = "i",
            title = "Loop breaker triggers after 3 questions / repeat slot",
            passed = ok,
            detail = if (ok) "Breaks on Q>=3 and repeated slot (asks=${listOf(r1, r2, r3, r4).count { it is DialogDecision.Ask }})" else "breaksAtThree=$breaksAtThree breaksOnRepeat=$breaksOnRepeat neverOver3=$neverOver3"
        )
    }
}
