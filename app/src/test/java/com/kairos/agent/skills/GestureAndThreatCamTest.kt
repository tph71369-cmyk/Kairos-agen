package com.kairos.agent.skills

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureAndThreatCamTest {

    private fun makeHand(indexTipX: Float, middleTipX: Float, curled: Boolean = true): List<HandPoint> {
        val pts = MutableList(21) { HandPoint(0.5f, 0.5f) }
        // Index extended: tip(8).y < pip(6).y
        pts[6] = HandPoint(0.45f, 0.55f)
        pts[8] = HandPoint(indexTipX, 0.25f)
        // Middle extended: tip(12).y < pip(10).y
        pts[10] = HandPoint(0.55f, 0.55f)
        pts[12] = HandPoint(middleTipX, 0.25f)
        // Ring (16) and pinky (20) curled below PIP (14, 18) when curled == true
        pts[14] = HandPoint(0.62f, 0.60f)
        pts[16] = HandPoint(0.62f, if (curled) 0.78f else 0.30f)
        pts[18] = HandPoint(0.68f, 0.62f)
        pts[20] = HandPoint(0.68f, if (curled) 0.80f else 0.32f)
        return pts
    }

    @Test
    fun scissorGestureDetector_triggersOnlyOnOpenVToSnipWithinWindowAndRespectsCooldown() {
        val detector = ScissorGestureDetector()
        // Open V (distance = 0.14)
        assertFalse(detector.onLandmarks(makeHand(0.43f, 0.57f), nowMs = 1_000L))
        // Snip within 300ms (distance = 0.02) -> trigger!
        assertTrue(detector.onLandmarks(makeHand(0.49f, 0.51f), nowMs = 1_300L))
        // Immediate repeat inside 2.5s cooldown -> ignored
        assertFalse(detector.onLandmarks(makeHand(0.43f, 0.57f), nowMs = 1_600L))
        assertFalse(detector.onLandmarks(makeHand(0.49f, 0.51f), nowMs = 1_900L))
        // After cooldown with ring/pinky NOT curled -> ignored
        assertFalse(detector.onLandmarks(makeHand(0.43f, 0.57f, curled = false), nowMs = 4_500L))
        assertFalse(detector.onLandmarks(makeHand(0.49f, 0.51f, curled = false), nowMs = 4_700L))
        // After cooldown, valid open V -> snip after 900ms (> 600ms window) -> ignored
        assertFalse(detector.onLandmarks(makeHand(0.43f, 0.57f), nowMs = 5_000L))
        assertFalse(detector.onLandmarks(makeHand(0.49f, 0.51f), nowMs = 5_900L))
        // After cooldown, valid open V -> snip within 400ms -> trigger!
        assertFalse(detector.onLandmarks(makeHand(0.43f, 0.57f), nowMs = 6_000L))
        assertTrue(detector.onLandmarks(makeHand(0.49f, 0.51f), nowMs = 6_400L))
    }

    @Test
    fun threatCamMonitor_detectsMotionZoneAndBrightnessSpike() {
        val w = 32
        val h = 24
        val prev = ByteArray(w * h) { 40 }
        val curr = prev.copyOf()
        // Strong motion spike on the right third of the frame
        for (y in 0 until h) {
            for (x in (w * 2) / 3 until w) {
                curr[y * w + x] = 200.toByte()
            }
        }
        val res = ThreatCamMonitor.analyzeLuma(curr, prev, w, h, prevBrightness = 40f, step = 2)
        assertTrue(res.threatDetected)
        assertEquals("right", res.zone)
        assertTrue(res.motionScore >= 20f)
    }
}
