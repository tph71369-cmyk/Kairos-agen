package com.kairos.agent.brain

import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import com.kairos.agent.core.DebugLog
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.DeviceIntents
import com.kairos.agent.device.ShizukuShellExecutor
import com.kairos.agent.memory.FactEntity
import com.kairos.agent.memory.MemoryCategories
import com.kairos.agent.memory.MemoryRepository
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * Deterministic zero-LLM local slot parser executed BEFORE TaskSpec, Planner,
 * local-only blocks, or cloud circuit breakers.
 *
 * Covers:
 * - kill_switch
 * - study_mode
 * - wifi_toggle
 * - hotspot_toggle
 * - force_stop_app
 * - open_activity
 * - send_message (text & voice note)
 */
sealed interface ParsedLocalCommand {
    val toolName: String

    data object KillSwitch : ParsedLocalCommand {
        override val toolName = "kill_switch"
    }

    data class StudyMode(val enabled: Boolean = true) : ParsedLocalCommand {
        override val toolName = "study_mode"
    }

    data class WifiToggle(val enabled: Boolean) : ParsedLocalCommand {
        override val toolName = "wifi_toggle"
    }

    data class HotspotToggle(val enabled: Boolean) : ParsedLocalCommand {
        override val toolName = "hotspot_toggle"
    }

    data class ForceStopApp(val appQuery: String) : ParsedLocalCommand {
        override val toolName = "force_stop_app"
    }

    data class OpenActivity(val appQuery: String) : ParsedLocalCommand {
        override val toolName = "open_activity"
    }

    data class MemoryRemember(val pairs: List<Pair<String, String>>) : ParsedLocalCommand {
        override val toolName = "memory.remember"
    }

    data class TelegramBotDeepLink(
        val botQuery: String,
        val message: String? = null,
        val isDownloadRequest: Boolean = false
    ) : ParsedLocalCommand {
        override val toolName = "telegram.deep_link"
    }

    data class SendMessage(
        val isVoiceNote: Boolean,
        val channel: String,
        val contact: String?,
        val body: String?,
        val audioMode: AudioMode? = null,
        val rawSlots: Map<String, String> = emptyMap()
    ) : ParsedLocalCommand {
        override val toolName = if (isVoiceNote) "send_voice_message" else "send_message"

        val isCompleteDirectText: Boolean
            get() = !isVoiceNote && !contact.isNullOrBlank() && !body.isNullOrBlank()
    }

    data class CallContact(
        val contact: String,
        val isVideo: Boolean = false,
        val appHint: String? = null,
        val simSlotHint: Int? = null,
        val message: String? = null,
        val speakModeOverride: com.kairos.agent.core.CallSpeakMode? = null,
        val needsMessagePrompt: Boolean = false
    ) : ParsedLocalCommand {
        override val toolName = "call_contact"
    }

    data class SetAlarm(val time: String, val label: String = "Kairos Alarm") : ParsedLocalCommand {
        override val toolName = "set_alarm"
    }

    data class SetTimer(val seconds: Int, val label: String = "Kairos Timer") : ParsedLocalCommand {
        override val toolName = "set_timer"
    }

    data class PlayMedia(val query: String, val app: String? = null) : ParsedLocalCommand {
        override val toolName = "play_media_search"
    }

    data class DraftWhatsApp(
        val recipient: String,
        val message: String,
        val isSelf: Boolean = false
    ) : ParsedLocalCommand {
        override val toolName = "draft_whatsapp"
    }

    data class DraftEmail(
        val to: String = "",
        val subject: String = "",
        val body: String = ""
    ) : ParsedLocalCommand {
        override val toolName = "draft_email"
    }

    data class CreateCalendarEvent(
        val title: String,
        val dateHint: String = "",
        val timeHint: String = "",
        val allDay: Boolean = true
    ) : ParsedLocalCommand {
        override val toolName = "add_calendar_event"
    }
}

object FastCommandRouter {

