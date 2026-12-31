package com.kairos.agent.brain

/**
 * Confirmation gate manager for high-impact actions only:
 * - Sending (SMS, WhatsApp, email, forwarding)
 * - Calling (direct SIM/VoIP calls)
 * - Deleting (items, chats, files, history)
 * - Paying (checkout, purchase, UPI, subscribe)
 * - Granting permissions (Allow/Grant on permission dialogs)
 *
 * Routine actions (alarms, timers, web search, opening apps, reading screens,
 * drafting messages/emails, clipboard, notes/memory) run without asking.
 */
/**
 * Single source of truth for email detection and strict channel locking.
 * Prevents email addresses or email requests from ever being looked up as phone
 * contacts or routed to WhatsApp/SMS.
 */
object MessageChannelPolicy {
    val EMAIL_REGEX = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val EMAIL_WORD_REGEX = Regex("""\b(?:e-?mail|gmail|outlook|mail)\b""", RegexOption.IGNORE_CASE)

    fun extractEmail(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return EMAIL_REGEX.find(raw)?.value?.trim()
    }

    fun containsEmail(raw: String?): Boolean = extractEmail(raw) != null

    fun isEmailChannelName(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val l = raw.trim().lowercase()
        return l in setOf("email", "e-mail", "mail", "gmail", "outlook", "send_email", "draft_email") ||
            l.contains("email") || l.contains("e-mail") || l.contains("gmail")
    }

    fun isEmailRequest(channel: String?, vararg texts: String?): Boolean {
        if (isEmailChannelName(channel)) return true
        for (t in texts) {
            if (containsEmail(t)) return true
            if (!t.isNullOrBlank() && EMAIL_WORD_REGEX.containsMatchIn(t)) return true
        }
        return false
    }

    fun displayEmailChannel(channel: String?, originalText: String? = null): String {
        val c = channel.orEmpty().lowercase()
        val withoutEmails = originalText.orEmpty().replace(EMAIL_REGEX, " ").lowercase()
        return if (c.contains("gmail") || Regex("""\bgmail\b""").containsMatchIn(withoutEmails)) "Gmail" else "Email"
    }

    /**
     * Resolves the EXACT tool name for sending a message without ever silently
     * switching email to WhatsApp or SMS.
     */
    fun resolveSendTool(channel: String?, recipient: String?, originalText: String? = null): String? {
        if (containsEmail(recipient) || containsEmail(originalText) || isEmailChannelName(channel)) {
            return "send_email"
        }
        if (!originalText.isNullOrBlank() && EMAIL_WORD_REGEX.containsMatchIn(originalText) &&
            !originalText.lowercase().contains("whatsapp") && !originalText.lowercase().contains("sms")
        ) {
            return "send_email"
        }
        val clean = channel.orEmpty().trim().lowercase()
        return when {
            clean == "sms" || clean.contains("sms") || clean == "messages" -> "send_sms"
            clean == "whatsapp" || clean == "wa" || clean.contains("whatsapp") || clean.isBlank() -> "send_whatsapp"
            else -> null
        }
    }

    /** Returns true if a WhatsApp or SMS action must be refused because an email address is involved. */
    fun shouldRefuseMessagingTool(tool: String, vararg fields: String?): Boolean {
        if (tool != "send_whatsapp" && tool != "send_sms") return false
        return fields.any { containsEmail(it) || isEmailChannelName(it) }
    }
}

data class ConfirmedSendPayload(
    val channel: String,
    val tool: String,
    val recipient: String,
    val text: String,
    val subject: String = ""
) {
    fun toAction(): AgentAction = AgentAction(
        tool = tool,
        appName = channel,
        contact = recipient,
        phone = if (tool == "send_email") null else recipient.takeIf { it.filter(Char::isDigit).length >= 6 },
        key = subject.ifBlank { null },
        text = text
    )
}

