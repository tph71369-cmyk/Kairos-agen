package com.kairos.agent.skills

import android.content.Context
import com.kairos.agent.core.DebugLog
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class MoviePermissionType {
    DOWNLOAD_WEBSITE,
    DOWNLOAD_MANAGER_APP,
    VLC_PLAYBACK
}

enum class PlaybackObservationState {
    IDLE,
    LAUNCHED_ONLY,
    PLAYING,
    PAUSED,
    BUFFERING,
    COMPLETED,
    CLOSED_UNEXPECTEDLY
}

data class PersonalMovieState(
    val confirmedForDate: String = "",
    val selectedDownloadDomain: String = "",
    val selectedDownloaderPackage: String = "",
    val vlcPackage: String = PersonalMovieProtocol.DEFAULT_VLC_PACKAGE,
    val downloadWebsiteAllowed: Boolean = false,
    val downloadManagerAllowed: Boolean = false,
    val vlcPlaybackAllowed: Boolean = false,
    val dailyAllowanceConsumed: Boolean = false,
    val consumedDate: String = "",
    val playbackState: PlaybackObservationState = PlaybackObservationState.IDLE,
    val playbackStartedAtMs: Long = 0L,
    val cumulativePlayMs: Long = 0L,
    val expectedDurationMs: Long = 0L,
    val lastObservedAtMs: Long = 0L,
    val lastStatusNote: String = "No movie session planned.",
    val additionalAllowedPackages: Set<String> = emptySet()
) {
    fun hasActiveGrant(todayKey: String): Boolean =
        confirmedForDate == todayKey && !dailyAllowanceConsumed &&
            (downloadWebsiteAllowed || downloadManagerAllowed || vlcPlaybackAllowed)

    fun allAllowedPackages(): List<String> {
        val out = LinkedHashSet<String>()
        selectedDownloaderPackage.trim().lowercase(Locale.US).takeIf { it.isNotEmpty() }?.let { out.add(it) }
        vlcPackage.trim().lowercase(Locale.US).takeIf { it.isNotEmpty() }?.let { out.add(it) }
        additionalAllowedPackages.forEach { raw ->
            raw.trim().lowercase(Locale.US).takeIf { it.isNotEmpty() }?.let { out.add(it) }
        }
        return out.toList()
    }
}

/**
 * Personal Movie Protocol (NO streaming services Netflix/Prime/Disney+/Hotstar auto-allowed).
 *
 * Rules:
 * 1. Only a previous-night explicit confirmation during Tomorrow Setup grants 1 session for target date.
 * 2. Grants 3 INDEPENDENT permissions:
 *    - (A) explicitly selected movie-download domain
 *    - (B) explicitly selected download-manager package
 *    - (C) VLC playback package (`org.videolan.vlc`)
 * 3. Launching VLC != completion; pause/buffering != completion. Completion requires real playback
 *    evidence (MediaSession / notification metadata / accessibility / duration fallback).
 * 4. Upon completion, ALL 3 permissions are revoked and the daily allowance is consumed permanently
 *    for that date across app restarts.
 */
object PersonalMovieProtocol {
    const val DEFAULT_VLC_PACKAGE = "org.videolan.vlc"
    private const val PREFS_NAME = "kairos_personal_movie_protocol"
    private const val KEY_STATE_JSON = "movie_state_v1"

    // Explicitly blocked streaming services — NEVER auto-allowed by this protocol
    val FORBIDDEN_STREAMING_PACKAGES = setOf(
        "com.netflix.mediaclient",
        "com.amazon.avod.thirdpartyclient",
        "in.startv.hotstar",
        "com.disney.disneyplus",
        "com.jiocinema.jio",
        "com.sonyliv"
    )

    // Minimum observed playback duration fallback before unexpected-close timeout counts as ended
    private const val MIN_PLAYBACK_COMPLETE_MS = 20L * 60_000L
    private const val UNEXPECTED_CLOSE_GRACE_MS = 10L * 60_000L

