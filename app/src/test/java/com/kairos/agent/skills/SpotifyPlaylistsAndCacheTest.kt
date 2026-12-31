package com.kairos.agent.skills

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.core.SkillSelectorCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SpotifyPlaylistsAndCacheTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("kairos_spotify_uris", Context.MODE_PRIVATE).edit().clear().commit()
        SkillSelectorCache.clear()
    }

    @Test
    fun normalizesWebUrlAndRawUriToPlayDeepLink() {
        assertEquals(
            "spotify:playlist:37i9dQZF1DWZeKCadgRdKQ:play",
            SpotifyUriConfig.normalizePlaylistUri("https://open.spotify.com/playlist/37i9dQZF1DWZeKCadgRdKQ?si=abc123")
        )
        assertEquals(
            "spotify:playlist:12345ABC:play",
            SpotifyUriConfig.normalizePlaylistUri("spotify:playlist:12345ABC")
        )
    }

    @Test
    fun savedPlaylistsCrudAndDefaultFocusPreset() {
        val defaults = SpotifyUriConfig.getSavedPlaylists(context)
        assertEquals(1, defaults.size)
        assertEquals("focus", defaults.first().name)

        SpotifyUriConfig.addOrUpdatePlaylist(context, "Gym", "https://open.spotify.com/playlist/GYM999?si=1")
        assertNotNull(SpotifyUriConfig.matchSavedPlaylist(context, "gym"))
        assertTrue(SpotifyUriConfig.listPlaylistsSummary(context).contains("Gym"))

        val afterDelete = SpotifyUriConfig.deletePlaylist(context, "Gym")
        assertEquals(1, afterDelete.size)
        assertEquals("focus", afterDelete.first().name)
    }

    @Test
    fun selectorCacheStoresAndRetrievesEntry() {
        SkillSelectorCache.put("telegram.forward_control", label = "Forward", boundsLeft = 10, boundsTop = 20, boundsRight = 90, boundsBottom = 80)
        val cached = SkillSelectorCache.get("telegram.forward_control")
        assertNotNull(cached)
        assertEquals("Forward", cached?.label)
        assertEquals(10, cached?.boundsLeft)
    }
}
