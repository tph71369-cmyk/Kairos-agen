package com.kairos.agent.device

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.kairos.agent.core.DebugLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.lang.reflect.Method

data class ShellResult(
    val ok: Boolean,
    val exitCode: Int,
    val stdout: String = "",
    val stderr: String = "",
    val uid: Int = -1
)

/**
 * Manual-start Shizuku executor with hard-coded emergency kill switch and structured logging.
 * - Never auto-launches from BOOT_COMPLETED; automatically binds via Shizuku binder listeners
 *   whenever the user starts Shizuku manually.
 * - Logs every run as: [KAIROS_SHIZUKU] preset=<name> uid=<uid> exit=<code> fallback=<bool>
 * - Aborts immediately when [isEmergencyStopped] is set.
 */
class ShizukuShellExecutor(private val context: Context) {

    @Volatile
    var isEmergencyStopped: Boolean = false

    @Volatile
    private var activeProcess: Process? = null

    @Volatile
    private var registered = false

    private val _isBound = MutableStateFlow(false)
    val isBound: StateFlow<Boolean> = _isBound.asStateFlow()

    private val _statusLabel = MutableStateFlow(LABEL_FALLBACK)
    val statusLabel: StateFlow<String> = _statusLabel.asStateFlow()

    private val newProcessMethod: Method? by lazy {
        runCatching {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
        }.onFailure {
            DebugLog.warn("ShizukuExec", "newProcess reflection unavailable: ${it.message}")
        }.getOrNull()
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        DebugLog.info("ShizukuExec", "Shizuku binder received — auto-binding ShizukuExec")
        refreshState(requestIfMissing = true)
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        DebugLog.warn("ShizukuExec", "Shizuku binder died — falling back to Accessibility")
        _isBound.value = false
        _statusLabel.value = LABEL_FALLBACK
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQ_CODE_SHIZUKU) {
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            DebugLog.info("ShizukuExec", "Shizuku permission result granted=$granted")
            refreshState(requestIfMissing = false)
        }
    }

    fun registerListeners() {
        if (registered) return
        registered = true
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }.onFailure {
            DebugLog.warn("ShizukuExec", "Listener registration failed: ${it.message}")
        }
        refreshState(requestIfMissing = false)
    }

    fun unregisterListeners() {
        if (!registered) return
        registered = false
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        }
    }

    fun pingAlive(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun hasPermission(): Boolean = runCatching {
        !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun readUid(): Int = runCatching {
        if (pingAlive()) Shizuku.getUid() else -1
    }.getOrDefault(-1)

    fun logPresetRun(
        preset: String,
        exitCode: Int,
        fallback: Boolean,
        uid: Int = readUid(),
        state: String? = null
    ) {
        val statePart = if (state != null) " state=$state" else ""
        DebugLog.info(
            "ShizukuExec",
            "[KAIROS_SHIZUKU] preset=$preset uid=$uid exit=$exitCode$statePart fallback=$fallback"
        )
    }

    fun logHotspotRun(uid: Int, exitCode: Int, state: String, fallback: Boolean) {
        logPresetRun(preset = "hotspot_toggle", exitCode = exitCode, fallback = fallback, uid = uid, state = state)
    }

    fun refreshState(requestIfMissing: Boolean = false): Boolean {
        val alive = pingAlive()
        if (!alive) {
            _isBound.value = false
            _statusLabel.value = LABEL_FALLBACK
            return false
        }
        val granted = hasPermission()
        if (granted) {
            _isBound.value = true
            _statusLabel.value = LABEL_ACTIVE
            return true
        }

        _isBound.value = false
        _statusLabel.value = LABEL_FALLBACK
        if (requestIfMissing) {
            runCatching {
                if (!Shizuku.isPreV11() && !Shizuku.shouldShowRequestPermissionRationale()) {
                    Shizuku.requestPermission(REQ_CODE_SHIZUKU)
                }
            }
        }
        return false
    }

    fun isActive(): Boolean = _isBound.value && !isEmergencyStopped && pingAlive()

    @Volatile
    private var lastKillSwitchAtMs: Long = 0L

    fun triggerEmergencyStop(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastKillSwitchAtMs < 800L) {
            DebugLog.info("Shizuku", "kill_switch deduped (already executed ${now - lastKillSwitchAtMs}ms ago)")
            return false
        }
        lastKillSwitchAtMs = now
        isEmergencyStopped = true
        val hadActiveProcess = activeProcess != null
        val destroyed = if (hadActiveProcess) {
            runCatching { activeProcess?.destroyForcibly(); true }.getOrDefault(false)
        } else {
            false
        }
        activeProcess = null
        // Exit 130 only when an active Shizuku child process was actually interrupted; 0 otherwise.
        val exitCode = if (destroyed) 130 else 0
        DebugLog.warn(
            "Shizuku",
            "kill_switch action=destroy_active_process hadProc=$hadActiveProcess destroyed=$destroyed exit=$exitCode (Kairos/Shizuku/A11y untouched)"
        )
        logPresetRun(preset = "kill_switch", exitCode = exitCode, fallback = false)
        return true
    }

    fun clearEmergencyStop() {
        isEmergencyStopped = false
    }

    fun execShell(command: String, preset: String = "shell"): ShellResult {
        val uid = readUid()
        if (isEmergencyStopped) {
            logPresetRun(preset, -1, fallback = false, uid = uid)
            return ShellResult(false, -1, stderr = "Aborted: emergency stop active", uid = uid)
        }
        if (!isActive()) {
            logPresetRun(preset, -1, fallback = true, uid = uid)
            return ShellResult(false, -1, stderr = LABEL_FALLBACK, uid = uid)
        }
        val method = newProcessMethod
            ?: run {
                logPresetRun(preset, -1, fallback = true, uid = uid)
                return ShellResult(false, -1, stderr = "Shizuku.newProcess unavailable", uid = uid)
            }

        var proc: Process? = null
        return try {
            proc = method.invoke(null, arrayOf("sh", "-c", command), null, null) as? Process
                ?: run {
                    logPresetRun(preset, -1, fallback = true, uid = uid)
                    return ShellResult(false, -1, stderr = "Failed to spawn Shizuku process", uid = uid)
                }
            activeProcess = proc
            if (isEmergencyStopped) {
                proc.destroyForcibly()
                logPresetRun(preset, 130, fallback = false, uid = uid)
                return ShellResult(false, 130, stderr = "Aborted: emergency stop active", uid = uid)
            }
            val stdout = proc.inputStream.bufferedReader().use { it.readText().trim() }
            val stderr = proc.errorStream.bufferedReader().use { it.readText().trim() }
            val code = proc.waitFor()
            val ok = code == 0 && !isEmergencyStopped
            logPresetRun(preset, code, fallback = !ok, uid = uid)
            ShellResult(ok = ok, exitCode = code, stdout = stdout, stderr = stderr, uid = uid)
        } catch (t: Throwable) {
            DebugLog.warn("ShizukuExec", "execShell failed ($command): ${t.message}")
            logPresetRun(preset, -1, fallback = true, uid = uid)
            ShellResult(false, -1, stderr = t.message ?: "Shell execution error", uid = uid)
        } finally {
            if (activeProcess === proc) activeProcess = null
            runCatching { proc?.destroy() }
        }
    }

    fun tap(x: Int, y: Int, preset: String = "tap_xy"): ShellResult =
        execShell("input tap $x $y", preset = preset)

    fun swipe(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int = 260,
        preset: String = "swipe_screen"
    ): ShellResult = execShell("input swipe $x1 $y1 $x2 $y2 ${durationMs.coerceIn(50, 2500)}", preset = preset)

    fun inputText(text: String, preset: String = "text_input"): ShellResult {
        val escaped = text
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("$", "\\$")
            .replace("`", "\\`")
            .replace(" ", "%s")
        return execShell("input text \"$escaped\"", preset = preset)
    }

    fun keyEvent(keyCode: Int, preset: String = "key_event"): ShellResult =
        execShell("input keyevent $keyCode", preset = preset)

    fun amStart(amArgs: String, preset: String = "open_activity"): ShellResult =
        execShell("am start $amArgs", preset = preset)

    fun launchPackage(packageName: String, preset: String = "open_activity"): ShellResult =
        execShell("monkey -p $packageName -c android.intent.category.LAUNCHER 1", preset = preset)

    fun forceStop(packageName: String, preset: String = "force_stop_app"): ShellResult {
        val safePkg = packageName.trim().filter { it.isLetterOrDigit() || it == '.' || it == '_' }
        if (safePkg.isEmpty()) return ShellResult(false, -1, stderr = "Invalid package")
        return execShell("am force-stop $safePkg", preset = preset)
    }

    fun settingsPut(namespace: String, key: String, value: String, preset: String = "settings_put"): ShellResult {
        val ns = namespace.lowercase().takeIf { it in setOf("system", "secure", "global") }
            ?: return ShellResult(false, -1, stderr = "Invalid namespace")
        val k = key.filter { it.isLetterOrDigit() || it == '_' || it == '.' }
        val v = value.replace("\"", "\\\"")
        return execShell("settings put $ns $k \"$v\"", preset = preset)
    }

    fun setWifiEnabled(enabled: Boolean, preset: String = "wifi_toggle"): ShellResult =
        execShell("svc wifi ${if (enabled) "enable" else "disable"}", preset = preset)

    fun setDataEnabled(enabled: Boolean, preset: String = "data_toggle"): ShellResult =
        execShell("svc data ${if (enabled) "enable" else "disable"}", preset = preset)

    fun setHotspotEnabled(enabled: Boolean, preset: String = "hotspot_toggle"): ShellResult {
        // Attempt Android shell tethering / softap commands; caller verifies actual state and logs canonical result.
        val cmd = if (enabled) {
            "cmd wifi start-softap \"Kairos\" wpa2 \"\" || cmd tethering start 0"
        } else {
            "cmd wifi stop-softap || cmd tethering stop 0"
        }
        return execShellInternal(cmd, preset = preset, emitLog = false)
    }

    /**
     * Queries actual hotspot/tethering state via WifiManager reflection and (when Shizuku is active)
     * shell dumpsys/cmd checks. Returns "on", "off", or "unknown".
     */
    fun queryHotspotState(context: Context = this.context): String {
        val reflectState = queryWifiApStateReflect(context)
        if (reflectState != "unknown") return reflectState
        if (!isActive()) return "unknown"

        val tetheringDump = execShellInternal("dumpsys tethering", preset = "hotspot_check", emitLog = false)
        if (tetheringDump.ok && tetheringDump.stdout.isNotBlank()) {
            parseHotspotStateFromOutput(tetheringDump.stdout)?.let { return it }
        }
        val wifiStatus = execShellInternal("cmd wifi status", preset = "hotspot_check", emitLog = false)
        if (wifiStatus.ok && wifiStatus.stdout.isNotBlank()) {
            parseHotspotStateFromOutput(wifiStatus.stdout)?.let { return it }
        }
        return "unknown"
    }

    private fun execShellInternal(command: String, preset: String, emitLog: Boolean): ShellResult {
        val uid = readUid()
        if (isEmergencyStopped) {
            if (emitLog) logPresetRun(preset, -1, fallback = false, uid = uid)
            return ShellResult(false, -1, stderr = "Aborted: emergency stop active", uid = uid)
        }
        if (!isActive()) {
            if (emitLog) logPresetRun(preset, -1, fallback = true, uid = uid)
            return ShellResult(false, -1, stderr = LABEL_FALLBACK, uid = uid)
        }
        val method = newProcessMethod
            ?: run {
                if (emitLog) logPresetRun(preset, -1, fallback = true, uid = uid)
                return ShellResult(false, -1, stderr = "Shizuku.newProcess unavailable", uid = uid)
            }

        var proc: Process? = null
        return try {
            proc = method.invoke(null, arrayOf("sh", "-c", command), null, null) as? Process
                ?: run {
                    if (emitLog) logPresetRun(preset, -1, fallback = true, uid = uid)
                    return ShellResult(false, -1, stderr = "Failed to spawn Shizuku process", uid = uid)
                }
            activeProcess = proc
            if (isEmergencyStopped) {
                proc.destroyForcibly()
                if (emitLog) logPresetRun(preset, 130, fallback = false, uid = uid)
                return ShellResult(false, 130, stderr = "Aborted: emergency stop active", uid = uid)
            }
            val stdout = proc.inputStream.bufferedReader().use { it.readText().trim() }
            val stderr = proc.errorStream.bufferedReader().use { it.readText().trim() }
            val code = proc.waitFor()
            val ok = code == 0 && !isEmergencyStopped
            if (emitLog) logPresetRun(preset, code, fallback = !ok, uid = uid)
            ShellResult(ok = ok, exitCode = code, stdout = stdout, stderr = stderr, uid = uid)
        } catch (t: Throwable) {
            DebugLog.warn("ShizukuExec", "execShell failed ($command): ${t.message}")
            if (emitLog) logPresetRun(preset, -1, fallback = true, uid = uid)
            ShellResult(false, -1, stderr = t.message ?: "Shell execution error", uid = uid)
        } finally {
            if (activeProcess === proc) activeProcess = null
            runCatching { proc?.destroy() }
        }
    }

    suspend fun screencapBitmap(preset: String = "screenshot_raw"): Bitmap? = withContext(Dispatchers.IO) {
        val uid = readUid()
        if (isEmergencyStopped || !isActive()) {
            logPresetRun(preset, -1, fallback = true, uid = uid)
            return@withContext null
        }
        val method = newProcessMethod ?: run {
            logPresetRun(preset, -1, fallback = true, uid = uid)
            return@withContext null
        }
        var proc: Process? = null
        try {
            proc = method.invoke(null, arrayOf("screencap", "-p"), null, null) as? Process ?: run {
                logPresetRun(preset, -1, fallback = true, uid = uid)
                return@withContext null
            }
            activeProcess = proc
            val baos = ByteArrayOutputStream()
            proc.inputStream.use { input ->
                val buf = ByteArray(8192)
                while (!isEmergencyStopped) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    baos.write(buf, 0, n)
                }
            }
            val code = proc.waitFor()
            if (isEmergencyStopped || code != 0) {
                logPresetRun(preset, code, fallback = true, uid = uid)
                return@withContext null
            }
            val bytes = baos.toByteArray()
            val bmp = if (bytes.isEmpty()) null else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            logPresetRun(preset, if (bmp != null) 0 else -1, fallback = bmp == null, uid = uid)
            bmp
        } catch (t: Throwable) {
            DebugLog.warn("ShizukuExec", "screencap -p failed: ${t.message}")
            logPresetRun(preset, -1, fallback = true, uid = uid)
            null
        } finally {
            if (activeProcess === proc) activeProcess = null
            runCatching { proc?.destroy() }
        }
    }

    companion object {
        const val REQ_CODE_SHIZUKU = 4109
        const val LABEL_ACTIVE = "SHIZUKU: ACTIVE"
        const val LABEL_FALLBACK = "FALLBACK: ACCESSIBILITY"

        private const val WIFI_AP_STATE_DISABLED = 11
        private const val WIFI_AP_STATE_ENABLED = 13

        @Volatile
        var instance: ShizukuShellExecutor? = null

        fun queryWifiApStateReflect(context: Context): String = runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
                ?: return@runCatching "unknown"
            val m = wm.javaClass.getDeclaredMethod("getWifiApState")
            m.isAccessible = true
            when (m.invoke(wm) as? Int) {
                WIFI_AP_STATE_ENABLED -> "on"
                WIFI_AP_STATE_DISABLED -> "off"
                else -> "unknown"
            }
        }.getOrDefault("unknown")

        internal fun parseHotspotStateFromOutput(output: String): String? {
            val lower = output.lowercase()
            return when {
                lower.contains("tethered interfaces: []") || lower.contains("softap is disabled") ||
                    lower.contains("wifi ap state: disabled") || lower.contains("state=disabled") ||
                    lower.contains("curstate=disabledstate") || lower.contains("tethered: []") -> "off"
                Regex("""tethered\s+interfaces:\s*\[[^\]]+\]""").containsMatchIn(lower) ||
                    Regex("""wifi\s+ap\s+state:\s*enabled""").containsMatchIn(lower) ||
                    lower.contains("softap is enabled") || lower.contains("tethering active") ||
                    lower.contains("curstate=startedstate") || lower.contains("ap0") -> "on"
                else -> null
            }
        }
    }
}
