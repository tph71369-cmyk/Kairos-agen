package com.kairos.agent.skills

import android.content.Context
import android.os.Environment
import com.kairos.agent.core.DebugLog
import com.kairos.agent.device.NotificationHub
import com.kairos.agent.ui.LiveAssistantOverlayService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/**
 * Low-RAM background watcher for 1DM downloads.
 * - Uses [NotificationHub.activeDownloadStatus] when NotificationListenerService is connected.
 * - Falls back to polling `Environment.DIRECTORY_DOWNLOADS` file sizes every 12 seconds.
 * - Hard-capped at 5 minutes and auto-releases its coroutine Job on completion, failure, or stop().
 */
object DownloadProgressWatcher {
    private const val POLL_INTERVAL_MS = 12_000L
    private const val MAX_DURATION_MS = 5 * 60_000L
    private const val STABLE_TICKS_FOR_COMPLETE = 2

    private var activeJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(
        context: Context,
        queryLabel: String,
        onStatus: (String) -> Unit = {}
    ) {
        stop()
        val appContext = context.applicationContext
        val queryToken = queryLabel.trim().lowercase(Locale.US)
            .split(Regex("""\s+"""))
            .firstOrNull { it.length >= 3 }
            .orEmpty()
        val startMs = System.currentTimeMillis()
        val startSnapshot = snapshotDownloadSizes(queryToken)

        fun emit(status: String) {
            DebugLog.info("DownloadWatcher", status)
            LiveAssistantOverlayService.postExternalStatus(status)
            onStatus(status)
        }

        emit("1DM: queued")
        activeJob = scope.launch {
            var lastBytes = startSnapshot.values.sum()
            var stableTicks = 0
            try {
                while (System.currentTimeMillis() - startMs < MAX_DURATION_MS) {
                    delay(POLL_INTERVAL_MS)
                    if (NotificationHub.isConnected.value) {
                        val notifStatus = NotificationHub.activeDownloadStatus.value.trim()
                        if (notifStatus.isNotEmpty()) {
                            val low = notifStatus.lowercase(Locale.US)
                            when {
                                "complete" in low || "finished" in low || "downloaded" in low || "100%" in low -> {
                                    emit("1DM: complete")
                                    return@launch
                                }
                                "fail" in low || "error" in low -> {
                                    emit("1DM: failed")
                                    return@launch
                                }
                                else -> emit("1DM: ${notifStatus.take(42)}")
                            }
                            continue
                        }
                    }

                    val current = snapshotDownloadSizes(queryToken)
                    val totalBytes = current.values.sum()
                    val deltaBytes = (totalBytes - lastBytes).coerceAtLeast(0L)
                    if (totalBytes > startSnapshot.values.sum()) {
                        val mb = totalBytes / (1024L * 1024L)
                        if (deltaBytes > 0L) {
                            stableTicks = 0
                            emit("1DM: ${mb} MB")
                        } else {
                            stableTicks++
                            if (stableTicks >= STABLE_TICKS_FOR_COMPLETE && !hasTempPartFile(appContext)) {
                                emit("1DM: complete")
                                return@launch
                            }
                            emit("1DM: ${mb} MB")
                        }
                    }
                    lastBytes = totalBytes
                }
                emit("1DM: watch ended (5m cap)")
            } finally {
                activeJob = null
            }
        }
    }

    fun stop() {
        activeJob?.cancel()
        activeJob = null
    }

    @Suppress("DEPRECATION")
    private fun snapshotDownloadSizes(queryToken: String): Map<String, Long> {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (dir == null || !dir.exists() || !dir.isDirectory) return emptyMap()
        return runCatching {
            dir.listFiles()
                ?.filter { f: File ->
                    f.isFile && (queryToken.isEmpty() || f.name.lowercase(Locale.US).contains(queryToken) || f.lastModified() >= System.currentTimeMillis() - MAX_DURATION_MS)
                }
                ?.associate { it.name to it.length() }
                .orEmpty()
        }.getOrDefault(emptyMap())
    }

    @Suppress("DEPRECATION")
    private fun hasTempPartFile(context: Context): Boolean {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) ?: return false
        return runCatching {
            dir.listFiles()?.any { f ->
                val low = f.name.lowercase(Locale.US)
                low.endsWith(".part") || low.endsWith(".tmp") || low.endsWith(".idm")
            } == true
        }.getOrDefault(false)
    }
}
