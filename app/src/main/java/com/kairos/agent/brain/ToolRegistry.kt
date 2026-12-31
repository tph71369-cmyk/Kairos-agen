package com.kairos.agent.brain

import android.content.Context
import android.view.KeyEvent
import com.kairos.agent.core.DebugLog
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.DeviceIntents
import com.kairos.agent.device.NotificationHub
import com.kairos.agent.device.KairosScreenshotResult
import com.kairos.agent.memory.MemoryCategories
import com.kairos.agent.memory.MemoryRepository
import kotlinx.coroutines.delay
import org.json.JSONObject

data class AgentAction(
    val tool: String,
    val id: Int? = null,
    val text: String? = null,
    val direction: String? = null,
    val appName: String? = null,
    val summary: String? = null,
    val enabled: Boolean? = null,
    val phone: String? = null,
    val username: String? = null,
    val contact: String? = null,
    val key: String? = null,
    val value: String? = null,
    val hour: Int? = null,
    val minute: Int? = null,
    val seconds: Int? = null,
    val sx: Float? = null,
    val sy: Float? = null,
    val ex: Float? = null,
    val ey: Float? = null,
    val thought: String? = null,
    val expect: ExpectSpec? = null,
    val choices: List<String> = emptyList()
) {
    fun signature(): String =
        "$tool:${id ?: ""}:${text.orEmpty()}:${direction.orEmpty()}:${appName.orEmpty()}:${phone.orEmpty()}:${contact.orEmpty()}:${username.orEmpty()}"

    fun toJson(): JSONObject = JSONObject().apply {
        thought?.let { put("thought", it) }
        put("action", tool)
        val args = JSONObject().apply {
            id?.let { put("id", it) }
            text?.let { put("text", it) }
            direction?.let { put("direction", it) }
            appName?.let { put("app", it) }
            summary?.let { put("summary", it) }
            enabled?.let { put("enabled", it) }
            phone?.let { put("phone", it) }
            username?.let { put("username", it) }
            contact?.let { put("contact", it) }
            key?.let { put("key", it) }
            value?.let { put("value", it) }
            hour?.let { put("hour", it) }
            minute?.let { put("minute", it) }
            seconds?.let { put("seconds", it) }
            sx?.let { put("sx", it.toDouble()) }
            sy?.let { put("sy", it.toDouble()) }
            ex?.let { put("ex", it.toDouble()) }
            ey?.let { put("ey", it.toDouble()) }
            if (choices.isNotEmpty()) {
                put("choices", org.json.JSONArray().apply { choices.forEach { put(it) } })
            }
        }
        put("args", args)
        expect?.let { put("expect", it.toJson()) }
    }

    companion object {
        /**
         * Parses both Phase 5b schema ({thought, action, args:{...}, expect:{...}})
         * and legacy flat schema ({tool, id, text, ...}).
         */
        fun fromJson(json: JSONObject): AgentAction {
            val actionName = json.optString("action")
                .ifBlank { json.optString("tool") }
                .ifBlank { json.optString("name", "ask_user") }
                .trim()
                .lowercase()
            val args = json.optJSONObject("args")
                ?: json.optJSONObject("arguments")
                ?: runCatching {
                    val str = json.optString("arguments").ifBlank { json.optString("args") }
                    if (str.trim().startsWith("{")) JSONObject(str) else null
                }.getOrNull()
                ?: json
            val expectObj = json.optJSONObject("expect")
            val rawThought = json.optString("thought").takeIf { it.isNotBlank() }?.let {
                it.split(Regex("\\s+")).take(20).joinToString(" ")
            }
            return AgentAction(
                tool = actionName,
                id = if (args.has("id") && !args.isNull("id")) args.optInt("id") else null,
                text = args.optString("text")
                    .ifBlank { args.optString("message") }
                    .ifBlank { args.optString("query") }
                    .ifBlank { args.optString("url") }
                    .ifBlank { args.optString("label") }
                    .takeIf { it.isNotBlank() },
                direction = args.optString("direction")
                    .ifBlank { args.optString("dir") }
                    .takeIf { it.isNotBlank() },
                appName = args.optString("app")
                    .ifBlank { args.optString("name") }
                    .takeIf { it.isNotBlank() },
                summary = args.optString("summary")
                    .ifBlank { args.optString("question") }
                    .ifBlank { args.optString("answer") }
                    .ifBlank { args.optString("reply") }
                    .ifBlank { json.optString("summary") }
                    .takeIf { it.isNotBlank() },
                enabled = if (args.has("enabled")) args.optBoolean("enabled") else null,
                phone = args.optString("phone")
                    .ifBlank { args.optString("number") }
                    .takeIf { it.isNotBlank() },
                username = args.optString("username")
                    .ifBlank { args.optString("bot") }
                    .ifBlank { args.optString("handle") }
                    .takeIf { it.isNotBlank() },
                contact = args.optString("contact")
                    .ifBlank { args.optString("recipient") }
                    .takeIf { it.isNotBlank() },
                key = args.optString("key")
                    .ifBlank { args.optString("engine") }
                    .takeIf { it.isNotBlank() },
                value = args.optString("value")
                    .ifBlank { args.optString("location") }
                    .takeIf { it.isNotBlank() },
                hour = if (args.has("hour") && !args.isNull("hour")) args.optInt("hour") else null,
                minute = if (args.has("minute") && !args.isNull("minute")) args.optInt("minute") else null,
                seconds = if (args.has("seconds") && !args.isNull("seconds")) args.optInt("seconds") else null,
                sx = if (args.has("sx") && !args.isNull("sx")) args.optDouble("sx").toFloat() else null,
                sy = if (args.has("sy") && !args.isNull("sy")) args.optDouble("sy").toFloat() else null,
                ex = if (args.has("ex") && !args.isNull("ex")) args.optDouble("ex").toFloat() else null,
                ey = if (args.has("ey") && !args.isNull("ey")) args.optDouble("ey").toFloat() else null,
                thought = rawThought,
                expect = ExpectSpec.fromJson(expectObj),
                choices = run {
                    val arr = args.optJSONArray("choices") ?: json.optJSONArray("choices")
                    if (arr == null) emptyList()
                    else (0 until arr.length().coerceAtMost(5)).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
                }
            )
        }
    }
}

data class ToolExecResult(
    val ok: Boolean,
    val detail: String,
    val isTerminal: Boolean = false,
    val needsUserInput: Boolean = false,
    val mutatesScreen: Boolean = false
)

/**
 * Deterministic ToolRegistry (Phase 5b):
 * - Direct SMS (ContactsContract + SmsManager multipart + sent/delivery PendingIntents)
 * - Deterministic WhatsApp send (resolve -> wa.me deep link -> settle -> set text if empty -> localized Send -> verify empty input + outgoing bubble, retry 2x)
 * - Direct intents for call_contact, set_alarm, set_timer, open_app, play_media_search, web_search
 * - Accessibility screenshot, long_press, swipe, scroll, notifications, memory
 */