    private val forceStopRegex = Regex(
        """^(?:force\s+stop|forcestop|kill\s+app|kill|close\s+app)\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val directSendRegex = Regex(
        """^(?:send\s+(?:a\s+|an\s+)?)?(sms|whatsapp|wa|telegram|tg|message|msg|text|chat)\s+(?:to\s+)?(.+?)(?:\s+(?:saying|that\s+says|with\s+message|with\s+text|text|msg)\s+|\s*:\s*)["']?(.+?)["']?$""",
        RegexOption.IGNORE_CASE
    )

    private val directSendChannelFirstRegex = Regex(
        """^send\s+(?:a\s+|an\s+)?(message|msg|text|sms)\s+(?:on|in|via)\s+(whatsapp|watsap|whastapp|wa|telegram|telgram|tg|sms)\s+to\s+(.+?)(?:\s+(?:saying|that\s+says|with\s+message|with\s+text|text|msg)\s+|\s*:\s*)["']?(.+?)["']?$""",
        RegexOption.IGNORE_CASE
    )

    // Matches "send hi to hamraz in WhatsApp", "send hello world to mom on wa", "send on my way to rahul via sms"
    private val directSendBodyFirstRegex = Regex(
        """^send\s+["']?(.+?)["']?\s+to\s+(.+?)\s+(?:on|in|via)\s+(whatsapp|watsap|whastapp|wa|telegram|telgram|tg|sms)$""",
        RegexOption.IGNORE_CASE
    )

    // Manglish: "hamraz nu hi ayakkuka whatsapp il"
    private val manglishSendRegex = Regex(
        """^(.+?)\s+(?:nu|kku|ku)\s+(.+?)\s+(?:ayakkuka|ayakku|ayacku|aykku|send)(?:\s+(whatsapp|watsap|whastapp|wa|telegram|telgram|tg|sms)(?:\s+il)?)?$""",
        RegexOption.IGNORE_CASE
    )

    private val playMediaInAppRegex = Regex(
        """^(?:please\s+)?(?:play|kelppikku|kelpikku)\s+(.+?)(?:\s+(?:on|in|via)\s+(youtube|spotify|chrome|music))?$""",
        RegexOption.IGNORE_CASE
    )

    private val callRegex = Regex(
        """^(?:please\s+)?(?:(video|voice)\s+)?(?:call|dial|phone|vilikkuka|vilikku)\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val alarmRegex = Regex(
        """^(?:please\s+)?(?:(?:set\s+(?:an?\s+)?alarm(?:\s+for|\s+at)?|alarm\s+(?:for|at))\s+(.+)|(?:set\s+(?:an?\s+)?)?(\d{1,2}(?::\d{2})?\s*(?:am|pm)?)\s+alarm)$""",
        RegexOption.IGNORE_CASE
    )

    private val timerRegex = Regex(
        """^(?:please\s+)?(?:set\s+(?:a\s+)?timer(?:\s+for)?|timer(?:\s+for)?)\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val draftWhatsAppRegex = Regex(
        """^(?:please\s+)?(?:draft|compose|prepare|write)\s+(?:a\s+)?(?:whatsapp|wa)\s+(?:message|msg|text)?\s*(?:to|for)\s+(myself|me|self|[A-Za-z0-9+._\s-]{2,40}?)(?:\s+(?:saying|that\s+says|with\s+(?:message|text)|text|msg)\s+|\s*:\s*|\s*-\s*)?["']?(.+?)?["']?$""",
        RegexOption.IGNORE_CASE
    )

    private val draftEmailRegex = Regex(
        """^(?:please\s+)?(?:draft|compose|prepare|write)\s+(?:an?\s+)?(?:email|mail)(?:\s+to\s+([^\s]+@[^\s]+|[A-Za-z0-9._\s-]+?))?(?:\s+subject\s+(.+?))?(?:\s+(?:body|saying|message|text)\s+(.+))?$""",
        RegexOption.IGNORE_CASE
    )

    private val studyModeOnPhrases = setOf(
        "study mode",
        "study mode on",
        "start study mode",
        "enable study mode",
        "run study mode",
        "turn on study mode",
        "turn study mode on",
        "activate study mode",
        "study time",
        "focus study",
        "പഠന മോഡ്",
        "പഠന മോഡ് ഓൺ",
        "പഠന മോഡ് തുടങ്ങുക"
    )

    private val studyModeOffPhrases = setOf(
        "study mode off",
        "disable study mode",
        "turn off study mode",
        "turn study mode off",
        "stop study mode",
        "end study mode",
        "exit study mode",
        "deactivate study mode",
        "പഠന മോഡ് നിർത്തുക",
        "പഠന മോഡ് ഓഫ്"
    )

    private val studyModeOnPrefixRegex = Regex(
        """^(?:study\s+mode\s+on|enable\s+study\s+mode|start\s+study\s+mode|turn\s+on\s+study\s+mode)\s+(?:for\s+)?(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val compoundMarkers = listOf(
        " then ", " download ", " copy ", " paste ", " join ", " forward "
    )

    private val urlRegex = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
    private val gluedUrlRegex = Regex("""([A-Za-z0-9])(https?://)""", RegexOption.IGNORE_CASE)
    private val telegramUrlHandleRegex = Regex("""(?:https?://)?t\.me/([A-Za-z0-9_]{3,})""", RegexOption.IGNORE_CASE)
    private val memorySaveMidRegex = Regex(
        """\b(?:save\s+(?:both|these|this|it|them)?\s*(?:to|in|into)\s+memory|remember\s+(?:both|these|this|them)|keep\s+(?:both|these|this|it|them)?\s*(?:in|to)\s+memory|store\s+(?:both|these|this|it|them)?\s*(?:in|to)\s+memory)\b""",
        RegexOption.IGNORE_CASE
    )
    private val memoryPrefixList = listOf(
        "remember that ", "remember these bots ", "remember these ", "remember this ", "remember ",
        "save that ", "save this in memory ", "save this to memory ", "save this ",
        "save in memory ", "save to memory ", "note that ", "note this ",
        "keep this ", "store this ", "ormakkuka ", "ഓർക്കുക "
    )
    private val openTelegramBotAndSendRegex = Regex(
        """^(?:please\s+)?(?:open|launch|go\s+to)\s+telegram\s+(?:and|,|then)\s+(?:open|go\s+to|start|use|message)\s+(.+?)(?:\s+(?:and|,|then)\s+(?:send|search|ask|type|write|get|find)\s+(.+))?$""",
        RegexOption.IGNORE_CASE
    )
    private val openBotInTelegramRegex = Regex(
        """^(?:please\s+)?(?:open|launch|go\s+to|use)\s+([A-Za-z0-9_@.\s-]{2,40}?\s*bot)\s+(?:in|on|via)\s+telegram(?:\s+(?:and|,|then)\s+(?:send|search|ask|type|write|get|find)\s+(.+))?$""",
        RegexOption.IGNORE_CASE
    )
    private val downloadFromTelegramRegex = Regex(
        """^(?:please\s+)?(?:download|get)\s+(.+?)\s+(?:from|on|in)\s+telegram(?:\s+app)?$""",
        RegexOption.IGNORE_CASE
    )
    private val explicitTelegramBotRegex = Regex(
        """^(?:please\s+)?(?:open|go\s+to|message|send\s+to|use)?\s*(https?://t\.me/[A-Za-z0-9_]{3,}|@[A-Za-z0-9_]{3,}bot)(?:\s+(?:and|,|then)?\s*(?:send|search|ask|type|write|get|find)\s+(.+))?$""",
        RegexOption.IGNORE_CASE
    )

    fun parse(rawInput: String, language: String = "en"): ParsedLocalCommand? {
        val text = rawInput.trim()
        if (text.isEmpty()) return null
        val normalizedText = normalizeCommonTypos(text)
        val lower = normalizedText.lowercase(Locale.US).trimEnd('.', '!', '?').replace(Regex("\\s+"), " ")
        val isMl = language == "ml" || text.any { it.code in 0x0D00..0x0D7F }
        val lang = if (isMl) "ml" else "en"

        // 1. kill_switch (highest priority, never blocked)
        if (ShizukuPresetRegistry.isKillSwitch(lower, text)) {
            return ParsedLocalCommand.KillSwitch
        }

        // 1.5 memory.remember (MUST run BEFORE any URL/Share/Open/PendingTask intent!)
        if (isMemorySaveCommand(text)) {
            val pairs = extractMemoryPairs(text)
            if (pairs.isNotEmpty()) {
                return ParsedLocalCommand.MemoryRemember(pairs)
            }
        }

        // 2. study_mode on/off (deterministic local execution, never blocked by local_only or circuit breaker)
        parseStudyMode(lower, text)?.let { enabled ->
            return ParsedLocalCommand.StudyMode(enabled)
        }

        // 3. wifi_toggle
        parseWifiToggle(lower)?.let { enabled ->
            return ParsedLocalCommand.WifiToggle(enabled)
        }

        // 4. hotspot_toggle
        parseHotspotToggle(lower)?.let { enabled ->
            return ParsedLocalCommand.HotspotToggle(enabled)
        }

        // 5. force_stop_app
        forceStopRegex.matchEntire(text.trimEnd('.', '!', '?'))?.let { m ->
            val target = m.groupValues[1].trim()
            if (target.isNotEmpty() && compoundMarkers.none { it in lower }) {
                return ParsedLocalCommand.ForceStopApp(target)
            }
        }

        // 5.5 Telegram bot deep-link (resolves saved t.me/ bots before falling back to open_app or dialog)
        parseTelegramBotCommand(text)?.let { return it }

        // 5.6 Multi-step or compound commands go straight to the AgentBrain planner loop (never swallow in single-step router).
        if (isMultiStepOrCompound(text)) {
            return null
        }

        // 5.7 Calendar events MUST run before alarm/open_app so "event" never sets an alarm or only opens Calendar.
        parseCalendarEventCommand(normalizedText)?.let { return it }

        // 5.8 Safe drafts (never auto-send) — covers "draft a message myself saying hi", WhatsApp, SMS, and Email.
        parseDraftCommand(normalizedText)?.let { return it }

        // 6. send_message (text & voice note)
        parseSendMessage(normalizedText, lang)?.let { return it }

        // 6b. call / video call (EN / Manglish), including optional "on <app>", "on SIM 2", "and say <msg>", and inline speaker/cloud overrides
        callRegex.matchEntire(normalizedText.trimEnd('.', '!', '?'))?.let { m ->
            val isVideo = m.groupValues[1].equals("video", ignoreCase = true)
            val rawTarget = m.groupValues[2].trim()
            val hasSayClause = Regex("""\b(?:and|to)\s+say\b""", RegexOption.IGNORE_CASE).containsMatchIn(rawTarget)
            if (rawTarget.isNotBlank() && (hasSayClause || compoundMarkers.none { it in lower })) {
                val details = parseCallCommandDetails(rawTarget)
                if (details.contact.isNotBlank()) {
                    return ParsedLocalCommand.CallContact(
                        contact = details.contact,
                        isVideo = isVideo,
                        appHint = details.appHint,
                        simSlotHint = details.simSlotHint,
                        message = details.message,
                        speakModeOverride = details.speakModeOverride,
                        needsMessagePrompt = details.needsMessagePrompt
                    )
                }
            }
        }

        // 6c. set_alarm / set_timer (NEVER match calendar/event commands as alarms!)
        val mentionsEventOnly = Regex("""\b(?:event|calendar|meeting|appointment)\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower) &&
            !Regex("""\balarm\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower)
        if (!mentionsEventOnly) {
            alarmRegex.matchEntire(normalizedText.trimEnd('.', '!', '?'))?.let { m ->
                val rawTime = m.groupValues[1].ifBlank { m.groupValues[2] }.trim()
                if (Regex("""\d{1,2}(?::\d{2})?\s*(?:am|pm)?""", RegexOption.IGNORE_CASE).containsMatchIn(rawTime)) {
                    return ParsedLocalCommand.SetAlarm(rawTime)
                }
            }
        }
        timerRegex.matchEntire(normalizedText.trimEnd('.', '!', '?'))?.let { m ->
            val secs = PendingTaskManager.parseDurationSeconds(m.groupValues[1])
            if (secs != null && secs > 0) {
                return ParsedLocalCommand.SetTimer(secs)
            }
        }

        // 6d. play <query> in <app>
        playMediaInAppRegex.matchEntire(normalizedText.trimEnd('.', '!', '?'))?.let { m ->
            val query = m.groupValues[1].trim()
            val app = m.groupValues[2].trim().takeIf { it.isNotBlank() }
            if (query.isNotBlank() && compoundMarkers.none { it in lower }) {
                return ParsedLocalCommand.PlayMedia(query = query, app = app)
            }
        }

        // 7. open_activity (EN / Manglish "thurakku")
        val manglishOpen = Regex("""^(.+?)\s+(?:thurakku|thurakkuka|open\s+cheyyu)$""", RegexOption.IGNORE_CASE)
            .matchEntire(normalizedText.trimEnd('.', '!', '?'))
            ?.groupValues?.get(1)?.trim()
        val openQuery = manglishOpen ?: ShizukuPresetRegistry.extractOpenAppQuery(normalizedText)
        openQuery?.let { query ->
            return ParsedLocalCommand.OpenActivity(query)
        }

        return null
    }

    fun isMemorySaveCommand(raw: String): Boolean {
        val trimmed = raw.trim().trimEnd('.', '!', '?')
        val lower = trimmed.lowercase(Locale.US)
        if (lower.startsWith("forget ") || lower.startsWith("recall ") ||
            lower.startsWith("what do you remember") || lower.startsWith("do you remember")
        ) {
            return false
        }
        return memoryPrefixList.any { lower.startsWith(it) } || memorySaveMidRegex.containsMatchIn(trimmed)
    }

    fun extractMemoryPairs(raw: String): List<Pair<String, String>> {
        val normalized = normalizeMemoryInput(raw)
        if (normalized.isEmpty()) return emptyList()

        // URL-aware multi-pair parser: NEVER split on ':' inside '://'
        val urlMatches = urlRegex.findAll(normalized).toList()
        if (urlMatches.isNotEmpty()) {
            val out = mutableListOf<Pair<String, String>>()
            var cursor = 0
            for (m in urlMatches) {
                val rawUrl = m.value.trimEnd(',', '.', ';', ')', ']')
                val labelRaw = normalized.substring(cursor, m.range.first)
                val label = cleanMemoryLabel(labelRaw).ifBlank {
                    inferLabelFromUrl(rawUrl)
                }
                if (rawUrl.isNotBlank()) {
                    out.add(label to rawUrl)
                }
                cursor = m.range.last + 1
            }
            return out
        }

        // Non-URL single fact fallback
        val stripped = stripMemoryFraming(normalized)
        if (stripped.isBlank()) return emptyList()
        val pair = splitNonUrlFactPair(stripped)
        return listOf(pair)
    }

    fun parseTelegramBotCommand(raw: String): ParsedLocalCommand.TelegramBotDeepLink? {
        val cleaned = normalizeCommonTypos(raw.trim().trimEnd('.', '!', '?'))
        if (cleaned.isEmpty() || isMemorySaveCommand(cleaned)) return null

        openTelegramBotAndSendRegex.matchEntire(cleaned)?.let { m ->
            val botQuery = m.groupValues[1].trim()
            val msg = m.groupValues.getOrNull(2)?.trim()?.takeIf { it.isNotBlank() }
            if (botQuery.isNotBlank()) {
                return ParsedLocalCommand.TelegramBotDeepLink(botQuery = botQuery, message = msg)
            }
        }
        openBotInTelegramRegex.matchEntire(cleaned)?.let { m ->
            val botQuery = m.groupValues[1].trim()
            val msg = m.groupValues.getOrNull(2)?.trim()?.takeIf { it.isNotBlank() }
            if (botQuery.isNotBlank()) {
                return ParsedLocalCommand.TelegramBotDeepLink(botQuery = botQuery, message = msg)
            }
        }
        explicitTelegramBotRegex.matchEntire(cleaned)?.let { m ->
            val botQuery = m.groupValues[1].trim()
            val msg = m.groupValues.getOrNull(2)?.trim()?.takeIf { it.isNotBlank() }
            if (botQuery.isNotBlank()) {
                return ParsedLocalCommand.TelegramBotDeepLink(botQuery = botQuery, message = msg)
            }
        }
        downloadFromTelegramRegex.matchEntire(cleaned)?.let { m ->
            val item = m.groupValues[1].trim()
            if (item.isNotBlank()) {
                return ParsedLocalCommand.TelegramBotDeepLink(
                    botQuery = "download",
                    message = item,
                    isDownloadRequest = true
                )
            }
        }
        return null
    }

    fun resolveTelegramBotFromFacts(botQuery: String, facts: List<FactEntity>): Pair<String, String>? {
        // Direct t.me/ URL or @handlebot supplied inline
        telegramUrlHandleRegex.find(botQuery)?.let { m ->
            val handle = m.groupValues[1]
            return handle to handle
        }
        val directAt = Regex("""^@([A-Za-z0-9_]{3,})$""").matchEntire(botQuery.trim())
        if (directAt != null) {
            val handle = directAt.groupValues[1]
            return handle to handle
        }

        val botFacts = facts.mapNotNull { fact ->
            val handle = telegramUrlHandleRegex.find(fact.value)?.groupValues?.get(1) ?: return@mapNotNull null
            Triple(fact.key, handle, fact.key.lowercase(Locale.US))
        }
        if (botFacts.isEmpty()) return null

        val queryLower = botQuery.lowercase(Locale.US)
        val queryTokens = queryLower
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 && it !in setOf("bot", "the", "in", "on", "to", "open", "telegram") }

        val ranked = botFacts.mapNotNull { (key, handle, keyLower) ->
            val handleLower = handle.lowercase(Locale.US)
            val keyTokens = keyLower.split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }.toSet()
            var score = 0
            if (queryLower == keyLower || queryLower == handleLower) score += 100
            for (tok in queryTokens) {
                if (tok in handleLower) score += 40
                if (tok in keyTokens) score += 30
                else if (tok.length >= 3 && keyLower.contains(tok)) score += 20
            }
            if (score == 0 && queryLower == "download" && "movie" in keyLower) score += 10
            if (score > 0) Triple(key, handle, score) else null
        }.maxByOrNull { it.third }

        return ranked?.let { it.first to it.second }
    }

    fun matchesHighConfidence(
        rawInput: String,
        context: Context,
        voiceMacroStore: VoiceMacroStore? = null
    ): Boolean {
        val parsed = parse(rawInput)
        if (parsed != null) {
            return when (parsed) {
                is ParsedLocalCommand.OpenActivity -> {
                    val apps = AppMatcher.listLaunchableApps(context)
                    AppMatcher.match(parsed.appQuery, apps) is AppMatchResult.Exact
                }
                else -> true
            }
        }
        return voiceMacroStore?.findMatch(rawInput) != null
    }

    fun isProtectedAction(rawInput: String): Boolean {
        val cmd = parse(rawInput) ?: return false
        return cmd is ParsedLocalCommand.SendMessage ||
            cmd is ParsedLocalCommand.StudyMode ||
            cmd is ParsedLocalCommand.MemoryRemember
    }

    /** Parses "Amma on WhatsApp", "Rahul via Telegram", "9876543210 on SIM 2". */
    fun parseCallTargetAndApp(rawTarget: String): Triple<String, String?, Int?> {
        val cleaned = rawTarget.trim().trimEnd('.', '!', '?')
        val appMatch = Regex(
            """^(.+?)\s+(?:on|via|using|in|with)\s+(whatsapp\s+business|wa\s+business|whatsapp|watsap|whastapp|wa|telegram|telgram|tg|signal|google\s+meet|meet|duo|truecaller|sim\s*[12]|sim|phone|dialer)$""",
            RegexOption.IGNORE_CASE
        ).matchEntire(cleaned)
        if (appMatch != null) {
            val contact = appMatch.groupValues[1].trim()
            val rawApp = appMatch.groupValues[2].trim().lowercase(Locale.US)
            val simSlot = when {
                rawApp.replace(" ", "") == "sim1" -> 0
                rawApp.replace(" ", "") == "sim2" -> 1
                else -> null
            }
            val appHint = when {
                simSlot != null -> "SIM ${simSlot + 1}"
                rawApp in setOf("wa", "watsap", "whastapp") -> "whatsapp"
                rawApp in setOf("tg", "telgram") -> "telegram"
                else -> rawApp
            }
            return Triple(contact, appHint, simSlot)
        }
        return Triple(cleaned, null, null)
    }

    data class CallCommandDetails(
        val contact: String,
        val appHint: String? = null,
        val simSlotHint: Int? = null,
        val message: String? = null,
        val speakModeOverride: com.kairos.agent.core.CallSpeakMode? = null,
        val needsMessagePrompt: Boolean = false
    )

    /**
     * Parses:
     * - "Amma on WhatsApp"
     * - "Amma and say I will be late"
     * - "Amma on speaker and say I am outside"
     * - "Amma silently and say I will be late" / "Amma via cloud and say ..."
     * - "Amma and say" (sets needsMessagePrompt = true)
     */
    fun parseCallCommandDetails(rawTarget: String): CallCommandDetails {
        var working = rawTarget.trim().trimEnd('.', '!', '?')
        var override: com.kairos.agent.core.CallSpeakMode? = null

        val speakerRegex = Regex("""\b(?:on|via|using|with)\s+(?:the\s+)?speaker(?:phone)?\b|\bon\s+loud\s*speaker\b""", RegexOption.IGNORE_CASE)
        val cloudRegex = Regex("""\b(?:silently|quietly|via\s+cloud(?:\s+tts)?|by\s+cloud(?:\s+tts)?|using\s+cloud(?:\s+tts)?|cloud\s+tts)\b""", RegexOption.IGNORE_CASE)

        val speakerMatch = speakerRegex.find(working)
        val cloudMatch = cloudRegex.find(working)
        when {
            cloudMatch != null && (speakerMatch == null || cloudMatch.range.first <= speakerMatch.range.first) -> {
                override = com.kairos.agent.core.CallSpeakMode.CLOUD_TTS
                working = working.removeRange(cloudMatch.range).replace(Regex("""\s+"""), " ").trim()
            }
            speakerMatch != null -> {
                override = com.kairos.agent.core.CallSpeakMode.ON_DEVICE_SPEAKERPHONE
                working = working.removeRange(speakerMatch.range).replace(Regex("""\s+"""), " ").trim()
            }
        }

        val sayWithBody = Regex("""^(.+?)\s+(?:and|to)\s+say\s+(.+)$""", RegexOption.IGNORE_CASE).matchEntire(working)
        val sayEmpty = Regex("""^(.+?)\s+(?:and|to)\s+say\s*$""", RegexOption.IGNORE_CASE).matchEntire(working)
        val targetPart: String
        val message: String?
        val needsPrompt: Boolean
        when {
            sayWithBody != null -> {
                targetPart = sayWithBody.groupValues[1].trim()
                message = sayWithBody.groupValues[2].trim().trim('"', '\'').takeIf { it.isNotBlank() }
                needsPrompt = message == null
            }
            sayEmpty != null -> {
                targetPart = sayEmpty.groupValues[1].trim()
                message = null
                needsPrompt = true
            }
            else -> {
                targetPart = working
                message = null
                needsPrompt = false
            }
        }

        // Also strip trailing override inside message if user said "... and say hi silently"
        val cleanMsg = if (message != null && override == null) {
            when {
                speakerRegex.containsMatchIn(message) -> {
                    override = com.kairos.agent.core.CallSpeakMode.ON_DEVICE_SPEAKERPHONE
                    speakerRegex.replace(message, "").replace(Regex("""\s+"""), " ").trim()
                }
                cloudRegex.containsMatchIn(message) -> {
                    override = com.kairos.agent.core.CallSpeakMode.CLOUD_TTS
                    cloudRegex.replace(message, "").replace(Regex("""\s+"""), " ").trim()
                }
                else -> message
            }.takeIf { it.isNotBlank() }
        } else {
            message
        }

        val (cleanTarget, appHint, simSlot) = parseCallTargetAndApp(targetPart)
        return CallCommandDetails(
            contact = cleanTarget.trim(),
            appHint = appHint,
            simSlotHint = simSlot,
            message = cleanMsg,
            speakModeOverride = override,
            needsMessagePrompt = needsPrompt || (sayWithBody != null && cleanMsg == null)
        )
    }

    suspend fun execute(
        command: ParsedLocalCommand,
        rawInput: String,
        language: String,
        context: Context,
        shizuku: ShizukuShellExecutor?,
        presetRegistry: ShizukuPresetRegistry,
        toolRegistry: ToolRegistry?,
        voiceMacroStore: VoiceMacroStore?,
        onEnableShizukuPref: (() -> Unit)?,
        onProgress: (String) -> Unit,
        memoryRepository: MemoryRepository? = null,
        callActionExecutor: com.kairos.agent.device.CallActionExecutor? = null,
        settings: com.kairos.agent.core.KairosSettings = com.kairos.agent.core.KairosSettings(),
        onCallDisambiguation: ((String, List<com.kairos.agent.device.CallProviderOption>) -> Unit)? = null,
        onCallMessagePrompt: ((String, String?, Int?, com.kairos.agent.core.CallSpeakMode?, Boolean) -> Unit)? = null,
        onCloudCallFallback: ((String, String?, Int?, String) -> Unit)? = null
    ): FastPathResult? {
        val isMl = language == "ml" || rawInput.any { it.code in 0x0D00..0x0D7F }
        val lang = if (isMl) "ml" else "en"

        return when (command) {
            ParsedLocalCommand.KillSwitch -> {
                shizuku?.triggerEmergencyStop()
                val reply = if (isMl) "നിർത്തി. തയ്യാറായി നിൽക്കുന്നു." else "Halted. Standing by."
                FastPathResult(
                    toolTag = "preset.kill_switch",
                    replyText = reply,
                    spokenText = reply,
                    language = lang,
                    controlAction = ControlAction.STOP,
                    route = "fast_cmd",
                    forceLocalTts = true
                )
            }

            is ParsedLocalCommand.MemoryRemember -> {
                val repo = memoryRepository ?: return null
                val savedEntries = mutableListOf<String>()
                val rejectedEntries = mutableListOf<String>()
                val failedEntries = mutableListOf<String>()
                for ((key, value) in command.pairs) {
                    if (MemoryRepository.isNoisyFactFragment(key, value)) {
                        DebugLog.warn("FastCmd", "memory.remember rejected noisy fragment: \"$key\" = \"$value\"")
                        rejectedEntries.add(key.ifBlank { value })
                        continue
                    }
                    val category = if (value.contains("t.me/", ignoreCase = true) ||
                        listOf("music", "app", "prefer", "favourite", "favorite", "theme", "bot").any { it in key.lowercase(Locale.US) }
                    ) {
                        MemoryCategories.PREFERENCES
                    } else {
                        MemoryCategories.NOTES
                    }
                    val saved = repo.rememberFact(
                        key = key,
                        value = value,
                        category = category,
                        source = "explicit"
                    )
                    val verified = repo.verifyFactPersisted(saved.id, saved.value)
                    if (verified) {
                        savedEntries.add("${saved.key} = ${saved.value}")
                    } else {
                        failedEntries.add(saved.key)
                    }
                }
                val reply = when {
                    savedEntries.isNotEmpty() && failedEntries.isEmpty() -> {
                        val list = savedEntries.joinToString("; ")
                        if (isMl) "ഓർമ്മയിൽ സൂക്ഷിച്ചു: $list." else "Saved in memory: $list."
                    }
                    savedEntries.isNotEmpty() -> {
                        "Saved ${savedEntries.joinToString("; ")}. Failed to verify: ${failedEntries.joinToString(", ")}."
                    }
                    rejectedEntries.isNotEmpty() -> {
                        if (isMl) "അത് വ്യക്തമല്ല. ദയവായി പേരും മൂല്യവും വ്യക്തമായി പറയൂ." else "Ignored incomplete memory phrase. Please say the name and value clearly."
                    }
                    else -> {
                        if (isMl) "ഓർമ്മയിൽ സൂക്ഷിക്കാൻ കഴിഞ്ഞില്ല." else "Could not verify memory write."
                    }
                }
                val spoken = if (savedEntries.size > 1 && !isMl) {
                    "Saved ${savedEntries.size} items in memory."
                } else {
                    reply
                }
                DebugLog.info("FastCmd", "memory.remember verified=${savedEntries.size} rejected=${rejectedEntries.size} failed=${failedEntries.size}")
                FastPathResult(
                    toolTag = "memory.remember",
                    replyText = reply,
                    spokenText = spoken,
                    language = lang,
                    route = "fast_cmd",
                    forceLocalTts = true
                )
            }

            is ParsedLocalCommand.TelegramBotDeepLink -> {
                executeTelegramBotDeepLink(
                    command = command,
                    context = context,
                    memoryRepository = memoryRepository,
                    isMl = isMl,
                    lang = lang,
                    onProgress = onProgress
                )
            }

            is ParsedLocalCommand.StudyMode -> {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                val canToggleDnd = nm?.isNotificationPolicyAccessGranted == true
                if (command.enabled) {
                    val macro = voiceMacroStore?.findMatch("study mode")
                        ?: VoiceMacroStore.defaultMacros().first { it.id == "study_mode" }
                    val results = mutableListOf<String>()
                    var executed = 0
                    for (step in macro.steps) {
                        onProgress("Study Mode: $step")
                        val stepRes = presetRegistry.matchAndExecute(
                            rawInput = step,
                            detectedLanguage = lang,
                            shizuku = shizuku,
                            toolRegistry = toolRegistry,
                            onEnableShizukuPref = onEnableShizukuPref
                        )
                        if (stepRes != null) {
                            executed++
                            results.add(stepRes.replyText)
                        } else {
                            results.add("skipped($step)")
                        }
                    }
                    if (canToggleDnd) {
                        runCatching { nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY) }
                        results.add("DND priority on")
                    } else {
                        results.add("DND access not granted")
                    }
                    val durationSec = PendingTaskManager.parseDurationSeconds(rawInput)
                    if (durationSec != null && durationSec > 0) {
                        val timerOk = DeviceIntents.setTimer(context, durationSec, "Study Focus")
                        results.add(if (timerOk) "timer ${durationSec}s" else "timer failed")
                    }
                    val headsUp = if (!isMl) Persona.quietHeadsUp(context) else null
                    val summary = if (isMl) {
                        "സ്റ്റഡി മോഡ് ഓൺ ($executed/${macro.steps.size})."
                    } else {
                        val base = "Study mode engaged ($executed/${macro.steps.size}): ${results.joinToString("; ")}"
                        if (headsUp != null) "$base · $headsUp" else base
                    }
                    val spoken = if (isMl) {
                        summary
                    } else if (headsUp != null) {
                        "Study mode engaged. $headsUp"
                    } else {
                        "Study mode engaged."
                    }
                    DebugLog.info("FastCmd", summary)
                    FastPathResult(
                        toolTag = "preset.study_mode(on)",
                        replyText = summary,
                        spokenText = spoken,
                        language = lang,
                        route = "fast_cmd",
                        forceLocalTts = true
                    )
                } else {
                    val dndNote = if (canToggleDnd) {
                        runCatching { nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL) }
                        "DND restored"
                    } else {
                        "DND access not granted"
                    }
                    val summary = if (isMl) {
                        "സ്റ്റഡി മോഡ് ഓഫ്."
                    } else {
                        "Study mode disengaged ($dndNote)."
                    }
                    DebugLog.info("FastCmd", summary)
                    FastPathResult(
                        toolTag = "preset.study_mode(off)",
                        replyText = summary,
                        spokenText = if (isMl) summary else "Study mode disengaged.",
                        language = lang,
                        route = "fast_cmd",
                        forceLocalTts = true
                    )
                }
            }

            is ParsedLocalCommand.WifiToggle -> {
                val shizukuOk = ActionRouter.setWifi(command.enabled, shizuku)
                val ok = shizukuOk || DeviceIntents.openWifiSettings(context)
                val state = if (command.enabled) "on" else "off"
                val reply = when {
                    shizukuOk -> if (isMl) "വൈഫൈ $state ആക്കി." else "Wi-Fi turned $state."
                    ok -> if (isMl) "വൈഫൈ ക്രമീകരണങ്ങൾ തുറന്നു." else "Opened Wi-Fi settings."
                    else -> if (isMl) "വൈഫൈ മാറ്റാൻ കഴിഞ്ഞില്ല." else "Wi-Fi toggle failed."
                }
                FastPathResult(
                    toolTag = "preset.wifi_toggle($state)",
                    replyText = reply,
                    spokenText = reply,
                    language = lang,
                    route = "fast_cmd",
                    forceLocalTts = true
                )
            }

            is ParsedLocalCommand.HotspotToggle -> {
                val res = ActionRouter.setHotspotVerified(command.enabled, context, shizuku)
                val targetState = if (command.enabled) "on" else "off"
                val reply = when {
                    res.confirmed -> if (isMl) "ഹോട്ട്‌സ്‌പോട്ട് $targetState ആക്കി." else "Hotspot turned $targetState."
                    res.fallbackOpened -> if (isMl) {
                        "ഹോട്ട്‌സ്‌പോട്ട് നില ഉറപ്പാക്കാനായില്ല; ഹോട്ട്‌സ്‌പോട്ട് ക്രമീകരണങ്ങൾ തുറന്നു."
                    } else {
                        "Could not confirm hotspot state; opened Hotspot settings"
                    }
                    else -> if (isMl) {
                        "ഹോട്ട്‌സ്‌പോട്ട് നില ഉറപ്പാക്കാനായില്ല."
                    } else {
                        "Could not confirm hotspot state and could not open Hotspot settings."
                    }
                }
                FastPathResult(
                    toolTag = "preset.hotspot_toggle($targetState:${res.state})",
                    replyText = reply,
                    spokenText = reply,
                    language = lang,
                    route = "fast_cmd",
                    forceLocalTts = true
                )
            }

            is ParsedLocalCommand.ForceStopApp -> {
                val pkg = resolvePackageName(context, command.appQuery)
                val ok = pkg != null && ActionRouter.forceStop(pkg, shizuku)
                val headsUp = if (ok && !isMl) Persona.quietHeadsUp(context) else null
                val reply = when {
                    pkg == null -> if (isMl) "\"${command.appQuery}\" എന്ന ആപ്പ് കണ്ടെത്താനായില്ല." else "No app matched \"${command.appQuery}\"."
                    ok -> if (isMl) {
                        "${command.appQuery} നിർത്തി."
                    } else {
                        val base = "Force-stopped ${command.appQuery}."
                        if (headsUp != null) "$base $headsUp" else base
                    }
                    else -> if (isMl) "${command.appQuery} നിർത്താൻ Shizuku ആവശ്യമാണ്." else "Shizuku inactive — cannot force-stop ${command.appQuery}."
                }
                FastPathResult(
                    toolTag = "preset.force_stop_app",
                    replyText = reply,
                    spokenText = reply,
                    language = lang,
                    route = "fast_cmd",
                    targetApp = pkg ?: command.appQuery,
                    forceLocalTts = true
                )
            }

            is ParsedLocalCommand.OpenActivity -> {
                val apps = AppMatcher.listLaunchableApps(context)
                when (val match = AppMatcher.match(command.appQuery, apps)) {
                    is AppMatchResult.Exact -> {
                        val launched = launchAppDirect(context, match.app.packageName, shizuku)
                        val reply = if (launched) {
                            if (isMl) "${match.app.label} തുറക്കുന്നു." else "Opening ${match.app.label}."
                        } else {
                            if (isMl) "${match.app.label} തുറക്കാൻ കഴിഞ്ഞില്ല." else "Couldn't open ${match.app.label}."
                        }
                        FastPathResult(
                            toolTag = "preset.open_activity",
                            replyText = reply,
                            spokenText = reply,
                            language = lang,
                            route = "fast_cmd",
                            targetApp = match.app.label,
                            forceLocalTts = true
                        )
                    }
                    is AppMatchResult.Ambiguous -> {
                        val names = match.candidates.joinToString(" or ") { it.label }
                        val reply = if (isMl) "രണ്ട് ആപ്പുകൾ സമാനമാണ്: $names. ഏത് തുറക്കണം?" else "Did you mean $names?"
                        FastPathResult(
                            toolTag = "preset.open_activity.ask",
                            replyText = reply,
                            spokenText = reply,
                            language = lang,
                            route = "fast_cmd",
                            forceLocalTts = true
                        )
                    }
                    AppMatchResult.NotFound -> {
                        val reply = if (isMl) "${command.appQuery} എന്ന ആപ്പ് കണ്ടെത്താനായില്ല." else "I couldn't find an app matching \"${command.appQuery}\"."
                        FastPathResult(
                            toolTag = "preset.open_activity.miss",
                            replyText = reply,
                            spokenText = reply,
                            language = lang,
                            route = "fast_cmd",
                            forceLocalTts = true
                        )
                    }
                }
            }

            is ParsedLocalCommand.CallContact -> {
                if (command.needsMessagePrompt) {
                    onCallMessagePrompt?.invoke(
                        command.contact,
                        command.appHint,
                        command.simSlotHint,
                        command.speakModeOverride,
                        command.isVideo
                    )
                    val ask = if (isMl) {
                        "${command.contact}-നോട് ഞാൻ എന്താണ് പറയേണ്ടത്?"
                    } else {
                        "What should I say to ${command.contact}?"
                    }
                    return FastPathResult(
                        toolTag = "fast_cmd.call_contact.ask_message",
                        replyText = ask,
                        spokenText = ask,
                        language = lang,
                        route = "call",
                        targetApp = command.appHint ?: "Phone",
                        forceLocalTts = true,
                        needsMicListen = true
                    )
                }
                val executor = callActionExecutor ?: com.kairos.agent.device.CallActionExecutor(context)
                val callType = if (command.isVideo) {
                    com.kairos.agent.device.CallType.VIDEO
                } else {
                    com.kairos.agent.device.CallType.VOICE
                }
                val result = executor.placeCall(
                    request = com.kairos.agent.device.CallRequest(
                        target = command.contact,
                        callType = callType,
                        appHint = command.appHint,
                        simSlotHint = command.simSlotHint,
                        message = command.message,
                        speakModeOverride = command.speakModeOverride
                    ),
                    settings = settings,
                    language = lang
                )
                if (result.ambiguousOptions.isNotEmpty()) {
                    onCallDisambiguation?.invoke(result.resolvedName.ifBlank { command.contact }, result.ambiguousOptions)
                }
                if (result.fallbackChoices.isNotEmpty() && !command.message.isNullOrBlank()) {
                    onCloudCallFallback?.invoke(
                        result.resolvedName.ifBlank { command.contact },
                        command.appHint,
                        command.simSlotHint,
                        command.message
                    )
                }
                val choices = result.fallbackChoices.ifEmpty {
                    result.ambiguousOptions.map { it.label }.distinct()
                }
                FastPathResult(
                    toolTag = when {
                        result.ok -> "fast_cmd.call_contact"
                        result.fallbackChoices.isNotEmpty() -> "fast_cmd.call_contact.cloud_fallback"
                        result.ambiguousOptions.isNotEmpty() -> "fast_cmd.call_contact.disambiguate"
                        else -> "fast_cmd.call_contact.failed"
                    },
                    replyText = result.spokenMessage,
                    spokenText = result.spokenMessage,
                    language = lang,
                    choices = choices,
                    route = "call",
                    targetApp = result.appLabel,
                    forceLocalTts = true,
                    needsMicListen = result.needsMicListen
                )
            }

            is ParsedLocalCommand.SetAlarm -> {
                val m = Regex("""(\d{1,2})(?::(\d{2}))?\s*(am|pm)?""", RegexOption.IGNORE_CASE).find(command.time)
                var h = m?.groupValues?.get(1)?.toIntOrNull() ?: 7
                val min = m?.groupValues?.get(2)?.toIntOrNull() ?: 0
                val ap = m?.groupValues?.get(3)?.lowercase(Locale.US).orEmpty()
                if (ap == "pm" && h < 12) h += 12
                if (ap == "am" && h == 12) h = 0
                val ok = DeviceIntents.setAlarm(context, h.coerceIn(0, 23), min.coerceIn(0, 59), command.label)
                val reply = if (ok) {
                    if (isMl) "${command.time}-ന് അലാറം വച്ചു." else "Alarm set for ${command.time}."
                } else {
                    if (isMl) "അലാറം വയ്ക്കാൻ കഴിഞ്ഞില്ല." else "Could not set alarm for ${command.time}."
                }
                FastPathResult("fast_cmd.set_alarm", reply, reply, lang, route = "fast", targetApp = "Clock", forceLocalTts = true)
            }

            is ParsedLocalCommand.SetTimer -> {
                val ok = DeviceIntents.setTimer(context, command.seconds, command.label)
                val reply = if (ok) {
                    if (isMl) "${command.seconds} സെക്കൻഡ് ടൈമർ വച്ചു." else "Timer set for ${command.seconds}s."
                } else {
                    if (isMl) "ടൈമർ വയ്ക്കാൻ കഴിഞ്ഞില്ല." else "Could not set timer."
                }
                FastPathResult("fast_cmd.set_timer", reply, reply, lang, route = "fast", targetApp = "Clock", forceLocalTts = true)
            }

            is ParsedLocalCommand.PlayMedia -> {
                val appLow = command.app?.lowercase(Locale.US).orEmpty()
                val queryLow = command.query.lowercase(Locale.US)
                val isSpotifyMood = appLow == "spotify" ||
                    (appLow != "youtube" && listOf("focus", "study", "deep", "alarm", "wake", "intense", "workout", "heavy")
                        .any { it in queryLow })
                if (isSpotifyMood) {
                    val res = com.kairos.agent.skills.SpotifyAutoPlaySkill.play(context, command.query)
                    if (res.ok) {
                        val reply = if (isMl) "Spotify-ൽ ${res.mood} മ്യൂസിക് പ്ലേ ചെയ്യുന്നു." else res.detail
                        return FastPathResult("fast_cmd.play_music", reply, reply, lang, route = "fast", targetApp = "Spotify", forceLocalTts = true)
                    }
                }
                val pkg = when (appLow) {
                    "youtube" -> "com.google.android.youtube"
                    "spotify" -> "com.spotify.music"
                    else -> null
                }
                val ok = DeviceIntents.playMediaSearch(context, command.query, pkg)
                val appLabel = command.app?.replaceFirstChar { it.titlecase(Locale.US) } ?: "media app"
                val reply = if (ok) {
                    if (isMl) "$appLabel-ൽ \"${command.query}\" പ്ലേ ചെയ്യുന്നു." else "Playing \"${command.query}\" on $appLabel."
                } else {
                    if (isMl) "\"${command.query}\" പ്ലേ ചെയ്യാൻ കഴിഞ്ഞില്ല." else "Could not play \"${command.query}\" on $appLabel."
                }
                FastPathResult("fast_cmd.play_media", reply, reply, lang, route = "fast", targetApp = appLabel, forceLocalTts = true)
            }

            is ParsedLocalCommand.DraftWhatsApp -> {
                val selfPhone = if (command.isSelf) {
                    memoryRepository?.getAllFactsSnapshot()
                        ?.firstOrNull {
                            val k = it.key.lowercase(Locale.US)
                            k in setOf("my phone", "my number", "self phone", "whatsapp self")
                        }
                        ?.value
                        ?.filter { it.isDigit() }
                        ?.takeIf { it.length >= 7 }
                } else null
                val ok = if (command.isSelf) {
                    DeviceIntents.draftWhatsAppToSelf(context, command.message, selfPhone)
                } else {
                    val phone = command.recipient.filter { it.isDigit() || it == '+' }.takeIf { it.length >= 6 }
                        ?: DeviceIntents.lookupContacts(context, command.recipient).firstOrNull()?.phoneNumber
                    if (phone != null) {
                        DeviceIntents.openWhatsAppChat(context, phone, command.message)
                    } else {
                        DeviceIntents.draftWhatsAppToSelf(context, command.message, null)
                    }
                }
                val reply = if (ok) {
                    val who = if (command.isSelf) "yourself" else command.recipient
                    if (isMl) "$who-ന് WhatsApp ഡ്രാഫ്റ്റ് തുറന്നു (അയച്ചിട്ടില്ല)." else "Drafted WhatsApp message to $who — review and tap Send."
                } else {
                    if (isMl) "WhatsApp ഡ്രാഫ്റ്റ് തുറക്കാൻ കഴിഞ്ഞില്ല." else "Could not open WhatsApp draft composer."
                }
                FastPathResult("fast_cmd.draft_whatsapp", reply, reply, lang, route = "fast", targetApp = "WhatsApp", forceLocalTts = true)
            }

            is ParsedLocalCommand.DraftEmail -> {
                val ok = DeviceIntents.draftEmail(context, command.to, command.subject, command.body)
                val reply = if (ok) {
                    if (isMl) "ഇമെയിൽ ഡ്രാഫ്റ്റ് തുറന്നു (അയച്ചിട്ടില്ല)." else "Opened email draft${if (command.to.isNotBlank()) " to ${command.to}" else ""} (not sent) — review and tap Send."
                } else {
                    if (isMl) "ഇമെയിൽ ഡ്രാഫ്റ്റ് തുറക്കാൻ കഴിഞ്ഞില്ല." else "No email app available to open draft."
                }
                FastPathResult("fast_cmd.draft_email", reply, reply, lang, route = "fast", targetApp = "Email", forceLocalTts = true)
            }

            is ParsedLocalCommand.CreateCalendarEvent -> {
                val timing = DeviceIntents.resolveEventTiming(
                    dateHint = command.dateHint,
                    timeHint = command.timeHint
                )
                val ok = DeviceIntents.addCalendarEvent(
                    context = context,
                    title = command.title,
                    startMs = timing.startMs,
                    endMs = timing.endMs,
                    allDay = timing.allDay
                )
                val reply = if (ok) {
                    if (isMl) {
                        "\"${command.title}\" എന്ന കലണ്ടർ ഇവന്റ് (${timing.displayLabel}) തുറന്നു — സേവ് ടാപ്പ് ചെയ്യുക."
                    } else {
                        "Opened Calendar event form for \"${command.title}\" (${timing.displayLabel}) — tap Save to finish."
                    }
                } else {
                    if (isMl) "കലണ്ടർ ആപ്പ് തുറക്കാൻ കഴിഞ്ഞില്ല." else "No calendar app available to create the event."
                }
                FastPathResult(
                    toolTag = if (ok) "fast_cmd.create_event" else "fast_cmd.create_event.failed",
                    replyText = reply,
                    spokenText = reply,
                    language = lang,
                    route = "fast",
                    targetApp = "Calendar",
                    forceLocalTts = true
                )
            }

            is ParsedLocalCommand.SendMessage -> {
                // Only directly execute complete text SMS/WhatsApp here;
                // voice notes & slot-incomplete messages flow straight into deterministic PendingTaskManager
                // (which is NOT gated by localOnlyMode or cloud circuit breakers).
                if (!command.isCompleteDirectText || command.channel.equals("Telegram", ignoreCase = true)) {
                    return null
                }
                val contact = command.contact ?: return null
                val body = command.body ?: return null
                if (VoiceMessageSender.isControlPhrase(body) &&
                    !PendingTaskManager.hasExplicitQuotesAround(rawInput, body)
                ) {
                    return null
                }
                onProgress("Sending ${command.channel} to $contact…")
                val (ok, detail) = executeDirectTextSendDetailed(context, command.channel, contact, body, toolRegistry)
                val reply = if (ok) {
                    if (isMl) "$contact-ന് ${command.channel} സന്ദേശം അയയ്ക്കുന്നു." else detail.ifBlank { "Sending ${command.channel} to $contact." }
                } else {
                    if (isMl) "$contact-ന് ${command.channel} സന്ദേശം അയയ്ക്കാൻ കഴിഞ്ഞില്ല: $detail" else detail.ifBlank { "Could not send ${command.channel} to $contact." }
                }
                FastPathResult(
                    toolTag = if (ok) "frame.send_${command.channel.lowercase(Locale.US)}" else "frame.send_${command.channel.lowercase(Locale.US)}.failed",
                    replyText = reply,
                    spokenText = reply,
                    language = lang,
                    route = "fast",
                    targetApp = command.channel,
                    forceLocalTts = true
                )
            }
        }
    }

