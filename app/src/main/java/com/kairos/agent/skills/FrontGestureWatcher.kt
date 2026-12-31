package com.kairos.agent.skills

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraUnavailableException
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import com.kairos.agent.core.DebugLog
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.ui.LiveAssistantOverlayService
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.hypot

data class HandPoint(val x: Float, val y: Float, val z: Float = 0f)

/**
 * Deterministic scissor / cut-gesture detector over the 21 MediaPipe hand landmarks.
 * - Index tip (8) and middle tip (12) extended above PIP joints (6, 10).
 * - Ring (16) and pinky (20) curled below their PIP joints (14, 18).
 * - Fires when distance(8, 12) transitions from open-V (>= 0.085) to snip (<= 0.045)
 *   within 600ms, guarded by a 2.5s cooldown.
 */
class ScissorGestureDetector(
    private val openVThreshold: Float = 0.085f,
    private val snipThreshold: Float = 0.045f,
    private val transitionWindowMs: Long = 600L,
    private val cooldownMs: Long = 2_500L
) {
    private var openVSeenAtMs: Long = 0L
    private var lastTriggerMs: Long = -cooldownMs
    @Volatile var state: String = "IDLE"
        private set

    fun onLandmarks(points: List<HandPoint>, nowMs: Long): Boolean {
        if (points.size < 21) {
            state = "IDLE"
            return false
        }
        val cooledDown = (nowMs - lastTriggerMs) >= cooldownMs
        val indexExtended = points[8].y < points[6].y
        val middleExtended = points[12].y < points[10].y
        val ringCurled = points[16].y > points[14].y
        val pinkyCurled = points[20].y > points[18].y
        if (!indexExtended || !middleExtended || !ringCurled || !pinkyCurled) {
            if (openVSeenAtMs > 0L && (nowMs - openVSeenAtMs) > transitionWindowMs) {
                openVSeenAtMs = 0L
            }
            state = if (!cooledDown) "COOLDOWN" else "IDLE"
            return false
        }
        val tipDist = hypot(points[8].x - points[12].x, points[8].y - points[12].y)
        if (tipDist >= openVThreshold) {
            openVSeenAtMs = nowMs
            state = if (!cooledDown) "COOLDOWN" else "OPEN_V"
            return false
        }
        if (openVSeenAtMs > 0L && (nowMs - openVSeenAtMs) > transitionWindowMs) {
            openVSeenAtMs = 0L
        }
        val inWindow = openVSeenAtMs > 0L && (nowMs - openVSeenAtMs) in 1L..transitionWindowMs
        if (tipDist <= snipThreshold && inWindow && cooledDown) {
            openVSeenAtMs = 0L
            lastTriggerMs = nowMs
            state = "SNIP"
            return true
        }
        state = when {
            !cooledDown -> "COOLDOWN"
            openVSeenAtMs > 0L -> "OPEN_V"
            else -> "IDLE"
        }
        return false
    }

    fun reset() {
        openVSeenAtMs = 0L
        lastTriggerMs = -cooldownMs
        state = "IDLE"
    }
}

/**
 * Single low-RAM front-camera pipeline (`320x240`, `STRATEGY_KEEP_ONLY_LATEST`, ~6 FPS)
 * combining:
 * 1. MediaPipe `HandLandmarker` (`RunningMode.LIVE_STREAM`, `numHands = 1`) scissor-cut gesture -> `frame.take_screenshot`.
 * 2. [ThreatCamMonitor] snapshot burst + JSONL threat logging + smart idle auto-close (15s).
 */
object FrontGestureWatcher {
    private const val FRAME_INTERVAL_MS = 160L // ~6 FPS throttle for 4GB RAM
    private const val STARVED_FRAME_INTERVAL_MS = 400L // throttled cadence when VideoCapture starves analyzer
    private const val STARVATION_FRAME_THRESHOLD = 60
    private const val MIN_HAND_CONFIDENCE = 0.35f
    private const val HEARTBEAT_INTERVAL_MS = 2_000L // Low-frequency poll when Always-On Guardian is enabled

