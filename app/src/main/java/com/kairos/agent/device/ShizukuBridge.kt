package com.kairos.agent.device

import android.content.Context
import android.content.pm.PackageManager
import com.kairos.agent.core.DebugLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Optional Shizuku power-mode bridge (default OFF in Settings).
 * Uses safe reflection & package check so the app builds with zero Shizuku AAR required.
 */
class ShizukuBridge(private val context: Context) {

    private val _status = MutableStateFlow("Disabled (default OFF)")
    val status: StateFlow<String> = _status.asStateFlow()

    fun probe(): String {
        val exec = ShizukuShellExecutor.instance
        if (exec != null) {
            exec.refreshState(requestIfMissing = true)
            val label = exec.statusLabel.value
            _status.value = label
            DebugLog.info("Shizuku", label)
            return label
        }
        val installed = runCatching {
            context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
        }.isSuccess
        val msg = if (installed) ShizukuShellExecutor.LABEL_FALLBACK else "${ShizukuShellExecutor.LABEL_FALLBACK} (not installed)"
        _status.value = msg
        DebugLog.info("Shizuku", msg)
        return msg
    }
}