    fun parseStudyMode(lower: String, raw: String): Boolean? = when {
        lower in studyModeOffPhrases || raw.contains("പഠന മോഡ് നിർത്തുക") || raw.contains("പഠന മോഡ് ഓഫ്") -> false
        lower in studyModeOnPhrases || raw.contains("പഠന മോഡ്") -> true
        studyModeOnPrefixRegex.matches(lower) && PendingTaskManager.parseDurationSeconds(lower) != null -> true
        else -> null
    }

    fun isStudyMode(lower: String, raw: String): Boolean = parseStudyMode(lower, raw) != null

    fun parseWifiToggle(lower: String): Boolean? =
        ShizukuPresetRegistry.parseWifiToggle(lower) ?: when (lower) {
            "turn wifi on", "switch on wifi", "switch wifi on", "wifi enable" -> true
            "turn wifi off", "switch off wifi", "switch wifi off", "wifi disable" -> false
            else -> null
        }

    fun parseHotspotToggle(lower: String): Boolean? =
        ShizukuPresetRegistry.parseHotspotToggle(lower) ?: when (lower) {
            "turn hotspot on", "switch on hotspot", "switch hotspot on", "enable tethering", "tethering on" -> true
            "turn hotspot off", "switch off hotspot", "switch hotspot off", "disable tethering", "tethering off" -> false
            else -> null
        }

