package com.kairos.agent.brain

import android.content.Context
import com.kairos.agent.device.DeviceIntents
import com.kairos.agent.device.UiSnapshot
import java.util.UUID

enum class ActionRisk {
    SAFE,
    RISKY,
    FORBIDDEN
}

data class SideEffectVerdict(
    val risk: ActionRisk,
    val category: RiskCategory,
    val reason: String,
    val allowed: Boolean,
    val requiresConfirmation: Boolean = false
)

/**
 * Goal-Driven Side-Effect Guard:
 * - Classifies every action into SAFE, RISKY, or FORBIDDEN before execution.
 * - Flags sending, calling, deleting, paying, and granting permissions with `requiresConfirmation = true`.
 * - Routine actions (open app, alarm, timer, search, draft email/message, calendar draft, clipboard,
 *   notes/memory, scroll, read screen) execute without asking.
 * - Never permits pressing volume keys or toggling mute/DND/notification controls
 *   unless the user explicitly requested that category in TaskSpec.
 */
object SideEffectGuard {

    private val safeTools = setOf(
        "scroll", "swipe", "back", "home", "open_app", "read_screen",
        "read_notifications", "read_clipboard", "set_clipboard", "copy_text", "copy_link_from_screen",
        "wait_settled", "wait_seconds", "wait_for_text", "list_apps",
        "take_screenshot", "search_memory", "save_memory", "save_note", "web_search",
        "play_media_search", "open_url", "maps_nav", "done", "ask_user",
        "set_alarm", "set_timer", "draft_email", "draft_sms", "draft_whatsapp",
        "add_calendar_event", "dial_number", "open_whatsapp_chat", "open_telegram_chat"
    )

    private val muteLabels = listOf("mute", "unmute", "silent notification", "disable notification", "turn off notification", "silence")
    private val volumeLabels = listOf("volume", "ringer", "media volume", "alarm volume", "call volume", "sound level")
    private val dndLabels = listOf("do not disturb", "dnd", "zen mode", "silent mode", "vibrate only")
    private val deleteLabels = listOf("delete", "remove permanently", "trash", "clear history", "clear chat", "uninstall")
    private val purchaseLabels = listOf("buy now", "purchase", "pay now", "pay ", "checkout", "subscribe", "place order", "upi pay", "send money")
    private val installLabels = listOf("install", "apk", "sideload")
    private val permissionGrantLabels = listOf("allow", "grant", "while using the app", "only this time", "allow all the time")
    private val permissionPackages = listOf("permissioncontroller", "packageinstaller")

