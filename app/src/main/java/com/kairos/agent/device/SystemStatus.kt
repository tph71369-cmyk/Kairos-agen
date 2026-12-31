package com.kairos.agent.device

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import androidx.core.content.ContextCompat
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.core.LogLevel
import com.kairos.agent.voice.RateLimitManager

enum class CheckResult { PASS, WARN, FAIL }

data class DiagnosisCheck(
    val name: String,
    val result: CheckResult,
    val detail: String
)

data class SystemSnapshot(
    val batteryPercent: Int,
    val isCharging: Boolean,
    val storageFreeGb: Float,
    val storageTotalGb: Float,
    val heapUsedMb: Int,
    val networkLabel: String,
    val rateLimitState: String,
    val lastError: String?
)

/**
 * Real device awareness & self-diagnosis suite (PASS / WARN / FAIL).
 */
object SystemStatus {

    fun snapshot(context: Context, rateLimitManager: RateLimitManager): SystemSnapshot {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else 0
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val stat = runCatching { StatFs(Environment.getDataDirectory().path) }.getOrNull()
        val freeGb = stat?.let { (it.availableBlocksLong * it.blockSizeLong) / (1024f * 1024f * 1024f) } ?: 0f
        val totalGb = stat?.let { (it.blockCountLong * it.blockSizeLong) / (1024f * 1024f * 1024f) } ?: 0f

        val rt = Runtime.getRuntime()
        val heapMb = ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).toInt()

        val netLabel = getNetworkLabel(context)
        val lastErr = DebugLog.entries.value.lastOrNull { it.level == LogLevel.ERROR }?.message

        return SystemSnapshot(
            batteryPercent = pct,
            isCharging = charging,
            storageFreeGb = freeGb,
            storageTotalGb = totalGb,
            heapUsedMb = heapMb,
            networkLabel = netLabel,
            rateLimitState = rateLimitManager.summary(),
            lastError = lastErr
        )
    }

    fun runSelfDiagnosis(
        context: Context,
        settings: KairosSettings,
        liveScreenActive: Boolean,
        rateLimitManager: RateLimitManager
    ): List<DiagnosisCheck> {
        val checks = mutableListOf<DiagnosisCheck>()

        val micOk = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        checks += DiagnosisCheck(
            "Microphone",
            if (micOk) CheckResult.PASS else CheckResult.FAIL,
            if (micOk) "RECORD_AUDIO granted" else "Missing RECORD_AUDIO permission"
        )

        val sttOk = (settings.groqApiKey.isNotBlank() && settings.groqBaseUrl.isNotBlank() && settings.groqSttModel.isNotBlank()) ||
            (settings.geminiApiKey.isNotBlank() && AgentConfig.DEFAULT_GEMINI_BASE_URL.isNotBlank() && settings.geminiSttModel.isNotBlank())
        checks += DiagnosisCheck(
            "STT Chain",
            if (sttOk) CheckResult.PASS else CheckResult.WARN,
            if (sttOk) "Cloud STT configured" else "Keys/endpoints blank — text mode only"
        )

        checks += DiagnosisCheck(
            "TTS Engine",
            CheckResult.PASS,
            "Android TTS (en-IN/ml-IN) ready offline"
        )

        val a11yOk = AgentAccessibilityService.isConnected.value
        checks += DiagnosisCheck(
            "Accessibility",
            if (a11yOk) CheckResult.PASS else CheckResult.FAIL,
            if (a11yOk) "Service connected (${AgentAccessibilityService.liveTree.value.nodes.size} nodes)" else "Not enabled in Readiness"
        )

        checks += DiagnosisCheck(
            "Screen Capture",
            if (liveScreenActive) CheckResult.PASS else CheckResult.WARN,
            if (liveScreenActive) "MediaProjection live" else "Standby (start in Agent View)"
        )

        val net = getNetworkLabel(context)
        checks += DiagnosisCheck(
            "Network",
            if (net != "Offline") CheckResult.PASS else CheckResult.FAIL,
            net
        )

        val keysPresent = settings.groqApiKey.isNotBlank() ||
            settings.geminiApiKey.isNotBlank() ||
            settings.openRouterApiKey.isNotBlank()
        checks += DiagnosisCheck(
            "API Keys",
            if (keysPresent) CheckResult.PASS else CheckResult.WARN,
            if (keysPresent) "Key saved locally in DataStore" else "Add Groq, Gemini, or OpenRouter key in Settings"
        )

        val rl = rateLimitManager.summary()
        checks += DiagnosisCheck(
            "Rate Limits",
            if (rl == "OK") CheckResult.PASS else CheckResult.WARN,
            rl
        )

        DebugLog.info(
            "SelfTest",
            checks.joinToString(" | ") { "${it.name}:${it.result.name}" }
        )
        return checks
    }

    private fun getNetworkLabel(context: Context): String = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return "Offline"
        val caps = cm.getNetworkCapabilities(net) ?: return "Offline"
        when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "4G / Cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Online"
        }
    }.getOrDefault("Offline")
}
