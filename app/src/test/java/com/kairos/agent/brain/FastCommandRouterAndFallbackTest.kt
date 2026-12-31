package com.kairos.agent.brain

import com.kairos.agent.core.KairosSettings
import com.kairos.agent.core.isLoopbackUrl
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class FastCommandRouterAndFallbackTest {

    @Test
    fun parse_coversAllSevenRequiredIntentsDeterministically() {
        assertEquals(ParsedLocalCommand.KillSwitch, FastCommandRouter.parse("stop"))
        assertEquals(ParsedLocalCommand.KillSwitch, FastCommandRouter.parse("hey kairos stop"))
        assertEquals(ParsedLocalCommand.StudyMode(true), FastCommandRouter.parse("study mode"))
        assertEquals(ParsedLocalCommand.StudyMode(true), FastCommandRouter.parse("study mode on"))
        assertEquals(ParsedLocalCommand.StudyMode(true), FastCommandRouter.parse("enable study mode!"))
        assertEquals(ParsedLocalCommand.StudyMode(false), FastCommandRouter.parse("study mode off"))
        assertEquals(ParsedLocalCommand.StudyMode(false), FastCommandRouter.parse("disable study mode"))

        assertEquals(ParsedLocalCommand.WifiToggle(true), FastCommandRouter.parse("turn wifi on"))
        assertEquals(ParsedLocalCommand.WifiToggle(false), FastCommandRouter.parse("wifi off"))
        assertEquals(ParsedLocalCommand.HotspotToggle(true), FastCommandRouter.parse("hotspot on"))
        assertEquals(ParsedLocalCommand.HotspotToggle(false), FastCommandRouter.parse("turn hotspot off"))

        assertEquals(ParsedLocalCommand.OpenActivity("Chrome"), FastCommandRouter.parse("open Chrome"))
        assertEquals(ParsedLocalCommand.ForceStopApp("YouTube"), FastCommandRouter.parse("force stop YouTube"))
        assertEquals(ParsedLocalCommand.ForceStopApp("youtube"), FastCommandRouter.parse("forcestop youtube"))

        val directWa = FastCommandRouter.parse("send whatsapp to hamraz saying hello")
        assertTrue(directWa is ParsedLocalCommand.SendMessage)
        directWa as ParsedLocalCommand.SendMessage
        assertFalse(directWa.isVoiceNote)
        assertEquals("WhatsApp", directWa.channel)
        assertEquals("hamraz", directWa.contact)
        assertEquals("hello", directWa.body)
        assertTrue(directWa.isCompleteDirectText)

        val channelFirst = FastCommandRouter.parse("send message on sms to Rahul: on my way")
        assertTrue(channelFirst is ParsedLocalCommand.SendMessage)
        channelFirst as ParsedLocalCommand.SendMessage
        assertEquals("SMS", channelFirst.channel)
        assertEquals("Rahul", channelFirst.contact)
        assertEquals("on my way", channelFirst.body)

        val voiceNote = FastCommandRouter.parse("send a voice message on whatsapp to hamraz saying hi")
        assertTrue(voiceNote is ParsedLocalCommand.SendMessage)
        voiceNote as ParsedLocalCommand.SendMessage
        assertTrue(voiceNote.isVoiceNote)
        assertEquals("WhatsApp", voiceNote.channel)
        assertEquals(AudioMode.TTS_TEXT, voiceNote.audioMode)
        assertEquals("hi", voiceNote.body)

        val voiceNoBody = FastCommandRouter.parse("send voice message to hamraz in WhatsApp")
        assertTrue(voiceNoBody is ParsedLocalCommand.SendMessage)
        voiceNoBody as ParsedLocalCommand.SendMessage
        assertTrue(voiceNoBody.isVoiceNote)
        assertEquals("WhatsApp", voiceNoBody.channel)
        assertEquals("Hamraz", voiceNoBody.contact)

        assertTrue(FastCommandRouter.isProtectedAction("send whatsapp to hamraz saying hi"))
        assertTrue(FastCommandRouter.isProtectedAction("send a voice note to amma"))
        assertTrue(FastCommandRouter.isProtectedAction("study mode on"))
        assertTrue(FastCommandRouter.isProtectedAction("study mode off"))
        assertFalse(FastCommandRouter.isProtectedAction("explain quantum physics"))
    }

    @Test
    fun parseHotspotStateFromOutput_distinguishesOnOffAndUnknown() {
        assertEquals("on", com.kairos.agent.device.ShizukuShellExecutor.parseHotspotStateFromOutput("Tethered interfaces: [ap0]"))
        assertEquals("on", com.kairos.agent.device.ShizukuShellExecutor.parseHotspotStateFromOutput("Wifi AP state: enabled"))
        assertEquals("off", com.kairos.agent.device.ShizukuShellExecutor.parseHotspotStateFromOutput("Tethered interfaces: []"))
        assertEquals("off", com.kairos.agent.device.ShizukuShellExecutor.parseHotspotStateFromOutput("SoftAp is disabled"))
        assertEquals(null, com.kairos.agent.device.ShizukuShellExecutor.parseHotspotStateFromOutput("Permission denied"))
    }

    @Test
    fun measureWavDurationMs_validatesOverOneSecondAndRejectsShortOrInvalid() {
        val longWav = java.io.File.createTempFile("kairos_long_", ".wav")
        val shortWav = java.io.File.createTempFile("kairos_short_", ".wav")
        val badFile = java.io.File.createTempFile("kairos_bad_", ".wav")
        try {
            fun buildPcmWav(durationMs: Int, sampleRate: Int = 16_000): ByteArray {
                val byteRate = sampleRate * 2 // mono 16-bit
                val dataSize = (byteRate * durationMs) / 1000
                val bb = java.nio.ByteBuffer.allocate(44 + dataSize).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                bb.put("RIFF".toByteArray(Charsets.US_ASCII))
                bb.putInt(36 + dataSize)
                bb.put("WAVE".toByteArray(Charsets.US_ASCII))
                bb.put("fmt ".toByteArray(Charsets.US_ASCII))
                bb.putInt(16)
                bb.putShort(1) // PCM
                bb.putShort(1) // mono
                bb.putInt(sampleRate)
                bb.putInt(byteRate)
                bb.putShort(2) // blockAlign
                bb.putShort(16) // bitsPerSample
                bb.put("data".toByteArray(Charsets.US_ASCII))
                bb.putInt(dataSize)
                return bb.array()
            }
            longWav.writeBytes(buildPcmWav(1_500))
            shortWav.writeBytes(buildPcmWav(500))
            badFile.writeBytes("not a wav".toByteArray())

            assertEquals(1_500L, VoiceMessageSender.measureWavDurationMs(longWav))
            assertTrue(VoiceMessageSender.measureWavDurationMs(longWav) >= VoiceMessageSender.minExpectedDurationMs("good evening"))
            assertEquals(500L, VoiceMessageSender.measureWavDurationMs(shortWav))
            assertTrue(VoiceMessageSender.measureWavDurationMs(shortWav) < VoiceMessageSender.minExpectedDurationMs("this is a longer phrase"))
            assertEquals(0L, VoiceMessageSender.measureWavDurationMs(badFile))
        } finally {
            longWav.delete()
            shortWav.delete()
            badFile.delete()
        }
    }

    @Test
    fun goalEngine_splitsDownloadFromTelegramIntoThreeSubgoals() {
        val parsed = GoalEngine.parseDownloadFromApp("download Interstellar from telegram")
        assertEquals("Interstellar" to "Telegram", parsed)

        val spec = GoalEngine.buildDeterministicTaskSpec("download Interstellar from telegram")
        assertEquals(3, spec.subgoals.size)
        assertEquals(SubgoalKind.OPEN_APP, spec.subgoals[0].kind)
        assertEquals(SubgoalKind.SEARCH, spec.subgoals[1].kind)
        assertEquals(SubgoalKind.WAIT_DOWNLOAD, spec.subgoals[2].kind)
    }

    @Test
    fun jarvisPersona_isCompactAndIncludesCoreRules() {
        val chatPrompt = Persona.chatSystemPrompt(com.kairos.agent.core.PersonaStyle.CONCISE, "en")
        val agentPrompt = Persona.systemPrompt(com.kairos.agent.core.PersonaStyle.CONCISE, "en")

        assertEquals("http://127.0.0.1:8080/v1", com.kairos.agent.core.AgentConfig.DEFAULT_LOCAL_LLM_BASE_URL)
        assertTrue(chatPrompt.contains("ORIN"))
        assertTrue(chatPrompt.contains("Manglish"))
        assertTrue(chatPrompt.contains("Conversation continuity"))
        assertTrue(chatPrompt.contains("Medication safety"))
        assertTrue(chatPrompt.contains("Direct execution"))
        assertTrue(chatPrompt.contains("Stay in character"))
        assertFalse(chatPrompt.contains("Output ONE JSON object"))
        assertTrue(agentPrompt.contains("Output ONE JSON object"))
        assertTrue("chatPrompt too long: ${chatPrompt.length}", chatPrompt.length < 1_600)
        assertTrue("agentPrompt too long: ${agentPrompt.length}", agentPrompt.length < 2_000)
    }

    @Test
    fun isLoopbackUrl_acceptsLoopbackAndRejectsExternalHosts() {
        assertTrue(isLoopbackUrl("http://127.0.0.1:8080/v1"))
        assertTrue(isLoopbackUrl("http://127.0.0.1:11434/v1"))
        assertTrue(isLoopbackUrl("http://localhost:8080/v1"))
        assertTrue(isLoopbackUrl("http://[::1]:8080/v1"))
        assertTrue(isLoopbackUrl("https://127.0.0.1:9443/v1"))

        assertFalse(isLoopbackUrl("https://api.groq.com/openai/v1"))
        assertFalse(isLoopbackUrl("http://127.0.0.1.evil.com/v1"))
        assertFalse(isLoopbackUrl("http://192.168.1.5:11434/v1"))
        assertFalse(isLoopbackUrl("http://127.0.0.1@evil.com/v1"))
        assertFalse(isLoopbackUrl("ftp://127.0.0.1:11434/v1"))
    }

    @Test
    fun localLoopbackProvider_disabledByDefault_rejectsNonLoopback_andPreventsRetryStorms() = runBlocking {
        val calls = AtomicInteger(0)
        val failClient = OkHttpClient.Builder()
            .addInterceptor {
                calls.incrementAndGet()
                throw IOException("Connection refused")
            }
            .build()
        val provider = LocalLoopbackLlmProvider(failClient)
        val msgs = listOf(ChatTurnMessage("user", "hi"))

        // 1. Disabled by default
        val disabled = provider.chatCompletion(msgs, jsonMode = false, settings = KairosSettings())
        assertTrue(disabled is TextChatOutcome.Unavailable)
        assertEquals(0, calls.get())

        // 2. Rejects non-loopback host even when enabled
        val external = provider.chatCompletion(
            msgs,
            jsonMode = false,
            settings = KairosSettings(localLlmEnabled = true, localLlmBaseUrl = "http://example.com/v1")
        )
        assertTrue(external is TextChatOutcome.Unavailable)
        assertEquals(0, calls.get())

        // 3. Single attempt then cooldown prevents retry storm
        val enabledSettings = KairosSettings(
            localLlmEnabled = true,
            localLlmBaseUrl = "http://127.0.0.1:11434/v1"
        )
        val firstFail = provider.chatCompletion(msgs, jsonMode = false, settings = enabledSettings)
        val secondImmediate = provider.chatCompletion(msgs, jsonMode = false, settings = enabledSettings)
        assertTrue(firstFail is TextChatOutcome.Failed)
        assertTrue(secondImmediate is TextChatOutcome.RateLimited)
        assertEquals(1, calls.get())

        // 4. Successful loopback reply parses OpenAI-compatible payload
        val okClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        """{"choices":[{"message":{"content":"Loopback ready"}}]}""".toResponseBody()
                    )
                    .build()
            }
            .build()
        val okProvider = LocalLoopbackLlmProvider(okClient)
        val okRes = okProvider.chatCompletion(msgs, jsonMode = false, settings = enabledSettings)
        assertTrue(okRes is TextChatOutcome.Reply)
        assertEquals("Loopback ready", (okRes as TextChatOutcome.Reply).content)
    }

    @Test
    fun memoryRemember_beatsShareAndParsesGluedAndMultipleUrlsWithoutTruncating() {
        val input1 = "movie bot is this save to memory https://t.me/PeruchazhiX1bot and download link generator bot is this https://t.me/AdvanceLinkRobot save both to memory"
        val cmd1 = FastCommandRouter.parse(input1)
        assertTrue(cmd1 is ParsedLocalCommand.MemoryRemember)
        cmd1 as ParsedLocalCommand.MemoryRemember
        assertEquals(
            listOf(
                "movie bot" to "https://t.me/PeruchazhiX1bot",
                "download link generator bot" to "https://t.me/AdvanceLinkRobot"
            ),
            cmd1.pairs
        )
        assertTrue(FastCommandRouter.isProtectedAction(input1))

        val input2 = "remember these bots movie bot https://t.me/PeruchazhiX1bot downalod bothttps://t.me/AdvanceLinkRobot"
        val cmd2 = FastCommandRouter.parse(input2)
        assertTrue(cmd2 is ParsedLocalCommand.MemoryRemember)
        cmd2 as ParsedLocalCommand.MemoryRemember
        assertEquals(
            listOf(
                "movie bot" to "https://t.me/PeruchazhiX1bot",
                "download bot" to "https://t.me/AdvanceLinkRobot"
            ),
            cmd2.pairs
        )

        // Colon outside scheme still splits cleanly; scheme colon is never split
        val nonUrl = FastCommandRouter.extractMemoryPairs("remember wifi key: pass:1234")
        assertEquals(listOf("wifi key" to "pass:1234"), nonUrl)
    }

    @Test
    fun pendingTaskManager_rejectsShareWithoutShareWord_andAutoFillsExplicitApp() = runBlocking {
        // 1. Reject LLM SHARE_ITEM hijack when user did not say "share"
        val shareGuardPtm = PendingTaskManager(
            llmFrameExtractor = { _, _, _ ->
                IntentFrameResult(FrameIntent.SHARE_ITEM, mapOf("text" to "https://t.me/PeruchazhiX1bot"), 0.9f)
            }
        )
        val shareDecision = shareGuardPtm.handleInput(
            "movie bot is this save to memory https://t.me/PeruchazhiX1bot"
        )
        assertEquals(DialogDecision.PassThrough, shareDecision)

        // 2. Auto-fill Telegram when LLM omits "app" slot so dialog.ask(app) is never triggered
        val appFillPtm = PendingTaskManager(
            llmFrameExtractor = { _, _, _ ->
                IntentFrameResult(
                    FrameIntent.SEND_MESSAGE,
                    mapOf("contact" to "Peruchazhi Bot", "text" to "Spiderman far from home"),
                    0.9f
                )
            }
        )
        // 2. Multi-step compound commands pass through to the planner loop instead of single-step framing
        val multiStepDecision = appFillPtm.handleInput(
            "open telegram and open peruchazhi bot and send Spiderman far from home"
        )
        assertEquals(DialogDecision.PassThrough, multiStepDecision)

        // 3. Single-step command still auto-fills explicit Telegram when LLM omits "app" slot
        val decision = appFillPtm.handleInput(
            "send Spiderman far from home to Peruchazhi Bot on telegram"
        )
        assertTrue(decision is DialogDecision.Run)
        decision as DialogDecision.Run
        assertEquals("Telegram", decision.task.slot("app"))
    }

    @Test
    fun telegramBotDeepLink_parsesCompoundCommandsAndResolvesSavedFacts() {
        val cmd = FastCommandRouter.parse("open telegram and open peruchazhi bot and send Spiderman far from home")
        assertTrue(cmd is ParsedLocalCommand.TelegramBotDeepLink)
        cmd as ParsedLocalCommand.TelegramBotDeepLink
        assertEquals("peruchazhi bot", cmd.botQuery)
        assertEquals("Spiderman far from home", cmd.message)
        assertFalse(cmd.isDownloadRequest)

        val dlCmd = FastCommandRouter.parse("download Spiderman far from home from telegram")
        assertTrue(dlCmd is ParsedLocalCommand.TelegramBotDeepLink)
        dlCmd as ParsedLocalCommand.TelegramBotDeepLink
        assertEquals("download", dlCmd.botQuery)
        assertEquals("Spiderman far from home", dlCmd.message)
        assertTrue(dlCmd.isDownloadRequest)

        val facts = listOf(
            com.kairos.agent.memory.FactEntity(
                id = 1L,
                key = "movie bot",
                value = "https://t.me/PeruchazhiX1bot",
                category = "preferences"
            ),
            com.kairos.agent.memory.FactEntity(
                id = 2L,
                key = "download link generator bot",
                value = "https://t.me/AdvanceLinkRobot",
                category = "preferences"
            )
        )
        assertEquals("movie bot" to "PeruchazhiX1bot", FastCommandRouter.resolveTelegramBotFromFacts("peruchazhi bot", facts))
        assertEquals("download link generator bot" to "AdvanceLinkRobot", FastCommandRouter.resolveTelegramBotFromFacts("download", facts))
    }

    @Test
    fun goalEngine_gatesNonActionableComplaints_filtersMetaSubgoals_andCapsMaxStepsAt25() {
        assertFalse(GoalEngine.isActionableTask("u fool myre u wasting my api tokens"))
        assertFalse(GoalEngine.isActionableTask("what is the capital of France?"))
        assertTrue(GoalEngine.isActionableTask("open telegram and search Spiderman"))
        assertTrue(GoalEngine.isActionableTask("turn wifi off"))

        assertTrue(GoalEngine.isMetaSubgoal("Display an acknowledgment message for the user's complaint"))
        assertTrue(GoalEngine.isMetaSubgoal("Enable a mode that minimizes unnecessary token consumption"))
        assertFalse(GoalEngine.isMetaSubgoal("Open Telegram and tap Search"))

        val detSpec = GoalEngine.buildDeterministicTaskSpec("open telegram and search Spiderman")
        assertEquals(25, detSpec.maxSteps)

        val jsonSpec = GoalEngine.parseTaskSpecJson(
            """{"goal":"handle complaint","maxSteps":40,"subgoals":[{"id":"SG1","description":"Display an acknowledgment message","successCriterion":"shown"},{"id":"SG2","description":"Minimize unnecessary token consumption","successCriterion":"done"}]}""",
            "u fool myre u wasting my api tokens"
        )
        assertTrue(jsonSpec.subgoals.isEmpty())
        assertEquals(25, jsonSpec.maxSteps)
    }
}
