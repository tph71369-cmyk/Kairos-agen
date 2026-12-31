package com.kairos.agent.device

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.max
import kotlin.math.min

/**
 * Human-visible MediaProjection -> VirtualDisplay -> ImageReader (RGBA_8888) mirror.
 * - Target 720p, 5 fps cap, ring buffer of last 10 frames.
 * - Registers MediaProjection.Callback; external stop marks liveViewLost=true so UI
 *   shows a one-tap restore banner without crashing.
 * - Tracks idle timestamp and auto-stops cleanly when idle.
 */
class LiveScreenStream(private val context: Context) {

    private val analyzer = FrameAnalyzer()
    private val minFrameIntervalMs = 1000L / AgentConfig.LIVE_FRAME_TARGET_FPS.coerceAtLeast(1)

    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private val ringBuffer = ArrayDeque<Bitmap>(AgentConfig.LIVE_FRAME_RING_SIZE)
    private var lastCaptureMs = 0L
    private var lastActivityMs = 0L
    @Volatile
    private var stoppedManually = false

    private val _isLive = MutableStateFlow(false)
    val isLive: StateFlow<Boolean> = _isLive.asStateFlow()

    private val _liveViewLost = MutableStateFlow(false)
    val liveViewLost: StateFlow<Boolean> = _liveViewLost.asStateFlow()

    private val _latestFrame = MutableStateFlow<Bitmap?>(null)
    val latestFrame: StateFlow<Bitmap?> = _latestFrame.asStateFlow()

    private val _lastEvent = MutableStateFlow(PerceptionEvent.IDLE)
    val lastEvent: StateFlow<PerceptionEvent> = _lastEvent.asStateFlow()

    private val _isSecureWindow = MutableStateFlow(false)
    val isSecureWindow: StateFlow<Boolean> = _isSecureWindow.asStateFlow()

    private val _framesCaptured = MutableStateFlow(0)
    val framesCaptured: StateFlow<Int> = _framesCaptured.asStateFlow()

    private val _framesSent = MutableStateFlow(0)
    val framesSent: StateFlow<Int> = _framesSent.asStateFlow()

    var screenWidthPx: Int = context.resources.displayMetrics.widthPixels
        private set
    var screenHeightPx: Int = context.resources.displayMetrics.heightPixels
        private set

    fun touchActivity() {
        lastActivityMs = System.currentTimeMillis()
    }

    fun clearLiveViewLost() {
        _liveViewLost.value = false
    }

    fun stopIfIdle(idleMs: Long = AgentConfig.LIVE_VIEW_IDLE_STOP_MS) {
        if (!_isLive.value) return
        if (System.currentTimeMillis() - lastActivityMs >= idleMs) {
            DebugLog.info("LiveStream", "Auto-stopping idle MediaProjection mirror")
            stop(manual = true)
        }
    }

    fun start(resultCode: Int, data: Intent): Boolean {
        if (_isLive.value) return true
        val pm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            pm.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            DebugLog.error("LiveStream", "getMediaProjection failed: ${t.message}")
            _liveViewLost.value = true
            return false
        } ?: return false

        val metrics = context.resources.displayMetrics
        screenWidthPx = metrics.widthPixels
        screenHeightPx = metrics.heightPixels
        val isPortrait = screenHeightPx >= screenWidthPx
        val shortTarget = min(AgentConfig.LIVE_TARGET_WIDTH_PX, AgentConfig.LIVE_TARGET_HEIGHT_PX)
        val longTarget = max(AgentConfig.LIVE_TARGET_WIDTH_PX, AgentConfig.LIVE_TARGET_HEIGHT_PX)
        val capW = if (isPortrait) shortTarget else longTarget
        val capH = if (isPortrait) longTarget else shortTarget

