package com.kairos.agent.device

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.brain.FastCommandRouter
import com.kairos.agent.brain.ParsedLocalCommand
import com.kairos.agent.core.KairosSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CallActionExecutorTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun simCall_whenCallPhoneGranted_emitsActionCallNeverActionDial() = runBlocking {
        var launched: Intent? = null
        val executor = CallActionExecutor(
            context = context,
            permissionChecker = { it == Manifest.permission.CALL_PHONE || it == Manifest.permission.READ_PHONE_STATE },
            phoneLookup = { "Amma" to "+919876543210" },
            phoneAccountsProvider = { listOf(SimAccountInfo(slotIndex = 0, label = "SIM 1")) },
            voipRowsProvider = { _, _ -> emptyList() },
            intentLauncher = { intent ->
                launched = intent
                Result.success(Unit)
            },
            callStateReader = { TelephonyManager.CALL_STATE_OFFHOOK }
        )

        val res = executor.placeCall(CallRequest(target = "Amma", callType = CallType.VOICE))
        assertTrue(res.ok)
        assertEquals("action_call", res.method)
        val intent = launched
        assertNotNull(intent)
        assertEquals(Intent.ACTION_CALL, intent?.action)
        assertFalse("Must NEVER fall back to ACTION_DIAL when CALL_PHONE is granted", intent?.action == Intent.ACTION_DIAL)
        assertEquals(Uri.parse("tel:+919876543210"), intent?.data)
    }

    @Test
    fun voipMimeLookup_selectsExactDataIdAndPackageForVoiceAndVideo() = runBlocking {
        val launchedIntents = mutableListOf<Intent>()
        val voiceRow = VoipContactRow(
            contactName = "Amma",
            phoneNumber = "+919876543210",
            dataId = 4201L,
            mimeType = "vnd.android.cursor.item/vnd.com.whatsapp.voip.call",
            packageName = "com.whatsapp",
            appLabel = "WhatsApp",
            callType = CallType.VOICE
        )
        val videoRow = VoipContactRow(
            contactName = "Amma",
            phoneNumber = "+919876543210",
            dataId = 4202L,
            mimeType = "vnd.android.cursor.item/vnd.com.whatsapp.video.call",
            packageName = "com.whatsapp",
            appLabel = "WhatsApp",
            callType = CallType.VIDEO
        )
        val executor = CallActionExecutor(
            context = context,
            permissionChecker = { true },
            phoneLookup = { "Amma" to "+919876543210" },
            phoneAccountsProvider = { listOf(SimAccountInfo(0, "SIM 1")) },
            voipRowsProvider = { _, type -> if (type == CallType.VIDEO) listOf(videoRow) else listOf(voiceRow) },
            intentLauncher = {
                launchedIntents.add(it)
                Result.success(Unit)
            }
        )

        val voiceRes = executor.placeCall(CallRequest(target = "Amma", callType = CallType.VOICE, appHint = "whatsapp"))
        assertTrue(voiceRes.ok)
        assertEquals("voip_mime", voiceRes.method)
        assertEquals(Intent.ACTION_VIEW, launchedIntents[0].action)
        assertEquals("com.whatsapp", launchedIntents[0].`package`)
        assertEquals("vnd.android.cursor.item/vnd.com.whatsapp.voip.call", launchedIntents[0].type)
        assertEquals(Uri.withAppendedPath(ContactsContract.Data.CONTENT_URI, "4201"), launchedIntents[0].data)

        val videoRes = executor.placeCall(CallRequest(target = "Amma", callType = CallType.VIDEO, appHint = "whatsapp"))
        assertTrue(videoRes.ok)
        assertEquals("voip_mime", videoRes.method)
        assertEquals("com.whatsapp", launchedIntents[1].`package`)
        assertEquals("vnd.android.cursor.item/vnd.com.whatsapp.video.call", launchedIntents[1].type)
        assertEquals(Uri.withAppendedPath(ContactsContract.Data.CONTENT_URI, "4202"), launchedIntents[1].data)
    }

    @Test
    fun multiAppAndDualSimAmbiguity_promptsOnceAndRequestsMicListen() = runBlocking {
        var launchCount = 0
        val executor = CallActionExecutor(
            context = context,
            permissionChecker = { true },
            phoneLookup = { "Amma" to "+919876543210" },
            phoneAccountsProvider = {
                listOf(
                    SimAccountInfo(slotIndex = 0, label = "SIM 1"),
                    SimAccountInfo(slotIndex = 1, label = "SIM 2")
                )
            },
            voipRowsProvider = { _, _ ->
                listOf(
                    VoipContactRow(
                        contactName = "Amma",
                        phoneNumber = "+919876543210",
                        dataId = 5500L,
                        mimeType = "vnd.android.cursor.item/vnd.com.whatsapp.voip.call",
                        packageName = "com.whatsapp",
                        appLabel = "WhatsApp",
                        callType = CallType.VOICE
                    )
                )
            },
            intentLauncher = {
                launchCount++
                Result.success(Unit)
            }
        )

        val res = executor.placeCall(
            request = CallRequest(target = "Amma", callType = CallType.VOICE),
            settings = KairosSettings(defaultCallApp = "", defaultSimSlot = "")
        )
        assertFalse(res.ok)
        assertEquals("ambiguous", res.status)
        assertTrue("Ambiguity must trigger automatic mic listen", res.needsMicListen)
        assertEquals(0, launchCount)
        assertEquals(3, res.ambiguousOptions.size)
        assertTrue(res.spokenMessage.contains("SIM 1"))
        assertTrue(res.spokenMessage.contains("SIM 2"))
        assertTrue(res.spokenMessage.contains("WhatsApp"))

        // User says "WhatsApp" -> matches cleanly
        val picked = executor.matchDisambiguationReply("WhatsApp", res.ambiguousOptions)
        assertNotNull(picked)
        assertEquals("com.whatsapp", picked!!.packageName)
    }

    @Test
    fun namedAppRouting_skipsDisambiguationAndDispatchesDirectly() = runBlocking {
        val parsed = FastCommandRouter.parse("call Amma on WhatsApp") as ParsedLocalCommand.CallContact
        assertEquals("Amma", parsed.contact)
        assertEquals("whatsapp", parsed.appHint)
        assertFalse(parsed.isVideo)

        val parsedSim2 = FastCommandRouter.parse("call Rahul on SIM 2") as ParsedLocalCommand.CallContact
        assertEquals("Rahul", parsedSim2.contact)
        assertEquals(1, parsedSim2.simSlotHint)

        val parsedVideo = FastCommandRouter.parse("video call Maya on Telegram") as ParsedLocalCommand.CallContact
        assertEquals("Maya", parsedVideo.contact)
        assertEquals("telegram", parsedVideo.appHint)
        assertTrue(parsedVideo.isVideo)

        var dispatched: Intent? = null
        val executor = CallActionExecutor(
            context = context,
            permissionChecker = { true },
            phoneLookup = { "Amma" to "+919876543210" },
            phoneAccountsProvider = {
                listOf(
                    SimAccountInfo(slotIndex = 0, label = "SIM 1"),
                    SimAccountInfo(slotIndex = 1, label = "SIM 2")
                )
            },
            voipRowsProvider = { _, _ ->
                listOf(
                    VoipContactRow(
                        contactName = "Amma",
                        phoneNumber = "+919876543210",
                        dataId = 7777L,
                        mimeType = "vnd.android.cursor.item/vnd.com.whatsapp.voip.call",
                        packageName = "com.whatsapp",
                        appLabel = "WhatsApp",
                        callType = CallType.VOICE
                    )
                )
            },
            intentLauncher = {
                dispatched = it
                Result.success(Unit)
            }
        )

        val res = executor.placeCall(
            CallRequest(target = parsed.contact, callType = CallType.VOICE, appHint = parsed.appHint)
        )
        assertTrue("Named app must skip disambiguation and dispatch directly", res.ok)
        assertFalse(res.needsMicListen)
        assertEquals("com.whatsapp", dispatched?.`package`)
        assertEquals(Intent.ACTION_VIEW, dispatched?.action)
    }

    @Test
    fun callAndSay_extractsTargetAndMessage_andEmptySayPromptsUser() {
        val parsed = FastCommandRouter.parse("call Amma and say I will be late") as ParsedLocalCommand.CallContact
        assertEquals("Amma", parsed.contact)
        assertEquals("I will be late", parsed.message)
        assertFalse(parsed.needsMessagePrompt)

        val emptySay = FastCommandRouter.parse("call Amma and say") as ParsedLocalCommand.CallContact
        assertEquals("Amma", emptySay.contact)
        assertEquals(null, emptySay.message)
        assertTrue(emptySay.needsMessagePrompt)
    }

    @Test
    fun plainCall_staysCallOnly_noSpeakerphoneOrHttp() = runBlocking {
        val parsed = FastCommandRouter.parse("call Amma") as ParsedLocalCommand.CallContact
        assertEquals(null, parsed.message)
        assertEquals(null, parsed.speakModeOverride)

        val calls = mutableListOf<String>()
        val fakeController = object : SpeakerAudioController {
            override fun setSpeakerphone(enabled: Boolean) { calls.add("speaker:$enabled") }
            override fun saveAndSetCallVolume(percent: Int) { calls.add("vol:$percent") }
            override fun restoreCallVolume() { calls.add("restore") }
            override fun clearCommunicationDevice() { calls.add("clear") }
            override fun endCallIfPermitted(): Boolean = false
        }
        val executor = CallActionExecutor(
            context = context,
            permissionChecker = { it == Manifest.permission.CALL_PHONE || it == Manifest.permission.READ_PHONE_STATE },
            phoneLookup = { "Amma" to "+919876543210" },
            phoneAccountsProvider = { listOf(SimAccountInfo(0, "SIM 1")) },
            voipRowsProvider = { _, _ -> emptyList() },
            intentLauncher = { Result.success(Unit) },
            callStateReader = { TelephonyManager.CALL_STATE_OFFHOOK },
            speakerAudioController = fakeController
        )

        val res = executor.placeCall(
            request = CallRequest(target = parsed.contact, message = parsed.message),
            settings = KairosSettings(callSpeakMode = com.kairos.agent.core.CallSpeakMode.CLOUD_TTS)
        )
        assertTrue(res.ok)
        assertEquals(com.kairos.agent.core.CallSpeakMode.CALL_ONLY, res.speakModeUsed)
        assertTrue("CALL_ONLY must never touch speakerphone routing", calls.isEmpty())
    }

    @Test
    fun inlineOverrides_selectSpeakerphoneOrCloudTts() {
        val speaker = FastCommandRouter.parse("call Amma on speaker and say I am outside") as ParsedLocalCommand.CallContact
        assertEquals("Amma", speaker.contact)
        assertEquals("I am outside", speaker.message)
        assertEquals(com.kairos.agent.core.CallSpeakMode.ON_DEVICE_SPEAKERPHONE, speaker.speakModeOverride)

        val cloud = FastCommandRouter.parse("call Amma silently and say I will be late") as ParsedLocalCommand.CallContact
        assertEquals("Amma", cloud.contact)
        assertEquals("I will be late", cloud.message)
        assertEquals(com.kairos.agent.core.CallSpeakMode.CLOUD_TTS, cloud.speakModeOverride)

        val viaCloud = FastCommandRouter.parse("call Amma via cloud and say running late") as ParsedLocalCommand.CallContact
        assertEquals("Amma", viaCloud.contact)
        assertEquals("running late", viaCloud.message)
        assertEquals(com.kairos.agent.core.CallSpeakMode.CLOUD_TTS, viaCloud.speakModeOverride)

        assertEquals(
            com.kairos.agent.core.CallSpeakMode.ON_DEVICE_SPEAKERPHONE,
            CallActionExecutor.resolveEffectiveSpeakMode(
                CallRequest(target = "Amma", message = "hi", speakModeOverride = speaker.speakModeOverride),
                KairosSettings(callSpeakMode = com.kairos.agent.core.CallSpeakMode.CLOUD_TTS)
            )
        )
        assertEquals(
            com.kairos.agent.core.CallSpeakMode.CLOUD_TTS,
            CallActionExecutor.resolveEffectiveSpeakMode(
                CallRequest(target = "Amma", message = "hi", speakModeOverride = cloud.speakModeOverride),
                KairosSettings(callSpeakMode = com.kairos.agent.core.CallSpeakMode.ON_DEVICE_SPEAKERPHONE)
            )
        )
    }

    @Test
    fun cloudTts_payloadShape_httpsValidation_andHttpErrorHandling() = runBlocking {
        val json = org.json.JSONObject(
            CloudTtsCallClient.buildSpeakPayloadJson(
                CloudSpeakRequest(
                    to = "+919876543210",
                    targetName = "Amma",
                    message = "I will be late",
                    provider = "twilio",
                    from = "+14155550100"
                )
            )
        )
        assertEquals("+919876543210", json.getString("to"))
        assertEquals("Amma", json.getString("target_name"))
        assertEquals("I will be late", json.getString("message"))
        assertEquals("twilio", json.getString("provider"))
        assertEquals("+14155550100", json.getString("from"))

        assertEquals(null, CloudTtsCallClient.validateHttpsBaseUrl("http://insecure.example.com"))
        assertEquals("https://relay.example.com", CloudTtsCallClient.validateHttpsBaseUrl("https://relay.example.com/"))

        val errParsed = CloudTtsCallClient.parseSpeakResponseJson(502, """{"status":"failed","error":"Provider down"}""")
        assertFalse(errParsed.ok)
        assertEquals("Provider down", errParsed.error)
        assertEquals(502, errParsed.httpCode)

        val okParsed = CloudTtsCallClient.parseSpeakResponseJson(200, """{"call_id":"CA123","status":"queued"}""")
        assertTrue(okParsed.ok)
        assertEquals("CA123", okParsed.callId)
        assertEquals("queued", okParsed.status)

        val nullErrParsed = CloudTtsCallClient.parseSpeakResponseJson(200, """{"call_id":"CA999","status":"queued","error":null}""")
        assertTrue("HTTP 200 with call_id and error:null must be treated as success", nullErrParsed.ok)
        assertEquals("CA999", nullErrParsed.callId)
        assertEquals("queued", nullErrParsed.status)
        assertEquals("", nullErrParsed.error)

        val executor = CallActionExecutor(
            context = context,
            phoneLookup = { "Amma" to "+919876543210" },
            phoneAccountsProvider = { listOf(SimAccountInfo(0, "SIM 1")) },
            voipRowsProvider = { _, _ -> emptyList() }
        )
        val failRes = executor.placeCall(
            request = CallRequest(
                target = "Amma",
                message = "I will be late",
                speakModeOverride = com.kairos.agent.core.CallSpeakMode.CLOUD_TTS
            ),
            settings = KairosSettings(cloudCallBaseUrl = "http://not-https.example.com")
        )
        assertFalse(failRes.ok)
        assertTrue(failRes.spokenMessage.contains("Cloud call failed:"))
        assertEquals(listOf("Use speakerphone", "Send WhatsApp message"), failRes.fallbackChoices)
        assertTrue(failRes.needsMicListen)
    }

    @Test
    fun speakerphoneMode_pausesMicDuringTts_andAlwaysClearsCommunicationDevice() = runBlocking {
        val events = mutableListOf<String>()
        val fakeController = object : SpeakerAudioController {
            override fun setSpeakerphone(enabled: Boolean) { events.add("speaker:$enabled") }
            override fun saveAndSetCallVolume(percent: Int) { events.add("vol:$percent") }
            override fun restoreCallVolume() { events.add("restore") }
            override fun clearCommunicationDevice() { events.add("clear") }
            override fun endCallIfPermitted(): Boolean {
                events.add("endCall")
                return true
            }
        }
        val executor = CallActionExecutor(
            context = context,
            permissionChecker = {
                it == Manifest.permission.CALL_PHONE ||
                    it == Manifest.permission.READ_PHONE_STATE ||
                    it == Manifest.permission.ANSWER_PHONE_CALLS
            },
            phoneLookup = { "Amma" to "+919876543210" },
            phoneAccountsProvider = { listOf(SimAccountInfo(0, "SIM 1")) },
            voipRowsProvider = { _, _ -> emptyList() },
            intentLauncher = { Result.success(Unit) },
            callStateReader = { TelephonyManager.CALL_STATE_OFFHOOK },
            speakerTtsPlayer = { spoken ->
                events.add("tts:$spoken")
                true
            },
            micListenerPauser = { paused -> events.add("micPaused:$paused") },
            userName = "Hisham",
            speakerAudioController = fakeController,
            offhookWaiter = { true }
        )

        val res = executor.placeCall(
            request = CallRequest(
                target = "Amma",
                message = "I will be late",
                speakModeOverride = com.kairos.agent.core.CallSpeakMode.ON_DEVICE_SPEAKERPHONE
            ),
            settings = KairosSettings(speakerSettleDelayMs = 0, speakerVolumePercent = 85, autoEndOneWayCall = false)
        )
        assertTrue(res.ok)
        assertEquals(com.kairos.agent.core.CallSpeakMode.ON_DEVICE_SPEAKERPHONE, res.speakModeUsed)
        val pauseIdx = events.indexOf("micPaused:true")
        val ttsIdx = events.indexOfFirst { it.startsWith("tts:") }
        val resumeIdx = events.indexOf("micPaused:false")
        val clearIdx = events.indexOf("clear")
        assertTrue("Mic must pause before TTS", pauseIdx in 0 until ttsIdx)
        assertTrue("Mic must resume after TTS", resumeIdx > ttsIdx)
        assertTrue("clearCommunicationDevice must always run on cleanup", clearIdx > ttsIdx)
        assertTrue(events[ttsIdx].contains("Hi, this is Kairos calling for Hisham. I will be late"))
        assertFalse("endCall must NOT run when autoEndOneWayCall is false", events.contains("endCall"))
    }
}
