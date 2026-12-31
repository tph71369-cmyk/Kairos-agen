package com.kairos.agent.brain

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import androidx.core.content.FileProvider
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.DeviceIntents
import com.kairos.agent.voice.AudioTranscoder
import com.kairos.agent.voice.SampleStats
import com.kairos.agent.voice.SpeechCoordinator
import com.kairos.agent.voice.TtsChain
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

data class VoicePayloadReceipt(
    val commandId: String,
    val textSha256: String,
    val fileSha256: String,
    val filePath: String,
    val sourceId: String,
    val durationMs: Long,
    val byteCount: Long,
    val engine: String,
    val formatLabel: String = "wav",
    val sampleStats: SampleStats = SampleStats(0, 0.0, 0)
)

data class VoiceSendResult(
    val ok: Boolean,
    val verifiedBubble: Boolean,
    val detail: String,
    val statusLabel: String = if (verifiedBubble) "sent" else if (ok) "unconfirmed" else "failed",
    val payloadReceipt: VoicePayloadReceipt? = null,
    val strategyUsed: String = "none"
)

/**
 * Phase 6b 3-mode voice message sender (tts_text | record_now | file):
 * - tts_text: synthesizes to PCM WAV (mutex-isolated), validates dynamic short-audio + silence guard,
 *   transcodes to Opus/OGG (API 29+ when available) or AAC-LC/M4A (audio/mp4), shares via FileProvider
 *   with FLAG_GRANT_READ_URI_PERMISSION, deletes temp files afterwards, and logs VOICEMSG.
 * - Delivery strategies tried in order, each verified by an outgoing audio bubble:
 *   (a) Open chat via deep link -> attach audio inside chat (paperclip -> Audio/Document -> pick file)
 *   (b) Direct ACTION_SEND with target WhatsApp package (no chooser)
 *   (c) Share picker with ACTION_SET_TEXT search + scrolling + name/number matching
 * - record_now: pauses Kairos's own AudioRecord, shows "Speak now" cue & countdown, finds mic button
 *   strictly by node, holds via continuous willContinue gesture stroke until 1.2s silence or 60s max,
 *   verifies audio bubble, resumes listener.
 */