        val thread = HandlerThread("KairosLiveScreen").apply { start() }
        val threadHandler = Handler(thread.looper)
        handlerThread = thread
        handler = threadHandler
        stoppedManually = false
        _liveViewLost.value = false
        lastActivityMs = System.currentTimeMillis()

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                val lostExternally = !stoppedManually
                DebugLog.warn("LiveStream", "MediaProjection onStop (lostExternally=$lostExternally)")
                if (lostExternally) {
                    _liveViewLost.value = true
                }
                stop(manual = !lostExternally)
            }
        }, threadHandler)

        return try {
            val reader = ImageReader.newInstance(capW, capH, android.graphics.PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener({ r ->
                onImageAvailable(r, capW, capH)
            }, threadHandler)

            val vd = projection.createVirtualDisplay(
                "KairosLiveMirror",
                capW,
                capH,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                threadHandler
            )

            mediaProjection = projection
            imageReader = reader
            virtualDisplay = vd
            analyzer.reset()
            _isLive.value = true
            DebugLog.info("LiveStream", "Started (${capW}x${capH} @ ${AgentConfig.LIVE_FRAME_TARGET_FPS}fps)")
            true
        } catch (t: Throwable) {
            DebugLog.error("LiveStream", "VirtualDisplay setup failed: ${t.message}")
            runCatching { projection.stop() }
            runCatching { thread.quitSafely() }
            _liveViewLost.value = true
            false
        }
    }

    private fun onImageAvailable(reader: ImageReader, width: Int, height: Int) {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            val now = System.currentTimeMillis()
            if (now - lastCaptureMs < minFrameIntervalMs) return
            lastCaptureMs = now

            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width

            val padded = Bitmap.createBitmap(
                width + rowPadding / pixelStride,
                height,
                Bitmap.Config.ARGB_8888
            )
            padded.copyPixelsFromBuffer(plane.buffer)
            val cropped = if (rowPadding > 0) {
                Bitmap.createBitmap(padded, 0, 0, width, height).also { padded.recycle() }
            } else {
                padded
            }

            synchronized(ringBuffer) {
                if (ringBuffer.size >= AgentConfig.LIVE_FRAME_RING_SIZE) {
                    val evicted = ringBuffer.removeFirst()
                    if (evicted !== _latestFrame.value && !evicted.isRecycled) {
                        evicted.recycle()
                    }
                }
                ringBuffer.addLast(cropped)
            }

            val nodeCount = AgentAccessibilityService.liveTree.value.nodes.size
            val analysis = analyzer.analyze(cropped, nodeCount, now)
            _lastEvent.value = analysis.event
            _isSecureWindow.value = analysis.event == PerceptionEvent.SECURE_WINDOW
            _latestFrame.value = cropped
            _framesCaptured.value += 1
        } catch (t: Throwable) {
            DebugLog.warn("LiveStream", "Frame error: ${t.message}")
        } finally {
            image.close()
        }
    }

    fun recordFrameSent() {
        _framesSent.value += 1
        touchActivity()
    }

    fun latestSnapshotWithMarks(highlightId: Int? = null): ByteArray? {
        val frame = _latestFrame.value ?: return null
        if (frame.isRecycled || _isSecureWindow.value) return null
        val nodes = AgentAccessibilityService.liveTree.value.nodes
        val marked = SetOfMarks.renderMarkedBitmap(
            source = frame,
            nodes = nodes,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            highlightId = highlightId
        )
        return try {
            SetOfMarks.compressJpeg(marked)
        } finally {
            marked.recycle()
        }
    }

    fun stop(manual: Boolean = true) {
        if (manual) {
            stoppedManually = true
            _liveViewLost.value = false
        }
        if (!_isLive.value && mediaProjection == null) return
        _isLive.value = false
        runCatching { imageReader?.setOnImageAvailableListener(null, null) }
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { mediaProjection?.stop() }
        runCatching { handlerThread?.quitSafely() }
        virtualDisplay = null
        imageReader = null
        mediaProjection = null
        handler = null
        handlerThread = null
        _latestFrame.value = null
        synchronized(ringBuffer) {
            ringBuffer.forEach { if (!it.isRecycled) it.recycle() }
            ringBuffer.clear()
        }
        DebugLog.info("LiveStream", "Stopped and freed frame ring buffer (manual=$manual)")
    }
}