    private val multiStepMarkers = listOf(
        " then ", " and save ", " and note ", " and send ", " and copy ", " and paste ",
        " and forward ", " and share ", " and open ", " and add ", " and set ", " and draft ",
        " after that ", " save it to ", " save to note", " save to notes", " in notes", " to notes",
        " download ", " copy ", " paste ", " join ", " forward "
    )

    /**
     * Returns true for multi-step or chained commands that must bypass the single-step
     * local frame router and go to the full AgentBrain planner loop.
     */
    fun isMultiStepOrCompound(raw: String): Boolean {
        val lower = " ${raw.trim().lowercase(Locale.US).replace(Regex("\\s+"), " ")} "
        return multiStepMarkers.any { lower.contains(it) }
    }

    /**
     * Parses calendar event creation commands into CreateCalendarEvent (NEVER SetAlarm or OpenApp).
     * Supports:
     * - "set an event tomorrow as test"
     * - "set an event tomorrow naming test in calendar"
     * - "create calendar event test tomorrow at 3 pm"
     * - "add event called Dentist today at 10:30 am"
     */
    fun parseCalendarEventCommand(raw: String): ParsedLocalCommand.CreateCalendarEvent? {
        val cleaned = raw.trim().trimEnd('.', '!', '?').replace(Regex("\\s+"), " ")
        if (cleaned.isEmpty()) return null
        val lower = cleaned.lowercase(Locale.US)
        val hasEventCue = Regex("""\b(?:event|meeting|appointment)\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower)
        if (!hasEventCue) return null
        if (Regex("""\balarm\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower)) return null

