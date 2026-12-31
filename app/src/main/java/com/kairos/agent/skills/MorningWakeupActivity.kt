package com.kairos.agent.skills

import android.Manifest
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.kairos.agent.KairosApplication
import com.kairos.agent.core.DebugLog
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherBgPrimary
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherOnAccent
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherSurface
import com.kairos.agent.ui.theme.AetherSurfaceElevated
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import com.kairos.agent.ui.theme.AetherWarning
import com.kairos.agent.ui.theme.KairosTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Schedules the daily ADHD morning wake-up checker alarm via `AlarmManager.setExactAndAllowWhileIdle`
 * (gracefully falling back to `setAndAllowWhileIdle` if exact-alarm permission is not granted).
 */
object MorningWakeupScheduler {
    private const val REQUEST_CODE_WAKEUP = 5500
    const val DEFAULT_HOUR = 5
    const val DEFAULT_MINUTE = 0
    const val PREFS_NAME = "kairos_wakeup"
    const val KEY_LUMINANCE_THRESHOLD = "luminance_threshold"
    const val DEFAULT_LUMINANCE_THRESHOLD = 95.0

    fun getLuminanceThreshold(context: Context): Double =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getFloat(KEY_LUMINANCE_THRESHOLD, DEFAULT_LUMINANCE_THRESHOLD.toFloat())
            .toDouble()

    fun setLuminanceThreshold(context: Context, threshold: Double) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_LUMINANCE_THRESHOLD, threshold.coerceIn(30.0, 220.0).toFloat())
            .apply()
    }

    fun scheduleDaily(
        context: Context,
        hour: Int = DEFAULT_HOUR,
        minute: Int = DEFAULT_MINUTE
    ): Long {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, MorningWakeupReceiver::class.java)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_WAKEUP,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val target = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
            set(Calendar.MINUTE, minute.coerceIn(0, 59))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 1_000L) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        val triggerAtMs = target.timeInMillis

        val canScheduleExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }

        if (canScheduleExact) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
        } else {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
        }
        DebugLog.info(
            "Wakeup",
            "Scheduled morning wake-up for %02d:%02d (exact=%s)".format(hour, minute, canScheduleExact)
        )
        return triggerAtMs
    }

    fun launchNow(context: Context) {
        val intent = Intent(context, MorningWakeupActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        context.startActivity(intent)
    }
}

class MorningWakeupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        DebugLog.info("Wakeup", "Morning wake-up alarm fired — activating Morning Focus")
        val plan = TomorrowPlanStore.load(context)
        // Re-arm for tomorrow using user's configured wake time
        MorningWakeupScheduler.scheduleDaily(context, plan.wakeAlarmHour, plan.wakeAlarmMinute)
        // Trigger Morning Focus via central coordinator (deduplicated)
        ProtocolExecutor.executeMorningFocus(context, triggerSource = "kairos_alarm")
        MorningWakeupScheduler.launchNow(context)
    }
}

/**
 * Full-screen lock-screen ADHD wake-up checker:
 * - Plays looping alarm audio on `USAGE_ALARM`.
 * - Displays checklist: 1. Turn on room light, 2. Show face to camera, 3. Drink water.
 * - Low-RAM CameraX loop: analyzes 1 low-res frame every 2.5 seconds (NOT high-FPS video).
 *   - Light check: average Y-plane luminance (`ImageProxy.planes[0]`) > configurable threshold.
 *   - Presence check: offline ML Kit Face Detection (`PERFORMANCE_MODE_FAST`).
 * - Dismisses alarm and triggers `morning_brief()` ONLY when both light + presence pass.
 */
class MorningWakeupActivity : ComponentActivity() {

    private var mediaPlayer: MediaPlayer? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraExecutor: ExecutorService? = null
    private var faceDetector: FaceDetector? = null
    private val lastFrameAnalyzedMs = AtomicLong(0L)
    private val dismissed = AtomicBoolean(false)

