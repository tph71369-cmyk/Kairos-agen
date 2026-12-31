package com.kairos.agent.teach

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.brain.TaskTraceRecord
import com.kairos.agent.brain.TraceStep
import com.kairos.agent.brain.VerifyState
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.memory.SkillEntity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TeachReplayGuardsTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun teachStep_structuredMacroJsonRoundTrip_andNewSchemaDeserialization() {
        val original = TeachStep(
            id = "step_01",
            type = TeachStepType.TYPE,
            packageName = "org.telegram.messenger",
            activityName = "org.telegram.ui.LaunchActivity",
            selector = NodeSelector(
                viewIdResourceName = "org.telegram.messenger:id/search_src_text",
                text = "Search",
                contentDescription = "Search messages",
                relLeft = 0.1f,
                relTop = 0.08f,
                relRight = 0.9f,
                relBottom = 0.14f
            ),
            value = "Spiderman",
            timeoutMs = 5_000L,
            onUnexpectedDialog = UnexpectedDialogPolicy.BACK
        )

        val json = original.toJson()
        assertEquals("org.telegram.messenger", json.getString("packageName"))
        assertEquals("org.telegram.ui.LaunchActivity", json.getString("activityName"))
        assertEquals("input_text", json.getString("actionType"))
        assertEquals("Search", json.getString("targetText"))
        assertEquals("Search messages", json.getString("contentDesc"))
        assertEquals("org.telegram.messenger:id/search_src_text", json.getString("resourceId"))
        assertEquals(5_000L, json.getLong("timeoutMs"))
        assertEquals("back", json.getString("onUnexpectedDialog"))

        val roundTripped = TeachStep.fromJson(json)
        assertEquals(original.packageName, roundTripped.packageName)
        assertEquals(original.activityName, roundTripped.activityName)
        assertEquals(TeachStepType.TYPE, roundTripped.type)
        assertEquals("input_text", roundTripped.actionType)
        assertEquals("Search", roundTripped.targetText)
        assertEquals("Search messages", roundTripped.contentDesc)
        assertEquals("org.telegram.messenger:id/search_src_text", roundTripped.resourceId)
        assertEquals(5_000L, roundTripped.timeoutMs)
        assertEquals(UnexpectedDialogPolicy.BACK, roundTripped.onUnexpectedDialog)

        val pureNewSchema = JSONObject(
            """
            {
              "packageName": "org.telegram.messenger",
              "activityName": null,
              "actionType": "input_text",
              "targetText": "Download",
              "contentDesc": null,
              "resourceId": "id/search_box",
              "timeoutMs": 6000,
              "onUnexpectedDialog": "abort"
            }
            """.trimIndent()
        )
        val parsed = TeachStep.fromJson(pureNewSchema)
        assertEquals("org.telegram.messenger", parsed.packageName)
        assertEquals("", parsed.activityName)
        assertEquals(TeachStepType.TYPE, parsed.type)
        assertEquals("Download", parsed.targetText)
        assertEquals("", parsed.contentDesc)
        assertEquals("id/search_box", parsed.resourceId)
        assertEquals(6_000L, parsed.timeoutMs)
        assertEquals(UnexpectedDialogPolicy.ABORT, parsed.onUnexpectedDialog)
        assertTrue(parsed.selector.hasSemanticSelector())
    }

    @Test
    fun evaluateForegroundGuard_blocksCleaners_allowsTransient_andRelaunchesOnDrift() {
        val allowed = setOf("org.telegram.messenger")

        assertEquals(
            TeachReplayer.ForegroundGuardDecision.BLOCKED_APP,
            TeachReplayer.evaluateForegroundGuard(
                activePackage = "com.miui.securitycenter",
                expectedPackage = "org.telegram.messenger",
                allowedPackages = allowed
            )
        )
        assertEquals(
            TeachReplayer.ForegroundGuardDecision.RELAUNCH_EXPECTED,
            TeachReplayer.evaluateForegroundGuard(
                activePackage = "com.google.android.googlequicksearchbox",
                expectedPackage = "org.telegram.messenger",
                allowedPackages = allowed
            )
        )
        assertEquals(
            TeachReplayer.ForegroundGuardDecision.RELAUNCH_EXPECTED,
            TeachReplayer.evaluateForegroundGuard(
                activePackage = "",
                expectedPackage = "org.telegram.messenger",
                allowedPackages = allowed
            )
        )
        assertEquals(
            TeachReplayer.ForegroundGuardDecision.TRANSIENT_SYSTEM,
            TeachReplayer.evaluateForegroundGuard(
                activePackage = "com.android.permissioncontroller",
                expectedPackage = "org.telegram.messenger",
                allowedPackages = allowed
            )
        )
        assertEquals(
            TeachReplayer.ForegroundGuardDecision.ALLOW,
            TeachReplayer.evaluateForegroundGuard(
                activePackage = "org.telegram.messenger",
                expectedPackage = "org.telegram.messenger",
                allowedPackages = allowed
            )
        )
        assertTrue(TeachReplayer.isBlockedPackage("com.miui.securitycenter"))
        assertFalse(TeachReplayer.isBlockedPackage("org.telegram.messenger"))
    }

    @Test
    fun findBlockingDialogDismissLabel_detectsTelegramUpdateContacts_andNeverPicksPositiveButtons() {
        val telegramPopup = listOf(
            "Update contacts?",
            "Allow Telegram to sync your contacts so you can connect with friends.",
            "Not now",
            "Update"
        )
        assertEquals("Not now", TeachReplayer.findBlockingDialogDismissLabel(telegramPopup))

        val cancelOnlyPopup = listOf(
            "Sync contacts",
            "OK",
            "Allow",
            "Cancel"
        )
        assertEquals("Cancel", TeachReplayer.findBlockingDialogDismissLabel(cancelOnlyPopup))

        val skipOnlyPopup = listOf(
            "Turn on notifications",
            "Allow",
            "Skip"
        )
        assertEquals("Skip", TeachReplayer.findBlockingDialogDismissLabel(skipOnlyPopup))

        val onlyPositiveButtons = listOf(
            "Update contacts?",
            "Update",
            "OK",
            "Allow"
        )
        assertNull(TeachReplayer.findBlockingDialogDismissLabel(onlyPositiveButtons))

        val normalChatScreen = listOf(
            "Saved Messages",
            "Spiderman 1080p",
            "Not now"
        )
        assertNull(TeachReplayer.findBlockingDialogDismissLabel(normalChatScreen))
    }

    @Test
    fun matchBestSkillInternal_matchesTypoDownalodLocally() {
        val payload = TeachSkillPayload(
            skillName = "Download",
            triggers = listOf("download", "download {query}"),
            slots = listOf(TeachSlot(name = "query", required = false, example = "Spiderman")),
            steps = listOf(
                TeachStep(type = TeachStepType.OPEN_APP, packageName = "org.telegram.messenger"),
                TeachStep(type = TeachStepType.TYPE, packageName = "org.telegram.messenger", value = "{query}", slotName = "query")
            ),
            primaryPackage = "org.telegram.messenger"
        )
        val skill = SkillEntity(
            id = 1L,
            appPackage = "org.telegram.messenger",
            intentKey = "download",
            stepsJson = payload.toJsonString(),
            enabled = true
        )

        val outcome = TeachReplayer.matchBestSkillInternal(listOf(skill), "downalod")
        assertNotNull("Typo 'downalod' must match taught 'Download' skill locally", outcome.match)
        assertEquals("Download", outcome.bestSkillName)
        assertTrue(outcome.bestScore >= TeachReplayer.FUZZY_MATCH_THRESHOLD)
    }

    @Test
    fun teachActionModelRunner_loadsBundledQuantizedAsset_andMatchesPythonFnv1a() = runBlocking {
        // Exact bit-for-bit hash parity with training/train_kairos_teach_router.py
        assertEquals(567545818, TeachActionModelRunner.fnv1a32("pkg:com.whatsapp"))
        assertEquals(1733367634, TeachActionModelRunner.fnv1a32("res:search_src_text"))

        val runner = TeachActionModelRunner(context = context)
        val info = runner.ensureLoaded()
        assertTrue("Bundled quantized starter model should load cleanly: ${info.note}", info.loaded)
        assertEquals("quantized_json", info.format)
        assertEquals(TeachActionModelRunner.DEFAULT_NUM_FEATURES, info.numFeatures)

        val inputPred = runner.predict(
            TeachModelInput(
                goal = "search movie",
                packageName = "org.telegram.messenger",
                targetText = "Search",
                contentDesc = "Search messages",
                resourceId = "org.telegram.messenger:id/search_src_text"
            )
        )
        assertEquals("input_text", inputPred.actionType)
        assertEquals("quantized_json", inputPred.source)

        val dialogPred = runner.predict(
            TeachModelInput(
                goal = "continue download",
                packageName = "org.telegram.messenger",
                screenTexts = listOf("Update contacts?", "Not now", "Update")
            )
        )
        assertEquals("dismiss_dialog", dialogPred.actionType)

        // Fallback works cleanly even with no Context / missing model
        val fallbackRunner = TeachActionModelRunner(context = null)
        val fbPred = fallbackRunner.predict(
            TeachModelInput(goal = "scroll down results", packageName = "com.example.app")
        )
        assertEquals("scroll", fbPred.actionType)
        assertEquals("fallback_heuristic", fbPred.source)
    }

    @Test
    fun traceJsonlExporter_exportsOnlyCleanInAppSteps_andStripsDrift() {
        val goodAndDriftedTrace = TaskTraceRecord(
            id = "t1",
            goal = "Download file in 1DM",
            status = "PASSED",
            targetPackage = "idm.internet.download.manager",
            steps = listOf(
                TraceStep(
                    stepNumber = 1,
                    thought = "paste link",
                    actionJson = """{"actionType":"paste_into","packageName":"idm.internet.download.manager","resourceId":"id/url_input"}""",
                    actionSignature = "Paste URL",
                    toolOk = true,
                    toolDetail = "ok",
                    verifyState = VerifyState.VERIFIED,
                    verifyNote = "verified",
                    treeExcerpt = "pkg=idm.internet.download.manager Paste URL",
                    packageName = "idm.internet.download.manager"
                ),
                TraceStep(
                    stepNumber = 2,
                    thought = "drifted to miui cleaner",
                    actionJson = """{"actionType":"tap","packageName":"com.miui.securitycenter","targetText":"Clean"}""",
                    actionSignature = "Tap Clean",
                    toolOk = true,
                    toolDetail = "ok",
                    verifyState = VerifyState.VERIFIED,
                    verifyNote = "verified",
                    treeExcerpt = "pkg=com.miui.securitycenter MIUI Security",
                    packageName = "com.miui.securitycenter"
                ),
                TraceStep(
                    stepNumber = 3,
                    thought = "drifted to google search",
                    actionJson = """{"actionType":"tap","packageName":"com.google.android.googlequicksearchbox","targetText":"Search"}""",
                    actionSignature = "Tap Search",
                    toolOk = true,
                    toolDetail = "ok",
                    verifyState = VerifyState.VERIFIED,
                    verifyNote = "verified",
                    treeExcerpt = "pkg=com.google.android.googlequicksearchbox Search",
                    packageName = "com.google.android.googlequicksearchbox"
                ),
                TraceStep(
                    stepNumber = 4,
                    thought = "drifted to telegram",
                    actionJson = """{"actionType":"tap","packageName":"org.telegram.messenger","targetText":"Chat"}""",
                    actionSignature = "Tap Chat",
                    toolOk = true,
                    toolDetail = "ok",
                    verifyState = VerifyState.VERIFIED,
                    verifyNote = "verified",
                    treeExcerpt = "pkg=org.telegram.messenger Chat",
                    packageName = "org.telegram.messenger"
                ),
                TraceStep(
                    stepNumber = 5,
                    thought = "start download",
                    actionJson = """{"actionType":"tap","packageName":"idm.internet.download.manager","targetText":"Start"}""",
                    actionSignature = "Tap Start",
                    toolOk = true,
                    toolDetail = "ok",
                    verifyState = VerifyState.VERIFIED,
                    verifyNote = "verified",
                    treeExcerpt = "pkg=idm.internet.download.manager Start",
                    packageName = "idm.internet.download.manager"
                )
            )
        )

        val failedTrace = TaskTraceRecord(
            id = "t2",
            goal = "Broken run",
            status = "FAILED",
            targetPackage = "idm.internet.download.manager",
            steps = listOf(
                TraceStep(
                    stepNumber = 1,
                    thought = "failed tap",
                    actionJson = """{"actionType":"tap","packageName":"idm.internet.download.manager"}""",
                    actionSignature = "Tap Missing",
                    toolOk = false,
                    toolDetail = "not found",
                    verifyState = VerifyState.FAILED,
                    verifyNote = "failed",
                    treeExcerpt = "pkg=idm.internet.download.manager",
                    packageName = "idm.internet.download.manager"
                )
            )
        )

        val result = TraceJsonlExporter.exportFilteredJsonl(listOf(goodAndDriftedTrace, failedTrace))
        assertEquals(2, result.stats.totalTraces)
        assertEquals(1, result.stats.keptTraces)
        assertEquals(1, result.stats.droppedTraces)
        assertEquals(2, result.stats.exportedSteps)
        assertEquals(4, result.stats.droppedSteps)

        val lines = result.jsonl.trim().lines()
        assertEquals(2, lines.size)
        val row0 = JSONObject(lines[0])
        val row1 = JSONObject(lines[1])
        assertEquals("paste_into", row0.getString("action_type"))
        assertEquals("idm.internet.download.manager", row0.getString("package_name"))
        assertEquals("tap", row1.getString("action_type"))
        assertEquals("Start", row1.getString("target_text"))
        assertFalse(result.jsonl.contains("com.miui.securitycenter"))
        assertFalse(result.jsonl.contains("googlequicksearchbox"))
        assertFalse(result.jsonl.contains("org.telegram.messenger"))
    }

    @Test
    fun teachTimeouts_matchFastFailSpec() {
        assertEquals(8_000L, AgentConfig.TEACH_PLANNER_TIMEOUT_MS)
        assertEquals(5_000L, AgentConfig.TEACH_DEFAULT_STEP_TIMEOUT_MS)
        assertEquals(0.65f, AgentConfig.TEACH_MODEL_MIN_CONFIDENCE, 0.001f)
    }

    @Test
    fun stepNormalizer_stripsAccidentalLaunchSteps_andSecurityCenter() {
        val raw = listOf(
            RawTeachEvent(
                timestampMs = 1_000L,
                eventType = RawTeachEventType.WINDOW_STATE_CHANGED,
                packageName = "com.google.android.googlequicksearchbox",
                windowTitle = "Google"
            ),
            RawTeachEvent(
                timestampMs = 1_500L,
                eventType = RawTeachEventType.CLICK,
                packageName = "com.miui.securitycenter",
                text = "Clean"
            ),
            RawTeachEvent(
                timestampMs = 2_000L,
                eventType = RawTeachEventType.WINDOW_STATE_CHANGED,
                packageName = "org.telegram.messenger",
                windowTitle = "Telegram"
            ),
            RawTeachEvent(
                timestampMs = 2_600L,
                eventType = RawTeachEventType.CLICK,
                packageName = "org.telegram.messenger",
                text = "Search"
            )
        )

        val steps = StepNormalizer.normalize(rawEvents = raw, ownPackageName = "com.kairos.mggzbg")
        assertTrue(steps.isNotEmpty())
        assertEquals("org.telegram.messenger", steps.first().packageName)
        assertFalse(steps.any { it.packageName == "com.google.android.googlequicksearchbox" })
        assertFalse(steps.any { it.packageName == "com.miui.securitycenter" })

        val payload = TeachSkillPayload(
            skillName = "Telegram download",
            triggers = listOf("telegram download"),
            slots = emptyList(),
            primaryPackage = "org.telegram.messenger",
            steps = listOf(
                TeachStep(type = TeachStepType.OPEN_APP, packageName = "com.google.android.googlequicksearchbox"),
                TeachStep(type = TeachStepType.TAP, packageName = "org.telegram.messenger")
            )
        )
        assertEquals(setOf("org.telegram.messenger"), TeachReplayer.allowedPackagesForPayload(payload))
    }

    @Test
    fun teachReplayer_gatesLowConfidence_andNeverSkipsFailedOrDriftedSteps() {
        assertFalse(
            TeachReplayer.isModelPredictionTrusted(
                TeachModelPrediction(actionType = "tap", confidence = 0.36f, source = "quantized_json")
            )
        )
        assertFalse(
            TeachReplayer.isModelPredictionTrusted(
                TeachModelPrediction(actionType = "tap", confidence = 0.44f, source = "quantized_json")
            )
        )
        assertFalse(
            TeachReplayer.isModelPredictionTrusted(
                TeachModelPrediction(actionType = "tap", confidence = 0.40f, source = "fallback_heuristic", fallbackReason = "low_confidence")
            )
        )
        assertTrue(
            TeachReplayer.isModelPredictionTrusted(
                TeachModelPrediction(actionType = "tap", confidence = 0.65f, source = "quantized_json")
            )
        )
        assertTrue(
            TeachReplayer.isModelPredictionTrusted(
                TeachModelPrediction(actionType = "dismiss_dialog", confidence = 0.99f, source = "fallback_heuristic", fallbackReason = "blocking_dialog_guard")
            )
        )

        val tapStep = TeachStep(type = TeachStepType.TAP, packageName = "org.telegram.messenger")
        val nextOpen = TeachStep(type = TeachStepType.OPEN_APP, packageName = "org.telegram.messenger")
        val nextBack = TeachStep(type = TeachStepType.PRESS_BACK, packageName = "org.telegram.messenger")
        assertFalse(TeachReplayer.shouldContinueAfterFailure(tapStep, nextOpen, "node not found (OK)"))
        assertFalse(TeachReplayer.shouldContinueAfterFailure(tapStep, nextBack, "foreground drift to com.miui.securitycenter"))
        assertFalse(TeachReplayer.shouldContinueAfterFailure(tapStep, nextOpen, "blocked app before tap"))
    }

    @Test
    fun memoryRepository_rejectsNoisyVoiceFragments_andKeepsCleanFacts() {
        assertTrue(com.kairos.agent.memory.MemoryRepository.isNoisyFactFragment(".and download bot as", "movie"))
        assertTrue(com.kairos.agent.memory.MemoryRepository.isNoisyFactFragment("to memory", "value"))
        assertTrue(com.kairos.agent.memory.MemoryRepository.isNoisyFactFragment("bots movie bot as", "@moviebot"))
        assertTrue(com.kairos.agent.memory.MemoryRepository.isNoisyFactFragment("download bot as", "@bot"))
        assertFalse(com.kairos.agent.memory.MemoryRepository.isNoisyFactFragment("movie_bot", "https://t.me/MovieBot"))
        assertFalse(com.kairos.agent.memory.MemoryRepository.isNoisyFactFragment("mom", "+919876543210"))
    }

    @Test
    fun traceJsonlExporter_exportToFile_returnsSavedPath() {
        val trace = TaskTraceRecord(
            id = "export1",
            goal = "Search movie",
            status = "PASSED",
            targetPackage = "org.telegram.messenger",
            steps = listOf(
                TraceStep(
                    stepNumber = 1,
                    thought = "tap search",
                    actionJson = """{"actionType":"tap","packageName":"org.telegram.messenger","targetText":"Search"}""",
                    actionSignature = "Tap Search",
                    toolOk = true,
                    toolDetail = "ok",
                    verifyState = VerifyState.VERIFIED,
                    verifyNote = "verified",
                    treeExcerpt = "pkg=org.telegram.messenger Search",
                    packageName = "org.telegram.messenger"
                )
            )
        )
        val result = TraceJsonlExporter.exportToFile(context, listOf(trace))
        assertEquals(1, result.stats.exportedSteps)
        assertTrue("Expected savedPath to be populated", result.savedPath.isNotBlank())
        assertTrue(
            "Expected Downloads/Kairos or exports fallback path, got: ${result.savedPath}",
            result.savedPath.contains("kairos_traces_") && result.savedPath.endsWith(".jsonl")
        )
    }
}
