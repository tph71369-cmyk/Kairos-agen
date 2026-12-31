package com.kairos.agent.voice

import com.kairos.agent.brain.VoiceMacroStore
import com.kairos.agent.device.UiSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class AudioAndMacroTest {

    @Test
    fun highPassFilter_attenuatesDcAndLowFrequencyHum() {
        val dsp = AudioDspPipeline(sampleRateHz = 16_000, cutoffHz = 100f)
        // Warm up with a steady 20 Hz rumble + DC offset
        var lastPeak = 0
        repeat(15) {
            val frame = ShortArray(320) { i ->
                val sampleIdx = it * 320 + i
                (1200.0 + 3000.0 * sin(2.0 * PI * 20.0 * sampleIdx / 16_000.0)).toInt().toShort()
            }
            dsp.processInPlace(frame, frame.size, noiseFloorRms = 40f)
            if (it == 14) {
                lastPeak = frame.maxOf { s -> abs(s.toInt()) }
            }
        }
        assertTrue("Expected 100Hz HPF to strongly attenuate DC + 20Hz hum, peak=$lastPeak", lastPeak < 600)
    }

    @Test
    fun speechLikelihood_scoresSpeechHigherThanHumAndClaps() {
        val speechScore = AudioDspPipeline.computeSpeechLikelihood(snr = 6.0f, zcr = 0.08f, crestFactor = 4.2f)
        val humScore = AudioDspPipeline.computeSpeechLikelihood(snr = 1.6f, zcr = 0.004f, crestFactor = 1.15f)
        val clapScore = AudioDspPipeline.computeSpeechLikelihood(snr = 6.0f, zcr = 0.45f, crestFactor = 16.0f)

        assertTrue("speech=$speechScore should exceed hum=$humScore", speechScore > humScore + 0.4f)
        assertTrue("speech=$speechScore should exceed clap=$clapScore", speechScore > clapScore + 0.3f)
        assertTrue("speech=$speechScore should be high", speechScore >= 0.85f)
    }

    @Test
    fun speakerVerifier_matchesSameVoiceAndRejectsDistinctVoice() {
        val verifier = SpeakerVerifier(context = null)
        val ownerEnroll = synthVoice(f0 = 135.0, formants = doubleArrayOf(380.0, 1100.0, 2400.0), samples = 16_000)
        val ownerTest = synthVoice(f0 = 140.0, formants = doubleArrayOf(395.0, 1120.0, 2430.0), samples = 16_000)
        val otherSpeaker = synthVoice(f0 = 245.0, formants = doubleArrayOf(700.0, 1850.0, 3150.0), samples = 16_000)

        assertTrue(verifier.enroll(ownerEnroll))
        val match = verifier.verify(ownerTest, threshold = 0.78f)
        val other = verifier.verify(otherSpeaker, threshold = 0.78f)

        assertTrue("Same voice should match: $match", match.accepted && match.similarity > 0.9f)
        assertTrue(
            "Same voice (${match.similarity}) must score higher than distinct voice (${other.similarity})",
            match.similarity > other.similarity + 0.2f
        )
        assertFalse("Distinct voice should be rejected: $other", other.accepted)
    }

    @Test
    fun voiceMacroStore_defaultsAddFindDeleteAndTreeHash() {
        val store = VoiceMacroStore(context = null)
        assertNotNull(store.findMatch("study mode"))
        assertNotNull(store.findMatch("run bedtime"))
        assertNotNull(store.findMatch("enable gaming mode!"))

        val added = store.addOrUpdate("Morning Start", listOf("wifi on", "volume up"))
        assertNotNull(added)
        assertEquals("morning start", store.findMatch("morning start")?.triggerPhrase)

        store.delete(added!!.id)
        assertNull(store.findMatch("morning start"))

        val s1 = UiSnapshot(packageName = "com.example.a", windowTitle = "Chat", scrollSignature = "0")
        val s2 = UiSnapshot(packageName = "com.example.a", windowTitle = "Chat", scrollSignature = "0")
        val s3 = UiSnapshot(packageName = "com.example.a", windowTitle = "Settings", scrollSignature = "1")

        assertEquals(VoiceMacroStore.computeTreeHash(s1), VoiceMacroStore.computeTreeHash(s2))
        assertNotEquals(VoiceMacroStore.computeTreeHash(s1), VoiceMacroStore.computeTreeHash(s3))
    }

    private fun synthVoice(f0: Double, formants: DoubleArray, samples: Int): ShortArray {
        val sr = 16_000.0
        return ShortArray(samples) { i ->
            val t = i / sr
            val sig = 0.45 * sin(2.0 * PI * f0 * t) +
                0.30 * sin(2.0 * PI * formants[0] * t) +
                0.20 * sin(2.0 * PI * formants[1] * t) +
                0.15 * sin(2.0 * PI * formants[2] * t)
            (sig * 9000.0).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}
