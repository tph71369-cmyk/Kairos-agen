package com.kairos.agent.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.kairos.agent.KairosApplication
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosServiceId
import com.kairos.agent.core.KairosServiceRegistry
import com.kairos.agent.device.DeviceIntents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Foreground Service hosting [LiveAssistantOverlay].
 * Uses `specialUse` foreground service type so the overlay remains alive without holding
 * the microphone open continuously; `SpeechRecognizer` is created strictly on mic tap
 * and destroyed immediately after each utterance.
 */
class LiveAssistantOverlayService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var overlay: LiveAssistantOverlay? = null
    private var isForegroundStarted: Boolean = false
    private var isOverlayShown: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _isServiceRunning.value = true
        KairosServiceRegistry.reportCreated(KairosServiceId.OVERLAY, event = "onCreate")
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                _isServiceRunning.value = false
                KairosServiceRegistry.reportStopped(KairosServiceId.OVERLAY, event = "ACTION_STOP")
                overlay?.hide()
                overlay = null
                isOverlayShown = false
                isForegroundStarted = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_EXPAND -> {
                startForegroundCompat()
                val shown = ensureOverlayShown()
                if (shown != null) {
                    shown.toggleExpanded()
                    KairosServiceRegistry.reportStarted(
                        KairosServiceId.OVERLAY,
                        event = "ACTION_TOGGLE_EXPAND",
                        operation = "Overlay toggled"
                    )
                }
                return START_STICKY
            }
            else -> {
                startForegroundCompat()
                val shown = ensureOverlayShown()
                if (shown != null) {
                    KairosServiceRegistry.reportStarted(
                        KairosServiceId.OVERLAY,
                        event = intent?.action ?: "ACTION_START",
                        operation = "Floating overlay displayed"
                    )
                }
                return START_STICKY
            }
        }
    }

    private fun ensureOverlayShown(): LiveAssistantOverlay? {
        if (!Settings.canDrawOverlays(this)) {
            KairosServiceRegistry.reportPermissionRequired(
                KairosServiceId.OVERLAY,
                reason = "SYSTEM_ALERT_WINDOW not granted",
                event = "ensureOverlayShown"
            )
            DebugLog.warn("LiveOverlay", "SYSTEM_ALERT_WINDOW not granted; stopping overlay service")
            stopSelf()
            return null
        }
        val created = overlay == null
        if (created) {
            val app = application as KairosApplication
            overlay = LiveAssistantOverlay(
                context = this,
                scope = scope,
                assistantNameProvider = { currentAssistantName },
                onDispatch = { query, source, onStatus ->
                    app.container.voiceCoordinator.submitCommand(
                        text = query,
                        source = source,
                        onStatus = onStatus
                    )
                },
                onToggleGesture = { enable ->
                    if (enable) {
                        val started = com.kairos.agent.skills.CameraGuardForegroundService.start(
                            context = this,
                            alwaysOn = false
                        )
                        scope.launch {
                            app.container.preferencesRepository.updateBool(
                                com.kairos.agent.core.SettingBoolKey.GESTURE_SCREENSHOT,
                                started
                            )
                        }
                        started
                    } else {
                        com.kairos.agent.skills.CameraGuardForegroundService.stop(this)
                        scope.launch {
                            app.container.preferencesRepository.updateBool(
                                com.kairos.agent.core.SettingBoolKey.GESTURE_SCREENSHOT,
                                false
                            )
                        }
                        false
                    }
                },
                onCloseService = {
                    stop(this)
                }
            )
            externalStatusListener = { msg -> overlay?.setStatusLine(msg) }
            cameraStatusListener = { cam -> overlay?.setCameraBadge(cam) }
            gestureDebugListener = { dbg -> overlay?.setGestureDebug(dbg) }
            coreStateListener = { st -> overlay?.setCoreState(st) }
            scope.launch {
                val app = application as KairosApplication
                app.container.preferencesRepository.settings.collect { s ->
                    currentAssistantName = s.effectiveAssistantName()
                    overlay?.updateAssistantName(currentAssistantName)
                }
            }
        }
        if (!isOverlayShown) {
            overlay?.show()
            isOverlayShown = true
        }
        return overlay
    }

    private fun startForegroundCompat() {
        if (isForegroundStarted) return
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
        isForegroundStarted = true
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Kairos Live Overlay",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the draggable Kairos floating command box ready."
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, LiveAssistantOverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Kairos Floating Box")
            .setContentText("Tap edge bubble for instant text or voice commands")
            .setContentIntent(openApp)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Close", stopIntent)
            .build()
    }

    override fun onDestroy() {
        _isServiceRunning.value = false
        KairosServiceRegistry.reportStopped(KairosServiceId.OVERLAY, event = "onDestroy")
        externalStatusListener = null
        cameraStatusListener = null
        gestureDebugListener = null
        coreStateListener = null
        overlay?.hide()
        overlay = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "kairos_live_overlay_channel"
        const val NOTIFICATION_ID = 4102
        const val ACTION_START = "com.kairos.agent.overlay.START"
        const val ACTION_STOP = "com.kairos.agent.overlay.STOP"
        const val ACTION_TOGGLE_EXPAND = "com.kairos.agent.overlay.TOGGLE"
        @Volatile var currentAssistantName: String = com.kairos.agent.core.AgentConfig.DEFAULT_ASSISTANT_NAME

        private val _isServiceRunning = kotlinx.coroutines.flow.MutableStateFlow(false)
        val isServiceRunning: kotlinx.coroutines.flow.StateFlow<Boolean> = _isServiceRunning

        fun setRunningForTest(running: Boolean) {
            _isServiceRunning.value = running
        }

        fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)

        fun requestOverlayPermission(context: Context) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        }

        fun start(context: Context, requestPermissionIfMissing: Boolean = false): Boolean {
            if (!canDrawOverlays(context)) {
                if (requestPermissionIfMissing) requestOverlayPermission(context)
                return false
            }
            val intent = Intent(context, LiveAssistantOverlayService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
            return true
        }

        fun stop(context: Context) {
            val intent = Intent(context, LiveAssistantOverlayService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        @Volatile
        private var externalStatusListener: ((String) -> Unit)? = null

        fun postExternalStatus(status: String) {
            externalStatusListener?.invoke(status)
        }

        @Volatile
        private var cameraStatusListener: ((String) -> Unit)? = null

        fun postCameraStatus(status: String) {
            cameraStatusListener?.invoke(status)
        }

        @Volatile
        private var gestureDebugListener: ((String) -> Unit)? = null

        fun postGestureDebug(statsLine: String) {
            gestureDebugListener?.invoke(statsLine)
        }

        @Volatile
        private var coreStateListener: ((CoreVisualState) -> Unit)? = null

        fun postCoreState(state: CoreVisualState) {
            coreStateListener?.invoke(state)
        }

        fun postProtocolMode(protocol: String) {
            when (protocol.lowercase()) {
                "lockdown", "threat", "alert_crimson" -> postCoreState(CoreVisualState.THREAT)
                "focus", "stand_down", "idle", "idle_teal" -> postCoreState(CoreVisualState.IDLE)
                "thinking", "routing" -> postCoreState(CoreVisualState.THINKING)
                "listening" -> postCoreState(CoreVisualState.LISTENING)
                "done" -> postCoreState(CoreVisualState.DONE)
            }
        }
    }
}

enum class OverlayLifecycleState {
    IDLE,
    OPENING,
    ACTIVE,
    PROCESSING,
    CLOSING,
    ERROR
}

/**
 * Compact, draggable `TYPE_APPLICATION_OVERLAY` box collapsible to a small edge bubble.
 * Uses an explicit [OverlayLifecycleState] FSM, tap debouncing, and single-flight request
 * cancellation/timeout so rapid taps or slow providers never hang the overlay.
 */
class LiveAssistantOverlay(
    private val context: Context,
    private val scope: CoroutineScope,
    private val assistantNameProvider: () -> String = { com.kairos.agent.core.AgentConfig.DEFAULT_ASSISTANT_NAME },
    private val onDispatch: suspend (String, String, (String) -> Unit) -> com.kairos.agent.core.AgentDispatchResult,
    private val onToggleGesture: (Boolean) -> Boolean = { false },
    private val onCloseService: () -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var rootView: LinearLayout? = null
    private var bubbleView: OrbitalCoreView? = null
    private var titleView: TextView? = null
    private var expandedPanel: LinearLayout? = null
    private var inputField: EditText? = null
    private var statusView: TextView? = null
    private var telemetryView: TextView? = null
    private var camBadgeView: TextView? = null
    private var gestureDebugView: TextView? = null
    private var gestureToggleBtn: Button? = null
    private var sourceView: TextView? = null
    private var micButton: Button? = null
    private var contextModeView: TextView? = null
    private var quickActionRow: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var expanded = false
    private var isListening = false
    private var lastSourceUrl = ""
    private var coreState: CoreVisualState = CoreVisualState.IDLE
    @Volatile var lifecycleState: OverlayLifecycleState = OverlayLifecycleState.IDLE
        private set
    private var lastTapAtMs: Long = 0L
    private var activeDispatchJob: kotlinx.coroutines.Job? = null

    private fun allowDebouncedTap(minIntervalMs: Long = 450L): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastTapAtMs < minIntervalMs) return false
        lastTapAtMs = now
        return true
    }

    fun updateAssistantName(name: String) {
        val clean = name.trim().ifBlank { com.kairos.agent.core.AgentConfig.DEFAULT_ASSISTANT_NAME }
        titleView?.post { titleView?.text = clean.uppercase() }
        inputField?.post { inputField?.hint = "Ask $clean…" }
    }

    private val dp: Float get() = context.resources.displayMetrics.density
    private fun px(value: Int): Int = (value * dp).toInt()

    private fun buildTelemetryStrip(): String {
        val ramPct = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val info = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            if (info.totalMem > 0L) (((info.totalMem - info.availMem) * 100L) / info.totalMem).toInt() else -1
        }.getOrDefault(-1)
        val netOk = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(false)
        val camLabel = when {
            coreState == CoreVisualState.THREAT -> "REC"
            com.kairos.agent.skills.FrontGestureWatcher.isRunning() -> "ON"
            else -> "OFF"
        }
        val serpLabel = if (com.kairos.agent.core.ApiKeyProvider.hasSerpApiKey(context)) "OK" else "--"
        val ramLabel = if (ramPct >= 0) "${ramPct}%" else "--"
        return "CORE:${coreState.name} | RAM:$ramLabel | NET:${if (netOk) "ON" else "OFF"} | CAM:$camLabel | SERP:$serpLabel"
    }

    fun setCoreState(state: CoreVisualState) {
        coreState = state
        bubbleView?.post { bubbleView?.coreState = state }
        telemetryView?.post { telemetryView?.text = buildTelemetryStrip() }
        refreshContextActions()
        rootView?.post {
            val border = if (state == CoreVisualState.THREAT) Color.parseColor("#CCE47D83")
            else Color.parseColor("#FF2B3540")
            rootView?.background = GradientDrawable().apply {
                setColor(Color.parseColor("#EC10151B"))
                cornerRadius = 16 * dp
                setStroke(px(1).coerceAtLeast(1), border)
            }
        }
    }

    private fun refreshContextActions() {
        val row = quickActionRow ?: return
        val mode = OverlayContextResolver.resolve(
            coreState = coreState,
            activeMissionActive = runCatching {
                com.kairos.agent.mission.MissionStore.missions.value.any { it.status.isActive() }
            }.getOrDefault(false),
            focusSessionActive = runCatching {
                com.kairos.agent.skills.StudySessionManager.state.value.isRunning
            }.getOrDefault(false),
            recentAppPackage = runCatching {
                com.kairos.agent.device.AgentAccessibilityService.liveTree.value.packageName
            }.getOrDefault("")
        )
        row.post {
            contextModeView?.text = "MODE: ${mode.label.uppercase()}"
            row.removeAllViews()
            OverlayContextResolver.quickActions(mode).forEachIndexed { idx, action ->
                val chip = Button(context).apply {
                    text = action.label
                    isAllCaps = false
                    textSize = 10f
                    setTextColor(Color.parseColor("#CBE7F0"))
                    minimumWidth = px(48)
                    minimumHeight = px(48)
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#182530"))
                        cornerRadius = 10 * dp
                        setStroke(px(1).coerceAtLeast(1), Color.parseColor("#283E4E"))
                    }
                    layoutParams = LinearLayout.LayoutParams(0, px(48), 1f).apply {
                        if (idx > 0) leftMargin = px(4)
                    }
                    setOnClickListener { submitCommand(action.command, source = "overlay_ambient_${mode.name.lowercase()}") }
                }
                row.addView(chip)
            }
        }
    }

    fun setStatusLine(message: String) {
        statusView?.post { statusView?.text = message }
        telemetryView?.post { telemetryView?.text = buildTelemetryStrip() }
    }

    fun setGestureDebug(statsLine: String) {
        gestureDebugView?.post { gestureDebugView?.text = statsLine }
    }

    fun setCameraBadge(status: String) {
        camBadgeView?.post {
            camBadgeView?.text = status
            val color = when {
                status.contains("Recording", ignoreCase = true) || status.contains("Err", ignoreCase = true) -> "#E47D83"
                status.contains("Guard", ignoreCase = true) -> "#56B0FF"
                else -> "#9EAAB9"
            }
            camBadgeView?.setTextColor(Color.parseColor(color))
            val isOn = status.contains("Guard", ignoreCase = true) || status.contains("Recording", ignoreCase = true)
            gestureToggleBtn?.text = if (isOn) "Cam ON" else "Cam OFF"
            gestureToggleBtn?.setTextColor(Color.parseColor(if (isOn) "#4CD6A9" else "#9EAAB9"))
            if (status.contains("Recording", ignoreCase = true)) {
                setCoreState(CoreVisualState.THREAT)
            }
            telemetryView?.text = buildTelemetryStrip()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(): Boolean {
        if (rootView != null) return true
        if (!Settings.canDrawOverlays(context)) {
            lifecycleState = OverlayLifecycleState.ERROR
            return false
        }
        lifecycleState = OverlayLifecycleState.OPENING

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EC10151B"))
                cornerRadius = 16 * dp
                setStroke(px(1).coerceAtLeast(1), Color.parseColor("#FF2B3540"))
            }
        }

        // Animated living orbital/harmonic core bubble (replaces static "K" TextView)
        val bubble = OrbitalCoreView(context).apply {
            contentDescription = "Kairos orbital core"
            layoutParams = LinearLayout.LayoutParams(px(52), px(52))
        }

        // Expanded command panel
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(px(12), px(10), px(12), px(12))
            layoutParams = LinearLayout.LayoutParams(px(300), LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = assistantNameProvider().trim().ifBlank { com.kairos.agent.core.AgentConfig.DEFAULT_ASSISTANT_NAME }.uppercase()
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(Color.parseColor("#F2F5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val collapseBtn = Button(context).apply {
            text = "–"
            setTextColor(Color.parseColor("#A4AFBB"))
            setBackgroundColor(Color.TRANSPARENT)
            minimumWidth = px(48)
            minimumHeight = px(48)
            setOnClickListener { setExpanded(false) }
        }
        val closeBtn = Button(context).apply {
            text = "×"
            setTextColor(Color.parseColor("#E47D83"))
            setBackgroundColor(Color.TRANSPARENT)
            minimumWidth = px(48)
            minimumHeight = px(48)
            setOnClickListener { onCloseService() }
        }
        headerRow.addView(title)
        headerRow.addView(collapseBtn)
        headerRow.addView(closeBtn)

        val telemetry = TextView(context).apply {
            text = buildTelemetryStrip()
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(Color.parseColor("#56B0FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            maxLines = 1
            setPadding(0, px(1), 0, px(3))
        }

        val status = TextView(context).apply {
            text = "Standing by."
            setTextColor(Color.parseColor("#F2F5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, px(1), 0, px(3))
        }

        val camRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, px(4))
        }
        val camBadge = TextView(context).apply {
            text = "CAM: Idle"
            setTextColor(Color.parseColor("#9EB3BF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val camToggle = Button(context).apply {
            val runningNow = com.kairos.agent.skills.FrontGestureWatcher.isRunning()
            text = if (runningNow) "Cam ON" else "Cam OFF"
            isAllCaps = false
            textSize = 10f
            setTextColor(Color.parseColor(if (runningNow) "#34D399" else "#9EB3BF"))
            setBackgroundColor(Color.TRANSPARENT)
            minimumWidth = px(48)
            minimumHeight = px(48)
            setOnClickListener {
                val wantOn = !com.kairos.agent.skills.FrontGestureWatcher.isRunning()
                val ok = onToggleGesture(wantOn)
                if (!ok && wantOn) {
                    val err = com.kairos.agent.skills.FrontGestureWatcher.lastErrorMessage()
                        ?: "Camera could not start."
                    setStatusLine(err.take(100))
                }
            }
        }
        camRow.addView(camBadge)
        camRow.addView(camToggle)

        val gestureDebug = TextView(context).apply {
            text = com.kairos.agent.skills.FrontGestureWatcher.debugStatsLine()
            setTextColor(Color.parseColor("#718896"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            maxLines = 2
            setPadding(0, 0, 0, px(4))
        }

        val sourceLink = TextView(context).apply {
            visibility = View.GONE
            setTextColor(Color.parseColor("#22D3EE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            maxLines = 2
            setPadding(0, 0, 0, px(6))
            setOnClickListener {
                if (lastSourceUrl.isNotBlank()) {
                    DeviceIntents.openUrl(context, lastSourceUrl)
                }
            }
        }

        val input = EditText(context).apply {
            hint = "Ask ${assistantNameProvider().trim().ifBlank { com.kairos.agent.core.AgentConfig.DEFAULT_ASSISTANT_NAME }}…"
            setHintTextColor(Color.parseColor("#718896"))
            setTextColor(Color.parseColor("#EBF4F7"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 2
            imeOptions = EditorInfo.IME_ACTION_SEND
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#131E26"))
                cornerRadius = 10 * dp
                setStroke(px(1).coerceAtLeast(1), Color.parseColor("#20323E"))
            }
            setPadding(px(10), px(8), px(10), px(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(8) }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitTextQuery()
                    true
                } else {
                    false
                }
            }
        }

        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val micBtn = Button(context).apply {
            text = "Speak"
            isAllCaps = false
            setTextColor(Color.parseColor("#04161D"))
            textSize = 12f
            minimumHeight = px(48)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#34D399"))
                cornerRadius = 12 * dp
            }
            layoutParams = LinearLayout.LayoutParams(0, px(48), 1f).apply {
                rightMargin = px(6)
            }
            setOnClickListener { toggleVoiceCapture() }
        }

        val sendBtn = Button(context).apply {
            text = "Send"
            isAllCaps = false
            setTextColor(Color.parseColor("#04161D"))
            textSize = 12f
            minimumHeight = px(48)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#22D3EE"))
                cornerRadius = 12 * dp
            }
            layoutParams = LinearLayout.LayoutParams(0, px(48), 1f)
            setOnClickListener { submitTextQuery() }
        }

        val modeBadge = TextView(context).apply {
            text = "MODE: GENERAL"
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(Color.parseColor("#4CD6A9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            setPadding(0, px(2), 0, px(3))
        }
        val quickRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, px(6))
        }

        actionsRow.addView(micBtn)
        actionsRow.addView(sendBtn)

        panel.addView(headerRow)
        panel.addView(telemetry)
        panel.addView(status)
        panel.addView(modeBadge)
        panel.addView(quickRow)
        panel.addView(camRow)
        panel.addView(gestureDebug)
        panel.addView(sourceLink)
        panel.addView(input)
        panel.addView(actionsRow)

        container.addView(bubble)
        container.addView(panel)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = px(12)
            y = px(180)
        }

        attachDragAndTap(bubble, container, params) { setExpanded(true) }
        attachDragAndTap(headerRow, container, params, onClick = null)

        return runCatching {
            windowManager.addView(container, params)
            rootView = container
            bubbleView = bubble
            titleView = title
            expandedPanel = panel
            inputField = input
            statusView = status
            telemetryView = telemetry
            camBadgeView = camBadge
            gestureDebugView = gestureDebug
            gestureToggleBtn = camToggle
            sourceView = sourceLink
            micButton = micBtn
            contextModeView = modeBadge
            quickActionRow = quickRow
            layoutParams = params
            lifecycleState = OverlayLifecycleState.ACTIVE
            refreshContextActions()
            DebugLog.info("LiveOverlay", "Floating Aether orbital overlay attached (state=ACTIVE)")
            true
        }.getOrElse { err ->
            lifecycleState = OverlayLifecycleState.ERROR
            DebugLog.error("LiveOverlay", "Failed to add overlay view: ${err.message}")
            false
        }
    }

    fun toggleExpanded() {
        setExpanded(!expanded)
    }

    private fun setExpanded(expand: Boolean) {
        expanded = expand
        val view = rootView ?: return
        val params = layoutParams ?: return
        if (expand) {
            bubbleView?.visibility = View.GONE
            expandedPanel?.visibility = View.VISIBLE
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            runCatching { windowManager.updateViewLayout(view, params) }
        } else {
            stopAndReleaseSpeechRecognizer()
            hideKeyboard()
            expandedPanel?.visibility = View.GONE
            bubbleView?.visibility = View.VISIBLE
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            runCatching { windowManager.updateViewLayout(view, params) }
        }
    }

    private fun submitTextQuery() {
        val text = inputField?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        inputField?.setText("")
        hideKeyboard()
        submitCommand(text, source = "command_overlay")
    }

    private fun submitCommand(text: String, source: String = "command_overlay") {
        if (!allowDebouncedTap(300L)) return
        activeDispatchJob?.cancel()
        lifecycleState = OverlayLifecycleState.PROCESSING
        setCoreState(CoreVisualState.THINKING)
        setStatus("Routing: \"${text.take(36)}\"")
        sourceView?.visibility = View.GONE
        lastSourceUrl = ""
        activeDispatchJob = scope.launch {
            val result = try {
                kotlinx.coroutines.withTimeoutOrNull(35_000L) {
                    onDispatch(text, source) { liveStatus -> setStatus(liveStatus) }
                } ?: com.kairos.agent.core.AgentDispatchResult(
                    tool = "overlay.timeout",
                    ok = false,
                    statusText = "Request timed out — tap Send to retry."
                )
            } catch (err: kotlinx.coroutines.CancellationException) {
                throw err
            } catch (err: Throwable) {
                com.kairos.agent.core.AgentDispatchResult(
                    tool = err::class.simpleName ?: "error",
                    ok = false,
                    statusText = "${err::class.simpleName}: ${err.message ?: "Command failed."}"
                )
            } finally {
                if (lifecycleState == OverlayLifecycleState.PROCESSING) {
                    lifecycleState = if (rootView != null) OverlayLifecycleState.ACTIVE else OverlayLifecycleState.IDLE
                }
            }
            if (coreState != CoreVisualState.THREAT) {
                setCoreState(if (result.ok) CoreVisualState.DONE else CoreVisualState.IDLE)
            }
            setStatus(
                if (result.ok) {
                    "Done · ${result.statusText.take(90)}"
                } else {
                    "[${result.tool}] ${result.statusText.take(90)}"
                }
            )
            if (result.headline.isNotBlank() || result.sourceUrl.isNotBlank()) {
                lastSourceUrl = result.sourceUrl
                sourceView?.text = listOf(result.headline, result.sourceUrl)
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
                sourceView?.visibility = View.VISIBLE
            }
        }
    }

    private fun toggleVoiceCapture() {
        if (isListening) {
            stopAndReleaseSpeechRecognizer()
            setCoreState(CoreVisualState.IDLE)
            setStatus("Standing by.")
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            setStatus("Grant mic permission inside Kairos app first.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            setStatus("SpeechRecognizer unavailable — type command above.")
            return
        }

        stopAndReleaseSpeechRecognizer()
        val sr = SpeechRecognizer.createSpeechRecognizer(context)
        speechRecognizer = sr
        isListening = true
        setCoreState(CoreVisualState.LISTENING)
        micButton?.text = "Stop"
        setStatus("Listening...")

        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = setStatus("Listening...")
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                setCoreState(CoreVisualState.THINKING)
                setStatus("Processing...")
            }
            override fun onError(error: Int) {
                stopAndReleaseSpeechRecognizer()
                setStatus("No speech captured (code $error). Try again.")
            }
            override fun onResults(results: Bundle?) {
                val transcript = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                stopAndReleaseSpeechRecognizer()
                if (transcript.isNotEmpty()) {
                    inputField?.setText(transcript)
                    submitCommand(transcript, source = "command_overlay")
                } else {
                    setStatus("Heard nothing — try again.")
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotEmpty()) setStatus("Heard: ${partial.take(40)}")
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val recIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        runCatching { sr.startListening(recIntent) }.onFailure { err ->
            stopAndReleaseSpeechRecognizer()
            setStatus("Mic error: ${err.message}")
        }
    }

    private fun stopAndReleaseSpeechRecognizer() {
        isListening = false
        micButton?.post { micButton?.text = "Speak" }
        runCatching { speechRecognizer?.stopListening() }
        runCatching { speechRecognizer?.cancel() }
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
    }

    private fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        inputField?.windowToken?.let { imm?.hideSoftInputFromWindow(it, 0) }
    }

    private fun setStatus(text: String) {
        statusView?.post { statusView?.text = text }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragAndTap(
        handle: View,
        container: View,
        params: WindowManager.LayoutParams,
        onClick: (() -> Unit)?
    ) {
        var startX = 0
        var startY = 0
        var downX = 0f
        var downY = 0f
        var dragged = false
        handle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downX = event.rawX
                    downY = event.rawY
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > px(6) || abs(dy) > px(6)) dragged = true
                    params.x = (startX - dx).toInt()
                    params.y = (startY + dy).toInt()
                    runCatching { windowManager.updateViewLayout(container, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) onClick?.invoke()
                    true
                }
                else -> false
            }
        }
    }

    fun hide() {
        lifecycleState = OverlayLifecycleState.CLOSING
        activeDispatchJob?.cancel()
        activeDispatchJob = null
        stopAndReleaseSpeechRecognizer()
        hideKeyboard()
        val view = rootView
        if (view != null) {
            runCatching { windowManager.removeView(view) }
        }
        rootView = null
        bubbleView = null
        titleView = null
        expandedPanel = null
        inputField = null
        statusView = null
        telemetryView = null
        camBadgeView = null
        gestureDebugView = null
        gestureToggleBtn = null
        sourceView = null
        micButton = null
        contextModeView = null
        quickActionRow = null
        layoutParams = null
        expanded = false
        lifecycleState = OverlayLifecycleState.IDLE
    }
}
