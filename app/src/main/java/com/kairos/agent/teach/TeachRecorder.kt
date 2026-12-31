package com.kairos.agent.teach

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.kairos.agent.core.DebugLog
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.KairosScreenshotResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

enum class TeachRecordState {
    IDLE,
    RECORDING,
    PAUSED
}

data class PassiveSuggestion(
    val signature: String,
    val count: Int,
    val sampleGoal: String
)

/**
 * Manages Teach Mode recording lifecycle, event capture from `AgentAccessibilityService`,
 * throttled ~400px JPEG-60 step thumbnails (with RAM/file cap), and a draggable floating pill
 * showing a red dot, elapsed timer, step count, and Pause / Stop / Cancel controls.
 *
 * Also tracks opt-in passive repetition counts (default OFF — never records without consent).
 */
class TeachRecorder(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val _state = MutableStateFlow(TeachRecordState.IDLE)
    val state: StateFlow<TeachRecordState> = _state.asStateFlow()

    private val _elapsedSec = MutableStateFlow(0)
    val elapsedSec: StateFlow<Int> = _elapsedSec.asStateFlow()

    private val _stepCount = MutableStateFlow(0)
    val stepCount: StateFlow<Int> = _stepCount.asStateFlow()

    private val _pendingDraft = MutableStateFlow<TeachSkillPayload?>(null)
    val pendingDraft: StateFlow<TeachSkillPayload?> = _pendingDraft.asStateFlow()

    private val _pendingCandidates = MutableStateFlow<List<TypedFieldCandidate>>(emptyList())
    val pendingCandidates: StateFlow<List<TypedFieldCandidate>> = _pendingCandidates.asStateFlow()

    private val _showVariablePicker = MutableStateFlow(false)
    val showVariablePicker: StateFlow<Boolean> = _showVariablePicker.asStateFlow()

    private val _passiveSuggestion = MutableStateFlow<PassiveSuggestion?>(null)
    val passiveSuggestion: StateFlow<PassiveSuggestion?> = _passiveSuggestion.asStateFlow()

    private val rawEvents = mutableListOf<RawTeachEvent>()
    private val eventLock = Any()
    private val passiveCounts = linkedMapOf<String, Int>()

    private var timerJob: Job? = null
    private var pillView: View? = null
    private var pillDot: TextView? = null
    private var pillStatus: TextView? = null
    private var pillPauseBtn: Button? = null
    private var pillVarBtn: Button? = null
    private var lastThumbAtMs = 0L
    private var thumbCount = 0
    private var lastTypeThumbKey = ""
    private var lastActivityByPackage = mutableMapOf<String, String>()

    private var dynamicNoisePackages: Set<String> = emptySet()

    @Volatile
    var onRecordingStopped: ((TeachSkillPayload) -> Unit)? = null

    val isRecordingOrPaused: Boolean
        get() = _state.value != TeachRecordState.IDLE

    private fun resolveDynamicNoisePackages(): Set<String> {
        val result = mutableSetOf<String>()
        runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val homes = context.packageManager.queryIntentActivities(homeIntent, 0)
            homes.forEach { ri ->
                ri.activityInfo?.packageName?.takeIf { it.isNotBlank() }?.let(result::add)
            }
        }
        runCatching {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.enabledInputMethodList?.forEach { info ->
                info.packageName?.takeIf { it.isNotBlank() }?.let(result::add)
            }
        }
        return result
    }

    fun startRecording(suggestedName: String = ""): Boolean {
        if (_state.value != TeachRecordState.IDLE) {
            if (_state.value == TeachRecordState.PAUSED) resumeRecording()
            return true
        }
        dynamicNoisePackages = resolveDynamicNoisePackages()
        synchronized(eventLock) {
            rawEvents.clear()
        }
        thumbCount = 0
        lastThumbAtMs = 0L
        lastTypeThumbKey = ""
        lastActivityByPackage.clear()
        _pendingCandidates.value = emptyList()
        _showVariablePicker.value = false
        _elapsedSec.value = 0
        _stepCount.value = 0
        _state.value = TeachRecordState.RECORDING
        activeRecorder = this
        startTimer()
        showOverlayPill()
        DebugLog.info(
            "Teach",
            "TEACH recording started (overlay=${pillView != null}, name=\"$suggestedName\", ignoredHomesAndImes=${dynamicNoisePackages.size})"
        )
        return true
    }

    fun pauseRecording() {
        if (_state.value != TeachRecordState.RECORDING) return
        _state.value = TeachRecordState.PAUSED
        updatePillUi()
        DebugLog.info("Teach", "TEACH recording paused at ${_stepCount.value} step(s)")
    }

    fun resumeRecording() {
        if (_state.value != TeachRecordState.PAUSED) return
        _state.value = TeachRecordState.RECORDING
        updatePillUi()
        DebugLog.info("Teach", "TEACH recording resumed")
    }

    fun togglePause() {
        when (_state.value) {
            TeachRecordState.RECORDING -> pauseRecording()
            TeachRecordState.PAUSED -> resumeRecording()
            TeachRecordState.IDLE -> Unit
        }
    }

    fun cancelRecording() {
        if (_state.value == TeachRecordState.IDLE) return
        stopTimer()
        hideOverlayPill()
        synchronized(eventLock) { rawEvents.clear() }
        _pendingCandidates.value = emptyList()
        _showVariablePicker.value = false
        _state.value = TeachRecordState.IDLE
        _elapsedSec.value = 0
        _stepCount.value = 0
        if (activeRecorder === this) activeRecorder = null
        DebugLog.info("Teach", "TEACH recording cancelled")
    }

    /** Marks the most recent typed field session as a variable (pill button or voice "that is the variable"). */
    fun markLastTypedAsVariable(): Boolean {
        var markedText = ""
        synchronized(eventLock) {
            val idx = rawEvents.indexOfLast {
                it.eventType == RawTeachEventType.TEXT_CHANGED && !it.isPassword && it.text.isNotBlank()
            }
            if (idx < 0) return false
            val target = rawEvents[idx]
            rawEvents[idx] = target.copy(markedAsVariable = true)
            markedText = target.text.take(40)
        }
        DebugLog.info("Teach", "TEACH marked last typed field as variable: \"$markedText\"")
        pillVarBtn?.text = "Var ✓"
        scope.launch {
            delay(1_200L)
            pillVarBtn?.text = "Var"
        }
        return true
    }

    fun stopAndBuildDraft(defaultName: String = ""): TeachSkillPayload {
        stopTimer()
        hideOverlayPill()
        val snapshot = synchronized(eventLock) { rawEvents.toList().also { rawEvents.clear() } }
        _state.value = TeachRecordState.IDLE
        if (activeRecorder === this) activeRecorder = null

        val extraNoise = dynamicNoisePackages.ifEmpty { resolveDynamicNoisePackages() }
        val normalized = StepNormalizer.normalize(
            rawEvents = snapshot,
            ownPackageName = context.packageName,
            extraNoisePackages = extraNoise
        )
        // Require explicit user naming in SkillEditorScreen ("Name this skill") when no name was provided.
        val explicitName = defaultName.trim().takeUnless {
            it.equals("My Taught Skill", ignoreCase = true) ||
                it.equals("Taught skill", ignoreCase = true)
        }.orEmpty()
        val detected = SlotDetector.detectByRules(
            skillName = explicitName,
            steps = normalized,
            packageToLabel = ::resolveAppLabel
        )
        val primaryPkg = normalized.firstOrNull { it.packageName.isNotBlank() }?.packageName.orEmpty().ifBlank { "global" }
        val quality = StepNormalizer.evaluateQuality(detected.steps, detected.slots)

        val draft = TeachSkillPayload(
            skillName = explicitName,
            triggers = detected.suggestedTriggers,
            slots = detected.slots,
            steps = detected.steps,
            primaryPackage = primaryPkg
        )
        val candidates = SlotDetector.extractVariableCandidates(normalized, ::resolveAppLabel)
        _pendingCandidates.value = candidates
        _showVariablePicker.value = candidates.isNotEmpty()
        _pendingDraft.value = draft
        _stepCount.value = draft.steps.size
        DebugLog.info(
            "Teach",
            "TEACH recording stopped: raw=${snapshot.size} steps=${draft.steps.size} candidates=${candidates.size} " +
                "slots=${draft.slots.map { it.name }} warnings=${quality.warnings.size} triggers=${draft.triggers}"
        )
        onRecordingStopped?.invoke(draft)
        return draft
    }

    fun dismissVariablePicker() {
        _showVariablePicker.value = false
    }

    fun clearPendingDraft() {
        _pendingDraft.value = null
        _pendingCandidates.value = emptyList()
        _showVariablePicker.value = false
    }

    fun setDraft(draft: TeachSkillPayload) {
        _pendingCandidates.value = emptyList()
        _showVariablePicker.value = false
        _pendingDraft.value = draft
    }

    /** Called strictly when opt-in `passiveSkillSuggestions` is enabled (never records screens/events). */
    fun observeCompletedActionSignature(rawGoal: String, signature: String, enabled: Boolean) {
        if (!enabled || signature.isBlank()) return
        val next = (passiveCounts[signature] ?: 0) + 1
        passiveCounts[signature] = next
        if (next >= 3 && _passiveSuggestion.value?.signature != signature) {
            _passiveSuggestion.value = PassiveSuggestion(
                signature = signature,
                count = next,
                sampleGoal = rawGoal.take(80)
            )
            DebugLog.info("Teach", "TEACH passive suggestion triggered (seen $next times): \"$rawGoal\"")
        }
    }

    fun dismissPassiveSuggestion() {
        _passiveSuggestion.value = null
    }

    fun onAccessibilityEvent(event: AccessibilityEvent, root: AccessibilityNodeInfo?) {
        if (_state.value != TeachRecordState.RECORDING) return
        val pkg = event.packageName?.toString().orEmpty()
        if (StepNormalizer.isNoisePackage(pkg, context.packageName, dynamicNoisePackages)) return

        val evType = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> RawTeachEventType.CLICK
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> RawTeachEventType.LONG_CLICK
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> RawTeachEventType.TEXT_CHANGED
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> RawTeachEventType.SCROLLED
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> RawTeachEventType.FOCUSED
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> RawTeachEventType.WINDOW_STATE_CHANGED
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> RawTeachEventType.WINDOW_CONTENT_CHANGED
            else -> return
        }

        // Ignore pure content churn during Teach capture (used only for settle waits)
        if (evType == RawTeachEventType.WINDOW_CONTENT_CHANGED) return

        val src = runCatching { event.source }.getOrNull()
        val rect = Rect()
        if (src != null) {
            runCatching { src.getBoundsInScreen(rect) }
        }
        val dm = context.resources.displayMetrics
        val sw = dm.widthPixels.coerceAtLeast(1).toFloat()
        val sh = dm.heightPixels.coerceAtLeast(1).toFloat()

        val isPw = event.isPassword || (src?.isPassword == true)
        val rawText = if (isPw) "" else {
            val eventText = event.text?.joinToString(" ")?.trim().orEmpty()
            val nodeText = src?.text?.toString()?.trim().orEmpty()
            if (evType == RawTeachEventType.TEXT_CHANGED) eventText.ifBlank { nodeText } else nodeText.ifBlank { eventText }
        }
        val desc = if (isPw) "" else (src?.contentDescription?.toString()?.trim().orEmpty()
            .ifBlank { event.contentDescription?.toString()?.trim().orEmpty() })
        val viewId = src?.viewIdResourceName.orEmpty()
        val cls = src?.className?.toString().orEmpty().ifBlank { event.className?.toString().orEmpty() }
        val (parentSig, siblingIdx) = buildParentAndSibling(src)
        if (evType == RawTeachEventType.WINDOW_STATE_CHANGED && cls.isNotBlank()) {
            val isActivityOrDialog = cls.contains(".") &&
                !cls.startsWith("android.widget.") &&
                !cls.startsWith("android.view.")
            if (isActivityOrDialog) {
                lastActivityByPackage[pkg] = cls
            }
        }
        val currentActivity = lastActivityByPackage[pkg].orEmpty()

        val scrollDx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) event.scrollDeltaX else 0
        val scrollDy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) event.scrollDeltaY else 0

        val hintText = if (isPw) "" else {
            val apiHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                src?.hintText?.toString()?.trim().orEmpty()
            } else {
                ""
            }
            apiHint.ifBlank { desc }
        }

        val now = System.currentTimeMillis()
        val typeThumbKey = "$pkg|$viewId|$cls"
        val isFirstTypeInField = evType == RawTeachEventType.TEXT_CHANGED && typeThumbKey != lastTypeThumbKey
        if (isFirstTypeInField) lastTypeThumbKey = typeThumbKey
        val shouldThumb = (evType in setOf(
            RawTeachEventType.CLICK,
            RawTeachEventType.LONG_CLICK,
            RawTeachEventType.WINDOW_STATE_CHANGED
        ) || isFirstTypeInField) && thumbCount < MAX_THUMBS_PER_SESSION && (now - lastThumbAtMs) >= THUMB_MIN_INTERVAL_MS

        val rawEvent = RawTeachEvent(
            timestampMs = now,
            eventType = evType,
            packageName = pkg,
            activityName = currentActivity,
            windowTitle = if (evType == RawTeachEventType.WINDOW_STATE_CHANGED) rawText.take(80) else "",
            className = cls,
            viewIdResourceName = viewId,
            text = rawText.take(160),
            contentDescription = desc.take(120),
            parentSignature = parentSig,
            siblingIndex = siblingIdx,
            leftFrac = (rect.left / sw).coerceIn(0f, 1f),
            topFrac = (rect.top / sh).coerceIn(0f, 1f),
            rightFrac = (rect.right / sw).coerceIn(0f, 1f),
            bottomFrac = (rect.bottom / sh).coerceIn(0f, 1f),
            isPassword = isPw,
            isEditable = src?.isEditable == true,
            isScrollable = src?.isScrollable == true,
            scrollDeltaX = scrollDx,
            scrollDeltaY = scrollDy,
            fromIndex = event.fromIndex,
            toIndex = event.toIndex,
            fieldHint = hintText.take(80)
        )

        val insertedIndex: Int
        synchronized(eventLock) {
            if (rawEvents.size >= MAX_RAW_EVENTS) return
            rawEvents.add(rawEvent)
            insertedIndex = rawEvents.lastIndex
            _stepCount.value = rawEvents.count {
                it.eventType in setOf(
                    RawTeachEventType.CLICK,
                    RawTeachEventType.LONG_CLICK,
                    RawTeachEventType.TEXT_CHANGED,
                    RawTeachEventType.SCROLLED,
                    RawTeachEventType.WINDOW_STATE_CHANGED
                )
            }
        }
        updatePillUi()

        if (isPw) {
            DebugLog.info("Teach", "TEACH scrubbed password field in $pkg -> will ask user at replay")
        }

        if (shouldThumb && !isPw) {
            lastThumbAtMs = now
            thumbCount++
            captureThumbnailAsync(insertedIndex, now)
        }
    }

    private fun captureThumbnailAsync(eventIndex: Int, ts: Long) {
        val a11y = AgentAccessibilityService.instance ?: return
        scope.launch {
            val shot = a11y.takeScreenshotBitmap(retryOnShortInterval = false)
            if (shot !is KairosScreenshotResult.Success) return@launch
            val savedPath = withContext(Dispatchers.IO) {
                val bmp = shot.bitmap
                try {
                    val dir = File(context.cacheDir, "teach_thumbs").apply { mkdirs() }
                    val targetW = 400
                    val ratio = targetW.toFloat() / bmp.width.coerceAtLeast(1)
                    val targetH = (bmp.height * ratio).toInt().coerceIn(120, 720)
                    val scaled = Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
                    val outFile = File(dir, "step_$ts.jpg")
                    FileOutputStream(outFile).use { fos ->
                        scaled.compress(Bitmap.CompressFormat.JPEG, 60, fos)
                    }
                    if (scaled !== bmp && !scaled.isRecycled) scaled.recycle()
                    trimThumbnailCache(dir)
                    outFile.absolutePath
                } catch (t: Throwable) {
                    DebugLog.warn("Teach", "Thumbnail save skipped: ${t.message}")
                    null
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
            if (savedPath != null) {
                synchronized(eventLock) {
                    if (eventIndex in rawEvents.indices) {
                        rawEvents[eventIndex] = rawEvents[eventIndex].copy(thumbnailPath = savedPath)
                    }
                }
            }
        }
    }

    private fun trimThumbnailCache(dir: File) {
        val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= MAX_THUMB_CACHE_BYTES) break
            total -= f.length()
            runCatching { f.delete() }
        }
    }

    private fun buildParentAndSibling(node: AccessibilityNodeInfo?): Pair<String, Int> {
        if (node == null) return "" to -1
        val chain = mutableListOf<String>()
        var siblingIdx = -1
        var cur: AccessibilityNodeInfo? = runCatching { node.parent }.getOrNull()
        if (cur != null) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            for (i in 0 until cur.childCount.coerceAtMost(40)) {
                val c = runCatching { cur.getChild(i) }.getOrNull() ?: continue
                val cr = Rect()
                c.getBoundsInScreen(cr)
                if (cr == rect && c.className == node.className) {
                    siblingIdx = i
                    break
                }
            }
        }
        var depth = 0
        while (cur != null && depth < 3) {
            val cls = cur.className?.toString()?.substringAfterLast(".").orEmpty()
            val id = cur.viewIdResourceName?.substringAfterLast("/").orEmpty()
            chain.add(if (id.isNotBlank()) "$cls#$id" else cls)
            cur = runCatching { cur.parent }.getOrNull()
            depth++
        }
        return chain.joinToString(">") to siblingIdx
    }

    private fun resolveAppLabel(pkg: String): String = runCatching {
        val pm = context.packageManager
        val appInfo = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(appInfo).toString()
    }.getOrElse { pkg.substringAfterLast(".").replaceFirstChar { c -> c.uppercase() } }

    private fun startTimer() {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (_state.value != TeachRecordState.IDLE) {
                delay(1_000L)
                if (_state.value == TeachRecordState.RECORDING) {
                    _elapsedSec.value = _elapsedSec.value + 1
                    updatePillUi()
                }
            }
        }
    }

    private fun stopTimer() {
        timerJob?.cancel()
        timerJob = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOverlayPill() {
        if (pillView != null) return
        if (!Settings.canDrawOverlays(context)) {
            DebugLog.warn("Teach", "Overlay permission missing; recording continues without floating pill")
            return
        }
        val d = context.resources.displayMetrics.density
        val padH = (12 * d).toInt()
        val padV = (8 * d).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EE0B1218"))
                cornerRadius = 28 * d
                setStroke((1.5f * d).toInt().coerceAtLeast(1), Color.parseColor("#FFEF4444"))
            }
        }

        val dot = TextView(context).apply {
            text = "●"
            setTextColor(Color.parseColor("#FFEF4444"))
            textSize = 14f
            setPadding(0, 0, (6 * d).toInt(), 0)
        }
        val status = TextView(context).apply {
            text = "00:00 · 0"
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 12f
            setPadding(0, 0, (10 * d).toInt(), 0)
        }

        fun makeAction(label: String, bgHex: String, onClick: () -> Unit): Button =
            Button(context).apply {
                text = label
                textSize = 11f
                isAllCaps = false
                setTextColor(Color.WHITE)
                minWidth = (48 * d).toInt()
                minimumWidth = (48 * d).toInt()
                minHeight = (48 * d).toInt()
                minimumHeight = (48 * d).toInt()
                setPadding((10 * d).toInt(), 0, (10 * d).toInt(), 0)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(bgHex))
                    cornerRadius = 18 * d
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (40 * d).toInt()
                ).apply {
                    marginStart = (4 * d).toInt()
                }
                setOnClickListener { onClick() }
            }

        val varBtn = makeAction("Var", "#6D28D9") { markLastTypedAsVariable() }.apply {
            contentDescription = "Mark as variable"
        }
        val pauseBtn = makeAction("Pause", "#334155") { togglePause() }
        val stopBtn = makeAction("Stop", "#0EA5E9") { stopAndBuildDraft() }
        val cancelBtn = makeAction("✕", "#7F1D1D") { cancelRecording() }

        root.addView(dot)
        root.addView(status)
        root.addView(varBtn)
        root.addView(pauseBtn)
        root.addView(stopBtn)
        root.addView(cancelBtn)

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (16 * d).toInt()
            y = (110 * d).toInt()
        }

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        root.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (event.rawX - touchX).toInt()
                    params.y = startY + (event.rawY - touchY).toInt()
                    runCatching { windowManager.updateViewLayout(root, params) }
                    true
                }
                else -> false
            }
        }

        runCatching {
            windowManager.addView(root, params)
            pillView = root
            pillDot = dot
            pillStatus = status
            pillPauseBtn = pauseBtn
            pillVarBtn = varBtn
        }.onFailure {
            DebugLog.warn("Teach", "Could not attach Teach overlay pill: ${it.message}")
        }
    }

    private fun updatePillUi() {
        val status = pillStatus ?: return
        val sec = _elapsedSec.value
        val mm = sec / 60
        val ss = sec % 60
        val isPaused = _state.value == TeachRecordState.PAUSED
        pillDot?.setTextColor(Color.parseColor(if (isPaused) "#FBBF24" else "#FFEF4444"))
        status.text = "%02d:%02d · %d".format(mm, ss, _stepCount.value)
        pillPauseBtn?.text = if (isPaused) "Resume" else "Pause"
    }

    private fun hideOverlayPill() {
        val view = pillView ?: return
        runCatching { windowManager.removeView(view) }
        pillView = null
        pillDot = null
        pillStatus = null
        pillPauseBtn = null
        pillVarBtn = null
    }

    companion object {
        private const val MAX_RAW_EVENTS = 180
        private const val MAX_THUMBS_PER_SESSION = 18
        private const val THUMB_MIN_INTERVAL_MS = 1_100L
        private const val MAX_THUMB_CACHE_BYTES = 2_500_000L

        @Volatile
        var activeRecorder: TeachRecorder? = null
            internal set

        val isRecording: Boolean
            get() = activeRecorder?.state?.value == TeachRecordState.RECORDING
    }
}
