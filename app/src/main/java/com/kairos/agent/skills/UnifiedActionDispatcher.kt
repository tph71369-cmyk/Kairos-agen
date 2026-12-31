package com.kairos.agent.skills

import android.content.Context
import android.media.AudioManager
import android.view.KeyEvent
import android.widget.Toast
import com.kairos.agent.core.DebugLog
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.tasks.TaskRepository
import com.kairos.agent.ui.LiveAssistantOverlayService

/**
 * Single source of truth dispatcher shared by Hand Gestures, Eye/Head Gestures, Voice commands,
 * Custom Gesture Mappings, and Per-App Gesture Profiles.
 */
object UnifiedActionDispatcher {

    private val MEDIA_PACKAGES = setOf(
        "com.google.android.youtube",
        "org.videolan.vlc",
        "com.netflix.mediaclient",
        "com.spotify.music",
        "in.startv.hotstar",
        "com.mxtech.videoplayer.ad"
    )

    private val PDF_READER_PACKAGES = setOf(
        "com.adobe.reader",
        "com.google.android.apps.docs",
        "com.amazon.kindle",
        "org.koreader.launcher",
        "com.foxit.mobile.pdf.lite",
        "com.microsoft.office.officehubrow",
        "com.android.chrome"
    )

    fun resolveEffectiveProfile(settings: GestureSettings, foregroundPkg: String): GestureProfile {
        if (settings.profile != GestureProfile.AUTO_BY_APP) return settings.profile
        val pkg = foregroundPkg.lowercase()
        return when {
            pkg in MEDIA_PACKAGES -> GestureProfile.MEDIA
            pkg in PDF_READER_PACKAGES -> GestureProfile.PDF_READER
            else -> GestureProfile.STUDY
        }
    }

    fun dispatchHandGesture(context: Context, gesture: HandGestureType): String {
        val cfg = GestureConfigStore.load(context)
        val label = "Hand:${gesture.label}"
        val custom = cfg.customHandActions[gesture]
        if (custom != null && custom != GestureActionType.DEFAULT) {
            return executeAction(context, custom, label)
        }
        val fgPkg = AgentAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString().orEmpty()
        val profile = resolveEffectiveProfile(cfg, fgPkg)

        // Per-app profile smart overrides
        if (profile == GestureProfile.MEDIA) {
            when (gesture) {
                HandGestureType.OPEN_PALM -> return executeAction(context, GestureActionType.MEDIA_PLAY_PAUSE, label)
                HandGestureType.SWIPE_UP -> return executeAction(context, GestureActionType.VOLUME_UP, label)
                HandGestureType.SWIPE_DOWN -> return executeAction(context, GestureActionType.VOLUME_DOWN, label)
                HandGestureType.PALM_PUSH -> return executeAction(context, GestureActionType.MUTE_AUDIO, label)
                else -> Unit
            }
        } else if (profile == GestureProfile.PDF_READER) {
            when (gesture) {
                HandGestureType.SWIPE_LEFT, HandGestureType.SWIPE_UP, HandGestureType.PINCH_SCROLL_UP ->
                    return executeAction(context, GestureActionType.SCROLL_UP, label)
                HandGestureType.SWIPE_RIGHT, HandGestureType.SWIPE_DOWN, HandGestureType.PINCH_SCROLL_DOWN ->
                    return executeAction(context, GestureActionType.SCROLL_DOWN, label)
                HandGestureType.PINCH -> return executeAction(context, GestureActionType.EXPLAIN_SCREENSHOT, label)
                else -> Unit
            }
        }

        val defaultAction = when (gesture) {
            HandGestureType.OPEN_PALM -> GestureActionType.PAUSE_RESUME
            HandGestureType.V_SIGN -> GestureActionType.OPEN_ASSISTANT
            HandGestureType.PINCH, HandGestureType.SCISSOR -> GestureActionType.TAKE_SCREENSHOT
            HandGestureType.FIST -> GestureActionType.START_FOCUS_25
            HandGestureType.THUMBS_UP -> GestureActionType.COMPLETE_TASK
            HandGestureType.THUMBS_DOWN -> GestureActionType.STUCK_HINT
            HandGestureType.POINTING -> GestureActionType.SHOW_TASK
            HandGestureType.SWIPE_LEFT -> GestureActionType.NEXT_TASK
            HandGestureType.SWIPE_RIGHT -> GestureActionType.PREV_TASK
            HandGestureType.BOTH_HANDS_RAISED -> GestureActionType.START_BREAK
            HandGestureType.OK_SIGN -> GestureActionType.COMPLETE_TASK
            HandGestureType.SHAKA -> GestureActionType.TOGGLE_AMBIENT
            HandGestureType.THREE_FINGERS -> GestureActionType.START_FOCUS_45
            HandGestureType.FOUR_FINGERS -> GestureActionType.READ_TASK_ALOUD
            HandGestureType.WAVE -> GestureActionType.DISMISS_OVERLAY
            HandGestureType.TWO_HAND_CROSS -> GestureActionType.ACTIVATE_LOCKDOWN
            HandGestureType.PALM_PUSH -> GestureActionType.MUTE_AUDIO
            HandGestureType.SWIPE_UP -> GestureActionType.VOLUME_UP
            HandGestureType.SWIPE_DOWN -> GestureActionType.VOLUME_DOWN
            HandGestureType.SNAP -> GestureActionType.LISTEN_VOICE
            HandGestureType.PINCH_SCROLL_UP -> GestureActionType.SCROLL_UP
            HandGestureType.PINCH_SCROLL_DOWN -> GestureActionType.SCROLL_DOWN
        }
        return executeAction(context, defaultAction, label)
    }

