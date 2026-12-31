package com.kairos.agent.voice

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import com.kairos.agent.core.DebugLog
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

data class WavPcmData(
    val pcmBytes: ByteArray,
    val sampleRateHz: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val durationMs: Long
)

data class SampleStats(
    val sampleCount: Int,
    val rms: Double,
    val peak: Int
) {
    fun isNearSilent(minRms: Double = 60.0, minPeak: Int = 250): Boolean =
        sampleCount == 0 || (rms < minRms && peak < minPeak)
}

data class TranscodedAudio(
    val file: File,
    val mimeType: String,
    val formatLabel: String,
    val byteCount: Long,
    val durationMs: Long
)

/**
 * Encodes synthesized PCM16 WAV speech into WhatsApp-compatible audio containers:
 * - Primary: AAC-LC inside MPEG-4 / M4A container (`audio/mp4`, `.m4a`).
 * - Secondary (preferred when available on API 29+): Opus inside OGG container (`audio/ogg`, `.ogg`).
 *
 * Uses strictly documented Android MediaCodec + MediaMuxer + MediaCodecList APIs.
 */
object AudioTranscoder {

    private const val AAC_BITRATE = 64_000
    private const val OPUS_BITRATE = 32_000
    private const val CODEC_TIMEOUT_US = 10_000L

    fun parseWavPcm(file: File): WavPcmData? {
        if (!file.exists() || file.length() < 44L) return null
        return runCatching {
            val bytes = file.readBytes()
            if (bytes.size < 44) return@runCatching null
            val riff = String(bytes, 0, 4, Charsets.US_ASCII)
            val wave = String(bytes, 8, 4, Charsets.US_ASCII)
            if (riff != "RIFF" || wave != "WAVE") return@runCatching null

            fun readU16LE(offset: Int): Int =
                (bytes[offset].toInt() and 0xFF) or
                    ((bytes[offset + 1].toInt() and 0xFF) shl 8)

            fun readU32LE(offset: Int): Long =
                (bytes[offset].toLong() and 0xFF) or
                    ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
                    ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
                    ((bytes[offset + 3].toLong() and 0xFF) shl 24)

            var channels = 1
            var sampleRate = 24_000
            var bitsPerSample = 16
            var byteRate = 0L
            var dataStart = -1
            var dataSize = 0
            var pos = 12
            while (pos + 8 <= bytes.size) {
                val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
                val chunkSize = readU32LE(pos + 4)
                val chunkDataStart = pos + 8
                if (chunkId == "fmt " && chunkSize >= 16 && chunkDataStart + 16 <= bytes.size) {
                    channels = readU16LE(chunkDataStart + 2).coerceAtLeast(1)
                    sampleRate = readU32LE(chunkDataStart + 4).toInt().coerceIn(8_000, 48_000)
                    byteRate = readU32LE(chunkDataStart + 8)
                    bitsPerSample = readU16LE(chunkDataStart + 14).coerceAtLeast(8)
                } else if (chunkId == "data") {
                    dataStart = chunkDataStart
                    dataSize = chunkSize.coerceAtMost((bytes.size - chunkDataStart).toLong().coerceAtLeast(0L)).toInt()
                    break
                }
                val advance = chunkSize + (chunkSize and 1L)
                if (advance <= 0L || chunkDataStart + advance > Int.MAX_VALUE) break
                pos = (chunkDataStart + advance).toInt()
            }
            if (dataStart < 0 || dataSize <= 0) return@runCatching null
            val effectiveByteRate = if (byteRate > 0L) byteRate else (sampleRate * channels * (bitsPerSample / 8)).toLong()
            val durationMs = if (effectiveByteRate > 0L) (dataSize * 1000L) / effectiveByteRate else 0L
            WavPcmData(
                pcmBytes = bytes.copyOfRange(dataStart, dataStart + dataSize),
                sampleRateHz = sampleRate,
                channels = channels,
                bitsPerSample = bitsPerSample,
                durationMs = durationMs
            )
        }.getOrNull()
    }