    private val mainHandler = Handler(Looper.getMainLooper())
    private val gestureDetector = ScissorGestureDetector()
    private val handClassifier = HandGestureClassifier()
    private val eyeDetector = EyeGestureDetector()

    @Volatile private var running = false
    @Volatile private var alwaysOnGuardian = false
    @Volatile private var cameraFgsActive = false
    @Volatile private var videoRecordingActive = false
    @Volatile private var analyzerStarved = false
    @Volatile private var lastError: String? = null
    @Volatile private var onPipelineStopped: ((Boolean) -> Unit)? = null
    @Volatile private var onShotTriggeredCallback: (() -> Unit)? = null
    @Volatile private var appContextRef: Context? = null
    @Volatile private var lifecycleOwnerRef: LifecycleOwner? = null
    @Volatile private var lastAnalyzedMs = 0L
    @Volatile private var lastTimestampMs = 0L
    @Volatile private var lastFaceTimestampMs = 0L
    @Volatile private var lastHandCount = 0
    @Volatile private var gSnipState: String = "IDLE"
    @Volatile private var gModelErr: String = ""
    @Volatile private var gFaceErr: String = ""
    @Volatile private var gLastHandGesture: String = "none"
    @Volatile private var gLastEyeGesture: String = "none"
    private const val SNIP_DEBOUNCE_MS = 1_500L
    private val gFrames = AtomicInteger(0)
    private val gDropped = AtomicInteger(0)
    private val gHands = AtomicInteger(0)
    private val gFaces = AtomicInteger(0)
    private val gLastHandMs = AtomicLong(0L)
    private val gSnips = AtomicInteger(0)
    private val gShotOk = AtomicInteger(0)
    private val gShotErr = AtomicInteger(0)
    @Volatile private var lastShotErr: String = ""
    @Volatile private var lastSnipTriggerMs: Long = 0L

    private var cameraProvider: ProcessCameraProvider? = null
    private var executor: ExecutorService? = null
    private var handLandmarker: HandLandmarker? = null
    private var faceLandmarker: FaceLandmarker? = null
    private var threatMonitor: ThreatCamMonitor? = null

    fun isRunning(): Boolean = running

    fun isHandModelReady(): Boolean = handLandmarker != null

    fun isFaceModelReady(): Boolean = faceLandmarker != null

    fun lastErrorMessage(): String? = lastError

    fun modelError(): String = gModelErr

    fun faceModelError(): String = gFaceErr

    fun lastDetectedHandGesture(): String = gLastHandGesture

    fun lastDetectedEyeGesture(): String = gLastEyeGesture

    fun reloadGestureSettings(context: Context) {
        val cfg = GestureConfigStore.load(context)
        handClassifier.updateSettings(cfg)
        eyeDetector.updateSettings(cfg)
    }

    fun calibrateEyeGazeNeutral(context: Context): Pair<Float, Float> {
        val (nx, ny) = eyeDetector.calibrateNeutral()
        val updated = GestureConfigStore.load(context).copy(
            gazeNeutralOffsetX = nx.coerceIn(-0.4f, 0.4f),
            gazeNeutralOffsetY = ny.coerceIn(-0.4f, 0.4f)
        )
        GestureConfigStore.save(context, updated)
        eyeDetector.updateSettings(updated)
        return updated.gazeNeutralOffsetX to updated.gazeNeutralOffsetY
    }

    fun recordScreenshotResult(ok: Boolean, errDetail: String = "") {
        if (ok) {
            gShotOk.incrementAndGet()
            lastShotErr = ""
        } else {
            gShotErr.incrementAndGet()
            lastShotErr = errDetail.take(32)
        }
        pushDebugStats()
    }

    fun setVideoRecordingActive(active: Boolean) {
        videoRecordingActive = active
        if (!active) analyzerStarved = false
        pushDebugStats()
    }

