package dev.mandel.antennapod.layer

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import de.danoeh.antennapod.playback.service.PlaybackService
import android.database.ContentObserver
import android.net.Uri
import android.util.Log
import android.support.v4.media.session.PlaybackStateCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.MediaBrowserCompat
import de.danoeh.antennapod.event.FeedItemEvent
import de.danoeh.antennapod.event.FeedListUpdateEvent
import de.danoeh.antennapod.event.FeedUpdateRunningEvent
import de.danoeh.antennapod.event.QueueEvent
import de.danoeh.antennapod.model.feed.Feed
import de.danoeh.antennapod.model.feed.FeedItem
import de.danoeh.antennapod.model.feed.FeedItemFilter
import de.danoeh.antennapod.model.feed.SortOrder
import de.danoeh.antennapod.net.download.serviceinterface.FeedUpdateManager
import de.danoeh.antennapod.net.sync.serviceinterface.SynchronizationQueue
import de.danoeh.antennapod.storage.database.DBReader
import de.danoeh.antennapod.storage.database.DBWriter
import de.danoeh.antennapod.storage.database.FeedDatabaseWriter
import de.danoeh.antennapod.storage.preferences.PlaybackPreferences
import dev.mandel.layer.client.LayerClient
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.json.JSONObject
import java.io.File
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Keeps AntennaPod's subscriptions, episode progress and queue in the layer.
 *
 * Collections (record ids are hashes, see [Keys]):
 * - `antennapod.feed/<feed>`: {url, title, archived}; deleted = unsubscribed.
 * - `antennapod.ep.<feed>/<episode>`: {pos (ms), played, playedAt (ms), dur (ms, of the file pos is in)};
 *   one collection per podcast so each list stays small. Never deleted.
 * - `antennapod.queue/<feed>.<episode>`: {sort, title, podcast}; one record
 *   per queued episode, ordered by sort key; deleted = removed from queue.
 *
 * Every pass is a three-way merge per record (see [Merge]) between the
 * database, the layer and the base this device saved last time. Passes run on
 * one background thread, a few seconds after AntennaPod changes something
 * (pause/stop/end of playback, played marks, queue and subscription changes)
 * or right after the layer announces a change from another device.
 */
object LayerSync {
    private const val TAG = "LayerSync"
    private val main = Handler(Looper.getMainLooper())
    const val FEEDS = "antennapod.feed"
    const val QUEUE = "antennapod.queue"
    const val EPISODES = "antennapod.ep."

    private const val LOCAL_DELAY_MS = 3_000L
    private const val REMOTE_DELAY_MS = 300L
    private const val MAX_WAIT_MS = 10_000L

    private val EP_DEFAULTS: Fields = mapOf("pos" to 0L, "played" to false, "playedAt" to 0L)
    private val FEED_DEFAULTS: Fields = mapOf("archived" to false)

    private lateinit var app: Context
    private lateinit var layer: LayerClient
    private lateinit var base: BaseStore
    private val exec = Executors.newSingleThreadScheduledExecutor { Thread(it, "LayerSync") }

    private val lock = Any()
    private var due: ScheduledFuture<*>? = null
    private var dueAt = 0L
    private var firstAskAt = 0L
    private val dirtyFeeds = HashSet<String>()
    private var dirtyAll = false
    private val feedKeyById = ConcurrentHashMap<Long, String>()
    @Volatile private var started = false

    /** Start syncing; returns [queue] wrapped so AntennaPod's sync hooks also reach the layer. */
    @JvmStatic
    fun start(ctx: Context, queue: SynchronizationQueue): SynchronizationQueue {
        if (!started) {
            started = true
            app = ctx.applicationContext
            layer = LayerClient(app)
            base = BaseStore(File(app.filesDir, "layer"))
            EventBus.getDefault().register(Events)
            runCatching { app.contentResolver.registerContentObserver(LayerClient.PROVIDER, true, observer) }
            (app as? Application)?.registerActivityLifecycleCallbacks(Screens)
            exec.execute {
                runCatching {
                    layer.describe(FEEDS, "AntennaPod", listOf("title", "url"), listOf("url"))
                    layer.describe(QUEUE, "AntennaPod", listOf("title"), listOf("podcast"))
                }
            }
            requestAll(LOCAL_DELAY_MS)
        }
        return LayerSyncQueue(queue)
    }

    // --- Triggers ---