    @Volatile private var cached: PersonalMovieState? = null

    fun dateKey(nowMs: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))

    fun load(context: Context): PersonalMovieState {
        cached?.let { return it }
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_STATE_JSON, null)
        val st = if (raw.isNullOrBlank()) PersonalMovieState()
        else runCatching { fromJson(JSONObject(raw)) }.getOrDefault(PersonalMovieState())
        cached = st
        return st
    }

    private fun save(context: Context, state: PersonalMovieState) {
        cached = state
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STATE_JSON, toJson(state).toString())
            .apply()
        // Sync live temporary movie domain to StudyDnsFirewallService snapshot
        val tempAllow = if (state.hasActiveGrant(dateKey()) && state.downloadWebsiteAllowed && state.selectedDownloadDomain.isNotBlank()) {
            setOf(state.selectedDownloadDomain)
        } else emptySet()
        StudyDnsFirewallService.applyPolicySnapshot(WebsitePolicyStore.load(context), tempAllow)
    }

    fun invalidateCache() {
        cached = null
    }

    /** Called during previous-night Tomorrow Setup with explicit user confirmation. */
    fun confirmForDate(
        context: Context,
        targetDateKey: String,
        selectedDownloadDomain: String,
        selectedDownloaderPackage: String,
        vlcPackage: String = DEFAULT_VLC_PACKAGE
    ): Pair<Boolean, String> {
        val normPkg = selectedDownloaderPackage.trim().lowercase(Locale.US)
        if (normPkg in FORBIDDEN_STREAMING_PACKAGES) {
            return false to "Streaming apps cannot be selected in Personal Movie Protocol. Choose a download manager package."
        }
        val normDomain = if (selectedDownloadDomain.isBlank()) "" else {
            WebsitePolicyStore.validateDomain(selectedDownloadDomain)
                ?: return false to "Enter a valid download website domain."
        }
        val cur = load(context)
        if (cur.dailyAllowanceConsumed && cur.consumedDate == targetDateKey) {
            return false to "Daily movie allowance is already consumed for $targetDateKey."
        }
        val next = PersonalMovieState(
            confirmedForDate = targetDateKey,
            selectedDownloadDomain = normDomain,
            selectedDownloaderPackage = normPkg,
            vlcPackage = vlcPackage.trim().lowercase(Locale.US).ifBlank { DEFAULT_VLC_PACKAGE },
            downloadWebsiteAllowed = normDomain.isNotBlank(),
            downloadManagerAllowed = normPkg.isNotBlank(),
            vlcPlaybackAllowed = true,
            dailyAllowanceConsumed = false,
            consumedDate = "",
            playbackState = PlaybackObservationState.IDLE,
            lastStatusNote = "Approved for $targetDateKey: independent site/downloader/VLC grants armed.",
            additionalAllowedPackages = cur.additionalAllowedPackages
        )
        save(context, next)
        DebugLog.info("MovieProtocol", next.lastStatusNote)
        return true to next.lastStatusNote
    }

    /**
     * Adds one or more apps selected from the installed-app picker.
     * Prevents duplicates, rejects forbidden streaming services, and preserves existing rules.
     */
    fun addAllowedPackages(
        context: Context,
        packages: Collection<String>
    ): Pair<Int, String> {
        val cur = load(context)
        val existing = cur.allAllowedPackages().toMutableSet()
        var nextDownloader = cur.selectedDownloaderPackage.trim().lowercase(Locale.US)
        var nextVlc = cur.vlcPackage.trim().lowercase(Locale.US)
        val nextExtras = cur.additionalAllowedPackages.map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }.toMutableSet()

        var added = 0
        var rejectedStreaming = 0
        var duplicates = 0
        for (raw in packages) {
            val pkg = raw.trim().lowercase(Locale.US)
            if (pkg.isEmpty()) continue
            if (pkg in FORBIDDEN_STREAMING_PACKAGES) {
                rejectedStreaming++
                continue
            }
            if (!existing.add(pkg)) {
                duplicates++
                continue
            }
            val category = AllowedAppCatalog.inferCategoryHint(pkg)
            when {
                category == "Media Player" && nextVlc.isBlank() -> nextVlc = pkg
                nextDownloader.isBlank() && category != "Media Player" -> nextDownloader = pkg
                else -> nextExtras.add(pkg)
            }
            added++
        }

        if (added > 0) {
            val note = "Added $added allowed app(s)." +
                if (rejectedStreaming > 0) " Skipped $rejectedStreaming blocked streaming app(s)." else ""
            save(
                context,
                cur.copy(
                    selectedDownloaderPackage = nextDownloader,
                    vlcPackage = nextVlc,
                    additionalAllowedPackages = nextExtras,
                    lastStatusNote = note
                )
            )
            return added to note
        }
        val msg = when {
            rejectedStreaming > 0 -> "Streaming apps cannot be added to Movie Allowance."
            duplicates > 0 -> "Selected app(s) are already in the allowed list."
            else -> "No apps selected."
        }
        return 0 to msg
    }

    /** Removes a package from the allowed list without touching unrelated rules or permissions. */
    fun removeAllowedPackage(context: Context, packageName: String): PersonalMovieState {
        val pkg = packageName.trim().lowercase(Locale.US)
        val cur = load(context)
        val nextDownloader = if (cur.selectedDownloaderPackage.trim().lowercase(Locale.US) == pkg) "" else cur.selectedDownloaderPackage
        val nextVlc = if (cur.vlcPackage.trim().lowercase(Locale.US) == pkg) "" else cur.vlcPackage
        val nextExtras = cur.additionalAllowedPackages.filterNot { it.trim().lowercase(Locale.US) == pkg }.toSet()
        val next = cur.copy(
            selectedDownloaderPackage = nextDownloader,
            vlcPackage = nextVlc,
            additionalAllowedPackages = nextExtras,
            lastStatusNote = "Removed $pkg from allowed apps."
        )
        save(context, next)
        return next
    }

    /** Toggle each of the 3 permissions independently without granting streaming services. */
    fun setIndependentPermission(
        context: Context,
        type: MoviePermissionType,
        allowed: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<Boolean, String> {
        val today = dateKey(nowMs)
        val cur = load(context)
        if (allowed && cur.dailyAllowanceConsumed && cur.consumedDate == today) {
            return false to "Allowance already consumed today."
        }
        if (allowed && cur.confirmedForDate != today) {
            return false to "Movie session requires explicit previous-night confirmation."
        }
        val next = when (type) {
            MoviePermissionType.DOWNLOAD_WEBSITE -> cur.copy(
                downloadWebsiteAllowed = allowed && cur.selectedDownloadDomain.isNotBlank()
            )
            MoviePermissionType.DOWNLOAD_MANAGER_APP -> cur.copy(
                downloadManagerAllowed = allowed && cur.selectedDownloaderPackage.isNotBlank() &&
                    cur.selectedDownloaderPackage !in FORBIDDEN_STREAMING_PACKAGES
            )
            MoviePermissionType.VLC_PLAYBACK -> cur.copy(vlcPlaybackAllowed = allowed)
        }
        save(context, next.copy(lastStatusNote = "Updated ${type.name} = $allowed"))
        return true to "Updated ${type.name} permission."
    }

    /** Active allowed download domain for VPN firewall snapshot (returns null when revoked/consumed). */
    fun activeAllowedDownloadDomain(context: Context, nowMs: Long = System.currentTimeMillis()): String? {
        val cur = load(context)
        val today = dateKey(nowMs)
        if (!cur.hasActiveGrant(today)) return null
        if (!cur.downloadWebsiteAllowed) return null
        return cur.selectedDownloadDomain.takeIf { it.isNotBlank() }
    }

    /** Returns true ONLY if the exact package is permitted by the active independent grants. */
    fun isPackageAllowedByMovieProtocol(
        context: Context,
        packageName: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val pkg = packageName.trim().lowercase(Locale.US)
        if (pkg in FORBIDDEN_STREAMING_PACKAGES) return false
        val cur = load(context)
        val today = dateKey(nowMs)
        if (!cur.hasActiveGrant(today)) return false
        return (cur.downloadManagerAllowed && cur.selectedDownloaderPackage == pkg) ||
            (cur.vlcPlaybackAllowed && cur.vlcPackage == pkg) ||
            ((cur.downloadManagerAllowed || cur.vlcPlaybackAllowed) && pkg in cur.additionalAllowedPackages)
    }

    /**
     * Records observed VLC playback transitions.
     * - LAUNCHED_ONLY, PAUSED, BUFFERING NEVER consume the session.
     * - COMPLETED immediately revokes ALL 3 permissions and consumes the daily allowance.
     */
    fun onPlaybackEvent(
        context: Context,
        event: PlaybackObservationState,
        positionMs: Long = 0L,
        durationMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis()
    ): PersonalMovieState {
        val cur = load(context)
        val today = dateKey(nowMs)
        if (!cur.hasActiveGrant(today)) return cur

        val effectiveDuration = if (durationMs > 0L) durationMs else cur.expectedDurationMs
        val deltaMs = if (cur.playbackState == PlaybackObservationState.PLAYING && cur.lastObservedAtMs > 0L) {
            (nowMs - cur.lastObservedAtMs).coerceIn(0L, 120_000L)
        } else 0L
        val nextCum = cur.cumulativePlayMs + deltaMs

        val reachedEndByMetadata = effectiveDuration > 60_000L && positionMs >= (effectiveDuration - 30_000L)
        val finalEvent = if (event == PlaybackObservationState.PLAYING && reachedEndByMetadata) {
            PlaybackObservationState.COMPLETED
        } else event

        return when (finalEvent) {
            PlaybackObservationState.COMPLETED -> {
                revokeAllAndConsume(context, today, "Movie finished — all 3 permissions revoked and daily allowance consumed.")
            }
            PlaybackObservationState.CLOSED_UNEXPECTEDLY -> {
                val closeState = cur.copy(
                    playbackState = PlaybackObservationState.CLOSED_UNEXPECTEDLY,
                    cumulativePlayMs = nextCum,
                    expectedDurationMs = effectiveDuration,
                    lastObservedAtMs = nowMs,
                    lastStatusNote = "VLC closed unexpectedly — keeping recovery window before finalizing."
                )
                save(context, closeState)
                closeState
            }
            PlaybackObservationState.PLAYING -> {
                val st = cur.copy(
                    playbackState = PlaybackObservationState.PLAYING,
                    playbackStartedAtMs = if (cur.playbackStartedAtMs == 0L) nowMs else cur.playbackStartedAtMs,
                    cumulativePlayMs = nextCum,
                    expectedDurationMs = effectiveDuration,
                    lastObservedAtMs = nowMs,
                    lastStatusNote = "Playback active (${nextCum / 60_000L}m watched)."
                )
                save(context, st)
                st
            }
            else -> {
                // LAUNCHED_ONLY, PAUSED, BUFFERING never consume allowance
                val st = cur.copy(
                    playbackState = finalEvent,
                    cumulativePlayMs = nextCum,
                    expectedDurationMs = effectiveDuration,
                    lastObservedAtMs = nowMs,
                    lastStatusNote = "Playback state: ${finalEvent.name} (grant still active)."
                )
                save(context, st)
                st
            }
        }
    }

    /** Safe recovery check: if VLC stayed unexpectedly closed past grace after real watching, revoke cleanly. */
    fun checkUnexpectedCloseRecovery(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val cur = load(context)
        val today = dateKey(nowMs)
        if (!cur.hasActiveGrant(today)) return false
        if (cur.playbackState == PlaybackObservationState.CLOSED_UNEXPECTEDLY &&
            cur.cumulativePlayMs >= MIN_PLAYBACK_COMPLETE_MS &&
            (nowMs - cur.lastObservedAtMs) >= UNEXPECTED_CLOSE_GRACE_MS
        ) {
            revokeAllAndConsume(context, today, "Recovered after unexpected close — permissions revoked.")
            return true
        }
        return false
    }

    fun revokeAllAndConsume(context: Context, targetDate: String = dateKey(), reason: String = "Revoked manually."): PersonalMovieState {
        val cur = load(context)
        val next = cur.copy(
            downloadWebsiteAllowed = false,
            downloadManagerAllowed = false,
            vlcPlaybackAllowed = false,
            dailyAllowanceConsumed = true,
            consumedDate = targetDate,
            playbackState = PlaybackObservationState.COMPLETED,
            lastStatusNote = reason
        )
        save(context, next)
        DebugLog.info("MovieProtocol", reason)
        return next
    }

    private fun toJson(s: PersonalMovieState): JSONObject = JSONObject().apply {
        put("confirmedForDate", s.confirmedForDate)
        put("selectedDownloadDomain", s.selectedDownloadDomain)
        put("selectedDownloaderPackage", s.selectedDownloaderPackage)
        put("vlcPackage", s.vlcPackage)
        put("downloadWebsiteAllowed", s.downloadWebsiteAllowed)
        put("downloadManagerAllowed", s.downloadManagerAllowed)
        put("vlcPlaybackAllowed", s.vlcPlaybackAllowed)
        put("dailyAllowanceConsumed", s.dailyAllowanceConsumed)
        put("consumedDate", s.consumedDate)
        put("playbackState", s.playbackState.name)
        put("playbackStartedAtMs", s.playbackStartedAtMs)
        put("cumulativePlayMs", s.cumulativePlayMs)
        put("expectedDurationMs", s.expectedDurationMs)
        put("lastObservedAtMs", s.lastObservedAtMs)
        put("lastStatusNote", s.lastStatusNote)
        put("additionalAllowedPackages", org.json.JSONArray().apply {
            s.additionalAllowedPackages.sorted().forEach { put(it) }
        })
    }

    private fun fromJson(o: JSONObject): PersonalMovieState {
        val extraArr = o.optJSONArray("additionalAllowedPackages")
        val extras = buildSet {
            if (extraArr != null) {
                for (i in 0 until extraArr.length()) {
                    val pkg = extraArr.optString(i).trim().lowercase(Locale.US)
                    if (pkg.isNotEmpty() && pkg !in FORBIDDEN_STREAMING_PACKAGES) add(pkg)
                }
            }
        }
        val parsedVlc = if (o.has("vlcPackage")) o.optString("vlcPackage", "") else DEFAULT_VLC_PACKAGE
        return PersonalMovieState(
            confirmedForDate = o.optString("confirmedForDate", ""),
            selectedDownloadDomain = o.optString("selectedDownloadDomain", ""),
            selectedDownloaderPackage = o.optString("selectedDownloaderPackage", ""),
            vlcPackage = parsedVlc,
            downloadWebsiteAllowed = o.optBoolean("downloadWebsiteAllowed", false),
            downloadManagerAllowed = o.optBoolean("downloadManagerAllowed", false),
            vlcPlaybackAllowed = o.optBoolean("vlcPlaybackAllowed", false),
            dailyAllowanceConsumed = o.optBoolean("dailyAllowanceConsumed", false),
            consumedDate = o.optString("consumedDate", ""),
            playbackState = runCatching {
                PlaybackObservationState.valueOf(o.optString("playbackState", PlaybackObservationState.IDLE.name))
            }.getOrDefault(PlaybackObservationState.IDLE),
            playbackStartedAtMs = o.optLong("playbackStartedAtMs", 0L),
            cumulativePlayMs = o.optLong("cumulativePlayMs", 0L),
            expectedDurationMs = o.optLong("expectedDurationMs", 0L),
            lastObservedAtMs = o.optLong("lastObservedAtMs", 0L),
            lastStatusNote = o.optString("lastStatusNote", "No movie session planned."),
            additionalAllowedPackages = extras
        )
    }
}
