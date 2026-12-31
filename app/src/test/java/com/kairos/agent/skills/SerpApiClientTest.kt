package com.kairos.agent.skills

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.core.ApiKeyProvider
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SerpApiClientTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ApiKeyProvider.clearSerpApiKey(context)
    }

    private fun fakeClient(code: Int, body: String, onUrl: (String) -> Unit = {}): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                onUrl(chain.request().url.toString())
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("mock")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

    @Test
    fun missingKeyReturnsSettingsPrompt() = runBlocking {
        var called = false
        val client = SerpApiClient(context, fakeClient(200, "{}") { called = true })
        val res = client.search(engine = "google", query = "test")
        assertFalse(res.ok)
        assertFalse(called)
        assertEquals(SerpApiClient.MISSING_KEY_MESSAGE, res.summary)
        assertEquals(SerpApiClient.ERROR_KEY_MISSING, res.errorCode)
        assertEquals("serpapi:google", res.engineTag())
    }

    @Test
    fun unsupportedEngineRejected() = runBlocking {
        ApiKeyProvider.setSerpApiKey(context, "serp_test_key_123456")
        val client = SerpApiClient(context, fakeClient(200, "{}"))
        val res = client.search(engine = "bing_unsupported", query = "test")
        assertFalse(res.ok)
        assertTrue(res.summary.contains("Unsupported SerpApi engine"))
    }

    @Test
    fun mapsSummaryIncludesPlaceAndRating() {
        val json = JSONObject(
            """
            {
              "local_results": [
                {"title": "Paragon Restaurant", "rating": 4.5, "address": "Kannur Rd, Kozhikode"}
              ]
            }
            """.trimIndent()
        )
        val (summary, snippets, _) = SerpApiClient.buildSpokenSummary("google_maps", "biryani nearby", json)
        assertTrue(summary.contains("Paragon Restaurant"))
        assertTrue(summary.contains("4.5 stars"))
        assertEquals(1, snippets.size)
    }

    @Test
    fun http429HandledCleanly() = runBlocking {
        ApiKeyProvider.setSerpApiKey(context, "serp_test_key_123456")
        var capturedUrl = ""
        val client = SerpApiClient(context, fakeClient(429, "{}") { capturedUrl = it })
        val res = client.search(engine = "google_news", query = "ai", outputMd = true)
        assertFalse(res.ok)
        assertEquals(429, res.httpCode)
        assertTrue(capturedUrl.contains("engine=google_news"))
        assertTrue(capturedUrl.contains("output=md"))
        assertTrue(res.summary.contains("serpapi_http_429"))
        assertEquals("serpapi_http_429", res.errorCode)
        assertEquals("serpapi:google_news", res.engineTag())
    }

    @Test
    fun http500SurfacesExplicitErrorCodeAndMapsCoords() = runBlocking {
        ApiKeyProvider.setSerpApiKey(context, "serp_test_key_123456")
        ApiKeyProvider.setWeatherLocation(context, 9.9312, 76.2673, "Kochi")
        var capturedUrl = ""
        val client = SerpApiClient(context, fakeClient(500, "{}") { capturedUrl = it })
        val res = client.search(engine = "google_maps", query = "coffee shops")
        assertFalse(res.ok)
        assertEquals(500, res.httpCode)
        assertEquals("serpapi_http_500", res.errorCode)
        assertTrue(res.summary.contains("serpapi_http_500"))
        assertEquals("serpapi:google_maps", res.engineTag())
        assertTrue(capturedUrl.contains("engine=google_maps"))
        assertTrue(capturedUrl.contains("ll="))
    }

    @Test
    fun resolveSearchIntentRoutesSerapiGoogleMapAndNearbyToGoogleMaps() {
        val serapi = SerpApiClient.resolveSearchIntent("serapi coffee shops")
        assertEquals("google_maps", serapi?.engine)
        assertEquals("coffee shops", serapi?.query)

        val gmap = SerpApiClient.resolveSearchIntent("search google map for petrol pump")
        assertEquals("google_maps", gmap?.engine)
        assertEquals("petrol pump", gmap?.query)

        val nearby = SerpApiClient.resolveSearchIntent("nearby hospitals")
        assertEquals("google_maps", nearby?.engine)
        assertEquals("hospitals", nearby?.query)

        val openApp = SerpApiClient.resolveSearchIntent("open google maps")
        assertEquals(null, openApp)

        val explicit = SerpApiClient.resolveSearchIntent("frame.serpapi_search google_news AI chips")
        assertEquals("google_news", explicit?.engine)
        assertEquals("AI chips", explicit?.query)
    }
}