class ToolRegistry(
    private val context: Context,
    @Volatile var memoryRepository: MemoryRepository? = null
) {

    fun schemaDescription(): String = """
        ACTIONS (return {"thought":"[SGx] <=20 words","action":"...","args":{...},"expect":{...}}):
        GENERIC SKILLS (deterministic multi-step flows):
        - forward_message: args {"text":"<selectionCriteria>","contact":"<targetChatName>"}
        - share_via_sheet: args {"app":"<target app or chat>"}
        - wait_for_download: args {"text":"<file name>","seconds":20}
        - scroll_to_find: args {"text":"<text to locate>"}
        - tap_inline_button: args {"text":"<button label>"}
        - search_in_app: args {"text":"<query>"}
        DEVICE TOOLS:
        - send_email: args {"contact":"<email address>","key":"<subject>","text":"<body>"}
        - send_sms: args {"contact":"<name or phone>","text":"<msg>"}
        - send_whatsapp: args {"contact":"<name or phone>","text":"<msg>"}
        - call_contact: args {"contact":"<name or phone>"}
        - set_alarm: args {"hour":7,"minute":30,"text":"<label>"}
        - set_timer: args {"seconds":60,"text":"<label>"}
        - draft_email: args {"contact":"<to>","key":"<subject>","text":"<body>"}
        - frame.email_compose: args {"contact":"<to>","key":"<subject>","text":"<body>"}
        - frame.email_write: args {"contact":"<to>","key":"<subject>","text":"<body>"}
        - frame.email_edit: args {"contact":"<to>","key":"<subject>","text":"<body>"}
        - frame.email_read: args {}
        - draft_sms: args {"contact":"<phone_or_name>","text":"<body>"}
        - draft_whatsapp: args {"contact":"<phone_or_self>","text":"<body>"}
        - add_calendar_event: args {"key":"<title>","text":"<date e.g. tomorrow>","value":"<description or optional time>"}
        - dial_number: args {"phone":"<number>"}
        - save_note: args {"key":"<title>","value":"<note text>"}
        - web_search: args {"text":"<query>","app":"chrome optional"}
        - frame.serpapi_search: args {"engine":"<google|google_maps|google_local|google_news|google_lens|google_images|google_shopping|youtube|google_scholar>","query":"<search text>","location":"<optional city or place>"} (route serapi, google map, and nearby <place> queries to engine=google_maps)
        - play_media_search: args {"text":"<query>","app":"youtube optional"}
        - open_app: args {"app":"<name>"}
        - list_apps: args {"text":"<optional filter like dm or telegram>"}
        - open_whatsapp_chat: args {"phone":"<digits>","text":"<optional msg>"}
        - open_telegram_chat: args {"username":"<@bot_or_username>"}
        - open_url: args {"text":"<https://...>"}
        - open_latest_photo: args {}
        - open_downloads: args {"text":"<optional file name>"}
        - download_url: args {"text":"<optional url; uses clipboard if omitted>","app":"1dm|adm optional"}
        - share_text: args {"text":"<text or url>","app":"<optional target app>"}
        - take_screenshot: args {}
        - frame.take_screenshot: args {}
        - read_notifications: args {}
        - read_screen: args {}
        - tap: args {"id":<id_from_VALID_IDS>}
        - long_press: args {"id":<id_from_VALID_IDS>}
        - long_press_text: args {"text":"<visible msg/file to open Forward/Copy menu>"}
        - tap_text: args {"text":"<visible button or row>"}
        - type: args {"id":<id_from_VALID_IDS>,"text":"<value>"}
        - type_text: args {"text":"<value>"}
        - submit_enter: args {}
        - tap_send: args {}
        - scroll: args {"dir":"up|down|left|right"}
        - swipe: args {"sx":500,"sy":900,"ex":500,"ey":300}
        - back: args {}
        - home: args {}
        - notifications: args {}
        - quick_settings: args {}
        - wait_for_text: args {"text":"<word or http>","seconds":10}
        - copy_link_from_screen: args {"text":"<optional keyword>"}
        - copy_text: args {"text":"<value>"}
        - read_clipboard: args {}
        - set_clipboard: args {"text":"<value>"}
        - paste_clipboard: args {}
        - paste_into: args {"id":<optional_node_id>,"text":"<optional field label/hint>"}
        - save_memory: args {"key":"<short name>","value":"<fact or @handle>"}
        - search_memory: args {"text":"<keyword>"}
        - save_skill: args {"key":"<short workflow name>","value":"<step-by-step recipe>"}
        - wait_settled: args {}
        - torch: args {"enabled":true|false}
        - wifi_settings: args {}
        - bluetooth_settings: args {}
        - media_key: args {"text":"play_pause|next|prev"}
        - maps_nav: args {"text":"<destination>"}
        - done: args {"summary":"<concise final reply>"}
        - ask_user: args {"summary":"<one clear question>","choices":["option 1","option 2"]}
    """.trimIndent()

    suspend fun executeSuspend(action: AgentAction): ToolExecResult {
        val repo = memoryRepository
        val result = when (action.tool) {
            "send_email" -> executeSendEmail(action)
            "frame.email_read", "email_read" -> {
                val res = com.kairos.agent.skills.EmailSkill.readUnreadOrOpenApp(context)
                ToolExecResult(res.ok, res.detail, mutatesScreen = res.mode == "open_mail_app")
            }
            "send_sms" -> executeSendSms(action)
            "send_whatsapp" -> executeSendWhatsApp(action)
            "call_contact" -> executeCallContact(action)
            "take_screenshot" -> executeTakeScreenshot()
            "frame.take_screenshot" -> {
                val a11y = AgentAccessibilityService.instance
                val ok = a11y?.takeGlobalScreenshot() == true
                val msg = when {
                    a11y == null -> "Accessibility Service is OFF"
                    ok -> "Screenshot captured"
                    else -> "Screenshot failed"
                }
                com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus(msg)
                ToolExecResult(ok, msg)
            }
            "frame.serpapi_search", "serpapi_search" -> {
                val engine = action.key?.takeIf { it.isNotBlank() } ?: "google"
                val query = action.text?.takeIf { it.isNotBlank() } ?: action.summary.orEmpty()
                val location = action.value?.takeIf { it.isNotBlank() }
                val res = com.kairos.agent.skills.SerpApiClient(context).search(
                    engine = engine,
                    query = query,
                    location = location
                )
                val badge = res.engineTag()
                val statusSuffix = if (res.ok) "ok" else res.errorCode.ifBlank { "failed" }
                com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus("$badge · $statusSuffix")
                ToolExecResult(res.ok, "[$badge] ${res.summary}", mutatesScreen = false)
            }
            "read_notifications" -> executeReadNotifications()
            "wait_for_text" -> {
                val a11y = AgentAccessibilityService.instance
                    ?: return ToolExecResult(false, "Accessibility Service is OFF")
                val target = (action.text ?: action.value).orEmpty().trim()
                val timeoutMs = ((action.seconds ?: 10).coerceIn(1, 18)) * 1_000L
                val (found, snap) = a11y.waitForUiChange(target.ifBlank { null }, timeoutMs)
                val note = when {
                    target.isNotBlank() && found -> "Found \"$target\" on ${snap.packageName}"
                    target.isNotBlank() -> "Timed out (${timeoutMs / 1000}s) waiting for \"$target\""
                    found -> "Screen updated (${snap.packageName})"
                    else -> "No screen change after ${timeoutMs / 1000}s"
                }
                ToolExecResult(found, note, mutatesScreen = true)
            }
            "wait_seconds" -> {
                ToolExecResult(false, "wait_seconds is disabled as a standalone step; take a goal-directed action or finish with done/ask_user.")
            }
            "save_skill" -> {
                val name = (action.key ?: action.text).orEmpty().trim()
                val recipe = (action.value ?: action.summary ?: action.text).orEmpty().trim()
                if (repo == null) return ToolExecResult(false, "Memory repository unavailable")
                if (name.isBlank() || recipe.isBlank()) return ToolExecResult(false, "Need key (name) and value (steps) for save_skill")
                repo.saveSkill(
                    com.kairos.agent.memory.SkillEntity(
                        appPackage = AgentAccessibilityService.liveTree.value.packageName.ifBlank { "global" },
                        intentKey = name.lowercase(),
                        stepsJson = recipe,
                        verificationSteps = "user_taught",
                        successCount = 1,
                        failureCount = 0
                    )
                )
                ToolExecResult(true, "Learned skill \"$name\". I'll follow it automatically next time.")
            }
            "save_memory", "remember", "save_note" -> {
                val value = (action.value ?: action.text ?: action.summary).orEmpty().trim()
                val key = (action.key ?: inferKey(value)).trim().ifBlank { "note" }
                if (repo == null) return ToolExecResult(false, "Memory repository unavailable")
                if (value.isEmpty()) return ToolExecResult(false, "Missing value to save")
                val safeValue = com.kairos.agent.core.PrivacyScreenGuard.redactText(value)
                val saved = repo.rememberFact(key = key, value = safeValue, category = MemoryCategories.NOTES, source = "agent")
                ToolExecResult(true, "Saved in notes: ${saved.key} = ${saved.value}")
            }
            "search_memory", "recall_memory" -> {
                val query = (action.text ?: action.key ?: action.value).orEmpty().trim()
                if (repo == null) return ToolExecResult(false, "Memory repository unavailable")
                val trace = repo.retrieveForPrompt(query)
                if (trace.factsUsed.isEmpty()) {
                    ToolExecResult(true, "No saved memories matched \"$query\"")
                } else {
                    val found = trace.factsUsed.take(6).joinToString("; ") { "${it.key}=${it.value}" }
                    ToolExecResult(true, "Found memories: $found")
                }
            }
            else -> execute(action)
        }
        DebugLog.info(
            "TOOL",
            "tool=${action.tool} ok=${result.ok} detail=\"${com.kairos.agent.core.PrivacyScreenGuard.redactForLog(result.detail.take(120))}\""
        )
        return result
    }

    private suspend fun resolveRecipientPhone(rawTarget: String): ContactResolution {
        val clean = rawTarget.trim()
        if (clean.isEmpty()) return ContactResolution.Missing("Missing contact name or phone number.")
        if (MessageChannelPolicy.containsEmail(clean)) {
            return ContactResolution.Missing("Refused phone lookup for email address \"$clean\". Use email only.")
        }
        val digits = clean.filter { it.isDigit() }
        if (digits.length >= 6 && digits.length >= clean.length - 4) {
            return ContactResolution.Resolved(clean, clean)
        }

        // Check memory aliases first
        val memRepo = memoryRepository
        if (memRepo != null) {
            val facts = memRepo.retrieveForPrompt(clean).factsUsed
            val phoneFact = facts.firstOrNull { f ->
                (f.key.equals(clean, ignoreCase = true) || f.key.contains(clean, ignoreCase = true)) &&
                    f.value.filter { it.isDigit() }.length >= 7
            }
            if (phoneFact != null) {
                return ContactResolution.Resolved(phoneFact.key, phoneFact.value.filter { it.isDigit() || it == '+' })
            }
        }

        // ContactsContract lookup
        val matches = DeviceIntents.lookupContacts(context, clean)
        return when {
            matches.size == 1 -> ContactResolution.Resolved(matches[0].displayName, matches[0].phoneNumber)
            matches.size > 1 -> {
                val list = matches.take(4).joinToString(", ") { "${it.displayName} (${it.phoneNumber})" }
                ContactResolution.Ambiguous("Multiple contacts match \"$clean\": $list. Which one?")
            }
            else -> ContactResolution.Missing("Could not find a phone number for \"$clean\". Grant Contacts access or give the number.")
        }
    }

    private suspend fun executeSendEmail(action: AgentAction): ToolExecResult {
        val rawRecipient = listOf(action.contact, action.phone, action.value).firstOrNull { MessageChannelPolicy.containsEmail(it) }
            ?: action.contact.orEmpty()
        val emailAddr = MessageChannelPolicy.extractEmail(rawRecipient)
            ?: return ToolExecResult(
                false,
                "Refused: send_email requires a valid email address (stopped — will not switch to WhatsApp/SMS).",
                isTerminal = true,
                needsUserInput = true
            )
        val subject = action.key.orEmpty().trim()
        val body = (action.text ?: action.value).orEmpty().trim()
        if (body.isEmpty()) {
            return ToolExecResult(false, "What should I write in the email to $emailAddr?", isTerminal = true, needsUserInput = true)
        }
        val opened = DeviceIntents.openEmailComposeForSend(context, emailAddr, subject, body, preferGmail = action.appName?.contains("gmail", ignoreCase = true) == true)
        if (!opened) {
            return ToolExecResult(false, "Email failed: no email app available to send to $emailAddr. Stopped (did not switch channels).", isTerminal = true)
        }
        val a11y = AgentAccessibilityService.instance
        if (a11y != null) {
            var composeVisible = false
            for (i in 0..8) {
                delay(300L)
                val snap = a11y.refreshTreeNow()
                if (snap.packageName.contains("gm", ignoreCase = true) ||
                    snap.packageName.contains("mail", ignoreCase = true) ||
                    snap.packageName.contains("outlook", ignoreCase = true)
                ) {
                    composeVisible = true
                    break
                }
            }
            if (composeVisible) {
                val tapped = a11y.tapSendButton()
                if (tapped != null) {
                    delay(900L)
                    val after = a11y.refreshTreeNow()
                    val stillInCompose = after.nodes.any {
                        it.contentDescription.equals("Send", ignoreCase = true) ||
                            it.text.equals("Send", ignoreCase = true) ||
                            it.viewId.endsWith(":id/send")
                    }
                    return if (!stillInCompose) {
                        ToolExecResult(true, "Sent email via ${action.appName ?: "Email"} to $emailAddr.", mutatesScreen = true)
                    } else {
                        ToolExecResult(false, "Tapped Send in email for $emailAddr, but the compose screen is still open — please check before assuming sent.", mutatesScreen = true)
                    }
                }
            }
        }
        return ToolExecResult(
            false,
            "Opened email to $emailAddr with your message, but could not tap/verify Send automatically — please tap Send in your email app.",
            mutatesScreen = true
        )
    }

    private suspend fun executeSendSms(action: AgentAction): ToolExecResult {
        if (MessageChannelPolicy.shouldRefuseMessagingTool("send_sms", action.phone, action.contact, action.appName)) {
            DebugLog.warn("ToolSMS", "Refused email request in executeSendSms contact=${action.contact} app=${action.appName}")
            return ToolExecResult(false, "Refused: cannot send an email address via SMS. Use email only.", isTerminal = true)
        }
        val target = (action.phone ?: action.contact ?: action.appName).orEmpty().trim()
        val body = (action.text ?: action.value).orEmpty().trim()
        if (target.isEmpty()) return ToolExecResult(false, "Who should I send the SMS to?", isTerminal = true, needsUserInput = true)
        if (body.isEmpty()) return ToolExecResult(false, "What message should I send?", isTerminal = true, needsUserInput = true)

        val resolved = when (val r = resolveRecipientPhone(target)) {
            is ContactResolution.Resolved -> r
            is ContactResolution.Ambiguous -> return ToolExecResult(false, r.prompt, isTerminal = true, needsUserInput = true)
            is ContactResolution.Missing -> return ToolExecResult(false, r.reason, isTerminal = true, needsUserInput = true)
        }

        val res = DeviceIntents.sendSmsDirect(context, resolved.phone, body)
        DebugLog.info("ToolSMS", "to=${resolved.name} ok=${res.ok} status=${res.status}")
        return ToolExecResult(res.ok, if (res.ok) "${res.status} to ${resolved.name}." else res.status)
    }

    /**
     * Deterministic WhatsApp sender (never free-form planning):
     * resolve -> wa.me deep link -> settle -> set text if empty -> localized Send tap ->
     * verify input empty AND outgoing bubble contains text -> retry up to 2 times.
     */
    private suspend fun executeSendWhatsApp(action: AgentAction): ToolExecResult {
        if (MessageChannelPolicy.shouldRefuseMessagingTool("send_whatsapp", action.phone, action.contact, action.appName)) {
            DebugLog.warn("ToolWA", "Refused email request in executeSendWhatsApp contact=${action.contact} app=${action.appName}")
            return ToolExecResult(false, "Refused: cannot send an email address via WhatsApp. Use email only.", isTerminal = true)
        }
        val target = (action.phone ?: action.contact ?: action.appName).orEmpty().trim()
        val message = (action.text ?: action.value).orEmpty().trim()
        if (target.isEmpty()) return ToolExecResult(false, "Who should I message on WhatsApp?", isTerminal = true, needsUserInput = true)
        if (message.isEmpty()) return ToolExecResult(false, "What message should I send on WhatsApp?", isTerminal = true, needsUserInput = true)

        val resolved = when (val r = resolveRecipientPhone(target)) {
            is ContactResolution.Resolved -> r
            is ContactResolution.Ambiguous -> return ToolExecResult(false, "contact not found (ambiguous): ${r.prompt}", isTerminal = true, needsUserInput = true)
            is ContactResolution.Missing -> return ToolExecResult(false, "contact not found: ${r.reason}", isTerminal = true, needsUserInput = true)
        }

        if (!DeviceIntents.isWhatsAppInstalled(context)) {
            return ToolExecResult(false, "app not installed: WhatsApp is not installed on this device.")
        }

        val a11y = AgentAccessibilityService.instance
            ?: return ToolExecResult(false, "accessibility service off: enable Kairos in Readiness to send WhatsApp messages.")

        val opened = DeviceIntents.openWhatsAppChat(context, resolved.phone, message)
        if (!opened) {
            return ToolExecResult(false, "deep link rejected: could not open WhatsApp chat for ${resolved.name}.")
        }

        // Wait for WhatsApp chat screen to open and settle
        var onWhatsApp = false
        for (i in 0..28) {
            delay(150L)
            val snap = a11y.refreshTreeNow()
            if (snap.packageName.contains("whatsapp", ignoreCase = true)) {
                onWhatsApp = true
                if (!a11y.isInputFieldEmpty() || a11y.getBestInputFieldText() != null) break
            }
        }
        if (!onWhatsApp) {
            return ToolExecResult(false, "timeout: WhatsApp chat screen did not open for ${resolved.name}.", mutatesScreen = true)
        }

        var lastFailure = "node not found: Send button tap failed"
        for (attempt in 1..2) {
            // Ensure input box contains the message (Malayalam-safe ACTION_SET_TEXT only if empty)
            val currentText = a11y.getBestInputFieldText().orEmpty()
            if (currentText.isBlank() || !currentText.contains(message.take(12), ignoreCase = true)) {
                val typed = a11y.typeIntoBestField(message)
                if (!typed) {
                    lastFailure = "node not found: could not fill WhatsApp message box (attempt $attempt)"
                    delay(250L)
                    continue
                }
                delay(180L)
            }

            if (a11y.isInputFieldEmpty()) {
                lastFailure = "empty input guard: skipped Send tap because message field is empty (attempt $attempt)"
                DebugLog.warn("ToolWA", lastFailure)
                delay(450L)
                continue
            }

            val sendLabel = a11y.tapSendButton(requireNonEmptyInput = true)
            if (sendLabel == null) {
                lastFailure = "node not found: Send button not found on WhatsApp screen (attempt $attempt)"
                delay(500L)
                continue
            }
            com.kairos.agent.core.SkillSelectorCache.put("whatsapp.send_button", label = sendLabel)

            // Wait briefly for message dispatch & verify BOTH empty input AND outgoing bubble
            delay(750L)
            val inputEmpty = a11y.isInputFieldEmpty()
            val bubbleFound = a11y.hasOutgoingBubbleContaining(message)
            DebugLog.info(
                "ToolWA",
                "Attempt $attempt to=${resolved.name} sendLabel=$sendLabel inputEmpty=$inputEmpty bubbleFound=$bubbleFound"
            )
            if (inputEmpty && bubbleFound) {
                return ToolExecResult(
                    true,
                    "WhatsApp message verified sent to ${resolved.name} (input cleared & outgoing bubble visible).",
                    mutatesScreen = true
                )
            }
            lastFailure = when {
                !inputEmpty -> "timeout: input box still contains unsent text after tapping Send (attempt $attempt)"
                else -> "timeout: input cleared but outgoing bubble not confirmed yet (attempt $attempt)"
            }
            delay(600L)
        }

        return ToolExecResult(false, "WhatsApp failed: $lastFailure.", mutatesScreen = true)
    }

    private suspend fun executeCallContact(action: AgentAction): ToolExecResult {
        val rawTarget = (action.phone ?: action.contact ?: action.text).orEmpty().trim()
        if (rawTarget.isEmpty()) return ToolExecResult(false, "Who should I call?", isTerminal = true, needsUserInput = true)
        val (cleanTarget, appHint, simSlot) = FastCommandRouter.parseCallTargetAndApp(rawTarget)
        val executor = com.kairos.agent.device.CallActionExecutor(context)
        val res = executor.placeCall(
            request = com.kairos.agent.device.CallRequest(
                target = cleanTarget,
                callType = com.kairos.agent.device.CallType.VOICE,
                appHint = action.appName?.takeIf { it.isNotBlank() } ?: appHint,
                simSlotHint = simSlot
            )
        )
        return ToolExecResult(
            ok = res.ok,
            detail = res.spokenMessage,
            mutatesScreen = res.ok,
            isTerminal = !res.ok && res.needsMicListen,
            needsUserInput = res.needsMicListen
        )
    }

    private suspend fun executeTakeScreenshot(): ToolExecResult {
        val shizuku = com.kairos.agent.device.ShizukuShellExecutor.instance
        if (shizuku?.isEmergencyStopped == true) {
            return ToolExecResult(false, "Aborted: emergency stop active.")
        }
        val bmp = ActionRouter.takeScreenshot(shizuku)
        if (bmp != null) {
            val info = "${bmp.width}x${bmp.height}"
            val src = if (shizuku?.isActive() == true) "Shizuku screencap" else "Accessibility"
            if (!bmp.isRecycled) bmp.recycle()
            return ToolExecResult(true, "Captured screenshot via $src ($info)")
        }
        val a11y = AgentAccessibilityService.instance
            ?: return ToolExecResult(false, "Shizuku and Accessibility Service are both OFF — cannot take screenshot.")
        return when (val res = a11y.takeScreenshotBitmap()) {
            is KairosScreenshotResult.Success -> {
                val info = "${res.bitmap.width}x${res.bitmap.height}"
                if (!res.bitmap.isRecycled) res.bitmap.recycle()
                ToolExecResult(true, "Captured accessibility screenshot ($info)")
            }
            KairosScreenshotResult.SecureWindow -> ToolExecResult(true, "Screen is marked secure window (tree only)")
            KairosScreenshotResult.Unsupported -> ToolExecResult(false, "Screenshot requires Android 11+ (API 30+)")
            is KairosScreenshotResult.Failed -> ToolExecResult(false, "Screenshot failed: ${res.reason}")
        }
    }

    private fun executeReadNotifications(): ToolExecResult {
        val items = NotificationHub.notifications.value.take(3)
        if (items.isEmpty()) return ToolExecResult(true, "No active notifications right now.")
        val summary = items.joinToString(". ") { n ->
            val who = n.title.ifBlank { n.appLabel }
            val body = n.text.take(60)
            if (body.isNotBlank()) "${n.appLabel}: $who — $body" else "${n.appLabel}: $who"
        }
        return ToolExecResult(true, summary)
    }

    fun execute(action: AgentAction, alternateStrategy: Boolean = false): ToolExecResult {
        val shizuku = com.kairos.agent.device.ShizukuShellExecutor.instance
        if (shizuku?.isEmergencyStopped == true) {
            return ToolExecResult(false, "Aborted: emergency stop active.", isTerminal = true)
        }
        val a11y = AgentAccessibilityService.instance
        return when (action.tool) {
            "open_app" -> {
                val query = action.appName ?: action.text.orEmpty()
                val apps = AppMatcher.listLaunchableApps(context)
                when (val match = AppMatcher.match(query, apps)) {
                    is AppMatchResult.Exact -> {
                        val ok = DeviceIntents.openApp(context, match.app.packageName)
                        ToolExecResult(
                            ok,
                            if (ok) "Opened ${match.app.label}" else "Failed to open ${match.app.label}",
                            mutatesScreen = ok
                        )
                    }
                    is AppMatchResult.Ambiguous -> {
                        val names = match.candidates.joinToString(" or ") { it.label }
                        ToolExecResult(false, "Which app: $names?", isTerminal = true, needsUserInput = true)
                    }
                    AppMatchResult.NotFound -> ToolExecResult(false, "App not found: $query")
                }
            }
            "set_alarm" -> {
                val h = action.hour ?: return ToolExecResult(false, "Missing alarm hour", isTerminal = true, needsUserInput = true)
                val m = action.minute ?: 0
                val ok = DeviceIntents.setAlarm(context, h, m, action.text ?: "Kairos Alarm")
                ToolExecResult(ok, if (ok) "Set alarm for $h:${m.toString().padStart(2, '0')}" else "Failed to set alarm", mutatesScreen = ok)
            }
            "set_timer" -> {
                val s = action.seconds ?: return ToolExecResult(false, "Missing timer seconds", isTerminal = true, needsUserInput = true)
                val ok = DeviceIntents.setTimer(context, s, action.text ?: "Kairos Timer")
                ToolExecResult(ok, if (ok) "Set timer for ${s}s" else "Failed to set timer", mutatesScreen = ok)
            }
            "draft_email" -> {
                val to = (action.contact ?: action.phone).orEmpty()
                val subject = action.key.orEmpty()
                val body = (action.text ?: action.value).orEmpty()
                val ok = DeviceIntents.draftEmail(context, to, subject, body)
                ToolExecResult(ok, if (ok) "Opened email draft${if (to.isNotBlank()) " to $to" else ""} (not sent) — review and tap Send." else "No email app available to draft", mutatesScreen = ok)
            }
            "frame.email_compose", "frame.email_write", "frame.email_edit", "email_compose", "email_write", "email_edit" -> {
                val to = (action.contact ?: action.phone).orEmpty()
                val subject = action.key.orEmpty()
                val body = (action.text ?: action.value).orEmpty()
                val res = com.kairos.agent.skills.EmailSkill.composeOrEdit(
                    context = context,
                    to = to,
                    subject = subject,
                    body = body,
                    isEdit = action.tool.endsWith("edit")
                )
                ToolExecResult(res.ok, res.detail, mutatesScreen = res.ok)
            }
            "draft_sms" -> {
                val phone = (action.phone ?: action.contact).orEmpty()
                val body = (action.text ?: action.value).orEmpty()
                val ok = DeviceIntents.openSms(context, phone, body)
                ToolExecResult(ok, if (ok) "Opened SMS draft${if (phone.isNotBlank()) " for $phone" else ""} (not sent) — review and tap Send." else "Could not open SMS composer", mutatesScreen = ok)
            }
            "draft_whatsapp" -> {
                val body = (action.text ?: action.value).orEmpty()
                val target = (action.phone ?: action.contact).orEmpty().trim()
                val isSelf = target.isBlank() || target.equals("myself", true) || target.equals("me", true) || target.equals("self", true)
                val ok = if (isSelf) {
                    DeviceIntents.draftWhatsAppToSelf(context, body)
                } else {
                    DeviceIntents.openWhatsAppChat(context, target, body)
                }
                ToolExecResult(ok, if (ok) "Opened WhatsApp draft${if (isSelf) " for yourself" else " for $target"} (not sent) — review and tap Send." else "Could not open WhatsApp draft", mutatesScreen = ok)
            }
            "add_calendar_event" -> {
                val title = (action.key ?: action.text ?: "Kairos Event").trim()
                val dateHint = action.text?.takeIf { !it.equals(title, ignoreCase = true) }
                val timeHint = action.hour?.let { h ->
                    val m = (action.minute ?: 0).coerceIn(0, 59)
                    String.format(java.util.Locale.US, "%02d:%02d", h, m)
                }
                val timing = DeviceIntents.resolveEventTiming(dateHint = dateHint, timeHint = timeHint)
                val desc = (action.value ?: action.summary).orEmpty()
                val ok = DeviceIntents.addCalendarEvent(
                    context = context,
                    title = title,
                    startMs = timing.startMs,
                    endMs = timing.endMs,
                    allDay = timing.allDay,
                    description = desc
                )
                ToolExecResult(
                    ok,
                    if (ok) "Opened Calendar event form for \"$title\" (${timing.displayLabel}) — tap Save to finish." else "No calendar app available",
                    mutatesScreen = ok
                )
            }
            "dial_number" -> {
                val num = (action.phone ?: action.contact ?: action.text).orEmpty()
                val ok = DeviceIntents.openDialer(context, num.ifBlank { null })
                ToolExecResult(ok, if (ok) "Opened dialer${if (num.isNotBlank()) " for $num" else ""}" else "Could not open dialer", mutatesScreen = ok)
            }
            "web_search" -> {
                val q = (action.text ?: action.value).orEmpty()
                val preferChrome = action.appName?.contains("chrome", ignoreCase = true) == true
                val ok = q.isNotBlank() && DeviceIntents.webSearch(context, q, preferChrome)
                ToolExecResult(ok, if (ok) "Searched web for \"$q\"" else "Web search failed", mutatesScreen = ok)
            }
            "play_media_search" -> {
                val q = (action.text ?: action.value).orEmpty()
                val pkg = if (action.appName?.contains("youtube", ignoreCase = true) == true) "com.google.android.youtube" else null
                val ok = q.isNotBlank() && DeviceIntents.playMediaSearch(context, q, pkg)
                ToolExecResult(ok, if (ok) "Searched media for \"$q\"" else "Media search failed", mutatesScreen = ok)
            }
            "open_whatsapp_chat" -> {
                val phone = (action.phone ?: action.contact ?: action.text).orEmpty()
                val ok = DeviceIntents.openWhatsAppChat(context, phone, action.text.takeIf { !action.phone.isNullOrBlank() || !action.contact.isNullOrBlank() })
                ToolExecResult(
                    ok,
                    if (ok) "Opened WhatsApp chat for $phone" else "Could not open WhatsApp chat for \"$phone\"",
                    mutatesScreen = ok
                )
            }
            "open_telegram_chat" -> {
                val handle = (action.username ?: action.text ?: action.appName).orEmpty()
                val ok = DeviceIntents.openTelegramChat(context, handle)
                ToolExecResult(
                    ok,
                    if (ok) "Opened Telegram chat for $handle" else "Could not open Telegram chat for \"$handle\"",
                    mutatesScreen = ok
                )
            }
            "open_url" -> {
                val url = (action.text ?: action.value).orEmpty()
                val ok = url.isNotBlank() && DeviceIntents.openUrl(context, url)
                ToolExecResult(ok, if (ok) "Opened URL $url" else "Failed to open URL", mutatesScreen = ok)
            }
            "open_latest_photo" -> {
                val ok = DeviceIntents.openLatestPhoto(context)
                ToolExecResult(ok, if (ok) "Opened gallery / latest photo" else "Failed to open gallery", mutatesScreen = ok)
            }
            "open_downloads" -> {
                val ok = DeviceIntents.openDownloads(context)
                val target = action.text?.takeIf { it.isNotBlank() }?.let { " for \"$it\"" }.orEmpty()
                ToolExecResult(ok, if (ok) "Opened Downloads$target" else "Failed to open Downloads", mutatesScreen = ok)
            }
            "download_url" -> {
                val url = (action.text ?: action.value).orEmpty().ifBlank {
                    DeviceIntents.readClipboard(context)
                }.trim()
                if (url.isBlank()) {
                    return ToolExecResult(false, "No URL provided and clipboard is empty. Call copy_link_from_screen first.")
                }
                val (ok, msg) = DeviceIntents.openUrlInDownloadManager(context, url, action.appName)
                ToolExecResult(ok, msg, mutatesScreen = ok)
            }
            "share_text" -> {
                val body = (action.text ?: action.value).orEmpty().ifBlank { DeviceIntents.readClipboard(context) }
                if (body.isBlank()) return ToolExecResult(false, "Nothing to share (text and clipboard are empty)")
                val pkg = action.appName?.let { hint ->
                    (AppMatcher.match(hint, AppMatcher.listLaunchableApps(context)) as? AppMatchResult.Exact)?.app?.packageName
                }
                val ok = DeviceIntents.shareTextToApp(context, body, pkg)
                ToolExecResult(ok, if (ok) "Shared text to ${action.appName ?: "share sheet"}" else "Failed to share text", mutatesScreen = ok)
            }
            "list_apps" -> {
                val filter = (action.text ?: action.appName).orEmpty().trim().lowercase()
                val apps = AppMatcher.listLaunchableApps(context)
                    .filter { filter.isBlank() || it.label.lowercase().contains(filter) || it.packageName.lowercase().contains(filter) }
                    .take(20)
                if (apps.isEmpty()) ToolExecResult(true, "No installed apps matched \"$filter\"")
                else ToolExecResult(true, "Apps: ${apps.joinToString(", ") { it.label }}")
            }
            "read_screen" -> {
                if (a11y == null) ToolExecResult(false, "Accessibility Service is OFF")
                else ToolExecResult(true, a11y.refreshTreeNow().toCompactText(55))
            }
            "tap_text" -> {
                val query = (action.text ?: action.value ?: action.appName).orEmpty()
                if (query.isBlank()) return ToolExecResult(false, "Missing text to tap")
                if (a11y == null) return ToolExecResult(false, "Accessibility Service is OFF")
                val matched = a11y.tapByText(query)
                ToolExecResult(
                    matched != null,
                    if (matched != null) "Tapped \"$matched\"" else "No node matching \"$query\"",
                    mutatesScreen = matched != null
                )
            }
            "long_press_text" -> {
                val query = (action.text ?: action.value ?: action.appName).orEmpty()
                if (query.isBlank()) return ToolExecResult(false, "Missing text to long-press")
                if (a11y == null) return ToolExecResult(false, "Accessibility Service is OFF")
                val matched = a11y.longPressByText(query)
                ToolExecResult(
                    matched != null,
                    if (matched != null) "Long-pressed \"$matched\"" else "No node matching \"$query\"",
                    mutatesScreen = matched != null
                )
            }
            "submit_enter" -> {
                if (a11y == null) return ToolExecResult(false, "Accessibility Service is OFF")
                val ok = a11y.submitImeEnter()
                ToolExecResult(ok, if (ok) "Submitted Enter/Search" else "IME Enter not available on active field", mutatesScreen = ok)
            }
            "type_text" -> {
                val txt = (action.text ?: action.value).orEmpty()
                if (txt.isEmpty()) return ToolExecResult(false, "Missing text to type")
                if (a11y == null) return ToolExecResult(false, "Accessibility Service is OFF")
                val ok = a11y.typeIntoBestField(txt, action.id)
                ToolExecResult(ok, if (ok) "Typed \"$txt\"" else "No editable field found", mutatesScreen = ok)
            }
            "tap_send" -> {
                if (a11y == null) return ToolExecResult(false, "Accessibility Service is OFF")
                val matched = a11y.tapSendButton()
                ToolExecResult(
                    matched != null,
                    if (matched != null) "Tapped Send (\"$matched\")" else "Send button not visible",
                    mutatesScreen = matched != null
                )
            }
            "tap" -> {
                val id = action.id ?: return ToolExecResult(false, "Missing mark id")
                val node = AgentAccessibilityService.liveTree.value.nodes.firstOrNull { it.id == id }
                val ok = if (shizuku != null && shizuku.isActive() && node != null && !alternateStrategy) {
                    ActionRouter.tapCoords(node.bounds.exactCenterX().toInt(), node.bounds.exactCenterY().toInt(), shizuku)
                } else {
                    a11y?.tapById(id, preferNativeNode = alternateStrategy) ?: false
                }
                val via = if (shizuku?.isActive() == true && !alternateStrategy) " (Shizuku)" else if (alternateStrategy) " (native)" else ""
                ToolExecResult(ok, if (ok) "Tapped [$id]$via" else "Could not tap [$id]", mutatesScreen = ok)
            }
            "long_press" -> {
                val id = action.id ?: return ToolExecResult(false, "Missing mark id")
                if (a11y == null) return ToolExecResult(false, "Accessibility Service is OFF")
                val ok = a11y.longPressById(id)
                ToolExecResult(ok, if (ok) "Long-pressed [$id]" else "Could not long-press [$id]", mutatesScreen = ok)
            }
            "type" -> {
                val id = action.id
                val txt = action.text ?: return ToolExecResult(false, "Missing text")
                if (shizuku != null && shizuku.isActive() && a11y == null) {
                    val ok = shizuku.inputText(txt).ok
                    return ToolExecResult(ok, if (ok) "Typed \"$txt\" (Shizuku)" else "Shizuku input text failed", mutatesScreen = ok)
                }
                if (a11y == null) return ToolExecResult(false, "Accessibility Service is OFF")
                val ok = if (id != null) a11y.typeInto(id, txt) else a11y.typeIntoBestField(txt)
                ToolExecResult(ok, if (ok) "Typed \"$txt\"" else "Could not type into field", mutatesScreen = ok)
            }
            "scroll" -> {
                if (a11y == null && shizuku?.isActive() != true) return ToolExecResult(false, "Accessibility Service is OFF")
                val dir = action.direction ?: "down"
                val ok = a11y?.scroll(dir, preferNativeAction = alternateStrategy) ?: run {
                    val dm = context.resources.displayMetrics
                    val cx = dm.widthPixels * 0.5f
                    val (sy, ey) = if (dir.equals("up", true)) dm.heightPixels * 0.30f to dm.heightPixels * 0.72f
                    else dm.heightPixels * 0.72f to dm.heightPixels * 0.30f
                    ActionRouter.swipe(cx, sy, cx, ey, 280, shizuku)
                }
                ToolExecResult(ok, if (ok) "Scrolled $dir${if (alternateStrategy) " (native)" else ""}" else "Scroll failed", mutatesScreen = ok)
            }
            "swipe" -> {
                val dm = context.resources.displayMetrics
                val sx = action.sx ?: (dm.widthPixels * 0.5f)
                val sy = action.sy ?: (dm.heightPixels * 0.72f)
                val ex = action.ex ?: (dm.widthPixels * 0.5f)
                val ey = action.ey ?: (dm.heightPixels * 0.28f)
                val ok = ActionRouter.swipe(sx, sy, ex, ey, 260, shizuku)
                ToolExecResult(ok, if (ok) "Swiped (${sx.toInt()},${sy.toInt()}→${ex.toInt()},${ey.toInt()})" else "Swipe failed", mutatesScreen = ok)
            }
            "back" -> {
                val ok = ActionRouter.pressBack(shizuku)
                ToolExecResult(ok, if (ok) "Pressed Back" else "Shizuku & Accessibility unavailable", mutatesScreen = ok)
            }
            "home" -> {
                val ok = ActionRouter.pressHome(shizuku)
                ToolExecResult(ok, if (ok) "Pressed Home" else "Shizuku & Accessibility unavailable", mutatesScreen = ok)
            }
            "recents" -> {
                val ok = ActionRouter.pressRecents(shizuku)
                ToolExecResult(ok, if (ok) "Opened Recents" else "Shizuku & Accessibility unavailable", mutatesScreen = ok)
            }
            "lock_screen", "lock" -> {
                val ok = ActionRouter.lockScreen(shizuku)
                ToolExecResult(ok, if (ok) "Locked screen" else "Could not lock screen", mutatesScreen = ok)
            }
            "volume_adjust" -> {
                val dir = (action.direction ?: action.text ?: "up").lowercase()
                val ok = ActionRouter.adjustVolume(dir, context, shizuku)
                ToolExecResult(ok, if (ok) "Volume $dir" else "Volume adjustment failed")
            }
            "force_stop" -> {
                val pkg = (action.appName ?: action.text).orEmpty()
                val ok = pkg.isNotBlank() && ActionRouter.forceStop(pkg, shizuku)
                ToolExecResult(ok, if (ok) "Force-stopped $pkg" else "Shizuku required for force-stop")
            }
            "wifi_toggle" -> {
                val on = action.enabled ?: true
                val ok = ActionRouter.setWifi(on, shizuku) || DeviceIntents.openWifiSettings(context)
                ToolExecResult(ok, if (ok) "Wi-Fi ${if (on) "on" else "off"}" else "Wi-Fi toggle failed")
            }
            "hotspot_toggle" -> {
                val on = action.enabled ?: true
                val res = ActionRouter.setHotspotVerified(on, context, shizuku)
                ToolExecResult(
                    res.confirmed,
                    when {
                        res.confirmed -> "Hotspot turned ${if (on) "on" else "off"}."
                        res.fallbackOpened -> "Could not confirm hotspot state; opened Hotspot settings"
                        else -> "Could not confirm hotspot state."
                    }
                )
            }
            "data_toggle" -> {
                val on = action.enabled ?: true
                val ok = ActionRouter.setData(on, shizuku)
                ToolExecResult(ok, if (ok) "Mobile data ${if (on) "on" else "off"}" else "Shizuku required for mobile data toggle")
            }
            "notifications" -> {
                val ok = a11y?.openNotifications() ?: false
                ToolExecResult(ok, if (ok) "Opened notifications" else "Accessibility Service is OFF", mutatesScreen = ok)
            }
            "quick_settings" -> {
                val ok = a11y?.openQuickSettings() ?: false
                ToolExecResult(ok, if (ok) "Opened quick settings" else "Accessibility Service is OFF", mutatesScreen = ok)
            }
            "copy_link_from_screen" -> {
                if (a11y == null) return ToolExecResult(false, "Accessibility Service is OFF")
                val copied = a11y.copyLinkFromScreen(action.text)
                val verified = copied != null && GoalEngine.verifyCopyHandoff(copied, expectUrl = true)
                DebugLog.logHandoff("{copied_link}", verified, copied ?: "no link found")
                ToolExecResult(verified, if (verified) "Copied & verified link: $copied" else "No valid http/https/magnet link visible")
            }
            "copy_text" -> {
                val txt = (action.text ?: action.value).orEmpty()
                val resolved = if (txt.isBlank() && a11y != null) {
                    a11y.readSelectedOrMatchingText(action.id)
                } else txt
                if (resolved.isEmpty()) return ToolExecResult(false, "Missing text to copy")
                DeviceIntents.writeClipboard(context, resolved)
                val clipCheck = DeviceIntents.readClipboard(context)
                val expectUrl = resolved.startsWith("http", ignoreCase = true) || resolved.startsWith("magnet:", ignoreCase = true)
                val verified = GoalEngine.verifyCopyHandoff(clipCheck.ifBlank { resolved }, expectUrl = expectUrl)
                DebugLog.logHandoff(if (expectUrl) "{copied_link}" else "{copied_text}", verified, resolved.take(60))
                ToolExecResult(verified, if (verified) "Copied to clipboard: ${resolved.take(60)}" else "Clipboard verification failed for ${resolved.take(40)}")
            }
            "set_clipboard" -> {
                val txt = (action.text ?: action.value).orEmpty()
                if (txt.isEmpty()) return ToolExecResult(false, "Missing text for set_clipboard")
                DeviceIntents.writeClipboard(context, txt)
                val clipCheck = DeviceIntents.readClipboard(context)
                val ok = clipCheck.isEmpty() || clipCheck.contains(txt.take(16))
                DebugLog.logHandoff("{clipboard}", ok, txt.take(60))
                ToolExecResult(ok, if (ok) "Set clipboard: ${txt.take(60)}" else "Failed to set clipboard")
            }
            "read_clipboard" -> {
                val clip = DeviceIntents.readClipboard(context)
                ToolExecResult(
                    true,
                    if (clip.isBlank()) "Clipboard is empty (Android 10+ limits background reads; bring app/Kairos to foreground)" else "Clipboard: $clip"
                )
            }
            "paste_clipboard", "paste_into" -> {
                if (a11y == null) return ToolExecResult(false, "Accessibility Service is OFF")
                val clip = DeviceIntents.readClipboard(context)
                val targetSelector = action.text ?: action.value
                val (ok, fieldAfter) = a11y.pasteClipboardIntoTarget(
                    preferredId = action.id,
                    fieldHint = targetSelector
                )
                val verified = ok && (clip.isBlank() || fieldAfter.isBlank() || GoalEngine.verifyPasteHandoff(fieldAfter, clip))
                DebugLog.logHandoff("{pasted_value}", verified, "target=${targetSelector ?: action.id ?: "best_field"}")
                ToolExecResult(
                    verified,
                    when {
                        verified -> "Pasted & verified into ${targetSelector ?: action.id?.let { "#$it" } ?: "field"}"
                        !ok -> "Failed to paste into ${targetSelector ?: "target field"}"
                        else -> "Paste verification failed: field did not contain clipboard value"
                    },
                    mutatesScreen = ok
                )
            }
            "wait_settled" -> ToolExecResult(true, "Waited for screen settle", mutatesScreen = true)
            "torch" -> {
                val on = action.enabled ?: true
                val ok = DeviceIntents.setTorch(context, on)
                ToolExecResult(ok, if (ok) "Flashlight ${if (on) "on" else "off"}" else "Torch unavailable")
            }
            "wifi_settings" -> {
                val ok = DeviceIntents.openWifiSettings(context)
                ToolExecResult(ok, if (ok) "Opened Wi-Fi settings" else "Failed", mutatesScreen = ok)
            }
            "bluetooth_settings" -> {
                val ok = DeviceIntents.openBluetoothSettings(context)
                ToolExecResult(ok, if (ok) "Opened Bluetooth settings" else "Failed", mutatesScreen = ok)
            }
            "media_key" -> {
                val code = when (action.text?.lowercase()) {
                    "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                    "prev", "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                }
                val ok = DeviceIntents.dispatchMediaKey(context, code)
                ToolExecResult(ok, if (ok) "Media key ${action.text ?: "play_pause"}" else "Failed")
            }
            "maps_nav" -> {
                val dest = action.text.orEmpty()
                val ok = dest.isNotBlank() && DeviceIntents.openMapsNavigation(context, dest)
                ToolExecResult(ok, if (ok) "Navigating to $dest" else "Maps launch failed", mutatesScreen = ok)
            }
            "done" -> ToolExecResult(true, action.summary ?: "Task completed", isTerminal = true)
            "ask_user" -> ToolExecResult(
                true,
                action.summary ?: "How should I proceed?",
                isTerminal = true,
                needsUserInput = true
            )
            else -> ToolExecResult(false, "Unknown tool: ${action.tool}")
        }
    }

    fun specFor(toolName: String): ToolSpec = ToolMetadataCatalog.specFor(toolName)

    fun allToolSpecs(): List<ToolSpec> = ToolMetadataCatalog.allSpecs()

    suspend fun executeWithMetadata(action: AgentAction): ToolMetadataExecutionResult =
        ToolMetadataCatalog.runWithMetadata(action) { executeSuspend(it) }

    private fun inferKey(value: String): String {
        val lower = value.lowercase()
        return when {
            lower.contains("bot") -> "bot"
            value.startsWith("@") -> "handle"
            else -> value.take(24)
        }
    }

    private sealed interface ContactResolution {
        data class Resolved(val name: String, val phone: String) : ContactResolution
        data class Ambiguous(val prompt: String) : ContactResolution
        data class Missing(val reason: String) : ContactResolution
    }
}
