package com.kairos.agent

import android.content.Context
import android.media.session.PlaybackState
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.core.BackupBundleCodec
import com.kairos.agent.media.MediaSessionObserver
import com.kairos.agent.skills.NotificationTriageEngine
import com.kairos.agent.skills.NotificationTriageRuleConfig
import com.kairos.agent.skills.PersonalMovieProtocol
import com.kairos.agent.skills.PlaybackObservationState
import com.kairos.agent.skills.TriagedPriority
import com.kairos.agent.tasks.TaskPriority
import com.kairos.agent.tasks.TaskRepository
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage3MediaAndNotificationTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(NotificationTriageEngine.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("kairos_personal_movie_protocol", Context.MODE_PRIVATE)
            .edit().clear().commit()
        NotificationTriageEngine.invalidateCache()
        PersonalMovieProtocol.invalidateCache()
        MediaSessionObserver.resetForTests()
    }

    @After
    fun tearDown() {
        NotificationTriageEngine.invalidateCache()
        PersonalMovieProtocol.invalidateCache()
        MediaSessionObserver.resetForTests()
    }

    @Test
    fun mediaSessionMappingHandlesLifecycleAndEdgeCases() {
        val twoHours = 2L * 60L * 60L * 1000L

        assertEquals(
            PlaybackObservationState.PLAYING,
            MediaSessionObserver.mapPlaybackStateToObservation(
                playbackState = PlaybackState.STATE_PLAYING,
                positionMs = 10_000L,
                durationMs = twoHours,
                hadActivePlayback = false
            )
        )
        assertEquals(
            PlaybackObservationState.PAUSED,
            MediaSessionObserver.mapPlaybackStateToObservation(
                playbackState = PlaybackState.STATE_PAUSED,
                positionMs = 600_000L,
                durationMs = twoHours,
                hadActivePlayback = true
            )
        )
        assertEquals(
            PlaybackObservationState.BUFFERING,
            MediaSessionObserver.mapPlaybackStateToObservation(
                playbackState = PlaybackState.STATE_BUFFERING,
                positionMs = 600_000L,
                durationMs = twoHours,
                hadActivePlayback = true
            )
        )
        assertEquals(
            PlaybackObservationState.COMPLETED,
            MediaSessionObserver.mapPlaybackStateToObservation(
                playbackState = PlaybackState.STATE_STOPPED,
                positionMs = twoHours - 10_000L,
                durationMs = twoHours,
                hadActivePlayback = true
            )
        )
        assertEquals(
            PlaybackObservationState.CLOSED_UNEXPECTEDLY,
            MediaSessionObserver.mapPlaybackStateToObservation(
                playbackState = PlaybackState.STATE_STOPPED,
                positionMs = 15L * 60L * 1000L,
                durationMs = twoHours,
                hadActivePlayback = true
            )
        )
        assertEquals(
            PlaybackObservationState.IDLE,
            MediaSessionObserver.mapPlaybackStateToObservation(
                playbackState = PlaybackState.STATE_NONE,
                positionMs = 0L,
                durationMs = 0L,
                hadActivePlayback = false
            )
        )
    }

    @Test
    fun mediaSessionObserverFiltersAllowedPlayersAndDrivesMovieProtocolLifecycle() {
        val nowMs = 1_735_000_000_000L
        val todayKey = PersonalMovieProtocol.dateKey(nowMs)
        val movieLen = 90L * 60L * 1000L

        val confirmed = PersonalMovieProtocol.confirmForDate(
            context = context,
            targetDateKey = todayKey,
            selectedDownloadDomain = "example-movies.test",
            selectedDownloaderPackage = "idm.internet.download.manager",
            vlcPackage = PersonalMovieProtocol.DEFAULT_VLC_PACKAGE
        )
        assertTrue(confirmed.second, confirmed.first)

        assertTrue(MediaSessionObserver.shouldObservePackage(context, PersonalMovieProtocol.DEFAULT_VLC_PACKAGE))
        assertFalse(MediaSessionObserver.shouldObservePackage(context, "com.netflix.mediaclient"))
        assertFalse(MediaSessionObserver.shouldObservePackage(context, "idm.internet.download.manager"))

        // Playing mid-movie keeps grants active.
        val playObs = MediaSessionObserver.forwardObservation(
            context = context,
            packageName = PersonalMovieProtocol.DEFAULT_VLC_PACKAGE,
            title = "Interstellar",
            playbackState = PlaybackState.STATE_PLAYING,
            positionMs = 5L * 60L * 1000L,
            durationMs = movieLen,
            nowMs = nowMs
        )
        assertEquals(PlaybackObservationState.PLAYING, playObs)
        assertTrue(PersonalMovieProtocol.load(context).hasActiveGrant(todayKey))

        // Pausing does NOT consume allowance.
        val pauseObs = MediaSessionObserver.forwardObservation(
            context = context,
            packageName = PersonalMovieProtocol.DEFAULT_VLC_PACKAGE,
            title = "Interstellar",
            playbackState = PlaybackState.STATE_PAUSED,
            positionMs = 20L * 60L * 1000L,
            durationMs = movieLen,
            nowMs = nowMs + 60_000L
        )
        assertEquals(PlaybackObservationState.PAUSED, pauseObs)
        assertTrue(PersonalMovieProtocol.load(context).hasActiveGrant(todayKey))

        // Reaching near end and stopping completes the movie & revokes all 3 grants.
        val endObs = MediaSessionObserver.forwardObservation(
            context = context,
            packageName = PersonalMovieProtocol.DEFAULT_VLC_PACKAGE,
            title = "Interstellar",
            playbackState = PlaybackState.STATE_STOPPED,
            positionMs = movieLen - 5_000L,
            durationMs = movieLen,
            nowMs = nowMs + 120_000L
        )
        assertEquals(PlaybackObservationState.COMPLETED, endObs)
        val after = PersonalMovieProtocol.load(context)
        assertFalse(after.hasActiveGrant(todayKey))
        assertTrue(after.dailyAllowanceConsumed)
        assertFalse(after.downloadWebsiteAllowed)
        assertFalse(after.downloadManagerAllowed)
        assertFalse(after.vlcPlaybackAllowed)
    }

    @Test
    fun notificationTriagePersistsAcrossCacheResetAndRespectsRules() {
        NotificationTriageEngine.updateConfig(
            context,
            NotificationTriageRuleConfig(
                enabled = true,
                deferSocial = true,
                deferPromotions = true,
                autoSummarize = true
            )
        )

        // Exempt apps & urgent keywords pass through.
        assertFalse(
            NotificationTriageEngine.shouldDefer(
                context = context,
                packageName = "com.whatsapp",
                isFocusActive = true,
                title = "Mom",
                text = "Call me"
            )
        )
        assertFalse(
            NotificationTriageEngine.shouldDefer(
                context = context,
                packageName = "com.google.android.deskclock",
                isFocusActive = true,
                title = "Alarm",
                text = "Study break"
            )
        )
        assertFalse(
            NotificationTriageEngine.shouldDefer(
                context = context,
                packageName = "com.google.android.gm",
                isFocusActive = true,
                title = "Your OTP code",
                text = "123456",
                appLabel = "Gmail"
            )
        )

        // Social & regular items are deferred and persisted.
        assertTrue(
            NotificationTriageEngine.shouldDefer(
                context = context,
                packageName = "com.instagram.android",
                isFocusActive = true,
                nowMs = 1_700_000_001_000L,
                title = "New reel",
                text = "Trending video",
                appLabel = "Instagram"
            )
        )
        assertTrue(
            NotificationTriageEngine.shouldDefer(
                context = context,
                packageName = "com.google.android.gm",
                isFocusActive = true,
                nowMs = 1_700_000_002_000L,
                title = "Lab feedback posted",
                text = "Please review section 2",
                appLabel = "Gmail"
            )
        )

        // Turning off deferSocial allows Instagram through immediately.
        NotificationTriageEngine.updateConfig(
            context,
            NotificationTriageEngine.config.value.copy(deferSocial = false)
        )
        assertFalse(
            NotificationTriageEngine.shouldDefer(
                context = context,
                packageName = "com.instagram.android",
                isFocusActive = true,
                title = "Story reply",
                text = "Check this out",
                appLabel = "Instagram"
            )
        )

        // Simulate process restart.
        NotificationTriageEngine.invalidateCache()
        assertTrue(NotificationTriageEngine.digest.value.isEmpty())
        NotificationTriageEngine.load(context)

        assertFalse(NotificationTriageEngine.config.value.deferSocial)
        assertEquals(2, NotificationTriageEngine.digest.value.size)
        val summary = NotificationTriageEngine.buildDigestSummary()
        assertTrue(summary.contains("2 held"))
        assertTrue(summary.contains("Gmail (1)"))
        assertTrue(summary.contains("Instagram (1)"))
    }

    @Test
    fun convertToReminderCreatesRealTaskWithoutDuplicates() {
        NotificationTriageEngine.shouldDefer(
            context = context,
            packageName = "com.google.android.gm",
            isFocusActive = true,
            nowMs = 1_700_000_010_000L,
            title = "Physics lab report",
            text = "Upload PDF before Friday",
            appLabel = "Gmail"
        )
        val item = NotificationTriageEngine.digest.value.first()
        assertEquals(TriagedPriority.NORMAL, item.priority)

        val firstTask = NotificationTriageEngine.convertToReminder(context, item, nowMs = 1_700_000_020_000L)
        assertTrue(firstTask.title.contains("Physics lab report"))
        assertEquals(TaskPriority.MEDIUM, firstTask.priority)

        val repo = TaskRepository.getInstance(context)
        assertNotNull(repo.tasks.value.firstOrNull { it.id == firstTask.id })

        // Second call returns existing task instead of creating a duplicate.
        val reloadedItem = NotificationTriageEngine.digest.value.first()
        val secondTask = NotificationTriageEngine.convertToReminder(context, reloadedItem, nowMs = 1_700_000_030_000L)
        assertEquals(firstTask.id, secondTask.id)
        assertEquals(firstTask.id, reloadedItem.convertedToTaskId)
    }

    @Test
    fun backupBundleCodecRoundTripsNotificationTriage() {
        NotificationTriageEngine.updateConfig(
            context,
            NotificationTriageRuleConfig(
                enabled = true,
                deferSocial = false,
                deferPromotions = true,
                autoSummarize = true
            )
        )
        NotificationTriageEngine.shouldDefer(
            context = context,
            packageName = "com.slack.android",
            isFocusActive = true,
            nowMs = 1_700_000_050_000L,
            title = "Project sync",
            text = "Moved to 4pm",
            appLabel = "Slack"
        )

        val exported = BackupBundleCodec.enrichBackup(context, JSONObject())
        assertTrue(exported.has("notification_triage"))

        // Clear local state and restore from backup JSON.
        context.getSharedPreferences(NotificationTriageEngine.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        NotificationTriageEngine.invalidateCache()

        val summary = BackupBundleCodec.restoreExtensions(context, exported)
        assertTrue("notification triage" in summary.sectionsRestored)

        NotificationTriageEngine.invalidateCache()
        NotificationTriageEngine.load(context)
        assertFalse(NotificationTriageEngine.config.value.deferSocial)
        assertEquals(1, NotificationTriageEngine.digest.value.size)
        assertEquals("Project sync", NotificationTriageEngine.digest.value.first().title)
    }
}
