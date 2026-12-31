package com.kairos.agent.device

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.kairos.agent.core.DebugLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Draggable ~160 dp floating overlay bubble showing the live screen mirror,
 * current step status, and an instant STOP button while another app is in front.
 */
class OverlayController(
    private val context: Context,
    private val onStopClicked: () -> Unit,
    private val onMicClicked: (() -> Unit)? = null
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var rootView: LinearLayout? = null
    private var mirrorView: ImageView? = null
    private var statusView: TextView? = null

    private val _isShowing = MutableStateFlow(false)
    val isShowing: StateFlow<Boolean> = _isShowing.asStateFlow()

    @SuppressLint("ClickableViewAccessibility")
    fun show(initialStep: String = "Live mirror"): Boolean {
        if (_isShowing.value) return true
        if (!Settings.canDrawOverlays(context)) {
            DebugLog.warn("Overlay", "SYSTEM_ALERT_WINDOW not granted")
            return false
        }

        val density = context.resources.displayMetrics.density
        val bubbleWidthPx = (160 * density).toInt()
        val pad = (8 * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6070C10"))
                cornerRadius = 16 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#8822D3EE"))
            }
        }

        val mirror = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                bubbleWidthPx - pad * 2,
                (100 * density).toInt()
            )
        }

        val stepText = TextView(context).apply {
            text = initialStep
            setTextColor(Color.parseColor("#EBF4F7"))
            textSize = 11f
            maxLines = 2
            setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
        }

        val stopBtn = Button(context).apply {
            text = "STOP"
            setTextColor(Color.parseColor("#2B0608"))
            textSize = 12f
            isAllCaps = true
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F87171"))
                cornerRadius = 10 * density
            }
            minimumHeight = (48 * density).toInt()
            setOnClickListener {
                onStopClicked()
                hide()
            }
        }

        container.addView(mirror)
        container.addView(stepText)
        container.addView(stopBtn)

        val params = createOverlayParams(bubbleWidthPx, density, yOffsetDp = 120)
        attachDragListener(container, params)

        return runCatching {
            windowManager.addView(container, params)
            rootView = container
            mirrorView = mirror
            statusView = stepText
            _isShowing.value = true
            DebugLog.info("Overlay", "Floating mirror bubble shown")
            true
        }.getOrElse {
            DebugLog.error("Overlay", "Failed to show overlay: ${it.message}")
            false
        }
    }

    /**
     * Compact draggable Voice / Stop pill usable over any app without switching back to Kairos.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun showVoiceBubble(initialText: String = "Kairos"): Boolean {
        if (!Settings.canDrawOverlays(context)) {
            DebugLog.warn("Overlay", "SYSTEM_ALERT_WINDOW not granted for voice bubble")
            return false
        }
        if (_isShowing.value) hide()

        val density = context.resources.displayMetrics.density
        val pad = (6 * density).toInt()
        val gap = (6 * density).toInt()
        val touchMin = (48 * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EB070C10"))
                cornerRadius = 28 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#AA22D3EE"))
            }
        }

        val label = TextView(context).apply {
            text = initialText
            setTextColor(Color.parseColor("#EBF4F7"))
            textSize = 11f
            maxLines = 1
            setPadding(pad, 0, pad, 0)
        }

        val micBtn = Button(context).apply {
            text = "MIC"
            setTextColor(Color.parseColor("#04231D"))
            textSize = 11f
            isAllCaps = true
            minimumWidth = touchMin
            minimumHeight = touchMin
            setPadding((10 * density).toInt(), 0, (10 * density).toInt(), 0)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2DD4BF"))
                cornerRadius = 22 * density
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                touchMin
            ).apply { rightMargin = gap }
            setOnClickListener {
                onMicClicked?.invoke()
            }
        }

        val stopBtn = Button(context).apply {
            text = "STOP"
            setTextColor(Color.parseColor("#2B0608"))
            textSize = 11f
            isAllCaps = true
            minimumWidth = touchMin
            minimumHeight = touchMin
            setPadding((10 * density).toInt(), 0, (10 * density).toInt(), 0)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F87171"))
                cornerRadius = 22 * density
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                touchMin
            )
            setOnClickListener {
                onStopClicked()
            }
        }

        container.addView(label)
        container.addView(micBtn)
        container.addView(stopBtn)

        val params = createOverlayParams(WindowManager.LayoutParams.WRAP_CONTENT, density, yOffsetDp = 180)
        attachDragListener(container, params)

        return runCatching {
            windowManager.addView(container, params)
            rootView = container
            mirrorView = null
            statusView = label
            _isShowing.value = true
            DebugLog.info("Overlay", "Floating voice pill shown")
            true
        }.getOrElse {
            DebugLog.error("Overlay", "Failed to show voice bubble: ${it.message}")
            false
        }
    }

    private fun createOverlayParams(widthPx: Int, density: Float, yOffsetDp: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            widthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (12 * density).toInt()
            y = (yOffsetDp * density).toInt()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragListener(container: View, params: WindowManager.LayoutParams) {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        container.setOnTouchListener { _: View, event: MotionEvent ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = (startX - (event.rawX - touchX)).toInt()
                    params.y = (startY + (event.rawY - touchY)).toInt()
                    runCatching { windowManager.updateViewLayout(container, params) }
                    true
                }
                else -> false
            }
        }
    }

    fun updateFrame(bitmap: Bitmap?) {
        if (!_isShowing.value || bitmap == null || bitmap.isRecycled) return
        mirrorView?.post {
            if (!bitmap.isRecycled) mirrorView?.setImageBitmap(bitmap)
        }
    }

    fun updateStep(text: String) {
        if (!_isShowing.value) return
        statusView?.post { statusView?.text = text }
    }

    fun hide() {
        val view = rootView ?: return
        runCatching { windowManager.removeView(view) }
        rootView = null
        mirrorView = null
        statusView = null
        _isShowing.value = false
        DebugLog.info("Overlay", "Floating bubble hidden")
    }
}