    /** Computes RMS energy and peak amplitude for 16-bit little-endian PCM WAV data. */
    fun analyzeWavSamples(file: File): SampleStats {
        val wav = parseWavPcm(file) ?: return SampleStats(0, 0.0, 0)
        if (wav.bitsPerSample != 16 || wav.pcmBytes.size < 2) return SampleStats(0, 0.0, 0)
        val bb = ByteBuffer.wrap(wav.pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = wav.pcmBytes.size / 2
        var sumSq = 0.0
        var peak = 0
        for (i in 0 until count) {
            val s = bb.short.toInt()
            val a = abs(s)
            if (a > peak) peak = a
            sumSq += s.toDouble() * s.toDouble()
        }
        val rms = if (count > 0) sqrt(sumSq / count) else 0.0
        return SampleStats(count, rms, peak)
    }

    fun isOpusOggEncodingAvailable(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            list.codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_OPUS, ignoreCase = true) }
            }
        }.getOrDefault(false)
    }

    /**
     * Transcodes a PCM16 WAV file to Opus-in-OGG (if API 29+ encoder is available and succeeds)
     * or AAC-LC in M4A (`audio/mp4`). Returns null if both fail.
     */
    fun transcodeWavForWhatsApp(
        wavFile: File,
        outDir: File,
        baseName: String
    ): TranscodedAudio? {
        val wav = parseWavPcm(wavFile) ?: run {
            DebugLog.warn("AudioTranscoder", "Could not parse WAV input: ${wavFile.name}")
            return null
        }
        outDir.mkdirs()

        // Prefer AAC-LC in M4A first for universal WhatsApp compatibility, then Opus-in-OGG as second format on API 29+.
        // If Opus-in-OGG is available on API 29+, attempt Opus first only if M4A fails? Per spec:
        // "Encode synthesized speech to AAC in an M4A container (audio/mp4); if Opus-in-OGG encoding is available (API 29+), prefer that as a second format."
        if (isOpusOggEncodingAvailable()) {
            val oggFile = File(outDir, "$baseName.ogg")
            val okOpus = encodePcmToOpusOgg(wav, oggFile)
            if (okOpus && oggFile.exists() && oggFile.length() > 128L) {
                DebugLog.info(
                    "AudioTranscoder",
                    "Encoded opus/ogg bytes=${oggFile.length()} durationMs=${wav.durationMs} sr=${wav.sampleRateHz}Hz"
                )
                return TranscodedAudio(oggFile, "audio/ogg", "opus/ogg", oggFile.length(), wav.durationMs)
            }
            runCatching { oggFile.delete() }
        }

        val m4aFile = File(outDir, "$baseName.m4a")
        val okAac = encodePcmToAacM4a(wav, m4aFile)
        if (okAac && m4aFile.exists() && m4aFile.length() > 128L) {
            DebugLog.info(
                "AudioTranscoder",
                "Encoded aac/m4a bytes=${m4aFile.length()} durationMs=${wav.durationMs} sr=${wav.sampleRateHz}Hz"
            )
            return TranscodedAudio(m4aFile, "audio/mp4", "aac/m4a", m4aFile.length(), wav.durationMs)
        }
        runCatching { m4aFile.delete() }
        return null
    }

    private fun encodePcmToAacM4a(wav: WavPcmData, outFile: File): Boolean =
        encodeWithMediaMuxer(
            wav = wav,
            outFile = outFile,
            mimeType = MediaFormat.MIMETYPE_AUDIO_AAC,
            muxerFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            bitRate = AAC_BITRATE,
            configureFormat = { fmt ->
                fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }
        )

    private fun encodePcmToOpusOgg(wav: WavPcmData, outFile: File): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        // Opus encoders on Android strictly require 8000/12000/16000/24000/48000 Hz.
        val opusRate = when {
            wav.sampleRateHz in setOf(8_000, 12_000, 16_000, 24_000, 48_000) -> wav.sampleRateHz
            else -> return false
        }
        return encodeWithMediaMuxer(
            wav = wav.copy(sampleRateHz = opusRate),
            outFile = outFile,
            mimeType = MediaFormat.MIMETYPE_AUDIO_OPUS,
            muxerFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG,
            bitRate = OPUS_BITRATE,
            configureFormat = {}
        )
    }

    private fun encodeWithMediaMuxer(
        wav: WavPcmData,
        outFile: File,
        mimeType: String,
        muxerFormat: Int,
        bitRate: Int,
        configureFormat: (MediaFormat) -> Unit
    ): Boolean {
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        return try {
            val format = MediaFormat.createAudioFormat(mimeType, wav.sampleRateHz, wav.channels).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
                configureFormat(this)
            }
            codec = MediaCodec.createEncoderByType(mimeType)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            if (outFile.exists()) outFile.delete()
            muxer = MediaMuxer(outFile.absolutePath, muxerFormat)

            val bufferInfo = MediaCodec.BufferInfo()
            var trackIndex = -1
            var inputOffset = 0
            var inputDone = false
            var outputDone = false
            var idleAfterEos = 0
            val bytesPerSampleFrame = wav.channels * (wav.bitsPerSample / 8)
            var totalFramesQueued = 0L

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf: ByteBuffer? = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            val remaining = wav.pcmBytes.size - inputOffset
                            if (remaining <= 0) {
                                val ptsUs = (totalFramesQueued * 1_000_000L) / wav.sampleRateHz
                                codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val toCopy = remaining.coerceAtMost(inBuf.capacity())
                                inBuf.put(wav.pcmBytes, inputOffset, toCopy)
                                val ptsUs = (totalFramesQueued * 1_000_000L) / wav.sampleRateHz
                                codec.queueInputBuffer(inIdx, 0, toCopy, ptsUs, 0)
                                inputOffset += toCopy
                                totalFramesQueued += toCopy / bytesPerSampleFrame.coerceAtLeast(1)
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputDone) {
                            idleAfterEos++
                            if (idleAfterEos > 200) {
                                DebugLog.warn("AudioTranscoder", "Timed out draining EOS for $mimeType")
                                return false
                            }
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        idleAfterEos = 0
                        if (muxerStarted) {
                            DebugLog.warn("AudioTranscoder", "Unexpected format change for $mimeType")
                            return false
                        }
                        trackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outIdx >= 0 -> {
                        idleAfterEos = 0
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                            muxerStarted
                        ) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIndex, outBuf, bufferInfo)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
            muxerStarted
        } catch (t: Throwable) {
            DebugLog.warn("AudioTranscoder", "Encoding $mimeType failed: ${t.message}")
            false
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
        }
    }
}