    fun classify(
        action: AgentAction,
        tree: UiSnapshot,
        spec: TaskSpec,
        notes: Map<String, String> = emptyMap()
    ): SideEffectVerdict {
        val tool = action.tool.lowercase()

        // 1. Explicit hard-blocked volume / mute / ringer tools
        if (tool in setOf("volume_up", "volume_down", "volume_mute", "mute", "unmute", "toggle_mute", "set_volume")) {
            val cat = if (tool.contains("volume")) RiskCategory.VOLUME_KEY else RiskCategory.MUTE_UNMUTE
            val allowed = cat in spec.allowedRiskyCategories
            return SideEffectVerdict(
                risk = if (allowed) ActionRisk.RISKY else ActionRisk.FORBIDDEN,
                category = cat,
                reason = if (allowed) "Allowed by TaskSpec ($cat)" else "Blocked: never adjust volume/mute unless asked",
                allowed = allowed
            )
        }
        if (tool in setOf("dnd", "set_dnd", "toggle_dnd", "ringer_mode")) {
            val allowed = RiskCategory.DND_RINGER in spec.allowedRiskyCategories
            return SideEffectVerdict(
                risk = if (allowed) ActionRisk.RISKY else ActionRisk.FORBIDDEN,
                category = RiskCategory.DND_RINGER,
                reason = if (allowed) "Allowed by TaskSpec" else "Blocked: never toggle DND/ringer unless asked",
                allowed = allowed
            )
        }

        // 2. Always-safe routine observation, navigation, and intent-draft tools
        if (tool in safeTools) {
            return SideEffectVerdict(ActionRisk.SAFE, RiskCategory.NONE, "Safe routine action", allowed = true, requiresConfirmation = false)
        }

        // 3. Explicit confirmation-gated tools (call, delete, pay, grant permission)
        if (tool in setOf("call_contact", "call", "direct_call")) {
            return SideEffectVerdict(
                risk = ActionRisk.RISKY,
                category = RiskCategory.CALL,
                reason = "Confirm before placing a call",
                allowed = true,
                requiresConfirmation = true
            )
        }
        if (tool.startsWith("delete") || tool == "uninstall_app") {
            return SideEffectVerdict(
                risk = ActionRisk.RISKY,
                category = RiskCategory.DELETE,
                reason = "Confirm before deleting",
                allowed = true,
                requiresConfirmation = true
            )
        }
        if (tool.startsWith("pay") || tool in setOf("purchase", "checkout", "send_money")) {
            return SideEffectVerdict(
                risk = ActionRisk.RISKY,
                category = RiskCategory.PURCHASE,
                reason = "Confirm before making a payment",
                allowed = true,
                requiresConfirmation = true
            )
        }
        if (tool == "tap_send" || tool == "send_email") {
            return SideEffectVerdict(
                risk = ActionRisk.SAFE,
                category = RiskCategory.SEND,
                reason = "Direct send allowed",
                allowed = true,
                requiresConfirmation = false
            )
        }

        // 4. Settings-changing tools
        if (tool in setOf("torch", "wifi_settings", "bluetooth_settings", "quick_settings")) {
            val allowed = if (tool == "quick_settings" || tool == "wifi_settings" || tool == "bluetooth_settings") {
                RiskCategory.CHANGE_SETTINGS in spec.allowedRiskyCategories || spec.goal.contains("settings", ignoreCase = true) ||
                    spec.goal.contains("wi-fi", ignoreCase = true) || spec.goal.contains("wifi", ignoreCase = true) ||
                    spec.goal.contains("bluetooth", ignoreCase = true)
            } else {
                true
            }
            return SideEffectVerdict(
                risk = ActionRisk.RISKY,
                category = RiskCategory.CHANGE_SETTINGS,
                reason = if (allowed) "Settings action allowed by task" else "Blocked: settings change not requested in TaskSpec",
                allowed = allowed
            )
        }

        // 5. Inspect target label for tap/long_press/tap_text to catch mute/volume/delete/purchase/permission-grant toggles
        if (tool in setOf("tap", "tap_text", "long_press", "long_press_text")) {
            val labelBlob = buildTargetLabel(action, tree)
            val pkgLower = tree.packageName.lowercase()
            val isPermissionScreen = permissionPackages.any { it in pkgLower }
            val category = when {
                isPermissionScreen && permissionGrantLabels.any { labelBlob == it || labelBlob.startsWith("$it ") || it in labelBlob } ->
                    RiskCategory.GRANT_PERMISSION
                muteLabels.any { it in labelBlob } -> RiskCategory.MUTE_UNMUTE
                volumeLabels.any { it in labelBlob } -> RiskCategory.VOLUME_KEY
                dndLabels.any { it in labelBlob } -> RiskCategory.DND_RINGER
                deleteLabels.any { it in labelBlob } -> RiskCategory.DELETE
                purchaseLabels.any { it in labelBlob } -> RiskCategory.PURCHASE
                installLabels.any { it in labelBlob } && !spec.goal.contains("install", ignoreCase = true) -> RiskCategory.INSTALL
                else -> RiskCategory.NONE
            }
            if (category != RiskCategory.NONE) {
                val needsConfirm = SecurityGateManager.requiresConfirmation(category)
                val allowed = needsConfirm || category in spec.allowedRiskyCategories
                return SideEffectVerdict(
                    risk = if (allowed) ActionRisk.RISKY else ActionRisk.FORBIDDEN,
                    category = category,
                    reason = when {
                        needsConfirm -> "Confirm before $category (\"$labelBlob\")"
                        allowed -> "Allowed risky tap ($category)"
                        else -> "Blocked risky tap matching \"$labelBlob\" ($category)"
                    },
                    allowed = allowed,
                    requiresConfirmation = needsConfirm
                )
            }
            return SideEffectVerdict(ActionRisk.SAFE, RiskCategory.NONE, "Safe UI tap", true)
        }

        // 6. Outbound send / forward check against target chat in scratchpad notes + confirmation gate
        if (tool in setOf("send_sms", "send_whatsapp", "forward_message")) {
            val intendedChat = notes["target_chat"]?.trim()?.lowercase().orEmpty()
            val actualTarget = (action.contact ?: action.phone ?: action.username ?: "").trim().lowercase()
            if (intendedChat.isNotBlank() && actualTarget.isNotBlank() &&
                !actualTarget.contains(intendedChat) && !intendedChat.contains(actualTarget) &&
                RiskCategory.DIFFERENT_CHAT !in spec.allowedRiskyCategories
            ) {
                return SideEffectVerdict(
                    risk = ActionRisk.FORBIDDEN,
                    category = RiskCategory.DIFFERENT_CHAT,
                    reason = "Blocked: target \"$actualTarget\" differs from intended chat \"$intendedChat\"",
                    allowed = false
                )
            }
            return SideEffectVerdict(
                risk = ActionRisk.SAFE,
                category = RiskCategory.SEND,
                reason = "Direct send allowed",
                allowed = true,
                requiresConfirmation = false
            )
        }

        return SideEffectVerdict(ActionRisk.SAFE, RiskCategory.NONE, "Safe default", true)
    }

