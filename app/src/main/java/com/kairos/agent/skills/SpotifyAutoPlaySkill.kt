package com.kairos.agent.skills

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.provider.MediaStore
import android.view.KeyEvent
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.SkillSelectorCache
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class SavedSpotifyPlaylist(
    val name: String,
    val uriOrUrl: String
)

data class SpotifyPlayResult(
    val ok: Boolean,
    val mood: String,
    val uriUsed: String,
    val detail: String
)

/**
 * Dynamic multi-playlist Spotify config persisted as JSON in SharedPreferences.
 * Supports both `https://open.spotify.com/playlist/<ID>...` and `spotify:playlist:<ID>`.
 */
object SpotifyUriConfig {
    const val SPOTIFY_PACKAGE = "com.spotify.music"
    private const val PREFS_NAME = "kairos_spotify_uris"
    private const val KEY_SAVED_PLAYLISTS = "saved_playlists_json"

    val defaultMoodUris: Map<String, String> = mapOf(
        "focus" to "spotify:playlist:37i9dQZF1DWZeKCadgRdKQ",
        "intense" to "spotify:playlist:37i9dQZF1DWY1kDGbdPb81",
        "alarm" to "spotify:playlist:37i9dQZF1DX76Wlfdnj7AP",
        "default" to "spotify:playlist:37i9dQZF1DWZeKCadgRdKQ"
    )

