package com.kairos.agent.brain

import com.kairos.agent.memory.MemoryRepository
import kotlinx.coroutines.flow.first

/**
 * Built-in procedural playbooks + saved user skills injected into AgentBrain.
 * Teaches Kairos how to chain multi-app workflows across ANY Android app
 * (Telegram bots -> force-join -> forward -> File-to-Link -> 1DM/ADM download,
 * cross-app share/copy-paste, searches, downloads, settings, and messaging).
 */
object AgentPlaybooks {

    private data class Playbook(
        val id: String,
        val triggers: List<String>,
        val guide: String
    )

    private val builtInPlaybooks = listOf(
        Playbook(
            id = "telegram_bot_download_chain",
            triggers = listOf(
                "telegram", "bot", "1dm", "adm", "download", "file to link",
                "file2link", "peruchazhi", "perchazhi", "forward", "join", "movie"
            ),
            guide = """
                PLAYBOOK — Telegram Bot -> File-to-Link -> Download Manager (1DM/ADM):
                1. Resolve both bot handles from MEMORY_DATA/RECENT_CHAT (e.g., search bot @... and file-to-link bot @...). If missing a bot handle, ask ONLY for the missing @username once.
                2. Call open_telegram_chat {"username":"<search_bot>"}. If a START button appears, tap_text "START".
                3. Send the search phrase via type_text + tap_send.
                4. Call wait_for_text or wait_seconds (4-8s) so the bot finishes replying.
                5. If the bot asks you to join a channel/group ("Join", "Must Join", "Subscribe"): tap the channel link/button, tap_text "Join", press back, then tap_text "Try Again" / "Done" / "Verify" / "Refresh".
                6. Tap the matching file/result button (scroll down or tap "Next" if paginated). Wait for the actual file message to arrive.
                7. Forward the file to the File-to-Link bot: tap the Forward icon beside the file OR call long_press_text with the filename -> tap_text "Forward" -> choose/search the File-to-Link bot -> tap_send.
                8. Call wait_for_text {"text":"http","seconds":12} so the File-to-Link bot replies with a download link.
                9. Call copy_link_from_screen (picks the newest http/https/magnet URL automatically).
                10. Call download_url {"app":"1dm"} (uses the clipboard link directly and launches 1DM/1DM+/ADM!). If a confirmation popup opens inside 1DM, tap_text "Start" / "Download" / "OK" to actually start the download.
            """.trimIndent()
        ),
        Playbook(
            id = "download_manager_generic",
            triggers = listOf("download", "1dm", "adm", "magnet", "torrent", "link", "url", "save file"),
            guide = """
                PLAYBOOK — Download Any Link or File:
                - Prefer calling copy_link_from_screen -> download_url {"text":"<url>","app":"1dm"} (skips fragile paste taps).
                - If download_url opens a confirmation sheet in 1DM/ADM, tap_text "Start" or "Download" to begin.
                - If a download manager isn't installed or didn't accept the intent, read clipboard -> open_app target -> tap "+" / "Add" -> paste_clipboard -> tap_text "OK"/"Start".
            """.trimIndent()
        ),
        Playbook(
            id = "cross_app_transfer",
            triggers = listOf("copy", "paste", "share", "forward", "send to", "from ", "then open"),
            guide = """
                PLAYBOOK — Transfer Content Between Any Two Apps:
                1. In the source app, locate the target item/text (use scroll down or read_screen if needed).
                2. For links: call copy_link_from_screen. For plain messages/files: use long_press_text -> tap_text "Forward" / "Share" / "Copy", OR call share_text {"text":"...","app":"<target>"}.
                3. Open the target app via open_app (or let download_url/share_text launch it directly).
                4. Tap the destination chat/input field, call paste_clipboard (or type_text), and tap Send / Start / Save.
                5. Verify the result on the latest screen BEFORE calling done.
            """.trimIndent()
        ),
        Playbook(
            id = "in_app_search_and_act",
            triggers = listOf("search", "find", "look for", "browse", "play", "watch", "open "),
            guide = """
                PLAYBOOK — Search & Navigate in Any App:
                - For web/YouTube search, prefer web_search or play_media_search directly.
                - Inside any other app: tap the Search icon/bar -> type_text -> call submit_enter (or tap a Search/result row).
                - Never stop after just opening the app when the user asked for follow-up actions!
                - When a list is long, scroll down up to 3 times before concluding an item is missing.
            """.trimIndent()
        ),
        Playbook(
            id = "messaging_and_system",
            triggers = listOf("whatsapp", "sms", "text ", "message", "call", "alarm", "timer", "wifi", "bluetooth", "torch", "flashlight"),
            guide = """
                PLAYBOOK — Reliable Messaging & System Actions:
                - WhatsApp: always call send_whatsapp {"contact":"<name or phone>","text":"<msg>"} directly.
                - SMS: always call send_sms {"contact":"<name or phone>","text":"<msg>"} directly.
                - Call: call_contact {"contact":"<name or phone>"}.
                - Alarm/Timer/Torch/Settings: use set_alarm, set_timer, torch, wifi_settings, bluetooth_settings, quick_settings directly.
            """.trimIndent()
        )
    )

    /**
     * Returns matched built-in playbooks + relevant user-taught skills from Room DB.
     */
    suspend fun buildRelevantGuidance(
        userGoal: String,
        memoryRepository: MemoryRepository
    ): String {
        val lower = userGoal.lowercase()
        val matched = builtInPlaybooks.filter { pb ->
            pb.triggers.any { t -> lower.contains(t) }
        }.take(2)

        val savedSkills = runCatching {
            memoryRepository.skills.first()
                .filter { it.enabled }
                .filter { sk ->
                    val key = sk.intentKey.lowercase()
                    key.length >= 4 && (lower.contains(key) || key.split(" ").count { it.length >= 4 && it in lower } >= 2)
                }
                .take(2)
        }.getOrDefault(emptyList())

        return buildString {
            if (matched.isNotEmpty()) {
                appendLine("DEVICE_PLAYBOOKS (follow these proven procedures):")
                matched.forEach { appendLine(it.guide); appendLine() }
            }
            if (savedSkills.isNotEmpty()) {
                appendLine("LEARNED_USER_SKILLS (previously worked on this device):")
                savedSkills.forEach { sk ->
                    appendLine("- Goal: \"${sk.intentKey}\" (${sk.successCount} ok): ${sk.stepsJson.take(360)}")
                }
                appendLine()
            }
        }.trim()
    }
}