    fun buildUndoRecord(
        context: Context,
        action: AgentAction,
        beforeTree: UiSnapshot
    ): UndoRecord? {
        return when (action.tool.lowercase()) {
            "open_app" -> UndoRecord(
                id = UUID.randomUUID().toString(),
                description = "Close ${action.appName ?: "opened app"} (go back)",
                undoAction = AgentAction(tool = "home", thought = "undo open_app")
            )
            "torch" -> {
                val prev = !(action.enabled ?: true)
                UndoRecord(
                    id = UUID.randomUUID().toString(),
                    description = "Turn flashlight ${if (prev) "on" else "off"}",
                    undoAction = AgentAction(tool = "torch", enabled = prev, thought = "undo torch")
                )
            }
            "copy_text", "copy_link_from_screen" -> {
                val prevClip = DeviceIntents.readClipboard(context)
                UndoRecord(
                    id = UUID.randomUUID().toString(),
                    description = "Restore previous clipboard",
                    undoAction = AgentAction(tool = "copy_text", text = prevClip, thought = "undo clipboard"),
                    previousClipboard = prevClip
                )
            }
            "quick_settings" -> UndoRecord(
                id = UUID.randomUUID().toString(),
                description = "Close Quick Settings",
                undoAction = AgentAction(tool = "back", thought = "undo quick_settings")
            )
            "wifi_settings" -> UndoRecord(
                id = UUID.randomUUID().toString(),
                description = "Return from Wi-Fi settings",
                undoAction = AgentAction(tool = "back", thought = "undo wifi_settings")
            )
            "tap_text", "tap" -> {
                if (action.text?.contains("wi-fi", ignoreCase = true) == true ||
                    action.text?.contains("wifi", ignoreCase = true) == true
                ) {
                    UndoRecord(
                        id = UUID.randomUUID().toString(),
                        description = "Toggle Wi-Fi back in Quick Settings",
                        undoAction = AgentAction(tool = "tap_text", text = action.text, thought = "undo wifi toggle")
                    )
                } else null
            }
            else -> null
        }
    }

    private fun buildTargetLabel(action: AgentAction, tree: UiSnapshot): String {
        val parts = mutableListOf<String>()
        action.text?.let { parts.add(it) }
        action.id?.let { id ->
            tree.nodes.firstOrNull { it.id == id }?.let { node ->
                parts.add(node.text)
                parts.add(node.contentDescription)
                parts.add(node.viewId)
            }
        }
        return parts.joinToString(" ").lowercase().trim()
    }
}
