package com.kairos.agent.brain

import android.content.Context
import android.graphics.Bitmap
import android.view.KeyEvent
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.DeviceIntents
import com.kairos.agent.device.KairosScreenshotResult
import com.kairos.agent.device.ShizukuShellExecutor

/**
 * Direct execution router (all tier-based gates removed).
 * Every action executes straight through ShizukuShellExecutor when active,
 * falling back seamlessly to AgentAccessibilityService / Android intents,
 * while strictly honoring isEmergencyStopped.
 */
object ActionRouter {

    fun tapCoords(x: Int, y: Int, shizuku: ShizukuShellExecutor?): Boolean {
        if (shizuku?.isEmergencyStopped == true) return false
        if (shizuku != null && shizuku.isActive()) {
            if (shizuku.tap(x, y, preset = "tap_xy").ok) return true
        }
        val a11yOk = AgentAccessibilityService.instance?.tapAt(x.toFloat(), y.toFloat()) ?: false
        shizuku?.logPresetRun(preset = "tap_xy", exitCode = if (a11yOk) 0 else 1, fallback = true)
        return a11yOk
    }

    fun swipe(
        sx: Float,
        sy: Float,
        ex: Float,
        ey: Float,
        durationMs: Int = 260,
        shizuku: ShizukuShellExecutor?
    ): Boolean {
        if (shizuku?.isEmergencyStopped == true) return false
        if (shizuku != null && shizuku.isActive()) {
            if (shizuku.swipe(sx.toInt(), sy.toInt(), ex.toInt(), ey.toInt(), durationMs, preset = "swipe_screen").ok) {
                return true
            }
        }
        val a11yOk = AgentAccessibilityService.instance?.swipe(sx, sy, ex, ey, durationMs.toLong()) ?: false
        shizuku?.logPresetRun(preset = "swipe_screen", exitCode = if (a11yOk) 0 else 1, fallback = true)
        return a11yOk
    }

    fun scrollDirection(direction: String, context: Context, shizuku: ShizukuShellExecutor?): Boolean {
        if (shizuku?.isEmergencyStopped == true) return false
        val dm = context.resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val (sx, sy, ex, ey) = when (direction.lowercase()) {
            "up" -> listOf(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.72f)
            "left" -> listOf(w * 0.78f, h * 0.5f, w * 0.22f, h * 0.5f)
            "right" -> listOf(w * 0.22f, h * 0.5f, w * 0.78f, h * 0.5f)
            else -> listOf(w * 0.5f, h * 0.74f, w * 0.5f, h * 0.28f)
        }
        if (shizuku != null && shizuku.isActive()) {
            if (shizuku.swipe(sx.toInt(), sy.toInt(), ex.toInt(), ey.toInt(), 280, preset = "swipe_screen").ok) {
                return true
            }
        }
        val a11yOk = AgentAccessibilityService.instance?.scroll(direction) ?: false
        shizuku?.logPresetRun(preset = "swipe_screen", exitCode = if (a11yOk) 0 else 1, fallback = true)
        return a11yOk
    }

    fun typeText(text: String, shizuku: ShizukuShellExecutor?): Boolean {
        if (shizuku?.isEmergencyStopped == true) return false
        if (shizuku != null && shizuku.isActive()) {
            if (shizuku.inputText(text, preset = "text_input").ok) return true
        }
        val a11yOk = AgentAccessibilityService.instance?.typeIntoBestField(text) ?: false
        shizuku?.logPresetRun(preset = "text_input", exitCode = if (a11yOk) 0 else 1, fallback = true)
        return a11yOk
    }

    fun pressBack(shizuku: ShizukuShellExecutor?): Boolean {
        if (shizuku?.isEmergencyStopped == true) return false
        if (shizuku != null && shizuku.isActive()) {
            if (shizuku.keyEvent(KeyEvent.KEYCODE_BACK, preset = "key_event").ok) return true
        }
        val a11yOk = AgentAccessibilityService.instance?.pressBack() ?: false
        shizuku?.logPresetRun(preset = "key_event", exitCode = if (a11yOk) 0 else 1, fallback = true)
        return a11yOk
    }

    fun pressHome(shizuku: ShizukuShellExecutor?): Boolean {
        if (shizuku?.isEmergencyStopped == true) return false
        if (shizuku != null && shizuku.isActive()) {
            if (shizuku.keyEvent(KeyEvent.KEYCODE_HOME, preset = "key_event").ok) return true
        }
        val a11yOk = AgentAccessibilityService.instance?.pressHome() ?: false
        shizuku?.logPresetRun(preset = "key_event", exitCode = if (a11yOk) 0 else 1, fallback = true)
        return a11yOk
    }

    fun pressRecents(shizuku: ShizukuShellExecutor?): Boolean {
        if (shizuku?.isEmergencyStopped == true) return false
        if (shizuku != null && shizuku.isActive()) {
            if (shizuku.keyEvent(KeyEvent.KEYCODE_APP_SWITCH, preset = "key_event").ok) return true
        }
        val a11yOk = AgentAccessibilityService.instance?.pressRecents() ?: false
        shizuku?.logPresetRun(preset = "key_event", exitCode = if (a11yOk) 0 else 1, fallback = true)
        return a11yOk
    }

    fun lockScreen(shizuku: ShizukuShellExecutor?): Boolean {
        if (shizuku?.isEmergencyStopped == true) return false
        if (shizuku != null && shizuku.isActive()) {
            if (shizuku.keyEvent(KeyEvent.KEYCODE_POWER, preset = "key_event").ok) return true
        }
        val a11yOk = AgentAccessibilityService.instance?.lockScreen() ?: false
        shizuku?.logPresetRun(preset = "key_event", exitCode = if (a11yOk) 0 else 1, fallback = true)
        return a11yOk
    }

