package dev.mandel.layer.pods.sync

import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.LayerError
import dev.mandel.layer.pods.db.FeedShellInput
import dev.mandel.layer.pods.db.LayerEpisodeStateUpdate
import dev.mandel.layer.pods.db.UsageRecord
import dev.mandel.layer.pods.model.AutoDeletePolicy
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.HomeState
import dev.mandel.layer.pods.model.LayerSyncMode
import dev.mandel.layer.pods.model.ShowDefaults
import dev.mandel.layer.pods.ui.Fmt
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import dev.mandel.layer.pods.model.StarState
import org.junit.rules.TemporaryFolder
import java.io.File

class PodsLayerSyncOptionalTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeTransport(
        var installed: Boolean = false,
        var antennaPodGranted: Boolean = false,
    ) : LayerSyncTransport {
        var statusCalls = 0
        var ipcCalls = 0
        var listCalls = 0
        var setCalls = 0
        val setLazyFlags = mutableListOf<Pair<String, Boolean>>()
        val registeredObservers = mutableListOf<String>()
        val observerCallbacks = mutableMapOf<String, () -> Unit>()
        var unregisterCount = 0
        val collections = mutableMapOf<String, MutableMap<String, JSONObject>>()
        var nextError: Throwable? = null
        var syncStatus = LayerClient.SyncStatus(lastOkAt = 1_000_000L, lastAttemptAt = 1_000_000L, error = null)

        private fun checkErr() {
            nextError?.let { throw it }
        }

        override fun isProviderInstalled(): Boolean = installed

        override fun registerObserver(coll: String, onChange: () -> Unit) {
            registeredObservers += coll
            observerCallbacks[coll] = onChange
        }

        override fun unregisterAllObservers() {
            unregisterCount++
            registeredObservers.clear()
            observerCallbacks.clear()
        }

        override fun status(): LayerClient.SyncStatus {
            ipcCalls++
            statusCalls++
            checkErr()
            return syncStatus
        }

        override fun describe(coll: String, app: String, title: List<String>, subtitle: List<String>) {
            ipcCalls++
            checkErr()
        }

        override fun list(coll: String): JSONObject {
            ipcCalls++
            listCalls++
            checkErr()
            if (coll.startsWith("antennapod.") && !antennaPodGranted) {
                throw LayerError("access denied for $coll")
            }
            val out = JSONObject()
            collections[coll].orEmpty().forEach { (id, fields) ->
                out.put(id, JSONObject(fields.toString()))
            }
            return out
        }

        override fun set(coll: String, id: String, fields: JSONObject, lazy: Boolean) {
            ipcCalls++
            setCalls++
            setLazyFlags += coll to lazy
            checkErr()
            val map = collections.getOrPut(coll) { linkedMapOf() }
            val existing = map[id] ?: JSONObject()
            for (k in fields.keys()) existing.put(k, fields.get(k))
            map[id] = existing
        }

        override fun batch(writes: List<LayerClient.Write>) {
            ipcCalls++
            checkErr()
            for (w in writes) {
                if (w.fields == null) {
                    collections[w.coll]?.remove(w.id)
                } else {
                    val map = collections.getOrPut(w.coll) { linkedMapOf() }
                    val existing = map[w.id] ?: JSONObject()
                    for (k in w.fields!!.keys()) existing.put(k, w.fields!!.get(k))
                    map[w.id] = existing
                }
            }
        }

        override fun deleted(coll: String): List<LayerClient.Removed> {
            ipcCalls++
            checkErr()
            return emptyList()
        }

        override fun requestAccess(prefix: String, write: Boolean, reason: String) {
            ipcCalls++
            checkErr()
        }
    }

    private class FakeLocalStore(
        override var layerGranted: Boolean = false,
    ) : PodsSyncLocalStore {
        val stars = mutableMapOf<String, StarState>()
        override fun starChanges() = stars.toMap()
        override fun applyStar(feedId: String, episodeId: String, state: StarState) {
            stars[Keys.queueId(feedId, episodeId)] = state
        }
        val feeds = linkedMapOf<String, Feed>()
        val deletedFeedIds = mutableSetOf<String>()
        val episodes = linkedMapOf<Pair<String, String>, Episode>()
        val usages = linkedMapOf<String, UsageRecord>()
        var defaultsRecord = ShowDefaultsRecord(ShowDefaults.DEFAULT, ShowDefaultsTimestamps())
        val feedPrefs = linkedMapOf<String, FeedPrefsRecord>()
        var localSpeed = ShowDefaults.DEFAULT_PLAYBACK_SPEED

        override fun setPlaybackSpeed(speed: Float) {
            localSpeed = speed
        }

        override fun getAllFeedIds(includeArchived: Boolean, includeDeleted: Boolean): List<String> =
            getAllFeeds(includeArchived, includeDeleted).map { it.id }

        override fun getAllFeeds(includeArchived: Boolean, includeDeleted: Boolean): List<Feed> =
            feeds.values.filter { f ->
                (includeArchived || !f.archived) && (includeDeleted || f.id !in deletedFeedIds)
            }

        override fun softDeleteFeed(feedId: String) {
            deletedFeedIds += feedId
        }

        override fun upsertFeedShellsBatch(shells: List<FeedShellInput>) {
            for (s in shells) {
                val id = Keys.feed(s.url)
                deletedFeedIds -= id
                val prev = feeds[id]
                feeds[id] = prev?.copy(title = s.title.ifBlank { prev.title }, archived = s.archived)
                    ?: Feed(id = id, url = s.url, title = s.title, archived = s.archived)
            }
        }

        override fun getUnfetchedFeedIds(): List<String> =
            feeds.values.filter { it.id !in deletedFeedIds && !it.archived && it.lastRefreshAt == 0L }.map { it.id }

        override fun getTouchedEpisodesForFeed(feedId: String): List<Episode> =
            episodes.values.filter { it.feedId == feedId && (it.played || it.positionMs > 0L || it.playedAt > 0L) }

        override fun getEpisode(feedId: String, episodeId: String): Episode? =
            episodes[feedId to episodeId]

        override fun upsertLayerEpisodeStatesBatch(feedId: String, updates: List<LayerEpisodeStateUpdate>) {
            for (u in updates) {
                val prev = episodes[feedId to u.episodeId]
                episodes[feedId to u.episodeId] = prev?.copy(
                    positionMs = u.positionMs,
                    played = u.played,
                    playedAt = u.playedAt,
                    programmeDurationMs = u.programmeDurationMs.takeIf { it > 0L } ?: prev.programmeDurationMs,
                ) ?: Episode(
                    id = u.episodeId,
                    feedId = feedId,
                    mediaUrl = "",
                    title = u.title.orEmpty(),
                    publishedAt = u.publishedAt,
                    programmeDurationMs = u.programmeDurationMs,
                    positionMs = u.positionMs,
                    played = u.played,
                    playedAt = u.playedAt,
                )
            }
        }

        override fun upsertUsageFromLayer(record: UsageRecord) {
            usages[record.recordId] = record
        }

        override fun getShowDefaultsRecord(): ShowDefaultsRecord = defaultsRecord

        override fun upsertShowDefaults(defaults: ShowDefaults, timestamps: ShowDefaultsTimestamps) {
            defaultsRecord = ShowDefaultsRecord(defaults, timestamps)
        }

        override fun getAllFeedPrefsRecords(): Map<String, FeedPrefsRecord> = feedPrefs.toMap()

        override fun upsertFeedPrefs(prefs: FeedPrefs, now: Long) {
            feedPrefs[prefs.feedId] = FeedPrefsRecord(prefs, now)
        }
    }

    private fun newSync(
        transport: FakeTransport,
        store: FakeLocalStore,
        now: Long = 1_000_500L,
        onNewSubs: (List<String>) -> Unit = {},
    ): PodsLayerSync = PodsLayerSync(
        transport = transport,
        localStore = store,
        baseDir = File(tmp.root, "layer-${System.nanoTime()}"),
        deviceTagProvider = { "dev12345" },
        currentlyPlayingMediaId = { null },
        onNewSubscriptionsFromLayer = onNewSubs,
        execute = { it() },
        postDelayed = { _, r -> r() },
        nowMs = { now },
    )

    @Test
    fun unavailableLayerDoesZeroIpcZeroObserversAndEmitsQuietStandaloneState() {
        val transport = FakeTransport(installed = false)
        val store = FakeLocalStore(layerGranted = false)
        val sync = newSync(transport, store)

        sync.start(initialPassDelayMs = 0L)

        // Zero observers and zero Binder IPC calls
        assertEquals(0, transport.registeredObservers.size)
        assertEquals(0, transport.ipcCalls)
        val st = sync.state.value
        assertEquals(LayerSyncMode.STANDALONE, st.mode)
        assertFalse(st.available)
        assertFalse(st.granted)
        assertTrue(st.checked)
        assertFalse(st.stale)
        assertNull(st.error)
        assertNull(Fmt.homeStatus(HomeState(sync = st), now = 2_000_000L))

        // Subsequent pushes, passes, grant checks, and requests short-circuit cleanly with ZERO Binder churn
        sync.schedulePass(delayMs = 0L)
        sync.schedulePass(delayMs = 500L)
        sync.pushUsageRecord(UsageRecord(feedId = "f1", deviceTag = "dev12345", last = 100L, at = 100L, hist = DoubleArray(14)))
        sync.pushShowDefaults(
            previous = ShowDefaults.DEFAULT,
            next = ShowDefaults.DEFAULT.copy(playbackSpeed = 1.5f),
            timestamps = ShowDefaultsTimestamps(playbackSpeedUpdatedAt = 500L),
        )
        sync.pushFeedPrefs(
            previous = FeedPrefs("f1"),
            next = FeedPrefs("f1", autoRefresh = false),
            updatedAt = 500L,
        )
        assertFalse(sync.hasGrantNow())
        sync.requestAccess()

        assertEquals(0, transport.registeredObservers.size)
        assertEquals(0, transport.ipcCalls)
        assertEquals(LayerSyncMode.STANDALONE, sync.state.value.mode)
        assertNull(sync.state.value.error)
        assertFalse(sync.state.value.stale)
    }

    @Test
    fun uninstallingLayerAfterGrantClearsFlagUnregistersObserversAndPreservesLocalData() {
        val transport = FakeTransport(installed = true, antennaPodGranted = true)
        val store = FakeLocalStore(layerGranted = true)
        val feedId = Keys.feed("https://feeds.npr.org/510318/podcast.xml")
        store.feeds[feedId] = Feed(id = feedId, url = "https://feeds.npr.org/510318/podcast.xml", title = "Up First", lastRefreshAt = 900_000L)
        store.episodes[feedId to "ep1"] = Episode(id = "ep1", feedId = feedId, mediaUrl = "https://a/1.mp3", title = "Today", positionMs = 120_000L, playedAt = 950_000L)
        store.defaultsRecord = ShowDefaultsRecord(
            defaults = ShowDefaults(playbackSpeed = 1.5f, autoDeletePolicy = AutoDeletePolicy.NEVER),
            timestamps = ShowDefaultsTimestamps(playbackSpeedUpdatedAt = 500L, autoDeletePolicyUpdatedAt = 500L),
        )
        store.feedPrefs[feedId] = FeedPrefsRecord(FeedPrefs(feedId, autoRefresh = false), updatedAt = 600L)

        val sync = newSync(transport, store)
        sync.start(initialPassDelayMs = 0L)
        assertEquals(LayerSyncMode.CONNECTED, sync.state.value.mode)
        assertTrue(transport.registeredObservers.isNotEmpty())
        val callsBeforeUninstall = transport.ipcCalls

        // Uninstall Layer and trigger availability refresh (as onResume / PACKAGE_REMOVED does)
        transport.installed = false
        sync.refreshAvailability()

        assertEquals(1, transport.unregisterCount)
        assertTrue(transport.registeredObservers.isEmpty())
        assertEquals(callsBeforeUninstall, transport.ipcCalls) // ZERO Binder calls on uninstall detection!
        assertFalse(store.layerGranted)
        val st = sync.state.value
        assertEquals(LayerSyncMode.STANDALONE, st.mode)
        assertFalse(st.available)
        assertFalse(st.granted)
        assertFalse(st.stale)
        assertNull(st.error)
        assertNull(Fmt.homeStatus(HomeState(sync = st), now = 9_999_999L))

        // Local data is 100% preserved
        assertEquals("Up First", store.feeds[feedId]?.title)
        assertEquals(120_000L, store.episodes[feedId to "ep1"]?.positionMs)
        assertEquals(1.5f, store.defaultsRecord.defaults.playbackSpeed, 0.001f)
        assertEquals(false, store.feedPrefs[feedId]?.prefs?.autoRefresh)
    }

    @Test
    fun installingLayerLaterSeamlesslyUpgradesAndMergesWithoutWipingLocalData() {
        val transport = FakeTransport(installed = false, antennaPodGranted = false)
        val store = FakeLocalStore(layerGranted = false)
        val localFeedUrl = "https://feeds.npr.org/510318/podcast.xml"
        val localFeedId = Keys.feed(localFeedUrl)
        store.feeds[localFeedId] = Feed(id = localFeedId, url = localFeedUrl, title = "Up First", lastRefreshAt = 900_000L)
        store.episodes[localFeedId to "ep1"] = Episode(
            id = "ep1",
            feedId = localFeedId,
            mediaUrl = "https://a/1.mp3",
            title = "Morning Brief",
            durationMs = 900_000L,
            positionMs = 240_000L,
            playedAt = 950_000L,
        )
        store.defaultsRecord = ShowDefaultsRecord(
            defaults = ShowDefaults(playbackSpeed = 1.6f, removeAds = true),
            timestamps = ShowDefaultsTimestamps(playbackSpeedUpdatedAt = 800L, removeAdsUpdatedAt = 800L),
        )
        store.feedPrefs[localFeedId] = FeedPrefsRecord(
            prefs = FeedPrefs(localFeedId, autoDeletePolicy = AutoDeletePolicy.NEVER),
            updatedAt = 850L,
        )

        val newlySynced = mutableListOf<String>()
        val sync = newSync(transport, store, onNewSubs = { newlySynced += it })
        sync.start(initialPassDelayMs = 0L)
        assertEquals(LayerSyncMode.STANDALONE, sync.state.value.mode)
        assertEquals(0, transport.ipcCalls)

        // Phase 1: User installs Layer (not yet granted antennapod.*), with a remote feed already in Layer
        val remoteFeedUrl = "https://feeds.simplecast.com/54nAGcIl"
        val remoteFeedId = Keys.feed(remoteFeedUrl)
        transport.collections.getOrPut(Keys.COLL_FEED) { linkedMapOf() }[remoteFeedId] =
            JSONObject().put("url", remoteFeedUrl).put("title", "The Daily")

        transport.installed = true
        sync.refreshAvailability()

        assertEquals(LayerSyncMode.OFFERED, sync.state.value.mode)
        assertTrue(sync.state.value.available)
        assertFalse(sync.state.value.granted)
        assertTrue(sync.state.value.checked)
        assertNull(sync.state.value.error)
        assertTrue(transport.registeredObservers.contains(Keys.COLL_FEED))
        // Local standalone data untouched while waiting for optional opt-in
        assertNotNull(store.feeds[localFeedId])
        assertEquals(240_000L, store.episodes[localFeedId to "ep1"]?.positionMs)
        // Pods-owned defaults & feed prefs synced cleanly to Layer
        assertEquals(1.6, transport.collections[Keys.COLL_DEFAULTS]?.get(Keys.ID_GLOBAL_DEFAULTS)?.getDouble("playbackSpeed") ?: 0.0, 0.001)
        assertEquals("never", transport.collections[Keys.COLL_FEEDPREF]?.get(localFeedId)?.getString("autoDeletePolicy"))

        // Phase 2: User grants antennapod.* in Layer and returns to Pods
        transport.antennaPodGranted = true
        sync.refreshAvailability()

        assertEquals(LayerSyncMode.CONNECTED, sync.state.value.mode)
        assertTrue(sync.state.value.granted)
        assertTrue(sync.state.value.feedsSynced)
        assertTrue(store.layerGranted)

        // Local feed & episode progress preserved AND pushed to Layer
        assertNotNull(store.feeds[localFeedId])
        assertEquals("Up First", transport.collections[Keys.COLL_FEED]?.get(localFeedId)?.getString("title"))
        assertEquals(240_000L, transport.collections[Keys.epColl(localFeedId)]?.get("ep1")?.getLong("pos"))
        // Remote feed merged into local store and scheduled for RSS refresh
        assertNotNull(store.feeds[remoteFeedId])
        assertEquals("The Daily", store.feeds[remoteFeedId]?.title)
        assertTrue(remoteFeedId in newlySynced)
    }

    @Test
    fun layerExceptionsNeverCrashOrWipeLocalData() {
        val transport = FakeTransport(installed = true, antennaPodGranted = true)
        val store = FakeLocalStore(layerGranted = true)
        val feedId = Keys.feed("https://feeds.npr.org/510318/podcast.xml")
        store.feeds[feedId] = Feed(id = feedId, url = "https://feeds.npr.org/510318/podcast.xml", title = "Up First")
        val sync = newSync(transport, store)

        // 1. RuntimeException / DeadObjectException while Layer crashes transiently
        transport.nextError = RuntimeException("DeadObjectException simulated")
        sync.start(initialPassDelayMs = 0L)
        assertNotNull(store.feeds[feedId])

        // 2. IllegalArgumentException while Layer provider is updating
        transport.nextError = IllegalArgumentException("Unknown authority dev.mandel.layer.provider")
        sync.schedulePass(delayMs = 0L)
        assertNotNull(store.feeds[feedId])

        // 3. SecurityException (e.g. different signing key on installed Layer) -> calm standalone, zero error!
        transport.nextError = SecurityException("Permission Denial: requires dev.mandel.layer.ACCESS")
        sync.schedulePass(delayMs = 0L)
        assertEquals(LayerSyncMode.STANDALONE, sync.state.value.mode)
        assertNull(sync.state.value.error)
        assertFalse(sync.state.value.stale)
        assertNotNull(store.feeds[feedId])
    }

    @Test
    fun pushEpisodeProgressWritesSingleEpisodeWithOneIpcCallAndSuppressesSelfEcho() {
        val transport = FakeTransport(installed = true, antennaPodGranted = true)
        val store = FakeLocalStore(layerGranted = true)
        val feedIds = (1..20).map { idx ->
            val url = "https://example.com/feed-$idx.xml"
            val id = Keys.feed(url)
            store.feeds[id] = Feed(id = id, url = url, title = "Show $idx", lastRefreshAt = 900_000L)
            id
        }
        val targetFeedId = feedIds.first()
        val ep = Episode(
            id = "ep-target",
            feedId = targetFeedId,
            mediaUrl = "https://example.com/ep-target.mp3",
            title = "Target Episode",
            durationMs = 1_800_000L,
            positionMs = 420_000L,
            playedAt = 1_000_500L,
        )
        store.episodes[targetFeedId to ep.id] = ep

        var clock = 1_000_500L
        val sync = PodsLayerSync(
            transport = transport,
            localStore = store,
            baseDir = File(tmp.root, "layer-fast-${System.nanoTime()}"),
            deviceTagProvider = { "dev12345" },
            currentlyPlayingMediaId = { null },
            onNewSubscriptionsFromLayer = {},
            execute = { it() },
            postDelayed = { _, r -> r() },
            nowMs = { clock },
        )
        sync.start(initialPassDelayMs = 0L)

        // Reset counters after initial full sync pass
        val ipcBefore = transport.ipcCalls
        val listBefore = transport.listCalls
        val setBefore = transport.setCalls

        // Push updated progress for ONLY the single episode
        val updated = ep.copy(positionMs = 600_000L, playedAt = clock + 1_000L)
        sync.pushEpisodeProgress(updated)

        // Exactly 1 transport.set() Binder call (URGENT / lazy=false) and ZERO transport.list() feed scans!
        assertEquals(1, transport.setCalls - setBefore)
        assertEquals(0, transport.listCalls - listBefore)
        assertEquals(1, transport.ipcCalls - ipcBefore)
        assertEquals(Keys.epColl(targetFeedId) to false, transport.setLazyFlags.last())
        assertEquals(600_000L, transport.collections[Keys.epColl(targetFeedId)]?.get(ep.id)?.getLong("pos"))

        // Usage histogram push uses lazy=true (lands locally without waking radio immediately)
        sync.pushUsageRecord(UsageRecord(feedId = targetFeedId, deviceTag = "dev12345", last = clock, at = clock, hist = DoubleArray(14)))
        assertEquals(Keys.COLL_USAGE to true, transport.setLazyFlags.last())

        // Immediate ContentObserver self-echo on the same collection is suppressed (0 full sync scans)
        transport.observerCallbacks[Keys.epColl(targetFeedId)]?.invoke()
        assertEquals(0, transport.listCalls - listBefore)

        // Later external change (after self-echo window expires) still triggers a full pass
        clock += PodsLayerSync.SELF_ECHO_SUPPRESS_MS + 100L
        transport.observerCallbacks[Keys.epColl(targetFeedId)]?.invoke()
        assertTrue("external observer event should trigger sync pass", transport.listCalls > listBefore)
    }

    @Test fun starsSyncBeforeGrantAndFeedHydrationWithDeterministicTies() {
        val store = FakeLocalStore()
        store.stars["f.a"] = StarState(false, 10)
        store.stars["f.b"] = StarState(false, 12)
        store.stars["f.c"] = StarState(true, 15)
        val transport = FakeTransport(installed = true)
        val remote = mutableMapOf(
            "f.a" to JSONObject().put("starred", true).put("changedAt", 10),
            "f.b" to JSONObject().put("starred", true).put("changedAt", 11),
            "f.d" to JSONObject().put("starred", true).put("changedAt", 25),
        )
        transport.collections[Keys.COLL_STARS] = remote
        val sync = newSync(transport, store)
        sync.start(0)
        assertTrue(Keys.COLL_STARS in transport.registeredObservers)
        assertEquals(StarState(true, 10), store.stars["f.a"])
        assertFalse(remote.getValue("f.b").getBoolean("starred"))
        assertTrue(remote.getValue("f.c").getBoolean("starred"))
        assertEquals(StarState(true, 25), store.stars["f.d"])
        assertFalse(store.layerGranted)
        val writes = transport.setCalls
        sync.pushStar("f", "d", StarState(false, 26))
        assertEquals(writes + 1, transport.setCalls)
        assertFalse(remote.getValue("f.d").getBoolean("starred"))
        assertEquals(26L, remote.getValue("f.d").getLong("changedAt"))
    }
}