    companion object {
        private const val ANALYZE_INTERVAL_MS = 2_500L

        /** Pure helper computing average luma (0..255) from a Y-plane byte array or buffer. */
        internal fun computeAverageLuminance(imageProxy: ImageProxy): Double {
            val plane = imageProxy.planes[0]
            val buffer = plane.buffer.duplicate()
            buffer.rewind()
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val width = imageProxy.width
            val height = imageProxy.height
            var sum = 0L
            var count = 0L

            var y = 0
            while (y < height) {
                var x = 0
                val rowOffset = y * rowStride
                while (x < width) {
                    val idx = rowOffset + x * pixelStride
                    if (idx < buffer.limit()) {
                        sum += buffer.get(idx).toInt() and 0xFF
                        count++
                    }
                    x += 4
                }
                y += 4
            }
            return if (count > 0L) sum.toDouble() / count.toDouble() else 0.0
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        configureLockScreenFlags()
        startAlarmAudio()

        val threshold = MorningWakeupScheduler.getLuminanceThreshold(this)

        setContent {
            KairosTheme {
                var hasCameraPermission by remember {
                    mutableStateOf(
                        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                            PackageManager.PERMISSION_GRANTED
                    )
                }
                var luminance by remember { mutableDoubleStateOf(0.0) }
                var lightOk by remember { mutableStateOf(false) }
                var faceOk by remember { mutableStateOf(false) }
                var statusText by remember { mutableStateOf("Waiting for room light and face check…") }

                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { granted ->
                    hasCameraPermission = granted
                    statusText = if (granted) {
                        "Checking room light & face every 2.5s…"
                    } else {
                        "Camera permission required for wake-up check."
                    }
                }

                LaunchedEffect(hasCameraPermission) {
                    if (hasCameraPermission) {
                        startLowRamCameraLoop(
                            threshold = threshold,
                            onSample = { luma, isLight, isFace ->
                                runOnUiThread {
                                    luminance = luma
                                    if (isLight) lightOk = true
                                    if (isFace) faceOk = true
                                    statusText = when {
                                        lightOk && faceOk -> "Checks passed! Starting morning brief…"
                                        !lightOk && !faceOk -> "Turn on the room light and face the tablet."
                                        !lightOk -> "Face seen — turn on the room light (luma ${luma.toInt()}/${threshold.toInt()})."
                                        else -> "Room light OK — look directly at the camera."
                                    }
                                    if (lightOk && faceOk) {
                                        completeAndTriggerMorningBrief()
                                    }
                                }
                            }
                        )
                    } else {
                        permissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                }

                DisposableEffect(Unit) {
                    onDispose { releaseResources() }
                }

                val tomorrowPlan = remember { TomorrowPlanStore.load(this@MorningWakeupActivity) }
                WakeupScreen(
                    luminance = luminance,
                    threshold = threshold,
                    lightOk = lightOk,
                    faceOk = faceOk,
                    hasCameraPermission = hasCameraPermission,
                    statusText = statusText,
                    firstTaskLabel = tomorrowPlan.firstImportantTask()?.title.orEmpty(),
                    onStartStudyingNow = { completeAndTriggerMorningBrief() },
                    onRequestCamera = { permissionLauncher.launch(Manifest.permission.CAMERA) }
                )
            }
        }
    }

    private fun configureLockScreenFlags() {
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        km?.requestDismissKeyguard(this, null)
    }

    private fun startAlarmAudio() {
        if (mediaPlayer != null) return
        runCatching {
            val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@MorningWakeupActivity, alarmUri)
                isLooping = true
                prepare()
                start()
            }
        }.onFailure { err ->
            DebugLog.warn("Wakeup", "Alarm audio failed: ${err.message}")
        }
    }

