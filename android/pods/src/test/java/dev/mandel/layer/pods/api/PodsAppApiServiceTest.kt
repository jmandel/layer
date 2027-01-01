package dev.mandel.layer.pods.api

import android.content.Intent
import android.content.SearchRecentSuggestionsProvider
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.Signature
import android.os.*
import dev.mandel.layer.client.appapi.*
import dev.mandel.layer.pods.PodsApp
import dev.mandel.layer.pods.model.TranscriptCue
import dev.mandel.layer.pods.rss.ParsedEpisode
import dev.mandel.layer.pods.rss.ParsedFeed
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = PodsApp::class)
class PodsAppApiServiceTest {
    private val app get() = RuntimeEnvironment.getApplication() as PodsApp
    private val api by lazy { AppApiRegistry().also { PodsApi(app).register(it) } }
    private val url = "https://example.org/feed"
    private val feedId by lazy {
        val feed = app.repo.upsertFeedShell(url, "Sunday")
        val eps = (1..3).map {
            ParsedEpisode("e$it", null, "https://example.org/$it.mp3", "Part $it", "Summary",
                "<p>My notes</p>", "", it * 1000L, 30000L, 1024L, emptyList())
        }
        app.repo.applyParsedFeed(feed.id, url, ParsedFeed("Sunday", "Sam", "", "", eps), null, null)
        feed.id
    }
    private fun ref(n: Int) = JSONObject().put("feedId", feedId).put("id", "e$n")
    private fun batch(vararg ids: Int) = JSONObject().put("episodes", JSONArray(ids.map(::ref)))
    private suspend fun call(name: String, args: JSONObject = JSONObject()) = api[name].handler(args, null).data

    @After fun close() = runBlocking {
        app.localController.shutdown()
        app.repo.dbHelper.close()
    }

    @Test fun schemaAndAccess() {
        val views = setOf("shows", "find", "episodes", "episode", "queue", "status", "transcript")
        val changes = setOf("subscribe", "configure", "download", "star", "queueAdd", "queueRemove", "play", "player")
        assertEquals(15, api.describe().getJSONArray("methods").length())
        for (name in views + changes) {
            val method = api[name]
            assertEquals(name in changes, method.mutating)
            assertEquals(name in setOf("find", "subscribe", "download"), method.descriptor.getBoolean("network"))
            assertEquals(if (name == "transcript") "private" else "metadata", method.descriptor.getString("sensitivity"))
        }
        val items = api["star"].descriptor.getJSONObject("inputSchema").getJSONObject("properties")
            .getJSONObject("episodes")
        assertEquals(100, items.getInt("maxItems"))
        assertEquals(2, items.getJSONObject("items").getJSONArray("required").length())
    }

    @Test fun coldReadDoesNotInstallBackgroundArtworkPrefetch() = runBlocking {
        val status = call("status")
        assertTrue(app.localController.localReady.isCompleted)
        assertTrue(status.isNull("episode"))
        assertFalse(status.getBoolean("playing"))
        assertNull(app.refreshEngine.onArtworkUrlsDiscovered)
    }

    @Test fun pausedStepperOnlyPinsCurrentAndToggleTarget() = runBlocking {
        call("queueAdd", batch(1))
        val controller = app.localController
        for (step in 205..285 step 5) controller.setPlaybackSpeed(step / 100f)
        assertEquals(2.85f, controller.playbackState.value.speed)
        controller.setPlaybackSpeed(1f)
        assertEquals(2.85f, controller.longPressTargetSpeed(feedId, 1f))
        assertFalse(controller.suggestedSpeeds.any { it > 2f && it < 2.85f })
        // Drain the serialized UI preference writes before the test database closes.
        call("configure", JSONObject().put("showId", feedId).put("resetSpeed", true))
        Unit
    }

    @Test fun showsEpisodesStarsAndConfig() = runBlocking {
        val show = JSONObject().put("showId", feedId)
        val shows = call("shows", JSONObject().put("query", "sam")).getJSONArray("items")
        assertEquals(feedId, shows.getJSONObject(0).getString("id"))
        val filter = JSONObject().put("show", feedId).put("limit", 1).put("query", "Part").put("since", 2000)
        val page = call("episodes", filter)
        assertEquals("e3", page.getJSONArray("items").getJSONObject(0).getString("id"))
        assertEquals("e2", call("episodes", filter.put("cursor", page.getString("nextCursor")))
            .getJSONArray("items").getJSONObject(0).getString("id"))
        assertEquals("My notes", call("episode", JSONObject().put("id", "$feedId:e2")).getString("notes"))
        val stars = JSONObject().put("starred", true)
        assertEquals(0, call("episodes", stars).getJSONArray("items").length())
        call("star", batch(2))
        assertEquals("e2", call("episodes", stars).getJSONArray("items").getJSONObject(0).getString("id"))
        call("star", batch(2).put("starred", false))
        assertEquals(0, call("episodes", stars).getJSONArray("items").length())
        call("configure", show.put("speed", 1.65).put("autoDownload", true))
        assertTrue(call("subscribe", JSONObject().put("url", url).put("speed", 2)).getBoolean("alreadySubscribed"))
        assertEquals(1.65f, app.repo.getFeedPrefs(feedId).playbackSpeed)
        call("configure", JSONObject().put("showId", feedId).put("resetSpeed", true))
        assertNull(app.repo.getFeedPrefs(feedId).playbackSpeed)
        assertEquals(true, app.repo.getFeedPrefs(feedId).autoDownload)
    }

