package com.kairos.agent.skills

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.tasks.FlashcardRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AdvancedGesturesAndStudyFeaturesTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("kairos_gesture_config", Context.MODE_PRIVATE).edit().clear().apply()
        context.getSharedPreferences("kairos_lockdown_policy", Context.MODE_PRIVATE).edit().clear().apply()
        context.getSharedPreferences("kairos_study_wellness", Context.MODE_PRIVATE).edit().clear().apply()
        GestureConfigStore.invalidateCache()
        LockdownPolicyEngine.invalidateCache()
        StudyWellnessEngine.invalidateCache()
        StudySessionManager.endSession(context, completed = false)
    }

    private fun baseHand(
        wristX: Float = 0.5f,
        wristY: Float = 0.7f,
        scale: Float = 1f
    ): MutableList<HandPoint> {
        fun pt(dx: Float, dy: Float) = HandPoint(wristX + dx * scale, wristY + dy * scale)
        return MutableList(21) { pt(0f, 0f) }.apply {
            // Wrist
            this[0] = pt(0f, 0f)
            // Thumb curled by default
            this[1] = pt(-0.06f, -0.04f)
            this[2] = pt(-0.09f, -0.09f)
            this[3] = pt(-0.07f, -0.12f)
            this[4] = pt(-0.05f, -0.12f)
            // Index curled
            this[5] = pt(-0.05f, -0.16f)
            this[6] = pt(-0.05f, -0.22f)
            this[7] = pt(-0.05f, -0.18f)
            this[8] = pt(-0.05f, -0.15f)
            // Middle curled
            this[9] = pt(0.0f, -0.17f)
            this[10] = pt(0.0f, -0.23f)
            this[11] = pt(0.0f, -0.19f)
            this[12] = pt(0.0f, -0.16f)
            // Ring curled
            this[13] = pt(0.05f, -0.16f)
            this[14] = pt(0.05f, -0.21f)
            this[15] = pt(0.05f, -0.18f)
            this[16] = pt(0.05f, -0.15f)
            // Pinky curled
            this[17] = pt(0.09f, -0.14f)
            this[18] = pt(0.09f, -0.19f)
            this[19] = pt(0.09f, -0.16f)
            this[20] = pt(0.09f, -0.13f)
        }
    }

    private fun MutableList<HandPoint>.extendThumb(scale: Float = 1f) {
        val w = this[0]
        this[3] = HandPoint(w.x - 0.14f * scale, w.y - 0.11f * scale)
        this[4] = HandPoint(w.x - 0.21f * scale, w.y - 0.14f * scale)
    }

    private fun MutableList<HandPoint>.extendFinger(mcp: Int, pip: Int, dip: Int, tip: Int, xOff: Float, scale: Float = 1f) {
        val w = this[0]
        this[mcp] = HandPoint(w.x + xOff * scale, w.y - 0.16f * scale)
        this[pip] = HandPoint(w.x + xOff * scale, w.y - 0.23f * scale)
        this[dip] = HandPoint(w.x + xOff * scale, w.y - 0.29f * scale)
        this[tip] = HandPoint(w.x + xOff * scale, w.y - 0.34f * scale)
    }

    private fun openPalmHand(wristX: Float = 0.5f, wristY: Float = 0.7f, scale: Float = 1f): MutableList<HandPoint> =
        baseHand(wristX, wristY, scale).apply {
            extendThumb(scale)
            extendFinger(5, 6, 7, 8, -0.06f, scale)
            extendFinger(9, 10, 11, 12, 0.0f, scale)
            extendFinger(13, 14, 15, 16, 0.05f, scale)
            extendFinger(17, 18, 19, 20, 0.10f, scale)
        }

    @Test
    fun handClassifier_detectsNewStaticAndTwoHandGestures() {
        val classifier = HandGestureClassifier()

        // OK_SIGN: thumb-index touching, middle+ring+pinky extended
        val okHand = baseHand().apply {
            extendFinger(9, 10, 11, 12, 0.0f)
            extendFinger(13, 14, 15, 16, 0.05f)
            extendFinger(17, 18, 19, 20, 0.10f)
            this[4] = HandPoint(this[0].x - 0.05f, this[0].y - 0.16f)
            this[8] = HandPoint(this[0].x - 0.05f, this[0].y - 0.16f)
        }
        assertEquals(HandGestureType.OK_SIGN, classifier.detectRawGesture(listOf(okHand), 100L))

        // SHAKA: thumb + pinky extended
        val shakaHand = baseHand().apply {
            extendThumb()
            extendFinger(17, 18, 19, 20, 0.10f)
        }
        assertEquals(HandGestureType.SHAKA, classifier.detectRawGesture(listOf(shakaHand), 200L))

        // THREE_FINGERS: index, middle, ring extended; pinky curled
        val threeHand = baseHand().apply {
            extendFinger(5, 6, 7, 8, -0.05f)
            extendFinger(9, 10, 11, 12, 0.0f)
            extendFinger(13, 14, 15, 16, 0.05f)
        }
        assertEquals(HandGestureType.THREE_FINGERS, classifier.detectRawGesture(listOf(threeHand), 300L))

        // FOUR_FINGERS: thumb tucked; index, middle, ring, pinky extended
        val fourHand = baseHand().apply {
            extendFinger(5, 6, 7, 8, -0.05f)
            extendFinger(9, 10, 11, 12, 0.0f)
            extendFinger(13, 14, 15, 16, 0.05f)
            extendFinger(17, 18, 19, 20, 0.10f)
        }
        assertEquals(HandGestureType.FOUR_FINGERS, classifier.detectRawGesture(listOf(fourHand), 400L))

        // TWO_HAND_CROSS: wrists close together at chest height
        val left = baseHand(wristX = 0.46f, wristY = 0.55f)
        val right = baseHand(wristX = 0.54f, wristY = 0.55f)
        assertEquals(HandGestureType.TWO_HAND_CROSS, classifier.detectRawGesture(listOf(left, right), 500L))
    }

    @Test
    fun handClassifier_detectsDynamicVerticalSwipeWaveAndPalmPush() {
        val c1 = HandGestureClassifier()
        assertNull(c1.processHands(listOf(baseHand(wristY = 0.80f)), 100L))
        assertEquals(HandGestureType.SWIPE_UP, c1.processHands(listOf(baseHand(wristY = 0.42f)), 320L))

        val c2 = HandGestureClassifier()
        assertNull(c2.processHands(listOf(baseHand(wristY = 0.30f)), 100L))
        assertEquals(HandGestureType.SWIPE_DOWN, c2.processHands(listOf(baseHand(wristY = 0.72f)), 320L))

        val c3 = HandGestureClassifier()
        c3.processHands(listOf(openPalmHand(wristX = 0.40f, scale = 1.0f)), 100L)
        c3.processHands(listOf(openPalmHand(wristX = 0.52f, scale = 1.0f)), 250L)
        c3.processHands(listOf(openPalmHand(wristX = 0.40f, scale = 1.0f)), 400L)
        c3.processHands(listOf(openPalmHand(wristX = 0.52f, scale = 1.0f)), 550L)
        assertEquals(HandGestureType.WAVE, c3.processHands(listOf(openPalmHand(wristX = 0.40f, scale = 1.0f)), 700L))

        val c4 = HandGestureClassifier()
        c4.processHands(listOf(openPalmHand(scale = 0.7f)), 100L)
        assertEquals(HandGestureType.PALM_PUSH, c4.processHands(listOf(openPalmHand(scale = 1.25f)), 280L))
    }

    @Test
    fun handClassifier_detectsSnapAndPinchScroll() {
        val cSnap = HandGestureClassifier()
        val pinched = baseHand().apply {
            extendFinger(5, 6, 7, 8, -0.05f)
            this[4] = HandPoint(this[0].x, this[0].y - 0.16f)
            this[12] = HandPoint(this[0].x, this[0].y - 0.16f)
        }
        val released = baseHand().apply {
            extendFinger(5, 6, 7, 8, -0.05f)
            extendFinger(9, 10, 11, 12, 0.0f)
            this[4] = HandPoint(this[0].x - 0.18f, this[0].y - 0.10f)
        }
        assertNull(cSnap.processHands(listOf(pinched), 100L))
        assertEquals(HandGestureType.SNAP, cSnap.processHands(listOf(released), 220L))

        val cPinch = HandGestureClassifier()
        fun pinchAt(y: Float) = baseHand(wristY = y).apply {
            extendFinger(9, 10, 11, 12, 0.0f)
            extendFinger(13, 14, 15, 16, 0.05f)
            this[4] = HandPoint(this[0].x - 0.05f, this[0].y - 0.16f)
            this[8] = HandPoint(this[0].x - 0.05f, this[0].y - 0.16f)
        }
        cPinch.processHands(listOf(pinchAt(0.70f)), 100L)
        assertEquals(HandGestureType.PINCH_SCROLL_UP, cPinch.processHands(listOf(pinchAt(0.50f)), 260L))
    }

    @Test
    fun eyeDetector_winksOffByDefault_andDetectsTripleBlinkBrowYawnHeadGestures() {
        val defaults = GestureSettings()
        assertFalse(EyeGestureType.LEFT_WINK in defaults.enabledEyeGestures)
        assertFalse(EyeGestureType.RIGHT_WINK in defaults.enabledEyeGestures)

        // With default settings, wink does NOT fire
        val dDefault = EyeGestureDetector(defaults)
        assertNull(dDefault.processSample(EyeBlendshapeSample(blinkLeft = 0.9f, blinkRight = 0.05f), 100L))
        assertNull(dDefault.processSample(EyeBlendshapeSample(blinkLeft = 0.9f, blinkRight = 0.05f), 400L))

        // With LEFT_WINK enabled, wink DOES fire after hold
        val dWink = EyeGestureDetector(defaults.copy(enabledEyeGestures = defaults.enabledEyeGestures + EyeGestureType.LEFT_WINK))
        assertNull(dWink.processSample(EyeBlendshapeSample(blinkLeft = 0.9f, blinkRight = 0.05f), 100L))
        assertEquals(EyeGestureType.LEFT_WINK, dWink.processSample(EyeBlendshapeSample(blinkLeft = 0.9f, blinkRight = 0.05f), 320L))

        // Triple blink
        val dTriple = EyeGestureDetector(defaults)
        assertNull(dTriple.processSample(EyeBlendshapeSample(0.9f, 0.9f), 100L))
        assertNull(dTriple.processSample(EyeBlendshapeSample(0.05f, 0.05f), 220L))
        assertNull(dTriple.processSample(EyeBlendshapeSample(0.9f, 0.9f), 350L))
        assertNull(dTriple.processSample(EyeBlendshapeSample(0.05f, 0.05f), 470L))
        assertNull(dTriple.processSample(EyeBlendshapeSample(0.9f, 0.9f), 600L))
        assertEquals(EyeGestureType.TRIPLE_BLINK, dTriple.processSample(EyeBlendshapeSample(0.05f, 0.05f), 720L))

        // Eyebrow raise
        val dBrow = EyeGestureDetector(defaults)
        assertNull(dBrow.processSample(EyeBlendshapeSample(0f, 0f, browInnerUp = 0.75f), 100L))
        assertEquals(EyeGestureType.EYEBROW_RAISE, dBrow.processSample(EyeBlendshapeSample(0f, 0f, browInnerUp = 0.75f), 500L))

        // Yawn
        val dYawn = EyeGestureDetector(defaults)
        assertNull(dYawn.processSample(EyeBlendshapeSample(0f, 0f, jawOpen = 0.78f), 100L))
        assertEquals(EyeGestureType.YAWN, dYawn.processSample(EyeBlendshapeSample(0f, 0f, jawOpen = 0.78f), 1_300L))

        // Head nod & shake & tilt
        val dNod = EyeGestureDetector(defaults)
        assertNull(dNod.processSample(EyeBlendshapeSample(0f, 0f, headPitchNorm = 0.12f), 100L))
        assertNull(dNod.processSample(EyeBlendshapeSample(0f, 0f, headPitchNorm = -0.12f), 350L))
        assertEquals(EyeGestureType.HEAD_NOD, dNod.processSample(EyeBlendshapeSample(0f, 0f, headPitchNorm = 0.12f), 600L))

        val dShake = EyeGestureDetector(defaults)
        assertNull(dShake.processSample(EyeBlendshapeSample(0f, 0f, headYawNorm = 0.14f), 100L))
        assertNull(dShake.processSample(EyeBlendshapeSample(0f, 0f, headYawNorm = -0.14f), 350L))
        assertEquals(EyeGestureType.HEAD_SHAKE, dShake.processSample(EyeBlendshapeSample(0f, 0f, headYawNorm = 0.14f), 600L))

        val dTilt = EyeGestureDetector(defaults)
        assertNull(dTilt.processSample(EyeBlendshapeSample(0f, 0f, headRollDeg = -22f), 100L))
        assertEquals(EyeGestureType.HEAD_TILT_LEFT, dTilt.processSample(EyeBlendshapeSample(0f, 0f, headRollDeg = -22f), 600L))
    }

    @Test
    fun gestureConfigStore_roundTripsCustomMappingsAndProfile() {
        val original = GestureSettings(
            profile = GestureProfile.PDF_READER,
            customHandActions = mapOf(HandGestureType.OK_SIGN to GestureActionType.QUIZ_ME),
            customEyeActions = mapOf(EyeGestureType.HEAD_NOD to GestureActionType.SCROLL_DOWN)
        )
        GestureConfigStore.save(context, original)
        GestureConfigStore.invalidateCache()
        val loaded = GestureConfigStore.load(context)
        assertEquals(GestureProfile.PDF_READER, loaded.profile)
        assertEquals(GestureActionType.QUIZ_ME, loaded.customHandActions[HandGestureType.OK_SIGN])
        assertEquals(GestureActionType.SCROLL_DOWN, loaded.customEyeActions[EyeGestureType.HEAD_NOD])
        assertFalse(EyeGestureType.LEFT_WINK in loaded.enabledEyeGestures)
    }

    @Test
    fun studyWellnessEngine_autoPauseResumeXpStreakAndEyeCare() {
        StudyWellnessEngine.saveConfig(context, WellnessConfig(smartAutoPauseEnabled = true, presenceTimeoutSec = 60, eyeCare2020Enabled = true, postureDistanceNudgeEnabled = true))
        StudySessionManager.startFocus(context, minutes = 25, activateBlocker = false)
        val t0 = StudySessionManager.state.value.startedAtMs

        // First face seen at normal distance
        assertNull(StudyWellnessEngine.onFaceDetected(context, faceWidthRatio = 0.35f, nowMs = t0))
        // Posture nudge when too close
        val postureMsg = StudyWellnessEngine.onFaceDetected(context, faceWidthRatio = 0.62f, nowMs = t0 + 10_000L)
        assertNotNull(postureMsg)
        // Auto-pause after 65s absence
        val pauseMsg = StudyWellnessEngine.checkPresenceAndEyeCare(context, nowMs = t0 + 76_000L)
        assertNotNull(pauseMsg)
        assertTrue(StudySessionManager.state.value.isPaused)
        // Auto-resume on face return
        val resumeMsg = StudyWellnessEngine.onFaceDetected(context, faceWidthRatio = 0.32f, nowMs = t0 + 90_000L)
        assertNotNull(resumeMsg)
        assertFalse(StudySessionManager.state.value.isPaused)
        // 20-20-20 nudge after 20m focus (update lastFaceSeen first so auto-pause doesn't trigger)
        StudyWellnessEngine.onFaceDetected(context, faceWidthRatio = 0.32f, nowMs = t0 + 21 * 60_000L)
        val eyeMsg = StudyWellnessEngine.checkPresenceAndEyeCare(context, nowMs = t0 + 21 * 60_000L)
        assertTrue(eyeMsg.orEmpty().contains("20-20-20"))

        // XP & streak
        StudyWellnessEngine.awardStudyXp(context, xpDelta = 120, todayFocusMinutes = 60, dailyGoalMinutes = 45, nowMs = t0)
        val s = StudyWellnessEngine.load(context)
        assertEquals(120, s.totalXp)
        assertEquals(2, s.level)
        assertEquals(1, s.currentStreakDays)
        assertTrue(StudyWellnessEngine.buildEndOfDaySummary(context, t0).contains("Daily Scorecard"))
    }

    @Test
    fun proceduralNoiseGenerator_producesAudibleSamplesForAllTracks() {
        val pcm = ShortArray(512)
        AmbientTrack.entries.forEach { track ->
            val gen = ProceduralNoiseGenerator(seed = 7L)
            gen.fillBuffer(pcm, track, volume = 0.7f)
            val peak = pcm.maxOf { abs(it.toInt()) }
            assertTrue("Expected audible output for $track but peak was $peak", peak > 20)
        }
    }

    @Test
    fun blockingProfilesAndDailyUnlockTokens_areEnforced() {
        LockdownPolicyEngine.applyBlockingProfile(context, BlockingProfile.EXAM)
        assertEquals(BlockingProfile.EXAM, LockdownPolicyEngine.loadConfig(context).blockingProfile)
        assertTrue(LockdownPolicyEngine.loadConfig(context).immediateBlockEnabled)
        assertEquals(0, LockdownPolicyEngine.getRemainingTempUnlockTokens(context))
        assertEquals(0L, LockdownPolicyEngine.grantTemporaryUnlock(context, 5))

        // Custom limit = 0 denies unlocks
        LockdownPolicyEngine.saveConfig(context, LockdownPolicyEngine.loadConfig(context).copy(blockingProfile = BlockingProfile.CUSTOM, dailyTempUnlockLimit = 0))
        assertEquals(0L, LockdownPolicyEngine.grantTemporaryUnlock(context, 5))

        // Custom limit = 2 allows exactly 2 unlocks today
        LockdownPolicyEngine.saveConfig(context, LockdownPolicyEngine.loadConfig(context).copy(dailyTempUnlockLimit = 2))
        assertEquals(2, LockdownPolicyEngine.getRemainingTempUnlockTokens(context))
        assertTrue(LockdownPolicyEngine.grantTemporaryUnlock(context, 5) > 0L)
        assertEquals(1, LockdownPolicyEngine.getRemainingTempUnlockTokens(context))
        assertTrue(LockdownPolicyEngine.grantTemporaryUnlock(context, 5) > 0L)
        assertEquals(0, LockdownPolicyEngine.getRemainingTempUnlockTokens(context))
        assertEquals(0L, LockdownPolicyEngine.grantTemporaryUnlock(context, 5))
    }

    @Test
    fun flashcardRepository_schedulesSm2LiteAndImportsJson() {
        val repo = FlashcardRepository.getInstance(context)
        val count = repo.importFromAiJson(
            """[{"front":"Derivative of sin(x)?","back":"cos(x)"},{"q":"SI unit of force?","a":"Newton"}]""",
            deck = "Physics & Math"
        )
        assertEquals(2, count)
        val first = repo.dueCards().first()
        val now = System.currentTimeMillis()
        // Good (quality 1) from reps=0 -> interval 1 day
        val afterGood = repo.reviewCard(first.id, quality = 1, nowMs = now)
        assertNotNull(afterGood)
        assertEquals(1, afterGood!!.intervalDays)
        assertEquals(1, afterGood.reps)
        // Again (quality 0) resets reps to 0
        val afterAgain = repo.reviewCard(first.id, quality = 0, nowMs = now)
        assertEquals(0, afterAgain!!.reps)
        assertEquals(0, afterAgain.intervalDays)
        repo.deleteCard(first.id)
    }
}