    fun debugStatsLine(): String {
        val errPart = gModelErr.ifBlank { "none" }.take(40)
        val faceErrPart = gFaceErr.ifBlank { "none" }.take(32)
        val shotErrPart = if (lastShotErr.isNotBlank()) "($lastShotErr)" else ""
        return "g_frames=${gFrames.get()} g_dropped=${gDropped.get()} g_hands=${gHands.get()} g_faces=${gFaces.get()} " +
            "g_last_hand_ms=${gLastHandMs.get()} g_snips=${gSnips.get()} " +
            "g_snip_state=$gSnipState g_hand=$gLastHandGesture g_eye=$gLastEyeGesture " +
            "g_shot_ok=${gShotOk.get()} g_shot_err=${gShotErr.get()}$shotErrPart g_model_err=$errPart g_face_err=$faceErrPart"
    }

    private fun pushDebugStats() {
        LiveAssistantOverlayService.postGestureDebug(debugStatsLine())
    }

    fun markCameraForegroundServiceActive(active: Boolean) {
        cameraFgsActive = active
    }

    fun isCameraForegroundServiceActive(): Boolean = cameraFgsActive

    fun setOnPipelineStoppedListener(listener: ((Boolean) -> Unit)?) {
        onPipelineStopped = listener
    }

    fun setAlwaysOnGuardian(enabled: Boolean) {
        alwaysOnGuardian = enabled
    }

    fun armThreatBurst() {
        threatMonitor?.armManualBurst()
    }

    /** Surfaces CameraX / permission / FGS errors to both HUD overlay and DebugLog trace. */
    fun reportCameraError(detail: String) {
        val clean = detail.trim().ifEmpty { "Unknown camera error" }
        lastError = clean
        DebugLog.error("FrontGesture", clean)
        val badge = "CAM: Err · ${clean.take(28)}"
        LiveAssistantOverlayService.postCameraStatus(badge)
        LiveAssistantOverlayService.postExternalStatus("Camera error: $clean")
    }

    fun start(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        alwaysOn: Boolean = false,
        onScreenshotTriggered: () -> Unit = {}
    ): Boolean {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        onShotTriggeredCallback = onScreenshotTriggered
        if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            reportCameraError("CAMERA permission missing")
            return false
        }
        // Require a foreground service with foregroundServiceType="camera" when running outside an active Activity.
        if (lifecycleOwner !is Activity && !cameraFgsActive) {
            reportCameraError("camera foreground service required outside Activity")
            return false
        }
        lastError = null
        alwaysOnGuardian = alwaysOn
        if (running) {
            pushDebugStats()
            return true
        }
        running = true
        reloadGestureSettings(appCtx)
        gestureDetector.reset()
        handClassifier.reset()
        eyeDetector.reset()
        lifecycleOwnerRef = lifecycleOwner
        analyzerStarved = false
        gFrames.set(0)
        gDropped.set(0)
        gHands.set(0)
        gFaces.set(0)
        gLastHandMs.set(0L)
        gSnips.set(0)
        gShotOk.set(0)
        gShotErr.set(0)
        lastShotErr = ""
        lastSnipTriggerMs = 0L
        gSnipState = "IDLE"
        gModelErr = ""
        gFaceErr = ""
        gLastHandGesture = "none"
        gLastEyeGesture = "none"
        threatMonitor = ThreatCamMonitor(appCtx).apply { resetSession() }
        lastAnalyzedMs = 0L
        lastTimestampMs = 0L
        lastFaceTimestampMs = 0L
        lastHandCount = 0
        initHandLandmarker(appCtx)
        initFaceLandmarker(appCtx)
        if (handLandmarker == null) {
            gSnipState = "NO_MODEL"
        }
        pushDebugStats()

