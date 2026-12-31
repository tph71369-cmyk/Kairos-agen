package com.kairos.agent.media

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import com.kairos.agent.core.DebugLog
import com.kairos.agent.skills.PersonalMovieProtocol
import com.kairos.agent.skills.PersonalMovieState
import com.kairos.agent.skills.PlaybackObservationState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

data class MediaSessionSnapshot(
    val attached: Boolean = false,
    val activePackage: String = "",
    val title: String = "",
    val playbackState: PlaybackObservationState = PlaybackObservationState.IDLE,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val lastUpdatedMs: Long = 0L,
    val lastError: String = ""
)

/**
 * Observes real Android MediaSession playback transitions from the existing
 * NotificationHub (NotificationListenerService) — NO duplicate service.
 *
 * Feeds VLC and explicitly allowed media player events into
 * [PersonalMovieProtocol.onPlaybackEvent]. Streaming services in
 * [PersonalMovieProtocol.FORBIDDEN_STREAMING_PACKAGES] are always excluded.
 */
object MediaSessionObserver {
    const val END_THRESHOLD_MS = 30_000L
    const val MIN_MOVIE_DURATION_MS = 60_000L

    private data class TrackedController(
        val controller: MediaController,
        val callback: MediaController.Callback
    )

    private val _snapshot = MutableStateFlow(MediaSessionSnapshot())
    val snapshot: StateFlow<MediaSessionSnapshot> = _snapshot.asStateFlow()

    private val tracked = LinkedHashMap<MediaSession.Token, TrackedController>()
    private val hadActivePlaybackByPkg = HashMap<String, Boolean>()
    private var manager: MediaSessionManager? = null
    private var listener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    private var listenerContext: Context? = null

    fun isAllowedMediaPackage(state: PersonalMovieState, packageName: String): Boolean {
        val pkg = packageName.trim().lowercase(Locale.US)
        if (pkg.isEmpty()) return false
        if (pkg in PersonalMovieProtocol.FORBIDDEN_STREAMING_PACKAGES) return false
        val vlc = state.vlcPackage.trim().lowercase(Locale.US)
        if (vlc.isNotEmpty() && pkg == vlc) return true
        val downloader = state.selectedDownloaderPackage.trim().lowercase(Locale.US)
        if (pkg == downloader) return false
        return state.additionalAllowedPackages.any { it.trim().lowercase(Locale.US) == pkg }
    }

    fun shouldObservePackage(context: Context, packageName: String): Boolean =
        isAllowedMediaPackage(PersonalMovieProtocol.load(context), packageName)

    /**
     * Pure playback state mapping helper so lifecycle edge cases can be verified
     * deterministically in JVM/Robolectric unit tests without a live MediaSession.
     */
    fun mapPlaybackStateToObservation(
        playbackState: Int,
        positionMs: Long,
        durationMs: Long,
        hadActivePlayback: Boolean
    ): PlaybackObservationState {
        val reachedEnd = durationMs > MIN_MOVIE_DURATION_MS &&
            positionMs >= (durationMs - END_THRESHOLD_MS)

        return when (playbackState) {
            PlaybackState.STATE_PLAYING ->
                if (reachedEnd) PlaybackObservationState.COMPLETED else PlaybackObservationState.PLAYING

            PlaybackState.STATE_PAUSED -> PlaybackObservationState.PAUSED

            PlaybackState.STATE_BUFFERING,
            PlaybackState.STATE_CONNECTING,
            PlaybackState.STATE_FAST_FORWARDING,
            PlaybackState.STATE_REWINDING,
            PlaybackState.STATE_SKIPPING_TO_NEXT,
            PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
            PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> PlaybackObservationState.BUFFERING

            PlaybackState.STATE_STOPPED,
            PlaybackState.STATE_NONE,
            PlaybackState.STATE_ERROR -> when {
                reachedEnd && hadActivePlayback -> PlaybackObservationState.COMPLETED
                hadActivePlayback -> PlaybackObservationState.CLOSED_UNEXPECTEDLY
                else -> PlaybackObservationState.IDLE
            }

            else -> PlaybackObservationState.IDLE
        }
    }

    fun forwardObservation(
        context: Context,
        packageName: String,
        title: String,
        playbackState: Int,
        positionMs: Long,
        durationMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): PlaybackObservationState {
        val pkg = packageName.trim().lowercase(Locale.US)
        if (!shouldObservePackage(context, pkg)) {
            return PlaybackObservationState.IDLE
        }
        val hadPlayback = hadActivePlaybackByPkg[pkg] == true
        val observation = mapPlaybackStateToObservation(
            playbackState = playbackState,
            positionMs = positionMs.coerceAtLeast(0L),
            durationMs = durationMs.coerceAtLeast(0L),
            hadActivePlayback = hadPlayback
        )

        when (observation) {
            PlaybackObservationState.PLAYING -> hadActivePlaybackByPkg[pkg] = true
            PlaybackObservationState.COMPLETED,
            PlaybackObservationState.CLOSED_UNEXPECTEDLY -> hadActivePlaybackByPkg.remove(pkg)
            else -> Unit
        }

        _snapshot.value = _snapshot.value.copy(
            activePackage = pkg,
            title = title.trim().take(120),
            playbackState = observation,
            positionMs = positionMs.coerceAtLeast(0L),
            durationMs = durationMs.coerceAtLeast(0L),
            lastUpdatedMs = nowMs,
            lastError = ""
        )

        if (observation != PlaybackObservationState.IDLE) {
            PersonalMovieProtocol.onPlaybackEvent(
                context = context,
                event = observation,
                positionMs = positionMs.coerceAtLeast(0L),
                durationMs = durationMs.coerceAtLeast(0L),
                nowMs = nowMs
            )
        }
        return observation
    }

