package com.kairos.agent.device

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.CallSpeakMode
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume

enum class CallType(val wire: String) {
    VOICE("voice"),
    VIDEO("video")
}

enum class CallProviderKind {
    SIM,
    VOIP,
    GENERIC
}

data class SimAccountInfo(
    val slotIndex: Int,
    val label: String,
    val handle: PhoneAccountHandle? = null
)

data class VoipContactRow(
    val contactName: String,
    val phoneNumber: String,
    val dataId: Long,
    val mimeType: String,
    val packageName: String,
    val appLabel: String,
    val callType: CallType
)

data class CallProviderOption(
    val id: String,
    val label: String,
    val packageName: String,
    val kind: CallProviderKind,
    val callType: CallType,
    val phoneNumber: String = "",
    val dataId: Long? = null,
    val mimeType: String? = null,
    val simAccount: SimAccountInfo? = null
)

/** Abstracts speakerphone routing, volume restoration, and optional call hang-up for testability. */
interface SpeakerAudioController {
    fun setSpeakerphone(enabled: Boolean)
    fun saveAndSetCallVolume(percent: Int)
    fun restoreCallVolume()
    fun clearCommunicationDevice()
    fun endCallIfPermitted(): Boolean
}

class AndroidSpeakerAudioController(
    private val context: Context,
    private val hasAnswerPhoneCalls: () -> Boolean
) : SpeakerAudioController {
    private val audioManager: AudioManager?
        get() = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var previousVolume: Int? = null

    @Suppress("DEPRECATION")
    override fun setSpeakerphone(enabled: Boolean) {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (enabled) {
                    val speaker = am.availableCommunicationDevices
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    if (speaker != null) {
                        am.setCommunicationDevice(speaker)
                    } else {
                        am.isSpeakerphoneOn = true
                    }
                } else {
                    am.clearCommunicationDevice()
                }
            } else {
                am.isSpeakerphoneOn = enabled
            }
        }
    }

    override fun saveAndSetCallVolume(percent: Int) {
        val am = audioManager ?: return
        runCatching {
            val stream = AudioManager.STREAM_VOICE_CALL
            if (previousVolume == null) {
                previousVolume = am.getStreamVolume(stream)
            }
            val maxVol = am.getStreamMaxVolume(stream).coerceAtLeast(1)
            val targetVol = ((maxVol * percent.coerceIn(20, 100)) / 100f).toInt().coerceIn(1, maxVol)
            val cur = previousVolume ?: 0
            if (cur < targetVol) {
                am.setStreamVolume(stream, targetVol, 0)
            }
        }
    }

    override fun restoreCallVolume() {
        val am = audioManager ?: return
        val saved = previousVolume ?: return
        previousVolume = null
        runCatching {
            am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, saved, 0)
        }
    }

    @Suppress("DEPRECATION")
    override fun clearCommunicationDevice() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                am.isSpeakerphoneOn = false
            }
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    override fun endCallIfPermitted(): Boolean {
        if (!hasAnswerPhoneCalls()) return false
        val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) tm.endCall() else false
        }.getOrDefault(false)
    }
}

data class CallRequest(
    val target: String,
    val callType: CallType = CallType.VOICE,
    val appHint: String? = null,
    val simSlotHint: Int? = null,
    val preferredOptionId: String? = null,
    val message: String? = null,
    val speakModeOverride: CallSpeakMode? = null,
    val needsMessagePrompt: Boolean = false
)

data class CallDispatchResult(
    val ok: Boolean,
    val status: String,
    val method: String,
    val target: String,
    val appLabel: String,
    val spokenMessage: String,
    val ambiguousOptions: List<CallProviderOption> = emptyList(),
    val fallbackChoices: List<String> = emptyList(),
    val needsMicListen: Boolean = false,
    val resolvedNumber: String = "",
    val resolvedName: String = "",
    val dispatchedIntent: Intent? = null,
    val speakModeUsed: CallSpeakMode = CallSpeakMode.CALL_ONLY
)

/**
 * Universal outgoing call dispatcher supporting:
 * - Direct SIM calls via `Intent.ACTION_CALL` with dual-SIM `PhoneAccountHandle` support
 *   (NEVER falls back to `ACTION_DIAL` when `CALL_PHONE` is granted).
 * - Direct VoIP voice/video calls via `ContactsContract.Data` MIME-type resolution
 *   (WhatsApp, WhatsApp Business, Telegram, Signal, Google Meet, Truecaller, plus dynamic discovery).
 * - `PackageManager.queryIntentActivities` discovery for `tel:` / `sip:` calling apps.
 * - Single-question disambiguation with automatic follow-up mic listen when ambiguous.
 * - Optional Shizuku/ADB telecom fallback and Accessibility single-tap call fallback when enabled.
 */