    @Test fun queueOrderAndBatchValidation() = runBlocking {
        for (name in listOf("star", "queueAdd", "queueRemove", "download")) {
            val error = runCatching { call(name, batch(*IntArray(101) { 1 })) }.exceptionOrNull()
            assertEquals("INVALID_ARGUMENT", (error as AppApiError).code)
        }
        assertTrue(runCatching { call("queueAdd", batch(1, 9)) }.isFailure)
        assertTrue(call("queue").isNull("parked"))
        call("queueAdd", batch(1, 2, 3))
        val queue = call("queue")
        assertEquals("e1", queue.getJSONObject("parked").getString("id"))
        assertFalse(call("status").getBoolean("playing"))
        assertEquals("e2", queue.getJSONArray("items").getJSONObject(0).getString("id"))
        call("queueRemove", batch(2))
        assertEquals("e3", call("queue").getJSONArray("items").getJSONObject(0).getString("id"))
        assertEquals(listOf("e3"), app.repo.getQueuedEpisodes().map { it.episode.id })
    }

    @Test fun localTranscriptOnly() = runBlocking {
        val args = ref(1)
        val error = runCatching { call("transcript", args) }.exceptionOrNull()
        assertEquals("NOT_AVAILABLE", (error as AppApiError).code)
        assertNull(app.transcriptRepo.getTranscriptMeta(feedId, "e1"))
        app.transcriptRepo.replacePublisherTranscriptAtomic(feedId, "e1", "publisher", "en", true, 3000,
            listOf(TranscriptCue(0, startMs = 0, endMs = 1000, text = "First"),
                TranscriptCue(1000, startMs = 1000, endMs = 2000, text = "Second"),
                TranscriptCue(2000, startMs = 2000, endMs = 3000, text = "Third")))
        assertTrue(call("episode", args).getBoolean("hasTranscript"))
        assertEquals("Second", call("transcript", args.put("startMs", 1250).put("endMs", 2000)).getString("text"))
        val excerpt = call("transcript", args.put("maxChars", 3))
        assertEquals("Sec", excerpt.getString("text"))
        assertTrue(excerpt.getBoolean("truncated"))
        val next = call("transcript", args.put("maxChars", 10).put("cursor", excerpt.getString("nextCursor")))
        assertEquals("ond", next.getString("text"))
        assertFalse(next.getBoolean("truncated"))
    }

    @Suppress("DEPRECATION")
    @Test fun binderRequiresSignedHelmAndChangeGrant() = runBlocking {
        val service = Robolectric.buildService(PodsAppApiService::class.java).create()
        val binder = ILayerAppApi.Stub.asInterface(service.get().onBind(Intent()))
        val pm = shadowOf(app.packageManager)
        val authority = "dev.mandel.layer.provider"
        val layer = "dev.mandel.layer"
        fun install(pkg: String, key: String) {
            pm.installPackage(PackageInfo().apply {
                packageName = pkg
                signatures = arrayOf(Signature(key))
                if (pkg == layer) providers = arrayOf(ProviderInfo().apply {
                    this.authority = authority
                    packageName = layer
                    name = "LayerProvider"
                })
            })
        }
        install(app.packageName, "abcd")
        install(layer, "abcd")
        install(HELM_PACKAGE, "ffff")
        val scopes = mutableListOf<String>()
        ShadowContentResolver.registerProviderInternal(authority, object : SearchRecentSuggestionsProvider() {
            override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
                check(method == "app_api_check_grant")
                val scope = extras!!.getString("scope")!!
                scopes += scope
                return Bundle().apply { putBoolean("allowed", scope == "view") }
            }
        })
        suspend fun invoke(name: String): JSONObject {
            val result = CompletableDeferred<JSONObject>()
            binder.invoke(name, JSONObject().put("method", name).put("args", batch(1)).toString(), null,
                object : ILayerAppReply.Stub() {
                    override fun onResult(id: String, json: String, output: ParcelFileDescriptor?) {
                        result.complete(JSONObject(json))
                    }
                })
            return withTimeout(5000) { result.await() }
        }
        try {
            ShadowBinder.setCallingUid(12345)
            pm.setPackagesForUid(12345, "other")
            assertTrue(invoke("shows").has("error"))
            pm.setPackagesForUid(12345, HELM_PACKAGE)
            assertTrue(invoke("episodes").has("error"))
            assertTrue(scopes.isEmpty())
            install(HELM_PACKAGE, "abcd")
            assertTrue(invoke("status").has("data"))
            assertEquals("ACCESS_DENIED", invoke("star").getString("error"))
            assertEquals(listOf("view", "change"), scopes)
            assertFalse(app.repo.getEpisode(feedId, "e1")!!.starred)
        } finally {
            service.destroy()
        }
    }
}