class VoiceMessageSender(
    private val context: Context,
    private val ttsChain: TtsChain
) {
    private val _recordingCountdownSec = MutableStateFlow(0)
    val recordingCountdownSec: StateFlow<Int> = _recordingCountdownSec.asStateFlow()

    private val _recordingPrompt = MutableStateFlow<String?>(null)
    val recordingPrompt: StateFlow<String?> = _recordingPrompt.asStateFlow()

    suspend fun send(
        task: PendingTask,
        settings: KairosSettings,
        pauseListener: () -> Unit,
        resumeListener: () -> Unit,
        onProgress: (String) -> Unit,
        commandId: String = task.id
    ): VoiceSendResult {
        val app = task.slot("app") ?: "WhatsApp"
        val contact = task.slot("contact").orEmpty().trim()
        val phone = task.slot("phone").orEmpty().trim()
        val mode = AudioMode.fromString(task.slot("audioMode"))
            ?: if (task.hasSlot("text")) AudioMode.TTS_TEXT else AudioMode.RECORD_NOW
        val text = task.slot("text").orEmpty().trim()
        val allowLiteralControl = task.slot("allowLiteral") == "true"
        val fileUriStr = task.slot("fileUri").orEmpty().trim()
        val targetPkg = when {
            app.contains("telegram", ignoreCase = true) -> "org.telegram.messenger"
            else -> "com.whatsapp"
        }

        if (contact.isBlank() && phone.isBlank()) {
            return VoiceSendResult(false, false, "Missing contact for voice message.", statusLabel = "failed")
        }

        // Silence active TTS/media WITHOUT advancing sessionSeq so this turn stays active.
        ttsChain.stopAudioOnly("voice_msg_start_$commandId")

        return when (mode) {
            AudioMode.TTS_TEXT -> {
                val payloadErr = validateOutgoingTranscript(text, allowLiteralControl)
                if (payloadErr != null) {
                    DebugLog.warn("VoiceMsg", "Rejected payload cmd=$commandId reason=$payloadErr")
                    DebugLog.logVoiceMsg("none", 0L, 0L, "guard", false, payloadErr)
                    return VoiceSendResult(false, false, payloadErr, statusLabel = "failed")
                }

                onProgress("Synthesizing voice message…")
                val outDir = File(context.cacheDir, "voice_out").apply { mkdirs() }
                purgeStaleAudioFiles(outDir)
                val safeCmd = commandId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(24)
                val baseName = "kairos_cmd_${safeCmd}_${System.currentTimeMillis()}"
                val wavFile = File(outDir, "$baseName.wav")
                var encodedFile: File? = null

                try {
                    val sessionAtStart = ttsChain.speechCoordinator.currentSessionId()
                    val (synthOk, engine) = ttsChain.synthesizeToFile(
                        text = text,
                        language = task.language,
                        settings = settings,
                        outFile = wavFile,
                        isCancelled = { !ttsChain.speechCoordinator.isSessionActive(sessionAtStart) }
                    )
                    if (!ttsChain.speechCoordinator.isSessionActive(sessionAtStart)) {
                        return VoiceSendResult(false, false, "Voice message cancelled by newer command.", statusLabel = "failed")
                    }
                    if (!synthOk || !wavFile.exists()) {
                        DebugLog.logVoiceMsg("wav", 0L, 0L, "synth", false, "synthesis failed ($engine)")
                        return VoiceSendResult(false, false, "Could not synthesize requested text ($engine).", statusLabel = "failed")
                    }

                    val durationMs = measureAudioDurationMs(wavFile)
                    val sampleStats = AudioTranscoder.analyzeWavSamples(wavFile)
                    val wavReceipt = buildPayloadReceipt(
                        commandId = commandId,
                        text = text,
                        outFile = wavFile,
                        durationMs = durationMs,
                        engine = engine,
                        formatLabel = "wav",
                        sampleStats = sampleStats
                    )
                    val guardError = verifyPayloadBinding(wavReceipt, commandId, text, wavFile, allowLiteralControl)
                    DebugLog.info(
                        "VoiceMsg",
                        "cmd=$commandId textLen=${text.length} durationMs=$durationMs minReq=${minExpectedDurationMs(text)} samples=${sampleStats.sampleCount} rms=${"%.1f".format(Locale.US, sampleStats.rms)} peak=${sampleStats.peak} bytes=${wavReceipt.byteCount} engine=$engine guard=${guardError ?: "ok"}"
                    )
                    if (guardError != null) {
                        DebugLog.logVoiceMsg("wav", wavReceipt.byteCount, durationMs, "guard", false, guardError)
                        return VoiceSendResult(false, false, "Blocked voice send: $guardError", statusLabel = "failed")
                    }

                    // Transcode PCM WAV -> Opus/OGG (API 29+) or AAC-LC/M4A (audio/mp4) for WhatsApp compatibility
                    onProgress("Encoding audio for $app…")
                    val transcoded = AudioTranscoder.transcodeWavForWhatsApp(wavFile, outDir, baseName)
                    if (transcoded == null) {
                        val msg = "Audio transcoding failed (AAC/M4A encoder unavailable)."
                        DebugLog.logVoiceMsg("transcode_fail", wavFile.length(), durationMs, "transcode", false, msg)
                        return VoiceSendResult(false, false, msg, statusLabel = "failed")
                    }
                    encodedFile = transcoded.file
                    // Raw WAV is no longer needed once encoded
                    runCatching { wavFile.delete() }

                    val finalReceipt = buildPayloadReceipt(
                        commandId = commandId,
                        text = text,
                        outFile = transcoded.file,
                        durationMs = transcoded.durationMs,
                        engine = engine,
                        formatLabel = transcoded.formatLabel,
                        sampleStats = sampleStats
                    )
                    DebugLog.info(
                        "VoiceMsg",
                        "Encoded cmd=$commandId format=${transcoded.formatLabel} mime=${transcoded.mimeType} bytes=${transcoded.byteCount} durationMs=${transcoded.durationMs}"
                    )

                    val uri = runCatching {
                        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", transcoded.file)
                    }.getOrNull() ?: run {
                        DebugLog.logVoiceMsg(transcoded.formatLabel, transcoded.byteCount, transcoded.durationMs, "fileprovider", false, "FileProvider URI failed")
                        return VoiceSendResult(false, false, "FileProvider URI failed for encoded audio.", statusLabel = "failed")
                    }

                    sendWithStrategies(
                        uri = uri,
                        mimeType = transcoded.mimeType,
                        formatLabel = transcoded.formatLabel,
                        byteCount = transcoded.byteCount,
                        durationMs = transcoded.durationMs,
                        displayFileName = transcoded.file.name,
                        targetPkg = targetPkg,
                        appLabel = app,
                        contact = contact,
                        phone = phone,
                        onProgress = onProgress,
                        receipt = finalReceipt
                    )
                } finally {
                    // Always delete temporary audio files after send attempt completes
                    runCatching { if (wavFile.exists()) wavFile.delete() }
                    runCatching { encodedFile?.takeIf { it.exists() }?.delete() }
                }
            }

            AudioMode.FILE -> {
                val uri = fileUriStr.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
                    ?: return VoiceSendResult(false, false, "No audio file selected.", statusLabel = "failed")
                val mime = context.contentResolver.getType(uri) ?: "audio/mp4"
                val fileName = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
                sendWithStrategies(
                    uri = uri,
                    mimeType = mime,
                    formatLabel = mime,
                    byteCount = 0L,
                    durationMs = 0L,
                    displayFileName = fileName,
                    targetPkg = targetPkg,
                    appLabel = app,
                    contact = contact,
                    phone = phone,
                    onProgress = onProgress,
                    receipt = null
                )
            }

            AudioMode.RECORD_NOW -> {
                recordLiveHoldAndVerify(targetPkg, app, contact, phone, pauseListener, resumeListener, onProgress)
            }
        }
    }

    /**
     * Delivery strategies in order, each verified by an outgoing audio bubble:
     * (a) Open chat via deep link -> paperclip -> Audio/Document -> pick file -> Send -> verify
     * (b) Direct ACTION_SEND with target package (no chooser) -> pick if needed -> Send -> verify
     * (c) Share picker with ACTION_SET_TEXT search + scrolling + name/number matching -> Send -> verify
     */
    private suspend fun sendWithStrategies(
        uri: Uri,
        mimeType: String,
        formatLabel: String,
        byteCount: Long,
        durationMs: Long,
        displayFileName: String,
        targetPkg: String,
        appLabel: String,
        contact: String,
        phone: String,
        onProgress: (String) -> Unit,
        receipt: VoicePayloadReceipt?
    ): VoiceSendResult {
        val a11y = AgentAccessibilityService.instance
        if (a11y == null) {
            val shared = DeviceIntents.shareAudioToApp(context, uri, mimeType, targetPkg)
            val reason = "accessibility off; opened share=${shared}"
            DebugLog.logVoiceMsg(formatLabel, byteCount, durationMs, "share_no_a11y", false, reason)
            return VoiceSendResult(
                ok = false,
                verifiedBubble = false,
                detail = "Unconfirmed: opened $appLabel share sheet for $contact (enable Accessibility to send and verify audio bubble).",
                statusLabel = "unconfirmed",
                payloadReceipt = receipt,
                strategyUsed = "none"
            )
        }

        val failures = mutableListOf<String>()

        // Strategy (a): Deep-link directly into the chat, then attach audio via paperclip -> Audio/Document
        if (targetPkg.contains("whatsapp") && phone.isNotBlank() && displayFileName.isNotBlank()) {
            onProgress("Strategy (a): Opening $contact's chat to attach audio…")
            val resA = tryStrategyInChatAttach(a11y, phone, displayFileName, contact, appLabel)
            if (resA.first) {
                DebugLog.logVoiceMsg(formatLabel, byteCount, durationMs, "a_in_chat_attach", true, "verified outgoing bubble")
                return VoiceSendResult(
                    ok = true,
                    verifiedBubble = true,
                    statusLabel = "sent",
                    payloadReceipt = receipt,
                    strategyUsed = "a_in_chat_attach",
                    detail = "Voice message sent and verified via in-chat attachment ($contact on $appLabel)."
                )
            }
            failures.add("a:${resA.second}")
            DebugLog.info("VoiceMsg", "Strategy (a) failed: ${resA.second}")
        } else {
            failures.add("a:skipped(no_phone_or_non_wa)")
        }

        // Strategy (b): Direct ACTION_SEND to target package (no chooser fallback)
        onProgress("Strategy (b): Sharing $formatLabel directly to $appLabel…")
        val resB = tryStrategyShareSend(
            a11y = a11y,
            uri = uri,
            mimeType = mimeType,
            targetPkg = targetPkg,
            allowChooser = false,
            contact = contact,
            phone = phone
        )
        if (resB.first) {
            DebugLog.logVoiceMsg(formatLabel, byteCount, durationMs, "b_direct_action_send", true, "verified outgoing bubble")
            return VoiceSendResult(
                ok = true,
                verifiedBubble = true,
                statusLabel = "sent",
                payloadReceipt = receipt,
                strategyUsed = "b_direct_action_send",
                detail = "Voice message sent and verified via direct $appLabel share ($contact)."
            )
        }
        failures.add("b:${resB.second}")
        DebugLog.info("VoiceMsg", "Strategy (b) failed: ${resB.second}")

        // Strategy (c): Share picker with ACTION_SET_TEXT search + scrolling + name/number matching
        onProgress("Strategy (c): Searching picker for $contact…")
        val resC = tryStrategyShareSend(
            a11y = a11y,
            uri = uri,
            mimeType = mimeType,
            targetPkg = targetPkg,
            allowChooser = true,
            contact = contact,
            phone = phone
        )
        if (resC.first) {
            DebugLog.logVoiceMsg(formatLabel, byteCount, durationMs, "c_picker_search", true, "verified outgoing bubble")
            return VoiceSendResult(
                ok = true,
                verifiedBubble = true,
                statusLabel = "sent",
                payloadReceipt = receipt,
                strategyUsed = "c_picker_search",
                detail = "Voice message sent and verified via picker search ($contact on $appLabel)."
            )
        }
        failures.add("c:${resC.second}")

        val summary = failures.joinToString("; ")
        DebugLog.logVoiceMsg(formatLabel, byteCount, durationMs, "all_failed", false, summary)
        return VoiceSendResult(
            ok = false,
            verifiedBubble = false,
            statusLabel = "unconfirmed",
            payloadReceipt = receipt,
            strategyUsed = "none",
            detail = "Could not verify voice message bubble for $contact on $appLabel ($summary)."
        )
    }

    private suspend fun tryStrategyInChatAttach(
        a11y: AgentAccessibilityService,
        phone: String,
        fileName: String,
        contact: String,
        appLabel: String
    ): Pair<Boolean, String> {
        val opened = DeviceIntents.openWhatsAppChat(context, phone, null)
        if (!opened) return false to "deep_link_failed"
        delay(1_100L)

        val attachNode = a11y.findAttachButton() ?: return false to "attach_button_not_found"
        val tappedAttach = a11y.tapBounds(attachNode.bounds)
        if (!tappedAttach) return false to "attach_tap_failed"
        delay(650L)

        val pickedType = a11y.tapByText("Audio") ?: a11y.tapByText("Document")
            ?: return false to "audio_or_document_option_not_found"
        delay(800L)

        // Attempt to select the generated audio clip by filename stem
        val stem = fileName.substringBeforeLast('.')
        val pickedFile = a11y.tapByText(stem) ?: a11y.tapByText(fileName)
        if (pickedFile == null) {
            return false to "file_not_visible_in_${pickedType.lowercase(Locale.US)}_picker"
        }
        delay(650L)

        val bubblesBefore = a11y.countOutgoingAudioBubbles()
        val sent = a11y.tapSendButton(requireNonEmptyInput = false)
            ?: return false to "send_button_not_found"
        delay(1_000L)
        val verified = a11y.countOutgoingAudioBubbles() > bubblesBefore
        return if (verified) true to sent else false to "no_audio_bubble_after_send"
    }

    private suspend fun tryStrategyShareSend(
        a11y: AgentAccessibilityService,
        uri: Uri,
        mimeType: String,
        targetPkg: String,
        allowChooser: Boolean,
        contact: String,
        phone: String
    ): Pair<Boolean, String> {
        val shared = DeviceIntents.shareAudioToApp(
            context = context,
            audioUri = uri,
            mimeType = mimeType,
            packageName = targetPkg,
            allowChooserFallback = allowChooser
        )
        if (!shared) return false to "intent_launch_failed"
        delay(950L)

        // If chooser sheet appeared, pick target app first
        val snap = a11y.refreshTreeNow()
        if (allowChooser && !snap.packageName.contains("whatsapp", true) && !snap.packageName.contains("telegram", true)) {
            val appName = if (targetPkg.contains("telegram")) "Telegram" else "WhatsApp"
            a11y.tapByText(appName)
            delay(850L)
        }

        val picked = a11y.findAndTapContactInPicker(contact, phone)
            ?: return false to "contact_not_found_in_picker($contact)"
        delay(650L)

        val bubblesBefore = a11y.countOutgoingAudioBubbles()
        val sendLabel = a11y.tapSendButton(requireNonEmptyInput = false)
            ?: return false to "send_button_not_found_after($picked)"
        delay(1_000L)
        val verified = a11y.countOutgoingAudioBubbles() > bubblesBefore
        return if (verified) true to sendLabel else false to "no_audio_bubble_after_send"
    }

    private suspend fun recordLiveHoldAndVerify(
        targetPkg: String,
        appLabel: String,
        contact: String,
        phone: String,
        pauseListener: () -> Unit,
        resumeListener: () -> Unit,
        onProgress: (String) -> Unit
    ): VoiceSendResult {
        val a11y = AgentAccessibilityService.instance
            ?: return VoiceSendResult(false, false, "Enable Kairos Accessibility Service to record voice notes hands-free.")

        onProgress("Opening $contact's chat in $appLabel…")
        val opened = if (phone.isNotBlank() && targetPkg.contains("whatsapp")) {
            DeviceIntents.openWhatsAppChat(context, phone, null)
        } else {
            DeviceIntents.openApp(context, targetPkg)
        }
        if (!opened) return VoiceSendResult(false, false, "Could not open $appLabel.")

        delay(1_100L)
        if (phone.isBlank()) {
            val tapped = a11y.findAndTapContactInPicker(contact, phone)
                ?: return VoiceSendResult(false, false, "Opened $appLabel, couldn't find chat for \"$contact\".")
            DebugLog.info("VoiceMsg", "recordLive opened chat \"$tapped\"")
            delay(700L)
        }

        val micNode = a11y.findVoiceMicButton()
            ?: return VoiceSendResult(false, false, "Could not find the voice note mic button in $contact's chat.")
        val bubblesBefore = a11y.countOutgoingAudioBubbles()

        // Pause Kairos's own AudioRecord so WhatsApp/Telegram gets clean mic access
        pauseListener()
        val keepHolding = AtomicBoolean(true)
        var monitorRecord: AudioRecord? = null
        try {
            val maxSec = 60
            _recordingPrompt.value = "Speak now"
            _recordingCountdownSec.value = maxSec
            onProgress("Speak now (${maxSec}s max)")
            delay(250L)

            val startMs = System.currentTimeMillis()
            var lastVoiceMs = startMs
            var sawSpeech = false
            val sampleRate = 16_000
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(3200)
            monitorRecord = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
            }.getOrNull()?.takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            runCatching { monitorRecord?.startRecording() }

            val buf = ShortArray(1600)
            val held = a11y.holdGestureAt(
                cx = micNode.bounds.exactCenterX(),
                cy = micNode.bounds.exactCenterY(),
                maxDurationMs = maxSec * 1_000L,
                shouldContinue = {
                    val elapsedMs = System.currentTimeMillis() - startMs
                    val rem = ((maxSec * 1_000L - elapsedMs) / 1000L).toInt().coerceAtLeast(0)
                    _recordingCountdownSec.value = rem

                    // Never cut off a hold prematurely before 1.2s minimum
                    if (elapsedMs < 1_200L) return@holdGestureAt true

                    val mr = monitorRecord
                    if (mr != null && mr.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        val read = mr.read(buf, 0, buf.size, AudioRecord.READ_NON_BLOCKING)
                        if (read > 0) {
                            var sum = 0.0
                            for (i in 0 until read) sum += buf[i].toDouble() * buf[i].toDouble()
                            val rms = sqrt(sum / read)
                            if (rms > 320.0) {
                                sawSpeech = true
                                lastVoiceMs = System.currentTimeMillis()
                            } else if (sawSpeech && System.currentTimeMillis() - lastVoiceMs >= 1_200L) {
                                keepHolding.set(false)
                            }
                        }
                    }
                    // If secondary AudioRecord is blocked by the OS, keep holding until user stops or 60s countdown finishes.
                    keepHolding.get() && rem > 0
                }
            )
            val heldElapsed = System.currentTimeMillis() - startMs

            delay(950L)
            val bubblesAfter = a11y.countOutgoingAudioBubbles()
            val verified = bubblesAfter > bubblesBefore
            DebugLog.logVoiceMsg(
                format = "live_mic_hold",
                bytes = 0L,
                durationMs = heldElapsed,
                strategy = "record_now",
                verified = verified,
                reason = if (verified) "ok" else "no_audio_bubble_after_release(held=$held)"
            )
            return VoiceSendResult(
                ok = held && verified,
                verifiedBubble = verified,
                strategyUsed = "record_now",
                statusLabel = when {
                    held && verified -> "sent"
                    held -> "unconfirmed"
                    else -> "failed"
                },
                detail = when {
                    held && verified -> "Recorded and verified voice message bubble in $contact's chat (${heldElapsed / 1000}s)."
                    held -> "Unconfirmed: released voice note after ${heldElapsed / 1000}s in $contact's chat, but no outgoing audio bubble was verified."
                    else -> "Could not hold the mic button in $contact's chat."
                }
            )
        } finally {
            runCatching { monitorRecord?.stop() }
            runCatching { monitorRecord?.release() }
            _recordingPrompt.value = null
            _recordingCountdownSec.value = 0
            resumeListener()
        }
    }

    private fun measureAudioDurationMs(file: File): Long {
        val wavMs = measureWavDurationMs(file)
        if (wavMs > 0L) return wavMs
        return runCatching {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(file.absolutePath)
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } finally {
                runCatching { mmr.release() }
            }
        }.getOrDefault(0L)
    }

    companion object {
        private val cachedAudioExts = setOf("wav", "aac", "ogg", "m4a", "mp3", "opus")

        /** Control phrases that must never be sent as literal message text unless explicitly quoted. */
        val CONTROL_PHRASES: Set<String> = setOf(
            "try again", "retry", "again", "do it again",
            "yes", "no", "ok", "okay", "cancel", "do it", "send it", "go ahead"
        )

        fun normalizeControlText(raw: String): String =
            raw.trim().lowercase(Locale.US)
                .replace(Regex("""[.!?,;:]+$"""), "")
                .replace(Regex("""\s+"""), " ")
                .trim()

        fun isControlPhrase(raw: String): Boolean =
            normalizeControlText(raw) in CONTROL_PHRASES

        /** Dynamic minimum duration guard: max(350 ms, 40 ms * character count). */
        fun minExpectedDurationMs(text: String): Long =
            maxOf(350L, 40L * text.trim().length.toLong())

        /** Deletes every stale cached audio clip in voice_out so no prior clip can leak into a new command. */
        fun purgeStaleAudioFiles(outDir: File): Int {
            if (!outDir.exists()) return 0
            var deleted = 0
            outDir.listFiles()?.forEach { f ->
                if (f.isFile && f.extension.lowercase() in cachedAudioExts) {
                    if (f.delete()) deleted++
                }
            }
            return deleted
        }

        /**
         * Blocks empty strings, leaked TTS/system instructions, and unquoted control phrases
         * (e.g., "try again", "retry", "yes", "ok", "cancel") from becoming outgoing voice notes.
         */
        fun validateOutgoingTranscript(text: String, allowLiteralControl: Boolean = false): String? {
            val clean = text.trim()
            if (clean.isEmpty()) return "Missing message text for voice note."
            if (SpeechCoordinator.containsLeakedPrompt(clean)) {
                return "Blocked leaked TTS/system prompt string from outgoing voice message."
            }
            if (!allowLiteralControl && isControlPhrase(clean)) {
                return "Send the words '$clean' literally?"
            }
            return null
        }

        fun computeTextPayloadHash(commandId: String, text: String): String =
            sha256Hex("${commandId.trim()}|${text.trim()}")

        fun computeFileSha256(file: File): String =
            if (file.exists() && file.isFile) sha256Hex(file.readBytes()) else ""

        fun buildPayloadReceipt(
            commandId: String,
            text: String,
            outFile: File,
            durationMs: Long,
            engine: String,
            formatLabel: String = outFile.extension.ifBlank { "wav" },
            sampleStats: SampleStats = if (outFile.exists() && outFile.extension.equals("wav", ignoreCase = true)) {
                AudioTranscoder.analyzeWavSamples(outFile)
            } else {
                SampleStats(0, 0.0, 0)
            }
        ): VoicePayloadReceipt {
            val textHash = computeTextPayloadHash(commandId, text)
            val fileHash = computeFileSha256(outFile)
            return VoicePayloadReceipt(
                commandId = commandId,
                textSha256 = textHash,
                fileSha256 = fileHash,
                filePath = outFile.absolutePath,
                sourceId = "$commandId:$textHash",
                durationMs = durationMs,
                byteCount = if (outFile.exists()) outFile.length() else 0L,
                engine = engine,
                formatLabel = formatLabel,
                sampleStats = sampleStats
            )
        }

        /**
         * Pre-send content guard: verifies commandId, exact text hash, file bytes hash,
         * dynamic minimum duration (`max(350ms, 40ms * chars)`), and non-silent samples.
         * Returns null when valid, or an explicit error string.
         */
        fun verifyPayloadBinding(
            receipt: VoicePayloadReceipt?,
            expectedCommandId: String,
            expectedText: String,
            file: File,
            allowLiteralControl: Boolean = false
        ): String? {
            if (receipt == null) return "missing payload receipt"
            val textErr = validateOutgoingTranscript(expectedText, allowLiteralControl)
            if (textErr != null) return textErr
            if (receipt.commandId != expectedCommandId) {
                return "commandId mismatch (got ${receipt.commandId}, expected $expectedCommandId)"
            }
            val expectedTextHash = computeTextPayloadHash(expectedCommandId, expectedText)
            if (receipt.textSha256 != expectedTextHash) {
                return "text hash mismatch"
            }
            val expectedSourceId = "$expectedCommandId:$expectedTextHash"
            if (receipt.sourceId != expectedSourceId) {
                return "audio sourceId mismatch"
            }
            if (!file.exists() || !file.isFile) {
                return "generated audio file missing"
            }
            if (file.absolutePath != receipt.filePath) {
                return "audio file path mismatch"
            }
            val minDurationMs = minExpectedDurationMs(expectedText)
            if (receipt.durationMs < minDurationMs) {
                return "synthesized audio too short (${receipt.durationMs}ms < ${minDurationMs}ms for ${expectedText.trim().length} chars)"
            }
            if (receipt.sampleStats.sampleCount > 0 && receipt.sampleStats.isNearSilent()) {
                return "synthesized audio is near-silent (rms=${"%.1f".format(Locale.US, receipt.sampleStats.rms)}, peak=${receipt.sampleStats.peak})"
            }
            if (file.length() != receipt.byteCount || computeFileSha256(file) != receipt.fileSha256) {
                return "audio file integrity hash mismatch"
            }
            return null
        }

        private fun sha256Hex(input: String): String = sha256Hex(input.toByteArray(Charsets.UTF_8))

        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }

        /**
         * Parses a RIFF/WAVE header (scanning chunks for `fmt ` and `data`) to compute duration in ms.
         * Returns 0L if the file is missing, truncated, or not a valid PCM WAV.
         */
        fun measureWavDurationMs(file: File): Long =
            AudioTranscoder.parseWavPcm(file)?.durationMs ?: 0L
    }
}