    fun dispatchEyeGesture(context: Context, gesture: EyeGestureType): String {
        val cfg = GestureConfigStore.load(context)
        val label = "Eye:${gesture.label}"
        val custom = cfg.customEyeActions[gesture]
        if (custom != null && custom != GestureActionType.DEFAULT) {
            return executeAction(context, custom, label)
        }
        val fgPkg = AgentAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString().orEmpty()
        val profile = resolveEffectiveProfile(cfg, fgPkg)

        if (profile == GestureProfile.PDF_READER) {
            when (gesture) {
                EyeGestureType.LEFT_WINK -> return executeAction(context, GestureActionType.SCROLL_UP, label)
                EyeGestureType.RIGHT_WINK -> return executeAction(context, GestureActionType.SCROLL_DOWN, label)
                else -> Unit
            }
        }

        val defaultAction = when (gesture) {
            EyeGestureType.DOUBLE_BLINK -> GestureActionType.TAKE_SCREENSHOT
            EyeGestureType.LONG_BLINK -> GestureActionType.PAUSE_RESUME
            EyeGestureType.LOOK_LEFT -> GestureActionType.PREV_TASK
            EyeGestureType.LOOK_RIGHT -> GestureActionType.NEXT_TASK
            EyeGestureType.LOOK_UP -> GestureActionType.OPEN_ASSISTANT
            EyeGestureType.LOOK_DOWN -> GestureActionType.SHOW_TASK
            EyeGestureType.TRIPLE_BLINK -> GestureActionType.EMERGENCY_STOP
            EyeGestureType.LEFT_WINK -> GestureActionType.SCROLL_UP
            EyeGestureType.RIGHT_WINK -> GestureActionType.SCROLL_DOWN
            EyeGestureType.HEAD_NOD -> GestureActionType.COMPLETE_TASK
            EyeGestureType.HEAD_SHAKE -> GestureActionType.DISMISS_OVERLAY
            EyeGestureType.HEAD_TILT_LEFT -> GestureActionType.PREV_TASK
            EyeGestureType.HEAD_TILT_RIGHT -> GestureActionType.NEXT_TASK
            EyeGestureType.EYEBROW_RAISE -> GestureActionType.STUCK_HINT
            EyeGestureType.YAWN -> GestureActionType.START_BREAK
        }
        return executeAction(context, defaultAction, label)
    }

