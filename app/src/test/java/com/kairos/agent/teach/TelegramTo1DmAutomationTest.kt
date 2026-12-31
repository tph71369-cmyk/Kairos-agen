package com.kairos.agent.teach

import android.graphics.Rect
import com.kairos.agent.brain.TaskTraceRecord
import com.kairos.agent.brain.TraceStep
import com.kairos.agent.brain.VerifyState
import com.kairos.agent.device.UiNode
import com.kairos.agent.device.UiSnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TelegramTo1DmAutomationTest {

    @Test
    fun qualitySelector_prefers4kAnd1080pOverCamAndTinyFakeFiles() {
        val candidates = listOf(
            QualityCandidate("c1", text = "Inception 2010 1080p HDCAM 1.4GB"),
            QualityCandidate("c2", text = "Inception 2010 1080p BluRay x265 10bit DDP 2.8GB"),
            QualityCandidate("c3", text = "Inception 2010 2160p WEB-DL HEVC HDR DTS 9.5GB"),
            QualityCandidate("c4", text = "Inception 2010 1080p Sample 120MB")
        )
        val best = QualitySelector.selectBest(candidates, preferSmaller = false)
        assertNotNull(best)
        assertEquals("c3", best!!.candidate.id)
        assertEquals("2160p", best.resolutionTag)
        assertTrue(best.reason.contains("2160p(+400)"))
        assertTrue(best.reason.contains("WEB-DL(+60)"))
        assertTrue(best.reason.contains("HEVC(+30)"))
        assertTrue(best.reason.contains("HDR(+20)"))
        assertTrue(best.reason.contains("DTS(+15)"))
    }

    @Test
    fun qualitySelector_handlesCamOnlyFallback_andPreferSmallerTieBreaker() {
        val camOnly = listOf(
            QualityCandidate("only_cam", text = "NewMovie 2026 720p HDCAM 1.1GB")
        )
        val camWinner = QualitySelector.selectBest(camOnly)
        assertNotNull(camWinner)
        assertEquals("only_cam", camWinner!!.candidate.id)
        assertTrue(camWinner.isCamOrLowQuality)
        assertTrue("CAM should not get -500 when it is the only option", camWinner.score > 0)

        val sameQuality = listOf(
            QualityCandidate("large", text = "Dune 1080p WEB-DL x265 AAC 5.2GB"),
            QualityCandidate("compact", text = "Dune 1080p WEB-DL x265 AAC 1.4GB")
        )
        assertEquals("large", QualitySelector.selectBest(sameQuality, preferSmaller = false)?.candidate?.id)
        assertEquals("compact", QualitySelector.selectBest(sameQuality, preferSmaller = true)?.candidate?.id)
        assertEquals(1433.6, QualitySelector.parseSizeMb("1.4 GB")!!, 1.0)
    }

    @Test
    fun qualitySelector_penalizesTinyFilesUnder250Mb() {
        val candidates = listOf(
            QualityCandidate("fake", text = "Avatar 1080p WEB-DL 150 MB"),
            QualityCandidate("real", text = "Avatar 720p WEB-DL 1.2 GB")
        )
        val winner = QualitySelector.selectBest(candidates)
        assertNotNull(winner)
        assertEquals("real", winner!!.candidate.id)
        val fakeScore = QualitySelector.scoreCandidate(candidates[0])
        assertTrue(fakeScore.reason.contains("tiny:"))
    }

    @Test
    fun channelGateHandler_detectsJoin_RequestToJoin_AndInviteLinks() {
        val joinScreen = listOf(
            "Please join our channel to continue",
            "https://t.me/+AbCdEf12345",
            "Join Channel",
            "Try Again"
        )
        val joinDet = ChannelGateHandler.detect(joinScreen)
        assertTrue(joinDet.detected)
        assertEquals(GateButtonType.JOIN, joinDet.buttonType)
        assertEquals("Join Channel", joinDet.buttonLabel)
        assertEquals("Try Again", joinDet.refreshLabel)
        assertTrue(joinDet.inviteLinks.contains("https://t.me/+AbCdEf12345"))

        val requestScreen = listOf(
            "You must join @MovieBackupChannel",
            "Request to Join"
        )
        val reqDet = ChannelGateHandler.detect(requestScreen)
        assertTrue(reqDet.detected)
        assertEquals(GateButtonType.REQUEST_TO_JOIN, reqDet.buttonType)
        assertEquals("Request to Join", reqDet.buttonLabel)
        assertTrue(reqDet.channelHandles.contains("@MovieBackupChannel"))

        val normalChat = listOf("Saved Messages", "Dune 2024 1080p HEVC 2.1GB", "Type a message")
        assertFalse(ChannelGateHandler.detect(normalChat).detected)
        assertEquals(2, ChannelGateHandler.MAX_GATE_RETRIES)
    }

    @Test
    fun telegramTo1DmSkill_parsesCommands_validatesUrls_andDetectsForwardBlocked() {
        val slots = TelegramTo1DmSkill.parseCommand("download movie Dune Part Two smaller")
        assertNotNull(slots)
        assertEquals("Dune Part Two", slots!!.query)
        assertTrue(slots.preferSmaller)
        assertEquals("@PeruchazhiX1bot", slots.botChat)
        assertEquals("@AdvanceLinkRobot", slots.linkBot)
        assertEquals("idm.internet.download.manager", slots.downloaderPkg)
        assertEquals("pending_1dm_start", DownloadMovieOutcome.PENDING_1DM_START.wireName)

        val explicit = TelegramTo1DmSkill.parseCommand("download Interstellar from telegram to 1dm")
        assertNotNull(explicit)
        assertEquals("Interstellar", explicit!!.query)
        assertFalse(explicit.preferSmaller)

        val urlLines = listOf(
            "Your Link Generated!",
            "Invite: https://t.me/somebot",
            "Download: https://cdn.example.com/files/interstellar_1080p.mkv"
        )
        assertEquals(
            "https://cdn.example.com/files/interstellar_1080p.mkv",
            TelegramTo1DmSkill.extractDownloadUrl(urlLines)
        )
        assertTrue(TelegramTo1DmSkill.isValidHttpUrl("https://cdn.example.com/video.mp4"))
        assertFalse(TelegramTo1DmSkill.isValidHttpUrl("ftp://cdn.example.com/video.mp4"))
        assertFalse(TelegramTo1DmSkill.isValidHttpUrl("not a url"))
        assertNull(TelegramTo1DmSkill.extractDownloadUrl(listOf("Only invite https://t.me/+xyz123")))

        assertTrue(TelegramTo1DmSkill.isForwardBlocked(listOf("Saving content is restricted in this channel")))
        assertFalse(TelegramTo1DmSkill.isForwardBlocked(listOf("Age restricted disclaimer")))
        assertFalse(TelegramTo1DmSkill.isForwardBlocked(listOf("Forward", "File to link")))
    }

    @Test
    fun traceJsonlExporter_emitsOutcomeGateQuality_andAllowsMultiAppTelegram1Dm() {
        val trace = TaskTraceRecord(
            id = "tg1dm_1",
            goal = "download_movie_telegram_1dm: Dune",
            status = "PASSED",
            targetPackage = "org.telegram.messenger",
            allowedPackages = listOf("org.telegram.messenger", "idm.internet.download.manager"),
            steps = listOf(
                TraceStep(
                    stepNumber = 1,
                    thought = "select",
                    actionJson = """{"actionType":"tap","packageName":"org.telegram.messenger","targetText":"Dune 1080p"}""",
                    actionSignature = "Select candidate",
                    toolOk = true,
                    toolDetail = "score=390",
                    verifyState = VerifyState.VERIFIED,
                    verifyNote = "selected",
                    treeExcerpt = "pkg=org.telegram.messenger Dune 1080p",
                    packageName = "org.telegram.messenger",
                    outcome = "selected",
                    gateState = GateState.JOINED.wireName,
                    qualityReason = "score=390 [1080p(+300), WEB-DL(+60), HEVC(+30)]"
                ),
                TraceStep(
                    stepNumber = 2,
                    thought = "drift",
                    actionJson = """{"actionType":"tap","packageName":"com.miui.securitycenter","targetText":"Clean"}""",
                    actionSignature = "Tap Clean",
                    toolOk = true,
                    toolDetail = "ok",
                    verifyState = VerifyState.VERIFIED,
                    verifyNote = "ok",
                    treeExcerpt = "pkg=com.miui.securitycenter Clean",
                    packageName = "com.miui.securitycenter"
                ),
                TraceStep(
                    stepNumber = 3,
                    thought = "start 1dm",
                    actionJson = """{"actionType":"tap","packageName":"idm.internet.download.manager","targetText":"START"}""",
                    actionSignature = "Tap START in 1DM",
                    toolOk = true,
                    toolDetail = "started",
                    verifyState = VerifyState.VERIFIED,
                    verifyNote = "started",
                    treeExcerpt = "pkg=idm.internet.download.manager START",
                    packageName = "idm.internet.download.manager",
                    outcome = "started",
                    gateState = GateState.JOINED.wireName,
                    qualityReason = "score=390 [1080p(+300), WEB-DL(+60), HEVC(+30)]"
                )
            )
        )

        val result = TraceJsonlExporter.exportFilteredJsonl(listOf(trace))
        assertEquals(2, result.stats.exportedSteps)
        assertEquals(1, result.stats.droppedSteps)
        assertFalse(result.jsonl.contains("com.miui.securitycenter"))

        val rows = result.jsonl.trim().lines().map { JSONObject(it) }
        assertEquals("org.telegram.messenger", rows[0].getString("package_name"))
        assertEquals("selected", rows[0].getString("outcome"))
        assertEquals("joined", rows[0].getString("gate_state"))
        assertTrue(rows[0].getString("quality_reason").contains("1080p(+300)"))

        assertEquals("idm.internet.download.manager", rows[1].getString("package_name"))
        assertEquals("started", rows[1].getString("outcome"))
    }

    @Test
    fun sendQueryGate_andBaselineGuard_preventRandomClicks() {
        assertEquals("query_send_failed", DownloadMovieOutcome.QUERY_SEND_FAILED.wireName)

        fun node(id: Int, text: String, clickable: Boolean = false, editable: Boolean = false, top: Int = id * 50) =
            UiNode(
                id = id,
                className = if (editable) "android.widget.EditText" else "android.widget.TextView",
                text = text,
                contentDescription = "",
                viewId = "",
                bounds = Rect(10, top, 500, top + 40),
                clickable = clickable,
                editable = editable,
                scrollable = false
            )

        val beforeSnap = UiSnapshot(
            packageName = "org.telegram.messenger",
            nodes = listOf(
                node(1, "Old Movie 1080p.mkv 1.8GB", clickable = true),
                node(2, "Spider-Man Far From Home 1080p Old.mkv 2.0GB", clickable = true),
                node(3, "Message", editable = true, top = 900)
            )
        )
        val baseline = TelegramTo1DmSkill.snapshotChatBaseline(beforeSnap)

        // EditText still contains query -> NOT verified
        val stillInInputSnap = beforeSnap.copy(
            nodes = beforeSnap.nodes.dropLast(1) + node(3, "Spiderman far from home", editable = true, top = 900)
        )
        assertFalse(TelegramTo1DmSkill.isQuerySentVerified(stillInInputSnap, "Spiderman far from home", baseline))

        // EditText cleared, no new outgoing bubble yet -> NOT verified
        assertFalse(TelegramTo1DmSkill.isQuerySentVerified(beforeSnap, "Spiderman far from home", baseline))

        // EditText cleared AND new outgoing bubble appeared -> verified
        val sentSnap = beforeSnap.copy(
            nodes = listOf(
                node(1, "Old Movie 1080p.mkv 1.8GB", clickable = true),
                node(2, "Spider-Man Far From Home 1080p Old.mkv 2.0GB", clickable = true),
                node(4, "Spiderman far from home", clickable = false, top = 700),
                node(3, "", editable = true, top = 900)
            )
        )
        assertTrue(TelegramTo1DmSkill.isQuerySentVerified(sentSnap, "Spiderman far from home", baseline))

        // Old files and unrelated new messages are ignored
        val replySnap = sentSnap.copy(
            nodes = sentSnap.nodes + listOf(
                node(5, "Join our backup channel 1080p", clickable = true, top = 760),
                node(6, "Spiderman.Far.From.Home.2019.720p.mkv 950MB", clickable = true, top = 800),
                node(7, "Spiderman.Far.From.Home.2019.1080p.mkv 2.1GB", clickable = true, top = 850)
            )
        )
        val newMatches = TelegramTo1DmSkill.extractNewMatchingCandidates(replySnap, "Spiderman far from home", baseline)
        assertEquals(2, newMatches.size)
        assertTrue(newMatches.none { it.text.contains("Old") || it.text.contains("Join") })

        // Without explicit quality, multiple matches -> Ambiguous (do NOT click randomly)
        val ambiguous = TelegramTo1DmSkill.resolveUniqueCandidate(newMatches, "Spiderman far from home")
        assertTrue(ambiguous is UniqueSelectionOutcome.Ambiguous)

        // With explicit 720p quality -> uniquely selects the 720p reply
        val unique = TelegramTo1DmSkill.resolveUniqueCandidate(newMatches, "Spiderman far from home 720p")
        assertTrue(unique is UniqueSelectionOutcome.Selected)
        assertTrue((unique as UniqueSelectionOutcome.Selected).result.candidate.text.contains("720p"))
    }

    @Test
    fun cachedOptions_matchByIndexSizeToleranceAndQuality() {
        val opts = listOf(
            CachedBotOption(index = 1, title = "Spiderman Far From Home 720p HEVC", sizeMb = 959.65, qualityTag = "720p", nodeId = 11),
            CachedBotOption(index = 2, title = "Spiderman Far From Home 1080p WEB-DL", sizeMb = 2150.0, qualityTag = "1080p", nodeId = 12)
        )
        // ±10 MB tolerance (956 MB matches 959.65 MB)
        assertEquals(1, TelegramTo1DmSkill.matchCachedOption("956 MB", opts)?.index)
        assertEquals(1, TelegramTo1DmSkill.matchCachedOption("959MB", opts)?.index)
        // Explicit index ("option 2")
        assertEquals(2, TelegramTo1DmSkill.matchCachedOption("option 2", opts)?.index)
        // Explicit quality ("1080p")
        assertEquals(2, TelegramTo1DmSkill.matchCachedOption("1080p", opts)?.index)
        // Unrelated size outside ±10 MB tolerance -> null
        assertNull(TelegramTo1DmSkill.matchCachedOption("500 MB", opts))
    }
}