class CallActionExecutor(
    private val context: Context,
    private val permissionChecker: (String) -> Boolean = { perm ->
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    },
    private val phoneLookup: (String) -> Pair<String, String>? = { query -> defaultLookupPhone(context, query) },
    private val phoneAccountsProvider: () -> List<SimAccountInfo> = { defaultDiscoverSimAccounts(context) },
    private val voipRowsProvider: (String, CallType) -> List<VoipContactRow> = { target, type ->
        defaultDiscoverVoipRows(context, target, type)
    },
    private val callingAppsDiscoverer: () -> List<Pair<String, String>> = { defaultDiscoverCallingApps(context) },
    private val intentLauncher: (Intent) -> Result<Unit> = { intent ->
        runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    },
    private val shizukuRunner: (suspend (String) -> Boolean)? = null,
    private val a11yCallTapper: (suspend (String, CallType) -> Boolean)? = null,
    private val callStateReader: () -> Int = { defaultReadCallState(context) },
    private val cloudTtsClient: CloudTtsCallClient = CloudTtsCallClient(),
    private val cloudAuthTokenProvider: () -> String = { "" },
    private val speakerTtsPlayer: (suspend (String) -> Boolean)? = null,
    private val micListenerPauser: ((Boolean) -> Unit)? = null,
    private val userName: String = AgentConfig.USER_NAME,
    private val speakerAudioController: SpeakerAudioController? = null,
    private val offhookWaiter: (suspend (Long) -> Boolean)? = null
) {
    private val audioManager by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    private val effectiveSpeakerController: SpeakerAudioController by lazy {
        speakerAudioController ?: AndroidSpeakerAudioController(
            context = context,
            hasAnswerPhoneCalls = { permissionChecker(Manifest.permission.ANSWER_PHONE_CALLS) }
        )
    }
    private var activeFocusRequest: AudioFocusRequest? = null

    /** Discovers all available SIM + VoIP + generic calling options for a target contact/number. */
    fun discoverOptions(
        target: String,
        callType: CallType = CallType.VOICE
    ): Pair<String, List<CallProviderOption>> {
        val raw = target.trim()
        val digitsOnly = raw.filter { it.isDigit() || it == '+' }
        val isPhoneLiteral = digitsOnly.length >= 3 && raw.all { it.isDigit() || it in "+- ()" }

        val phonePair = if (isPhoneLiteral) {
            raw to digitsOnly
        } else {
            phoneLookup(raw)
        }
        val resolvedName = phonePair?.first ?: raw
        val resolvedPhone = phonePair?.second.orEmpty()

        val options = mutableListOf<CallProviderOption>()

        // 1. SIM / TelecomManager accounts (voice only, or fallback if video requested and no VoIP found)
        val simAccounts = phoneAccountsProvider()
        if (callType == CallType.VOICE && resolvedPhone.isNotBlank()) {
            if (simAccounts.isEmpty()) {
                options.add(
                    CallProviderOption(
                        id = "sim_default",
                        label = "SIM",
                        packageName = "telecom",
                        kind = CallProviderKind.SIM,
                        callType = CallType.VOICE,
                        phoneNumber = resolvedPhone,
                        simAccount = null
                    )
                )
            } else {
                simAccounts.forEach { sim ->
                    options.add(
                        CallProviderOption(
                            id = "sim_${sim.slotIndex}",
                            label = sim.label.ifBlank { "SIM ${sim.slotIndex + 1}" },
                            packageName = "telecom",
                            kind = CallProviderKind.SIM,
                            callType = CallType.VOICE,
                            phoneNumber = resolvedPhone,
                            simAccount = sim
                        )
                    )
                }
            }
        }

        // 2. ContactsContract.Data VoIP MIME rows for this contact (WhatsApp, Telegram, Signal, Meet, etc.)
        val voipRows = voipRowsProvider(resolvedName, callType)
            .ifEmpty { if (resolvedPhone.isNotBlank()) voipRowsProvider(resolvedPhone, callType) else emptyList() }
        val seenVoip = mutableSetOf<String>()
        for (row in voipRows) {
            val key = "${row.packageName}|${row.callType.wire}"
            if (!seenVoip.add(key)) continue
            options.add(
                CallProviderOption(
                    id = "voip_${row.packageName}_${row.callType.wire}",
                    label = row.appLabel,
                    packageName = row.packageName,
                    kind = CallProviderKind.VOIP,
                    callType = row.callType,
                    phoneNumber = row.phoneNumber.ifBlank { resolvedPhone },
                    dataId = row.dataId,
                    mimeType = row.mimeType
                )
            )
        }

        // 3. Auto-discovered generic tel:/sip: handlers only if no SIM or VoIP option was matched
        if (options.isEmpty() && resolvedPhone.isNotBlank()) {
            callingAppsDiscoverer().forEach { (pkg, appLabel) ->
                options.add(
                    CallProviderOption(
                        id = "gen_$pkg",
                        label = appLabel,
                        packageName = pkg,
                        kind = CallProviderKind.GENERIC,
                        callType = callType,
                        phoneNumber = resolvedPhone
                    )
                )
            }
        }

        return resolvedName to options
    }

    suspend fun placeCall(
        request: CallRequest,
        settings: KairosSettings = KairosSettings(),
        language: String = "en"
    ): CallDispatchResult {
        val isMl = language == "ml"
        val cleanTarget = request.target.trim()
        if (cleanTarget.isEmpty()) {
            return CallDispatchResult(
                ok = false,
                status = "missing_target",
                method = "none",
                target = "",
                appLabel = "none",
                spokenMessage = if (isMl) "ആരെയാണ് വിളിക്കേണ്ടത്?" else "Who should I call?",
                needsMicListen = true
            )
        }

        val (resolvedName, allOptions) = discoverOptions(cleanTarget, request.callType)
        val resolvedPhone = allOptions.firstOrNull { it.phoneNumber.isNotBlank() }?.phoneNumber.orEmpty()

        val message = request.message?.trim().orEmpty()
        val speakMode = resolveEffectiveSpeakMode(request, settings)

        // Mode B: CLOUD_TTS — silent server-side relay call (never dials locally or routes speakerphone)
        if (speakMode == CallSpeakMode.CLOUD_TTS && message.isNotBlank()) {
            val number = resolvedPhone.ifBlank {
                cleanTarget.filter { it.isDigit() || it == '+' }.takeIf { it.length >= 6 }.orEmpty()
            }
            return dispatchCloudTtsCall(
                targetName = resolvedName,
                number = number,
                message = message,
                settings = settings,
                isMl = isMl
            )
        }

        // If the user asked for a specific app (e.g. "call Amma on WhatsApp") route straight there
        val chosenOption = selectOption(
            options = allOptions,
            request = request,
            settings = settings
        )

        if (chosenOption == null) {
            if (allOptions.size > 1) {
                val labels = allOptions.map { it.label }.distinct().take(4)
                val joined = when (labels.size) {
                    2 -> "${labels[0]} or ${labels[1]}"
                    else -> labels.dropLast(1).joinToString(", ") + ", or ${labels.last()}"
                }
                val prompt = if (isMl) {
                    "$resolvedName-നെ ഏതിലാണ് വിളിക്കേണ്ടത്? $joined?"
                } else {
                    "Call $resolvedName on $joined?"
                }
                DebugLog.logCallDispatch(
                    target = resolvedName,
                    app = "ambiguous(${labels.joinToString("/")})",
                    type = request.callType.wire,
                    method = "disambiguate",
                    status = "awaiting_user_choice"
                )
                return CallDispatchResult(
                    ok = false,
                    status = "ambiguous",
                    method = "disambiguate",
                    target = resolvedName,
                    appLabel = "multiple",
                    spokenMessage = prompt,
                    ambiguousOptions = allOptions,
                    needsMicListen = true,
                    resolvedNumber = resolvedPhone,
                    resolvedName = resolvedName,
                    speakModeUsed = speakMode
                )
            }
            // No matching provider discovered — report clearly (if user named a VoIP app, mention missing row)
            val reason = if (!request.appHint.isNullOrBlank()) {
                "No ${request.appHint} ${request.callType.wire} call entry found for $resolvedName"
            } else {
                "No phone number or calling app entry found for $resolvedName"
            }
            DebugLog.logCallDispatch(
                target = resolvedName,
                app = request.appHint.orEmpty().ifBlank { "none" },
                type = request.callType.wire,
                method = "none",
                status = "failed:$reason"
            )
            if (speakMode != CallSpeakMode.CALL_ONLY) {
                DebugLog.logCallSpeak(speakMode.wire, request.appHint.orEmpty().ifBlank { "none" }, resolvedName, message.length, "failed")
            }
            return CallDispatchResult(
                ok = false,
                status = "not_found",
                method = "none",
                target = resolvedName,
                appLabel = request.appHint.orEmpty().ifBlank { "none" },
                spokenMessage = if (isMl) "$resolvedName-നെ വിളിക്കാൻ നമ്പർ കണ്ടെത്താനായില്ല." else "Call failed: $reason.",
                resolvedName = resolvedName,
                speakModeUsed = speakMode
            )
        }

        // Dispatch selected option
        val res = when (chosenOption.kind) {
            CallProviderKind.SIM -> dispatchSimCall(resolvedName, chosenOption, settings, isMl)
            CallProviderKind.VOIP -> dispatchVoipCall(resolvedName, chosenOption, settings, isMl)
            CallProviderKind.GENERIC -> dispatchSimCall(resolvedName, chosenOption, settings, isMl)
        }

        // Plain CALL_ONLY stays silent and skips speakerphone/HTTP entirely.
        if (speakMode == CallSpeakMode.CALL_ONLY || message.isBlank()) {
            DebugLog.logCallSpeak(
                mode = CallSpeakMode.CALL_ONLY.wire,
                provider = chosenOption.label,
                target = resolvedName,
                messageLen = 0,
                status = if (res.ok) "queued" else "failed"
            )
            return res.copy(resolvedName = resolvedName, resolvedNumber = chosenOption.phoneNumber, speakModeUsed = CallSpeakMode.CALL_ONLY)
        }

        // Mode A: ON_DEVICE_SPEAKERPHONE — wait for OFFHOOK + settle, pause mic, speak over speakerphone, always clean up.
        if (!res.ok) {
            DebugLog.logCallSpeak(CallSpeakMode.ON_DEVICE_SPEAKERPHONE.wire, chosenOption.label, resolvedName, message.length, "failed")
            return res.copy(resolvedName = resolvedName, resolvedNumber = chosenOption.phoneNumber, speakModeUsed = CallSpeakMode.ON_DEVICE_SPEAKERPHONE)
        }

        val spokeOk = speakOverSpeakerphoneAfterOffhook(
            targetName = resolvedName,
            providerLabel = chosenOption.label,
            message = message,
            settings = settings
        )
        return res.copy(
            resolvedName = resolvedName,
            resolvedNumber = chosenOption.phoneNumber,
            speakModeUsed = CallSpeakMode.ON_DEVICE_SPEAKERPHONE,
            spokenMessage = if (spokeOk) {
                "Called $resolvedName on speakerphone and delivered your message."
            } else {
                "Called $resolvedName via ${chosenOption.label}, but could not confirm speakerphone message playback."
            }
        )
    }

    private suspend fun dispatchCloudTtsCall(
        targetName: String,
        number: String,
        message: String,
        settings: KairosSettings,
        isMl: Boolean
    ): CallDispatchResult {
        val providerWire = settings.cloudCallProvider.wire
        if (number.isBlank()) {
            DebugLog.logCallSpeak("cloud", providerWire, targetName, message.length, "failed")
            return CallDispatchResult(
                ok = false,
                status = "empty_number",
                method = "cloud_tts",
                target = targetName,
                appLabel = settings.cloudCallProvider.label,
                spokenMessage = if (isMl) {
                    "ക്ലൗഡ് കോളിന് ഫോൺ നമ്പർ ലഭ്യമല്ല."
                } else {
                    "Cloud call failed: no phone number found for $targetName."
                },
                fallbackChoices = listOf("Use speakerphone", "Send WhatsApp message"),
                needsMicListen = true,
                resolvedName = targetName,
                speakModeUsed = CallSpeakMode.CLOUD_TTS
            )
        }

        val token = runCatching { cloudAuthTokenProvider() }.getOrDefault("")
        val res = cloudTtsClient.placeSpeakCall(
            baseUrl = settings.cloudCallBaseUrl,
            authToken = token,
            payload = CloudSpeakRequest(
                to = number,
                targetName = targetName,
                message = message,
                provider = providerWire,
                from = settings.cloudCallFromNumber
            )
        )
        DebugLog.logCallSpeak(
            mode = "cloud",
            provider = providerWire,
            target = targetName,
            messageLen = message.length,
            status = if (res.ok) "queued" else "failed"
        )
        return if (res.ok) {
            CallDispatchResult(
                ok = true,
                status = res.status.ifBlank { "queued" },
                method = "cloud_tts",
                target = targetName,
                appLabel = settings.cloudCallProvider.label,
                spokenMessage = if (isMl) {
                    "$targetName-ന് സന്ദേശവുമായി സൈലന്റ് കോൾ വിളിക്കുന്നു."
                } else {
                    "Placing silent call to $targetName with your message"
                },
                resolvedNumber = number,
                resolvedName = targetName,
                speakModeUsed = CallSpeakMode.CLOUD_TTS
            )
        } else {
            val errReason = res.error.ifBlank { "Relay unavailable" }
            CallDispatchResult(
                ok = false,
                status = "failed",
                method = "cloud_tts",
                target = targetName,
                appLabel = settings.cloudCallProvider.label,
                spokenMessage = "Cloud call failed: $errReason. Would you like to use speakerphone or send a WhatsApp message?",
                fallbackChoices = listOf("Use speakerphone", "Send WhatsApp message"),
                needsMicListen = true,
                resolvedNumber = number,
                resolvedName = targetName,
                speakModeUsed = CallSpeakMode.CLOUD_TTS
            )
        }
    }

    internal suspend fun speakOverSpeakerphoneAfterOffhook(
        targetName: String,
        providerLabel: String,
        message: String,
        settings: KairosSettings
    ): Boolean {
        val controller = effectiveSpeakerController
        val offhook = if (offhookWaiter != null) {
            offhookWaiter.invoke(12_000L)
        } else {
            waitForOffhookDefault(timeoutMs = 12_000L)
        }
        val settleMs = settings.speakerSettleDelayMs.toLong().coerceIn(0L, 10_000L)
        if (settleMs > 0L) {
            delay(settleMs)
        }

        val spokenText = "Hi, this is Kairos calling for $userName. $message"
        var spokeOk = false
        try {
            controller.saveAndSetCallVolume(settings.speakerVolumePercent)
            controller.setSpeakerphone(true)
            micListenerPauser?.invoke(true)
            val player = speakerTtsPlayer
            spokeOk = if (player != null) {
                runCatching { player.invoke(spokenText) }.getOrDefault(false)
            } else {
                false
            }
            if (settings.autoEndOneWayCall && spokeOk && permissionChecker(Manifest.permission.ANSWER_PHONE_CALLS)) {
                controller.endCallIfPermitted()
            }
        } finally {
            micListenerPauser?.invoke(false)
            controller.restoreCallVolume()
            controller.clearCommunicationDevice()
        }
        val status = when {
            spokeOk -> "spoken"
            !offhook -> "failed"
            else -> "failed"
        }
        DebugLog.logCallSpeak("speaker", providerLabel, targetName, message.length, status)
        return spokeOk
    }

    private suspend fun waitForOffhookDefault(timeoutMs: Long): Boolean {
        if (!permissionChecker(Manifest.permission.READ_PHONE_STATE)) {
            return true
        }
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return true
        val initial = runCatching { callStateReader() }.getOrDefault(TelephonyManager.CALL_STATE_IDLE)
        if (initial == TelephonyManager.CALL_STATE_OFFHOOK) return true

        val gotOffhook = withTimeoutOrNull(timeoutMs) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                waitForOffhookApi31(tm)
            } else {
                waitForOffhookLegacy(tm)
            }
        }
        return gotOffhook == true
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private suspend fun waitForOffhookApi31(tm: TelephonyManager): Boolean =
        suspendCancellableCoroutine { cont ->
            val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    if (state == TelephonyManager.CALL_STATE_OFFHOOK && cont.isActive) {
                        runCatching { tm.unregisterTelephonyCallback(this) }
                        cont.resume(true)
                    }
                }
            }
            val registered = runCatching {
                tm.registerTelephonyCallback(context.mainExecutor, callback)
                true
            }.getOrDefault(false)
            if (!registered && cont.isActive) {
                cont.resume(false)
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation {
                runCatching { tm.unregisterTelephonyCallback(callback) }
            }
        }

    @Suppress("DEPRECATION")
    private suspend fun waitForOffhookLegacy(tm: TelephonyManager): Boolean =
        suspendCancellableCoroutine { cont ->
            val mainHandler = Handler(Looper.getMainLooper())
            mainHandler.post {
                val listener = object : PhoneStateListener() {
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        if (state == TelephonyManager.CALL_STATE_OFFHOOK && cont.isActive) {
                            runCatching { tm.listen(this, PhoneStateListener.LISTEN_NONE) }
                            cont.resume(true)
                        }
                    }
                }
                val registered = runCatching {
                    tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                    true
                }.getOrDefault(false)
                if (!registered && cont.isActive) {
                    cont.resume(false)
                    return@post
                }
                cont.invokeOnCancellation {
                    mainHandler.post {
                        runCatching { tm.listen(listener, PhoneStateListener.LISTEN_NONE) }
                    }
                }
            }
        }

    /** Executes an option directly after the user answers a disambiguation prompt. */
    suspend fun placeCallWithOption(
        targetName: String,
        option: CallProviderOption,
        settings: KairosSettings = KairosSettings(),
        language: String = "en"
    ): CallDispatchResult {
        val isMl = language == "ml"
        return when (option.kind) {
            CallProviderKind.SIM, CallProviderKind.GENERIC -> dispatchSimCall(targetName, option, settings, isMl)
            CallProviderKind.VOIP -> dispatchVoipCall(targetName, option, settings, isMl)
        }.copy(resolvedName = targetName, resolvedNumber = option.phoneNumber)
    }

    private suspend fun dispatchSimCall(
        targetName: String,
        option: CallProviderOption,
        settings: KairosSettings,
        isMl: Boolean
    ): CallDispatchResult {
        val number = option.phoneNumber.trim()
        if (number.isBlank()) {
            DebugLog.logCallDispatch(targetName, option.label, option.callType.wire, "action_call", "failed:empty_number")
            return CallDispatchResult(
                ok = false,
                status = "empty_number",
                method = "action_call",
                target = targetName,
                appLabel = option.label,
                spokenMessage = if (isMl) "ഫോൺ നമ്പർ ലഭ്യമല്ല." else "Call failed: missing phone number."
            )
        }

        val hasCallPhone = permissionChecker(Manifest.permission.CALL_PHONE)
        if (!hasCallPhone) {
            // Optional Shizuku telecom dispatch if user enabled fallback in Settings
            val runner = shizukuRunner
            if (settings.callShizukuFallback && runner != null) {
                val escaped = number.filter { it.isDigit() || it == '+' }
                val shizukuOk = runCatching {
                    runner.invoke("am start -a android.intent.action.CALL -d tel:$escaped")
                }.getOrDefault(false)
                if (shizukuOk) {
                    DebugLog.logCallDispatch(targetName, option.label, option.callType.wire, "shizuku", "started")
                    return CallDispatchResult(
                        ok = true,
                        status = "started",
                        method = "shizuku",
                        target = targetName,
                        appLabel = option.label,
                        spokenMessage = if (isMl) "${option.label} വഴി $targetName-നെ വിളിക്കുന്നു." else "Calling $targetName via ${option.label}. Call started."
                    )
                }
            }
            DebugLog.logCallDispatch(targetName, option.label, option.callType.wire, "action_call", "failed:permission_call_phone_missing")
            return CallDispatchResult(
                ok = false,
                status = "permission_missing",
                method = "action_call",
                target = targetName,
                appLabel = option.label,
                spokenMessage = if (isMl) {
                    "നേരിട്ട് വിളിക്കാൻ CALL_PHONE അനുമതി ആവശ്യമാണ്. Readiness സ്ക്രീനിൽ അനുവദിക്കുക."
                } else {
                    "Permission CALL_PHONE missing. Grant Phone permission in Readiness to place direct calls."
                }
            )
        }

        // Direct ACTION_CALL — NEVER falls back to ACTION_DIAL when CALL_PHONE is granted!
        val callIntent = Intent(Intent.ACTION_CALL).apply {
            data = Uri.parse("tel:$number")
            option.simAccount?.handle?.let { handle ->
                putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
            }
            if (option.kind == CallProviderKind.GENERIC && option.packageName.isNotBlank()) {
                setPackage(option.packageName)
            }
        }

        acquireCallAudioFocus()
        val launchRes = intentLauncher(callIntent)
        if (launchRes.isSuccess) {
            val started = verifyCallInitiated()
            DebugLog.logCallDispatch(
                target = targetName,
                app = option.label,
                type = option.callType.wire,
                method = "action_call",
                status = if (started) "started" else "dispatched"
            )
            releaseCallAudioFocusSoon()
            return CallDispatchResult(
                ok = true,
                status = if (started) "started" else "dispatched",
                method = "action_call",
                target = targetName,
                appLabel = option.label,
                spokenMessage = if (isMl) "${option.label} വഴി $targetName-നെ വിളിക്കുന്നു." else "Calling $targetName via ${option.label}.",
                dispatchedIntent = callIntent
            )
        }

        val err = launchRes.exceptionOrNull()?.message ?: "launch blocked"
        val fallbackRunner = shizukuRunner
        if (settings.callShizukuFallback && fallbackRunner != null) {
            val escaped = number.filter { it.isDigit() || it == '+' }
            val shizukuOk = runCatching {
                fallbackRunner.invoke("am start -a android.intent.action.CALL -d tel:$escaped")
            }.getOrDefault(false)
            if (shizukuOk) {
                DebugLog.logCallDispatch(targetName, option.label, option.callType.wire, "shizuku", "started")
                releaseCallAudioFocusSoon()
                return CallDispatchResult(
                    ok = true,
                    status = "started",
                    method = "shizuku",
                    target = targetName,
                    appLabel = option.label,
                    spokenMessage = if (isMl) "${option.label} വഴി $targetName-നെ വിളിക്കുന്നു." else "Calling $targetName via ${option.label}."
                )
            }
        }

        releaseCallAudioFocus()
        DebugLog.logCallDispatch(targetName, option.label, option.callType.wire, "action_call", "failed:$err")
        return CallDispatchResult(
            ok = false,
            status = "failed",
            method = "action_call",
            target = targetName,
            appLabel = option.label,
            spokenMessage = if (isMl) "കോൾ ആരംഭിക്കാൻ കഴിഞ്ഞില്ല: $err" else "Call failed: $err"
        )
    }

    private suspend fun dispatchVoipCall(
        targetName: String,
        option: CallProviderOption,
        settings: KairosSettings,
        isMl: Boolean
    ): CallDispatchResult {
        val dataId = option.dataId
        val mime = option.mimeType
        if (dataId != null && !mime.isNullOrBlank()) {
            val voipIntent = Intent(Intent.ACTION_VIEW).apply {
                val uri = ContentUris.withAppendedId(ContactsContract.Data.CONTENT_URI, dataId)
                setDataAndType(uri, mime)
                setPackage(option.packageName)
            }
            acquireCallAudioFocus()
            val launchRes = intentLauncher(voipIntent)
            if (launchRes.isSuccess) {
                DebugLog.logCallDispatch(
                    target = targetName,
                    app = option.label,
                    type = option.callType.wire,
                    method = "voip_mime",
                    status = "started"
                )
                releaseCallAudioFocusSoon()
                return CallDispatchResult(
                    ok = true,
                    status = "started",
                    method = "voip_mime",
                    target = targetName,
                    appLabel = option.label,
                    spokenMessage = if (isMl) {
                        "${option.label} വഴി $targetName-നെ ${if (option.callType == CallType.VIDEO) "വീഡിയോ " else ""}വിളിക്കുന്നു."
                    } else {
                        "${if (option.callType == CallType.VIDEO) "Video calling" else "Calling"} $targetName via ${option.label}."
                    },
                    dispatchedIntent = voipIntent
                )
            }
            val err = launchRes.exceptionOrNull()?.message ?: "voip intent blocked"
            DebugLog.logCallDispatch(targetName, option.label, option.callType.wire, "voip_mime", "blocked:$err")
        }

        // Optional Accessibility single-tap fallback (only if Shizuku/fallback enabled in settings)
        val tapper = a11yCallTapper
        if (settings.callShizukuFallback && tapper != null) {
            val tapped = runCatching { tapper.invoke(option.packageName, option.callType) }.getOrDefault(false)
            if (tapped) {
                DebugLog.logCallDispatch(targetName, option.label, option.callType.wire, "a11y_tap", "started")
                releaseCallAudioFocusSoon()
                return CallDispatchResult(
                    ok = true,
                    status = "started",
                    method = "a11y_tap",
                    target = targetName,
                    appLabel = option.label,
                    spokenMessage = if (isMl) "${option.label} വഴി $targetName-നെ വിളിക്കുന്നു." else "Calling $targetName via ${option.label}."
                )
            }
        }

        releaseCallAudioFocus()
        DebugLog.logCallDispatch(targetName, option.label, option.callType.wire, "voip_mime", "failed:unavailable")
        return CallDispatchResult(
            ok = false,
            status = "failed",
            method = "voip_mime",
            target = targetName,
            appLabel = option.label,
            spokenMessage = if (isMl) "${option.label} വഴി വിളിക്കാൻ കഴിഞ്ഞില്ല." else "Call failed: could not start ${option.label} call."
        )
    }

    private fun selectOption(
        options: List<CallProviderOption>,
        request: CallRequest,
        settings: KairosSettings
    ): CallProviderOption? {
        if (options.isEmpty()) return null
        if (options.size == 1 && request.appHint.isNullOrBlank() && request.simSlotHint == null) {
            return options.first()
        }

        // 1. Explicit preferred option ID (after disambiguation)
        if (!request.preferredOptionId.isNullOrBlank()) {
            options.firstOrNull { it.id == request.preferredOptionId }?.let { return it }
        }

        // 2. Explicit SIM slot hint ("SIM 1" / "SIM 2")
        if (request.simSlotHint != null) {
            val bySim = options.firstOrNull {
                it.kind == CallProviderKind.SIM && it.simAccount?.slotIndex == request.simSlotHint
            } ?: options.firstOrNull { it.kind == CallProviderKind.SIM }
            if (bySim != null) return bySim
        }

        // 3. Explicit app hint ("call Amma on WhatsApp", "on Telegram", "on SIM")
        val hint = request.appHint?.trim()?.lowercase(Locale.US).orEmpty()
        if (hint.isNotEmpty()) {
            val matched = options.firstOrNull { opt ->
                matchesAppHint(opt, hint)
            }
            if (matched != null) return matched
            // If user explicitly named an app that isn't present for this contact, do NOT silently dial SIM!
            return null
        }

        // 4. Configured default calling app / SIM from Settings
        val defaultApp = settings.defaultCallApp.trim().lowercase(Locale.US)
        if (defaultApp.isNotEmpty()) {
            options.firstOrNull { matchesAppHint(it, defaultApp) }?.let { return it }
        }
        val defaultSim = settings.defaultSimSlot.trim().toIntOrNull()
        if (defaultSim != null) {
            options.firstOrNull {
                it.kind == CallProviderKind.SIM && it.simAccount?.slotIndex == defaultSim
            }?.let { return it }
        }

        // 5. Multiple options remain and no default configured -> ask ONCE
        return if (options.size == 1) options.first() else null
    }

    private fun matchesAppHint(option: CallProviderOption, rawHint: String): Boolean {
        val h = rawHint.trim().lowercase(Locale.US)
        val lbl = option.label.lowercase(Locale.US)
        val pkg = option.packageName.lowercase(Locale.US)
        return when {
            h in setOf("sim", "phone", "mobile", "dialer", "cellular") -> option.kind == CallProviderKind.SIM
            h == "sim 1" || h == "sim1" -> option.kind == CallProviderKind.SIM && (option.simAccount?.slotIndex ?: 0) == 0
            h == "sim 2" || h == "sim2" -> option.kind == CallProviderKind.SIM && option.simAccount?.slotIndex == 1
            h in setOf("wa", "watsap", "whastapp", "whatsapp") -> pkg == "com.whatsapp" || lbl == "whatsapp"
            h in setOf("whatsapp business", "wa business", "wab") -> pkg == "com.whatsapp.w4b"
            h in setOf("tg", "telgram", "telegram") -> pkg.contains("telegram")
            h == "signal" -> pkg.contains("securesms") || lbl.contains("signal")
            h in setOf("meet", "google meet", "duo") -> pkg.contains("tachyon") || lbl.contains("meet")
            h == "truecaller" -> pkg.contains("truecaller")
            else -> lbl.contains(h) || pkg.contains(h)
        }
    }

    private suspend fun verifyCallInitiated(): Boolean {
        if (!permissionChecker(Manifest.permission.READ_PHONE_STATE)) return true
        repeat(4) {
            val state = runCatching { callStateReader() }.getOrDefault(TelephonyManager.CALL_STATE_IDLE)
            if (state == TelephonyManager.CALL_STATE_OFFHOOK || state == TelephonyManager.CALL_STATE_RINGING) {
                return true
            }
            delay(250L)
        }
        return false
    }

    private fun acquireCallAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(false)
                    .build()
                activeFocusRequest = req
                am.requestAudioFocus(req)
            }
        }
    }

    private fun releaseCallAudioFocusSoon() {
        // Release after brief hand-off so Telecom/VoIP owns the communication audio stream cleanly
        releaseCallAudioFocus()
    }

    fun releaseCallAudioFocus() {
        val am = audioManager ?: return
        val req = activeFocusRequest ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                am.abandonAudioFocusRequest(req)
            }
        }
        activeFocusRequest = null
    }

    /** Matches a spoken disambiguation reply ("SIM 1", "WhatsApp", "Telegram", "cancel") against saved options. */
    fun matchDisambiguationReply(reply: String, options: List<CallProviderOption>): CallProviderOption? {
        val lower = reply.trim().lowercase(Locale.US).trimEnd('.', '!', '?')
        if (lower.isEmpty()) return null
        options.firstOrNull { matchesAppHint(it, lower) }?.let { return it }
        if (lower.contains("first") || lower == "1" || lower == "one") return options.getOrNull(0)
        if (lower.contains("second") || lower == "2" || lower == "two") return options.getOrNull(1)
        if (lower.contains("third") || lower == "3" || lower == "three") return options.getOrNull(2)
        return null
    }

    companion object {
        fun resolveEffectiveSpeakMode(request: CallRequest, settings: KairosSettings): CallSpeakMode {
            if (request.message.isNullOrBlank()) return CallSpeakMode.CALL_ONLY
            request.speakModeOverride?.let { return it }
            return if (settings.callSpeakMode == CallSpeakMode.CALL_ONLY) {
                CallSpeakMode.ON_DEVICE_SPEAKERPHONE
            } else {
                settings.callSpeakMode
            }
        }

        private val knownVoipApps: Map<String, String> = mapOf(
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp Business",
            "org.telegram.messenger" to "Telegram",
            "org.telegram.messenger.web" to "Telegram",
            "org.thoughtcrime.securesms" to "Signal",
            "com.google.android.apps.tachyon" to "Google Meet",
            "com.truecaller" to "Truecaller"
        )

        @SuppressLint("MissingPermission")
        private fun defaultDiscoverSimAccounts(context: Context): List<SimAccountInfo> {
            val hasPhoneState = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_PHONE_STATE
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasPhoneState) return emptyList()
            val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return emptyList()
            return runCatching {
                tm.callCapablePhoneAccounts.mapIndexed { idx, handle ->
                    val acct = runCatching { tm.getPhoneAccount(handle) }.getOrNull()
                    val label = acct?.label?.toString()?.trim().orEmpty().ifBlank { "SIM ${idx + 1}" }
                    SimAccountInfo(slotIndex = idx, label = label, handle = handle)
                }
            }.getOrDefault(emptyList())
        }

        private fun defaultLookupPhone(context: Context, query: String): Pair<String, String>? {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                return null
            }
            val clean = query.trim()
            if (clean.isEmpty()) return null
            return runCatching {
                val projection = arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                )
                context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    projection,
                    "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                    arrayOf("%$clean%"),
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val name = cursor.getString(0).orEmpty().ifBlank { clean }
                        val num = cursor.getString(1).orEmpty().filter { it.isDigit() || it == '+' }
                        if (num.isNotBlank()) name to num else null
                    } else null
                }
            }.getOrNull()
        }

        private fun defaultDiscoverVoipRows(
            context: Context,
            query: String,
            callType: CallType
        ): List<VoipContactRow> {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                return emptyList()
            }
            val clean = query.trim()
            if (clean.isEmpty()) return emptyList()
            val pm = context.packageManager
            return runCatching {
                val projection = arrayOf(
                    ContactsContract.Data._ID,
                    ContactsContract.Data.DISPLAY_NAME,
                    ContactsContract.Data.MIMETYPE,
                    ContactsContract.Data.DATA1,
                    ContactsContract.Data.DATA3
                )
                val selection = "${ContactsContract.Data.DISPLAY_NAME} LIKE ? AND (${ContactsContract.Data.MIMETYPE} LIKE ? OR ${ContactsContract.Data.MIMETYPE} LIKE ?)"
                val args = arrayOf("%$clean%", "%call%", "%voip%")
                val out = mutableListOf<VoipContactRow>()
                context.contentResolver.query(
                    ContactsContract.Data.CONTENT_URI,
                    projection,
                    selection,
                    args,
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val name = c.getString(1).orEmpty()
                        val mime = c.getString(2).orEmpty()
                        val data1 = c.getString(3).orEmpty()
                        val lowerMime = mime.lowercase(Locale.US)
                        val isVideoRow = lowerMime.contains("video")
                        if (callType == CallType.VIDEO && !isVideoRow) continue
                        if (callType == CallType.VOICE && isVideoRow) continue
                        val pkg = resolvePackageFromMime(lowerMime) ?: continue
                        val label = knownVoipApps[pkg] ?: runCatching {
                            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                        }.getOrElse { pkg.substringAfterLast('.') }
                        val num = data1.filter { it.isDigit() || it == '+' }
                        out.add(
                            VoipContactRow(
                                contactName = name,
                                phoneNumber = num,
                                dataId = id,
                                mimeType = mime,
                                packageName = pkg,
                                appLabel = label,
                                callType = if (isVideoRow) CallType.VIDEO else CallType.VOICE
                            )
                        )
                    }
                }
                out
            }.getOrDefault(emptyList())
        }

        internal fun resolvePackageFromMime(lowerMime: String): String? = when {
            "com.whatsapp.w4b" in lowerMime -> "com.whatsapp.w4b"
            "com.whatsapp" in lowerMime -> "com.whatsapp"
            "org.telegram.messenger.web" in lowerMime -> "org.telegram.messenger.web"
            "org.telegram.messenger" in lowerMime -> "org.telegram.messenger"
            "org.thoughtcrime.securesms" in lowerMime -> "org.thoughtcrime.securesms"
            "com.google.android.apps.tachyon" in lowerMime -> "com.google.android.apps.tachyon"
            "com.truecaller" in lowerMime -> "com.truecaller"
            else -> null
        }

        private fun defaultDiscoverCallingApps(context: Context): List<Pair<String, String>> {
            val pm = context.packageManager
            val intents = listOf(
                Intent(Intent.ACTION_CALL, Uri.parse("tel:0000000")),
                Intent(Intent.ACTION_VIEW, Uri.parse("sip:user@example.com"))
            )
            val seen = linkedMapOf<String, String>()
            intents.forEach { intent ->
                runCatching {
                    pm.queryIntentActivities(intent, 0).forEach { ri ->
                        val pkg = ri.activityInfo?.packageName ?: return@forEach
                        if (pkg !in seen) {
                            val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
                            seen[pkg] = label
                        }
                    }
                }
            }
            return seen.entries.map { it.key to it.value }
        }

        @Suppress("DEPRECATION")
        private fun defaultReadCallState(context: Context): Int {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            return tm?.callState ?: TelephonyManager.CALL_STATE_IDLE
        }
    }
}