    fun start(service: NotificationListenerService) {
        stop()
        val appCtx = service.applicationContext
        val component = ComponentName(service, service::class.java)
        val msm = service.getSystemService(MediaSessionManager::class.java)
        if (msm == null) {
            _snapshot.value = _snapshot.value.copy(
                attached = false,
                lastError = "MediaSessionManager unavailable on this device."
            )
            return
        }

        val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            syncControllers(appCtx, controllers.orEmpty())
        }

        runCatching {
            val handler = Handler(Looper.getMainLooper())
            msm.addOnActiveSessionsChangedListener(sessionsListener, component, handler)
            val current = msm.getActiveSessions(component)
            manager = msm
            listener = sessionsListener
            listenerContext = appCtx
            _snapshot.value = _snapshot.value.copy(attached = true, lastError = "")
            syncControllers(appCtx, current)
            DebugLog.info("MediaObs", "MediaSessionObserver attached (${current.size} active sessions)")
        }.onFailure { err ->
            val msg = if (err is SecurityException) {
                "Notification access required to observe active media sessions."
            } else {
                err.message ?: "Unable to attach media session observer."
            }
            _snapshot.value = _snapshot.value.copy(attached = false, lastError = msg)
            DebugLog.warn("MediaObs", "Attach failed: $msg")
        }
    }

    fun stop() {
        val msm = manager
        val l = listener
        if (msm != null && l != null) {
            runCatching { msm.removeOnActiveSessionsChangedListener(l) }
        }
        val toRelease = tracked.values.toList()
        tracked.clear()
        toRelease.forEach { tc ->
            runCatching { tc.controller.unregisterCallback(tc.callback) }
        }
        manager = null
        listener = null
        listenerContext = null
        _snapshot.value = _snapshot.value.copy(attached = false)
    }

    internal fun resetForTests() {
        stop()
        hadActivePlaybackByPkg.clear()
        _snapshot.value = MediaSessionSnapshot()
    }

    private fun syncControllers(context: Context, controllers: List<MediaController>) {
        val activeTokens = controllers.map { it.sessionToken }.toSet()

        // Detach controllers that disappeared; finalize unexpected close if one was actively playing.
        val iterator = tracked.entries.iterator()
        while (iterator.hasNext()) {
            val (token, tc) = iterator.next()
            if (token !in activeTokens) {
                runCatching { tc.controller.unregisterCallback(tc.callback) }
                val pkg = tc.controller.packageName.orEmpty().lowercase(Locale.US)
                if (hadActivePlaybackByPkg[pkg] == true) {
                    val ps = tc.controller.playbackState
                    val meta = tc.controller.metadata
                    forwardObservation(
                        context = context,
                        packageName = pkg,
                        title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
                        playbackState = PlaybackState.STATE_STOPPED,
                        positionMs = ps?.position ?: 0L,
                        durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                    )
                }
                iterator.remove()
            }
        }

        // Attach callbacks for newly active allowed media player sessions.
        controllers.forEach { controller ->
            val pkg = controller.packageName.orEmpty()
            if (!shouldObservePackage(context, pkg)) return@forEach
            val token = controller.sessionToken
            if (tracked.containsKey(token)) return@forEach

            val callback = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    handleControllerUpdate(context, controller, state, controller.metadata)
                }

                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    handleControllerUpdate(context, controller, controller.playbackState, metadata)
                }

                override fun onSessionDestroyed() {
                    val normPkg = controller.packageName.orEmpty().lowercase(Locale.US)
                    if (hadActivePlaybackByPkg[normPkg] == true) {
                        forwardObservation(
                            context = context,
                            packageName = normPkg,
                            title = controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
                            playbackState = PlaybackState.STATE_STOPPED,
                            positionMs = controller.playbackState?.position ?: 0L,
                            durationMs = controller.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                        )
                    }
                    tracked.remove(token)
                }
            }

            runCatching {
                controller.registerCallback(callback, Handler(Looper.getMainLooper()))
                tracked[token] = TrackedController(controller, callback)
                handleControllerUpdate(context, controller, controller.playbackState, controller.metadata)
            }.onFailure { err ->
                DebugLog.warn("MediaObs", "Callback register failed for $pkg: ${err.message}")
            }
        }
    }

    private fun handleControllerUpdate(
        context: Context,
        controller: MediaController,
        state: PlaybackState?,
        metadata: MediaMetadata?
    ) {
        val ps = state ?: return
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        forwardObservation(
            context = context,
            packageName = controller.packageName.orEmpty(),
            title = title,
            playbackState = ps.state,
            positionMs = ps.position,
            durationMs = durationMs
        )
    }
}
