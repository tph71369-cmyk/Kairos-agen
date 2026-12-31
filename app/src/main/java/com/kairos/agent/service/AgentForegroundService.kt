package com.kairos.agent.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.kairos.agent.KairosApplication
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSensorSessionState
import com.kairos.agent.core.KairosServiceId
import com.kairos.agent.core.KairosServiceRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Always-on foreground service (START_STICKY) supporting microphone AND mediaProjection.
 * - Shows live health line: "Agent ready · Live view off" / "Agent ready · Live view on".
 * - Auto-updates notification when MediaProjection stops externally or idles out.
 */
class AgentForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mirrorJob: Job? = null
    private var statusWatchJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _isServiceRunning.value = true
        KairosServiceRegistry.reportCreated(KairosServiceId.AGENT_FGS, event = "onCreate")
        createNotificationChannel()
        DebugLog.info("Service", "AgentForegroundService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as KairosApplication
        val coordinator = app.container.voiceCoordinator
        val liveStream = app.container.liveScreenStream
        val overlay = app.container.overlayController

        startStatusWatcher(coordinator.isPaused, liveStream)

        val isRetryOrRedelivery = (flags and (START_FLAG_RETRY or START_FLAG_REDELIVERY)) != 0
        when (intent?.action) {
            ACTION_STOP -> {
                _isServiceRunning.value = false
                KairosServiceRegistry.reportStopped(KairosServiceId.AGENT_FGS, event = "ACTION_STOP")
                KairosServiceRegistry.reportMicrophoneSession(
                    state = KairosSensorSessionState.IDLE,
                    owner = "AgentForegroundService",
                    detail = "Voice foreground service stopped"
                )
                coordinator.triggerStop()
                coordinator.stopListeningService()
                liveStream.stop(manual = true)
                overlay.hide()
                mirrorJob?.cancel()
                statusWatchJob?.cancel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                coordinator.togglePause()
                val paused = coordinator.isPaused.value
                KairosServiceRegistry.reportHeartbeat(
                    KairosServiceId.AGENT_FGS,
                    operation = if (paused) "Paused voice listener" else "Resumed voice listener"
                )
                KairosServiceRegistry.reportMicrophoneSession(
                    state = if (paused) KairosSensorSessionState.PAUSED else KairosSensorSessionState.ACTIVE,
                    owner = "AgentForegroundService",
                    detail = if (paused) "Paused by user action" else "Voice listener active"
                )
                updateNotification(paused, liveStream.isLive.value)
                return START_STICKY
            }
            ACTION_START_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val projData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
                }
                startForegroundCompat(
                    isPaused = coordinator.isPaused.value,
                    includeProjection = true
                )
                if (resultCode == Activity.RESULT_OK && projData != null) {
                    val started = liveStream.start(resultCode, projData)
                    if (started) {
                        KairosServiceRegistry.reportStarted(
                            KairosServiceId.AGENT_FGS,
                            event = "ACTION_START_PROJECTION",
                            operation = "MediaProjection live stream started",
                            isRestart = isRetryOrRedelivery
                        )
                        mirrorJob?.cancel()
                        mirrorJob = serviceScope.launch {
                            liveStream.latestFrame.collect { bmp ->
                                if (overlay.isShowing.value) overlay.updateFrame(bmp)
                            }
                        }
                    } else {
                        KairosServiceRegistry.reportFailure(
                            KairosServiceId.AGENT_FGS,
                            reason = "MediaProjection failed to start",
                            event = "ACTION_START_PROJECTION"
                        )
                    }
                    updateNotification(coordinator.isPaused.value, started)
                } else {
                    KairosServiceRegistry.reportFailure(
                        KairosServiceId.AGENT_FGS,
                        reason = "Missing MediaProjection grant token",
                        event = "ACTION_START_PROJECTION"
                    )
                    DebugLog.warn("Service", "Missing MediaProjection grant token")
                    updateNotification(coordinator.isPaused.value, false)
                }
                return START_STICKY
            }
            ACTION_STOP_PROJECTION -> {
                mirrorJob?.cancel()
                liveStream.stop(manual = true)
                overlay.hide()
                KairosServiceRegistry.reportHeartbeat(
                    KairosServiceId.AGENT_FGS,
                    operation = "MediaProjection stopped"
                )
                updateNotification(coordinator.isPaused.value, false)
                return START_STICKY
            }
            else -> {
                if (isRetryOrRedelivery) {
                    KairosServiceRegistry.reportRestarting(
                        KairosServiceId.AGENT_FGS,
                        event = "onStartCommand(retry=$flags)"
                    )
                }
                startForegroundCompat(isPaused = false, includeProjection = false)
                KairosServiceRegistry.reportStarted(
                    KairosServiceId.AGENT_FGS,
                    event = intent?.action ?: "ACTION_START",
                    operation = "Foreground voice controller started",
                    isRestart = isRetryOrRedelivery
                )
                KairosServiceRegistry.reportMicrophoneSession(
                    state = KairosSensorSessionState.ACTIVE,
                    owner = "AgentForegroundService",
                    detail = "Always-on voice foreground service active"
                )
                serviceScope.launch {
                    val settings = app.container.preferencesRepository.settings.first()
                    coordinator.startListeningInternal(settings)
                }
                DebugLog.info("Service", "Foreground service running (START_STICKY)")
                return START_STICKY
            }
        }
    }

    private fun startStatusWatcher(
        isPausedFlow: kotlinx.coroutines.flow.StateFlow<Boolean>,
        liveStream: com.kairos.agent.device.LiveScreenStream
    ) {
        if (statusWatchJob?.isActive == true) return
        statusWatchJob = serviceScope.launch {
            launch {
                liveStream.isLive.collect { live ->
                    updateNotification(isPausedFlow.value, live)
                }
            }
            launch {
                while (isActive) {
                    delay(60_000L)
                    KairosServiceRegistry.reportHeartbeat(
                        KairosServiceId.AGENT_FGS,
                        operation = if (liveStream.isLive.value) "Heartbeat (live view on)" else "Heartbeat (standby)"
                    )
                    liveStream.stopIfIdle()
                }
            }
        }
    }

    private fun startForegroundCompat(isPaused: Boolean, includeProjection: Boolean) {
        val notification = buildNotification(isPaused, includeProjection)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (includeProjection) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIFICATION_ID, notification, types)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        _isServiceRunning.value = false
        KairosServiceRegistry.reportStopped(KairosServiceId.AGENT_FGS, event = "onDestroy")
        KairosServiceRegistry.reportMicrophoneSession(
            state = KairosSensorSessionState.IDLE,
            owner = "AgentForegroundService",
            detail = "Service destroyed"
        )
        mirrorJob?.cancel()
        statusWatchJob?.cancel()
        val app = application as? KairosApplication
        app?.container?.voiceCoordinator?.onServiceDestroyed()
        app?.container?.liveScreenStream?.stop(manual = true)
        app?.container?.overlayController?.hide()
        serviceScope.cancel()
        DebugLog.info("Service", "AgentForegroundService destroyed")
        super.onDestroy()
    }

    private fun updateNotification(isPaused: Boolean, isMirroring: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(isPaused, isMirroring))
    }

    private fun buildNotification(isPaused: Boolean, isMirroring: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AgentForegroundService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, AgentForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val livePart = if (isMirroring) "Live view on" else "Live view off"
        val statusText = if (isPaused) {
            "Agent paused · $livePart"
        } else {
            "Agent ready · $livePart"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Kairos Agent")
            .setContentText(statusText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, if (isPaused) "Resume" else "Pause", pauseIntent)
            .addAction(0, "STOP", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Kairos Always-On Voice & Mirror",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Persistent microphone/screen perception session and STOP control"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "kairos_voice_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.kairos.agent.ACTION_START"
        const val ACTION_STOP = "com.kairos.agent.ACTION_STOP"
        const val ACTION_TOGGLE_PAUSE = "com.kairos.agent.ACTION_TOGGLE_PAUSE"
        const val ACTION_START_PROJECTION = "com.kairos.agent.ACTION_START_PROJECTION"
        const val ACTION_STOP_PROJECTION = "com.kairos.agent.ACTION_STOP_PROJECTION"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"

        private val _isServiceRunning = kotlinx.coroutines.flow.MutableStateFlow(false)
        val isServiceRunning: kotlinx.coroutines.flow.StateFlow<Boolean> = _isServiceRunning

        fun setRunningForTest(running: Boolean) {
            _isServiceRunning.value = running
        }

        fun start(context: Context) {
            val intent = Intent(context, AgentForegroundService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun startProjection(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_START_PROJECTION
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_PROJECTION_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopProjection(context: Context) {
            val intent = Intent(context, AgentForegroundService::class.java).setAction(ACTION_STOP_PROJECTION)
            context.startService(intent)
        }
    }
}
