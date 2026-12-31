package com.kairos.agent.skills

import kotlin.math.abs

data class EyeBlendshapeSample(
    val blinkLeft: Float,
    val blinkRight: Float,
    val lookInLeft: Float = 0f,
    val lookOutLeft: Float = 0f,
    val lookInRight: Float = 0f,
    val lookOutRight: Float = 0f,
    val lookUpLeft: Float = 0f,
    val lookUpRight: Float = 0f,
    val lookDownLeft: Float = 0f,
    val lookDownRight: Float = 0f,
    val browInnerUp: Float = 0f,
    val browOuterUpLeft: Float = 0f,
    val browOuterUpRight: Float = 0f,
    val jawOpen: Float = 0f,
    val headPitchNorm: Float = 0f, // positive = nodding down, negative = tilting up
    val headYawNorm: Float = 0f,   // positive = right, negative = left
    val headRollDeg: Float = 0f    // positive = tilt right, negative = tilt left
) {
    val avgBlink: Float get() = (blinkLeft + blinkRight) * 0.5f

    /** Positive = looking right, negative = looking left (camera-facing). */
    val gazeX: Float get() = ((lookInLeft + lookOutRight) - (lookOutLeft + lookInRight)) * 0.5f

    /** Positive = looking up, negative = looking down. */
    val gazeY: Float get() = ((lookUpLeft + lookUpRight) - (lookDownLeft + lookDownRight)) * 0.5f

    val avgBrowUp: Float get() = maxOf(browInnerUp, (browOuterUpLeft + browOuterUpRight) * 0.5f)
}

/**
 * Pure Kotlin detector for eye, blink, head & facial gestures driven by MediaPipe FaceLandmarker.
 * Supports: Double/Triple/Long Blink, optional Left/Right Winks, Gaze 4-way, Eyebrow Raise,
 * Yawn (mouth open), Head Nod, Head Shake, and Head Tilt Left/Right.
 */
