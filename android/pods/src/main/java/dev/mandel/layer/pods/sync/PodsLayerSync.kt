package dev.mandel.layer.pods.sync

import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.LayerError
import dev.mandel.layer.pods.db.FeedShellInput
import dev.mandel.layer.pods.db.LayerEpisodeStateUpdate
import dev.mandel.layer.pods.db.PodsRepository
import dev.mandel.layer.pods.db.QueueEntryRow
import dev.mandel.layer.pods.db.UsageRecord
import dev.mandel.layer.pods.model.AutoDeletePolicy
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.LayerSyncState
import dev.mandel.layer.pods.model.UserAgentMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bidirectional Layer sync engine for Pods:
 * - Shares `antennapod.feed`, `antennapod.ep.<feedId>` (with additive `t`, `pub`, `dur`),
 *   and `antennapod.queue` via a one-time `LayerClient.requestAccess("antennapod.", write = true)` grant.
 * - Owns `pods.usage` (`<feedId>~<deviceTag>`) and `pods.feedpref` (`<feedId>`).
 * - Applies rules-timeline duration-delta handoff safety (`Merge.adjustPositionForDurationDelta`).
 */
class PodsLayerSync(
    context: Context,
    private val repo: PodsRepository,
    private val currentlyPlayingMediaId: () -> String?,
    private val onNewSubscriptionsFromLayer: (List<String>) -> Unit,
) {
    private val app = context.applicationContext
    private val client = LayerClient(app)
    private val base = BaseStore(File(app.filesDir, "layer"))
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "pods-layer-sync") }
    private val main = Handler(Looper.getMainLooper())
    private val scheduled = AtomicBoolean(false)

    val deviceTag: String by lazy {
        val androidId = runCatching {
            Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val raw = "${Build.MODEL}-$androidId"
        Keys.feed(raw).take(8)
    }

    private val _state = MutableStateFlow(LayerSyncState())
    val state: StateFlow<LayerSyncState> = _state.asStateFlow()

    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            schedulePass(delayMs = 300L)
        }
    }

    private var observing = false
    private val observedEpColls = HashSet<String>()
    private val autoRefreshTriggeredIds = HashSet<String>()

    fun start() {
        if (!observing) {
            observing = true
            val cr = app.contentResolver
            for (coll in listOf(Keys.COLL_FEED, Keys.COLL_QUEUE, Keys.COLL_USAGE, Keys.COLL_FEEDPREF)) {
                runCatching { cr.registerContentObserver(LayerClient.uri(coll), false, observer) }
            }
        }
        observeFeedEpisodeCollections(repo.getAllFeeds(includeArchived = true).map { it.id })
        schedulePass(delayMs = 0L)
    }

    private fun observeFeedEpisodeCollections(feedIds: List<String>) {
        val cr = app.contentResolver
        synchronized(observedEpColls) {
            for (fid in feedIds) {
                val coll = Keys.epColl(fid)
                if (observedEpColls.add(coll)) {
                    runCatching { cr.registerContentObserver(LayerClient.uri(coll), false, observer) }
                }
            }
        }
    }

    fun requestAccess() {
        exec.execute {
            try {
                client.requestAccess(
                    prefix = "antennapod.",
                    write = true,
                    reason = "Sync podcast subscriptions, playback progress, and queue with AntennaPod L",
                )
                refreshStatusLocked(grantedOverride = null)
            } catch (e: LayerError) {
                Log.w(TAG, "requestAccess failed: ${e.message}")
                _state.value = _state.value.copy(
                    available = !isUnavailableError(e),
                    error = e.message,
                )
            }
        }
    }

    fun schedulePass(delayMs: Long = 2_000L) {
        if (!scheduled.compareAndSet(false, true)) return
        main.postDelayed({
            scheduled.set(false)
            exec.execute { runPassLocked() }
        }, delayMs)
    }

    fun pushUsageRecord(record: UsageRecord) {
        exec.execute {
            runCatching {
                client.set(Keys.COLL_USAGE, record.recordId, record.toJson())
            }
        }
    }

    fun pushFeedPrefs(prefs: FeedPrefs) {
        exec.execute {
            runCatching {
                client.set(Keys.COLL_FEEDPREF, prefs.feedId, feedPrefsToJson(prefs))
            }
        }
    }

    private fun runPassLocked() {
        try {
            // Check Layer availability first
            val status = client.status()
            val now = System.currentTimeMillis()
            val stale = status.stale(now)

            // Sync Pods-owned collections first (always allowed for dev.mandel.layer.pods)
            runCatching {
                client.describe(Keys.COLL_FEEDPREF, "Pods", listOf("feedId"), listOf("autoDeletePolicy"))
            }
            syncUsageLocked()
            syncFeedPrefsLocked()

            // Now attempt antennapod.* (requires one-time owner grant)
            val remoteFeedsObj = try {
                client.list(Keys.COLL_FEED)
            } catch (e: LayerError) {
                if (isDeniedError(e)) {
                    _state.value = LayerSyncState(
                        granted = false,
                        available = true,
                        stale = stale,
                        lastOkAt = status.lastOkAt,
                        error = null,
                    )
                    return
                }
                throw e
            }

            val newlySubscribed = syncFeedsLocked(remoteFeedsObj)
            _state.value = LayerSyncState(
                granted = true,
                available = true,
                stale = stale,
                lastOkAt = status.lastOkAt,
                error = if (stale) status.error else null,
            )

            // Trigger eager RSS refresh immediately after feeds land — do NOT block behind
            // syncing historical antennapod.ep.* collections across all 79+ feeds!
            val toRefresh = selectFeedsForPostSyncRefresh(
                newlySubscribedIds = newlySubscribed,
                unfetchedActiveFeedIds = repo.getUnfetchedFeedIds(),
                alreadyTriggeredIds = autoRefreshTriggeredIds,
            )
            if (toRefresh.isNotEmpty()) {
                onNewSubscriptionsFromLayer(toRefresh)
            }

            val allFeeds = repo.getAllFeeds(includeArchived = true, includeDeleted = false)
            observeFeedEpisodeCollections(allFeeds.map { it.id })
            for (feed in allFeeds) {
                syncFeedEpisodesLocked(feed.id)
            }
            syncQueueLocked()
        } catch (e: LayerError) {
            val unavail = isUnavailableError(e)
            Log.w(TAG, "sync pass failed: ${e.message}")
            _state.value = _state.value.copy(
                available = !unavail,
                error = if (unavail) null else e.message,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "sync pass error", t)
        }
    }

    private fun syncFeedsLocked(remoteObj: JSONObject): List<String> {
        val coll = Keys.COLL_FEED
        val baseRecs = base.load(coll)
        val first = baseRecs == null
        val remoteRecs = LayerJson.records(remoteObj)
        val tombstones = runCatching { client.deleted(coll).map { it.id }.toSet() }.getOrDefault(emptySet())

        val localAll = repo.getAllFeeds(includeArchived = true, includeDeleted = true)
        val localLive = localAll.associateBy { it.id }
        val localLiveVisible = repo.getAllFeeds(includeArchived = true, includeDeleted = false).associateBy { it.id }

        val allIds = localLive.keys + baseRecs.orEmpty().keys + remoteRecs.keys
        val writes = mutableListOf<LayerClient.Write>()
        val newBase = mutableMapOf<String, Fields>()
        val shellsToUpsert = mutableListOf<FeedShellInput>()
        val newlyAddedFeedIds = mutableListOf<String>()

        for (id in allIds) {
            val localFeed = localLiveVisible[id]
            val wasDeletedLocally = localLive.containsKey(id) && localFeed == null
            val inLocal = localFeed != null
            val inBase = baseRecs?.containsKey(id) == true
            val inRemote = remoteRecs.containsKey(id)

            val shouldExist = when {
                wasDeletedLocally && inBase -> false
                !inRemote && inBase && id !in tombstones -> inLocal // empty/reset layer safety
                else -> Merge.present(inLocal, inBase, inRemote, first)
            }

            if (!shouldExist) {
                if (inLocal) repo.softDeleteFeed(id)
                if (inRemote) writes += LayerClient.Write(coll, id, null)
                continue
            }

            val localFields: Fields = if (localFeed != null) {
                buildMap {
                    put("url", localFeed.url)
                    put("title", localFeed.title)
                    if (localFeed.archived) put("archived", true)
                }
            } else emptyMap()

            val outcome = Merge.fields(
                local = localFields,
                base = baseRecs?.get(id),
                remote = remoteRecs[id],
                defaults = FEED_DEFAULTS,
                first = first,
            )
            newBase[id] = outcome.result
            if (outcome.toLayer.isNotEmpty()) {
                writes += LayerClient.Write(coll, id, LayerJson.obj(outcome.toLayer))
            }

            val mergedUrl = (outcome.result["url"] as? String).orEmpty()
            val mergedTitle = (outcome.result["title"] as? String).orEmpty()
            val mergedArchived = (outcome.result["archived"] as? Boolean) == true
            if (mergedUrl.isNotEmpty() && (!inLocal || outcome.toLocal.isNotEmpty())) {
                shellsToUpsert += FeedShellInput(url = mergedUrl, title = mergedTitle, archived = mergedArchived)
                if (!inLocal) newlyAddedFeedIds += id
            }
        }

        if (shellsToUpsert.isNotEmpty()) {
            repo.upsertFeedShellsBatch(shellsToUpsert)
        }
        if (writes.isNotEmpty()) client.batch(writes)
        base.save(coll, newBase, baseRecs)
        return newlyAddedFeedIds
    }

    private fun syncFeedEpisodesLocked(feedId: String) {
        val coll = Keys.epColl(feedId)
        val remoteObj = runCatching { client.list(coll) }.getOrNull() ?: return
        val remoteRecs = LayerJson.records(remoteObj)
        val baseRecs = base.load(coll)
        val first = baseRecs == null

        val localTouched = repo.getTouchedEpisodesForFeed(feedId).associateBy { it.id }
        val allIds = localTouched.keys + baseRecs.orEmpty().keys + remoteRecs.keys
        if (allIds.isEmpty()) return

        val playingMediaId = currentlyPlayingMediaId()
        val writes = mutableListOf<LayerClient.Write>()
        val newBase = mutableMapOf<String, Fields>()
        val epUpdates = mutableListOf<LayerEpisodeStateUpdate>()

        for (epId in allIds) {
            val localEp = localTouched[epId] ?: repo.getEpisode(feedId, epId)
            val remote = remoteRecs[epId]
            val localFields: Fields = if (localEp != null && (localEp.played || localEp.positionMs > 0L || localEp.playedAt > 0L)) {
                buildMap {
                    if (localEp.positionMs > 0L) put("pos", localEp.positionMs)
                    if (localEp.played) put("played", true)
                    if (localEp.playedAt > 0L) put("playedAt", localEp.playedAt)
                    if (localEp.effectiveDurationMs > 0L) put("dur", localEp.effectiveDurationMs)
                    if (localEp.title.isNotBlank()) put("t", localEp.title)
                    if (localEp.publishedAt > 0L) put("pub", localEp.publishedAt)
                }
            } else emptyMap()

            if (localFields.isEmpty() && remote == null) continue

            val localPlayedAt = (localFields["playedAt"] as? Long) ?: 0L
            val remotePlayedAt = (remote?.get("playedAt") as? Long) ?: 0L
            val keepLocal = if (playingMediaId == Keys.queueId(feedId, epId)) setOf("pos") else emptySet()

            val outcome = Merge.fields(
                local = localFields,
                base = baseRecs?.get(epId),
                remote = remote,
                defaults = EP_DEFAULTS,
                first = first,
                keepLocal = keepLocal,
                remoteNewer = remotePlayedAt > localPlayedAt,
            )

            // Never wipe local progress if remote record is absent
            if (remote == null && localFields.isEmpty()) continue

            newBase[epId] = outcome.result
            if (outcome.toLayer.isNotEmpty()) {
                writes += LayerClient.Write(coll, epId, LayerJson.obj(outcome.toLayer))
            }

            if (outcome.toLocal.isNotEmpty() || (localEp == null && remote != null)) {
                val rawPos = (outcome.result["pos"] as? Long) ?: 0L
                val remoteDur = (remote?.get("dur") as? Long) ?: 0L
                val localDur = localEp?.effectiveDurationMs ?: 0L
                val safePos = if (outcome.toLocal.containsKey("pos")) {
                    Merge.adjustPositionForDurationDelta(rawPos, remoteDur, localDur)
                } else rawPos

                val played = (outcome.result["played"] as? Boolean) == true
                val playedAt = (outcome.result["playedAt"] as? Long) ?: 0L
                val title = (outcome.result["t"] as? String)
                val pub = (outcome.result["pub"] as? Long) ?: 0L
                val dur = (outcome.result["dur"] as? Long) ?: 0L

                epUpdates += LayerEpisodeStateUpdate(
                    episodeId = epId,
                    positionMs = safePos,
                    played = played,
                    playedAt = playedAt,
                    programmeDurationMs = dur,
                    title = title,
                    publishedAt = pub,
                )
            }
        }

        if (epUpdates.isNotEmpty()) {
            repo.upsertLayerEpisodeStatesBatch(feedId, epUpdates)
        }
        if (writes.isNotEmpty()) client.batch(writes)
        base.save(coll, newBase, baseRecs)
    }

    private fun syncQueueLocked() {
        val coll = Keys.COLL_QUEUE
        val remoteObj = runCatching { client.list(coll) }.getOrNull() ?: return
        val remoteRecs = LayerJson.records(remoteObj)
        val baseRecs = base.load(coll)
        val first = baseRecs == null

        val localRows = repo.getQueueEntries()
        val localById = localRows.associateBy { it.queueId }
        val allIds = localById.keys + baseRecs.orEmpty().keys + remoteRecs.keys

        val members = mutableSetOf<String>()
        for (id in allIds) {
            if (Merge.present(id in localById, baseRecs?.containsKey(id) == true, id in remoteRecs, first)) {
                members += id
            }
        }

        val currentKeys = mutableMapOf<String, String>()
        for (id in members) {
            val k = (remoteRecs[id]?.get("sort") as? String)
                ?: (baseRecs?.get(id)?.get("sort") as? String)
            if (!k.isNullOrEmpty()) currentKeys[id] = k
        }
        val baseKeys = baseRecs.orEmpty().mapNotNull { (id, f) ->
            (f["sort"] as? String)?.let { id to it }
        }.toMap()

        val resolvedKeys = ListOrder.keys(
            localOrder = localRows.map { it.queueId },
            members = members,
            keys = currentKeys,
            baseKeys = baseKeys,
            first = first,
        )

        val writes = mutableListOf<LayerClient.Write>()
        val newBase = mutableMapOf<String, Fields>()
        val finalRows = mutableListOf<QueueEntryRow>()

        // Deletes
        for (id in remoteRecs.keys) {
            if (id !in members) writes += LayerClient.Write(coll, id, null)
        }

        for (id in ListOrder.order(resolvedKeys)) {
            val (feedId, epId) = Keys.parseQueueId(id) ?: continue
            val sort = resolvedKeys.getValue(id)
            val localRow = localById[id]
            val remote = remoteRecs[id]
            val title = localRow?.title?.takeIf { it.isNotBlank() }
                ?: (remote?.get("title") as? String).orEmpty()
            val podcast = localRow?.podcast?.takeIf { it.isNotBlank() }
                ?: (remote?.get("podcast") as? String).orEmpty()

            val fields = buildMap<String, Any> {
                put("sort", sort)
                if (title.isNotEmpty()) put("title", title)
                if (podcast.isNotEmpty()) put("podcast", podcast)
            }
            newBase[id] = fields
            if (remote == null || remote["sort"] != sort || (title.isNotEmpty() && remote["title"] != title)) {
                writes += LayerClient.Write(coll, id, LayerJson.obj(fields))
            }
            finalRows += QueueEntryRow(feedId, epId, sort, title, podcast)
        }

        if (writes.isNotEmpty()) client.batch(writes)
        if (finalRows.map { it.queueId to it.sortKey } != localRows.map { it.queueId to it.sortKey }) {
            repo.replaceQueueFromSync(finalRows)
        }
        base.save(coll, newBase, baseRecs)
    }

    private fun syncUsageLocked() {
        val remote = runCatching { client.list(Keys.COLL_USAGE) }.getOrNull() ?: return
        for (recordId in remote.keys()) {
            val obj = remote.optJSONObject(recordId) ?: continue
            val rec = UsageRecord.fromJson(recordId, obj) ?: continue
            // Adopt other devices' histograms (and our own if newer)
            if (rec.deviceTag != deviceTag) {
                repo.upsertUsageFromLayer(rec)
            }
        }
    }

    private fun syncFeedPrefsLocked() {
        val remote = runCatching { client.list(Keys.COLL_FEEDPREF) }.getOrNull() ?: return
        val local = repo.getAllFeedPrefs()
        for (feedId in remote.keys()) {
            val obj = remote.optJSONObject(feedId) ?: continue
            val parsed = jsonToFeedPrefs(feedId, obj)
            if (local[feedId] == null) {
                repo.upsertFeedPrefs(parsed)
            }
        }
    }

    private fun refreshStatusLocked(grantedOverride: Boolean?) {
        runCatching {
            val st = client.status()
            val now = System.currentTimeMillis()
            _state.value = _state.value.copy(
                granted = grantedOverride ?: _state.value.granted,
                available = true,
                stale = st.stale(now),
                lastOkAt = st.lastOkAt,
                error = if (st.stale(now)) st.error else null,
            )
        }
    }

    companion object {
        private const val TAG = "PodsLayerSync"

        private val FEED_DEFAULTS: Fields = mapOf("url" to "", "title" to "", "archived" to false)
        private val EP_DEFAULTS: Fields = mapOf(
            "pos" to 0L,
            "played" to false,
            "playedAt" to 0L,
            "dur" to 0L,
            "t" to "",
            "pub" to 0L,
        )

        private fun isDeniedError(e: LayerError): Boolean {
            val m = e.message?.lowercase().orEmpty()
            return m.contains("denied") || m.contains("access") || m.contains("permission") || m.contains("grant")
        }

        private fun isUnavailableError(e: LayerError): Boolean {
            val m = e.message?.lowercase().orEmpty()
            return m.contains("unavailable")
        }

        /**
         * Selects feeds that need an eager post-Layer-import RSS refresh:
         * any newly subscribed feeds plus any active feeds that have never been fetched (`lastRefreshAt == 0L`),
         * excluding IDs already triggered during this session so repeated sync passes don't double-trigger.
         */
        internal fun selectFeedsForPostSyncRefresh(
            newlySubscribedIds: List<String>,
            unfetchedActiveFeedIds: List<String>,
            alreadyTriggeredIds: MutableSet<String>,
        ): List<String> {
            val out = LinkedHashSet<String>()
            for (id in newlySubscribedIds) {
                if (alreadyTriggeredIds.add(id)) out.add(id)
            }
            for (id in unfetchedActiveFeedIds) {
                if (alreadyTriggeredIds.add(id)) out.add(id)
            }
            return out.toList()
        }

        fun feedPrefsToJson(p: FeedPrefs): JSONObject = JSONObject()
            .put("feedId", p.feedId)
            .put("autoDownload", p.autoDownload)
            .put("keepCount", p.keepCount)
            .put("autoDeletePolicy", p.autoDeletePolicy.wire)
            .put("removeAds", p.removeAds)
            .put("userAgent", p.userAgent.wire)
            .put("pinnedExactWake", p.pinnedExactWake)

        fun jsonToFeedPrefs(feedId: String, o: JSONObject): FeedPrefs = FeedPrefs(
            feedId = feedId,
            autoDownload = o.optBoolean("autoDownload", false),
            keepCount = o.optInt("keepCount", 3).coerceAtLeast(1),
            autoDeletePolicy = AutoDeletePolicy.fromWire(o.optString("autoDeletePolicy")),
            removeAds = o.optBoolean("removeAds", true),
            userAgent = UserAgentMode.fromWire(o.optString("userAgent")),
            pinnedExactWake = o.optBoolean("pinnedExactWake", false),
        )
    }
}
