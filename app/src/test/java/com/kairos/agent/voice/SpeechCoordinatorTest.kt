package com.kairos.agent.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechCoordinatorTest {

    @Test
    fun singleTurn_neverCancelsItselfEvenWhenOnStopPreviousCancels() {
        val coord = SpeechCoordinator()
        val sessionId = coord.beginSession("turn_1") {
            // Simulate legacy callback attempting to stop previous turn
            coord.cancelActiveSession("superseded_by_new_turn") {}
        }
        assertTrue("Single turn must remain active", coord.isSessionActive(sessionId))
        assertFalse("Single turn must never be stale", coord.isStale(sessionId))
        assertEquals(sessionId, coord.currentSessionId())
    }

    @Test
    fun turnAThenTurnB_makesAStaleAndBActive() {
        val coord = SpeechCoordinator()
        val sessionA = coord.beginSession("turn_A") {}
        assertTrue(coord.isSessionActive(sessionA))
        assertFalse(coord.isStale(sessionA))

        val sessionB = coord.beginSession("turn_B") {
            coord.stopAudioOnly("superseded_by_new_turn") {}
        }
        assertTrue("Session B ID must exceed A", sessionB > sessionA)
        assertTrue("Session A must be stale after B starts", coord.isStale(sessionA))
        assertFalse("Session A must no longer be active", coord.isSessionActive(sessionA))
        assertTrue("Session B must be active", coord.isSessionActive(sessionB))
        assertFalse("Session B must not be stale", coord.isStale(sessionB))
    }

    @Test
    fun stopAudioOnly_doesNotInvalidateActiveSession() {
        val coord = SpeechCoordinator()
        var stopCalled = 0
        val sessionId = coord.beginSession("turn_1") {}
        coord.stopAudioOnly("voice_msg_start") { stopCalled++ }
        assertEquals(1, stopCalled)
        assertTrue(coord.isSessionActive(sessionId))
        assertFalse(coord.isStale(sessionId))
    }

    @Test
    fun cancelWithMaxSession_doesNotCancelNewerSession() {
        val coord = SpeechCoordinator()
        val s1 = coord.beginSession("turn_1") {}
        val s2 = coord.beginSession("turn_2") {}
        coord.cancelActiveSession("late_cancel_for_s1", maxSessionToCancel = s1) {}
        assertTrue("Newer session s2 must stay active", coord.isSessionActive(s2))
        assertFalse("Newer session s2 must not become stale", coord.isStale(s2))
        assertTrue("Older session s1 remains stale", coord.isStale(s1))
    }
}
