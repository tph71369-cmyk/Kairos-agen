package com.kairos.agent.device

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosServiceId
import com.kairos.agent.core.KairosServiceRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume

data class UiNode(
    val id: Int,
    val className: String,
    val text: String,
    val contentDescription: String,
    val viewId: String,
    val bounds: Rect,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean
) {
    val label: String
        get() = text.ifBlank { contentDescription }.ifBlank { viewId.substringAfterLast("/") }

    fun toCompactLine(): String {
        val role = when {
            editable -> "input"
            scrollable -> "scroll"
            clickable -> "btn"
            else -> className.substringAfterLast(".").lowercase().take(10)
        }
        val extra = if (contentDescription.isNotBlank() && contentDescription != text) {
            " desc=\"${contentDescription.take(28)}\""
        } else ""
        return "[$id] $role \"${label.take(40)}\"$extra (${bounds.left},${bounds.top},${bounds.right},${bounds.bottom})"
    }
}

data class UiSnapshot(
    val packageName: String = "",
    val windowTitle: String = "",
    val scrollSignature: String = "",
    val nodes: List<UiNode> = emptyList(),
    val updatedAtMs: Long = 0L
) {
    fun toCompactText(maxNodes: Int = 55): String = buildString {
        append("PKG: ").append(packageName.ifBlank { "unknown" })
        if (windowTitle.isNotBlank()) append(" | TITLE: ").append(windowTitle.take(40))
        appendLine(" (${nodes.size} nodes)")
        val shown = if (nodes.size > maxNodes) {
            // Preserve header/search controls AND the newest bottom messages/input/send buttons
            val headCount = (maxNodes * 0.35f).toInt().coerceAtLeast(8)
            val tailCount = maxNodes - headCount
            nodes.take(headCount) + nodes.takeLast(tailCount)
        } else {
            nodes
        }
        var skippedNotice = false
        shown.forEachIndexed { i, node ->
            if (!skippedNotice && nodes.size > maxNodes && i == (maxNodes * 0.35f).toInt().coerceAtLeast(8)) {
                appendLine("... (${nodes.size - maxNodes} middle nodes omitted) ...")
                skippedNotice = true
            }
            appendLine(node.toCompactLine())
        }
    }.trim()

    fun validIds(): Set<Int> = nodes.map { it.id }.toSet()
}

sealed interface KairosScreenshotResult {
    data class Success(val bitmap: Bitmap) : KairosScreenshotResult
    data object SecureWindow : KairosScreenshotResult
    data class Failed(val code: Int, val reason: String) : KairosScreenshotResult
    data object Unsupported : KairosScreenshotResult
}

/**
 * Accessibility event stream + API 30+ takeScreenshot perception + precision UI controller.
 * - Uses AccessibilityService.takeScreenshot as primary screenshot source (no MediaProjection needed).
 * - Tracks window state, content changes, scroll events, window title, and scroll signature.
 * - Supports node clicks, gesture taps, long-press, swipe, native/gesture scroll, and Malayalam-safe typing.
 */
