package com.kairos.agent.skills

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure Kotlin classifier over MediaPipe 21-point hand landmarks (supports 1 or 2 hands).
 * Handles all 23 hand gestures (original 11 + 12 new) with hold debouncing, cooldowns,
 * swipe velocity, wave oscillation, palm-push depth burst, snap detection, and pinch-drag scrolling.
 */
class HandGestureClassifier(
    private var settings: GestureSettings = GestureSettings()
) {
    private var candidateGesture: HandGestureType? = null
    private var candidateSinceMs: Long = 0L
    private var lastTriggerAtMs: Long = 0L

    private var swipeOriginX: Float? = null
    private var swipeOriginY: Float? = null
    private var swipeOriginMs: Long = 0L

    private var waveDirectionSign: Int = 0
    private var waveReversals: Int = 0
    private var waveStartMs: Long = 0L
    private var waveLastX: Float? = null

    private var lastPalmScale: Float? = null
    private var lastPalmScaleMs: Long = 0L

    private var wasMiddlePinched: Boolean = false
    private var middlePinchedAtMs: Long = 0L

    private var pinchAnchorY: Float? = null
    private var pinchLastMs: Long = 0L

    fun updateSettings(newSettings: GestureSettings) {
        settings = newSettings
    }

    fun reset() {
        candidateGesture = null
        candidateSinceMs = 0L
        swipeOriginX = null
        swipeOriginY = null
        swipeOriginMs = 0L
        waveDirectionSign = 0
        waveReversals = 0
        waveStartMs = 0L
        waveLastX = null
        lastPalmScale = null
        lastPalmScaleMs = 0L
        wasMiddlePinched = false
        middlePinchedAtMs = 0L
        pinchAnchorY = null
        pinchLastMs = 0L
    }

    fun processHands(hands: List<List<HandPoint>>, timestampMs: Long): HandGestureType? {
        if (!settings.handGesturesEnabled || hands.isEmpty()) {
            candidateGesture = null
            candidateSinceMs = 0L
            pinchAnchorY = null
            return null
        }
        if (lastTriggerAtMs > 0L && (timestampMs - lastTriggerAtMs) < settings.gestureCooldownMs) {
            return null
        }

        val rawDetected = detectRawGesture(hands, timestampMs) ?: run {
            candidateGesture = null
            candidateSinceMs = 0L
            return null
        }

        if (rawDetected !in settings.enabledHandGestures) {
            candidateGesture = null
            candidateSinceMs = 0L
            return null
        }

        // Dynamic motion gestures trigger immediately without hold debounce
        val isInstant = rawDetected == HandGestureType.SWIPE_LEFT ||
            rawDetected == HandGestureType.SWIPE_RIGHT ||
            rawDetected == HandGestureType.SWIPE_UP ||
            rawDetected == HandGestureType.SWIPE_DOWN ||
            rawDetected == HandGestureType.WAVE ||
            rawDetected == HandGestureType.PALM_PUSH ||
            rawDetected == HandGestureType.SNAP ||
            rawDetected == HandGestureType.PINCH_SCROLL_UP ||
            rawDetected == HandGestureType.PINCH_SCROLL_DOWN

        if (isInstant) {
            lastTriggerAtMs = timestampMs
            swipeOriginX = null
            swipeOriginY = null
            swipeOriginMs = 0L
            waveReversals = 0
            waveDirectionSign = 0
            candidateGesture = null
            return rawDetected
        }

        // Static poses require hold debouncing to prevent accidental flickers
        if (rawDetected != candidateGesture) {
            candidateGesture = rawDetected
            candidateSinceMs = timestampMs
            return null
        }
        if ((timestampMs - candidateSinceMs) >= settings.holdDebounceMs) {
            lastTriggerAtMs = timestampMs
            candidateGesture = null
            candidateSinceMs = 0L
            return rawDetected
        }
        return null
    }

    fun detectRawGesture(hands: List<List<HandPoint>>, timestampMs: Long): HandGestureType? {
        if (hands.isEmpty()) return null
        val validHands = hands.filter { it.size >= 21 }
        if (validHands.isEmpty()) return null

        // Two-hand gestures checked first
        if (validHands.size >= 2) {
            val h0 = validHands[0]
            val h1 = validHands[1]
            val wristDist = dist(h0[0], h1[0])
            if (wristDist < 0.14f && h0[0].y in 0.25f..0.85f && h1[0].y in 0.25f..0.85f) {
                return HandGestureType.TWO_HAND_CROSS
            }
            val bothHigh = h0[0].y < 0.55f && h1[0].y < 0.55f &&
                isOpenPalm(h0) && isOpenPalm(h1)
            if (bothHigh) return HandGestureType.BOTH_HANDS_RAISED
        }

        val lm = validHands[0]
        val wrist = lm[0]
        val scale = palmScale(lm)

        // 1. Snap detection (rapid thumb–middle pinch then release within 280ms)
        val thumbMid = dist(lm[4], lm[12]) / scale
        if (thumbMid < 0.28f && isFingerExtended(lm, 5, 6, 8)) {
            if (!wasMiddlePinched) {
                wasMiddlePinched = true
                middlePinchedAtMs = timestampMs
            }
        } else if (wasMiddlePinched) {
            val held = timestampMs - middlePinchedAtMs
            wasMiddlePinched = false
            if (held in 40L..280L && thumbMid > 0.55f) {
                return HandGestureType.SNAP
            }
        }

        // 2. Pinch + Vertical Drag scrolling
        if (isPinch(lm)) {
            val anchor = pinchAnchorY
            if (anchor == null || (timestampMs - pinchLastMs) > 700L) {
                pinchAnchorY = lm[8].y
                pinchLastMs = timestampMs
            } else {
                val dy = lm[8].y - anchor
                pinchLastMs = timestampMs
                if (abs(dy) >= 0.12f) {
                    pinchAnchorY = lm[8].y
                    return if (dy < 0f) HandGestureType.PINCH_SCROLL_UP else HandGestureType.PINCH_SCROLL_DOWN
                }
            }
        } else {
            pinchAnchorY = null
        }

        // 3. Palm Push Forward (rapid apparent scale increase of open palm toward camera)
        val prevScale = lastPalmScale
        if (isOpenPalm(lm)) {
            if (prevScale != null && (timestampMs - lastPalmScaleMs) in 80L..420L) {
                if (scale > prevScale * 1.42f && prevScale > 0.08f) {
                    lastPalmScale = scale
                    lastPalmScaleMs = timestampMs
                    return HandGestureType.PALM_PUSH
                }
            }
            if (prevScale == null || (timestampMs - lastPalmScaleMs) > 450L) {
                lastPalmScale = scale
                lastPalmScaleMs = timestampMs
            }
        } else {
            lastPalmScale = null
        }

        // 4. Wave detection (rapid horizontal reversals of an open palm)
        if (isOpenPalm(lm)) {
            val prevX = waveLastX
            if (prevX != null) {
                val stepDx = wrist.x - prevX
                if (abs(stepDx) >= 0.045f) {
                    val sign = if (stepDx > 0f) 1 else -1
                    if (waveDirectionSign == 0) {
                        waveDirectionSign = sign
                        waveStartMs = timestampMs
                        waveReversals = 0
                    } else if (sign != waveDirectionSign) {
                        waveDirectionSign = sign
                        waveReversals++
                        if (waveReversals >= 3 && (timestampMs - waveStartMs) <= 1_400L) {
                            return HandGestureType.WAVE
                        }
                    }
                }
            }
            waveLastX = wrist.x
            if (waveStartMs > 0L && (timestampMs - waveStartMs) > 1_500L) {
                waveReversals = 0
                waveDirectionSign = 0
            }
        } else {
            waveLastX = null
            waveReversals = 0
            waveDirectionSign = 0
        }

        // 5. Swipe detection (horizontal or vertical wrist displacement within 600ms)
        val prevOriginX = swipeOriginX
        val prevOriginY = swipeOriginY
        val prevOriginMs = swipeOriginMs
        if (prevOriginX == null || prevOriginY == null || (timestampMs - prevOriginMs) > 650L) {
            swipeOriginX = wrist.x
            swipeOriginY = wrist.y
            swipeOriginMs = timestampMs
        } else {
            val dx = wrist.x - prevOriginX
            val dy = wrist.y - prevOriginY
            val dt = (timestampMs - prevOriginMs).coerceAtLeast(1L)
            if (dt <= 600L) {
                if (abs(dx) >= 0.28f && abs(dx) >= abs(dy)) {
                    return if (dx < 0f) HandGestureType.SWIPE_LEFT else HandGestureType.SWIPE_RIGHT
                }
                if (abs(dy) >= 0.28f && abs(dy) > abs(dx)) {
                    return if (dy < 0f) HandGestureType.SWIPE_UP else HandGestureType.SWIPE_DOWN
                }
            }
        }

        // 6. Static pose checks ordered by specificity
        if (isOkSign(lm)) return HandGestureType.OK_SIGN
        if (isPinch(lm)) return HandGestureType.PINCH
        if (isShaka(lm)) return HandGestureType.SHAKA
        if (isThumbsUp(lm)) return HandGestureType.THUMBS_UP
        if (isThumbsDown(lm)) return HandGestureType.THUMBS_DOWN
        if (isFourFingers(lm)) return HandGestureType.FOUR_FINGERS
        if (isThreeFingers(lm)) return HandGestureType.THREE_FINGERS
        if (isVSign(lm)) return HandGestureType.V_SIGN
        if (isPointing(lm)) return HandGestureType.POINTING
        if (isFist(lm)) return HandGestureType.FIST
        if (waveReversals >= 1) return null
        if (isOpenPalm(lm)) return HandGestureType.OPEN_PALM
        return null
    }

    private fun dist(a: HandPoint, b: HandPoint): Float = hypot(a.x - b.x, a.y - b.y)

    private fun isFingerExtended(lm: List<HandPoint>, mcp: Int, pip: Int, tip: Int): Boolean {
        val wrist = lm[0]
        val tipDist = dist(wrist, lm[tip])
        val pipDist = dist(wrist, lm[pip])
        val mcpDist = dist(wrist, lm[mcp])
        return tipDist > pipDist * 1.08f && tipDist > mcpDist * 1.25f
    }

    private fun isFingerCurled(lm: List<HandPoint>, pip: Int, tip: Int): Boolean {
        val wrist = lm[0]
        return dist(wrist, lm[tip]) < dist(wrist, lm[pip]) * 1.04f
    }

    private fun isThumbExtended(lm: List<HandPoint>): Boolean {
        val wrist = lm[0]
        val indexMcp = lm[5]
        return dist(lm[4], indexMcp) > dist(lm[3], indexMcp) * 1.15f &&
            dist(lm[4], wrist) > dist(lm[2], wrist) * 1.15f
    }

    private fun palmScale(lm: List<HandPoint>): Float =
        dist(lm[0], lm[9]).coerceAtLeast(0.05f)

    private fun isPinch(lm: List<HandPoint>): Boolean {
        val scale = palmScale(lm)
        val thumbIndex = dist(lm[4], lm[8]) / scale
        val othersOpen = isFingerExtended(lm, 9, 10, 12) && isFingerExtended(lm, 13, 14, 16)
        return thumbIndex < 0.34f && othersOpen
    }

    private fun isOkSign(lm: List<HandPoint>): Boolean {
        val scale = palmScale(lm)
        val thumbIndex = dist(lm[4], lm[8]) / scale
        val allThreeOpen = isFingerExtended(lm, 9, 10, 12) &&
            isFingerExtended(lm, 13, 14, 16) &&
            isFingerExtended(lm, 17, 18, 20)
        return thumbIndex < 0.30f && allThreeOpen
    }

    private fun isShaka(lm: List<HandPoint>): Boolean =
        isThumbExtended(lm) &&
            isFingerCurled(lm, 6, 8) &&
            isFingerCurled(lm, 10, 12) &&
            isFingerCurled(lm, 14, 16) &&
            isFingerExtended(lm, 17, 18, 20)

    private fun isThreeFingers(lm: List<HandPoint>): Boolean =
        isFingerExtended(lm, 5, 6, 8) &&
            isFingerExtended(lm, 9, 10, 12) &&
            isFingerExtended(lm, 13, 14, 16) &&
            isFingerCurled(lm, 18, 20)

    private fun isFourFingers(lm: List<HandPoint>): Boolean =
        !isThumbExtended(lm) &&
            isFingerExtended(lm, 5, 6, 8) &&
            isFingerExtended(lm, 9, 10, 12) &&
            isFingerExtended(lm, 13, 14, 16) &&
            isFingerExtended(lm, 17, 18, 20)

    private fun isVSign(lm: List<HandPoint>): Boolean {
        val indexExt = isFingerExtended(lm, 5, 6, 8)
        val middleExt = isFingerExtended(lm, 9, 10, 12)
        val ringCurled = isFingerCurled(lm, 14, 16)
        val pinkyCurled = isFingerCurled(lm, 18, 20)
        val spread = dist(lm[8], lm[12]) / palmScale(lm)
        return indexExt && middleExt && ringCurled && pinkyCurled && spread > 0.25f
    }

    private fun isPointing(lm: List<HandPoint>): Boolean =
        isFingerExtended(lm, 5, 6, 8) &&
            isFingerCurled(lm, 10, 12) &&
            isFingerCurled(lm, 14, 16) &&
            isFingerCurled(lm, 18, 20)

    private fun isFist(lm: List<HandPoint>): Boolean =
        isFingerCurled(lm, 6, 8) &&
            isFingerCurled(lm, 10, 12) &&
            isFingerCurled(lm, 14, 16) &&
            isFingerCurled(lm, 18, 20)

    private fun isOpenPalm(lm: List<HandPoint>): Boolean =
        isThumbExtended(lm) &&
            isFingerExtended(lm, 5, 6, 8) &&
            isFingerExtended(lm, 9, 10, 12) &&
            isFingerExtended(lm, 13, 14, 16) &&
            isFingerExtended(lm, 17, 18, 20)

    private fun isThumbsUp(lm: List<HandPoint>): Boolean {
        val othersCurled = isFingerCurled(lm, 6, 8) &&
            isFingerCurled(lm, 10, 12) &&
            isFingerCurled(lm, 14, 16) &&
            isFingerCurled(lm, 18, 20)
        val thumbUp = lm[4].y < lm[3].y && lm[4].y < lm[2].y && (lm[2].y - lm[4].y) > palmScale(lm) * 0.25f
        return othersCurled && thumbUp
    }

    private fun isThumbsDown(lm: List<HandPoint>): Boolean {
        val othersCurled = isFingerCurled(lm, 6, 8) &&
            isFingerCurled(lm, 10, 12) &&
            isFingerCurled(lm, 14, 16) &&
            isFingerCurled(lm, 18, 20)
        val thumbDown = lm[4].y > lm[3].y && lm[4].y > lm[2].y && (lm[4].y - lm[2].y) > palmScale(lm) * 0.25f
        return othersCurled && thumbDown
    }
}
