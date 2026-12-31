package com.kairos.agent.teach

import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.device.UiNode
import com.kairos.agent.device.UiSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramPostForwardTest {

    @Test
    fun extractDownloadUrlSkipsTelegramShareLinkWhenMirrorExists() {
        val lines = listOf(
            "Share: https://t.me/AdvanceLinkRobot?start=xyz",
            "Mirror: https://cdn.example.org/movie_1080p.mkv"
        )
        assertEquals("https://cdn.example.org/movie_1080p.mkv", TelegramTo1DmSkill.extractDownloadUrl(lines))
    }

    @Test
    fun resolveInstalled1DmPackagePrefersPlusOverStandard() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val pm = Shadows.shadowOf(ctx.packageManager)
        assertNull(TelegramTo1DmSkill.resolveInstalled1DmPackage(ctx))

        pm.installPackage(PackageInfo().apply { packageName = TelegramTo1DmSkill.ONE_DM_PKG })
        assertEquals(TelegramTo1DmSkill.ONE_DM_PKG, TelegramTo1DmSkill.resolveInstalled1DmPackage(ctx))

        pm.installPackage(PackageInfo().apply { packageName = TelegramTo1DmSkill.ONE_DM_PLUS_PKG })
        assertEquals(TelegramTo1DmSkill.ONE_DM_PLUS_PKG, TelegramTo1DmSkill.resolveInstalled1DmPackage(ctx))
    }

    @Test
    fun forwardSheetVisibilityAndOutcomeWireName() {
        assertTrue(TelegramTo1DmSkill.isForwardSheetVisible(listOf("Forward to...", "AdvanceLinkRobot")))
        assertFalse(TelegramTo1DmSkill.isForwardSheetVisible(listOf("AdvanceLinkRobot", "Your Link Generated!")))
        assertEquals("bot_link_pending", DownloadMovieOutcome.BOT_LINK_PENDING.wireName)
        assertEquals("target_file_not_found", DownloadMovieOutcome.TARGET_FILE_NOT_FOUND.wireName)
        assertEquals("forward_send_failed", DownloadMovieOutcome.FORWARD_SEND_FAILED.wireName)
    }

    private fun uiNode(
        id: Int,
        text: String = "",
        desc: String = "",
        viewId: String = "",
        className: String = "android.widget.TextView",
        bounds: Rect = Rect(100, 400, 900, 520),
        clickable: Boolean = false,
        editable: Boolean = false
    ) = UiNode(
        id = id,
        className = className,
        text = text,
        contentDescription = desc,
        viewId = viewId,
        bounds = bounds,
        clickable = clickable,
        editable = editable,
        scrollable = false
    )

    @Test
    fun findTargetFileNodeAndSelectionCountEnforceStrictQuality() {
        val snapWrongQuality = UiSnapshot(
            packageName = DownloadMovieSlots.TELEGRAM_PKG,
            nodes = listOf(
                uiNode(1, text = "Top Bar", bounds = Rect(0, 0, 1080, 150)),
                uiNode(2, text = "Dune.1080p.WEB-DL.mkv 2.1 GB", bounds = Rect(40, 400, 1000, 560)),
                uiNode(3, text = "Message", className = "android.widget.EditText", bounds = Rect(40, 1800, 900, 1920), editable = true)
            )
        )
        assertNull(TelegramTo1DmSkill.findTargetFileNode(snapWrongQuality, "Dune 720p", "720p"))
        assertEquals(0, TelegramTo1DmSkill.extractSelectionCount(snapWrongQuality))

        val snapMatch = UiSnapshot(
            packageName = DownloadMovieSlots.TELEGRAM_PKG,
            nodes = listOf(
                uiNode(1, text = "1", bounds = Rect(120, 40, 200, 120)),
                uiNode(2, desc = "Forward", bounds = Rect(860, 40, 960, 120), clickable = true),
                uiNode(3, text = "Dune.720p.HEVC.mkv 950 MB", bounds = Rect(40, 420, 1000, 580)),
                uiNode(4, text = "Message", className = "android.widget.EditText", bounds = Rect(40, 1800, 900, 1920), editable = true)
            )
        )
        assertEquals(3, TelegramTo1DmSkill.findTargetFileNode(snapMatch, "Dune 720p", "720p")?.id)
        assertEquals(1, TelegramTo1DmSkill.extractSelectionCount(snapMatch))
    }

    @Test
    fun findForwardSheetSendNodeLocatesByLabelResIdAndBounds() {
        val byLabel = UiSnapshot(
            nodes = listOf(
                uiNode(1, text = "Forward to AdvanceLinkRobot", bounds = Rect(40, 900, 900, 1000)),
                uiNode(2, desc = "Send", bounds = Rect(920, 1780, 1040, 1900), clickable = true)
            )
        )
        assertEquals(2, TelegramTo1DmSkill.findForwardSheetSendNode(byLabel)?.id)

        val byResId = UiSnapshot(
            nodes = listOf(
                uiNode(1, text = "Forward to...", bounds = Rect(40, 900, 900, 1000)),
                uiNode(2, viewId = "org.telegram.messenger:id/send_button", bounds = Rect(920, 1780, 1040, 1900), clickable = true)
            )
        )
        assertEquals(2, TelegramTo1DmSkill.findForwardSheetSendNode(byResId)?.id)

        val byBounds = UiSnapshot(
            nodes = listOf(
                uiNode(1, text = "Write a comment...", bounds = Rect(40, 1780, 820, 1900), editable = true),
                uiNode(2, bounds = Rect(880, 1780, 1040, 1900), clickable = true)
            )
        )
        assertEquals(2, TelegramTo1DmSkill.findForwardSheetSendNode(byBounds)?.id)
        assertNotNull(TelegramTo1DmSkill.fallbackSendPoint(byBounds))
    }

    @Test
    fun botStartGateAndBaselineCorrelatedLinkIgnoreOldUrls() {
        val startSnap = UiSnapshot(
            nodes = listOf(
                uiNode(1, text = "AdvanceLinkRobot", bounds = Rect(40, 40, 600, 120)),
                uiNode(2, text = "START", bounds = Rect(200, 1750, 880, 1890), clickable = true)
            )
        )
        assertFalse(TelegramTo1DmSkill.hasComposerInput(startSnap))
        assertEquals(2, TelegramTo1DmSkill.findBotStartButton(startSnap)?.id)

        val baselineSnap = UiSnapshot(
            nodes = listOf(
                uiNode(1, text = "Old link: https://old.example.org/prev.mkv", bounds = Rect(40, 400, 1000, 520))
            )
        )
        val baseline = TelegramTo1DmSkill.snapshotLinkBotBaseline(baselineSnap)
        val sentAt = 10_000L

        // Unchanged screen must return null (never reuse old link).
        assertNull(TelegramTo1DmSkill.extractNewDirectLink(baselineSnap, baseline, sentAt, nowMs = sentAt + 1_000L))
        // Before forwardSentAtMs must return null.
        val newSnap = UiSnapshot(
            nodes = listOf(
                uiNode(1, text = "Old link: https://old.example.org/prev.mkv", bounds = Rect(40, 400, 1000, 520)),
                uiNode(2, text = "Share: https://t.me/AdvanceLinkRobot?start=1", bounds = Rect(40, 600, 1000, 700)),
                uiNode(3, text = "Download: https://cdn.example.org/dune_720p.mkv", bounds = Rect(40, 760, 1000, 880))
            )
        )
        assertNull(TelegramTo1DmSkill.extractNewDirectLink(newSnap, baseline, sentAt, nowMs = sentAt - 500L))
        assertEquals(
            "https://cdn.example.org/dune_720p.mkv",
            TelegramTo1DmSkill.extractNewDirectLink(newSnap, baseline, sentAt, nowMs = sentAt + 2_000L)
        )
    }
}