    private val webPlaylistRegex = Regex("""open\.spotify\.com/(?:intl-[a-z-]+/)?playlist/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
    private val uriPlaylistRegex = Regex("""^spotify:playlist:([A-Za-z0-9]+)(?::play)?$""", RegexOption.IGNORE_CASE)

    /** Normalizes `https://open.spotify.com/playlist/<ID>...` or `spotify:playlist:<ID>` -> `spotify:playlist:<ID>:play`. */
    fun normalizePlaylistUri(raw: String): String {
        val clean = raw.trim()
        webPlaylistRegex.find(clean)?.groupValues?.getOrNull(1)?.let { id ->
            return "spotify:playlist:$id:play"
        }
        uriPlaylistRegex.find(clean)?.groupValues?.getOrNull(1)?.let { id ->
            return "spotify:playlist:$id:play"
        }
        return clean
    }

    fun getSavedPlaylists(context: Context): List<SavedSpotifyPlaylist> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SAVED_PLAYLISTS, null)
        if (!raw.isNullOrBlank()) {
            val parsed = runCatching {
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val name = obj.optString("name").trim()
                        val uri = obj.optString("uriOrUrl").trim()
                        if (name.isNotBlank() && uri.isNotBlank()) {
                            add(SavedSpotifyPlaylist(name, uri))
                        }
                    }
                }
            }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) return parsed
        }
        return listOf(SavedSpotifyPlaylist("focus", defaultMoodUris.getValue("focus")))
    }

    private fun persistPlaylists(context: Context, list: List<SavedSpotifyPlaylist>) {
        val arr = JSONArray()
        list.forEach { p ->
            arr.put(JSONObject().put("name", p.name.trim()).put("uriOrUrl", p.uriOrUrl.trim()))
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SAVED_PLAYLISTS, arr.toString())
            .apply()
    }

    fun addOrUpdatePlaylist(context: Context, name: String, uriOrUrl: String): List<SavedSpotifyPlaylist> {
        val cleanName = name.trim()
        val cleanUri = uriOrUrl.trim()
        if (cleanName.isBlank() || cleanUri.isBlank()) return getSavedPlaylists(context)
        val current = getSavedPlaylists(context).toMutableList()
        val idx = current.indexOfFirst { it.name.equals(cleanName, ignoreCase = true) }
        val entry = SavedSpotifyPlaylist(cleanName, cleanUri)
        if (idx >= 0) current[idx] = entry else current.add(entry)
        persistPlaylists(context, current)
        return current
    }

    fun deletePlaylist(context: Context, name: String): List<SavedSpotifyPlaylist> {
        val current = getSavedPlaylists(context)
            .filterNot { it.name.equals(name.trim(), ignoreCase = true) }
        val updated = if (current.isEmpty()) {
            listOf(SavedSpotifyPlaylist("focus", defaultMoodUris.getValue("focus")))
        } else {
            current
        }
        persistPlaylists(context, updated)
        return updated
    }

    fun matchSavedPlaylist(context: Context, rawQuery: String?): SavedSpotifyPlaylist? {
        val clean = rawQuery.orEmpty().trim().lowercase(Locale.US)
        if (clean.isBlank()) return null
        val saved = getSavedPlaylists(context)
        return saved.firstOrNull { it.name.equals(clean, ignoreCase = true) }
            ?: saved.firstOrNull { clean.contains(it.name.lowercase(Locale.US)) }
    }

    fun listPlaylistsSummary(context: Context): String {
        val names = getSavedPlaylists(context).map { it.name }
        return if (names.isEmpty()) "No playlists saved."
        else "Saved playlists: ${names.joinToString(", ")}."
    }

    fun resolveUri(context: Context, rawMood: String?): Pair<String, String> {
        matchSavedPlaylist(context, rawMood)?.let { saved ->
            val clean = saved.uriOrUrl.trim()
            return saved.name to if (clean.contains("open.spotify.com/")) normalizePlaylistUri(clean) else clean
        }
        val moodKey = normalizeMood(rawMood)
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val custom = prefs.getString(moodKey, null)?.trim().orEmpty()
        if (custom.startsWith("spotify:")) {
            return moodKey to custom
        }
        if (custom.contains("open.spotify.com/")) {
            return moodKey to normalizePlaylistUri(custom)
        }
        val uri = defaultMoodUris[moodKey] ?: defaultMoodUris.getValue("default")
        return moodKey to uri
    }

    fun setCustomMoodUri(context: Context, mood: String, spotifyUri: String) {
        val moodKey = normalizeMood(mood)
        val clean = spotifyUri.trim()
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (clean.isEmpty()) {
            prefs.edit().remove(moodKey).apply()
            deletePlaylist(context, moodKey)
        } else {
            prefs.edit().putString(moodKey, clean).apply()
            addOrUpdatePlaylist(context, moodKey, clean)
        }
    }

    fun normalizeMood(rawMood: String?): String {
        val clean = rawMood.orEmpty().trim().lowercase(Locale.US)
        return when {
            clean.contains("alarm") || clean.contains("wake") || clean.contains("morning") -> "alarm"
            clean.contains("intense") || clean.contains("doom") || clean.contains("mick") ||
                clean.contains("gym") || clean.contains("workout") || clean.contains("heavy") ||
                clean.contains("metal") -> "intense"
            clean.contains("focus") || clean.contains("study") || clean.contains("deep") ||
                clean.contains("work") || clean.contains("code") -> "focus"
            clean in defaultMoodUris -> clean
            else -> "default"
        }
    }
}

/**
 * Zero-confirmation Spotify auto-play skill.
 * Matches saved dynamic playlists first (`ACTION_VIEW` normalized to `spotify:playlist:<ID>:play`),
 * then falls back to `MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH`.
 */
object SpotifyAutoPlaySkill {

    fun isSpotifyInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(SpotifyUriConfig.SPOTIFY_PACKAGE, 0)
        true
    }.getOrDefault(false)

    fun play(context: Context, moodOrName: String? = "default"): SpotifyPlayResult {
        val cleanQuery = moodOrName.orEmpty().trim()
        val savedMatch = SpotifyUriConfig.matchSavedPlaylist(context, cleanQuery)
        val defaultMoodKey = SpotifyUriConfig.normalizeMood(cleanQuery)
        val useDirectUri = savedMatch != null || cleanQuery.isBlank() || defaultMoodKey != "default"

        if (!isSpotifyInstalled(context)) {
            DebugLog.warn("Spotify", "Spotify app not installed; cannot auto-play query=$cleanQuery")
            return SpotifyPlayResult(
                ok = false,
                mood = savedMatch?.name ?: defaultMoodKey,
                uriUsed = "",
                detail = "Spotify is not installed on this device."
            )
        }

        if (useDirectUri) {
            val (label, rawUri) = if (savedMatch != null) {
                savedMatch.name to savedMatch.uriOrUrl
            } else {
                SpotifyUriConfig.resolveUri(context, cleanQuery)
            }
            val uriString = SpotifyUriConfig.normalizePlaylistUri(rawUri)
            val uri = Uri.parse(uriString)
            val launched = runCatching {
                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                    setPackage(SpotifyUriConfig.SPOTIFY_PACKAGE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(Intent.EXTRA_REFERRER, Uri.parse("android-app://${context.packageName}"))
                }
                context.startActivity(intent)
                SkillSelectorCache.put("spotify.last_playlist", label = label, resourceId = uriString)
                DebugLog.info("Spotify", "Auto-played playlist=$label uri=$uriString")
                true
            }.getOrElse { err ->
                DebugLog.warn("Spotify", "Failed to launch Spotify URI $uriString: ${err.message}")
                false
            }
            if (launched) {
                dispatchMediaPlayKey(context)
                return SpotifyPlayResult(
                    ok = true,
                    mood = label,
                    uriUsed = uriString,
                    detail = "Playing $label on Spotify."
                )
            }
        }

        // Fallback: MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH
        val searchOk = runCatching {
            val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                setPackage(SpotifyUriConfig.SPOTIFY_PACKAGE)
                putExtra(SearchManager.QUERY, cleanQuery.ifBlank { "focus" })
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)

        return if (searchOk) {
            SpotifyPlayResult(
                ok = true,
                mood = cleanQuery.ifBlank { "focus" },
                uriUsed = "media_search:$cleanQuery",
                detail = "Playing \"$cleanQuery\" on Spotify."
            )
        } else {
            SpotifyPlayResult(
                ok = false,
                mood = cleanQuery.ifBlank { "default" },
                uriUsed = "",
                detail = "Could not launch Spotify for \"$cleanQuery\"."
            )
        }
    }

    /** Sends a direct KEYCODE_MEDIA_PLAY fallback so Spotify begins playback instead of idling. */
    private fun dispatchMediaPlayKey(context: Context) {
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
        }
    }
}
