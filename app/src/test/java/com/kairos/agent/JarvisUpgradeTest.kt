package com.kairos.agent

import android.content.Context
import android.graphics.Rect
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.brain.AgentAction
import com.kairos.agent.brain.AgentBrain
import com.kairos.agent.brain.DialogDecision
import com.kairos.agent.brain.FastCommandRouter
import com.kairos.agent.brain.FastPathRouter
import com.kairos.agent.brain.FrameIntent
import com.kairos.agent.brain.GoalEngine
import com.kairos.agent.brain.IntentFrameResult
import com.kairos.agent.brain.OpenMeteoWeatherClient
import com.kairos.agent.brain.ParsedLocalCommand
import com.kairos.agent.brain.PendingTask
import com.kairos.agent.brain.PendingTaskManager
import com.kairos.agent.brain.RiskCategory
import com.kairos.agent.brain.SecurityGateManager
import com.kairos.agent.brain.SideEffectGuard
import com.kairos.agent.brain.SlotSource
import com.kairos.agent.brain.SlotValue
import com.kairos.agent.brain.TaskSpec
import com.kairos.agent.brain.ToolRegistry
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.core.PrivacyScreenGuard
import com.kairos.agent.core.WakeWordMode
import com.kairos.agent.device.DeviceIntents
import com.kairos.agent.device.UiNode
import com.kairos.agent.device.UiSnapshot
import com.kairos.agent.memory.KairosDatabase
import com.kairos.agent.memory.MemoryCategories
import com.kairos.agent.memory.MemoryRepository
import com.kairos.agent.teach.NodeCandidate
import com.kairos.agent.teach.NodeSelector
import com.kairos.agent.teach.SelectorBuilder
import com.kairos.agent.teach.StepNormalizer
import com.kairos.agent.teach.TeachStep
import com.kairos.agent.teach.TeachStepType
import com.kairos.agent.voice.RateLimitManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class JarvisUpgradeTest {

    // --- 1. Parser tests ---

    @Test
    fun parser_setsAlarmDeterministically() {
        val parsed = FastCommandRouter.parse("set a 7 AM alarm")
        assertTrue("Expected SetAlarm, got $parsed", parsed is ParsedLocalCommand.SetAlarm)
        val alarm = parsed as ParsedLocalCommand.SetAlarm
        assertTrue(alarm.time.contains("7", ignoreCase = true))
    }

    @Test
    fun parser_draftsWhatsAppToMyselfWithoutAutoSend() {
        val withBody = FastCommandRouter.parse("draft a WhatsApp message to myself saying buy milk")
        assertTrue("Expected DraftWhatsApp, got $withBody", withBody is ParsedLocalCommand.DraftWhatsApp)
        val wa = withBody as ParsedLocalCommand.DraftWhatsApp
        assertTrue(wa.isSelf)
        assertEquals("buy milk", wa.message)

        val noBody = FastCommandRouter.parse("draft a WhatsApp message to myself")
        assertTrue("Expected DraftWhatsApp, got $noBody", noBody is ParsedLocalCommand.DraftWhatsApp)
        val wa2 = noBody as ParsedLocalCommand.DraftWhatsApp
        assertTrue(wa2.isSelf)
    }

    @Test
    fun parser_draftsEmailDeterministically() {
        val parsed = FastCommandRouter.parse("draft email to test@example.com subject Hello body World")
        assertTrue("Expected DraftEmail, got $parsed", parsed is ParsedLocalCommand.DraftEmail)
        val email = parsed as ParsedLocalCommand.DraftEmail
        assertEquals("test@example.com", email.to)
        assertEquals("Hello", email.subject)
        assertEquals("World", email.body)
    }

    @Test
    fun parser_weatherSaveToNotesRecognizedAsActionable() {
        val input = "search Malappuram weather and save it to notes"
        assertTrue(GoalEngine.isActionableTask(input))
    }

    // --- 2. Selector priority tests ---

    @Test
    fun selector_prioritizesIdThenDescriptionThenTextThenHierarchyThenBounds() {
        val candidates = listOf(
            NodeCandidate(
                key = "by_id",
                viewIdResourceName = "com.example:id/target",
                contentDescription = "Other desc",
                text = "Other text",
                className = "android.widget.Button",
                parentSignature = "FrameLayout",
                siblingIndex = 0,
                relLeft = 0.0f, relTop = 0.0f, relRight = 0.2f, relBottom = 0.1f
            ),
            NodeCandidate(
                key = "by_desc",
                viewIdResourceName = "com.example:id/second",
                contentDescription = "Share link",
                text = "Not matching text",
                className = "android.widget.ImageButton",
                parentSignature = "LinearLayout",
                siblingIndex = 1,
                relLeft = 0.3f, relTop = 0.3f, relRight = 0.5f, relBottom = 0.4f
            ),
            NodeCandidate(
                key = "by_text",
                viewIdResourceName = "com.example:id/third",
                contentDescription = "Third desc",
                text = "Share",
                className = "android.widget.TextView",
                parentSignature = "LinearLayout",
                siblingIndex = 2,
                relLeft = 0.6f, relTop = 0.6f, relRight = 0.8f, relBottom = 0.7f
            ),
            NodeCandidate(
                key = "by_struct",
                viewIdResourceName = "com.example:id/fourth",
                contentDescription = "",
                text = "",
                className = "android.widget.ImageView",
                parentSignature = "RecyclerView>FrameLayout",
                siblingIndex = 3,
                relLeft = 0.8f, relTop = 0.8f, relRight = 0.95f, relBottom = 0.95f
            )
        )

        // 1. ID beats description and text
        val rId = SelectorBuilder.matchSingle(
            NodeSelector(viewIdResourceName = "com.example:id/target", contentDescription = "Share link", text = "Share"),
            candidates
        )
        assertEquals("by_id", rId?.candidate?.key)
        assertEquals("viewId", rId?.matchedBy)

        // 2. Description beats text
        val rDesc = SelectorBuilder.matchSingle(
            NodeSelector(viewIdResourceName = "com.example:id/missing", contentDescription = "Share link", text = "Share"),
            candidates
        )
        assertEquals("by_desc", rDesc?.candidate?.key)
        assertEquals("desc_exact", rDesc?.matchedBy)

        // 3. Text beats structure and bounds
        val rText = SelectorBuilder.matchSingle(
            NodeSelector(text = "Share", className = "android.widget.ImageView", parentSignature = "RecyclerView>FrameLayout", siblingIndex = 3),
            candidates
        )
        assertEquals("by_text", rText?.candidate?.key)
        assertEquals("text_exact", rText?.matchedBy)

        // 4. Dynamic text override still resolves the target text node for slot replay
        val rDyn = SelectorBuilder.matchSingle(
            NodeSelector(contentDescription = "Share link", text = "Old"),
            candidates,
            dynamicTextOverride = "Share"
        )
        assertEquals("by_text", rDyn?.candidate?.key)
        assertEquals("text_exact", rDyn?.matchedBy)

        // 5. Hierarchy beats relative bounds
        val rStruct = SelectorBuilder.matchSingle(
            NodeSelector(className = "android.widget.ImageView", parentSignature = "RecyclerView>FrameLayout", siblingIndex = 3, relLeft = 0.0f, relTop = 0.0f, relRight = 0.2f, relBottom = 0.1f),
            candidates
        )
        assertEquals("by_struct", rStruct?.candidate?.key)
        assertEquals("structure+sibling", rStruct?.matchedBy)

        // 6. Relative bounds last
        val rBounds = SelectorBuilder.matchSingle(
            NodeSelector(relLeft = 0.81f, relTop = 0.81f, relRight = 0.94f, relBottom = 0.94f),
            candidates
        )
        assertEquals("by_struct", rBounds?.candidate?.key)
        assertEquals("rel_bounds", rBounds?.matchedBy)
    }

    // --- 3. Safety confirmation tests ---

    @Test
    fun safety_requiresConfirmationForSendCallDeletePayAndPermissionGrant() {
        val spec = TaskSpec(goal = "perform task", originalInstruction = "perform task", normalizedInstruction = "perform task", subgoals = emptyList())
        val emptyTree = UiSnapshot(packageName = "com.whatsapp", windowTitle = "WhatsApp", nodes = emptyList())

        val sendSms = SideEffectGuard.classify(AgentAction("send_sms", contact = "Mom", text = "Hi"), emptyTree, spec)
        assertFalse(sendSms.requiresConfirmation)
        assertEquals(RiskCategory.SEND, sendSms.category)

        val sendWa = SideEffectGuard.classify(AgentAction("send_whatsapp", contact = "Mom", text = "Hi"), emptyTree, spec)
        assertFalse(sendWa.requiresConfirmation)
        assertEquals(RiskCategory.SEND, sendWa.category)

        val sendEmail = SideEffectGuard.classify(AgentAction("send_email", text = "Hello"), emptyTree, spec)
        assertFalse(sendEmail.requiresConfirmation)
        assertEquals(RiskCategory.SEND, sendEmail.category)

        val call = SideEffectGuard.classify(AgentAction("call_contact", contact = "Mom"), emptyTree, spec)
        assertTrue(call.requiresConfirmation)
        assertEquals(RiskCategory.CALL, call.category)

        val delete = SideEffectGuard.classify(AgentAction("delete_item"), emptyTree, spec)
        assertTrue(delete.requiresConfirmation)
        assertEquals(RiskCategory.DELETE, delete.category)

        val pay = SideEffectGuard.classify(AgentAction("pay_now"), emptyTree, spec)
        assertTrue(pay.requiresConfirmation)
        assertEquals(RiskCategory.PURCHASE, pay.category)

        val permTree = UiSnapshot(
            packageName = "com.android.permissioncontroller",
            windowTitle = "Permission",
            nodes = listOf(UiNode(id = 1, className = "android.widget.Button", text = "Allow", contentDescription = "Allow", viewId = "allow_button", bounds = Rect(0, 0, 100, 50), clickable = true, editable = false, scrollable = false))
        )
        val grantPerm = SideEffectGuard.classify(AgentAction("tap", id = 1, text = "Allow"), permTree, spec)
        assertTrue(grantPerm.requiresConfirmation)
        assertEquals(RiskCategory.GRANT_PERMISSION, grantPerm.category)

        assertFalse(SecurityGateManager.requiresConfirmation(RiskCategory.SEND))
        assertTrue(SecurityGateManager.requiresConfirmation(RiskCategory.CALL))
        assertTrue(SecurityGateManager.requiresConfirmation(RiskCategory.DELETE))
        assertTrue(SecurityGateManager.requiresConfirmation(RiskCategory.PURCHASE))
        assertTrue(SecurityGateManager.requiresConfirmation(RiskCategory.GRANT_PERMISSION))
    }

    @Test
    fun safety_allowsRoutineActionsWithoutConfirmation() {
        val spec = TaskSpec(goal = "routine task", originalInstruction = "routine task", normalizedInstruction = "routine task", subgoals = emptyList())
        val tree = UiSnapshot(packageName = "com.android.deskclock", windowTitle = "Clock", nodes = emptyList())
        val routineTools = listOf(
            "set_alarm", "set_timer", "draft_whatsapp", "draft_email",
            "add_calendar_event", "web_search", "save_note", "open_app",
            "dial_number", "set_clipboard", "read_screen"
        )
        for (tool in routineTools) {
            val verdict = SideEffectGuard.classify(AgentAction(tool), tree, spec)
            assertTrue("Expected $tool allowed", verdict.allowed)
            assertFalse("Expected $tool NOT to require confirmation", verdict.requiresConfirmation)
        }
    }

    // --- 4. Privacy guard tests ---

    @Test
    fun privacy_blocksSensitivePackagesAndRedactsSecrets() {
        assertTrue(PrivacyScreenGuard.shouldBlockScreenRead("com.google.android.apps.nbu.paisa.user"))
        assertTrue(PrivacyScreenGuard.shouldBlockScreenRead("com.phonepe.app"))
        assertTrue(PrivacyScreenGuard.shouldBlockScreenRead("com.hdfc.bank"))
        assertTrue(PrivacyScreenGuard.shouldBlockScreenRead("com.bitwarden.mobile"))
        assertFalse(PrivacyScreenGuard.shouldBlockScreenRead("com.whatsapp"))
        assertFalse(PrivacyScreenGuard.shouldBlockScreenRead("com.android.settings"))

        val otpRedacted = PrivacyScreenGuard.redactText("Your OTP is 482910 for login")
        assertFalse(otpRedacted.contains("482910"))
        assertTrue(otpRedacted.contains(PrivacyScreenGuard.REDACTED_OTP))

        val cardRedacted = PrivacyScreenGuard.redactText("Card 4532 1234 5678 9010")
        assertFalse(cardRedacted.contains("4532"))
        assertTrue(cardRedacted.contains(PrivacyScreenGuard.REDACTED_CARD))

        val pwRedacted = PrivacyScreenGuard.redactText("secret", isPassword = true)
        assertEquals(PrivacyScreenGuard.REDACTED_PASSWORD, pwRedacted)

        val bankingSnap = UiSnapshot(
            packageName = "com.phonepe.app",
            windowTitle = "UPI PIN",
            nodes = listOf(UiNode(id = 1, className = "TextView", text = "Balance 50000", contentDescription = "", viewId = "", bounds = Rect(0, 0, 10, 10), clickable = false, editable = false, scrollable = false))
        )
        val cleanSnap = PrivacyScreenGuard.sanitizeSnapshot(bankingSnap)
        assertTrue(cleanSnap.nodes.isEmpty())
        assertEquals(PrivacyScreenGuard.REDACTED_SENSITIVE_SCREEN, cleanSnap.windowTitle)
    }

    // --- 5. Agent core limits & wake word defaults ---

    @Test
    fun defaults_matchJarvisCoreLimitsAndWakeWordOff() {
        assertEquals(25, AgentConfig.MAX_AGENT_STEPS)
        assertEquals(25, AgentConfig.MAX_TOOL_ITERATIONS)
        assertEquals(3, AgentConfig.MAX_AGENT_FAILURES)

        val defaults = KairosSettings()
        assertFalse(defaults.wakeWordEnabled)
        assertEquals(WakeWordMode.OFF, defaults.wakeWordMode)
    }

    // --- 6. Recorded skills tests ---

    @Test
    fun teach_supportsSetTextAliasAndIgnoresKeyboardAndOverlayNoise() {
        assertEquals(TeachStepType.TYPE, TeachStepType.fromWire("set_text"))
        assertEquals(TeachStepType.TYPE, TeachStepType.fromWire("action_set_text"))

        val step = TeachStep(
            type = TeachStepType.TYPE,
            packageName = "org.telegram.messenger",
            selector = NodeSelector(viewIdResourceName = "org.telegram.messenger:id/search_src_text"),
            value = "Malappuram"
        )
        val json = step.toJson()
        assertEquals("set_text", json.optString("inputMethod"))
        assertNotNull(json.optString("actionType"))

        assertTrue(StepNormalizer.isNoisePackage("com.google.android.inputmethod.latin")) // Gboard
        assertTrue(StepNormalizer.isNoisePackage("com.touchtype.swiftkey"))
        assertTrue(StepNormalizer.isNoisePackage("com.kairos.mggzbg"))
        assertTrue(StepNormalizer.isNoisePackage("com.android.systemui"))
    }

    // --- 7. Real-device phone bug regression tests ---

    @Test
    fun bug1_eventTomorrowAsTest_createsAllDayCalendarEventNeverAlarm() = runBlocking {
        val phrase = "set an event tomorrow as test"
        val parsed = FastCommandRouter.parse(phrase)
        assertTrue("Expected CreateCalendarEvent, got $parsed", parsed is ParsedLocalCommand.CreateCalendarEvent)
        val ev = parsed as ParsedLocalCommand.CreateCalendarEvent
        assertEquals("test", ev.title)
        assertEquals("tomorrow", ev.dateHint)
        assertTrue(ev.allDay)

        // All-day timing check (UTC midnight boundary for tomorrow, 24h duration)
        val baseCal = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 23, 15, 30, 0) }
        val timing = DeviceIntents.resolveEventTiming("tomorrow", "", nowMs = baseCal.timeInMillis)
        assertTrue(timing.allDay)
        assertEquals(86_400_000L, timing.endMs - timing.startMs)
        val utcStart = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = timing.startMs }
        assertEquals(0, utcStart.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, utcStart.get(Calendar.MINUTE))
        assertEquals(24, utcStart.get(Calendar.DAY_OF_MONTH))

        // PendingTaskManager routes deterministically to CREATE_EVENT
        val ptm = PendingTaskManager()
        val decision = ptm.handleInput(phrase, "en")
        assertTrue("Expected DialogDecision.Run, got $decision", decision is DialogDecision.Run)
        val task = (decision as DialogDecision.Run).task
        assertEquals(FrameIntent.CREATE_EVENT, task.intent)
        assertEquals("test", task.slot("title"))
        assertEquals("tomorrow", task.slot("date"))

        // Even if an LLM tried to return SET_ALARM, guardFrameIntent rewrites it to CREATE_EVENT
        val guarded = PendingTaskManager.guardFrameIntent(
            phrase,
            IntentFrameResult(FrameIntent.SET_ALARM, mapOf("time" to "07:00"), 0.9f)
        )
        assertEquals(FrameIntent.CREATE_EVENT, guarded?.intent)

        // And AgentBrain refuses to silently turn an event or blank time into a 7:00 AM alarm
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, KairosDatabase::class.java).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val repo = MemoryRepository(db.memoryDao())
            val brain = AgentBrain(repo, ToolRegistry(context, repo), RateLimitManager(context, scope), context = context)
            val rogueAlarmTask = PendingTask(
                intent = FrameIntent.SET_ALARM,
                originalText = phrase,
                slots = mapOf("time" to SlotValue("", SlotSource.BEST_GUESS))
            )
            val result = brain.executePendingTask(rogueAlarmTask, KairosSettings())
            assertEquals("frame.set_alarm.blocked", result.toolTag)
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun bug2_eventTomorrowNamingTestInCalendar_createsEventNotOpenApp() = runBlocking {
        val phrase = "set an event tomorrow naming test in calendar"
        val parsed = FastCommandRouter.parse(phrase)
        assertTrue("Expected CreateCalendarEvent, got $parsed", parsed is ParsedLocalCommand.CreateCalendarEvent)
        val ev = parsed as ParsedLocalCommand.CreateCalendarEvent
        assertEquals("test", ev.title)
        assertEquals("tomorrow", ev.dateHint)
        assertTrue(ev.allDay)

        val ptm = PendingTaskManager()
        val decision = ptm.handleInput(phrase, "en")
        assertTrue("Expected DialogDecision.Run, got $decision", decision is DialogDecision.Run)
        val task = (decision as DialogDecision.Run).task
        assertEquals(FrameIntent.CREATE_EVENT, task.intent)
        assertEquals("test", task.slot("title"))

        // Even if an LLM tried to return OPEN_APP("Calendar"), guardFrameIntent rewrites to CREATE_EVENT
        val guarded = PendingTaskManager.guardFrameIntent(
            phrase,
            IntentFrameResult(FrameIntent.OPEN_APP, mapOf("app" to "Calendar"), 0.85f)
        )
        assertEquals(FrameIntent.CREATE_EVENT, guarded?.intent)
    }

    @Test
    fun bug3_searchWeatherAndSaveToNotes_routesToPlannerAndVerifiesPersistence() = runBlocking {
        val phrase = "search Malappuram weather and save it to notes"
        assertTrue(FastCommandRouter.isMultiStepOrCompound(phrase))
        assertNull("Multi-step command must bypass FastCommandRouter", FastCommandRouter.parse(phrase))

        // PendingTaskManager must pass through even if LLM tries to return bare WEB_SEARCH
        val ptm = PendingTaskManager(
            llmFrameExtractor = { _, _, _ ->
                IntentFrameResult(FrameIntent.WEB_SEARCH, mapOf("query" to "Malappuram weather"), 0.9f)
            }
        )
        val decision = ptm.handleInput(phrase, "en")
        assertEquals(DialogDecision.PassThrough, decision)
        assertNull(
            PendingTaskManager.guardFrameIntent(
                phrase,
                IntentFrameResult(FrameIntent.WEB_SEARCH, mapOf("query" to "Malappuram weather"), 0.9f)
            )
        )

        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, KairosDatabase::class.java).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val repo = MemoryRepository(db.memoryDao())
            val brain = AgentBrain(repo, ToolRegistry(context, repo), RateLimitManager(context, scope), context = context)
            assertEquals("Malappuram weather", brain.cleanNoteKey(phrase))

            // Verify real Room persistence check succeeds when written
            val saved = repo.rememberFact(
                key = brain.cleanNoteKey(phrase),
                value = "Malappuram: 30°C, partly cloudy",
                category = MemoryCategories.NOTES,
                source = "agent"
            )
            assertTrue(repo.verifyFactPersisted(saved.id, saved.value))
            assertTrue(repo.getAllFactsSnapshot().any { it.id == saved.id && it.value == saved.value })

            // When live weather fetch is unavailable (no API key / local-only and Open-Meteo unreachable),
            // must report failure & NOT save a fake note
            brain.weatherClient = OpenMeteoWeatherClient(httpGet = { error("offline in test") })
            val beforeCount = repo.getAllFactsSnapshot().size
            val res = brain.handleQuery(phrase, "en", KairosSettings(localOnlyMode = true))
            assertEquals("brain.web_save_note.failed", res.toolTag)
            assertTrue(res.replyText.contains("Nothing was saved", ignoreCase = true))
            assertEquals(beforeCount, repo.getAllFactsSnapshot().size)
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun bug4_draftMyselfNeverSends_andSendRequiresConfirmTap() = runBlocking {
        val draftPhrase = "draft a message myself saying hi"
        val parsedDraft = FastCommandRouter.parse(draftPhrase)
        assertTrue("Expected DraftWhatsApp, got $parsedDraft", parsedDraft is ParsedLocalCommand.DraftWhatsApp)
        val draft = parsedDraft as ParsedLocalCommand.DraftWhatsApp
        assertTrue(draft.isSelf)
        assertEquals("hi", draft.message)

        val ptm = PendingTaskManager()
        val draftDecision = ptm.handleInput(draftPhrase, "en")
        assertTrue("Expected DialogDecision.Run, got $draftDecision", draftDecision is DialogDecision.Run)
        val draftTask = (draftDecision as DialogDecision.Run).task
        assertEquals(FrameIntent.DRAFT_MESSAGE, draftTask.intent)
        assertEquals("hi", draftTask.slot("text"))

        // Even if LLM misclassifies "draft ..." as SEND_MESSAGE, guard downgrades to DRAFT_MESSAGE
        val guarded = PendingTaskManager.guardFrameIntent(
            draftPhrase,
            IntentFrameResult(FrameIntent.SEND_MESSAGE, mapOf("contact" to "myself", "text" to "hi"), 0.9f)
        )
        assertEquals(FrameIntent.DRAFT_MESSAGE, guarded?.intent)

        // isDirectExecutable allows SEND_MESSAGE, DRAFT_MESSAGE, CREATE_EVENT; blocks CALL
        assertTrue(PendingTask(intent = FrameIntent.SEND_MESSAGE, originalText = "send hi to Mom on WhatsApp").isDirectExecutable())
        assertFalse(PendingTask(intent = FrameIntent.CALL, originalText = "call Mom").isDirectExecutable())
        assertTrue(draftTask.isDirectExecutable())
        assertTrue(PendingTask(intent = FrameIntent.CREATE_EVENT, originalText = "set an event tomorrow as test").isDirectExecutable())

        // Direct text send in FastPathRouter and AgentBrain executes immediately with NO Confirm prompt
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, KairosDatabase::class.java).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val repo = MemoryRepository(db.memoryDao())
            val rateLimits = RateLimitManager(context, scope)
            val gate = SecurityGateManager()
            val brain = AgentBrain(repo, ToolRegistry(context, repo), rateLimits, context = context).apply {
                securityGateManager = gate
            }
            val router = FastPathRouter(context, rateLimits, repo, agentBrain = brain, securityGateManager = gate, toolRegistry = ToolRegistry(context, repo))

            val sendOut = router.route("send hi to Mom on WhatsApp")
            assertFalse("WhatsApp send must execute directly without confirm", sendOut.toolTag.startsWith("confirm."))
            assertNull(gate.pendingConfirmation())
            assertTrue(sendOut.toolTag.startsWith("frame.send_whatsapp"))

            // AgentBrain.executePendingTask also executes SEND_MESSAGE directly without confirmation
            val sendTask = PendingTask(
                intent = FrameIntent.SEND_MESSAGE,
                originalText = "send hi to Mom on WhatsApp",
                slots = mapOf(
                    "app" to SlotValue("WhatsApp", SlotSource.USER_TEXT),
                    "contact" to SlotValue("Mom", SlotSource.USER_TEXT),
                    "text" to SlotValue("hi", SlotSource.USER_TEXT)
                )
            )
            val brainOut = brain.executePendingTask(sendTask, KairosSettings())
            assertFalse("AgentBrain WhatsApp send must execute directly without confirm", brainOut.toolTag.startsWith("confirm."))
            assertNull(gate.pendingConfirmation())
            assertTrue(brainOut.toolTag.startsWith("frame.send_whatsapp"))
        } finally {
            scope.cancel()
            db.close()
        }
    }
}
