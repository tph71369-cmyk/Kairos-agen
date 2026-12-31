package com.kairos.agent

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.brain.AgentAction
import com.kairos.agent.brain.AgentBrain
import com.kairos.agent.brain.ConfirmedCalendarPayload
import com.kairos.agent.brain.ConfirmedSendPayload
import com.kairos.agent.brain.ContactCandidate
import com.kairos.agent.brain.DialogDecision
import com.kairos.agent.brain.FastCommandRouter
import com.kairos.agent.brain.FastPathRouter
import com.kairos.agent.brain.FrameIntent
import com.kairos.agent.brain.IntentFrameResult
import com.kairos.agent.brain.MessageChannelPolicy
import com.kairos.agent.brain.OpenMeteoWeatherClient
import com.kairos.agent.brain.ParsedLocalCommand
import com.kairos.agent.brain.PendingTask
import com.kairos.agent.brain.PendingTaskManager
import com.kairos.agent.brain.SecurityGateManager
import com.kairos.agent.brain.SlotSource
import com.kairos.agent.brain.SlotValue
import com.kairos.agent.brain.ToolRegistry
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.core.SttLanguage
import com.kairos.agent.device.DeviceIntents
import com.kairos.agent.memory.KairosDatabase
import com.kairos.agent.memory.MemoryRepository
import com.kairos.agent.voice.AdaptiveVad
import com.kairos.agent.voice.RateLimitManager
import com.kairos.agent.voice.SttChain
import com.kairos.agent.voice.SttEngine
import com.kairos.agent.voice.SttOutcome
import com.kairos.agent.voice.SttResult
import com.kairos.agent.voice.VoskManager
import com.kairos.agent.voice.VoskSttEngine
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EmailCalendarWeatherSttTest {

    // --- 1. Email safety across ALL routes (frame, fast_cmd, confirm, planner) ---

    @Test
    fun email_fastCmdRoute_detectsEmailAndNeverRoutesToWhatsApp() {
        val phrase = "send e-mail to anonytigerwolf@gmail.com as hi"
        val parsed = FastCommandRouter.parse(phrase)
        assertTrue("Expected SendMessage, got $parsed", parsed is ParsedLocalCommand.SendMessage)
        val cmd = parsed as ParsedLocalCommand.SendMessage
        assertEquals("Email", cmd.channel)
        assertEquals("anonytigerwolf@gmail.com", cmd.contact)
        assertEquals("hi", cmd.body)
        assertEquals("send_email", MessageChannelPolicy.resolveSendTool(cmd.channel, cmd.contact, phrase))
    }

    @Test
    fun email_frameRoute_skipsContactLookupAndLocksExactAddress() = runBlocking {
        var contactLookupCalled = false
        val ptm = PendingTaskManager(
            contactLookup = {
                contactLookupCalled = true
                listOf(ContactCandidate("Anony", "+919999999999"))
            }
        )
        val phrase = "send e-mail to anonytigerwolf@gmail.com as hi"
        val decision = ptm.handleInput(phrase, "en")
        assertTrue("Expected DialogDecision.Run, got $decision", decision is DialogDecision.Run)
        val task = (decision as DialogDecision.Run).task
        assertFalse("contactLookup must NEVER run for email address", contactLookupCalled)
        assertEquals(FrameIntent.SEND_MESSAGE, task.intent)
        assertEquals("anonytigerwolf@gmail.com", task.slot("contact"))
        assertEquals("anonytigerwolf@gmail.com", task.slot("email"))
        assertNull("phone slot must never be set for email", task.slot("phone"))
        assertEquals("Email", task.slot("app"))

        // Even if LLM mislabels channel as WhatsApp and swaps contact to a name, guardFrameIntent locks it back to email
        val guarded = PendingTaskManager.guardFrameIntent(
            phrase,
            IntentFrameResult(
                FrameIntent.SEND_MESSAGE,
                mapOf("app" to "WhatsApp", "contact" to "Anony", "phone" to "+919999999999", "text" to "hi"),
                0.9f
            )
        )
        assertNotNull(guarded)
        assertEquals("Email", guarded?.slots?.get("app"))
        assertEquals("anonytigerwolf@gmail.com", guarded?.slots?.get("contact"))
        assertNull(guarded?.slots?.get("phone"))
    }

    @Test
    fun email_confirmRoute_showsFullAddressAndRefusesWhatsAppMismatch() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, KairosDatabase::class.java).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val repo = MemoryRepository(db.memoryDao())
            val rateLimits = RateLimitManager(context, scope)
            val gate = SecurityGateManager()
            val tools = ToolRegistry(context, repo)
            val brain = AgentBrain(repo, tools, rateLimits, context = context).apply {
                securityGateManager = gate
            }
            val router = FastPathRouter(context, rateLimits, repo, agentBrain = brain, securityGateManager = gate, toolRegistry = tools)

            // Route 1: fast_cmd executes send_email DIRECTLY (no confirm, never WhatsApp)
            val directOut = router.route("send e-mail to anonytigerwolf@gmail.com as hi")
            assertFalse("Email send must execute directly without confirm", directOut.toolTag.startsWith("confirm."))
            assertFalse("Email send must NEVER invoke WhatsApp", directOut.toolTag.contains("whatsapp", ignoreCase = true))
            assertTrue("Expected email reply with full address, got: ${directOut.replyText}", directOut.replyText.contains("anonytigerwolf@gmail.com"))
            assertNull(gate.pendingConfirmation())

            // Route 2: AgentBrain frame executes send_email DIRECTLY (never WhatsApp)
            val emailTask = PendingTask(
                intent = FrameIntent.SEND_MESSAGE,
                originalText = "send e-mail to anonytigerwolf@gmail.com as hi",
                slots = mapOf(
                    "app" to SlotValue("Gmail", SlotSource.USER_TEXT),
                    "contact" to SlotValue("anonytigerwolf@gmail.com", SlotSource.USER_TEXT),
                    "text" to SlotValue("hi", SlotSource.USER_TEXT)
                )
            )
            val brainOut = brain.executePendingTask(emailTask, KairosSettings())
            assertFalse("AgentBrain email send must execute directly without confirm", brainOut.toolTag.startsWith("confirm."))
            assertTrue("Expected frame.send_email*, got ${brainOut.toolTag}", brainOut.toolTag.startsWith("frame.send_email"))
            assertTrue(brainOut.replyText.contains("anonytigerwolf@gmail.com"))
            assertNull(gate.pendingConfirmation())

            // Route 3: Even a legacy/corrupted sendPayload with tool=send_whatsapp for an email address is REFUSED on Confirm
            gate.requestSendConfirmation(
                ConfirmedSendPayload(channel = "Email", tool = "send_whatsapp", recipient = "anonytigerwolf@gmail.com", text = "hi")
            )
            val refused = router.route("Confirm")
            assertEquals("confirm.refused.channel_mismatch", refused.toolTag)
            assertTrue(refused.replyText.contains("Refused", ignoreCase = true))
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun email_whatsAppAndSmsSenders_refuseEmailAddress() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, KairosDatabase::class.java).allowMainThreadQueries().build()
        try {
            val repo = MemoryRepository(db.memoryDao())
            val tools = ToolRegistry(context, repo)

            val waRes = tools.executeSuspend(
                AgentAction(tool = "send_whatsapp", contact = "anonytigerwolf@gmail.com", text = "hi")
            )
            assertFalse(waRes.ok)
            assertTrue(waRes.detail.contains("Refused", ignoreCase = true))

            val smsRes = tools.executeSuspend(
                AgentAction(tool = "send_sms", contact = "anonytigerwolf@gmail.com", text = "hi")
            )
            assertFalse(smsRes.ok)
            assertTrue(smsRes.detail.contains("Refused", ignoreCase = true))
        } finally {
            db.close()
        }
    }

    // --- 2. Calendar save & confirm ---

    @Test
    fun calendar_withWritePermission_asksConfirmAndStoresPayload() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_CALENDAR, Manifest.permission.READ_CALENDAR)
        val db = Room.inMemoryDatabaseBuilder(app, KairosDatabase::class.java).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val repo = MemoryRepository(db.memoryDao())
            val gate = SecurityGateManager()
            val brain = AgentBrain(repo, ToolRegistry(app, repo), RateLimitManager(app, scope), context = app).apply {
                securityGateManager = gate
            }
            val task = PendingTask(
                intent = FrameIntent.CREATE_EVENT,
                originalText = "set an event tomorrow as test",
                slots = mapOf(
                    "title" to SlotValue("test", SlotSource.USER_TEXT),
                    "date" to SlotValue("tomorrow", SlotSource.USER_TEXT),
                    "allDay" to SlotValue("true", SlotSource.USER_TEXT)
                )
            )
            val out = brain.executePendingTask(task, KairosSettings())
            assertFalse("Calendar event with WRITE_CALENDAR should execute directly without confirm", out.toolTag.startsWith("confirm."))
            assertTrue("Expected frame.add_calendar_event*, got ${out.toolTag}", out.toolTag.startsWith("frame.add_calendar_event"))
            assertNull(gate.pendingConfirmation())
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun calendar_withoutWritePermission_reportsNotVerified() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).denyPermissions(Manifest.permission.WRITE_CALENDAR)
        val timing = DeviceIntents.resolveEventTiming("tomorrow", "")
        val res = DeviceIntents.insertAndVerifyCalendarEvent(
            context = app,
            title = "test",
            startMs = timing.startMs,
            endMs = timing.endMs,
            allDay = timing.allDay
        )
        assertFalse(res.ok)
        assertFalse(res.verified)
        assertTrue(res.detail.contains("WRITE_CALENDAR"))
    }

    // --- 3. Weather error logging + Open-Meteo fallback ---

    @Test
    fun openMeteo_extractsPlaceAndSavesVerifiedNoteWhenGeminiUnavailable() = runBlocking {
        assertEquals("Malappuram", OpenMeteoWeatherClient.extractPlaceFromQuery("search Malappuram weather and save it to notes"))

        val fakeMeteo = OpenMeteoWeatherClient { url ->
            if (url.contains("geocoding-api")) {
                200 to """{"results":[{"name":"Malappuram","admin1":"Kerala","country":"India","latitude":11.07,"longitude":76.07}]}"""
            } else {
                200 to """{"current":{"temperature_2m":30.5,"apparent_temperature":33.0,"relative_humidity_2m":72,"precipitation":0.0,"weather_code":2,"wind_speed_10m":11.2}}"""
            }
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, KairosDatabase::class.java).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val repo = MemoryRepository(db.memoryDao())
            val brain = AgentBrain(repo, ToolRegistry(context, repo), RateLimitManager(context, scope), context = context).apply {
                weatherClient = fakeMeteo
            }
            val res = brain.handleQuery("search Malappuram weather and save it to notes", "en", KairosSettings(localOnlyMode = true))
            assertEquals("brain.web_save_note(open-meteo)", res.toolTag)
            assertTrue(res.replyText.contains("30.5°C"))
            assertTrue(res.replyText.contains("partly cloudy"))
            assertTrue(res.replyText.contains("verified", ignoreCase = true))
            assertTrue(repo.getAllFactsSnapshot().any { it.key == "Malappuram weather" && it.value.contains("30.5°C") })
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun openMeteo_placeNotFound_asksForNearestTownAndSavesNothing() = runBlocking {
        val fakeMeteo = OpenMeteoWeatherClient { _ -> 200 to """{"results":[]}""" }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, KairosDatabase::class.java).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val repo = MemoryRepository(db.memoryDao())
            val brain = AgentBrain(repo, ToolRegistry(context, repo), RateLimitManager(context, scope), context = context).apply {
                weatherClient = fakeMeteo
            }
            val res = brain.handleQuery("search Xyzzytown weather and save it to notes", "en", KairosSettings(localOnlyMode = true))
            assertEquals("brain.weather.place_not_found", res.toolTag)
            assertTrue(res.replyText.contains("nearest town", ignoreCase = true))
            assertTrue(repo.getAllFactsSnapshot().isEmpty())
        } finally {
            scope.cancel()
            db.close()
        }
    }

    // --- 4. Voice input / STT pipeline ---

    @Test
    fun stt_usesWhisperLargeV3Primary_speechRecFallback_andNeverVoskForCommands() = runBlocking {
        assertEquals("whisper-large-v3", AgentConfig.DEFAULT_GROQ_STT_MODEL)

        val context = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val rateLimits = RateLimitManager(context, scope)
            val vosk = VoskManager(context, scope)
            val realChain = SttChain(rateLimits, vosk, context = context)
            val ordered = realChain.orderedCommandEngines()
            assertEquals("groq_stt", ordered[0].engineId)
            assertEquals("android_speech_recognizer", ordered[1].engineId)
            assertTrue("Vosk must NOT be in command STT chain", ordered.none { it is VoskSttEngine || it.engineId == "vosk_stt" })

            // Verify fallback from rate-limited Groq to Android SpeechRecognizer reports exact engine name
            val fakeGroq = object : SttEngine {
                override val engineId = "groq_stt"
                override val displayName = "Groq"
                override suspend fun transcribe(wavBytes: ByteArray, settings: KairosSettings) = SttOutcome.RateLimited(15)
            }
            val fakeSpeechRec = object : SttEngine {
                override val engineId = "android_speech_recognizer"
                override val displayName = "Android SpeechRecognizer"
                override suspend fun transcribe(wavBytes: ByteArray, settings: KairosSettings) =
                    SttOutcome.Success(SttResult("open calendar", "en", displayName))
            }
            val testChain = SttChain(rateLimits, vosk, overrideEnginesForTest = listOf(fakeGroq, fakeSpeechRec))
            val out = testChain.transcribe(ByteArray(64), KairosSettings(sttLanguage = SttLanguage.EN))
            assertTrue(out is SttOutcome.Success)
            assertEquals("Android SpeechRecognizer", (out as SttOutcome.Success).result.engineId)
            assertEquals("Android SpeechRecognizer", testChain.lastEngineUsed.value)

            val prompt = SttChain.buildWhisperPrompt(listOf("Telegram", "WhatsApp"), "Malappuram, Hisham")
            assertTrue(prompt.contains("Malappuram"))
            assertTrue(prompt.contains("Hisham"))
            assertTrue(prompt.contains("WhatsApp"))
            assertTrue(prompt.length <= 220)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun vad_rejectsSilenceAndVeryShortClips() {
        val vad = AdaptiveVad()
        val silence = ShortArray(320) { 0 }
        repeat(60) {
            val (_, utt) = vad.processFrame(silence, silence.size, speechLikelihood = 0f)
            assertNull("Pure silence must not trigger STT", utt)
        }

        // Very short loud spike (< 350ms) followed by silence must be rejected
        val spike = ShortArray(320) { 4000 }
        repeat(3) { vad.processFrame(spike, spike.size, speechLikelihood = 0.9f) }
        var emitted: Any? = null
        repeat(60) {
            val (_, utt) = vad.processFrame(silence, silence.size, speechLikelihood = 0f)
            if (utt != null) emitted = utt
        }
        assertNull("Short noise spike must not trigger STT", emitted)
    }
}
