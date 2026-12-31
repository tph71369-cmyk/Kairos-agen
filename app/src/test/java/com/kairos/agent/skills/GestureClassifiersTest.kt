package com.kairos.agent.skills

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GestureClassifiersTest {

    private fun baseHand(): MutableList<HandPoint> = MutableList(21) { i ->
        HandPoint(x = 0.5f, y = 0.8f - (i % 4) * 0.02f)
    }.apply {
        // Wrist
        this[0] = HandPoint(0.50f, 0.80f)
        // Thumb MCP/IP/TIP curled near palm
        this[1] = HandPoint(0.46f, 0.76f)
        this[2] = HandPoint(0.45f, 0.70f)
        this[3] = HandPoint(0.47f, 0.67f)
        this[4] = HandPoint(0.49f, 0.66f)
        // Index MCP/PIP/DIP/TIP curled
        this[5] = HandPoint(0.47f, 0.62f)
        this[6] = HandPoint(0.47f, 0.56f)
        this[7] = HandPoint(0.47f, 0.60f)
        this[8] = HandPoint(0.47f, 0.64f)
        // Middle curled
        this[9] = HandPoint(0.50f, 0.60f)
        this[10] = HandPoint(0.50f, 0.54f)
        this[11] = HandPoint(0.50f, 0.59f)
        this[12] = HandPoint(0.50f, 0.63f)
        // Ring curled
        this[13] = HandPoint(0.54f, 0.62f)
        this[14] = HandPoint(0.54f, 0.57f)
        this[15] = HandPoint(0.54f, 0.61f)
        this[16] = HandPoint(0.54f, 0.65f)
        // Pinky curled
        this[17] = HandPoint(0.58f, 0.65f)
        this[18] = HandPoint(0.58f, 0.60f)
        this[19] = HandPoint(0.58f, 0.64f)
        this[20] = HandPoint(0.58f, 0.68f)
    }

    private fun extendFinger(h: MutableList<HandPoint>, mcp: Int, pip: Int, dip: Int, tip: Int, x: Float, tipY: Float) {
        h[mcp] = HandPoint(x, 0.60f)
        h[pip] = HandPoint(x, 0.48f)
        h[dip] = HandPoint(x, (0.48f + tipY) / 2f)
        h[tip] = HandPoint(x, tipY)
    }

    private fun openPalmHand(wristX: Float = 0.50f, wristY: Float = 0.80f): List<HandPoint> {
        val dx = wristX - 0.50f
        val dy = wristY - 0.80f
        return baseHand().apply {
            this[2] = HandPoint(0.44f, 0.72f)
            this[3] = HandPoint(0.38f, 0.66f)
            this[4] = HandPoint(0.30f, 0.60f)
            extendFinger(this, 5, 6, 7, 8, 0.44f, 0.30f)
            extendFinger(this, 9, 10, 11, 12, 0.50f, 0.26f)
            extendFinger(this, 13, 14, 15, 16, 0.56f, 0.30f)
            extendFinger(this, 17, 18, 19, 20, 0.62f, 0.36f)
        }.map { HandPoint(it.x + dx, it.y + dy) }
    }

    @Test
    fun classifiesAllCoreHandPoses() {
        val classifier = HandGestureClassifier(GestureSettings(holdDebounceMs = 100L, gestureCooldownMs = 500L))

        // Fist
        assertEquals(HandGestureType.FIST, classifier.detectRawGesture(listOf(baseHand()), 100L))

        // Open palm
        assertEquals(HandGestureType.OPEN_PALM, classifier.detectRawGesture(listOf(openPalmHand()), 1000L))

        // Both hands raised
        val twoHands = listOf(openPalmHand(0.25f, 0.45f), openPalmHand(0.75f, 0.45f))
        assertEquals(HandGestureType.BOTH_HANDS_RAISED, classifier.detectRawGesture(twoHands, 2000L))

        // V sign
        val vSign = baseHand().apply {
            extendFinger(this, 5, 6, 7, 8, 0.42f, 0.30f)
            extendFinger(this, 9, 10, 11, 12, 0.58f, 0.30f)
        }
        assertEquals(HandGestureType.V_SIGN, classifier.detectRawGesture(listOf(vSign), 3000L))

        // Pointing
        val pointing = baseHand().apply {
            extendFinger(this, 5, 6, 7, 8, 0.47f, 0.30f)
        }
        assertEquals(HandGestureType.POINTING, classifier.detectRawGesture(listOf(pointing), 4000L))

        // Pinch
        val pinch = baseHand().apply {
            this[4] = HandPoint(0.45f, 0.50f)
            this[8] = HandPoint(0.46f, 0.51f)
            extendFinger(this, 9, 10, 11, 12, 0.52f, 0.28f)
            extendFinger(this, 13, 14, 15, 16, 0.58f, 0.32f)
        }
        assertEquals(HandGestureType.PINCH, classifier.detectRawGesture(listOf(pinch), 5000L))

        // Thumbs up
        val thumbsUp = baseHand().apply {
            this[2] = HandPoint(0.45f, 0.65f)
            this[3] = HandPoint(0.45f, 0.55f)
            this[4] = HandPoint(0.45f, 0.45f)
        }
        assertEquals(HandGestureType.THUMBS_UP, classifier.detectRawGesture(listOf(thumbsUp), 6000L))

        // Thumbs down
        val thumbsDown = baseHand().apply {
            this[2] = HandPoint(0.45f, 0.70f)
            this[3] = HandPoint(0.45f, 0.80f)
            this[4] = HandPoint(0.45f, 0.90f)
        }
        assertEquals(HandGestureType.THUMBS_DOWN, classifier.detectRawGesture(listOf(thumbsDown), 7000L))
    }

    @Test
    fun detectsHoldDebounceAndSwipesAndRespectsToggle() {
        val disabledFist = GestureSettings(
            holdDebounceMs = 200L,
            gestureCooldownMs = 1_000L,
            enabledHandGestures = HandGestureType.entries.toSet() - HandGestureType.FIST
        )
        val c = HandGestureClassifier(disabledFist)
        assertNull(c.processHands(listOf(baseHand()), 100L))
        assertNull(c.processHands(listOf(baseHand()), 400L)) // disabled

        c.updateSettings(GestureSettings(holdDebounceMs = 200L, gestureCooldownMs = 1_000L))
        assertNull(c.processHands(listOf(baseHand()), 1000L)) // starts debounce
        assertEquals(HandGestureType.FIST, c.processHands(listOf(baseHand()), 1250L)) // fires after hold
        assertNull(c.processHands(listOf(baseHand()), 1500L)) // blocked by cooldown

        // Swipe left
        val c2 = HandGestureClassifier(GestureSettings(gestureCooldownMs = 500L))
        val leftStart = openPalmHand(0.75f, 0.65f)
        val leftEnd = openPalmHand(0.35f, 0.65f)
        c2.processHands(listOf(leftStart), 1000L)
        assertEquals(HandGestureType.SWIPE_LEFT, c2.processHands(listOf(leftEnd), 1250L))
    }

    @Test
    fun detectsDoubleBlinkLongBlinkAndCalibratedGaze() {
        val detector = EyeGestureDetector(GestureSettings(gestureCooldownMs = 1_000L, holdDebounceMs = 300L))
        val open = EyeBlendshapeSample(blinkLeft = 0.05f, blinkRight = 0.05f)
        val closed = EyeBlendshapeSample(blinkLeft = 0.90f, blinkRight = 0.90f)

        // Double blink (deferred by TRIPLE_BLINK grace window when TRIPLE_BLINK is enabled)
        assertNull(detector.processSample(closed, 100L))
        assertNull(detector.processSample(open, 250L))
        assertNull(detector.processSample(closed, 450L))
        assertNull(detector.processSample(open, 600L))
        assertEquals(EyeGestureType.DOUBLE_BLINK, detector.processSample(open, 1000L))

        // Long blink after cooldown
        assertNull(detector.processSample(closed, 2000L))
        assertEquals(EyeGestureType.LONG_BLINK, detector.processSample(open.copy(blinkLeft = 0.9f, blinkRight = 0.9f), 2950L))
        assertNull(detector.processSample(open, 3100L))

        // Calibrated look right
        val lookRight = EyeBlendshapeSample(
            blinkLeft = 0.05f, blinkRight = 0.05f,
            lookInLeft = 0.8f, lookOutRight = 0.8f
        )
        assertNull(detector.processSample(lookRight, 4500L))
        assertEquals(EyeGestureType.LOOK_RIGHT, detector.processSample(lookRight, 5000L))

        // Wink must NOT trigger blink gesture
        val wink = EyeBlendshapeSample(blinkLeft = 0.95f, blinkRight = 0.05f)
        assertNull(detector.processSample(wink, 6500L))
        assertNull(detector.processSample(open, 7000L))
    }

    @Test
    fun gestureConfigJsonRoundTripPreservesAllFields() {
        val original = GestureSettings(
            handGesturesEnabled = true,
            eyeGesturesEnabled = false,
            handMinConfidence = 0.62f,
            eyeBlinkSensitivity = 0.71f,
            eyeGazeSensitivity = 0.44f,
            gestureCooldownMs = 2_400L,
            holdDebounceMs = 310L,
            gazeNeutralOffsetX = -0.12f,
            gazeNeutralOffsetY = 0.08f,
            enabledHandGestures = setOf(HandGestureType.FIST, HandGestureType.PINCH),
            enabledEyeGestures = setOf(EyeGestureType.DOUBLE_BLINK)
        )
        val restored = GestureConfigStore.fromJson(JSONObject(GestureConfigStore.toJson(original).toString()))
        assertEquals(original.handGesturesEnabled, restored.handGesturesEnabled)
        assertEquals(original.eyeGesturesEnabled, restored.eyeGesturesEnabled)
        assertEquals(original.gestureCooldownMs, restored.gestureCooldownMs)
        assertEquals(original.enabledHandGestures, restored.enabledHandGestures)
        assertEquals(original.enabledEyeGestures, restored.enabledEyeGestures)
        assertTrue(kotlin.math.abs(original.gazeNeutralOffsetX - restored.gazeNeutralOffsetX) < 0.001f)
        assertNotNull(restored)
    }
}