data class ConfirmedCalendarPayload(
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val allDay: Boolean,
    val description: String = "",
    val location: String = "",
    val displayLabel: String = ""
)

data class PendingConfirmation(
    val category: RiskCategory,
    val action: AgentAction,
    val promptText: String,
    val targetLabel: String,
    val createdAtMs: Long = System.currentTimeMillis(),
    val sendPayload: ConfirmedSendPayload? = null,
    val calendarPayload: ConfirmedCalendarPayload? = null
)

class SecurityGateManager {
    @Volatile
    private var pending: PendingConfirmation? = null

    fun isStopped(): Boolean =
        com.kairos.agent.device.ShizukuShellExecutor.instance?.isEmergencyStopped == true

    fun pendingConfirmation(): PendingConfirmation? = pending

    fun requestConfirmation(
        category: RiskCategory,
        action: AgentAction,
        targetLabel: String = ""
    ): PendingConfirmation {
        val label = targetLabel.ifBlank {
            action.contact ?: action.phone ?: action.username ?: action.text?.take(40) ?: action.tool
        }
        val verb = when (category) {
            RiskCategory.SEND -> "send"
            RiskCategory.CALL -> "call"
            RiskCategory.DELETE -> "delete"
            RiskCategory.PURCHASE -> "pay/purchase"
            RiskCategory.GRANT_PERMISSION -> "grant permission"
            else -> action.tool
        }
        val req = PendingConfirmation(
            category = category,
            action = action,
            promptText = "Confirm before I $verb: $label?",
            targetLabel = label
        )
        pending = req
        return req
    }

    /**
     * Stores channel, tool, recipient and text in ONE immutable object.
     * Confirm MUST execute only this object without re-parsing or switching channels.
     */
    fun requestSendConfirmation(payload: ConfirmedSendPayload): PendingConfirmation {
        val action = payload.toAction()
        val label = "${payload.channel} to ${payload.recipient}: \"${payload.text}\""
        val req = PendingConfirmation(
            category = RiskCategory.SEND,
            action = action,
            promptText = "Send via $label?",
            targetLabel = label,
            sendPayload = payload
        )
        pending = req
        return req
    }

    /**
     * Stores a pending CalendarContract event insert awaiting user Confirm tap.
     */
    fun requestCalendarConfirmation(payload: ConfirmedCalendarPayload): PendingConfirmation {
        val action = AgentAction(
            tool = "add_calendar_event",
            key = payload.title,
            text = payload.displayLabel,
            value = payload.description.ifBlank { null }
        )
        val label = "\"${payload.title}\" (${payload.displayLabel})"
        val req = PendingConfirmation(
            category = RiskCategory.CHANGE_SETTINGS,
            action = action,
            promptText = "Add calendar event $label?",
            targetLabel = label,
            calendarPayload = payload
        )
        pending = req
        return req
    }

    fun consumePending(): PendingConfirmation? {
        val cur = pending
        pending = null
        return cur
    }

    fun clearAll() {
        pending = null
    }

    companion object {
        private val yesTokens = setOf("yes", "confirm", "ok", "okay", "sure", "go ahead", "do it", "proceed", "send it", "call", "athe", "ശരി", "അയയ്ക്കൂ")
        private val noTokens = setOf("no", "cancel", "stop", "don't", "dont", "abort", "never mind", "nevermind", "venda", "വേണ്ട", "നിർത്തൂ")

        fun isAffirmative(raw: String): Boolean {
            val clean = raw.trim().lowercase().trimEnd('.', '!', '?')
            return clean in yesTokens
        }

        fun isNegative(raw: String): Boolean {
            val clean = raw.trim().lowercase().trimEnd('.', '!', '?')
            return clean in noTokens
        }

        fun requiresConfirmation(category: RiskCategory): Boolean = category in setOf(
            RiskCategory.CALL,
            RiskCategory.DELETE,
            RiskCategory.PURCHASE,
            RiskCategory.GRANT_PERMISSION
        )
    }
}
