package com.kairos.agent.skills

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.example.MainActivity
import com.example.R
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSensorSessionState
import com.kairos.agent.core.KairosServiceId
import com.kairos.agent.core.KairosServiceRegistry
import com.kairos.agent.ui.LiveAssistantOverlayService

/**
 * Dedicated `foregroundServiceType="camera"` lifecycle owner for [FrontGestureWatcher] /
 * [ThreatCamMonitor] so CameraX can bind reliably outside an active Activity on Android 14+.
 */
class CameraGuardForegroundService : Service(), LifecycleOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        KairosServiceRegistry.reportCreated(KairosServiceId.CAMERA_GUARD, event = "onCreate")
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            FrontGestureWatcher.setVideoRecordingActive(false)
            FrontGestureWatcher.stop(preserveErrorStatus = intent.getBooleanExtra(EXTRA_PRESERVE_ERROR, false))
            FrontGestureWatcher.markCameraForegroundServiceActive(false)
            KairosServiceRegistry.reportStopped(KairosServiceId.CAMERA_GUARD, event = "ACTION_STOP")
            KairosServiceRegistry.reportCameraSession(
                state = KairosSensorSessionState.IDLE,
                owner = "CameraGuardForegroundService",
                detail = "Camera guard stopped"
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_SET_RECORDING) {
            val active = intent.getBooleanExtra(EXTRA_VIDEO_RECORDING, false)
            FrontGestureWatcher.setVideoRecordingActive(active)
            LiveAssistantOverlayService.postGestureDebug(FrontGestureWatcher.debugStatsLine())
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_SET_GUARD_IDLE) {
            FrontGestureWatcher.setVideoRecordingActive(false)
            val label = if (FrontGestureWatcher.isRunning()) "CAM: Guard" else "CAM: Idle"
            LiveAssistantOverlayService.postCameraStatus(label)
            LiveAssistantOverlayService.postGestureDebug(FrontGestureWatcher.debugStatsLine())
            if (FrontGestureWatcher.isRunning()) return START_STICKY
        }
        if (intent?.action == ACTION_STOP_THREAT_RECORDING) {
            FrontGestureWatcher.setVideoRecordingActive(false)
            val label = if (FrontGestureWatcher.isRunning()) "CAM: Guard" else "CAM: Idle"
            LiveAssistantOverlayService.postCameraStatus(label)
            LiveAssistantOverlayService.postGestureDebug(FrontGestureWatcher.debugStatsLine())
            DebugLog.info("CameraGuardFgs", "Threat recording stopped at ${System.currentTimeMillis()}")
            return if (FrontGestureWatcher.isRunning()) START_STICKY else START_NOT_STICKY
        }
        val startRecordingAfterBind = intent?.action == ACTION_START_THREAT_RECORDING
        if (startRecordingAfterBind) {
            FrontGestureWatcher.setVideoRecordingActive(true)
            FrontGestureWatcher.armThreatBurst()
            KairosServiceRegistry.reportCameraSession(
                state = KairosSensorSessionState.RECORDING,
                owner = "CameraGuardForegroundService",
                detail = "Threat burst recording active"
            )
            LiveAssistantOverlayService.postCameraStatus("CAM: Recording threat")
            LiveAssistantOverlayService.postGestureDebug(FrontGestureWatcher.debugStatsLine())
            DebugLog.warn("CameraGuardFgs", "Threat recording started at ${System.currentTimeMillis()}")
            if (FrontGestureWatcher.isRunning()) return START_STICKY
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            KairosServiceRegistry.reportPermissionRequired(
                KairosServiceId.CAMERA_GUARD,
                reason = "CAMERA permission missing",
                event = "onStartCommand"
            )
            KairosServiceRegistry.reportCameraSession(
                state = KairosSensorSessionState.PERMISSION_REQUIRED,
                owner = "CameraGuardForegroundService",
                detail = "Grant Camera permission in Android Settings"
            )
            FrontGestureWatcher.reportCameraError("CAMERA permission missing — grant it in Settings.")
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification()
        val fgsOk = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                )
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
            true
        }.getOrElse { err ->
            val msg = "Camera FGS start failed (${err::class.simpleName}): ${err.message}"
            KairosServiceRegistry.reportFailure(
                KairosServiceId.CAMERA_GUARD,
                reason = msg,
                event = "startForeground",
                keepCurrentState = false
            )
            KairosServiceRegistry.reportCameraSession(
                state = KairosSensorSessionState.ERROR,
                owner = "CameraGuardForegroundService",
                detail = msg
            )
            FrontGestureWatcher.reportCameraError(msg)
            false
        }
        if (!fgsOk) {
            FrontGestureWatcher.markCameraForegroundServiceActive(false)
            stopSelf()
            return START_NOT_STICKY
        }

        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        FrontGestureWatcher.markCameraForegroundServiceActive(true)
        FrontGestureWatcher.setOnPipelineStoppedListener { preserveErr ->
            FrontGestureWatcher.markCameraForegroundServiceActive(false)
            KairosServiceRegistry.reportStopped(KairosServiceId.CAMERA_GUARD, event = "pipeline_stopped")
            KairosServiceRegistry.reportCameraSession(
                state = KairosSensorSessionState.IDLE,
                owner = "CameraGuardForegroundService",
                detail = "Camera pipeline closed"
            )
            runCatching {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            if (!preserveErr) {
                LiveAssistantOverlayService.postCameraStatus("CAM: Idle")
            }
        }

        val alwaysOn = intent?.getBooleanExtra(EXTRA_ALWAYS_ON, false) ?: false
        val started = FrontGestureWatcher.start(
            context = this,
            lifecycleOwner = this,
            alwaysOn = alwaysOn
        )
        if (!started) {
            FrontGestureWatcher.markCameraForegroundServiceActive(false)
            KairosServiceRegistry.reportFailure(
                KairosServiceId.CAMERA_GUARD,
                reason = "FrontGestureWatcher failed to start camera pipeline",
                event = "FrontGestureWatcher.start",
                keepCurrentState = false
            )
            KairosServiceRegistry.reportCameraSession(
                state = KairosSensorSessionState.ERROR,
                owner = "CameraGuardForegroundService",
                detail = "Camera pipeline failed to bind"
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        KairosServiceRegistry.reportStarted(
            KairosServiceId.CAMERA_GUARD,
            event = intent?.action ?: "ACTION_START",
            operation = if (alwaysOn) "Always-on camera guard active" else "Gesture camera pipeline active"
        )
        KairosServiceRegistry.reportCameraSession(
            state = if (startRecordingAfterBind) KairosSensorSessionState.RECORDING else KairosSensorSessionState.ACTIVE,
            owner = "CameraGuardForegroundService",
            detail = if (startRecordingAfterBind) "Threat burst recording active" else "On-device hand/eye gesture analysis"
        )
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        FrontGestureWatcher.setOnPipelineStoppedListener(null)
        if (FrontGestureWatcher.isRunning()) {
            FrontGestureWatcher.stop(preserveErrorStatus = false)
        }
        FrontGestureWatcher.markCameraForegroundServiceActive(false)
        KairosServiceRegistry.reportStopped(KairosServiceId.CAMERA_GUARD, event = "onDestroy")
        KairosServiceRegistry.reportCameraSession(
            state = KairosSensorSessionState.IDLE,
            owner = "CameraGuardForegroundService",
            detail = "Service destroyed"
        )
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Kairos Camera Guard",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active while Gesture Screenshot or Threat Camera Monitor is open."
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            11,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            12,
            Intent(this, CameraGuardForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Kairos Camera Guard")
            .setContentText("Monitoring scissor gesture & front threat bursts")
            .setContentIntent(openApp)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "kairos_camera_guard_channel"
        const val NOTIFICATION_ID = 4103
        const val ACTION_START = "com.kairos.agent.camera.START"
        const val ACTION_STOP = "com.kairos.agent.camera.STOP"
        const val ACTION_SET_RECORDING = "com.kairos.agent.camera.SET_RECORDING"
        const val ACTION_SET_GUARD_IDLE = "com.kairos.agent.camera.SET_GUARD_IDLE"
        const val ACTION_START_THREAT_RECORDING = "com.kairos.agent.camera.START_THREAT_RECORDING"
        const val ACTION_STOP_THREAT_RECORDING = "com.kairos.agent.camera.STOP_THREAT_RECORDING"
        const val EXTRA_ALWAYS_ON = "always_on"
        const val EXTRA_PRESERVE_ERROR = "preserve_error"
        const val EXTRA_VIDEO_RECORDING = "video_recording"

        fun setVideoRecordingActive(context: Context, active: Boolean) {
            FrontGestureWatcher.setVideoRecordingActive(active)
            runCatching {
                val intent = Intent(context, CameraGuardForegroundService::class.java).apply {
                    action = ACTION_SET_RECORDING
                    putExtra(EXTRA_VIDEO_RECORDING, active)
                }
                context.startService(intent)
            }
        }

        fun setGuardIdle(context: Context): String {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED
            ) {
                FrontGestureWatcher.setVideoRecordingActive(false)
                return "needs_permission"
            }
            FrontGestureWatcher.setVideoRecordingActive(false)
            return runCatching {
                val intent = Intent(context, CameraGuardForegroundService::class.java).apply {
                    action = ACTION_SET_GUARD_IDLE
                    putExtra(EXTRA_ALWAYS_ON, true)
                }
                ContextCompat.startForegroundService(context, intent)
                "guard_idle"
            }.getOrElse { err ->
                DebugLog.warn("CameraGuardFgs", "ACTION_SET_GUARD_IDLE failed: ${err.message}")
                "error:${err::class.simpleName}"
            }
        }

        fun startThreatRecording(context: Context): String {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED
            ) {
                return "needs_permission"
            }
            FrontGestureWatcher.setVideoRecordingActive(true)
            FrontGestureWatcher.armThreatBurst()
            return runCatching {
                val intent = Intent(context, CameraGuardForegroundService::class.java).apply {
                    action = ACTION_START_THREAT_RECORDING
                    putExtra(EXTRA_ALWAYS_ON, true)
                }
                ContextCompat.startForegroundService(context, intent)
                "recording"
            }.getOrElse { err ->
                DebugLog.warn("CameraGuardFgs", "ACTION_START_THREAT_RECORDING failed: ${err.message}")
                "error:${err::class.simpleName}"
            }
        }

        fun stopThreatRecording(context: Context): String {
            FrontGestureWatcher.setVideoRecordingActive(false)
            return runCatching {
                val intent = Intent(context, CameraGuardForegroundService::class.java).apply {
                    action = ACTION_STOP_THREAT_RECORDING
                }
                context.startService(intent)
                if (FrontGestureWatcher.isRunning()) "guard_idle" else "stopped"
            }.getOrElse { err ->
                DebugLog.warn("CameraGuardFgs", "ACTION_STOP_THREAT_RECORDING failed: ${err.message}")
                "error:${err::class.simpleName}"
            }
        }

        fun start(context: Context, alwaysOn: Boolean = false): Boolean {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED
            ) {
                FrontGestureWatcher.reportCameraError("CAMERA permission missing — grant it in Settings.")
                return false
            }
            return runCatching {
                val intent = Intent(context, CameraGuardForegroundService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_ALWAYS_ON, alwaysOn)
                }
                ContextCompat.startForegroundService(context, intent)
                DebugLog.info("CameraGuardFgs", "Requested camera foreground service start (alwaysOn=$alwaysOn)")
                true
            }.getOrElse { err ->
                FrontGestureWatcher.reportCameraError("Camera FGS launch error (${err::class.simpleName}): ${err.message}")
                false
            }
        }

        fun stop(context: Context, preserveErrorStatus: Boolean = false) {
            runCatching {
                val intent = Intent(context, CameraGuardForegroundService::class.java).apply {
                    action = ACTION_STOP
                    putExtra(EXTRA_PRESERVE_ERROR, preserveErrorStatus)
                }
                context.startService(intent)
            }.onFailure {
                FrontGestureWatcher.stop(preserveErrorStatus = preserveErrorStatus)
            }
        }
    }
}