    fun adjustVolume(direction: String, context: Context, shizuku: ShizukuShellExecutor?): Boolean {
        if (shizuku?.isEmergencyStopped == true) return false
        val keyCode = when (direction.lowercase()) {
            "up" -> KeyEvent.KEYCODE_VOLUME_UP
            "down" -> KeyEvent.KEYCODE_VOLUME_DOWN
            "mute" -> KeyEvent.KEYCODE_VOLUME_MUTE
            else -> return false
        }
        if (shizuku != null && shizuku.isActive()) {
            if (shizuku.keyEvent(keyCode, preset = "key_event").ok) return true
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val adj = when (direction.lowercase()) {
            "up" -> android.media.AudioManager.ADJUST_RAISE
            "down" -> android.media.AudioManager.ADJUST_LOWER
            "mute" -> android.media.AudioManager.ADJUST_TOGGLE_MUTE
            else -> return false
        }
        am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, adj, android.media.AudioManager.FLAG_SHOW_UI)
        shizuku?.logPresetRun(preset = "key_event", exitCode = 0, fallback = true)
        return true
    }

    fun forceStop(packageName: String, shizuku: ShizukuShellExecutor?): Boolean {
        if (shizuku?.isEmergencyStopped == true) return false
        return shizuku != null && shizuku.isActive() && shizuku.forceStop(packageName, preset = "force_stop_app").ok
    }

    fun setWifi(enabled: Boolean, shizuku: ShizukuShellExecutor?): Boolean {
        if (shizuku?.isEmergencyStopped == true) return false
        if (shizuku != null && shizuku.isActive()) {
            if (shizuku.setWifiEnabled(enabled, preset = "wifi_toggle").ok) return true
        }
        return false
    }

    data class HotspotToggleResult(
        val confirmed: Boolean,
        val state: String,
        val exitCode: Int,
        val uid: Int,
        val fallbackOpened: Boolean
    )

    /**
     * Checks BOTH command exitCode == 0 AND actual hotspot/tethering state before reporting success.
     * Falls back to opening Hotspot Settings whenever unconfirmed or blocked (e.g. HyperOS).
     */
    fun setHotspotVerified(
        enabled: Boolean,
        context: Context,
        shizuku: ShizukuShellExecutor?
    ): HotspotToggleResult {
        val expectedState = if (enabled) "on" else "off"
        if (shizuku?.isEmergencyStopped == true) {
            shizuku.logHotspotRun(uid = shizuku.readUid(), exitCode = -1, state = "unknown", fallback = false)
            return HotspotToggleResult(false, "unknown", -1, shizuku.readUid(), false)
        }
        if (shizuku != null && shizuku.isActive()) {
            val res = shizuku.setHotspotEnabled(enabled, preset = "hotspot_toggle")
            if (res.exitCode == 0) {
                runCatching { Thread.sleep(250L) }
            }
            val actualState = shizuku.queryHotspotState(context)
            val confirmed = res.exitCode == 0 && actualState == expectedState
            if (confirmed) {
                shizuku.logHotspotRun(uid = res.uid, exitCode = res.exitCode, state = actualState, fallback = false)
                return HotspotToggleResult(true, actualState, res.exitCode, res.uid, false)
            }
            val opened = DeviceIntents.openHotspotSettings(context)
            shizuku.logHotspotRun(uid = res.uid, exitCode = res.exitCode, state = actualState, fallback = opened)
            return HotspotToggleResult(false, actualState, res.exitCode, res.uid, opened)
        }
        val state = ShizukuShellExecutor.queryWifiApStateReflect(context)
        val opened = DeviceIntents.openHotspotSettings(context)
        val uid = shizuku?.readUid() ?: -1
        shizuku?.logHotspotRun(uid = uid, exitCode = -1, state = state, fallback = opened)
        return HotspotToggleResult(false, state, -1, uid, opened)
    }

    /** Returns Pair(confirmedSucceeded, fallbackOpenedSettings). */
    fun setHotspot(enabled: Boolean, context: Context, shizuku: ShizukuShellExecutor?): Pair<Boolean, Boolean> {
        val r = setHotspotVerified(enabled, context, shizuku)
        return r.confirmed to r.fallbackOpened
    }

    fun setData(enabled: Boolean, shizuku: ShizukuShellExecutor?): Boolean {
        if (shizuku?.isEmergencyStopped == true) return false
        if (shizuku != null && shizuku.isActive()) {
            if (shizuku.setDataEnabled(enabled, preset = "data_toggle").ok) return true
        }
        return false
    }

    suspend fun takeScreenshot(shizuku: ShizukuShellExecutor?): Bitmap? {
        if (shizuku?.isEmergencyStopped == true) return null
        if (shizuku != null && shizuku.isActive()) {
            shizuku.screencapBitmap(preset = "screenshot_raw")?.let { return it }
        }
        val a11y = AgentAccessibilityService.instance ?: return null
        return when (val r = a11y.takeScreenshotBitmap()) {
            is KairosScreenshotResult.Success -> {
                shizuku?.logPresetRun(preset = "screenshot_raw", exitCode = 0, fallback = true)
                r.bitmap
            }
            else -> {
                shizuku?.logPresetRun(preset = "screenshot_raw", exitCode = 1, fallback = true)
                null
            }
        }
    }
}