class AgentAccessibilityService : AccessibilityService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var debounceJob: Job? = null
    private val screenshotMutex = Mutex()
    private var lastScreenshotAtMs = 0L
    private var lastPolicyKickAtMs = 0L
    @Volatile private var lastHeartbeatReportMs = 0L
    @Volatile private var lastBlockedPkg: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
        _screenshotHealthy.value = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        _lastScreenshotStatus.value = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            "Ready (API ${Build.VERSION.SDK_INT})"
        } else {
            "Requires API 30+"
        }
        KairosServiceRegistry.reportStarted(
            KairosServiceId.ACCESSIBILITY,
            event = "onServiceConnected",
            operation = "Accessibility bound (API ${Build.VERSION.SDK_INT})"
        )
        DebugLog.info("A11y", "AgentAccessibilityService connected (canTakeScreenshot=${Build.VERSION.SDK_INT >= Build.VERSION_CODES.R})")
        ioScope.launch {
            runCatching { com.kairos.agent.skills.DistractionMonitor.refreshNow(this@AgentAccessibilityService) }
        }
        scheduleRefresh()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val now = System.currentTimeMillis()
        if (now - lastHeartbeatReportMs >= 15_000L) {
            lastHeartbeatReportMs = now
            KairosServiceRegistry.reportHeartbeat(
                KairosServiceId.ACCESSIBILITY,
                operation = "Accessibility event received"
            )
        }
        val evPkg = event.packageName?.toString().orEmpty()
        val isOwnApp = evPkg.equals(packageName, ignoreCase = true)

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                _windowEventSeq.value = _windowEventSeq.value + 1L
                _lastEventAtMs.value = now
                val title = event.text?.joinToString(" ")?.trim().orEmpty()
                if (title.isNotBlank()) _lastWindowTitle.value = title.take(80)
                if (evPkg.isNotBlank()) {
                    // Never block the main thread on SQLite or SharedPreferences writes
                    ioScope.launch {
                        runCatching {
                            com.kairos.agent.skills.StudySessionManager.onForegroundAppChanged(
                                this@AgentAccessibilityService,
                                evPkg,
                                now
                            )
                        }
                        runCatching {
                            val inFocus = com.kairos.agent.skills.StudySessionManager.state.value.let {
                                it.mode == com.kairos.agent.skills.StudyMode.FOCUS && !it.isPaused
                            }
                            com.kairos.agent.skills.DistractionMonitor.onForegroundAppChanged(
                                this@AgentAccessibilityService,
                                evPkg,
                                inFocusSession = inFocus,
                                nowMs = now
                            )
                        }
                    }
                }
                if (!isOwnApp || com.kairos.agent.teach.TeachRecorder.isRecording) {
                    scheduleRefresh()
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                _contentEventSeq.value = _contentEventSeq.value + 1L
                _lastEventAtMs.value = now
                // Skip costly IPC node-tree walks while the user is simply interacting inside Kairos UI
                if (!isOwnApp || com.kairos.agent.teach.TeachRecorder.isRecording) {
                    scheduleRefresh()
                }
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                _scrollEventSeq.value = _scrollEventSeq.value + 1L
                _lastEventAtMs.value = now
                val sig = "${event.scrollX}:${event.scrollY}:${event.fromIndex}:${event.toIndex}:${event.itemCount}"
                _lastScrollSignature.value = sig
                if (!isOwnApp) scheduleRefresh()
            }
        }
        // Phase 6 Teach Mode: collect events ONLY while Teach mode is actively recording.
        if (com.kairos.agent.teach.TeachRecorder.isRecording) {
            com.kairos.agent.teach.TeachRecorder.activeRecorder?.onAccessibilityEvent(event, rootInActiveWindow)
        }
        // Hardened lockdown, immediate & scheduled app blocking, and study-window guard.
        // Uses zero-disk volatile cache in LockdownPolicyEngine.isGuardNeeded().
        if (!isOwnApp &&
            (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) &&
            com.kairos.agent.skills.LockdownPolicyEngine.isGuardNeeded(this, now) &&
            (now - lastPolicyKickAtMs) >= 1_000L
        ) {
            enforceLockdownWindows(event.eventType, evPkg, now)
        }
    }

    private fun enforceLockdownWindows(eventType: Int, eventPkg: String, nowMs: Long) {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        // Fast path on WINDOW_STATE_CHANGED: avoid expensive multi-window IPC walk if eventPkg alone triggers a block
        val fastDecision = if (eventPkg.isNotBlank() && eventPkg != packageName) {
            com.kairos.agent.skills.LockdownPolicyEngine.evaluateWindow(
                context = this,
                packageName = eventPkg,
                visibleText = "",
                nowMs = nowMs
            )
        } else null
        if (fastDecision != null && fastDecision.action != com.kairos.agent.skills.PolicyAction.ALLOW) {
            triggerBlockShield(fastDecision, nowMs)
            return
        }

        // Only collect full visible window text on state change or when keyword/tamper checks are configured
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            val cfg = com.kairos.agent.skills.LockdownPolicyEngine.loadConfig(this)
            val isSettings = eventPkg == "com.android.settings" ||
                eventPkg == "com.miui.securitycenter" ||
                eventPkg == "com.google.android.packageinstaller"
            if (!isSettings && cfg.blockedKeywords.isEmpty() && cfg.blockedDomains.isEmpty()) return
        }

        runCatching {
            val activeWins = windows
            if (!activeWins.isNullOrEmpty()) {
                activeWins.forEach { w -> w.root?.let { roots.add(it) } }
            }
        }
        if (roots.isEmpty()) rootInActiveWindow?.let { roots.add(it) }
        for (root in roots) {
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg.isBlank() || pkg == packageName) continue
            val textBuf = StringBuilder()
            fun collect(n: AccessibilityNodeInfo?, d: Int) {
                if (n == null || d > 6 || textBuf.length > 1400) return
                n.text?.let { if (it.isNotBlank()) textBuf.append(it).append(' ') }
                n.contentDescription?.let { if (it.isNotBlank()) textBuf.append(it).append(' ') }
                for (i in 0 until n.childCount) collect(n.getChild(i), d + 1)
            }
            collect(root, 0)
            val decision = com.kairos.agent.skills.LockdownPolicyEngine.evaluateWindow(
                context = this,
                packageName = pkg,
                visibleText = textBuf.toString(),
                nowMs = nowMs
            )
            if (decision.action != com.kairos.agent.skills.PolicyAction.ALLOW) {
                triggerBlockShield(decision, nowMs)
                break
            }
        }
    }

    private fun triggerBlockShield(decision: com.kairos.agent.skills.PolicyDecision, nowMs: Long) {
        // Avoid rapid re-launch thrash if user bounces the same blocked app within 1s
        if (decision.packageName == lastBlockedPkg && (nowMs - lastPolicyKickAtMs) < 1_000L) return
        lastPolicyKickAtMs = nowMs
        lastBlockedPkg = decision.packageName
        val label = com.kairos.agent.skills.LockdownPolicyEngine.resolveAppLabel(this, decision.packageName)
        val coach = decision.coachingLine.ifBlank { "Back to study — $label is blocked right now." }
        val launched = com.kairos.agent.ui.AppBlockedActivity.launch(
            context = this,
            packageName = decision.packageName,
            appLabel = label,
            reason = decision.reason,
            coachingLine = coach
        )
        if (!launched) {
            performGlobalAction(GLOBAL_ACTION_HOME)
        }
        com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus(coach)
        com.kairos.agent.skills.StudyCoachMonitor.speakText(this, coach)
    }

    private fun scheduleRefresh() {
        debounceJob?.cancel()
        debounceJob = ioScope.launch {
            delay(AgentConfig.A11Y_EVENT_DEBOUNCE_MS.coerceAtLeast(250L))
            runCatching { refreshTreeNow() }
        }
    }

    override fun onInterrupt() {
        KairosServiceRegistry.reportFailure(
            KairosServiceId.ACCESSIBILITY,
            reason = "Accessibility feedback interrupted by Android",
            event = "onInterrupt"
        )
        DebugLog.warn("A11y", "AgentAccessibilityService interrupted")
    }

    override fun onDestroy() {
        debounceJob?.cancel()
        scope.cancel()
        ioScope.cancel()
        if (com.kairos.agent.skills.LockdownPolicyEngine.isLockdownActive(this)) {
            com.kairos.agent.skills.LockdownPolicyEngine.recordA11yCrashOrRestart(this)
        }
        if (instance === this) instance = null
        _isConnected.value = false
        KairosServiceRegistry.reportStopped(KairosServiceId.ACCESSIBILITY, event = "onDestroy")
        DebugLog.info("A11y", "AgentAccessibilityService destroyed")
        super.onDestroy()
    }

    fun refreshTreeNow(): UiSnapshot {
        val root = rootInActiveWindow ?: return _liveTree.value
        val pkg = root.packageName?.toString().orEmpty()
        if (com.kairos.agent.core.PrivacyScreenGuard.shouldBlockScreenRead(pkg)) {
            val redactedSnap = UiSnapshot(
                packageName = pkg,
                windowTitle = com.kairos.agent.core.PrivacyScreenGuard.REDACTED_SENSITIVE_SCREEN,
                scrollSignature = "",
                nodes = emptyList(),
                updatedAtMs = System.currentTimeMillis()
            )
            _liveTree.value = redactedSnap
            return redactedSnap
        }
        val collected = mutableListOf<UiNode>()
        val scrollPositions = StringBuilder()
        var nextId = 1

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 18 || collected.size >= 140) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val isPwNode = node.isPassword
            val rawText = if (isPwNode) "" else node.text?.toString().orEmpty().trim()
            val text = if (isPwNode) "" else com.kairos.agent.core.PrivacyScreenGuard.redactText(rawText)
            val rawDesc = if (isPwNode) "" else node.contentDescription?.toString().orEmpty().trim()
            val desc = if (isPwNode) "" else com.kairos.agent.core.PrivacyScreenGuard.redactText(rawDesc)
            val viewId = node.viewIdResourceName.orEmpty()
            val isScrollable = node.isScrollable
            if (isScrollable) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val colInfo = node.collectionInfo
                    if (colInfo != null) {
                        scrollPositions.append("c${colInfo.rowCount}x${colInfo.columnCount};")
                    }
                }
                val range = node.rangeInfo
                if (range != null) {
                    scrollPositions.append("r${range.current.toInt()}/${range.max.toInt()};")
                }
            }

            val interesting = node.isClickable || node.isEditable || isScrollable ||
                text.isNotEmpty() || desc.isNotEmpty()

            if (interesting && rect.width() > 4 && rect.height() > 4) {
                collected.add(
                    UiNode(
                        id = nextId++,
                        className = node.className?.toString().orEmpty(),
                        text = text,
                        contentDescription = desc,
                        viewId = viewId,
                        bounds = rect,
                        clickable = node.isClickable,
                        editable = node.isEditable,
                        scrollable = isScrollable
                    )
                )
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1)
            }
        }

        walk(root, 0)
        val combinedScroll = "${_lastScrollSignature.value}|$scrollPositions"
        val snap = UiSnapshot(
            packageName = pkg,
            windowTitle = com.kairos.agent.core.PrivacyScreenGuard.redactText(_lastWindowTitle.value),
            scrollSignature = combinedScroll,
            nodes = collected,
            updatedAtMs = System.currentTimeMillis()
        )
        _liveTree.value = snap
        return snap
    }

    /**
     * Zero-MediaProjection screenshot capture via API 30+ `takeScreenshot(Display.DEFAULT_DISPLAY, ...)`
     * with explicit `g_shot_ok` / `g_shot_err` logging, falling back to `GLOBAL_ACTION_TAKE_SCREENSHOT`.
     */
    fun takeGlobalScreenshot(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dispatched = runCatching {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val hb = screenshot.hardwareBuffer
                            val cs = screenshot.colorSpace
                            val bmp = try {
                                Bitmap.wrapHardwareBuffer(hb, cs)?.copy(Bitmap.Config.ARGB_8888, false)
                            } catch (t: Throwable) {
                                DebugLog.warn("A11yShot", "wrapHardwareBuffer failed: ${t.message}")
                                null
                            } finally {
                                hb.close()
                            }
                            if (bmp == null) {
                                val reason = "Bitmap conversion failed"
                                ScreenshotSaver.recordError(reason)
                                com.kairos.agent.skills.FrontGestureWatcher.recordScreenshotResult(false, "bmp_null")
                                updateScreenshotHealth(false, reason)
                                com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus("Screenshot failed: $reason")
                                return
                            }
                            scope.launch(Dispatchers.IO) {
                                val saveResult = try {
                                    ScreenshotSaver.saveBitmap(this@AgentAccessibilityService, bmp, tag = "kairos")
                                } finally {
                                    if (!bmp.isRecycled) bmp.recycle()
                                }
                                when (saveResult) {
                                    is ScreenshotSaveResult.Saved -> {
                                        com.kairos.agent.skills.FrontGestureWatcher.recordScreenshotResult(true)
                                        updateScreenshotHealth(true, "Saved: ${saveResult.displayPath}", secure = false)
                                        val msg = "Screenshot saved: ${saveResult.displayPath}"
                                        com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus(msg)
                                        scope.launch(Dispatchers.Main) {
                                            android.widget.Toast.makeText(
                                                this@AgentAccessibilityService,
                                                msg,
                                                android.widget.Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                        DebugLog.info("A11yShot", "$msg (${saveResult.sizeBytes} bytes, ${saveResult.uri})")
                                    }
                                    is ScreenshotSaveResult.Debounced -> {
                                        DebugLog.info("A11yShot", saveResult.reason)
                                    }
                                    is ScreenshotSaveResult.Error -> {
                                        com.kairos.agent.skills.FrontGestureWatcher.recordScreenshotResult(false, saveResult.reason)
                                        updateScreenshotHealth(false, "Save failed: ${saveResult.reason}")
                                        com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus("Screenshot save failed: ${saveResult.reason}")
                                    }
                                }
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            val label = when (errorCode) {
                                ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "Secure window blocked screenshot"
                                ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "Wait a moment before next screenshot"
                                ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "Accessibility screenshot access denied"
                                else -> "Screenshot error code $errorCode"
                            }
                            ScreenshotSaver.recordError(label)
                            com.kairos.agent.skills.FrontGestureWatcher.recordScreenshotResult(false, "code_$errorCode")
                            updateScreenshotHealth(false, label, secure = errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW)
                            com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus(label)
                            DebugLog.warn("A11yShot", "takeScreenshot onFailure code=$errorCode ($label)")
                        }
                    }
                )
                true
            }.getOrElse { err ->
                val reason = err::class.simpleName ?: "err"
                ScreenshotSaver.recordError(reason)
                com.kairos.agent.skills.FrontGestureWatcher.recordScreenshotResult(false, reason)
                updateScreenshotHealth(false, "Dispatch error: $reason")
                DebugLog.warn("A11yShot", "takeScreenshot dispatch error: ${err.message}")
                false
            }
            if (dispatched) return true
        }
        val ok = runCatching {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        }.getOrDefault(false)
        if (ok) {
            updateScreenshotHealth(true, "System screenshot triggered (Android gallery)", secure = false)
            com.kairos.agent.skills.FrontGestureWatcher.recordScreenshotResult(true)
            DebugLog.info("A11yShot", "performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT) ok")
        } else {
            val err = "System screenshot failed"
            ScreenshotSaver.recordError(err)
            com.kairos.agent.skills.FrontGestureWatcher.recordScreenshotResult(false, "global_action_false")
            updateScreenshotHealth(false, err)
            DebugLog.warn("A11yShot", "GLOBAL_ACTION_TAKE_SCREENSHOT returned false")
        }
        return ok
    }

    /**
     * Primary screenshot capture via AccessibilityService.takeScreenshot (API 30+).
     * Throttles calls and retries once on ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT.
     */
    suspend fun takeScreenshotBitmap(retryOnShortInterval: Boolean = true): KairosScreenshotResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            _screenshotHealthy.value = false
            _lastScreenshotStatus.value = "Unsupported (requires Android 11+)"
            return KairosScreenshotResult.Unsupported
        }
        return screenshotMutex.withLock {
            val now = System.currentTimeMillis()
            val waitMs = AgentConfig.SCREENSHOT_MIN_INTERVAL_MS - (now - lastScreenshotAtMs)
            if (waitMs > 0L) delay(waitMs)
            lastScreenshotAtMs = System.currentTimeMillis()

            val first = captureOnceApi30()
            if (first is KairosScreenshotResult.Failed &&
                first.code == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT &&
                retryOnShortInterval
            ) {
                DebugLog.info("A11yShot", "Interval too short; retrying after 1.2s")
                delay(1_200L)
                lastScreenshotAtMs = System.currentTimeMillis()
                return@withLock captureOnceApi30()
            }
            first
        }
    }

    private suspend fun captureOnceApi30(): KairosScreenshotResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return KairosScreenshotResult.Unsupported
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val hb = screenshot.hardwareBuffer
                            val cs = screenshot.colorSpace
                            val bmp = try {
                                Bitmap.wrapHardwareBuffer(hb, cs)?.copy(Bitmap.Config.ARGB_8888, false)
                            } catch (t: Throwable) {
                                DebugLog.warn("A11yShot", "wrapHardwareBuffer failed: ${t.message}")
                                null
                            } finally {
                                hb.close()
                            }
                            if (bmp != null) {
                                updateScreenshotHealth(true, "OK (${bmp.width}x${bmp.height})", secure = false)
                                if (cont.isActive) cont.resume(KairosScreenshotResult.Success(bmp))
                            } else {
                                updateScreenshotHealth(false, "Bitmap conversion failed", secure = false)
                                if (cont.isActive) cont.resume(KairosScreenshotResult.Failed(-2, "Bitmap conversion failed"))
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            when (errorCode) {
                                ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> {
                                    DebugLog.warn("A11yShot", "secure window — continuing with tree only")
                                    updateScreenshotHealth(true, "Secure window (tree only)", secure = true)
                                    if (cont.isActive) cont.resume(KairosScreenshotResult.SecureWindow)
                                }
                                ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> {
                                    DebugLog.info("A11yShot", "Interval too short (code=$errorCode)")
                                    if (cont.isActive) cont.resume(KairosScreenshotResult.Failed(errorCode, "Interval too short"))
                                }
                                ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> {
                                    updateScreenshotHealth(false, "No accessibility screenshot access")
                                    DebugLog.warn("A11yShot", "No accessibility access for screenshot")
                                    if (cont.isActive) cont.resume(KairosScreenshotResult.Failed(errorCode, "No accessibility access"))
                                }
                                else -> {
                                    updateScreenshotHealth(false, "Error code $errorCode")
                                    DebugLog.warn("A11yShot", "takeScreenshot failed code=$errorCode")
                                    if (cont.isActive) cont.resume(KairosScreenshotResult.Failed(errorCode, "Error code $errorCode"))
                                }
                            }
                        }
                    }
                )
            } catch (t: Throwable) {
                updateScreenshotHealth(false, t.message ?: "Exception")
                DebugLog.warn("A11yShot", "takeScreenshot exception: ${t.message}")
                if (cont.isActive) cont.resume(KairosScreenshotResult.Failed(-1, t.message ?: "Exception"))
            }
        }
    }

    suspend fun captureJpegWithMarks(highlightId: Int? = null): ByteArray? {
        val result = takeScreenshotBitmap()
        if (result !is KairosScreenshotResult.Success) return null
        val bmp = result.bitmap
        val dm = resources.displayMetrics
        val marked = SetOfMarks.renderMarkedBitmap(
            source = bmp,
            nodes = _liveTree.value.nodes,
            screenWidthPx = dm.widthPixels,
            screenHeightPx = dm.heightPixels,
            highlightId = highlightId
        )
        return try {
            SetOfMarks.compressJpeg(marked)
        } finally {
            marked.recycle()
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    fun tapById(id: Int, preferNativeNode: Boolean = false): Boolean {
        val target = _liveTree.value.nodes.firstOrNull { it.id == id } ?: return false
        if (preferNativeNode) {
            val root = rootInActiveWindow
            val node = if (root != null) findNodeByBounds(root, target.bounds) else null
            if (node != null && clickSelfOrParent(node)) {
                DebugLog.info("A11y", "tapById($id) via ACTION_CLICK ok")
                return true
            }
        }
        return tapBounds(target.bounds)
    }

    /** Attempts AccessibilityNodeInfo.ACTION_CLICK only (no gesture fallback). */
    fun performActionClickById(id: Int): Boolean {
        val target = _liveTree.value.nodes.firstOrNull { it.id == id } ?: return false
        val root = rootInActiveWindow ?: return false
        val node = findNodeByBounds(root, target.bounds) ?: return false
        val ok = clickSelfOrParent(node)
        DebugLog.info("A11y", "performActionClickById($id) -> $ok")
        return ok
    }

    fun longPressById(id: Int): Boolean {
        val target = _liveTree.value.nodes.firstOrNull { it.id == id } ?: return false
        val cx = target.bounds.exactCenterX()
        val cy = target.bounds.exactCenterY()
        val path = Path().apply { moveTo(cx, cy) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 650L))
            .build()
        val ok = dispatchGesture(gesture, null, null)
        DebugLog.info("A11y", "longPress($id at ${cx.toInt()},${cy.toInt()}) -> $ok")
        return ok
    }

    /** Long-presses a visible item matching partial text/description (crucial for Forward/Copy menus). */
    fun longPressByText(query: String): String? {
        val clean = query.trim().lowercase()
        if (clean.isEmpty()) return null
        val snap = refreshTreeNow()
        // Prefer the last (newest) matching message in chat apps like Telegram/WhatsApp
        val target = snap.nodes.lastOrNull {
            it.text.lowercase() == clean || it.contentDescription.lowercase() == clean
        } ?: snap.nodes.lastOrNull {
            it.label.lowercase().contains(clean) ||
                it.text.lowercase().contains(clean) ||
                it.contentDescription.lowercase().contains(clean)
        } ?: return null

        val root = rootInActiveWindow
        val nativeNode = if (root != null) findNodeByBounds(root, target.bounds) else null
        val longClicked = nativeNode?.let { longClickSelfOrParent(it) } ?: false
        val ok = longClicked || longPressById(target.id)
        DebugLog.info("A11y", "longPressByText(\"$query\") -> \"${target.label}\" native=$longClicked ok=$ok")
        return if (ok) target.label else null
    }

    private fun longClickSelfOrParent(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops < 4) {
            if (cur.isLongClickable && cur.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return true
            cur = cur.parent
            hops++
        }
        return false
    }

    /** Triggers IME Enter / Search action on the focused or bottom-most input field (API 30+). */
    fun submitImeEnter(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
            DebugLog.info("A11y", "submitImeEnter on focused node ok")
            return true
        }
        val snap = refreshTreeNow()
        val edit = snap.nodes.filter { it.editable || it.className.contains("EditText", ignoreCase = true) }
            .maxByOrNull { it.bounds.bottom } ?: return false
        val node = findNodeByBounds(root, edit.bounds) ?: return false
        val ok = node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        DebugLog.info("A11y", "submitImeEnter on bottom input -> $ok")
        return ok
    }

    /** Waits for either targetText to appear on screen OR content/window change, up to timeoutMs. */
    suspend fun waitForUiChange(targetText: String? = null, timeoutMs: Long = 10_000L): Pair<Boolean, UiSnapshot> {
        val cleanTarget = targetText?.trim()?.lowercase().orEmpty()
        val startWin = _windowEventSeq.value
        val startContent = _contentEventSeq.value
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(1_000L, 18_000L)
        while (System.currentTimeMillis() < deadline) {
            delay(350L)
            val snap = refreshTreeNow()
            if (cleanTarget.isNotEmpty()) {
                val found = snap.nodes.any {
                    it.label.lowercase().contains(cleanTarget) ||
                        it.text.lowercase().contains(cleanTarget) ||
                        it.contentDescription.lowercase().contains(cleanTarget)
                }
                if (found) return true to snap
            } else if (_windowEventSeq.value > startWin || _contentEventSeq.value > startContent) {
                val quiet = System.currentTimeMillis() - _lastEventAtMs.value
                if (quiet >= 450L) return true to snap
            }
        }
        return false to refreshTreeNow()
    }

    fun tapBounds(bounds: Rect): Boolean {
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val path = Path().apply { moveTo(cx, cy) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 65L))
            .build()
        val ok = dispatchGesture(gesture, null, null)
        DebugLog.info("A11y", "tap(${cx.toInt()},${cy.toInt()}) -> $ok")
        return ok
    }

    fun swipe(sx: Float, sy: Float, ex: Float, ey: Float, durationMs: Long = 300L): Boolean {
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(100L, 1200L)))
            .build()
        val ok = dispatchGesture(gesture, null, null)
        DebugLog.info("A11y", "swipe(${sx.toInt()},${sy.toInt()} -> ${ex.toInt()},${ey.toInt()}) -> $ok")
        return ok
    }

    fun typeInto(id: Int, text: String): Boolean {
        val target = _liveTree.value.nodes.firstOrNull { it.id == id } ?: return false
        val root = rootInActiveWindow ?: return false
        val node = findNodeByBounds(root, target.bounds) ?: return false
        return setTextOrPaste(node, text)
    }

    fun scroll(direction: String, preferNativeAction: Boolean = false): Boolean {
        if (preferNativeAction) {
            val nativeOk = performNativeScroll(direction)
            if (nativeOk) {
                DebugLog.info("A11y", "scroll($direction) via native ACTION_SCROLL ok")
                return true
            }
        }
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val (sx, sy, ex, ey) = when (direction.lowercase()) {
            "up" -> listOf(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.72f)
            "left" -> listOf(w * 0.78f, h * 0.5f, w * 0.22f, h * 0.5f)
            "right" -> listOf(w * 0.22f, h * 0.5f, w * 0.78f, h * 0.5f)
            else -> listOf(w * 0.5f, h * 0.74f, w * 0.5f, h * 0.28f) // down
        }
        return swipe(sx, sy, ex, ey, 280L)
    }

    private fun performNativeScroll(direction: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val scrollNode = findFirstScrollable(root) ?: return false
        val action = when (direction.lowercase()) {
            "up", "left" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }
        return scrollNode.performAction(action)
    }

    private fun findFirstScrollable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            findFirstScrollable(node.getChild(i))?.let { return it }
        }
        return null
    }

    fun tapByText(query: String): String? {
        val clean = query.trim().lowercase()
        if (clean.isEmpty()) return null
        val snap = refreshTreeNow()
        val exact = snap.nodes.firstOrNull {
            it.text.lowercase() == clean || it.contentDescription.lowercase() == clean
        }
        val contains = exact ?: snap.nodes.firstOrNull {
            it.label.lowercase().contains(clean) ||
                it.text.lowercase().contains(clean) ||
                it.contentDescription.lowercase().contains(clean)
        }
        val target = contains ?: return null
        val root = rootInActiveWindow
        val nativeNode = if (root != null) findNodeByBounds(root, target.bounds) else null
        val clickedNative = nativeNode?.let { clickSelfOrParent(it) } ?: false
        val ok = clickedNative || tapBounds(target.bounds)
        DebugLog.info("A11y", "tapByText(\"$query\") -> \"${target.label}\" native=$clickedNative ok=$ok")
        return if (ok) target.label else null
    }

    /**
     * Finds and clicks Send button across English & localized variants (Malayalam, Hindi, Spanish, French, etc.)
     * plus common view IDs (WhatsApp / Telegram / Messages) and bottom-right clickable button fallback.
     * When [requireNonEmptyInput] is true, skips the tap if the active text field is empty so we never
     * accidentally hit WhatsApp's voice-note mic button.
     */
    fun tapSendButton(requireNonEmptyInput: Boolean = false): String? {
        if (requireNonEmptyInput && isInputFieldEmpty()) {
            DebugLog.warn("A11y", "tapSendButton() skipped: input field is empty (prevents hitting mic button)")
            return null
        }
        val snap = refreshTreeNow()
        val localizedSendLabels = setOf(
            "send", "send message", "send sms",
            "അയയ്ക്കുക", "സന്ദേശം അയയ്ക്കുക",
            "भेजें", "enviar", "envoyer", "senden", "invia"
        )
        val sendNode = snap.nodes.firstOrNull { node ->
            val vid = node.viewId.substringAfterLast("/").lowercase()
            val lbl = node.label.lowercase().trim()
            val desc = node.contentDescription.lowercase().trim()
            vid == "send" ||
                vid == "send_button" ||
                vid == "chat_send_button" ||
                vid.contains("send_btn") ||
                lbl in localizedSendLabels ||
                desc in localizedSendLabels
        } ?: snap.nodes.lastOrNull { node ->
            node.clickable && (
                node.contentDescription.contains("send", ignoreCase = true) ||
                    node.text.contains("send", ignoreCase = true) ||
                    node.viewId.contains("send", ignoreCase = true)
                )
        } ?: run {
            // Structural fallback: clickable icon immediately right of the bottom-most EditText
            val input = snap.nodes.filter { it.editable || it.className.contains("EditText", ignoreCase = true) }
                .maxByOrNull { it.bounds.bottom }
            if (input != null) {
                snap.nodes.filter {
                    it.clickable &&
                        !it.contentDescription.contains("voice", ignoreCase = true) &&
                        !it.viewId.contains("voice", ignoreCase = true) &&
                        it.bounds.left >= input.bounds.right - 20 &&
                        kotlin.math.abs(it.bounds.centerY() - input.bounds.centerY()) < 140
                }.maxByOrNull { it.bounds.right }
            } else null
        } ?: return null

        val root = rootInActiveWindow
        val nativeNode = if (root != null) findNodeByBounds(root, sendNode.bounds) else null
        val clickedNative = nativeNode?.let { clickSelfOrParent(it) } ?: false
        val ok = clickedNative || tapBounds(sendNode.bounds)
        DebugLog.info("A11y", "tapSendButton() -> \"${sendNode.label}\" id=${sendNode.viewId} ok=$ok")
        return if (ok) sendNode.label.ifBlank { sendNode.viewId.substringAfterLast("/").ifBlank { "Send" } } else null
    }

    /** Fallback: sends IME Enter/Send action directly on the active composer EditText. */
    fun triggerImeEnterOnBestField(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return false
        val snap = refreshTreeNow()
        val input = snap.nodes.filter {
            it.editable || it.className.contains("EditText", ignoreCase = true)
        }.maxByOrNull { it.bounds.bottom } ?: return false
        val root = rootInActiveWindow ?: return false
        val native = findNodeByBounds(root, input.bounds) ?: return false
        val ok = native.performAction(
            android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
        )
        DebugLog.info("A11y", "triggerImeEnterOnBestField() ok=$ok")
        return ok
    }

    fun getBestInputFieldText(): String? {
        val snap = refreshTreeNow()
        val editables = snap.nodes.filter {
            it.editable || it.className.contains("EditText", ignoreCase = true)
        }
        val target = editables.maxByOrNull { it.bounds.bottom } ?: return null
        return target.text
    }

    fun isInputFieldEmpty(): Boolean {
        val txt = getBestInputFieldText() ?: return true
        val lower = txt.trim().lowercase()
        return lower.isEmpty() || lower == "message" || lower == "type a message" || lower == "text message"
    }

    fun hasOutgoingBubbleContaining(message: String): Boolean {
        val clean = message.trim().lowercase()
        if (clean.isEmpty()) return false
        val snap = refreshTreeNow()
        val dm = resources.displayMetrics
        val minCenterX = dm.widthPixels * 0.35f
        return snap.nodes.any { node ->
            !node.editable &&
                node.text.lowercase().contains(clean) &&
                node.bounds.exactCenterX() >= minCenterX
        }
    }

    /**
     * Locates the in-chat Attach / Paperclip button by content description or view ID.
     */
    fun findAttachButton(): UiNode? {
        val snap = refreshTreeNow()
        return snap.nodes.firstOrNull { node ->
            val vid = node.viewId.substringAfterLast("/").lowercase()
            val desc = node.contentDescription.lowercase()
            val lbl = node.text.lowercase()
            vid == "input_attach_button" ||
                vid == "menuitem_attach" ||
                vid.contains("attach") ||
                desc == "attach" ||
                desc.contains("attach file") ||
                desc.contains("paperclip") ||
                lbl == "attach"
        }
    }

    /**
     * Locates the chat voice-note / microphone button strictly by node (view ID or content description)
     * before falling back to the bottom-right sibling of the message input field.
     */
    fun findVoiceMicButton(): UiNode? {
        val snap = refreshTreeNow()
        val byId = snap.nodes.lastOrNull { node ->
            val vid = node.viewId.substringAfterLast("/").lowercase()
            vid == "voice_note_btn" ||
                vid.contains("voice_note") ||
                vid == "mic_button" ||
                vid.contains("record_audio")
        }
        if (byId != null) return byId

        val byDesc = snap.nodes.lastOrNull { node ->
            val desc = node.contentDescription.lowercase()
            desc.contains("voice message") ||
                desc.contains("record voice") ||
                desc.contains("voice note") ||
                desc.contains("hold to record") ||
                desc == "microphone" ||
                desc == "mic"
        }
        if (byDesc != null) return byDesc

        val input = snap.nodes.filter { it.editable || it.className.contains("EditText", ignoreCase = true) }
            .maxByOrNull { it.bounds.bottom }
        if (input != null) {
            return snap.nodes.filter {
                it.clickable &&
                    !it.contentDescription.contains("send", ignoreCase = true) &&
                    !it.viewId.contains("send", ignoreCase = true) &&
                    it.bounds.left >= input.bounds.right - 24 &&
                    kotlin.math.abs(it.bounds.centerY() - input.bounds.centerY()) < 160
            }.maxByOrNull { it.bounds.right }
        }
        return null
    }

    /**
     * Searches a share picker by contact name AND normalized phone digits using ACTION_SET_TEXT,
     * scrolling the list if needed until a matching row is tapped.
     */
    suspend fun findAndTapContactInPicker(contactName: String, phone: String): String? {
        val cleanName = contactName.trim()
        val cleanDigits = phone.filter { it.isDigit() }
        val lastDigits = if (cleanDigits.length >= 7) cleanDigits.takeLast(7) else cleanDigits

        fun matchRow(): String? {
            val snap = refreshTreeNow()
            val hit = snap.nodes.firstOrNull { node ->
                if (node.editable) return@firstOrNull false
                val txt = node.text.trim()
                val desc = node.contentDescription.trim()
                val blob = "$txt $desc"
                val nameMatch = cleanName.isNotBlank() &&
                    (txt.equals(cleanName, ignoreCase = true) ||
                        txt.contains(cleanName, ignoreCase = true) ||
                        desc.contains(cleanName, ignoreCase = true))
                val nodeDigits = blob.filter { it.isDigit() }
                val phoneMatch = lastDigits.length >= 6 && nodeDigits.contains(lastDigits)
                (nameMatch || phoneMatch) && node.bounds.top > 120
            } ?: return null
            val root = rootInActiveWindow
            val native = if (root != null) findNodeByBounds(root, hit.bounds) else null
            val clicked = native?.let { clickSelfOrParent(it) } ?: false
            val ok = clicked || tapBounds(hit.bounds)
            return if (ok) hit.label.ifBlank { cleanName } else null
        }

        // First scan current visible list
        matchRow()?.let { return it }

        // Open search bar & type query using ACTION_SET_TEXT (name first, then phone digits if needed)
        val queries = buildList {
            if (cleanName.isNotBlank()) add(cleanName)
            if (cleanDigits.length >= 6 && !cleanDigits.equals(cleanName, ignoreCase = true)) {
                add(if (cleanDigits.length > 10) cleanDigits.takeLast(10) else cleanDigits)
            }
        }
        for (query in queries) {
            val snap = refreshTreeNow()
            val hasSearchField = snap.nodes.any { it.editable || it.className.contains("EditText", ignoreCase = true) }
            if (!hasSearchField) {
                tapByText("Search")
                delay(350L)
            }
            val typed = typeIntoBestField(query)
            DebugLog.info("A11y", "Picker search ACTION_SET_TEXT query=\"$query\" typed=$typed")
            delay(550L)
            matchRow()?.let { return it }
            // Scroll down up to 3 pages in case contact is below fold
            repeat(3) {
                scroll("down", preferNativeAction = true)
                delay(450L)
                matchRow()?.let { return it }
            }
        }
        return null
    }

    /**
     * Dispatches a continuous hold gesture stroke (API 26+ willContinue chunks) at (cx, cy)
     * until [shouldContinue] returns false or [maxDurationMs] elapses.
     * Uses safe per-chunk durations within platform limits and logs chunk count + cancel reason.
     */
    suspend fun holdGestureAt(
        cx: Float,
        cy: Float,
        maxDurationMs: Long = 60_000L,
        shouldContinue: () -> Boolean
    ): Boolean {
        val startMs = System.currentTimeMillis()
        val platformMax = runCatching { GestureDescription.getMaxGestureDuration() }.getOrDefault(60_000L)
        val chunkMs = 450L.coerceAtMost(platformMax.coerceAtLeast(100L))
        var stroke: GestureDescription.StrokeDescription? = null
        var dispatchedAny = false
        var chunks = 0
        var cancelReason = "none"

        while (System.currentTimeMillis() - startMs < maxDurationMs) {
            val keepGoing = shouldContinue() && (System.currentTimeMillis() - startMs + chunkMs < maxDurationMs)
            // Tiny 0.5px oscillation keeps some OEM touch drivers treating the hold as live without sliding to lock/cancel
            val jitter = if (chunks % 2 == 0) 0f else 0.5f
            val path = Path().apply { moveTo(cx + jitter, cy) }
            stroke = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && stroke != null) {
                stroke.continueStroke(path, 0L, chunkMs, keepGoing)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                GestureDescription.StrokeDescription(path, 0L, chunkMs, keepGoing)
            } else {
                GestureDescription.StrokeDescription(path, 0L, chunkMs)
            }
            val desc = GestureDescription.Builder().addStroke(stroke).build()
            val result = suspendCancellableCoroutine<Int> { cont ->
                val ok = dispatchGesture(desc, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(1)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(-1)
                    }
                }, null)
                if (!ok && cont.isActive) cont.resume(0)
            }
            chunks++
            when (result) {
                1 -> dispatchedAny = true
                -1 -> {
                    cancelReason = "onCancelled_at_chunk_$chunks"
                    break
                }
                else -> {
                    cancelReason = "dispatchReturnedFalse_at_chunk_$chunks"
                    break
                }
            }
            if (!keepGoing) break
        }
        val elapsed = System.currentTimeMillis() - startMs
        DebugLog.info(
            "A11y",
            "holdGestureAt(${cx.toInt()},${cy.toInt()}) elapsed=${elapsed}ms chunks=$chunks cancel=$cancelReason ok=$dispatchedAny"
        )
        return dispatchedAny
    }

    /** Counts outgoing audio / voice-note bubbles on screen (Play button, SeekBar, or duration label). */
    fun countOutgoingAudioBubbles(): Int {
        val snap = refreshTreeNow()
        val dm = resources.displayMetrics
        val minCenterX = dm.widthPixels * 0.32f
        val durationRegex = Regex("""^\d{1,2}:\d{2}$""")
        return snap.nodes.count { node ->
            val desc = node.contentDescription.lowercase()
            val vid = node.viewId.substringAfterLast("/").lowercase()
            val isRightSide = node.bounds.exactCenterX() >= minCenterX
            val isAudioHint = desc.contains("play voice") ||
                desc.contains("voice message") ||
                desc.contains("audio") ||
                vid.contains("audio") ||
                vid.contains("voice") ||
                durationRegex.matches(node.text.trim())
            isRightSide && isAudioHint
        }
    }

    fun typeIntoBestField(text: String, preferredId: Int? = null): Boolean {
        if (preferredId != null) {
            return typeInto(preferredId, text)
        }
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            if (setTextOrPaste(focused, text)) return true
        }
        val snap = refreshTreeNow()
        val editables = snap.nodes.filter {
            it.editable || it.className.contains("EditText", ignoreCase = true)
        }
        val target = editables.maxByOrNull { it.bounds.bottom } ?: return false
        return typeInto(target.id, text)
    }

    fun pasteClipboardIntoBestField(): Boolean {
        val clip = DeviceIntents.readClipboard(this)
        if (clip.isBlank()) return false
        return typeIntoBestField(clip, preferredId = null)
    }

    /** Reads text from a specific node ID or currently focused text selection (Android 10+ friendly). */
    fun readSelectedOrMatchingText(preferredId: Int? = null): String {
        val snap = refreshTreeNow()
        if (preferredId != null) {
            val match = snap.nodes.firstOrNull { it.id == preferredId }
            val txt = match?.text?.ifBlank { match.contentDescription }.orEmpty()
            if (txt.isNotBlank()) return txt
        }
        val root = rootInActiveWindow ?: return ""
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null) {
            val selStart = focused.textSelectionStart
            val selEnd = focused.textSelectionEnd
            val full = focused.text?.toString().orEmpty()
            if (selStart >= 0 && selEnd > selStart && selEnd <= full.length) {
                return full.substring(selStart, selEnd)
            }
            if (full.isNotBlank()) return full
        }
        return ""
    }

    /**
     * Pastes clipboard into a matching selector node (by id or hint/label) or best editable field,
     * then reads the field back to verify the pasted content is present.
     */
    fun pasteClipboardIntoTarget(preferredId: Int? = null, fieldHint: String? = null): Pair<Boolean, String> {
        val clip = DeviceIntents.readClipboard(this)
        val snap = refreshTreeNow()
        val editables = snap.nodes.filter {
            it.editable || it.className.contains("EditText", ignoreCase = true)
        }
        val targetNode = when {
            preferredId != null -> snap.nodes.firstOrNull { it.id == preferredId }
            !fieldHint.isNullOrBlank() -> editables.firstOrNull {
                it.text.contains(fieldHint, ignoreCase = true) ||
                    it.contentDescription.contains(fieldHint, ignoreCase = true) ||
                    it.viewId.contains(fieldHint, ignoreCase = true)
            } ?: editables.maxByOrNull { it.bounds.bottom }
            else -> editables.maxByOrNull { it.bounds.bottom }
        }
        val pasted = if (clip.isNotBlank()) {
            typeIntoBestField(clip, preferredId = targetNode?.id ?: preferredId)
        } else {
            val root = rootInActiveWindow
            val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            focused?.performAction(AccessibilityNodeInfo.ACTION_PASTE) == true
        }
        val afterSnap = refreshTreeNow()
        val afterText = targetNode?.let { tgt ->
            afterSnap.nodes.firstOrNull { it.id == tgt.id || (tgt.viewId.isNotBlank() && it.viewId == tgt.viewId) }
                ?.text.orEmpty()
        } ?: afterSnap.nodes.firstOrNull { it.editable }?.text.orEmpty()
        return pasted to afterText
    }

    fun copyLinkFromScreen(keyword: String? = null): String? {
        val snap = refreshTreeNow()
        val urlRegex = Regex("""(?:https?|ftp)://[^\s"'<>()]+|magnet:\?[^\s"'<>]+""")
        // Collect ALL matches in screen order; newest bot messages appear at the bottom!
        val candidates = mutableListOf<String>()
        for (n in snap.nodes) {
            val blob = "${n.text} ${n.contentDescription}".trim()
            for (m in urlRegex.findAll(blob)) {
                val clean = m.value.trimEnd('.', ',', ';', ')', ']')
                if (clean.isNotBlank()) candidates.add(clean)
            }
        }
        val chosen = if (!keyword.isNullOrBlank()) {
            candidates.lastOrNull { it.contains(keyword, ignoreCase = true) } ?: candidates.lastOrNull()
        } else {
            candidates.lastOrNull()
        }
        if (chosen != null) {
            DeviceIntents.writeClipboard(this, chosen)
            DebugLog.info("A11y", "Copied link from screen (${candidates.size} found, picked newest): ${chosen.take(90)}")
        }
        return chosen
    }

    private fun clickSelfOrParent(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops < 4) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            cur = cur.parent
            hops++
        }
        return false
    }

    private fun setTextOrPaste(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            DebugLog.info("A11y", "setTextOrPaste via ACTION_SET_TEXT ok")
            return true
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("KairosInput", text))
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val pasted = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        DebugLog.info("A11y", "setTextOrPaste via clipboard paste -> $pasted")
        return pasted
    }

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun pressRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun openNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    fun openQuickSettings(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
    fun lockScreen(): Boolean = performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)

    fun tapAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun collectNodeCandidates(): List<com.kairos.agent.teach.NodeCandidate> {
        val root = rootInActiveWindow ?: return emptyList()
        val dm = resources.displayMetrics
        val sw = dm.widthPixels.coerceAtLeast(1).toFloat()
        val sh = dm.heightPixels.coerceAtLeast(1).toFloat()
        val out = mutableListOf<com.kairos.agent.teach.NodeCandidate>()
        var idxCounter = 0

        fun parentSig(node: AccessibilityNodeInfo?): String {
            val parts = mutableListOf<String>()
            var cur = runCatching { node?.parent }.getOrNull()
            var d = 0
            while (cur != null && d < 3) {
                val cls = cur.className?.toString()?.substringAfterLast(".").orEmpty()
                val id = cur.viewIdResourceName?.substringAfterLast("/").orEmpty()
                parts.add(if (id.isNotBlank()) "$cls#$id" else cls)
                cur = runCatching { cur.parent }.getOrNull()
                d++
            }
            return parts.joinToString(">")
        }

        fun walk(node: AccessibilityNodeInfo?, pathKey: String, siblingIdx: Int, depth: Int) {
            if (node == null || depth > 18 || out.size >= 180) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val txt = node.text?.toString().orEmpty().trim()
            val desc = node.contentDescription?.toString().orEmpty().trim()
            val vid = node.viewIdResourceName.orEmpty()
            val interesting = node.isClickable || node.isEditable || node.isScrollable ||
                txt.isNotEmpty() || desc.isNotEmpty() || vid.isNotEmpty()
            if (interesting && rect.width() > 4 && rect.height() > 4) {
                out.add(
                    com.kairos.agent.teach.NodeCandidate(
                        key = pathKey,
                        viewIdResourceName = vid,
                        text = txt,
                        contentDescription = desc,
                        className = node.className?.toString().orEmpty(),
                        parentSignature = parentSig(node),
                        siblingIndex = siblingIdx,
                        relLeft = (rect.left / sw).coerceIn(0f, 1f),
                        relTop = (rect.top / sh).coerceIn(0f, 1f),
                        relRight = (rect.right / sw).coerceIn(0f, 1f),
                        relBottom = (rect.bottom / sh).coerceIn(0f, 1f),
                        clickable = node.isClickable,
                        editable = node.isEditable,
                        scrollable = node.isScrollable
                    )
                )
                idxCounter++
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i), "$pathKey.$i", i, depth + 1)
            }
        }
        walk(root, "0", 0, 0)
        return out
    }

    fun findNodeByCandidateKey(key: String): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = rootInActiveWindow ?: return null
        val parts = key.split(".").drop(1)
        for (p in parts) {
            val childIdx = p.toIntOrNull() ?: return null
            if (childIdx !in 0 until (cur?.childCount ?: 0)) return null
            cur = cur?.getChild(childIdx)
        }
        return cur
    }

    fun candidateToRect(candidate: com.kairos.agent.teach.NodeCandidate): Rect {
        val dm = resources.displayMetrics
        val sw = dm.widthPixels.toFloat()
        val sh = dm.heightPixels.toFloat()
        return Rect(
            (candidate.relLeft * sw).toInt(),
            (candidate.relTop * sh).toInt(),
            (candidate.relRight * sw).toInt(),
            (candidate.relBottom * sh).toInt()
        )
    }

    fun clickNodeOrBounds(node: AccessibilityNodeInfo, bounds: Rect): Boolean =
        clickSelfOrParent(node) || tapBounds(bounds)

    fun setTextOnNode(node: AccessibilityNodeInfo, text: String): Boolean =
        setTextOrPaste(node, text)

    private fun findNodeByBounds(node: AccessibilityNodeInfo?, target: Rect): AccessibilityNodeInfo? {
        if (node == null) return null
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r == target && (node.isEditable || node.isFocusable || node.isClickable)) return node
        for (i in 0 until node.childCount) {
            findNodeByBounds(node.getChild(i), target)?.let { return it }
        }
        return null
    }

    companion object {
        @Volatile
        var instance: AgentAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _liveTree = MutableStateFlow(UiSnapshot())
        val liveTree: StateFlow<UiSnapshot> = _liveTree.asStateFlow()

        private val _windowEventSeq = MutableStateFlow(0L)
        val windowEventSeq: StateFlow<Long> = _windowEventSeq.asStateFlow()

        private val _contentEventSeq = MutableStateFlow(0L)
        val contentEventSeq: StateFlow<Long> = _contentEventSeq.asStateFlow()

        private val _scrollEventSeq = MutableStateFlow(0L)
        val scrollEventSeq: StateFlow<Long> = _scrollEventSeq.asStateFlow()

        private val _lastEventAtMs = MutableStateFlow(0L)
        val lastEventAtMs: StateFlow<Long> = _lastEventAtMs.asStateFlow()

        private val _lastWindowTitle = MutableStateFlow("")
        val lastWindowTitle: StateFlow<String> = _lastWindowTitle.asStateFlow()

        private val _lastScrollSignature = MutableStateFlow("")
        val lastScrollSignature: StateFlow<String> = _lastScrollSignature.asStateFlow()

        private val _screenshotHealthy = MutableStateFlow(false)
        val screenshotHealthy: StateFlow<Boolean> = _screenshotHealthy.asStateFlow()

        private val _lastScreenshotStatus = MutableStateFlow("Not tested")
        val lastScreenshotStatus: StateFlow<String> = _lastScreenshotStatus.asStateFlow()

        private val _lastSecureWindow = MutableStateFlow(false)
        val lastSecureWindow: StateFlow<Boolean> = _lastSecureWindow.asStateFlow()

        internal fun updateScreenshotHealth(healthy: Boolean, status: String, secure: Boolean = false) {
            _screenshotHealthy.value = healthy
            _lastScreenshotStatus.value = status
            _lastSecureWindow.value = secure
        }

        /** Compact 16x16 luma hash for screenshot diff tie-breaker when UI tree is inconclusive. */
        fun computeLumaHash(bmp: Bitmap): Long {
            val scaled = Bitmap.createScaledBitmap(bmp, 8, 8, true)
            return try {
                var sum = 0L
                val lumas = IntArray(64)
                var idx = 0
                for (y in 0 until 8) {
                    for (x in 0 until 8) {
                        val px = scaled.getPixel(x, y)
                        val luma = ((px shr 16 and 0xFF) * 3 + (px shr 8 and 0xFF) * 6 + (px and 0xFF)) / 10
                        lumas[idx++] = luma
                        sum += luma
                    }
                }
                val avg = sum / 64L
                var bits = 0L
                for (i in 0 until 64) {
                    if (lumas[i] >= avg) bits = bits or (1L shl i)
                }
                bits
            } finally {
                if (scaled !== bmp && !scaled.isRecycled) scaled.recycle()
            }
        }
    }
}
