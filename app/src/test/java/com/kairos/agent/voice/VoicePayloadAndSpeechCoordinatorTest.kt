package com.kairos.agent.voice

import com.kairos.agent.brain.VoiceMessageSender
import com.kairos.agent.brain.VoiceSendResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class VoicePayloadAndSpeechCoordinatorTest {

    private fun buildPcmWav(durationMs: Int, amplitude: Int = 8_000, sampleRate: Int = 16_000): ByteArray {
        val sampleCount = (sampleRate * durationMs) / 1000
        val dataSize = sampleCount * 2
        val bb = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(36 + dataSize)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(1)
        bb.putShort(1)
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * 2)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataSize)
        for (i in 0 until sampleCount) {
            val sample = if (amplitude == 0) 0 else if ((i / 16) % 2 == 0) amplitude else -amplitude
            bb.putShort(sample.toShort())
        }
        return bb.array()
    }

    @Test
    fun payloadIsolation_purgesCachedAudioFilesAndBlocksLeakedPrompts() {
        val tempDir = File.createTempFile("kairos_voice_dir_", "").apply {
            delete()
            mkdirs()
        }
        try {
            val staleWav = File(tempDir, "old.wav").apply { writeBytes(ByteArray(64)) }
            val staleAac = File(tempDir, "old.aac").apply { writeBytes(ByteArray(64)) }
            val staleOgg = File(tempDir, "old.ogg").apply { writeBytes(ByteArray(64)) }
            val keepTxt = File(tempDir, "notes.txt").apply { writeText("keep") }

            val removed = VoiceMessageSender.purgeStaleAudioFiles(tempDir)
            assertEquals(3, removed)
            assertFalse(staleWav.exists())
            assertFalse(staleAac.exists())
            assertFalse(staleOgg.exists())
            assertTrue(keepTxt.exists())
        } finally {
            tempDir.deleteRecursively()
        }

        assertNotNull(VoiceMessageSender.validateOutgoingTranscript(""))
        assertNotNull(VoiceMessageSender.validateOutgoingTranscript("   "))
        assertNotNull(VoiceMessageSender.validateOutgoingTranscript("Read aloud exactly, do not answer: hello"))
        assertNotNull(VoiceMessageSender.validateOutgoingTranscript("Say only the following words out loud"))
        assertNull(VoiceMessageSender.validateOutgoingTranscript("Hello Hamraz, I will be there in ten minutes."))
    }

    @Test
    fun preSendContentGuard_validatesReceiptAndRejectsAnyMismatchOrTamper() {
        val wavFile = File.createTempFile("kairos_guard_", ".wav")
        val shortFile = File.createTempFile("kairos_short_guard_", ".wav")
        val goodEveningFile = File.createTempFile("kairos_ge_", ".wav")
        val silentFile = File.createTempFile("kairos_silent_", ".wav")
        try {
            wavFile.writeBytes(buildPcmWav(1_500))
            shortFile.writeBytes(buildPcmWav(250)) // < max(350ms, 40ms * 9 = 360ms)
            goodEveningFile.writeBytes(buildPcmWav(976)) // "good evening" = 12 chars -> min 480ms, 976ms MUST pass
            silentFile.writeBytes(buildPcmWav(1_500, amplitude = 0))
            val durationMs = VoiceMessageSender.measureWavDurationMs(wavFile)
            val receipt = VoiceMessageSender.buildPayloadReceipt(
                commandId = "cmd-101",
                text = "Meeting moved to 5 PM",
                outFile = wavFile,
                durationMs = durationMs,
                engine = "Gemini TTS"
            )

            // Valid binding passes
            assertNull(VoiceMessageSender.verifyPayloadBinding(receipt, "cmd-101", "Meeting moved to 5 PM", wavFile))

            // Wrong commandId rejected
            assertNotNull(VoiceMessageSender.verifyPayloadBinding(receipt, "cmd-202", "Meeting moved to 5 PM", wavFile))

            // Wrong message text rejected
            assertNotNull(VoiceMessageSender.verifyPayloadBinding(receipt, "cmd-101", "Different message", wavFile))

            // Tampered sourceId rejected
            assertNotNull(
                VoiceMessageSender.verifyPayloadBinding(
                    receipt.copy(sourceId = "cmd-101:fake"),
                    "cmd-101",
                    "Meeting moved to 5 PM",
                    wavFile
                )
            )

            // "good evening" at 976ms passes dynamic guard (max(350, 40*12) = 480ms)
            val geReceipt = VoiceMessageSender.buildPayloadReceipt(
                commandId = "cmd-ge",
                text = "good evening",
                outFile = goodEveningFile,
                durationMs = VoiceMessageSender.measureWavDurationMs(goodEveningFile),
                engine = "Android TTS"
            )
            assertNull(VoiceMessageSender.verifyPayloadBinding(geReceipt, "cmd-ge", "good evening", goodEveningFile))

            // Short duration rejected (250ms < 360ms)
            val shortReceipt = VoiceMessageSender.buildPayloadReceipt(
                commandId = "cmd-102",
                text = "Too short",
                outFile = shortFile,
                durationMs = VoiceMessageSender.measureWavDurationMs(shortFile),
                engine = "Android TTS"
            )
            assertNotNull(VoiceMessageSender.verifyPayloadBinding(shortReceipt, "cmd-102", "Too short", shortFile))

            // Near-silent audio rejected even if duration >= minimum
            val silentReceipt = VoiceMessageSender.buildPayloadReceipt(
                commandId = "cmd-sil",
                text = "Hello there",
                outFile = silentFile,
                durationMs = VoiceMessageSender.measureWavDurationMs(silentFile),
                engine = "Android TTS"
            )
            assertNotNull(VoiceMessageSender.verifyPayloadBinding(silentReceipt, "cmd-sil", "Hello there", silentFile))

            // Tampered file bytes rejected
            wavFile.appendBytes(byteArrayOf(1, 2, 3, 4))
            assertNotNull(VoiceMessageSender.verifyPayloadBinding(receipt, "cmd-101", "Meeting moved to 5 PM", wavFile))
        } finally {
            wavFile.delete()
            shortFile.delete()
            goodEveningFile.delete()
            silentFile.delete()
        }
    }

    @Test
    fun controlPhraseGuard_andGeminiTtsPayloadHasNoDeveloperInstruction() {
        assertTrue(VoiceMessageSender.isControlPhrase("try again"))
        assertTrue(VoiceMessageSender.isControlPhrase("Retry!"))
        assertTrue(VoiceMessageSender.isControlPhrase("do it again"))
        assertNotNull(VoiceMessageSender.validateOutgoingTranscript("try again", allowLiteralControl = false))
        assertNull(VoiceMessageSender.validateOutgoingTranscript("try again", allowLiteralControl = true))

        val ttsJson = GeminiTtsEngine.buildTtsRequestJson(
            voiceName = "Puck",
            promptText = "Say in a calm voice: good evening"
        ).toString()
        assertFalse(ttsJson.contains("systemInstruction"))
        assertFalse(ttsJson.contains("system_instruction"))
        assertFalse(ttsJson.contains("developerInstruction"))
        assertTrue(ttsJson.contains("Say in a calm voice: good evening"))
    }

    @Test
    fun speechCoordinator_serializesExclusivePlaybackStopsMediaAndDropsStaleSessions() = runBlocking {
        val coord = SpeechCoordinator()
        val stopCalls = AtomicInteger(0)
        val mediaStops = AtomicInteger(0)
        coord.activeMediaStopper = { mediaStops.incrementAndGet() }

        val s1 = coord.beginSession("turn-1") { stopCalls.incrementAndGet() }
        assertEquals(1, stopCalls.get())
        assertEquals(1, mediaStops.get())

        val activeCount = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()

        val job1 = async {
            coord.runExclusive(s1, "utt-1", "gemini", onStopAll = { stopCalls.incrementAndGet() }) {
                val now = activeCount.incrementAndGet()
                maxConcurrent.updateAndGet { maxOf(it, now) }
                firstEntered.complete(Unit)
                releaseFirst.await()
                activeCount.decrementAndGet()
                "Gemini"
            }
        }
        firstEntered.await()

        // Same-session utterance waits for mutex (never overlaps!)
        val job1b = async {
            coord.runExclusive(s1, "utt-2", "android", onStopAll = { stopCalls.incrementAndGet() }) {
                val now = activeCount.incrementAndGet()
                maxConcurrent.updateAndGet { maxOf(it, now) }
                delay(15L)
                activeCount.decrementAndGet()
                "Android"
            }
        }

        // Start a brand-new session s2 while s1 is mid-flight -> s1's queued utt-2 MUST be dropped!
        delay(20L)
        val s2 = coord.beginSession("turn-2") { stopCalls.incrementAndGet() }
        releaseFirst.complete(Unit)

        assertEquals("Gemini", job1.await())
        assertEquals(SpeechCoordinator.DROPPED_STALE, job1b.await())
        assertEquals(1, maxConcurrent.get())

        // Stale session call before lock is dropped immediately
        val dropped = coord.runExclusive(s1, "utt-old", "android", onStopAll = { stopCalls.incrementAndGet() }) {
            "Android"
        }
        assertEquals(SpeechCoordinator.DROPPED_STALE, dropped)

        // Fresh session s2 executes cleanly
        val ok = coord.runExclusive(s2, "utt-fresh", "android", onStopAll = { stopCalls.incrementAndGet() }) {
            "Android"
        }
        assertEquals("Android", ok)
    }

    @Test
    fun deliveryStatus_onlySentWhenBubbleVerified() {
        val verified = VoiceSendResult(ok = true, verifiedBubble = true, detail = "Verified")
        val unconfirmed = VoiceSendResult(ok = true, verifiedBubble = false, detail = "No bubble")
        val failed = VoiceSendResult(ok = false, verifiedBubble = false, detail = "Failed")

        assertEquals("sent", verified.statusLabel)
        assertEquals("unconfirmed", unconfirmed.statusLabel)
        assertEquals("failed", failed.statusLabel)
    }
}