    fun executeAction(context: Context, action: GestureActionType, source: String): String {
        return when (action) {
            GestureActionType.DEFAULT, GestureActionType.NONE -> "$source -> Ignored"
            GestureActionType.TAKE_SCREENSHOT -> takeAndSaveScreenshot(context, source)
            GestureActionType.START_FOCUS_25 -> startFocusSession(context, source, 25)
            GestureActionType.START_FOCUS_45 -> startFocusSession(context, source, 45)
            GestureActionType.PAUSE_RESUME -> toggleStudyTimer(context, source)
            GestureActionType.START_BREAK -> startBreakSession(context, source)
            GestureActionType.COMPLETE_TASK -> completeCurrentTask(context, source)
            GestureActionType.NEXT_TASK -> navigateTask(context, next = true, source = source)
            GestureActionType.PREV_TASK -> navigateTask(context, next = false, source = source)
            GestureActionType.SHOW_TASK -> showCurrentTask(context, source)
            GestureActionType.READ_TASK_ALOUD -> readTaskAloud(context, source)
            GestureActionType.STUCK_HINT -> triggerStuckAssistance(context, source)
            GestureActionType.OPEN_ASSISTANT -> openAssistant(context, source)
            GestureActionType.DISMISS_OVERLAY -> dismissOverlay(context, source)
            GestureActionType.LISTEN_VOICE -> startVoiceListening(context, source)
            GestureActionType.SCROLL_UP -> scrollScreen(context, "up", source)
            GestureActionType.SCROLL_DOWN -> scrollScreen(context, "down", source)
            GestureActionType.VOLUME_UP -> adjustVolume(context, AudioManager.ADJUST_RAISE, source)
            GestureActionType.VOLUME_DOWN -> adjustVolume(context, AudioManager.ADJUST_LOWER, source)
            GestureActionType.MEDIA_PLAY_PAUSE -> toggleMediaPlayPause(context, source)
            GestureActionType.MUTE_AUDIO -> muteAllAudio(context, source)
            GestureActionType.TOGGLE_AMBIENT -> toggleAmbientAudio(context, source)
            GestureActionType.ACTIVATE_LOCKDOWN -> activateLockdown(context, source)
            GestureActionType.EMERGENCY_STOP -> emergencyStop(context, source)
            GestureActionType.EXPLAIN_SCREENSHOT -> explainScreenshot(context, source)
            GestureActionType.QUIZ_ME -> triggerQuizPrompt(context, source)
        }
    }

    fun toggleStudyTimer(context: Context, source: String): String {
        val state = StudySessionManager.togglePauseResume(context)
        notifyQuick(context, state.lastCoachMessage)
        return "$source -> ${state.lastCoachMessage}"
    }

    fun startFocusSession(context: Context, source: String, minutes: Int = StudySessionManager.DEFAULT_FOCUS_MINUTES): String {
        val state = StudySessionManager.startFocus(context, minutes = minutes, activateBlocker = true)
        notifyQuick(context, state.lastCoachMessage)
        return "$source -> ${state.lastCoachMessage}"
    }

    fun startBreakSession(context: Context, source: String, minutes: Int = StudySessionManager.DEFAULT_BREAK_MINUTES): String {
        val state = StudySessionManager.startBreak(context, minutes = minutes)
        notifyQuick(context, state.lastCoachMessage)
        return "$source -> ${state.lastCoachMessage}"
    }

    fun openAssistant(context: Context, source: String): String {
        runCatching {
            LiveAssistantOverlayService.start(context)
            LiveAssistantOverlayService.postExternalStatus("Assistant ready ($source)")
        }
        DebugLog.info("UnifiedAction", "$source -> open assistant overlay")
        return "$source -> Assistant opened"
    }

    fun dismissOverlay(context: Context, source: String): String {
        LiveAssistantOverlayService.postExternalStatus("Dismissed ($source)")
        notifyQuick(context, "Action cancelled")
        return "$source -> Dismissed"
    }

    fun takeAndSaveScreenshot(context: Context, source: String): String {
        val a11y = AgentAccessibilityService.instance
        if (a11y == null) {
            val err = "Screenshot failed: Accessibility service not enabled"
            FrontGestureWatcher.recordScreenshotResult(false, "a11y_disconnected")
            LiveAssistantOverlayService.postExternalStatus(err)
            notifyQuick(context, err)
            return "$source -> $err"
        }
        val dispatched = a11y.takeGlobalScreenshot()
        val msg = if (dispatched) "Saving screenshot to Pictures/Kairos..." else "Screenshot failed to start"
        LiveAssistantOverlayService.postExternalStatus(msg)
        return "$source -> $msg"
    }

    fun completeCurrentTask(context: Context, source: String): String {
        val repo = TaskRepository.getInstance(context)
        val done = repo.completeCurrentTask()
        val msg = if (done != null) {
            StudyWellnessEngine.awardStudyXp(
                context = context,
                xpDelta = 15,
                todayFocusMinutes = repo.getDailySummary().focusMinutes,
                dailyGoalMinutes = DistractionMonitor.loadConfig(context).dailyStudyGoalMinutes
            )
            val next = repo.currentTask()?.takeIf { !it.isCompleted }
            if (next != null) "Completed \"${done.title}\" (+15 XP). Next: \"${next.title}\""
            else "Completed \"${done.title}\" (+15 XP). All tasks done!"
        } else {
            "No pending task to complete."
        }
        LiveAssistantOverlayService.postExternalStatus(msg)
        notifyQuick(context, msg)
        return "$source -> $msg"
    }

    fun readTaskAloud(context: Context, source: String): String {
        val task = TaskRepository.getInstance(context).currentTask()
        val msg = if (task != null) "Current task: ${task.title}. Priority: ${task.priority.label}."
        else "You have no active task right now."
        StudyCoachMonitor.speakText(context, msg)
        LiveAssistantOverlayService.postExternalStatus(msg)
        return "$source -> $msg"
    }

