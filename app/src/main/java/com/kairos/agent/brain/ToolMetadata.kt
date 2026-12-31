package com.kairos.agent.brain

import kotlinx.coroutines.withTimeoutOrNull

enum class ToolRiskLevel {
    LOW,
    MEDIUM,
    HIGH
}

enum class ToolCategory {
    SYSTEM,
    COMMUNICATION,
    PRODUCTIVITY,
    MEDIA,
    SEARCH,
    MEMORY,
    UI_AUTOMATION,
    CONVERSATION
}

data class ToolSpec(
    val name: String,
    val category: ToolCategory,
    val risk: ToolRiskLevel,
    val timeoutMs: Long = 10_000L,
    val mutatesScreen: Boolean = false,
    val supportsIdempotency: Boolean = false,
    val verificationHint: String = "",
    val summary: String = ""
)

data class ToolMetadataExecutionResult(
    val spec: ToolSpec,
    val result: ToolExecResult,
    val durationMs: Long,
    val timedOut: Boolean = false
)

/**
 * Additive typed metadata catalog for ToolRegistry.
 *
 * Keeps existing ToolRegistry.execute / executeSuspend dispatch paths untouched while giving
 * Mission Control, Workflow Composer, and Safety/Audit UIs consistent risk, timeout, and
 * verification metadata for every tool.
 */
object ToolMetadataCatalog {