        val actionPrefix = Regex(
            """^(?:please\s+)?(?:set|create|add|schedule|make|book|put)\s+(?:an?\s+|new\s+)?(?:calendar\s+)?(?:event|meeting|appointment)\b""",
            RegexOption.IGNORE_CASE
        )
        val startsWithCalendar = Regex(
            """^(?:please\s+)?(?:in|on)\s+calendar\s+(?:set|create|add|schedule)\s+(?:an?\s+)?(?:event|meeting|appointment)\b""",
            RegexOption.IGNORE_CASE
        )
        if (!actionPrefix.containsMatchIn(cleaned) && !startsWithCalendar.containsMatchIn(cleaned)) return null

        var body = actionPrefix.replace(cleaned, "").trim()
        body = startsWithCalendar.replace(body, "").trim()
        // Remove trailing "in/on calendar" or "in my calendar"
        body = body.replace(Regex("""\s+(?:in|on|to)\s+(?:my\s+|the\s+)?calendar(?:\s+app)?$""", RegexOption.IGNORE_CASE), "").trim()

        // Extract date hint
        val dateRegex = Regex("""\b(day\s+after\s+tomorrow|tomorrow|today|naale|നാളെ)\b""", RegexOption.IGNORE_CASE)
        val dateMatch = dateRegex.find(body)
        val dateHint = dateMatch?.value?.lowercase(Locale.US).orEmpty()
        if (dateMatch != null) {
            body = body.removeRange(dateMatch.range).replace(Regex("\\s+"), " ").trim()
        }