    @OptIn(ExperimentalGetImage::class)
    private fun startLowRamCameraLoop(
        threshold: Double,
        onSample: (luminance: Double, lightOk: Boolean, faceOk: Boolean) -> Unit
    ) {
        if (cameraExecutor == null) {
            cameraExecutor = Executors.newSingleThreadExecutor()
        }
        if (faceDetector == null) {
            val opts = FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
                .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
                .setMinFaceSize(0.18f)
                .build()
            faceDetector = FaceDetection.getClient(opts)
        }

        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = runCatching { providerFuture.get() }.getOrNull() ?: return@addListener
            cameraProvider = provider
            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(320, 240),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            analysis.setAnalyzer(cameraExecutor!!) { imageProxy ->
                val now = System.currentTimeMillis()
                val prev = lastFrameAnalyzedMs.get()
                if (dismissed.get() || now - prev < ANALYZE_INTERVAL_MS) {
                    imageProxy.close()
                    return@setAnalyzer
                }
                if (!lastFrameAnalyzedMs.compareAndSet(prev, now)) {
                    imageProxy.close()
                    return@setAnalyzer
                }

                val luma = computeAverageLuminance(imageProxy)
                val isBright = luma >= threshold
                val mediaImg = imageProxy.image
                val detector = faceDetector
                if (mediaImg == null || detector == null) {
                    onSample(luma, isBright, false)
                    imageProxy.close()
                    return@setAnalyzer
                }

                val inputImage = InputImage.fromMediaImage(mediaImg, imageProxy.imageInfo.rotationDegrees)
                detector.process(inputImage)
                    .addOnSuccessListener { faces ->
                        onSample(luma, isBright, faces.isNotEmpty())
                    }
                    .addOnFailureListener { err ->
                        DebugLog.warn("Wakeup", "Face detection failed: ${err.message}")
                        onSample(luma, isBright, false)
                    }
                    .addOnCompleteListener {
                        imageProxy.close()
                    }
            }

            runCatching {
                provider.unbindAll()
                val selector = if (provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }
                provider.bindToLifecycle(this, selector, analysis)
                DebugLog.info("Wakeup", "Low-RAM CameraX loop bound (2.5s cadence)")
            }.onFailure { err ->
                DebugLog.warn("Wakeup", "CameraX bind failed: ${err.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun completeAndTriggerMorningBrief() {
        if (!dismissed.compareAndSet(false, true)) return
        DebugLog.info("Wakeup", "Light + face verified — stopping alarm and running morning_brief")
        releaseResources()
        val app = application as? KairosApplication
        if (app != null) {
            lifecycleScope.launch {
                val settings = app.container.preferencesRepository.settings.first()
                MorningBriefSkill(
                    context = applicationContext,
                    ttsChain = app.container.voiceCoordinator.ttsChain
                ).runBrief(settings = settings, autoPlayFocusMusic = true, speakResult = true)
                finish()
            }
        } else {
            finish()
        }
    }

    private fun releaseResources() {
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        runCatching { cameraProvider?.unbindAll() }
        cameraProvider = null
        runCatching { faceDetector?.close() }
        faceDetector = null
        runCatching { cameraExecutor?.shutdownNow() }
        cameraExecutor = null
    }

    override fun onDestroy() {
        releaseResources()
        super.onDestroy()
    }
}

@Composable
private fun WakeupScreen(
    luminance: Double,
    threshold: Double,
    lightOk: Boolean,
    faceOk: Boolean,
    hasCameraPermission: Boolean,
    statusText: String,
    firstTaskLabel: String = "",
    onStartStudyingNow: () -> Unit = {},
    onRequestCamera: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AetherBgPrimary)
            .safeDrawingPadding()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            color = AetherSurface,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, AetherBorder),
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 520.dp)
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Outlined.Alarm,
                    contentDescription = "Morning wake-up alarm",
                    tint = if (lightOk && faceOk) AetherSuccess else AetherWarning,
                    modifier = Modifier.size(48.dp)
                )
                Text(
                    text = "Morning Wake-Up Check",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = AetherTextPrimary
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = AetherTextSecondary
                )

                ChecklistRow(label = "1. Turn on room light", done = lightOk, meta = "Luma ${luminance.toInt()} / ${threshold.toInt()}")
                ChecklistRow(label = "2. Show face to camera", done = faceOk, meta = if (faceOk) "Awake verified" else "Scanning every 2.5s")
                ChecklistRow(label = "3. Drink water", done = lightOk && faceOk, meta = "Ready after checks")

                LinearProgressIndicator(
                    progress = { (luminance / threshold.coerceAtLeast(1.0)).toFloat().coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp),
                    color = if (lightOk) AetherSuccess else AetherAccent,
                    trackColor = AetherSurfaceElevated
                )

                if (firstTaskLabel.isNotBlank()) {
                    Surface(
                        color = AetherSurfaceElevated,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, AetherAccent.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text("FIRST TASK TODAY", style = MaterialTheme.typography.labelSmall, color = AetherAccent)
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(firstTaskLabel, style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
                        }
                    }
                }

                Button(
                    onClick = onStartStudyingNow,
                    colors = ButtonDefaults.buttonColors(containerColor = AetherAccent, contentColor = AetherOnAccent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("wakeup_start_studying_button")
                ) {
                    Text("Start Studying")
                }

                if (!hasCameraPermission) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Button(
                        onClick = onRequestCamera,
                        colors = ButtonDefaults.buttonColors(containerColor = AetherSurfaceElevated, contentColor = AetherTextPrimary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("wakeup_grant_camera_button")
                    ) {
                        Icon(Icons.Outlined.CameraAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("  Grant Camera Permission")
                    }
                }
            }
        }
    }
}

@Composable
private fun ChecklistRow(label: String, done: Boolean, meta: String) {
    Surface(
        color = AetherSurfaceElevated,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, if (done) AetherSuccess.copy(alpha = 0.6f) else AetherBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = if (done) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                contentDescription = if (done) "Completed" else "Pending",
                tint = if (done) AetherSuccess else AetherTextSecondary,
                modifier = Modifier.size(24.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
                Text(meta, style = MaterialTheme.typography.labelSmall, color = AetherTextSecondary)
            }
        }
    }
}