        val camExec = executor ?: Executors.newSingleThreadExecutor().also { executor = it }
        val providerFuture = ProcessCameraProvider.getInstance(appCtx)
        providerFuture.addListener({
            if (!running) return@addListener
            try {
                val provider = providerFuture.get()
                cameraProvider = provider
                bindImageAnalysis(provider, appCtx, lifecycleOwner, camExec, Size(320, 240), onScreenshotTriggered)
                val label = if (handLandmarker != null) "CAM: Guard" else "CAM: Guard (no model)"
                LiveAssistantOverlayService.postCameraStatus(label)
                DebugLog.info("FrontGesture", "Started single front CameraX pipeline (320x240, ~6 FPS, fgs=$cameraFgsActive)")
            } catch (err: CameraUnavailableException) {
                reportCameraError("CameraUnavailableException (reason=${err.reason}): ${err.message ?: "front camera busy/unavailable"}")
                stop(preserveErrorStatus = true)
            } catch (err: IllegalArgumentException) {
                reportCameraError("IllegalArgumentException (bind failed): ${err.message ?: "invalid selector/use-case"}")
                stop(preserveErrorStatus = true)
            } catch (err: SecurityException) {
                reportCameraError("SecurityException (CAMERA denied): ${err.message ?: "missing permission"}")
                stop(preserveErrorStatus = true)
            } catch (err: Throwable) {
                val unwrapped = err.cause ?: err
                reportCameraError("${unwrapped::class.simpleName}: ${unwrapped.message ?: "CameraX bind failed"}")
                stop(preserveErrorStatus = true)
            }
        }, ContextCompat.getMainExecutor(appCtx))
        return true
    }

    fun stop(preserveErrorStatus: Boolean = false) {
        val wasRunning = running
        running = false
        mainHandler.post {
            runCatching { cameraProvider?.unbindAll() }
            cameraProvider = null
            if (!preserveErrorStatus) {
                LiveAssistantOverlayService.postCameraStatus("CAM: Idle")
            }
        }
        runCatching { handLandmarker?.close() }
        handLandmarker = null
        runCatching { faceLandmarker?.close() }
        faceLandmarker = null
        threatMonitor = null
        executor?.shutdown()
        executor = null
        lifecycleOwnerRef = null
        onShotTriggeredCallback = null
        analyzerStarved = false
        gestureDetector.reset()
        handClassifier.reset()
        eyeDetector.reset()
        gSnipState = "IDLE"
        pushDebugStats()
        DebugLog.info("FrontGesture", "Camera pipeline released cleanly (preserveError=$preserveErrorStatus)")
        if (wasRunning) {
            onPipelineStopped?.invoke(preserveErrorStatus)
        }
    }

    private fun bindImageAnalysis(
        provider: ProcessCameraProvider,
        appCtx: Context,
        lifecycleOwner: LifecycleOwner,
        camExec: ExecutorService,
        targetSize: Size,
        onScreenshotTriggered: () -> Unit
    ) {
        val resSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(targetSize, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            )
            .build()
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(resSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(camExec) { imageProxy ->
            processFrame(appCtx, imageProxy, onScreenshotTriggered)
        }
        provider.unbindAll()
        provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
    }

    /** Executes the exact same screenshot action path as voice/command `"take screenshot"`. */
    fun executeTakeScreenshotPath(source: String = "scissor_snip"): Pair<Boolean, String> {
        val a11y = AgentAccessibilityService.instance
        val ok = a11y?.takeGlobalScreenshot() == true
        val msg = when {
            a11y == null -> {
                recordScreenshotResult(false, "a11y_off")
                "Enable Accessibility Service to capture screenshots."
            }
            ok -> "Screenshot requested (#${gShotOk.get().coerceAtLeast(1)})"
            else -> {
                recordScreenshotResult(false, "dispatch_failed")
                "Screenshot failed."
            }
        }
        LiveAssistantOverlayService.postExternalStatus(msg)
        DebugLog.info("FrontGesture", "$source -> frame.take_screenshot ok=$ok msg=\"$msg\" (${debugStatsLine()})")
        return ok to msg
    }

    private fun initHandLandmarker(context: Context) {
        if (handLandmarker != null) return
        val modelAsset = when {
            assetExists(context, "hand_landmarker.task") -> "hand_landmarker.task"
            assetExists(context, "models/hand_landmarker.task") -> "models/hand_landmarker.task"
            else -> null
        }
        val localModel = File(context.filesDir, "models/hand_landmarker.task").takeIf { it.exists() }
        if (modelAsset == null && localModel == null) {
            gModelErr = "asset_missing"
            gSnipState = "NO_MODEL"
            DebugLog.warn("FrontGesture", "g_model_err=asset_missing (hand_landmarker.task not in assets/ or filesDir); voice frame.take_screenshot remains active")
            pushDebugStats()
            return
        }
        runCatching {
            val baseOptions = BaseOptions.builder()
                .setDelegate(Delegate.CPU)
                .apply {
                    if (modelAsset != null) setModelAssetPath(modelAsset)
                    else setModelAssetPath(localModel!!.absolutePath)
                }
                .build()
            val gestureCfg = GestureConfigStore.load(context)
            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(2)
                .setMinHandDetectionConfidence(gestureCfg.handMinConfidence.coerceAtLeast(MIN_HAND_CONFIDENCE))
                .setResultListener { result: HandLandmarkerResult, _ ->
                    handleLandmarkResult(result)
                }
                .setErrorListener { err ->
                    gModelErr = "${err::class.simpleName}:${err.message?.take(32).orEmpty()}"
                    DebugLog.warn("FrontGesture", "HandLandmarker runtime error g_model_err=$gModelErr")
                    pushDebugStats()
                }
                .build()
            handLandmarker = HandLandmarker.createFromOptions(context, options)
            gModelErr = ""
            DebugLog.info("FrontGesture", "HandLandmarker loaded (Delegate.CPU, numHands=2, source=${modelAsset ?: localModel?.name})")
        }.onFailure { err ->
            gModelErr = "${err::class.simpleName}:${err.message?.take(32).orEmpty()}"
            gSnipState = "NO_MODEL"
            DebugLog.warn("FrontGesture", "HandLandmarker init failed g_model_err=$gModelErr (voice frame.take_screenshot unaffected)")
            pushDebugStats()
        }
    }

    private fun initFaceLandmarker(context: Context) {
        if (faceLandmarker != null) return
        val modelAsset = when {
            assetExists(context, "face_landmarker.task") -> "face_landmarker.task"
            assetExists(context, "models/face_landmarker.task") -> "models/face_landmarker.task"
            else -> null
        }
        val localModel = File(context.filesDir, "models/face_landmarker.task").takeIf { it.exists() }
        if (modelAsset == null && localModel == null) {
            gFaceErr = "asset_missing"
            DebugLog.warn("FrontGesture", "g_face_err=asset_missing (face_landmarker.task not found; eye gestures disabled)")
            pushDebugStats()
            return
        }
        runCatching {
            val baseOptions = BaseOptions.builder()
                .setDelegate(Delegate.CPU)
                .apply {
                    if (modelAsset != null) setModelAssetPath(modelAsset)
                    else setModelAssetPath(localModel!!.absolutePath)
                }
                .build()
            val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumFaces(1)
                .setOutputFaceBlendshapes(true)
                .setResultListener { result: FaceLandmarkerResult, _ ->
                    handleFaceResult(result)
                }
                .setErrorListener { err ->
                    gFaceErr = "${err::class.simpleName}:${err.message?.take(32).orEmpty()}"
                    DebugLog.warn("FrontGesture", "FaceLandmarker runtime error g_face_err=$gFaceErr")
                    pushDebugStats()
                }
                .build()
            faceLandmarker = FaceLandmarker.createFromOptions(context, options)
            gFaceErr = ""
            DebugLog.info("FrontGesture", "FaceLandmarker loaded (Delegate.CPU, blendshapes=true, source=${modelAsset ?: localModel?.name})")
        }.onFailure { err ->
            gFaceErr = "${err::class.simpleName}:${err.message?.take(32).orEmpty()}"
            DebugLog.warn("FrontGesture", "FaceLandmarker init failed g_face_err=$gFaceErr")
            pushDebugStats()
        }
    }

    private fun assetExists(context: Context, path: String): Boolean = runCatching {
        context.assets.open(path).use { true }
    }.getOrDefault(false)

    private fun handleLandmarkResult(result: HandLandmarkerResult) {
        val hands = result.landmarks()
        lastHandCount = hands.size
        gHands.set(hands.size)
        val first = hands.firstOrNull()
        if (first == null) {
            gSnipState = "IDLE"
            handClassifier.processHands(emptyList(), SystemClock.uptimeMillis())
            pushDebugStats()
            return
        }
        val nowUptime = SystemClock.uptimeMillis()
        gLastHandMs.set(nowUptime)
        threatMonitor?.markActivity()
        StudySessionManager.markUserActivity()

        val allHands = hands.map { hand -> hand.map { HandPoint(it.x(), it.y(), it.z()) } }
        val appCtx = appContextRef
        val cfg = appCtx?.let { GestureConfigStore.load(it) } ?: GestureSettings()

        // 1. Existing scissor-cut gesture check (respecting toggle)
        val snipEnabled = HandGestureType.SCISSOR in cfg.enabledHandGestures && cfg.handGesturesEnabled
        val triggeredScissor = if (snipEnabled) gestureDetector.onLandmarks(allHands[0], nowUptime) else false
        gSnipState = if (snipEnabled) gestureDetector.state else "OFF"
        val snipDebounceMs = maxOf(SNIP_DEBOUNCE_MS, cfg.gestureCooldownMs)
        if (triggeredScissor && (nowUptime - lastSnipTriggerMs) >= snipDebounceMs) {
            lastSnipTriggerMs = nowUptime
            gSnips.incrementAndGet()
            gLastHandGesture = HandGestureType.SCISSOR.name
            val (_, msg) = executeTakeScreenshotPath(source = "scissor_snip")
            appCtx?.let { ctx ->
                mainHandler.post { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show() }
            }
            onShotTriggeredCallback?.invoke()
            pushDebugStats()
            return
        }

        // 2. Full 10-gesture hand classifier (Open Palm, V Sign, Pinch, Fist, Thumbs Up/Down, Pointing, Swipes, Both Hands)
        val gesture = handClassifier.processHands(allHands, nowUptime)
        if (gesture != null && appCtx != null) {
            gLastHandGesture = gesture.name
            DebugLog.info("FrontGesture", "Hand gesture triggered: ${gesture.name}")
            UnifiedActionDispatcher.dispatchHandGesture(appCtx, gesture)
            if (gesture == HandGestureType.PINCH) {
                onShotTriggeredCallback?.invoke()
            }
        }
        pushDebugStats()
    }

    private fun handleFaceResult(result: FaceLandmarkerResult) {
        val blendOpt = result.faceBlendshapes()
        if (!blendOpt.isPresent || blendOpt.get().isEmpty()) {
            gFaces.set(0)
            return
        }
        gFaces.set(blendOpt.get().size)
        val appCtx = appContextRef
        val scores = mutableMapOf<String, Float>()
        blendOpt.get()[0].forEach { cat ->
            scores[cat.categoryName()] = cat.score()
        }

        // Derive lightweight head pitch/yaw/roll & face width ratio directly from MediaPipe face landmarks
        var headPitch = 0f
        var headYaw = 0f
        var headRollDeg = 0f
        var faceWidthRatio = 0f
        val lmList = result.faceLandmarks().firstOrNull()
        if (lmList != null && lmList.size > 263) {
            val nose = lmList[1]
            val leftEye = lmList[33]
            val rightEye = lmList[263]
            val eyeMidX = (leftEye.x() + rightEye.x()) * 0.5f
            val eyeMidY = (leftEye.y() + rightEye.y()) * 0.5f
            val dx = rightEye.x() - leftEye.x()
            val dy = rightEye.y() - leftEye.y()
            faceWidthRatio = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat() * 1.6f
            headRollDeg = Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble())).toFloat()
            headYaw = (nose.x() - eyeMidX)
            headPitch = (nose.y() - eyeMidY) - 0.06f
        }

        if (appCtx != null) {
            StudyWellnessEngine.onFaceDetected(appCtx, faceWidthRatio)
        }

        val sample = EyeBlendshapeSample(
            blinkLeft = scores["eyeBlinkLeft"] ?: 0f,
            blinkRight = scores["eyeBlinkRight"] ?: 0f,
            lookInLeft = scores["eyeLookInLeft"] ?: 0f,
            lookOutLeft = scores["eyeLookOutLeft"] ?: 0f,
            lookInRight = scores["eyeLookInRight"] ?: 0f,
            lookOutRight = scores["eyeLookOutRight"] ?: 0f,
            lookUpLeft = scores["eyeLookUpLeft"] ?: 0f,
            lookUpRight = scores["eyeLookUpRight"] ?: 0f,
            lookDownLeft = scores["eyeLookDownLeft"] ?: 0f,
            lookDownRight = scores["eyeLookDownRight"] ?: 0f,
            browInnerUp = scores["browInnerUp"] ?: 0f,
            browOuterUpLeft = scores["browOuterUpLeft"] ?: 0f,
            browOuterUpRight = scores["browOuterUpRight"] ?: 0f,
            jawOpen = scores["jawOpen"] ?: 0f,
            headPitchNorm = headPitch,
            headYawNorm = headYaw,
            headRollDeg = headRollDeg
        )
        val nowUptime = SystemClock.uptimeMillis()
        val eyeGesture = eyeDetector.processSample(sample, nowUptime) ?: return
        gLastEyeGesture = eyeGesture.name
        if (appCtx == null) return
        DebugLog.info("FrontGesture", "Eye/Head gesture triggered: ${eyeGesture.name}")
        UnifiedActionDispatcher.dispatchEyeGesture(appCtx, eyeGesture)
        pushDebugStats()
    }

    private fun processFrame(
        context: Context,
        proxy: ImageProxy,
        onScreenshotTriggered: () -> Unit
    ) {
        val nowWall = System.currentTimeMillis()
        val minGap = if (analyzerStarved) STARVED_FRAME_INTERVAL_MS else FRAME_INTERVAL_MS
        if (nowWall - lastAnalyzedMs < minGap) {
            gDropped.incrementAndGet()
            proxy.close()
            return
        }
        lastAnalyzedMs = nowWall
        try {
            val yPlane = proxy.planes.firstOrNull() ?: return
            val yBuf = yPlane.buffer
            val luma = ByteArray(yBuf.remaining())
            yBuf.get(luma)
            val frames = gFrames.incrementAndGet()

            // Guard against VideoCapture starving the MediaPipe analyzer silently.
            if (videoRecordingActive && gHands.get() == 0 && frames >= STARVATION_FRAME_THRESHOLD && !analyzerStarved) {
                analyzerStarved = true
                DebugLog.warn("FrontGesture", "recording_starved_analyzer (${debugStatsLine()}) — throttling to 160x120 / ${STARVED_FRAME_INTERVAL_MS}ms")
                val provider = cameraProvider
                val owner = lifecycleOwnerRef
                val camExec = executor
                val appCtx = appContextRef
                if (provider != null && owner != null && camExec != null && appCtx != null) {
                    mainHandler.post {
                        if (running) {
                            runCatching {
                                bindImageAnalysis(provider, appCtx, owner, camExec, Size(160, 120), onScreenshotTriggered)
                            }.onFailure { err ->
                                DebugLog.warn("FrontGesture", "recording_starved_analyzer rebind failed: ${err.message}")
                            }
                        }
                    }
                }
            }

            var cachedBmp: Bitmap? = null
            fun getBmp(): Bitmap? {
                if (cachedBmp == null) cachedBmp = yuvProxyToBitmap(proxy)
                return cachedBmp
            }

            // 1. Feed MediaPipe HandLandmarker + FaceLandmarker with rotation degrees and strictly monotonic timestamps.
            // Do NOT recycle cachedBmp synchronously because detectAsync consumes it asynchronously.
            val rotationDeg = proxy.imageInfo.rotationDegrees
            if (handLandmarker != null || faceLandmarker != null) {
                getBmp()?.let { bmp ->
                    val mpImg = BitmapImageBuilder(bmp).build()
                    val imgOpts = ImageProcessingOptions.builder()
                        .setRotationDegrees(rotationDeg)
                        .build()
                    val nowUptime = SystemClock.uptimeMillis()
                    handLandmarker?.let { lm ->
                        val monotonicTs = maxOf(nowUptime, lastTimestampMs + 1L)
                        lastTimestampMs = monotonicTs
                        lm.detectAsync(mpImg, imgOpts, monotonicTs)
                    }
                    faceLandmarker?.let { flm ->
                        val faceTs = maxOf(nowUptime, lastFaceTimestampMs + 1L)
                        lastFaceTimestampMs = faceTs
                        flm.detectAsync(mpImg, imgOpts, faceTs)
                    }
                }
            }

            // 1b. Feed StudyCoachMonitor (throttled every ~2.5s; paused while VideoCapture records).
            getBmp()?.let { bmp ->
                StudyCoachMonitor.onCameraFrame(
                    context = context,
                    bitmap = bmp,
                    rotationDeg = rotationDeg,
                    isRecording = videoRecordingActive,
                    nowMs = nowWall
                )
            }

            // 2. Feed ThreatCamMonitor inside the SAME single camera session without blocking HandLandmarker.
            val monitor = threatMonitor
            if (monitor != null) {
                val burstDone = monitor.onFrame(
                    luma = luma,
                    width = proxy.width,
                    height = proxy.height,
                    bitmapProvider = ::getBmp,
                    detectedHands = lastHandCount,
                    nowMs = nowWall
                )
                if (burstDone && running) {
                    val label = if (handLandmarker != null) "CAM: Guard" else "CAM: Guard (no model)"
                    LiveAssistantOverlayService.postCameraStatus(label)
                }
                // Only auto-close on idle when Always-On Guardian is OFF (never kill gesture guard mid-burst).
                if (!alwaysOnGuardian && handLandmarker == null && monitor.shouldAutoClose(nowWall)) {
                    DebugLog.info("FrontGesture", "Auto-closing camera after idle (no hand model)")
                    stop()
                }
            }
            pushDebugStats()
        } catch (t: Throwable) {
            DebugLog.warn("FrontGesture", "Frame error: ${t.message}")
        } finally {
            proxy.close()
        }
    }

    private fun yuvProxyToBitmap(proxy: ImageProxy): Bitmap? = runCatching {
        if (proxy.format != ImageFormat.YUV_420_888 || proxy.planes.size < 3) return null
        val yBuf = proxy.planes[0].buffer.duplicate().apply { rewind() }
        val uBuf = proxy.planes[1].buffer.duplicate().apply { rewind() }
        val vBuf = proxy.planes[2].buffer.duplicate().apply { rewind() }
        val ySize = yBuf.remaining()
        val uSize = uBuf.remaining()
        val vSize = vBuf.remaining()
        val nv21 = ByteArray(ySize + uSize + vSize)
        yBuf.get(nv21, 0, ySize)
        vBuf.get(nv21, ySize, vSize)
        uBuf.get(nv21, ySize + vSize, uSize)
        val yuv = YuvImage(nv21, ImageFormat.NV21, proxy.width, proxy.height, null)
        val out = ByteArrayOutputStream()
        yuv.compressToJpeg(Rect(0, 0, proxy.width, proxy.height), 72, out)
        val bytes = out.toByteArray()
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }.getOrNull()
}