    fun triggerStuckAssistance(context: Context, source: String, topic: String? = null): String {
        val hint = StudySessionManager.nextStuckHint(context, topicOverride = topic)
        LiveAssistantOverlayService.start(context)
        LiveAssistantOverlayService.postExternalStatus(hint)
        StudyCoachMonitor.speakText(context, hint)
        return "$source -> $hint"
    }

    fun showCurrentTask(context: Context, source: String): String {
        val task = TaskRepository.getInstance(context).currentTask()
        val timer = StudySessionManager.state.value
        val msg = if (task != null) {
            val timerSuffix = if (timer.mode != StudyMode.IDLE) " (${timer.mode.name} ${timer.formattedRemaining()})" else ""
            "Current task: \"${task.title}\" [${task.priority.label}]$timerSuffix"
        } else {
            "No active task. Add one in Study or say \"add task ...\""
        }
        LiveAssistantOverlayService.start(context)
        LiveAssistantOverlayService.postExternalStatus(msg)
        return "$source -> $msg"
    }

    fun navigateTask(context: Context, next: Boolean, source: String): String {
        val repo = TaskRepository.getInstance(context)
        val selected = if (next) repo.selectNextTask() else repo.selectPreviousTask()
        val msg = if (selected != null) "Task: \"${selected.title}\" [${selected.priority.label}]"
        else "No tasks available."
        LiveAssistantOverlayService.postExternalStatus(msg)
        notifyQuick(context, msg)
        return "$source -> $msg"
    }

    private fun scrollScreen(context: Context, direction: String, source: String): String {
        val ok = AgentAccessibilityService.instance?.scroll(direction, preferNativeAction = true) ?: false
        val msg = if (ok) "Scrolled $direction" else "Scroll failed (enable Accessibility)"
        LiveAssistantOverlayService.postExternalStatus(msg)
        return "$source -> $msg"
    }

    private fun adjustVolume(context: Context, direction: Int, source: String): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return "$source -> No AudioManager"
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        val label = if (direction == AudioManager.ADJUST_RAISE) "Volume up" else "Volume down"
        return "$source -> $label"
    }

    private fun toggleMediaPlayPause(context: Context, source: String): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return "$source -> No AudioManager"
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        return "$source -> Media play/pause"
    }

    private fun muteAllAudio(context: Context, source: String): String {
        AmbientAudioEngine.stop()
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
        notifyQuick(context, "Audio & ambient noise muted")
        return "$source -> Muted"
    }

    private fun toggleAmbientAudio(context: Context, source: String): String {
        val playing = AmbientAudioEngine.toggle()
        val msg = if (playing) "Ambient ${AmbientAudioEngine.state.value.track.label} ON" else "Ambient audio OFF"
        LiveAssistantOverlayService.postExternalStatus(msg)
        notifyQuick(context, msg)
        return "$source -> $msg"
    }

    private fun startVoiceListening(context: Context, source: String): String {
        LiveAssistantOverlayService.start(context)
        LiveAssistantOverlayService.postExternalStatus("Voice ready — tap mic ($source)")
        return "$source -> Voice ready"
    }

    private fun activateLockdown(context: Context, source: String): String {
        LockdownPolicyEngine.setLockdownActive(context, true)
        val msg = "Lockdown ACTIVATED"
        LiveAssistantOverlayService.postExternalStatus(msg)
        notifyQuick(context, msg)
        return "$source -> $msg"
    }

    private fun emergencyStop(context: Context, source: String): String {
        AmbientAudioEngine.stop()
        val msg = "Emergency Stop triggered"
        LiveAssistantOverlayService.postExternalStatus(msg)
        notifyQuick(context, msg)
        return "$source -> $msg"
    }

    private fun explainScreenshot(context: Context, source: String): String {
        val shot = takeAndSaveScreenshot(context, source)
        LiveAssistantOverlayService.postExternalStatus("Saved! Open Study → Flashcards/AI to explain it.")
        return shot
    }

    private fun triggerQuizPrompt(context: Context, source: String): String {
        val msg = "Open Study → Flashcards to start an AI mini-quiz."
        LiveAssistantOverlayService.postExternalStatus(msg)
        notifyQuick(context, msg)
        return "$source -> $msg"
    }

    private fun notifyQuick(context: Context, msg: String) {
        val app = context.applicationContext
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching { Toast.makeText(app, msg.take(120), Toast.LENGTH_SHORT).show() }
        }
    }
}
