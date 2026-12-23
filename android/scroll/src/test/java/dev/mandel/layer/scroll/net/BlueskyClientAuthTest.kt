package dev.mandel.layer.scroll.net

import dev.mandel.layer.scroll.model.BlueskySession
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class BlueskyClientAuthTest {

    private fun initialSession() = BlueskySession(
        did = "did:plc:user1",
        handle = "user.bsky.social",
        pds = "https://bsky.social",
        accessJwt = "access-old",
        refreshJwt = "refresh-old",
    )

    private fun jsonResponse(req: Request, code: Int, body: String): Response = Response.Builder()
        .request(req)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("HTTP $code")
        .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
        .build()

    private fun clientWithInterceptor(
        stored: Array<BlueskySession?>,
        handler: (Request) -> Response,
    ): BlueskyClient {
        val http = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()
        return BlueskyClient(
            http = http,
            loadSession = { stored[0] },
            saveSession = { stored[0] = it },
            clearSession = { stored[0] = null },
        )
    }

    @Test
    fun a8Refresh5xxPreservesSessionAndNeverClaimsSessionExpired() = runBlocking {
        val stored = arrayOf<BlueskySession?>(initialSession())
        val client = clientWithInterceptor(stored) { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("app.bsky.feed.getTimeline") ->
                    jsonResponse(req, 401, """{"error":"ExpiredToken","message":"Token has expired"}""")
                path.endsWith("com.atproto.server.refreshSession") ->
                    jsonResponse(req, 503, "<html>Service Unavailable</html>")
                else -> error("Unexpected path: $path")
            }
        }
        client.hydrateSession()

        try {
            client.getTimeline()
            fail("Expected IOException on 503 refresh failure")
        } catch (e: IOException) {
            val msg = e.message.orEmpty()
            assertFalse("Must never claim session expired on 503, got: $msg", msg.contains("session expired", ignoreCase = true))
            assertFalse("Must never ask to sign in again on 503, got: $msg", msg.contains("sign in again", ignoreCase = true))
            assertTrue("Expected HTTP 503 message, got: $msg", msg.contains("503"))
        }

        assertNotNull("Session must remain intact on 503", client.currentSession())
        assertNotNull("Persisted session must not be cleared on 503", stored[0])
    }

    @Test
    fun a8RefreshOfflineErrorPreservesSessionAndNeverClaimsSessionExpired() = runBlocking {
        val stored = arrayOf<BlueskySession?>(initialSession())
        val client = clientWithInterceptor(stored) { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("app.bsky.feed.getTimeline") ->
                    jsonResponse(req, 401, """{"error":"ExpiredToken","message":"Token has expired"}""")
                path.endsWith("com.atproto.server.refreshSession") ->
                    throw SocketTimeoutException("network offline")
                else -> error("Unexpected path: $path")
            }
        }
        client.hydrateSession()

        try {
            client.getTimeline()
            fail("Expected IOException on offline refresh")
        } catch (e: IOException) {
            val msg = e.message.orEmpty()
            assertFalse("Must never claim session expired when offline, got: $msg", msg.contains("session expired", ignoreCase = true))
            assertTrue(e is SocketTimeoutException)
        }

        assertNotNull("Session must remain intact when offline", client.currentSession())
        assertNotNull("Persisted session must not be cleared when offline", stored[0])
    }

    @Test
    fun a8Refresh401ClearsSessionAndReportsSessionExpired() = runBlocking {
        val stored = arrayOf<BlueskySession?>(initialSession())
        val client = clientWithInterceptor(stored) { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("app.bsky.feed.getTimeline") ->
                    jsonResponse(req, 401, """{"error":"ExpiredToken","message":"Token has expired"}""")
                path.endsWith("com.atproto.server.refreshSession") ->
                    jsonResponse(req, 401, """{"error":"ExpiredToken","message":"Refresh token revoked"}""")
                else -> error("Unexpected path: $path")
            }
        }
        client.hydrateSession()

        try {
            client.getTimeline()
            fail("Expected IOException on 401 refresh rejection")
        } catch (e: IOException) {
            assertEquals("Bluesky session expired — please sign in again", e.message)
        }

        assertNull("Session must be cleared on 401 refresh rejection", client.currentSession())
        assertNull("Persisted session must be cleared on 401 refresh rejection", stored[0])
    }

    @Test
    fun a8Refresh400ClearsSessionAndReportsSessionExpired() = runBlocking {
        val stored = arrayOf<BlueskySession?>(initialSession())
        val client = clientWithInterceptor(stored) { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("app.bsky.feed.getTimeline") ->
                    jsonResponse(req, 400, """{"error":"ExpiredToken","message":"Token has expired"}""")
                path.endsWith("com.atproto.server.refreshSession") ->
                    jsonResponse(req, 400, """{"error":"ExpiredToken","message":"Token has expired"}""")
                else -> error("Unexpected path: $path")
            }
        }
        client.hydrateSession()

        try {
            client.getTimeline()
            fail("Expected IOException on 400 refresh rejection")
        } catch (e: IOException) {
            assertEquals("Bluesky session expired — please sign in again", e.message)
        }

        assertNull(client.currentSession())
        assertNull(stored[0])
    }

    @Test
    fun a8Refresh200RotatesTokensAndRetriesSuccessfully() = runBlocking {
        val stored = arrayOf<BlueskySession?>(initialSession())
        val client = clientWithInterceptor(stored) { req ->
            val path = req.url.encodedPath
            val auth = req.header("Authorization")
            when {
                path.endsWith("app.bsky.feed.getTimeline") && auth == "Bearer access-old" ->
                    jsonResponse(req, 401, """{"error":"ExpiredToken","message":"Token has expired"}""")
                path.endsWith("com.atproto.server.refreshSession") ->
                    jsonResponse(
                        req,
                        200,
                        JSONObject()
                            .put("did", "did:plc:user1")
                            .put("handle", "user.bsky.social")
                            .put("accessJwt", "access-new")
                            .put("refreshJwt", "refresh-new")
                            .toString(),
                    )
                path.endsWith("app.bsky.feed.getTimeline") && auth == "Bearer access-new" ->
                    jsonResponse(req, 200, """{"feed":[]}""")
                else -> error("Unexpected request: $path auth=$auth")
            }
        }
        client.hydrateSession()

        val page = client.getTimeline()
        assertTrue(page.posts.isEmpty())
        assertEquals("access-new", client.currentSession()?.accessJwt)
        assertEquals("refresh-new", stored[0]?.refreshJwt)
    }
}
