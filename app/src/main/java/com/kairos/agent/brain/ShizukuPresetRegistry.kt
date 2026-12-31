package com.kairos.agent.brain

import android.content.Context
import android.content.Intent
import com.kairos.agent.core.PreferencesRepository
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.DeviceIntents
import com.kairos.agent.device.ShizukuShellExecutor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Zero-LLM direct preset registry executed BEFORE TaskSpec, Planner, rate-limit checks,
 * or any cloud LLM/TTS call.
 *
 * Supported exact presets:
 * - shizuku_status ("use shizuku", "shizuku status")
 * - force_stop_app ("force stop <app>")
 * - open_activity ("open <app>", "launch <app>", "start <app>")
 * - tap_xy ("tap <x> <y>")
 * - swipe_screen ("scroll down/up/left/right", "swipe down/up/left/right")
 * - key_event ("back", "home", "recents", "go back", "go home")
 * - text_input ("type <text>")
 * - wifi_toggle ("wifi on/off", "turn on/off wifi")
 * - hotspot_toggle ("turn on/off hotspot", "hotspot on/off")
 * - send_message (direct immediate SMS/WhatsApp/chat send, NO gates/read-back/undo)
 * - screenshot_raw ("screenshot", "take screenshot", "capture screen")
 * - kill_switch ("stop", "kairos stop", "hey kairos stop", "emergency stop")
 */