        // Extract optional explicit time ("at 3 pm", "at 10:30 am", "19:00")
        val timeRegex = Regex("""\b(?:at\s+)?(\d{1,2}(?::\d{2})\s*(?:am|pm)?|\d{1,2}\s*(?:am|pm))\b""", RegexOption.IGNORE_CASE)
        val timeMatch = timeRegex.find(body)
        val timeHint = timeMatch?.groupValues?.get(1)?.trim().orEmpty()
        if (timeMatch != null) {
            body = body.removeRange(timeMatch.range).replace(Regex("\\s+"), " ").trim()
        }

        // Extract title from explicit naming phrases ("as X", "naming X", "named X", "called X", "titled X") or remaining text
        val namedMatch = Regex(
            """^(?:on\s+|for\s+)?(?:as|naming|named|called|titled|title|name|label)\s+["']?(.+?)["']?$""",
            RegexOption.IGNORE_CASE
        ).find(body)
        var title = if (namedMatch != null) {
            namedMatch.groupValues[1].trim()
        } else {
            body.replace(Regex("""\b(?:as|naming|named|called|titled|title|name|label)\b\s*""", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("""^(?:on|for|at|in|to)\s+""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s+(?:on|for|at|in|to)$""", RegexOption.IGNORE_CASE), "")
                .trim('"', '\'', ' ', ',', '-', ':')
        }
        title = title.replace(Regex("""\s+(?:in|on|to)\s+(?:my\s+|the\s+)?calendar(?:\s+app)?$""", RegexOption.IGNORE_CASE), "").trim()
        if (title.isBlank()) title = "Event"

        return ParsedLocalCommand.CreateCalendarEvent(
            title = title,
            dateHint = dateHint,
            timeHint = timeHint,
            allDay = timeHint.isBlank()
        )
    }

    fun parseDraftCommand(raw: String): ParsedLocalCommand? {
        val cleaned = raw.trim().trimEnd('.', '!', '?').replace(Regex("\\s+"), " ")
        if (cleaned.isEmpty()) return null
        val lower = cleaned.lowercase(Locale.US)
        if (!lower.startsWith("draft") && !lower.startsWith("compose") &&
            !lower.startsWith("prepare") && !lower.startsWith("write") &&
            !lower.startsWith("please draft") && !lower.startsWith("please compose")
        ) {
            return null
        }

        // 1. Check Email draft first if explicitly email/mail
        if (lower.contains("email") || lower.contains(" mail")) {
            draftEmailRegex.matchEntire(cleaned)?.let { m ->
                val to = m.groupValues[1].trim()
                val subject = m.groupValues[2].trim().trim('"', '\'')
                val body = m.groupValues[3].trim().trim('"', '\'')
                return ParsedLocalCommand.DraftEmail(to = to, subject = subject, body = body)
            }
        }

        // 2. Check message/WhatsApp/SMS draft (including "draft a message myself saying hi" without "whatsapp" or "to"!)
        val genericDraftRegex = Regex(
            """^(?:please\s+)?(?:draft|compose|prepare|write)\s+(?:a\s+|an\s+)?(?:(whatsapp|wa|sms|text)\s+)?(?:message|msg|text|whatsapp|wa|sms)(?:\s+(?:to|for))?(?:\s+(myself|me|self|[A-Za-z0-9+._-]{2,32}))?(?:\s+(?:saying|that\s+says|with\s+(?:message|text)|text|msg)\s+(.+)|\s*[:\-]\s*(.+))?$""",
            RegexOption.IGNORE_CASE
        )
        genericDraftRegex.matchEntire(cleaned)?.let { m ->
            val rawRecipient = m.groupValues[2].trim()
            val rawBody = m.groupValues[3].ifBlank { m.groupValues[4] }.trim().trim('"', '\'')
            val isSelf = rawRecipient.isBlank() || rawRecipient.lowercase(Locale.US) in setOf("myself", "me", "self")
            return ParsedLocalCommand.DraftWhatsApp(
                recipient = if (isSelf) "myself" else rawRecipient,
                message = rawBody,
                isSelf = isSelf
            )
        }

        // 3. Fallback WhatsApp-specific regex
        if (lower.contains("whatsapp") || Regex("""\bwa\b""").containsMatchIn(lower)) {
            val simpleSelf = Regex(
                """^(?:please\s+)?(?:draft|compose|prepare|write)\s+(?:a\s+)?(?:whatsapp|wa)\s+(?:message|msg|text)?\s*(?:to|for)?\s*(myself|me|self)(?:\s+(?:saying|that\s+says|with\s+(?:message|text)|text|msg)\s+(.+)|\s*:\s*(.+))?$""",
                RegexOption.IGNORE_CASE
            ).matchEntire(cleaned)
            if (simpleSelf != null) {
                val msg = simpleSelf.groupValues[2].ifBlank { simpleSelf.groupValues[3] }.trim().trim('"', '\'')
                return ParsedLocalCommand.DraftWhatsApp(recipient = "myself", message = msg, isSelf = true)
            }
            draftWhatsAppRegex.matchEntire(cleaned)?.let { m ->
                val rawRecipient = m.groupValues[1].trim()
                val rawBody = m.groupValues[2].trim().trim('"', '\'')
                val isSelf = rawRecipient.lowercase(Locale.US) in setOf("myself", "me", "self")
                if (rawRecipient.isNotBlank()) {
                    return ParsedLocalCommand.DraftWhatsApp(recipient = rawRecipient, message = rawBody, isSelf = isSelf)
                }
            }
        }
        return null
    }

