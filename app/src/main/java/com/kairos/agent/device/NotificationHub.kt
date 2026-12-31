package com.kairos.agent.device

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosServiceId
import com.kairos.agent.core.KairosServiceRegistry
import com.kairos.agent.media.MediaSessionObserver
import com.kairos.agent.skills.NotificationTriageEngine
import com.kairos.agent.skills.StudyMode
import com.kairos.agent.skills.StudySessionManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class CapturedNotification(
    val key: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val postedAtMs: Long,
    val hasReplyAction: Boolean
)

/**
 * NotificationHub keeps a clean in-memory list of actionable notifications.
 * Filters out ongoing, foreground service, download/progress, and own-app notifications.
 * Resolves human-readable app labels so package names are never exposed in triage text.
 */
class NotificationHub : NotificationListenerService() {

    @Volatile private var lastHeartbeatReportMs = 0L

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
        KairosServiceRegistry.reportStarted(
            KairosServiceId.NOTIFICATION_HUB,
            event = "onListenerConnected",
            operation = "Notification listener bound"
        )
        DebugLog.info("NotifHub", "NotificationHub connected")
        NotificationTriageEngine.load(applicationContext)
        MediaSessionObserver.start(this)
        runCatching {
            _notifications.value = activeNotifications
                ?.mapNotNull { toCaptured(it) }
                ?.sortedByDescending { it.postedAtMs }
                ?.take(30)
                .orEmpty()
        }
    }

    override fun onListenerDisconnected() {
        MediaSessionObserver.stop()
        _isConnected.value = false
        KairosServiceRegistry.reportStopped(KairosServiceId.NOTIFICATION_HUB, event = "onListenerDisconnected")
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        MediaSessionObserver.stop()
        _isConnected.value = false
        KairosServiceRegistry.reportStopped(KairosServiceId.NOTIFICATION_HUB, event = "onDestroy")
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val now = System.currentTimeMillis()
        if (now - lastHeartbeatReportMs >= 15_000L) {
            lastHeartbeatReportMs = now
            KairosServiceRegistry.reportHeartbeat(
                KairosServiceId.NOTIFICATION_HUB,
                operation = "Processed notification event"
            )
        }
        val captured = sbn?.let { toCaptured(it) } ?: return
        val inFocus = StudySessionManager.state.value.mode == StudyMode.FOCUS && !StudySessionManager.state.value.isPaused
        val deferred = NotificationTriageEngine.shouldDefer(
            context = applicationContext,
            packageName = sbn.packageName.orEmpty(),
            isFocusActive = inFocus,
            title = captured.title,
            text = captured.text,
            appLabel = captured.appLabel
        )
        if (deferred) return
        val updated = (_notifications.value.filterNot { it.key == captured.key } + captured)
            .sortedByDescending { it.postedAtMs }
            .take(30)
        _notifications.value = updated
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        _notifications.value = _notifications.value.filterNot { it.key == key }
    }

    private fun toCaptured(sbn: StatusBarNotification): CapturedNotification? {
        if (sbn.packageName == packageName) return null
        val n = sbn.notification ?: return null
        val flags = n.flags

        // Ignore ongoing, foreground service, and group summary noise
        if (sbn.isOngoing ||
            (flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (flags and Notification.FLAG_FOREGROUND_SERVICE) != 0 ||
            (flags and Notification.FLAG_GROUP_SUMMARY) != 0
        ) {
            return null
        }

        // Capture 1DM / ADM download progress separately before filtering from inbox triage
        val pkgLow = sbn.packageName.orEmpty().lowercase()
        val extras = n.extras ?: return null
        val isDownloader = pkgLow.contains("idm.internet.download") || pkgLow == "com.dv.adm" || pkgLow == "com.dv.adm.pay"
        val progressMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        val progressCur = extras.getInt(Notification.EXTRA_PROGRESS, 0)
        if (isDownloader) {
            val dTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
            val dText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().trim()
            val pct = if (progressMax > 0) "${(progressCur * 100 / progressMax).coerceIn(0, 100)}%" else ""
            val status = listOf(dTitle, dText, pct).filter { it.isNotBlank() }.joinToString(" · ").take(80)
            if (status.isNotBlank()) _activeDownloadStatus.value = status
        }

        // Ignore download / progress bar notifications
        if (n.category == Notification.CATEGORY_PROGRESS) return null
        if (progressMax > 0) return null

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().trim()
        if (title.isEmpty() && text.isEmpty()) return null

        val combined = "$title $text".lowercase()
        if (combined.contains("downloading") || combined.contains("download complete") || combined.contains("installing update")) {
            return null
        }

        val appLabel = runCatching {
            val ai = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(ai).toString().trim()
        }.getOrDefault("").ifBlank { "App" }

        val canReply = n.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true
        return CapturedNotification(
            key = sbn.key,
            appLabel = appLabel,
            title = title,
            text = text,
            postedAtMs = sbn.postTime,
            hasReplyAction = canReply
        )
    }

    companion object {
        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _notifications = MutableStateFlow<List<CapturedNotification>>(emptyList())
        val notifications: StateFlow<List<CapturedNotification>> = _notifications.asStateFlow()

        private val _activeDownloadStatus = MutableStateFlow("")
        val activeDownloadStatus: StateFlow<String> = _activeDownloadStatus.asStateFlow()
    }
}