class EyeGestureDetector(
    private var settings: GestureSettings = GestureSettings()
) {
    private var eyesClosed = false
    private var closedSinceMs = 0L
    private var longBlinkFiredForClosure = false
    private val shortBlinkTimesMs = ArrayDeque<Long>()

    private var winkCandidate: EyeGestureType? = null
    private var winkSinceMs = 0L

    private var gazeCandidate: EyeGestureType? = null
    private var gazeCandidateSinceMs = 0L

    private var browRaisedSinceMs = 0L
    private var yawnSinceMs = 0L

    private var tiltCandidate: EyeGestureType? = null
    private var tiltSinceMs = 0L

    private var nodLastSign = 0
    private var nodReversals = 0
    private var nodStartMs = 0L

    private var shakeLastSign = 0
    private var shakeReversals = 0
    private var shakeStartMs = 0L

    private var lastTriggerAtMs = 0L
    private var lastSampleGazeX = 0f
    private var lastSampleGazeY = 0f

    fun updateSettings(newSettings: GestureSettings) {
        settings = newSettings
    }

    fun calibrateNeutral(): Pair<Float, Float> = lastSampleGazeX to lastSampleGazeY

    fun reset() {
        eyesClosed = false
        closedSinceMs = 0L
        longBlinkFiredForClosure = false
        shortBlinkTimesMs.clear()
        winkCandidate = null
        winkSinceMs = 0L
        gazeCandidate = null
        gazeCandidateSinceMs = 0L
        browRaisedSinceMs = 0L
        yawnSinceMs = 0L
        tiltCandidate = null
        tiltSinceMs = 0L
        nodLastSign = 0
        nodReversals = 0
        nodStartMs = 0L
        shakeLastSign = 0
        shakeReversals = 0
        shakeStartMs = 0L
    }

    fun processSample(sample: EyeBlendshapeSample, timestampMs: Long): EyeGestureType? {
        lastSampleGazeX = sample.gazeX
        lastSampleGazeY = sample.gazeY

        if (!settings.eyeGesturesEnabled) {
            reset()
            return null
        }

        val blinkThreshold = (0.85f - settings.eyeBlinkSensitivity * 0.55f).coerceIn(0.32f, 0.78f)
        val gazeThreshold = (0.72f - settings.eyeGazeSensitivity * 0.55f).coerceIn(0.20f, 0.62f)
        val cooldownReady = lastTriggerAtMs == 0L || (timestampMs - lastTriggerAtMs) >= settings.gestureCooldownMs

        // 1. Optional single-eye winks (off by default in GestureSettings)
        val leftOnlyClosed = sample.blinkLeft >= blinkThreshold && sample.blinkRight < (blinkThreshold * 0.45f)
        val rightOnlyClosed = sample.blinkRight >= blinkThreshold && sample.blinkLeft < (blinkThreshold * 0.45f)
        val rawWink = when {
            leftOnlyClosed && EyeGestureType.LEFT_WINK in settings.enabledEyeGestures -> EyeGestureType.LEFT_WINK
            rightOnlyClosed && EyeGestureType.RIGHT_WINK in settings.enabledEyeGestures -> EyeGestureType.RIGHT_WINK
            else -> null
        }
        if (rawWink != null && cooldownReady) {
            if (winkCandidate != rawWink) {
                winkCandidate = rawWink
                winkSinceMs = timestampMs
            } else if ((timestampMs - winkSinceMs) >= WINK_HOLD_MIN_MS) {
                winkCandidate = null
                lastTriggerAtMs = timestampMs
                return rawWink
            }
        } else {
            winkCandidate = null
        }

        // 2. Symmetric both-eye blinks (Double / Triple / Long)
        val closedNow = sample.avgBlink >= blinkThreshold &&
            abs(sample.blinkLeft - sample.blinkRight) < 0.35f

        if (closedNow) {
            gazeCandidate = null
            gazeCandidateSinceMs = 0L
            if (!eyesClosed) {
                eyesClosed = true
                closedSinceMs = timestampMs
                longBlinkFiredForClosure = false
                return null
            }
            val closedDuration = timestampMs - closedSinceMs
            if (closedDuration >= LONG_BLINK_MIN_MS && !longBlinkFiredForClosure && cooldownReady) {
                longBlinkFiredForClosure = true
                if (EyeGestureType.LONG_BLINK in settings.enabledEyeGestures) {
                    shortBlinkTimesMs.clear()
                    lastTriggerAtMs = timestampMs
                    return EyeGestureType.LONG_BLINK
                }
            }
            return null
        } else if (eyesClosed) {
            val closedDuration = timestampMs - closedSinceMs
            eyesClosed = false
            if (!longBlinkFiredForClosure && closedDuration in SHORT_BLINK_MIN_MS..SHORT_BLINK_MAX_MS) {
                while (shortBlinkTimesMs.isNotEmpty() && (timestampMs - shortBlinkTimesMs.first()) > TRIPLE_BLINK_WINDOW_MS) {
                    shortBlinkTimesMs.removeFirst()
                }
                shortBlinkTimesMs.addLast(timestampMs)
                if (cooldownReady && shortBlinkTimesMs.size >= 3 && EyeGestureType.TRIPLE_BLINK in settings.enabledEyeGestures) {
                    shortBlinkTimesMs.clear()
                    lastTriggerAtMs = timestampMs
                    return EyeGestureType.TRIPLE_BLINK
                }
                if (cooldownReady && shortBlinkTimesMs.size == 2) {
                    val gap = shortBlinkTimesMs.last() - shortBlinkTimesMs.first()
                    if (gap in DOUBLE_BLINK_MIN_GAP_MS..DOUBLE_BLINK_MAX_GAP_MS) {
                        // Defer double-blink only if triple-blink is disabled; otherwise check immediately when disabled
                        if (EyeGestureType.TRIPLE_BLINK !in settings.enabledEyeGestures &&
                            EyeGestureType.DOUBLE_BLINK in settings.enabledEyeGestures
                        ) {
                            shortBlinkTimesMs.clear()
                            lastTriggerAtMs = timestampMs
                            return EyeGestureType.DOUBLE_BLINK
                        }
                    }
                }
            }
            longBlinkFiredForClosure = false
            return null
        }

        // Flush pending double-blink once the triple-blink grace window elapses
        if (cooldownReady && shortBlinkTimesMs.size == 2) {
            val last = shortBlinkTimesMs.last()
            val gap = last - shortBlinkTimesMs.first()
            if ((timestampMs - last) >= TRIPLE_BLINK_GRACE_MS) {
                shortBlinkTimesMs.clear()
                if (gap in DOUBLE_BLINK_MIN_GAP_MS..DOUBLE_BLINK_MAX_GAP_MS &&
                    EyeGestureType.DOUBLE_BLINK in settings.enabledEyeGestures
                ) {
                    lastTriggerAtMs = timestampMs
                    return EyeGestureType.DOUBLE_BLINK
                }
            }
        }

        if (!cooldownReady) return null

        // 3. Eyebrow Raise (AI Tutor hint)
        if (sample.avgBrowUp >= BROW_RAISE_THRESHOLD && EyeGestureType.EYEBROW_RAISE in settings.enabledEyeGestures) {
            if (browRaisedSinceMs == 0L) browRaisedSinceMs = timestampMs
            else if ((timestampMs - browRaisedSinceMs) >= BROW_HOLD_MS) {
                browRaisedSinceMs = 0L
                lastTriggerAtMs = timestampMs
                return EyeGestureType.EYEBROW_RAISE
            }
        } else browRaisedSinceMs = 0L

        // 4. Yawn / Sustained Mouth Open
        if (sample.jawOpen >= YAWN_THRESHOLD && EyeGestureType.YAWN in settings.enabledEyeGestures) {
            if (yawnSinceMs == 0L) yawnSinceMs = timestampMs
            else if ((timestampMs - yawnSinceMs) >= YAWN_HOLD_MS) {
                yawnSinceMs = 0L
                lastTriggerAtMs = timestampMs
                return EyeGestureType.YAWN
            }
        } else yawnSinceMs = 0L

        // 5. Head Nod (pitch oscillation) & Head Shake (yaw oscillation)
        if (EyeGestureType.HEAD_NOD in settings.enabledEyeGestures && abs(sample.headPitchNorm) >= HEAD_NOD_AMP) {
            val sign = if (sample.headPitchNorm > 0f) 1 else -1
            if (nodLastSign == 0) {
                nodLastSign = sign
                nodStartMs = timestampMs
                nodReversals = 0
            } else if (sign != nodLastSign) {
                nodLastSign = sign
                nodReversals++
                if (nodReversals >= 2 && (timestampMs - nodStartMs) <= 1_400L) {
                    nodReversals = 0; nodLastSign = 0
                    lastTriggerAtMs = timestampMs
                    return EyeGestureType.HEAD_NOD
                }
            }
        } else if (nodStartMs > 0L && (timestampMs - nodStartMs) > 1_400L) {
            nodReversals = 0; nodLastSign = 0; nodStartMs = 0L
        }

        if (EyeGestureType.HEAD_SHAKE in settings.enabledEyeGestures && abs(sample.headYawNorm) >= HEAD_SHAKE_AMP) {
            val sign = if (sample.headYawNorm > 0f) 1 else -1
            if (shakeLastSign == 0) {
                shakeLastSign = sign
                shakeStartMs = timestampMs
                shakeReversals = 0
            } else if (sign != shakeLastSign) {
                shakeLastSign = sign
                shakeReversals++
                if (shakeReversals >= 2 && (timestampMs - shakeStartMs) <= 1_400L) {
                    shakeReversals = 0; shakeLastSign = 0
                    lastTriggerAtMs = timestampMs
                    return EyeGestureType.HEAD_SHAKE
                }
            }
        } else if (shakeStartMs > 0L && (timestampMs - shakeStartMs) > 1_400L) {
            shakeReversals = 0; shakeLastSign = 0; shakeStartMs = 0L
        }

        // 6. Head Tilt Left / Right
        val rawTilt = when {
            sample.headRollDeg <= -HEAD_TILT_DEG && EyeGestureType.HEAD_TILT_LEFT in settings.enabledEyeGestures ->
                EyeGestureType.HEAD_TILT_LEFT
            sample.headRollDeg >= HEAD_TILT_DEG && EyeGestureType.HEAD_TILT_RIGHT in settings.enabledEyeGestures ->
                EyeGestureType.HEAD_TILT_RIGHT
            else -> null
        }
        if (rawTilt != null) {
            if (tiltCandidate != rawTilt) {
                tiltCandidate = rawTilt
                tiltSinceMs = timestampMs
            } else if ((timestampMs - tiltSinceMs) >= HEAD_TILT_HOLD_MS) {
                tiltCandidate = null
                lastTriggerAtMs = timestampMs
                return rawTilt
            }
        } else tiltCandidate = null

        // 7. 4-Way Gaze
        val calX = sample.gazeX - settings.gazeNeutralOffsetX
        val calY = sample.gazeY - settings.gazeNeutralOffsetY

        val rawGaze = when {
            abs(calX) >= abs(calY) && calX <= -gazeThreshold -> EyeGestureType.LOOK_LEFT
            abs(calX) >= abs(calY) && calX >= gazeThreshold -> EyeGestureType.LOOK_RIGHT
            abs(calY) > abs(calX) && calY >= gazeThreshold -> EyeGestureType.LOOK_UP
            abs(calY) > abs(calX) && calY <= -gazeThreshold -> EyeGestureType.LOOK_DOWN
            else -> null
        }

        if (rawGaze == null || rawGaze !in settings.enabledEyeGestures) {
            gazeCandidate = null
            gazeCandidateSinceMs = 0L
            return null
        }

        val gazeHoldMs = settings.holdDebounceMs.coerceAtLeast(380L)
        if (rawGaze != gazeCandidate) {
            gazeCandidate = rawGaze
            gazeCandidateSinceMs = timestampMs
            return null
        }
        if ((timestampMs - gazeCandidateSinceMs) >= gazeHoldMs) {
            lastTriggerAtMs = timestampMs
            gazeCandidate = null
            gazeCandidateSinceMs = 0L
            return rawGaze
        }
        return null
    }

    companion object {
        const val SHORT_BLINK_MIN_MS = 60L
        const val SHORT_BLINK_MAX_MS = 450L
        const val DOUBLE_BLINK_MIN_GAP_MS = 120L
        const val DOUBLE_BLINK_MAX_GAP_MS = 680L
        const val TRIPLE_BLINK_WINDOW_MS = 1_300L
        const val TRIPLE_BLINK_GRACE_MS = 380L
        const val LONG_BLINK_MIN_MS = 850L
        const val WINK_HOLD_MIN_MS = 180L
        const val BROW_RAISE_THRESHOLD = 0.58f
        const val BROW_HOLD_MS = 350L
        const val YAWN_THRESHOLD = 0.62f
        const val YAWN_HOLD_MS = 1_100L
        const val HEAD_NOD_AMP = 0.08f
        const val HEAD_SHAKE_AMP = 0.09f
        const val HEAD_TILT_DEG = 18f
        const val HEAD_TILT_HOLD_MS = 420L
    }
}