    fun parseSendEmailCommand(raw: String): ParsedLocalCommand.SendMessage? {
        val text = raw.trim().trimEnd('.', '!', '?').replace(Regex("\\s+"), " ")
        if (text.isEmpty()) return null
        val lower = text.lowercase(Locale.US)
        // Never touch draft/compose commands (handled cleanly by parseDraftCommand).
        if (lower.startsWith("draft") || lower.startsWith("compose") || lower.startsWith("prepare") ||
            lower.startsWith("please draft") || lower.startsWith("please compose")
        ) return null

        val exactEmail = MessageChannelPolicy.extractEmail(text)
        val hasEmailWord = Regex("""\b(?:e-?mail|gmail|mail)\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower)
        if (exactEmail == null && !hasEmailWord) return null
        if (!lower.contains("send") && !lower.startsWith("email ") && !lower.startsWith("e-mail ") &&
            !lower.startsWith("mail ") && !lower.startsWith("gmail ")
        ) return null

        val channel = MessageChannelPolicy.displayEmailChannel(null, text)

        // Pattern 1: "send e-mail to <addr> subject <subj> body <body>"
        val subjBody = Regex(
            """^(?:please\s+)?(?:send\s+(?:an?\s+)?(?:e-?mail|gmail|mail)|e-?mail|gmail|mail)\s+(?:to\s+)?([^\s]+@[^\s]+)(?:\s+subject\s+(.+?))?(?:\s+(?:body|saying|with\s+(?:body|text|message)|as|text|msg)\s+|\s*[:\-]\s*)["']?(.+?)["']?$""",
            RegexOption.IGNORE_CASE
        ).matchEntire(text)
        if (subjBody != null) {
            val addr = MessageChannelPolicy.extractEmail(subjBody.groupValues[1]) ?: subjBody.groupValues[1].trim()
            val subj = subjBody.groupValues[2].trim().trim('"', '\'')
            val body = subjBody.groupValues[3].trim().trim('"', '\'')
            if (addr.isNotBlank() && body.isNotBlank()) {
                return ParsedLocalCommand.SendMessage(
                    isVoiceNote = false,
                    channel = channel,
                    contact = addr,
                    body = body,
                    rawSlots = buildMap {
                        put("app", channel)
                        put("contact", addr)
                        put("email", addr)
                        put("text", body)
                        if (subj.isNotBlank()) put("subject", subj)
                    }
                )
            }
        }

        // Pattern 2: "send hi to <addr> via email/gmail" (body first)
        val bodyFirst = Regex(
            """^(?:please\s+)?send\s+["']?(.+?)["']?\s+to\s+([^\s]+@[^\s]+)(?:\s+(?:on|in|via|by)\s+(?:e-?mail|gmail|mail))?$""",
            RegexOption.IGNORE_CASE
        ).matchEntire(text)
        if (bodyFirst != null) {
            val body = bodyFirst.groupValues[1].trim().trim('"', '\'')
            val addr = MessageChannelPolicy.extractEmail(bodyFirst.groupValues[2]) ?: bodyFirst.groupValues[2].trim()
            val bodyLower = body.lowercase(Locale.US)
            if (body.isNotBlank() && bodyLower !in setOf("email", "e-mail", "an email", "an e-mail", "mail", "a mail")) {
                return ParsedLocalCommand.SendMessage(
                    isVoiceNote = false,
                    channel = channel,
                    contact = addr,
                    body = body,
                    rawSlots = mapOf("app" to channel, "contact" to addr, "email" to addr, "text" to body)
                )
            }
        }

        // Pattern 3: Email address present with send intent, even if body is after "as"/"saying"/colon or missing
        if (exactEmail != null) {
            val afterEmail = text.substringAfter(exactEmail, "").trim()
            val body = afterEmail
                .replace(Regex("""^(?:saying|as|body|text|msg|message|with\s+(?:message|text|body)|that\s+says)\s+""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""^[:\-]\s*"""), "")
                .trim('"', '\'', ' ')
            return ParsedLocalCommand.SendMessage(
                isVoiceNote = false,
                channel = channel,
                contact = exactEmail,
                body = body.ifBlank { null },
                rawSlots = buildMap {
                    put("app", channel)
                    put("contact", exactEmail)
                    put("email", exactEmail)
                    if (body.isNotBlank()) put("text", body)
                }
            )
        }
        return null
    }

    fun parseSendMessage(raw: String, lang: String = "en"): ParsedLocalCommand.SendMessage? {
        val text = raw.trim()
        val lower = text.lowercase(Locale.US)
        if (compoundMarkers.any { it in lower }) return null

        // 0. EMAIL FIRST — before any contact/WhatsApp/SMS regex!
        parseSendEmailCommand(text)?.let { return it }
        if (MessageChannelPolicy.containsEmail(text)) {
            // Never let a command containing an email address fall through to WhatsApp/SMS.
            return null
        }

        // Voice message / voice note (handled deterministically via PendingTaskManager + VoiceMessageSender)
        val isVoiceNote = ("voice message" in lower || "voice note" in lower || "audio message" in lower ||
            "വോയ്സ്" in text || "വോയ്‌സ്" in text || "വോയിസ്" in text || "വോയിസ്‌" in text) &&
            ("send" in lower || "message" in lower || "whatsapp" in lower || "telegram" in lower ||
                "to " in lower || "അയയ്ക്ക" in text || "അയക്കു" in text ||
                "ayakku" in lower || "ayakkuka" in lower || "ayachu" in lower || "voice" in lower)
        if (isVoiceNote) {
            val slots = PendingTaskManager.extractMultiSlots(text, FrameIntent.SEND_VOICE_MESSAGE)
            val channel = slots["app"] ?: "WhatsApp"
            val mode = AudioMode.fromString(slots["audioMode"])
                ?: if (!slots["text"].isNullOrBlank()) AudioMode.TTS_TEXT else null
            return ParsedLocalCommand.SendMessage(
                isVoiceNote = true,
                channel = channel,
                contact = slots["contact"],
                body = slots["text"],
                audioMode = mode,
                rawSlots = slots
            )
        }

        // Complete direct text send: "send message on whatsapp to hamraz saying hi"
        directSendChannelFirstRegex.find(text)?.let { m ->
            val rawChannel = m.groupValues[2].lowercase(Locale.US)
            val channel = normalizeChannel(rawChannel)
            val contact = m.groupValues[3].trim()
            val body = m.groupValues[4].trim()
            if (contact.isNotBlank() && body.isNotBlank()) {
                return ParsedLocalCommand.SendMessage(
                    isVoiceNote = false,
                    channel = channel,
                    contact = contact,
                    body = body,
                    rawSlots = mapOf("app" to channel, "contact" to contact, "text" to body)
                )
            }
        }

        // Complete direct text send: "send whatsapp to hamraz saying hi" / "sms 9876543210: hi"
        directSendRegex.find(text)?.let { m ->
            val rawChannel = m.groupValues[1].lowercase(Locale.US)
            val channel = normalizeChannel(rawChannel)
            val contact = m.groupValues[2].trim()
            val body = m.groupValues[3].trim()
            if (contact.isNotBlank() && body.isNotBlank()) {
                return ParsedLocalCommand.SendMessage(
                    isVoiceNote = false,
                    channel = channel,
                    contact = contact,
                    body = body,
                    rawSlots = mapOf("app" to channel, "contact" to contact, "text" to body)
                )
            }
        }

        // Complete direct text send (body first): "send hi to hamraz in WhatsApp"
        directSendBodyFirstRegex.matchEntire(text.trimEnd('.', '!', '?'))?.let { m ->
            val body = m.groupValues[1].trim()
            val contact = m.groupValues[2].trim()
            val channel = normalizeChannel(m.groupValues[3])
            val bodyLower = body.lowercase(Locale.US)
            val isVoiceWord = "voice message" in bodyLower || "voice note" in bodyLower || "audio message" in bodyLower
            if (!isVoiceWord && contact.isNotBlank() && body.isNotBlank()) {
                return ParsedLocalCommand.SendMessage(
                    isVoiceNote = false,
                    channel = channel,
                    contact = contact,
                    body = body,
                    rawSlots = mapOf("app" to channel, "contact" to contact, "text" to body)
                )
            }
        }

        // Manglish send: "hamraz nu hi ayakkuka whatsapp il"
        manglishSendRegex.matchEntire(text.trimEnd('.', '!', '?'))?.let { m ->
            val contact = m.groupValues[1].trim()
            val body = m.groupValues[2].trim()
            val channel = if (m.groupValues[3].isNotBlank()) normalizeChannel(m.groupValues[3]) else "WhatsApp"
            if (contact.isNotBlank() && body.isNotBlank()) {
                return ParsedLocalCommand.SendMessage(
                    isVoiceNote = false,
                    channel = channel,
                    contact = contact,
                    body = body,
                    rawSlots = mapOf("app" to channel, "contact" to contact, "text" to body)
                )
            }
        }

        // Partial text send frame (missing text or contact) — still protect from local_only/circuit_breaker
        val frame = PendingTaskManager.parseDeterministicFrame(text, lang)
        if (frame != null && (frame.intent == FrameIntent.SEND_MESSAGE || frame.intent == FrameIntent.SEND_VOICE_MESSAGE)) {
            val isVoice = frame.intent == FrameIntent.SEND_VOICE_MESSAGE
            return ParsedLocalCommand.SendMessage(
                isVoiceNote = isVoice,
                channel = frame.slots["app"] ?: "WhatsApp",
                contact = frame.slots["contact"],
                body = frame.slots["text"],
                audioMode = if (isVoice) AudioMode.fromString(frame.slots["audioMode"]) else null,
                rawSlots = frame.slots
            )
        }

        return null
    }

    private fun normalizeChannel(raw: String): String = when (raw.trim().lowercase(Locale.US)) {
        "sms", "messages" -> "SMS"
        "telegram", "telgram", "tg" -> "Telegram"
        "gmail" -> "Gmail"
        "email", "e-mail", "mail", "outlook" -> "Email"
        "whatsapp", "watsap", "whastapp", "wa" -> "WhatsApp"
        else -> raw.trim().ifBlank { "WhatsApp" }
    }

    private fun resolvePackageName(context: Context, target: String): String? {
        if (target.contains('.') && !target.contains(' ')) return target
        val apps = AppMatcher.listLaunchableApps(context)
        return when (val m = AppMatcher.match(target, apps)) {
            is AppMatchResult.Exact -> m.app.packageName
            is AppMatchResult.Ambiguous -> m.candidates.firstOrNull()?.packageName
            AppMatchResult.NotFound -> null
        }
    }

    private fun launchAppDirect(context: Context, packageName: String, shizuku: ShizukuShellExecutor?): Boolean {
        val shizukuOk = if (shizuku != null && shizuku.isActive()) {
            shizuku.launchPackage(packageName, preset = "open_activity").ok
        } else {
            false
        }
        if (shizukuOk) return true
        val intentOk = runCatching {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return@runCatching false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
        shizuku?.logPresetRun(preset = "open_activity", exitCode = if (intentOk) 0 else 1, fallback = true)
        return intentOk
    }

    private fun normalizeMemoryInput(raw: String): String =
        normalizeCommonTypos(
            gluedUrlRegex.replace(raw.trim().trimEnd('.', '!', '?'), "$1 $2")
        ).replace(Regex("""\s+"""), " ").trim()

    private fun normalizeCommonTypos(raw: String): String =
        raw.replace(Regex("""\bdownalod\b""", RegexOption.IGNORE_CASE), "download")
            .replace(Regex("""\bperchazhi\b""", RegexOption.IGNORE_CASE), "peruchazhi")
            .replace(Regex("""\btelgram\b""", RegexOption.IGNORE_CASE), "telegram")
            .replace(Regex("""\b(?:watsap|whastapp|whatsap|whtsapp)\b""", RegexOption.IGNORE_CASE), "whatsapp")
            .replace(Regex("""\bmesage\b|\bmssg\b""", RegexOption.IGNORE_CASE), "message")
            .replace(Regex("""\bvoic\b""", RegexOption.IGNORE_CASE), "voice")

    private fun stripMemoryFraming(raw: String): String {
        var s = raw.trim()
        val lower = s.lowercase(Locale.US)
        for (prefix in memoryPrefixList) {
            if (lower.startsWith(prefix)) {
                s = s.substring(prefix.length).trim()
                break
            }
        }
        return s.replace(memorySaveMidRegex, " ")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', ',', ';', ':', '-', '=')
    }

    private fun cleanMemoryLabel(segment: String): String {
        var s = segment.trim()
        // Strip leading memory framing / connectors
        s = s.replace(
            Regex("""^(?:remember\s+(?:these\s+bots|these|this|that)?|save\s+(?:both|these|this|that)?\s*(?:to|in|into)?\s*(?:memory)?|note\s+(?:that|this)|keep\s+this|store\s+this|ormakkuka|ഓർക്കുക)\s+""", RegexOption.IGNORE_CASE),
            ""
        )
        s = s.replace(Regex("""^(?:and|also|plus|&|,|;)\s+""", RegexOption.IGNORE_CASE), "")
        // Strip trailing filler phrases like "is this save to memory", "is this", "save to memory", "link is"
        var prev: String
        do {
            prev = s
            s = s.replace(memorySaveMidRegex, "")
                .replace(Regex("""\s+(?:is\s+this|is\s+here|is|are|link|url|this|both|here|at)$""", RegexOption.IGNORE_CASE), "")
                .trim(' ', ',', ';', ':', '-', '=')
        } while (s != prev && s.isNotEmpty())
        return s.replace(Regex("""\s+"""), " ").trim()
    }

    private fun inferLabelFromUrl(url: String): String {
        telegramUrlHandleRegex.find(url)?.let { return it.groupValues[1] }
        return url.removePrefix("https://").removePrefix("http://").substringBefore('/').take(28).ifBlank { "link" }
    }

    private fun splitNonUrlFactPair(body: String): Pair<String, String> {
        val handleMatch = Regex("""(@[A-Za-z0-9_]{3,})""").find(body)
        if (handleMatch != null) {
            val handle = handleMatch.value
            val label = body.replace(handle, "").replace(Regex("""[:=-]+"""), " ").trim()
            return (label.ifBlank { "handle" }.take(32)) to handle
        }
        val colonMatch = Regex(""":(?!//)""").find(body)
        return when {
            "=" in body -> body.substringBefore("=").trim() to body.substringAfter("=").trim()
            colonMatch != null -> body.substring(0, colonMatch.range.first).trim() to
                body.substring(colonMatch.range.last + 1).trim()
            " is " in body.lowercase(Locale.US) -> {
                val idx = body.lowercase(Locale.US).indexOf(" is ")
                body.substring(0, idx).trim() to body.substring(idx + 4).trim()
            }
            else -> body.take(28).trim() to body.trim()
        }
    }

    private suspend fun executeTelegramBotDeepLink(
        command: ParsedLocalCommand.TelegramBotDeepLink,
        context: Context,
        memoryRepository: MemoryRepository?,
        isMl: Boolean,
        lang: String,
        onProgress: (String) -> Unit
    ): FastPathResult? {
        val facts = memoryRepository?.getAllFactsSnapshot().orEmpty()
        val resolved = resolveTelegramBotFromFacts(command.botQuery, facts)
        if (resolved == null) {
            // For "download <x> from telegram" without a saved bot, fall back to AgentBrain's honest 3-subgoal flow
            if (command.isDownloadRequest) return null
            val reply = if (isMl) {
                "\"${command.botQuery}\" എന്നതിന് സേവ് ചെയ്ത Telegram ബോട്ട് ലിങ്ക് കണ്ടെത്താനായില്ല."
            } else {
                "No saved Telegram bot matched \"${command.botQuery}\". Save its t.me link first (e.g., \"remember movie bot https://t.me/...\")."
            }
            return FastPathResult(
                toolTag = "telegram.deep_link.miss",
                replyText = reply,
                spokenText = if (isMl) reply else "No saved Telegram bot matched ${command.botQuery}.",
                language = lang,
                route = "deep_link",
                targetApp = "Telegram",
                forceLocalTts = true
            )
        }

        val (botLabel, handle) = resolved
        val query = command.message?.trim()?.takeIf { it.isNotBlank() }
        onProgress("Opening Telegram bot @$handle…")
        val opened = DeviceIntents.openTelegramChat(context, handle)
        if (!opened) {
            val reply = if (isMl) {
                "Telegram ബോട്ട് @$handle തുറക്കാൻ കഴിഞ്ഞില്ല."
            } else {
                "Couldn't launch Telegram deep link for @$handle."
            }
            return FastPathResult(
                toolTag = "telegram.deep_link.fail",
                replyText = reply,
                spokenText = reply,
                language = lang,
                route = "deep_link",
                targetApp = "Telegram",
                forceLocalTts = true
            )
        }

        if (query == null) {
            val reply = if (isMl) "Telegram-ൽ $botLabel (@$handle) തുറന്നു." else "Opened $botLabel (@$handle) in Telegram."
            return FastPathResult(
                toolTag = "telegram.deep_link",
                replyText = reply,
                spokenText = reply,
                language = lang,
                route = "deep_link",
                targetApp = "Telegram",
                forceLocalTts = true
            )
        }

        // Copy query to clipboard so user always has one-tap paste fallback
        runCatching {
            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cb?.setPrimaryClip(ClipData.newPlainText("Kairos Telegram Query", query))
        }

        var sentViaA11y = false
        val a11y = AgentAccessibilityService.instance
        if (a11y != null) {
            onProgress("Pasting \"$query\" into @$handle…")
            delay(1_200L)
            val pasted = a11y.pasteClipboardIntoBestField()
            if (pasted) {
                delay(350L)
                sentViaA11y = a11y.tapSendButton(requireNonEmptyInput = true) != null
            }
        }

        val reply = when {
            sentViaA11y -> if (isMl) {
                "@$handle തുറന്ന് \"$query\" അയച്ചു."
            } else {
                "Opened $botLabel (@$handle) and sent \"$query\"."
            }
            a11y != null -> if (isMl) {
                "@$handle തുറന്നു. \"$query\" ക്ലിപ്ബോർഡിൽ പകർത്തി (അയയ്ക്കൽ സ്ഥിരീകരിക്കാനായില്ല)."
            } else {
                "Opened $botLabel (@$handle) and copied \"$query\" to clipboard — could not confirm auto-send."
            }
            else -> if (isMl) {
                "@$handle തുറന്നു. \"$query\" ക്ലിപ്ബോർഡിൽ പകർത്തി — പേസ്റ്റ് ചെയ്ത് അയയ്ക്കുക."
            } else {
                "Opened $botLabel (@$handle) and copied \"$query\" to clipboard (enable Accessibility for auto-send)."
            }
        }
        val spoken = if (sentViaA11y && !isMl) {
            "Opened $botLabel and sent $query."
        } else if (!isMl) {
            "Opened $botLabel and copied $query."
        } else {
            reply
        }
        return FastPathResult(
            toolTag = if (sentViaA11y) "telegram.deep_link.sent" else "telegram.deep_link.copied",
            replyText = reply,
            spokenText = spoken,
            language = lang,
            route = "deep_link",
            targetApp = "Telegram",
            forceLocalTts = true
        )
    }

    private suspend fun executeDirectTextSendDetailed(
        context: Context,
        channel: String,
        contact: String,
        body: String,
        toolRegistry: ToolRegistry?
    ): Pair<Boolean, String> {
        val toolName = MessageChannelPolicy.resolveSendTool(channel, contact)
            ?: return false to "Unsupported messaging channel \"$channel\"."
        if (toolName == "send_email") {
            val emailAddr = MessageChannelPolicy.extractEmail(contact)
                ?: return false to "Refused: email send requires a valid email address (never switched to WhatsApp/SMS)."
            if (toolRegistry != null) {
                val res = toolRegistry.executeSuspend(
                    AgentAction(tool = "send_email", appName = channel, contact = emailAddr, text = body)
                )
                return res.ok to res.detail
            }
            val ok = DeviceIntents.draftEmail(context, to = emailAddr, subject = "", body = body)
            return ok to if (ok) {
                "Opened email to $emailAddr (could not auto-send — tap Send to finish)."
            } else {
                "No email app available to send to $emailAddr."
            }
        }
        if (MessageChannelPolicy.containsEmail(contact)) {
            return false to "Refused: cannot send an email address via $channel."
        }
        if (toolRegistry != null) {
            val res = toolRegistry.executeSuspend(
                AgentAction(tool = toolName, appName = channel, contact = contact, text = body)
            )
            return res.ok to res.detail
        }
        val phone = contact.filter { it.isDigit() || it == '+' }.takeIf { it.length >= 6 }
            ?: DeviceIntents.lookupContacts(context, contact).firstOrNull()?.phoneNumber
            ?: return false to "contact not found: could not find a phone number for \"$contact\"."
        return if (toolName == "send_sms") {
            val ok = DeviceIntents.openSms(context, phone, body)
            ok to if (ok) "Opened SMS for $contact." else "deep link rejected: could not open SMS app."
        } else {
            if (!DeviceIntents.isWhatsAppInstalled(context)) {
                return false to "app not installed: WhatsApp is not installed on this device."
            }
            val ok = DeviceIntents.openWhatsAppChat(context, phone, body)
            ok to if (ok) "Opened WhatsApp chat for $contact." else "deep link rejected: could not open WhatsApp chat."
        }
    }
}