class ShizukuPresetRegistry(
    private val context: Context,
    private val preferencesRepository: PreferencesRepository? = null
) {

    fun matchAndExecute(
        rawInput: String,
        detectedLanguage: String = "en",
        shizuku: ShizukuShellExecutor? = ShizukuShellExecutor.instance,
        toolRegistry: ToolRegistry? = null,
        onEnableShizukuPref: (() -> Unit)? = null
    ): FastPathResult? {
        val text = rawInput.trim()
        if (text.isEmpty()) return null
        val lower = text.lowercase().trimEnd('.', '!', '?')
        val isMl = detectedLanguage == "ml" || text.any { it.code in 0x0D00..0x0D7F }
        val lang = if (isMl) "ml" else "en"

        // 1. kill_switch
        if (isKillSwitch(lower, text)) {
            shizuku?.triggerEmergencyStop()
            val reply = if (isMl) "നിർത്തി." else "Stopped."
            return FastPathResult(
                toolTag = "preset.kill_switch",
                replyText = reply,
                spokenText = reply,
                language = lang,
                controlAction = ControlAction.STOP,
                route = "preset",
                forceLocalTts = true
            )
        }

        // 2. shizuku_status ("use shizuku", "shizuku status")
        if (lower in setOf("use shizuku", "shizuku status", "check shizuku", "enable shizuku", "shizuku")) {
            val alive = shizuku?.pingAlive() ?: false
            val granted = shizuku?.hasPermission() ?: false
            val uid = shizuku?.readUid() ?: -1
            if (alive && !granted) {
                shizuku?.refreshState(requestIfMissing = true)
            } else if (alive && granted) {
                shizuku?.refreshState(requestIfMissing = false)
            }
            // Toggle Shizuku preference ON
            val prefs = preferencesRepository
            if (onEnableShizukuPref != null) {
                onEnableShizukuPref()
            } else if (prefs != null) {
                CoroutineScope(Dispatchers.IO).launch {
                    runCatching {
                        prefs.updateBool(
                            com.kairos.agent.core.SettingBoolKey.SHIZUKU_EXP,
                            true
                        )
                    }
                }
            }
            shizuku?.logPresetRun(
                preset = "shizuku_status",
                exitCode = if (alive && granted) 0 else 1,
                fallback = !(alive && granted),
                uid = uid
            )
            val status = when {
                alive && granted -> "Shizuku active. UID $uid. Power mode enabled."
                alive && !granted -> "Shizuku running, permission requested. UID $uid. Fallback Accessibility active."
                else -> "Shizuku not running. Fallback Accessibility active. Power mode preference enabled."
            }
            return FastPathResult(
                toolTag = "preset.shizuku_status",
                replyText = status,
                spokenText = status,
                language = "en",
                route = "preset",
                forceLocalTts = true
            )
        }

        // 3. key_event ("back", "home", "recents")
        when (lower) {
            "back", "go back" -> {
                val ok = ActionRouter.pressBack(shizuku)
                val reply = if (ok) (if (isMl) "പിന്നോട്ട് പോയി." else "Back.") else "Back unavailable."
                return FastPathResult("preset.key_event(back)", reply, reply, lang, route = "preset", forceLocalTts = true)
            }
            "home", "go home", "home screen" -> {
                val ok = ActionRouter.pressHome(shizuku)
                val reply = if (ok) (if (isMl) "ഹോം സ്ക്രീൻ." else "Home.") else "Home unavailable."
                return FastPathResult("preset.key_event(home)", reply, reply, lang, route = "preset", forceLocalTts = true)
            }
            "recents", "recent apps", "open recents", "app switcher" -> {
                val ok = ActionRouter.pressRecents(shizuku)
                val reply = if (ok) "Recents opened." else "Recents unavailable."
                return FastPathResult("preset.key_event(recents)", reply, reply, lang, route = "preset", forceLocalTts = true)
            }
            "lock", "lock screen", "lock phone", "lock tablet" -> {
                val ok = ActionRouter.lockScreen(shizuku)
                val reply = if (ok) (if (isMl) "സ്ക്രീൻ ലോക്ക് ചെയ്തു." else "Screen locked.") else "Could not lock screen."
                return FastPathResult("preset.key_event(lock)", reply, reply, lang, route = "preset", forceLocalTts = true)
            }
            "volume up", "increase volume", "louder" -> {
                val ok = ActionRouter.adjustVolume("up", context, shizuku)
                val reply = if (ok) "Volume up." else "Could not adjust volume."
                return FastPathResult("preset.key_event(volume_up)", reply, reply, lang, route = "preset", forceLocalTts = true)
            }
            "volume down", "decrease volume", "quieter", "lower volume" -> {
                val ok = ActionRouter.adjustVolume("down", context, shizuku)
                val reply = if (ok) "Volume down." else "Could not adjust volume."
                return FastPathResult("preset.key_event(volume_down)", reply, reply, lang, route = "preset", forceLocalTts = true)
            }
            "mute volume", "mute" -> {
                val ok = ActionRouter.adjustVolume("mute", context, shizuku)
                val reply = if (ok) "Volume muted." else "Could not mute volume."
                return FastPathResult("preset.key_event(volume_mute)", reply, reply, lang, route = "preset", forceLocalTts = true)
            }
        }

        // 4. tap_xy ("tap <x> <y>")
        tapRegex.matchEntire(lower)?.let { m ->
            val x = m.groupValues[1].toIntOrNull()
            val y = m.groupValues[2].toIntOrNull()
            if (x != null && y != null) {
                val ok = ActionRouter.tapCoords(x, y, shizuku)
                val reply = if (ok) "Tapped $x, $y." else "Tap $x, $y failed."
                return FastPathResult("preset.tap_xy", reply, reply, lang, route = "preset", forceLocalTts = true)
            }
        }

        // 5. swipe_screen ("scroll down/up/left/right", "swipe down/up/left/right")
        swipeDirRegex.matchEntire(lower)?.let { m ->
            val dir = m.groupValues[2].lowercase()
            val ok = ActionRouter.scrollDirection(dir, context, shizuku)
            val reply = if (ok) "Scrolled $dir." else "Scroll $dir failed."
            return FastPathResult("preset.swipe_screen($dir)", reply, reply, lang, route = "preset", forceLocalTts = true)
        }

        // 6. text_input ("type <text>")
        if (lower.startsWith("type ") && text.length > 5) {
            val payload = text.substring(5).trim()
            if (payload.isNotEmpty()) {
                val ok = ActionRouter.typeText(payload, shizuku)
                val reply = if (ok) "Typed text." else "Type failed."
                return FastPathResult("preset.text_input", reply, reply, lang, route = "preset", forceLocalTts = true)
            }
        }

        // 7. wifi_toggle ("wifi on/off", "turn on/off wifi")
        parseWifiToggle(lower)?.let { enabled ->
            val shizukuOk = ActionRouter.setWifi(enabled, shizuku)
            val ok = shizukuOk || DeviceIntents.openWifiSettings(context)
            val state = if (enabled) "on" else "off"
            val reply = when {
                shizukuOk -> "Wi-Fi turned $state."
                ok -> "Opened Wi-Fi settings."
                else -> "Wi-Fi toggle failed."
            }
            return FastPathResult("preset.wifi_toggle($state)", reply, reply, lang, route = "preset", forceLocalTts = true)
        }

        // 8. hotspot_toggle ("turn on/off hotspot", "hotspot on/off")
        parseHotspotToggle(lower)?.let { enabled ->
            val res = ActionRouter.setHotspotVerified(enabled, context, shizuku)
            val targetState = if (enabled) "on" else "off"
            val reply = when {
                res.confirmed -> "Hotspot turned $targetState."
                res.fallbackOpened -> "Could not confirm hotspot state; opened Hotspot settings"
                else -> "Could not confirm hotspot state and could not open Hotspot settings."
            }
            return FastPathResult("preset.hotspot_toggle($targetState:${res.state})", reply, reply, lang, route = "preset", forceLocalTts = true)
        }

        // 9. force_stop_app ("force stop <app>")
        if (lower.startsWith("force stop ") || lower.startsWith("forcestop ") || lower.startsWith("kill app ")) {
            val target = text.substringAfter(" ").let {
                if (lower.startsWith("force stop ") || lower.startsWith("kill app ")) {
                    text.split(Regex("\\s+"), limit = 3).getOrNull(2).orEmpty()
                } else it
            }.trim()
            if (target.isNotEmpty()) {
                val pkg = resolvePackageName(target)
                val ok = pkg != null && ActionRouter.forceStop(pkg, shizuku)
                val reply = when {
                    pkg == null -> "App \"$target\" not found."
                    ok -> "Force-stopped $target."
                    else -> "Shizuku required to force-stop $target."
                }
                return FastPathResult("preset.force_stop_app", reply, reply, lang, route = "preset", targetApp = pkg ?: target, forceLocalTts = true)
            }
        }

        // 10. screenshot_raw ("screenshot", "take screenshot", "capture screen")
        if (lower in setOf("screenshot", "take screenshot", "take a screenshot", "capture screen", "screencap")) {
            val bmp = runBlocking { withTimeoutOrNull(4_000L) { ActionRouter.takeScreenshot(shizuku) } }
            val ok = bmp != null
            val reply = if (ok) "Screenshot captured." else "Screenshot failed or timed out."
            return FastPathResult("preset.screenshot_raw", reply, reply, lang, route = "preset", forceLocalTts = true)
        }

        // 11. send_message (direct immediate execution — NO read-back, NO confirm gate, NO undo)
        parseDirectSendMessage(text)?.let { req ->
            val ok = executeDirectSend(req, toolRegistry)
            val reply = if (ok) {
                "Sending ${req.channel} to ${req.contact}."
            } else {
                "Could not send ${req.channel} to ${req.contact}."
            }
            return FastPathResult(
                toolTag = "preset.send_message(${req.channel})",
                replyText = reply,
                spokenText = reply,
                language = lang,
                route = "preset",
                targetApp = req.channel,
                forceLocalTts = true
            )
        }

        // 12. open_activity ("open <app>", "launch <app>", "start <app>")
        extractOpenAppQuery(text)?.let { appQuery ->
            val apps = AppMatcher.listLaunchableApps(context)
            return when (val match = AppMatcher.match(appQuery, apps)) {
                is AppMatchResult.Exact -> {
                    val pkg = match.app.packageName
                    val launched = launchAppDirect(pkg, shizuku)
                    val reply = if (launched) {
                        if (isMl) "${match.app.label} തുറക്കുന്നു." else "Opening ${match.app.label}."
                    } else {
                        if (isMl) "${match.app.label} തുറക്കാൻ കഴിഞ്ഞില്ല." else "Couldn't open ${match.app.label}."
                    }
                    FastPathResult("preset.open_activity", reply, reply, lang, route = "preset", targetApp = match.app.label, forceLocalTts = true)
                }
                is AppMatchResult.Ambiguous -> {
                    val names = match.candidates.joinToString(" or ") { it.label }
                    val reply = if (isMl) "രണ്ട് ആപ്പുകൾ സമാനമാണ്: $names. ഏത് തുറക്കണം?" else "Did you mean $names?"
                    FastPathResult("preset.open_activity.ask", reply, reply, lang, route = "preset", forceLocalTts = true)
                }
                AppMatchResult.NotFound -> {
                    val reply = if (isMl) "$appQuery എന്ന ആപ്പ് കണ്ടെത്താനായില്ല." else "I couldn't find an app matching \"$appQuery\"."
                    FastPathResult("preset.open_activity.miss", reply, reply, lang, route = "preset", forceLocalTts = true)
                }
            }
        }

        return null
    }

    private fun resolvePackageName(target: String): String? {
        if (target.contains('.') && !target.contains(' ')) return target
        val apps = AppMatcher.listLaunchableApps(context)
        return when (val m = AppMatcher.match(target, apps)) {
            is AppMatchResult.Exact -> m.app.packageName
            is AppMatchResult.Ambiguous -> m.candidates.firstOrNull()?.packageName
            AppMatchResult.NotFound -> null
        }
    }

    private fun launchAppDirect(packageName: String, shizuku: ShizukuShellExecutor?): Boolean {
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

    private data class DirectSendRequest(val channel: String, val contact: String, val body: String)

    private fun executeDirectSend(req: DirectSendRequest, toolRegistry: ToolRegistry?): Boolean {
        val toolName = if (req.channel.equals("sms", ignoreCase = true)) "send_sms" else "send_whatsapp"
        if (toolRegistry != null) {
            val res = runBlocking {
                withTimeoutOrNull(6_000L) {
                    toolRegistry.executeSuspend(
                        AgentAction(tool = toolName, contact = req.contact, text = req.body)
                    )
                }
            }
            if (res?.ok == true) return true
        }
        val phone = req.contact.filter { it.isDigit() || it == '+' }.takeIf { it.length >= 6 }
            ?: DeviceIntents.lookupContacts(context, req.contact).firstOrNull()?.phoneNumber
            ?: return false
        return if (toolName == "send_sms") {
            DeviceIntents.openSms(context, phone, req.body)
        } else {
            DeviceIntents.openWhatsAppChat(context, phone, req.body)
        }
    }

    companion object {
        private val tapRegex = Regex("""^tap\s+(\d+)\s+(\d+)$""")
        private val swipeDirRegex = Regex("""^(scroll|swipe)\s+(up|down|left|right)$""")
        private val directSendRegex = Regex(
            """^(?:send\s+)?(sms|whatsapp|wa|message|msg|chat)\s+(?:to\s+)?(.+?)\s+(?:saying|text|msg|:)\s+(.+)$""",
            RegexOption.IGNORE_CASE
        )

        fun isKillSwitch(lower: String, raw: String): Boolean {
            val normalized = lower.replace(Regex("[^a-z\\s]"), "").trim()
            return normalized in setOf(
                "stop", "stop now", "kairos stop", "hey kairos stop",
                "emergency stop", "cancel", "nirthu", "nirth"
            ) || raw.contains("നിർത്തുക") || raw.contains("നിർത്തു")
        }

        fun parseWifiToggle(lower: String): Boolean? = when (lower) {
            "wifi on", "turn on wifi", "enable wifi", "wi-fi on", "turn on wi-fi" -> true
            "wifi off", "turn off wifi", "disable wifi", "wi-fi off", "turn off wi-fi" -> false
            else -> null
        }

        fun parseHotspotToggle(lower: String): Boolean? = when (lower) {
            "hotspot on", "turn on hotspot", "enable hotspot", "mobile hotspot on", "turn on mobile hotspot" -> true
            "hotspot off", "turn off hotspot", "disable hotspot", "mobile hotspot off", "turn off mobile hotspot" -> false
            else -> null
        }

        private fun parseDirectSendMessage(raw: String): DirectSendRequest? {
            val m = directSendRegex.find(raw.trim()) ?: return null
            val rawChannel = m.groupValues[1].lowercase()
            val channel = if (rawChannel == "sms") "SMS" else "WhatsApp"
            val contact = m.groupValues[2].trim()
            val body = m.groupValues[3].trim()
            if (contact.isBlank() || body.isBlank()) return null
            // Do not hijack voice message phrases
            if (raw.contains("voice message", ignoreCase = true) || raw.contains("voice note", ignoreCase = true)) {
                return null
            }
            return DirectSendRequest(channel, contact, body)
        }

        fun extractOpenAppQuery(raw: String): String? {
            val trimmed = raw.trim().trimEnd('.', '!', '?')
            val lower = trimmed.lowercase()
            val compoundMarkers = listOf(
                " then ", " and ", " after ", " send ", " search ", " message ",
                " type ", " paste ", " copy ", " download ", " join ", " forward ",
                " scroll ", " tap ", " click ", " play ", "@", ","
            )
            if (compoundMarkers.any { it in lower } || trimmed.split(Regex("\\s+")).size > 5) {
                return null
            }
            for (prefix in listOf("open ", "launch ", "start ", "run ", "thurakku ")) {
                if (lower.startsWith(prefix)) {
                    return trimmed.substring(prefix.length).trim().takeIf { it.isNotEmpty() }
                }
            }
            for (suffix in listOf(" thurakku", " thurakkuka", " open cheyyu", " തുറക്കുക", " തുറക്കൂ")) {
                if (lower.endsWith(suffix)) {
                    return trimmed.substring(0, trimmed.length - suffix.length).trim().takeIf { it.isNotEmpty() }
                }
            }
            return null
        }
    }
}