    /** Subscriptions or the queue may have changed (both are checked on every pass). */
    fun request(delayMs: Long = LOCAL_DELAY_MS) {
        schedule(delayMs) {}
    }

    /** An episode of the podcast with this feed URL changed. */
    fun episodeChanged(feedUrl: String?) {
        if (feedUrl == null) request() else schedule(LOCAL_DELAY_MS) { dirtyFeeds += Keys.feed(feedUrl) }
    }

    fun requestAll(delayMs: Long) {
        schedule(delayMs) { dirtyAll = true }
    }

    private fun itemChanged(item: FeedItem) {
        val key = item.feed?.takeIf { Keys.synced(it) }?.downloadUrl?.let(Keys::feed) ?: feedKeyById[item.feedId]
        if (key == null) requestAll(LOCAL_DELAY_MS) else schedule(LOCAL_DELAY_MS) { dirtyFeeds += key }
    }

    /** Runs a pass after [delayMs], or sooner if one is already due; waits at most [MAX_WAIT_MS] in total. */
    private fun schedule(delayMs: Long, mark: () -> Unit) {
        synchronized(lock) {
            if (!started) return
            mark()
            val now = System.currentTimeMillis()
            if (due == null) firstAskAt = now
            val at = minOf(now + delayMs, firstAskAt + MAX_WAIT_MS)
            if (due != null && dueAt <= at) return
            due?.cancel(false)
            dueAt = at
            due = exec.schedule(Runnable { run() }, maxOf(0L, at - now), TimeUnit.MILLISECONDS)
        }
    }

    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            val coll = uri?.lastPathSegment ?: return
            when {
                coll == FEEDS || coll == QUEUE -> request(REMOTE_DELAY_MS)
                coll.startsWith(EPISODES) -> schedule(REMOTE_DELAY_MS) { dirtyFeeds += coll.removePrefix(EPISODES) }
            }
        }
    }

    /** AntennaPod's own events; they fire after its database writes. */
    internal object Events {
        @Subscribe
        fun onItems(e: FeedItemEvent) {
            e.items.forEach(::itemChanged)
        }

        @Subscribe
        fun onQueue(e: QueueEvent) {
            request()
        }

        @Subscribe
        fun onFeeds(e: FeedListUpdateEvent) {
            request()
        }

        /** After a refresh: new episodes may have progress waiting in the layer. */
        @Subscribe
        fun onRefresh(e: FeedUpdateRunningEvent) {
            if (!e.isFeedUpdateRunning) requestAll(LOCAL_DELAY_MS)
        }
    }

    // --- A pass ---

    private fun run() {
        val feeds: Set<String>
        val all: Boolean
        synchronized(lock) {
            feeds = HashSet(dirtyFeeds)
            dirtyFeeds.clear()
            all = dirtyAll
            dirtyAll = false
            due = null
        }
        try {
            val subscribed = syncFeeds()
            val index = Index()
            syncEpisodes(if (all) subscribed.keys else feeds.intersect(subscribed.keys), subscribed, index)
            syncQueue(subscribed, index)
        } catch (e: Exception) {
            // Typically the layer app is missing or locked; the next change or start retries.
            Log.w(TAG, "sync with the layer failed: $e")
            synchronized(lock) {
                dirtyFeeds += feeds
                dirtyAll = dirtyAll || all
            }
        }
    }

    /** Episodes of local feeds by episode key, loaded once per pass. */
    private class Index {
        private val byFeed = HashMap<Long, Map<String, FeedItem>>()

        fun of(feed: Feed): Map<String, FeedItem> = byFeed.getOrPut(feed.id) {
            val items = DBReader.getFeedItemList(feed, FeedItemFilter.unfiltered(), SortOrder.DATE_NEW_OLD, 0, Int.MAX_VALUE)
            val out = LinkedHashMap<String, FeedItem>()
            for (item in items) {
                if (item.media == null) continue
                val k = Keys.episode(item) ?: continue
                if (k !in out) out[k] = item
            }
            out
        }
    }

    /**
     * Subscriptions. Returns the merged set: feed key → local Feed (null while
     * a feed subscribed elsewhere is being added here).
     */
    private fun syncFeeds(): Map<String, Feed?> {
        val all = DBReader.getFeedList()
        val local = HashMap<String, Feed>()
        for (f in all) if (Keys.synced(f)) local[Keys.feed(f.downloadUrl)] = f.also { feedKeyById[it.id] = Keys.feed(it.downloadUrl) }
        val remote = Json.records(layer.list(FEEDS))
        val baseRecs = base.load(FEEDS)
        val first = baseRecs == null
        // Only a tombstone means "unsubscribed elsewhere"; a record the layer
        // simply doesn't have (e.g. a reset layer) never unsubscribes anything.
        val tombstoned = layer.deleted(FEEDS).map { it.id }.toSet() - remote.keys

        val writes = mutableListOf<LayerClient.Write>()
        val newBase = HashMap<String, Fields>()
        val merged = HashMap<String, Feed?>()
        val toSubscribe = mutableListOf<Pair<Fields, Boolean>>()
        val toRemove = mutableListOf<Feed>()
        val toArchive = mutableListOf<Pair<Feed, Boolean>>()

        for (key in local.keys + remote.keys + baseRecs.orEmpty().keys) {
            val f = local[key]
            val r = remote[key]
            val present = if (r == null && key !in tombstoned) f != null
            else Merge.present(f != null, baseRecs?.containsKey(key) == true, r != null, first)
            if (!present) {
                if (r != null) writes += LayerClient.Write(FEEDS, key, null)
                if (f != null) toRemove += f
                continue
            }
            if (f == null && r?.get("url") !is String) continue
            val l: Fields = if (f != null) mapOf("archived" to (f.state == Feed.STATE_ARCHIVED)) else r.orEmpty()
            val o = Merge.fields(
                l.filterKeys { it == "archived" }, baseRecs?.get(key), r?.filterKeys { it == "archived" },
                FEED_DEFAULTS, first,
            )
            if (r == null || r["url"] == null) {
                val fields = mutableMapOf<String, Any>("url" to f!!.downloadUrl, "title" to (f.title ?: ""))
                fields["archived"] = o.result["archived"] ?: false
                writes += LayerClient.Write(FEEDS, key, Json.obj(fields))
            } else if (o.toLayer.isNotEmpty()) {
                writes += LayerClient.Write(FEEDS, key, Json.obj(o.toLayer))
            }
            val archived = o.result["archived"] == true
            if (f == null) toSubscribe += r!! to archived
            else if (o.toLocal.isNotEmpty()) toArchive += f to archived
            newBase[key] = o.result
            merged[key] = f
        }

        layer.batch(writes)
        for (f in toRemove) DBWriter.deleteFeed(app, f.id).get()
        for ((f, archived) in toArchive) {
            DBWriter.setFeedState(app, f, if (archived) Feed.STATE_ARCHIVED else Feed.STATE_SUBSCRIBED).get()
        }
        val fetch = mutableListOf<Feed>()
        for ((r, archived) in toSubscribe) {
            val url = r["url"] as? String ?: continue
            val (added, isNew) = subscribe(url, r["title"] as? String, archived, all) ?: continue
            merged[Keys.feed(url)] = added
            feedKeyById[added.id] = Keys.feed(url)
            if (isNew) fetch += added
        }
        // AntennaPod keeps one manual-refresh job and each request replaces the
        // last, so ask once: the one new feed, or everything if several arrived.
        when (fetch.size) {
            0 -> {}
            1 -> FeedUpdateManager.getInstance().runOnce(app, fetch[0])
            else -> FeedUpdateManager.getInstance().runOnce(app)
        }
        base.save(FEEDS, newBase, baseRecs)
        return merged
    }

    /** Subscribe to a podcast added on another device; the caller fetches new ones. Returns (feed, isNew). */
    private fun subscribe(url: String, title: String?, archived: Boolean, all: List<Feed>): Pair<Feed, Boolean>? {
        val state = if (archived) Feed.STATE_ARCHIVED else Feed.STATE_SUBSCRIBED
        val existing = all.firstOrNull { it.downloadUrl == url }
        if (existing != null) {
            DBWriter.setFeedState(app, existing, state).get()
            return existing to false
        }
        val feed = Feed(url, null, title?.ifBlank { null } ?: "Unknown podcast")
        feed.items = ArrayList()
        feed.state = state
        val saved = FeedDatabaseWriter.updateFeed(app, feed, false) ?: return null
        return saved to true
    }

    /** Playback position, played state and last-played time of each episode of [keys]' feeds. */
    private fun syncEpisodes(keys: Set<String>, feeds: Map<String, Feed?>, index: Index) {
        val writes = mutableListOf<LayerClient.Write>()
        val bases = mutableListOf<Triple<String, Map<String, Fields>, Map<String, Fields>?>>()
        val changed = mutableListOf<FeedItem>()
        val playingId = PlaybackPreferences.getCurrentlyPlayingFeedMediaId()
        val playing = PlaybackPreferences.getCurrentPlayerStatus() == PlaybackPreferences.PLAYER_STATUS_PLAYING

        for (key in keys) {
            val feed = feeds[key] ?: continue
            val coll = EPISODES + key
            val remote = Json.records(layer.list(coll))
            val baseRecs = base.load(coll)
            val first = baseRecs == null
            val newBase = HashMap(baseRecs.orEmpty())
            for ((id, item) in index.of(feed)) {
                val media = item.media ?: continue
                val l: Fields = mapOf(
                    "pos" to media.position.toLong(),
                    "played" to item.isPlayed,
                    "playedAt" to (media.lastPlayedTimeHistory?.time ?: 0L),
                )
                val keep = if (playing && media.id == playingId) setOf("pos", "playedAt") else emptySet()
                val remoteNewer = ((remote[id]?.get("playedAt") as? Long) ?: 0L) > (l["playedAt"] as Long)
                val o = Merge.episode(l, media.duration.toLong(), baseRecs?.get(id), remote[id], EP_DEFAULTS, first, keep, remoteNewer)
                if (o.held) Log.i(TAG, "kept local position of ${item.title}: remote ${remote[id]}, local duration ${media.duration}")
                if (o.toLayer.isNotEmpty()) writes += LayerClient.Write(coll, id, Json.obj(o.toLayer))
                if (o.toLocal.isNotEmpty()) {
                    (o.toLocal["pos"] as? Long)?.let { media.position = it.toInt() }
                    (o.toLocal["playedAt"] as? Long)?.let { media.lastPlayedTimeHistory = if (it > 0) Date(it) else null }
                    (o.toLocal["played"] as? Boolean)?.let { item.setPlayed(it) }
                    // Started elsewhere: out of the inbox, as AntennaPod does when you start an episode.
                    if (item.isNew && media.position > 0) item.setPlayed(false)
                    changed += item
                }
                if (o.result.isEmpty()) newBase.remove(id) else newBase[id] = o.result
            }
            bases += Triple(coll, newBase, baseRecs)
        }

        layer.batch(writes)
        if (changed.isNotEmpty()) DBWriter.setItemList(changed).get()
        // The episode loaded in the (paused) player keeps its position in memory and
        // saves it again on play/pause, which would undo a newer position from another
        // device. Move the player itself, not just the database.
        if (changed.isNotEmpty()) Log.i(TAG, "applied ${changed.size} episodes; loaded=$playingId playing=$playing")
        changed.firstOrNull { it.media?.id == playingId }?.media?.let { if (!playing) seekLoadedPlayer(playingId, it.position) }
        for ((coll, recs, old) in bases) base.save(coll, recs, old)
    }

    /**
     * Move the player's paused episode to [position] through its media session
     * (the same "seek" a headset or the notification sends), so it resumes
     * there and doesn't write its old position back on the next pause.
     * Connecting doesn't start playback; if the player has another episode
     * loaded by then, nothing changes.
     */
    /** AntennaPod 3.13 ships two player services and enables one (Media3 by default). */
    private fun playerService(): ComponentName {
        val media3 = ComponentName(app.packageName, "de.danoeh.antennapod.playback.service.Media3PlaybackService")
        val state = app.packageManager.getComponentEnabledSetting(media3)
        val enabled = when (state) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> false
            else -> runCatching { app.packageManager.getServiceInfo(media3, PackageManager.MATCH_DISABLED_COMPONENTS).enabled }.getOrDefault(false)
        }
        return if (enabled) media3 else ComponentName(app, PlaybackService::class.java)
    }

    private fun seekLoadedPlayer(mediaId: Long, position: Int) {
        Log.i(TAG, "loaded episode changed elsewhere: seek to $position")
        main.post {
            var browser: MediaBrowserCompat? = null
            browser = MediaBrowserCompat(app, playerService(), object : MediaBrowserCompat.ConnectionCallback() {
                override fun onConnected() {
                    runCatching {
                        val controller = MediaControllerCompat(app, browser!!.sessionToken)
                        val state = controller.playbackState?.state
                        if (PlaybackPreferences.getCurrentlyPlayingFeedMediaId() == mediaId && state != PlaybackStateCompat.STATE_PLAYING) {
                            controller.transportControls.seekTo(position.toLong())
                            Log.i(TAG, "seeked paused player to $position")
                        }
                    }.onFailure { Log.w(TAG, "seek loaded player", it) }
                    browser?.disconnect()
                }

                override fun onConnectionFailed() { Log.w(TAG, "couldn't reach the player to seek") }
            }, null)
            browser.connect()
        }
    }

    /** The queue: membership and order. */
    private fun syncQueue(feeds: Map<String, Feed?>, index: Index) {
        val queue = DBReader.getQueue()
        val remote = Json.records(layer.list(QUEUE))
        val loaded = base.load(QUEUE)
        val baseRecs = loaded.orEmpty()
        // An empty queue in the layer with no tombstones for what we had means the
        // layer was reset, not that the queue was cleared elsewhere: merge it like a first sync.
        val first = loaded == null || (
            remote.isEmpty() && baseRecs.isNotEmpty() && layer.deleted(QUEUE).none { it.id in baseRecs }
            )

        fun idOf(item: FeedItem): String? {
            val feed = item.feed?.takeIf { Keys.synced(it) } ?: return null
            val ep = Keys.episode(item) ?: return null
            return Keys.feed(feed.downloadUrl) + "." + ep
        }
        val known = HashMap<String, FeedItem>()
        val localOrder = ArrayList<String>()
        for (item in queue) idOf(item)?.let { known[it] = item; localOrder += it }
        val localSet = localOrder.toSet()

        fun resolve(id: String): FeedItem? = known[id] ?: run {
            val feed = feeds[id.substringBefore('.')] ?: return null
            index.of(feed)[id.substringAfter('.')]?.also { known[id] = it }
        }

        val members = HashSet<String>()
        for (id in localOrder + remote.keys + baseRecs.keys) {
            if (id.substringBefore('.') !in feeds) continue // podcast unsubscribed: entry goes
            if (resolve(id) == null) {
                if (id in remote) members += id // not refreshed here yet: keep it as it is
                continue
            }
            if (Merge.present(id in localSet, id in baseRecs, id in remote, first)) members += id
        }

        val current = HashMap<String, String>()
        for (m in members) ((remote[m]?.get("sort") ?: baseRecs[m]?.get("sort")) as? String)?.let { current[m] = it }
        val baseKeys = baseRecs.mapNotNull { (id, f) -> (f["sort"] as? String)?.let { id to it } }.toMap()
        val keys = ListOrder.keys(localOrder, members, current, baseKeys, first)

        val writes = mutableListOf<LayerClient.Write>()
        for (m in members) {
            val r = remote[m]
            val sort = keys.getValue(m)
            if (r == null) {
                val item = known[m]
                val f = mutableMapOf<String, Any>("sort" to sort)
                item?.title?.let { f["title"] = it }
                item?.feed?.title?.let { f["podcast"] = it }
                writes += LayerClient.Write(QUEUE, m, Json.obj(f))
            } else if (r["sort"] != sort) {
                writes += LayerClient.Write(QUEUE, m, JSONObject().put("sort", sort))
            }
        }
        for (id in remote.keys - members) writes += LayerClient.Write(QUEUE, id, null)
        layer.batch(writes)

        // The app's queue: synced entries in layer order; others (local folders, previews) keep their place.
        val target = ArrayList<FeedItem>(ListOrder.order(keys).mapNotNull { known[it] })
        for ((i, item) in queue.withIndex()) if (idOf(item) == null) target.add(minOf(i, target.size), item)
        applyQueue(queue.map { it.id }, target.map { it.id })

        base.save(QUEUE, members.filter { known[it] != null }.associateWith { mapOf<String, Any>("sort" to keys.getValue(it)) }, loaded)
    }

    private fun applyQueue(have: List<Long>, want: List<Long>) {
        if (have == want) return
        val cur = have.toMutableList()
        val drop = cur.filter { it !in want.toSet() }
        if (drop.isNotEmpty()) {
            DBWriter.removeQueueItem(app, false, *drop.toLongArray()).get()
            cur.removeAll(drop.toSet())
        }
        for ((i, id) in want.withIndex()) {
            if (id in cur) continue
            val at = minOf(i, cur.size)
            DBWriter.addQueueItemAt(app, id, at).get()
            cur.add(at, id)
        }
        for (i in want.indices) {
            val c = cur.indexOf(want[i])
            if (c != i && c >= 0) {
                DBWriter.moveQueueItem(c, i, true).get()
                cur.add(i, cur.removeAt(c))
            }
        }
    }
}
