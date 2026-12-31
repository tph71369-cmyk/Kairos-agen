package com.kairos.agent.brain

import android.content.Context
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.core.ProviderOrderMode
import com.kairos.agent.device.UiNode
import com.kairos.agent.device.UiSnapshot
import com.kairos.agent.voice.RateLimitManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ProviderFailoverChainTest {

    private lateinit var scope: CoroutineScope
    private lateinit var rateLimitManager: RateLimitManager

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val context: Context = ApplicationProvider.getApplicationContext()
        rateLimitManager = RateLimitManager(context, scope)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun allKeysSettings(): KairosSettings = KairosSettings(
        cerebrasApiKey = "test-cerebras",
        mistralApiKey = "test-mistral",
        groqApiKey = "test-groq",
        geminiApiKey = "test-gemini",
        openRouterApiKey = "test-openrouter",
        providerOrderMode = ProviderOrderMode.MANUAL,
        manualProviderOrder = AgentConfig.DEFAULT_PROVIDER_FAILOVER_ORDER
    )

    private fun fakeClient(handler: (String) -> Pair<Int, String>): OkHttpClient {
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val (code, body) = handler(req.url.toString())
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code in 200..299) "OK" else "ERR")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
        return OkHttpClient.Builder().addInterceptor(interceptor).build()
    }

    private fun okOpenAiReply(text: String = "hello"): String =
        """{"choices":[{"message":{"role":"assistant","content":"$text"}}]}"""

    @Test
    fun defaultTimeoutsAndCooldowns_matchFreeTierFailoverSpec() {
        assertEquals(8_000L, AgentConfig.TEXT_PROVIDER_TIMEOUT_MS)
        assertEquals(12_000L, AgentConfig.PLANNER_PROVIDER_TIMEOUT_MS)
        assertEquals(12_000L, AgentConfig.VISION_PROVIDER_TIMEOUT_MS)
        assertEquals(12L, AgentConfig.GEMINI_PLANNER_TIMEOUT_SEC)
        assertEquals(60, AgentConfig.RATE_LIMIT_DEFAULT_FALLBACK_SEC)
        assertEquals(
            "cerebras_llm,mistral_llm,groq_llm,gemini_llm,openrouter_llm",
            AgentConfig.DEFAULT_PROVIDER_FAILOVER_ORDER
        )
    }

    @Test
    fun orderedChainIds_followsDefaultOrder_respectsToggles_andAliases() {
        val chain = ProviderChain(rateLimitManager, fakeClient { 200 to okOpenAiReply() })
        val s = allKeysSettings()

        assertEquals(
            listOf("cerebras_llm", "mistral_llm", "groq_llm", "gemini_llm", "openrouter_llm"),
            chain.orderedChainIds(s, stage = "planner")
        )

        val toggled = s.copy(cerebrasEnabled = false, groqEnabled = false)
        assertEquals(
            listOf("mistral_llm", "gemini_llm", "openrouter_llm"),
            chain.orderedChainIds(toggled, stage = "chat")
        )

        val reordered = s.copy(manualProviderOrder = "mistral,cerebras,openrouter,groq,gemini")
        assertEquals(
            listOf("mistral_llm", "cerebras_llm", "openrouter_llm", "groq_llm", "gemini_llm"),
            chain.orderedChainIds(reordered, stage = "planner")
        )
    }

    @Test
    fun failover_on429And500_immediatelyTriesNextProvider_andApplies60sCooldown() = runBlocking {
        val called = mutableListOf<String>()
        val client = fakeClient { url ->
            when {
                "cerebras.ai" in url -> {
                    called.add("cerebras")
                    429 to """{"error":{"message":"rate limit exceeded"}}"""
                }
                "mistral.ai" in url -> {
                    called.add("mistral")
                    503 to """{"error":{"message":"overloaded"}}"""
                }
                "api.groq.com" in url -> {
                    called.add("groq")
                    200 to okOpenAiReply("from groq")
                }
                else -> 200 to okOpenAiReply("unexpected")
            }
        }
        val chain = ProviderChain(rateLimitManager, client)
        val out = chain.chatCompletion(
            messages = listOf(ChatTurnMessage("user", "hi")),
            jsonMode = false,
            settings = allKeysSettings()
        )
        assertTrue(out is TextChatOutcome.Reply)
        assertEquals("from groq", (out as TextChatOutcome.Reply).content)
        assertEquals(listOf("cerebras", "mistral", "groq"), called)
        assertTrue("Cerebras should be cooled down after 429", rateLimitManager.remainingSeconds("cerebras_llm") in 50..61)
    }

    @Test
    fun failover_on404And401_disablesProviderForSession_andSkipsOnNextTurn() = runBlocking {
        val called = mutableListOf<String>()
        val client = fakeClient { url ->
            when {
                "cerebras.ai" in url -> {
                    called.add("cerebras")
                    404 to """{"error":{"message":"model_not_found"}}"""
                }
                "mistral.ai" in url -> {
                    called.add("mistral")
                    401 to """{"error":{"message":"invalid api key"}}"""
                }
                "api.groq.com" in url -> {
                    called.add("groq")
                    200 to okOpenAiReply("from groq")
                }
                else -> 200 to okOpenAiReply("other")
            }
        }
        val chain = ProviderChain(rateLimitManager, client)
        val settings = allKeysSettings()

        val first = chain.chatCompletion(listOf(ChatTurnMessage("user", "first")), false, settings)
        assertEquals("from groq", (first as TextChatOutcome.Reply).content)
        assertTrue(rateLimitManager.isSessionDisabled("cerebras_llm"))
        assertTrue(rateLimitManager.isSessionDisabled("mistral_llm"))
        assertEquals(listOf("cerebras", "mistral", "groq"), called)

        called.clear()
        val second = chain.chatCompletion(listOf(ChatTurnMessage("user", "second")), false, settings)
        assertEquals("from groq", (second as TextChatOutcome.Reply).content)
        assertEquals("Disabled providers must be skipped on next turn", listOf("groq"), called)

        // Updating API key/model clears session disable automatically
        val updated = settings.copy(mistralApiKey = "new-valid-key")
        assertFalse(rateLimitManager.isSessionDisabled("mistral_llm", "https://api.mistral.ai/v1|mistral-small-latest|${"new-valid-key".hashCode()}"))
        assertTrue(chain.orderedChainIds(updated).contains("mistral_llm"))
    }

    @Test
    fun uiTreePromptTrimmer_keepsOnlyEssentialInteractiveElements() {
        val snapshot = UiSnapshot(
            packageName = "org.telegram.messenger",
            nodes = listOf(
                UiNode(id = 1, text = "", contentDescription = "", className = "FrameLayout", viewId = "org.telegram.messenger:id/bg", clickable = false, editable = false, scrollable = false, bounds = Rect(0, 0, 100, 100)),
                UiNode(id = 2, text = "Search", contentDescription = "Search messages", className = "EditText", viewId = "org.telegram.messenger:id/search_src_text", clickable = true, editable = true, scrollable = false, bounds = Rect(0, 0, 100, 50)),
                UiNode(id = 3, text = "Download", contentDescription = "", className = "Button", viewId = "org.telegram.messenger:id/btn_dl", clickable = true, editable = false, scrollable = false, bounds = Rect(0, 60, 100, 100)),
                UiNode(id = 4, text = "A".repeat(120), contentDescription = "", className = "TextView", viewId = "org.telegram.messenger:id/long_desc", clickable = false, editable = false, scrollable = false, bounds = Rect(0, 110, 100, 180))
            )
        )
        val trimmed = UiTreePromptTrimmer.toCompactPrompt(snapshot)
        assertTrue(trimmed.contains("search_src_text"))
        assertTrue(trimmed.contains("Download"))
        assertFalse("Empty non-interactive container must be omitted", trimmed.contains("bg"))
        assertFalse("Very long non-interactive prose must be omitted", trimmed.contains("long_desc"))
    }

    @Test
    fun fastCommandRouter_handlesLocalCommandsWithoutCloudLlm() {
        assertTrue(FastCommandRouter.parse("open whatsapp") is ParsedLocalCommand.OpenActivity)
        assertTrue(FastCommandRouter.parse("turn on wifi") is ParsedLocalCommand.WifiToggle)
        assertTrue(FastCommandRouter.parse("call mom") is ParsedLocalCommand.CallContact)
    }
}
