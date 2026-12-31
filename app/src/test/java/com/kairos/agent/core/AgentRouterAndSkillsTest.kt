package com.kairos.agent.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.skills.MorningBriefSkill
import com.kairos.agent.skills.MorningWakeupScheduler
import com.kairos.agent.skills.SpotifyUriConfig
import com.kairos.agent.skills.WebSearchSpeakSkill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentRouterAndSkillsTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun apiKeyProvider_ignoresPlaceholders_andPrefersSharedPrefsOverride() {
        ApiKeyProvider.clearTavilyKeyOverride(context)
        assertFalse(ApiKeyProvider.isUsableKey(""))
        assertFalse(ApiKeyProvider.isUsableKey("tvly-your-key-here"))
        assertFalse(ApiKeyProvider.isUsableKey("YOUR_TAVILY_API_KEY"))
        assertTrue(ApiKeyProvider.isUsableKey("tvly-live-1234567890"))

        ApiKeyProvider.setTavilyKeyOverride(context, "tvly-override-987654321")
        assertEquals("tvly-override-987654321", ApiKeyProvider.getTavilyKey(context))
        assertTrue(ApiKeyProvider.hasTavilyKey(context))
        ApiKeyProvider.clearTavilyKeyOverride(context)
    }

    @Test
    fun agentRouter_parsesStrictJson_andFastMatchesAllLocalTools() {
        val parsed = AgentRouter.parseToolCallJson(
            """```json
            {"tool":"whatsapp_send","args":{"contact":"Hamraz","message":"On my way"}}
            ```"""
        )
        assertNotNull(parsed)
        assertEquals("whatsapp_send", parsed!!.tool)
        assertEquals("Hamraz", parsed.args.getString("contact"))
        assertEquals("On my way", parsed.args.getString("message"))
        assertNull(AgentRouter.parseToolCallJson("not json at all"))

        assertEquals("morning_brief", AgentRouter.fastMatchLocal("morning brief")?.tool)
        assertEquals("start_wakeup_checker", AgentRouter.fastMatchLocal("start wakeup checker")?.tool)
        assertEquals("system_status", AgentRouter.fastMatchLocal("system status")?.tool)
        assertEquals("focus", AgentRouter.fastMatchLocal("play focus music")?.args?.getString("mood"))
        assertEquals("intense", AgentRouter.fastMatchLocal("play intense workout music")?.args?.getString("mood"))
        assertEquals("web_search_and_speak", AgentRouter.fastMatchLocal("search Kotlin coroutines")?.tool)
        assertEquals(
            "Dune",
            AgentRouter.fastMatchLocal("download movie Dune")?.args?.getString("query")
        )
        assertEquals(
            "https://example.com",
            AgentRouter.fastMatchLocal("open https://example.com")?.args?.getString("url")
        )
    }

    @Test
    fun spotifyUriConfig_normalizesMoods_andSupportsCustomOverrides() {
        assertEquals("focus", SpotifyUriConfig.normalizeMood("Deep study focus"))
        assertEquals("intense", SpotifyUriConfig.normalizeMood("heavy workout"))
        assertEquals("alarm", SpotifyUriConfig.normalizeMood("morning alarm"))
        assertEquals("default", SpotifyUriConfig.normalizeMood("random"))

        SpotifyUriConfig.setCustomMoodUri(context, "intense", "spotify:playlist:1234567890")
        val (mood, uri) = SpotifyUriConfig.resolveUri(context, "intense")
        assertEquals("intense", mood)
        assertEquals("spotify:playlist:1234567890", uri)
        SpotifyUriConfig.setCustomMoodUri(context, "intense", "")
    }

    @Test
    fun webSearchAndMorningBriefHelpers_cleanMarkdown_andClampDuration() {
        val raw = "**Kochi** is a *port city* in Kerala. It is known for backwaters. It has a tropical climate."
        val twoSentences = WebSearchSpeakSkill.trimToTwoSentences(raw)
        assertFalse(twoSentences.contains("*"))
        assertEquals("Kochi is a port city in Kerala. It is known for backwaters.", twoSentences)

        assertEquals("clear skies", MorningBriefSkill.wmoWeatherDescription(0))
        assertEquals("rain showers", MorningBriefSkill.wmoWeatherDescription(80))

        val longText = (1..140).joinToString(" ") { "word$it" }
        val clamped = MorningBriefSkill.clampTo45Seconds(longText, maxWords = 95)
        assertEquals(95, clamped.split(Regex("""\s+""")).size)
        assertTrue(clamped.endsWith("."))

        MorningWakeupScheduler.setLuminanceThreshold(context, 110.0)
        assertEquals(110.0, MorningWakeupScheduler.getLuminanceThreshold(context), 0.1)
    }

    @Test
    fun askInstalledAi_routesGeminiAndClaude_andResolvesPackages() {
        assertEquals("gemini", com.kairos.agent.skills.AskInstalledAiSkill.normalizeTarget("Google Gemini"))
        assertEquals("claude", com.kairos.agent.skills.AskInstalledAiSkill.normalizeTarget("Anthropic Claude"))
        assertEquals(
            "com.google.android.apps.bard",
            com.kairos.agent.skills.AskInstalledAiSkill.packageForTarget("gemini")
        )
        assertEquals(
            "com.anthropic.claude",
            com.kairos.agent.skills.AskInstalledAiSkill.packageForTarget("claude")
        )

        val geminiCall = AgentRouter.fastMatchLocal("ask Gemini to explain quantum entanglement")
        assertNotNull(geminiCall)
        assertEquals("ask_installed_ai", geminiCall!!.tool)
        assertEquals("gemini", geminiCall.args.getString("target"))
        assertEquals("explain quantum entanglement", geminiCall.args.getString("prompt"))

        val claudeCall = AgentRouter.fastMatchLocal("ask Claude: refactor this Kotlin coroutine")
        assertNotNull(claudeCall)
        assertEquals("ask_installed_ai", claudeCall!!.tool)
        assertEquals("claude", claudeCall.args.getString("target"))
        assertEquals("refactor this Kotlin coroutine", claudeCall.args.getString("prompt"))
    }

    @Test
    fun patches_tavilySource_telegramIntercept_and503NonFatal() {
        ApiKeyProvider.setTavilyKeyOverride(context, "tvly-override-987654321")
        assertEquals("override", ApiKeyProvider.getTavilyKeySource(context))
        ApiKeyProvider.clearTavilyKeyOverride(context)
        assertTrue(ApiKeyProvider.getTavilyKeySource(context) in setOf("buildconfig", "missing"))

        val slots = com.kairos.agent.teach.TelegramTo1DmSkill.parseCommand("download Interstellar from telegram")
        assertNotNull(slots)
        assertEquals("Interstellar", slots!!.query)

        assertTrue(com.kairos.agent.brain.isTransientOverloadError("HTTP 503 (gemini-3.5-flash): overloaded"))
        assertTrue(com.kairos.agent.brain.isTransientOverloadError("Service Unavailable"))
        assertFalse(com.kairos.agent.brain.isTransientOverloadError("HTTP 401 unauthorized"))
    }
}