    private val specs: Map<String, ToolSpec> = listOf(
        // Generic multi-step skills
        ToolSpec("forward_message", ToolCategory.COMMUNICATION, ToolRiskLevel.HIGH, 20_000L, true, false, "Target chat shows forwarded item", "Forward selected message to a chat"),
        ToolSpec("share_via_sheet", ToolCategory.SYSTEM, ToolRiskLevel.MEDIUM, 15_000L, true, false, "Target app opens with shared payload", "Share current content via Android sheet"),
        ToolSpec("wait_for_download", ToolCategory.MEDIA, ToolRiskLevel.LOW, 60_000L, false, true, "Download completion notification appears", "Wait for active download"),
        ToolSpec("scroll_to_find", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 15_000L, true, true, "Target text is visible on screen", "Scroll until target text appears"),
        ToolSpec("tap_inline_button", ToolCategory.UI_AUTOMATION, ToolRiskLevel.MEDIUM, 10_000L, true, false, "Screen changes after tap", "Tap matching inline button"),
        ToolSpec("search_in_app", ToolCategory.SEARCH, ToolRiskLevel.LOW, 12_000L, true, true, "Search results render", "Run search inside foreground app"),

        // Communication & high-risk side effects
        ToolSpec("send_email", ToolCategory.COMMUNICATION, ToolRiskLevel.HIGH, 15_000L, true, false, "Mail app confirms sent or draft queued", "Send email"),
        ToolSpec("send_sms", ToolCategory.COMMUNICATION, ToolRiskLevel.HIGH, 12_000L, false, false, "SMS sent PendingIntent succeeds", "Send SMS directly"),
        ToolSpec("send_whatsapp", ToolCategory.COMMUNICATION, ToolRiskLevel.HIGH, 20_000L, true, false, "Composer cleared and outgoing bubble visible", "Send WhatsApp message"),
        ToolSpec("call_contact", ToolCategory.COMMUNICATION, ToolRiskLevel.HIGH, 12_000L, true, false, "Call state transitions to offhook/dialing", "Call contact"),
        ToolSpec("dial_number", ToolCategory.COMMUNICATION, ToolRiskLevel.MEDIUM, 8_000L, true, true, "Dialer opens with number prefilled", "Open dialer with phone number"),
        ToolSpec("draft_email", ToolCategory.COMMUNICATION, ToolRiskLevel.LOW, 8_000L, true, true, "Draft email composer opens", "Compose email draft"),
        ToolSpec("frame.email_compose", ToolCategory.COMMUNICATION, ToolRiskLevel.LOW, 8_000L, true, true, "Draft email composer opens", "Compose email draft"),
        ToolSpec("frame.email_write", ToolCategory.COMMUNICATION, ToolRiskLevel.LOW, 8_000L, true, true, "Draft email composer opens", "Write email draft"),
        ToolSpec("frame.email_edit", ToolCategory.COMMUNICATION, ToolRiskLevel.LOW, 8_000L, true, true, "Draft email updated", "Edit email draft"),
        ToolSpec("frame.email_read", ToolCategory.COMMUNICATION, ToolRiskLevel.LOW, 8_000L, false, true, "Unread summary returned", "Read unread emails"),
        ToolSpec("draft_sms", ToolCategory.COMMUNICATION, ToolRiskLevel.LOW, 8_000L, true, true, "SMS draft opens", "Open SMS draft"),
        ToolSpec("draft_whatsapp", ToolCategory.COMMUNICATION, ToolRiskLevel.LOW, 8_000L, true, true, "WhatsApp chat opens with text prefilled", "Open WhatsApp draft"),
        ToolSpec("open_whatsapp_chat", ToolCategory.COMMUNICATION, ToolRiskLevel.LOW, 8_000L, true, true, "WhatsApp chat opens", "Open WhatsApp chat"),
        ToolSpec("open_telegram_chat", ToolCategory.COMMUNICATION, ToolRiskLevel.LOW, 8_000L, true, true, "Telegram chat opens", "Open Telegram chat"),

        // Productivity
        ToolSpec("set_alarm", ToolCategory.PRODUCTIVITY, ToolRiskLevel.LOW, 8_000L, true, false, "Clock alarm intent succeeds", "Set alarm"),
        ToolSpec("set_timer", ToolCategory.PRODUCTIVITY, ToolRiskLevel.LOW, 8_000L, true, false, "Clock timer intent succeeds", "Set countdown timer"),
        ToolSpec("add_calendar_event", ToolCategory.PRODUCTIVITY, ToolRiskLevel.MEDIUM, 10_000L, true, false, "Event visible in calendar provider", "Create calendar event"),
        ToolSpec("save_note", ToolCategory.PRODUCTIVITY, ToolRiskLevel.LOW, 6_000L, false, true, "Note stored in memory", "Save quick note"),

        // Search & media
        ToolSpec("web_search", ToolCategory.SEARCH, ToolRiskLevel.LOW, 10_000L, true, true, "Browser opens query", "Open web search"),
        ToolSpec("frame.serpapi_search", ToolCategory.SEARCH, ToolRiskLevel.LOW, 15_000L, false, true, "Results JSON returned", "Structured search via SerpApi"),
        ToolSpec("play_media_search", ToolCategory.MEDIA, ToolRiskLevel.LOW, 10_000L, true, true, "Media app opens query", "Search and play media"),
        ToolSpec("open_url", ToolCategory.SEARCH, ToolRiskLevel.LOW, 8_000L, true, true, "Browser opens URL", "Open URL"),
        ToolSpec("download_url", ToolCategory.MEDIA, ToolRiskLevel.MEDIUM, 12_000L, true, false, "Download manager receives URL", "Send URL to downloader"),
        ToolSpec("open_downloads", ToolCategory.MEDIA, ToolRiskLevel.LOW, 8_000L, true, true, "Downloads screen opens", "Open downloads folder"),
        ToolSpec("open_latest_photo", ToolCategory.MEDIA, ToolRiskLevel.LOW, 8_000L, true, true, "Latest photo opens", "Open latest photo"),
        ToolSpec("media_key", ToolCategory.MEDIA, ToolRiskLevel.LOW, 5_000L, false, false, "Media key dispatched", "Control media playback"),

        // System & device
        ToolSpec("open_app", ToolCategory.SYSTEM, ToolRiskLevel.LOW, 8_000L, true, true, "Target package in foreground", "Launch app"),
        ToolSpec("list_apps", ToolCategory.SYSTEM, ToolRiskLevel.LOW, 6_000L, false, true, "Matching app names returned", "List installed apps"),
        ToolSpec("share_text", ToolCategory.SYSTEM, ToolRiskLevel.MEDIUM, 8_000L, true, false, "Share target receives text", "Share text or URL"),
        ToolSpec("take_screenshot", ToolCategory.SYSTEM, ToolRiskLevel.LOW, 10_000L, false, true, "Screenshot saved", "Take screenshot"),
        ToolSpec("frame.take_screenshot", ToolCategory.SYSTEM, ToolRiskLevel.LOW, 10_000L, false, true, "Screenshot captured", "Capture screenshot"),
        ToolSpec("read_notifications", ToolCategory.SYSTEM, ToolRiskLevel.LOW, 6_000L, false, true, "Notification snapshot returned", "Read active notifications"),
        ToolSpec("read_screen", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 6_000L, false, true, "Accessibility snapshot returned", "Read visible screen"),
        ToolSpec("torch", ToolCategory.SYSTEM, ToolRiskLevel.LOW, 5_000L, false, true, "Torch state updated", "Toggle flashlight"),
        ToolSpec("wifi_settings", ToolCategory.SYSTEM, ToolRiskLevel.LOW, 6_000L, true, true, "Wi-Fi settings open", "Open Wi-Fi settings"),
        ToolSpec("bluetooth_settings", ToolCategory.SYSTEM, ToolRiskLevel.LOW, 6_000L, true, true, "Bluetooth settings open", "Open Bluetooth settings"),
        ToolSpec("maps_nav", ToolCategory.SYSTEM, ToolRiskLevel.LOW, 8_000L, true, true, "Maps navigation opens", "Start navigation in Maps"),

        // UI automation
        ToolSpec("tap", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 6_000L, true, false, "UI updates after tap", "Tap node by ID"),
        ToolSpec("long_press", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 6_000L, true, false, "Context menu appears", "Long press node by ID"),
        ToolSpec("long_press_text", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 6_000L, true, false, "Context menu appears", "Long press visible text"),
        ToolSpec("tap_text", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 6_000L, true, false, "UI updates after tap", "Tap visible text"),
        ToolSpec("type", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 6_000L, true, false, "Field contains typed text", "Type text into node"),
        ToolSpec("type_text", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 6_000L, true, false, "Focused field updated", "Type text"),
        ToolSpec("submit_enter", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 5_000L, true, false, "Form submitted", "Press enter"),
        ToolSpec("tap_send", ToolCategory.UI_AUTOMATION, ToolRiskLevel.HIGH, 6_000L, true, false, "Message sent", "Tap Send button"),
        ToolSpec("scroll", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 6_000L, true, false, "Viewport scrolled", "Scroll screen"),
        ToolSpec("swipe", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 6_000L, true, false, "Viewport changed", "Swipe gesture"),
        ToolSpec("back", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 5_000L, true, false, "Previous screen visible", "Press Back"),
        ToolSpec("home", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 5_000L, true, true, "Launcher visible", "Go Home"),
        ToolSpec("notifications", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 5_000L, true, true, "Shade visible", "Open notifications shade"),
        ToolSpec("quick_settings", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 5_000L, true, true, "Quick settings visible", "Open quick settings"),
        ToolSpec("wait_for_text", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 30_000L, false, true, "Text observed or timeout", "Wait for visible text"),
        ToolSpec("copy_link_from_screen", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 6_000L, false, true, "URL copied to clipboard", "Copy link from screen"),
        ToolSpec("copy_text", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 5_000L, false, true, "Clipboard updated", "Copy text to clipboard"),
        ToolSpec("read_clipboard", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 5_000L, false, true, "Clipboard text read", "Read clipboard"),
        ToolSpec("set_clipboard", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 5_000L, false, true, "Clipboard updated", "Set clipboard text"),
        ToolSpec("paste_clipboard", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 5_000L, true, false, "Clipboard pasted", "Paste clipboard"),
        ToolSpec("paste_into", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 6_000L, true, false, "Target field contains pasted text", "Paste into field"),
        ToolSpec("wait_settled", ToolCategory.UI_AUTOMATION, ToolRiskLevel.LOW, 8_000L, false, true, "Screen idle", "Wait for screen to settle"),

        // Memory & conversation
        ToolSpec("save_memory", ToolCategory.MEMORY, ToolRiskLevel.LOW, 5_000L, false, true, "Fact persisted in Room", "Save memory fact"),
        ToolSpec("search_memory", ToolCategory.MEMORY, ToolRiskLevel.LOW, 5_000L, false, true, "Matching facts returned", "Search memory"),
        ToolSpec("save_skill", ToolCategory.MEMORY, ToolRiskLevel.LOW, 5_000L, false, true, "Skill recipe persisted", "Save reusable skill"),
        ToolSpec("done", ToolCategory.CONVERSATION, ToolRiskLevel.LOW, 2_000L, false, true, "Terminal summary", "Complete task"),
        ToolSpec("ask_user", ToolCategory.CONVERSATION, ToolRiskLevel.LOW, 2_000L, false, true, "Clarifying question displayed", "Ask user for input")
    ).associateBy { it.name }

    fun allSpecs(): List<ToolSpec> = specs.values.sortedBy { it.name }

    fun specFor(toolName: String): ToolSpec {
        val norm = toolName.trim().lowercase()
        return specs[norm] ?: ToolSpec(
            name = norm.ifBlank { "unknown" },
            category = ToolCategory.SYSTEM,
            risk = ToolRiskLevel.MEDIUM,
            timeoutMs = 10_000L,
            summary = "Unregistered tool action"
        )
    }

    suspend fun runWithMetadata(
        action: AgentAction,
        executor: suspend (AgentAction) -> ToolExecResult
    ): ToolMetadataExecutionResult {
        val spec = specFor(action.tool)
        val started = System.currentTimeMillis()
        val result = withTimeoutOrNull(spec.timeoutMs) {
            executor(action)
        }
        val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(0L)
        return if (result != null) {
            ToolMetadataExecutionResult(spec = spec, result = result, durationMs = elapsed, timedOut = false)
        } else {
            ToolMetadataExecutionResult(
                spec = spec,
                result = ToolExecResult(ok = false, detail = "Tool '${spec.name}' timed out after ${spec.timeoutMs}ms."),
                durationMs = elapsed,
                timedOut = true
            )
        }
    }
}
