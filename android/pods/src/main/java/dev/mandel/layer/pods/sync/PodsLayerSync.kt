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
import dev.mandel.layer.pods.db.PodsLocalPrefs
import dev.mandel.layer.pods.db.PodsRepository
import dev.mandel.layer.pods.db.UsageRecord
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.LayerSyncState
import dev.mandel.layer.pods.model.ShowDefaults
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bidirectional Layer sync engine for Pods:
 * - Shares `antennapod.feed` and `antennapod.ep.<feedId>` (with additive `t`, `pub`, `dur`)
 *   via a one-time `LayerClient.requestAccess("antennapod.", write = true)` grant.
 *   (`antennapod.queue` is intentionally ignored and left untouched in Layer.)
 * - Owns `pods.usage` (`<feedId>~<deviceTag>`) and `pods.feedpref` (`<feedId>`).
 * - Applies rules-timeline duration-delta handoff safety (`Merge.adjustPositionForDurationDelta`).
 */
class PodsLayerSync(
    context: Context,
    private val repo: PodsRepository,
    private val localPrefs: PodsLocalPrefs,
    private val currentlyPlayingMediaId: () -> String?,
    private val onNewSubscriptionsFromLayer: (List<String>) -> Unit,
) {
    private val app = context.applicationContext
    private val client = LayerClient(app)
    private val base: BaseStore by lazy { BaseStore(File(app.filesDir, "layer")) }
    private val feedPrefsBase: FeedPrefsBaseStore by lazy { FeedPrefsBaseStore(File(app.filesDir, "layer")) }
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

    private val _state = MutableStateFlow(
        LayerSyncState(
            granted = localPrefs.layerGranted,
            checked = localPrefs.layerGranted,
        ),
    )
    val state: StateFlow<LayerSyncState> = _state.asStateFlow()

    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            schedulePass(delayMs = 300L)
        }
    }

    private var observing = false
    private val observedEpColls = HashSet<String>()
    private val autoRefreshTriggeredIds = HashSet<String>()

    /**
     * Off-main startup: registers ContentObservers and schedules the initial Layer sync pass
     * without touching SQLite or Binder on the main thread.
     */
    fun start(initialPassDelayMs: Long = 250L) {
        exec.execute {
            if (!observing) {
                observing = true
                val cr = app.contentResolver
                for (coll in listOf(Keys.COLL_FEED, Keys.COLL_USAGE, Keys.COLL_FEEDPREF, Keys.COLL_DEFAULTS)) {
                    runCatching { cr.registerContentObserver(LayerClient.uri(coll), false, observer) }
                }
            }
            runCatching {
                observeFeedEpisodeCollections(repo.getAllFeedIds(includeArchived = true))
            }
            schedulePass(delayMs = initialPassDelayMs)
        }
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

    /**
     * Checks whether `antennapod.` access is already granted before requesting access,
     * preventing duplicate prompts when the grant already exists across app reinstalls.
     */
    fun requestAccess() {
        exec.execute {
            try {
                // Verify live with Layer before issuing a new request
                val alreadyGranted = runCatching { client.list(Keys.COLL_FEED) }.isSuccess
                if (alreadyGranted) {
                    localPrefs.layerGranted = true
                    refreshStatusLocked(grantedOverride = true)
                    schedulePass(delayMs = 0L)
                    return@execute
                }
                client.requestAccess(
                    prefix = "antennapod.",
                    write = true,
                    reason = "Sync subscriptions and listening progress across devices",
                )
                refreshStatusLocked(grantedOverride = null)
            } catch (e: LayerError) {
                Log.w(TAG, "requestAccess failed: ${e.message}")
                _state.value = _state.value.copy(
                    available = !isUnavailableError(e),
                    checked = true,
                    error = e.message,
                )
            }
        }
    }

    /** Synchronous check (for background thread in Activity) whether Layer already grants `antennapod.`. */
    fun hasGrantNow(): Boolean {
        val ok = runCatching { client.list(Keys.COLL_FEED) }.isSuccess
        if (ok) {
            localPrefs.layerGranted = true
            _state.value = _state.value.copy(granted = true, available = true, checked = true, error = null)
        }
        return ok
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

    fun pushShowDefaults(
        previous: ShowDefaults,
        next: ShowDefaults,
        timestamps: ShowDefaultsTimestamps,
    ) {
        val diff = PrefsSyncMerge.showDefaultsDiffJson(previous, next, timestamps) ?: return
        exec.execute {
            runCatching {
                client.set(Keys.COLL_DEFAULTS, Keys.ID_GLOBAL_DEFAULTS, diff)
            }
        }
    }

    fun pushFeedPrefs(
        previous: FeedPrefs,
        next: FeedPrefs,
        updatedAt: Long = System.currentTimeMillis(),
    ) {
        val diff = PrefsSyncMerge.feedPrefsDiffJson(previous, next, updatedAt = updatedAt) ?: return
        exec.execute {
            val ok = runCatching {
                client.set(Keys.COLL_FEEDPREF, next.feedId, diff)
            }.isSuccess
            if (ok) {
                runCatching { feedPrefsBase.patchSingle(next) }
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
                client.describe(Keys.COLL_DEFAULTS, "Pods", listOf("id"), listOf("autoDeletePolicy"))
                client.describe(Keys.COLL_FEEDPREF, "Pods", listOf("feedId"), listOf("autoDeletePolicy"))
            }
            syncUsageLocked()
            syncShowDefaultsLocked()
            syncFeedPrefsLocked()

            // Now attempt antennapod.* (requires one-time owner grant)
            val remoteFeedsObj = try {
                client.list(Keys.COLL_FEED)
            } catch (e: LayerError) {
                if (isDeniedError(e)) {
                    localPrefs.layerGranted = false
                    _state.value = LayerSyncState(
                        granted = false,
                        available = true,
                        checked = true,
                        stale = stale,
                        lastOkAt = status.lastOkAt,
                        error = null,
                    )
                    return
                }
                throw e
            }

            // Persist & publish granted=true immediately (before feed/episode sync work)
            localPrefs.layerGranted = true
            _state.value = LayerSyncState(
                granted = true,
                available = true,
                checked = true,
                stale = stale,
                lastOkAt = status.lastOkAt,
                error = if (stale) status.error else null,
            )

            val newlySubscribed = syncFeedsLocked(remoteFeedsObj)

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

            val allFeedIds = repo.getAllFeedIds(includeArchived = true, includeDeleted = false)
            observeFeedEpisodeCollections(allFeedIds)
            for (feedId in allFeedIds) {
                syncFeedEpisodesLocked(feedId)
            }
        } catch (e: LayerError) {
            val unavail = isUnavailableError(e)
            Log.w(TAG, "sync pass failed: ${e.message}")
            _state.value = _state.value.copy(
                available = !unavail,
                checked = true,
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

        val loadedMediaId = currentlyPlayingMediaId()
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
            val keepLocal = keepLocalFieldsForEpisode(loadedMediaId, feedId, epId)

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
                    expectedLocalPlayedAt = localEp?.playedAt ?: 0L,
                )
            }
        }

        if (epUpdates.isNotEmpty()) {
            repo.upsertLayerEpisodeStatesBatch(feedId, epUpdates)
        }
        if (writes.isNotEmpty()) client.batch(writes)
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

    private fun syncShowDefaultsLocked() {
        val remoteAll = runCatching { client.list(Keys.COLL_DEFAULTS) }.getOrNull() ?: return
        val remoteObj = remoteAll.optJSONObject(Keys.ID_GLOBAL_DEFAULTS)
        val local = repo.getShowDefaultsRecord()
        val outcome = PrefsSyncMerge.mergeShowDefaults(local = local, remoteJson = remoteObj)
        if (outcome.writeLocal) {
            repo.upsertShowDefaults(
                defaults = outcome.merged.defaults,
                timestamps = outcome.merged.timestamps,
            )
            localPrefs.playbackSpeed = outcome.merged.defaults.playbackSpeed
        }
        outcome.toLayer?.let { payload ->
            runCatching { client.set(Keys.COLL_DEFAULTS, Keys.ID_GLOBAL_DEFAULTS, payload) }
        }
    }

    private fun syncFeedPrefsLocked() {
        val remoteAll = runCatching { client.list(Keys.COLL_FEEDPREF) }.getOrNull() ?: return
        val baseRecs = feedPrefsBase.load()
        val first = baseRecs == null
        val localRecs = repo.getAllFeedPrefsRecords()
        val remoteIds = buildSet {
            for (k in remoteAll.keys()) add(k)
        }
        val allIds = localRecs.keys + baseRecs.orEmpty().keys + remoteIds
        if (allIds.isEmpty()) return

        val writes = mutableListOf<LayerClient.Write>()
        val newBase = mutableMapOf<String, FeedPrefs>()
        val now = System.currentTimeMillis()

        for (feedId in allIds) {
            val remoteObj = remoteAll.optJSONObject(feedId)
            val remoteRec = remoteObj?.let { PrefsSyncMerge.jsonToFeedPrefsRecord(feedId, it) }
            val outcome = PrefsSyncMerge.mergeFeedPrefs(
                feedId = feedId,
                local = localRecs[feedId],
                base = baseRecs?.get(feedId),
                remote = remoteRec,
                remoteRawJson = remoteObj,
                first = first,
                now = now,
            )
            newBase[feedId] = outcome.merged
            if (outcome.writeLocal) {
                repo.upsertFeedPrefs(outcome.merged, now = outcome.mergedUpdatedAt)
            }
            outcome.toLayer?.let { payload ->
                writes += LayerClient.Write(Keys.COLL_FEEDPREF, feedId, payload)
            }
        }

        if (writes.isNotEmpty()) {
            runCatching { client.batch(writes) }
        }
        feedPrefsBase.save(newBase, baseRecs)
    }

    private fun refreshStatusLocked(grantedOverride: Boolean?) {
        runCatching {
            val st = client.status()
            val now = System.currentTimeMillis()
            _state.value = _state.value.copy(
                granted = grantedOverride ?: _state.value.granted,
                available = true,
                checked = true,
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
         * Protects the currently loaded episode's position (whether playing OR paused!)
         * from being overwritten by a concurrent Layer sync pass (M15).
         */
        internal fun keepLocalFieldsForEpisode(
            loadedMediaId: String?,
            feedId: String,
            episodeId: String,
        ): Set<String> =
            if (loadedMediaId != null && loadedMediaId == Keys.queueId(feedId, episodeId)) {
                setOf("pos")
            } else {
                emptySet()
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

        fun feedPrefsToJson(p: FeedPrefs): JSONObject = PrefsSyncMerge.feedPrefsToJson(p)

        fun jsonToFeedPrefs(feedId: String, o: JSONObject): FeedPrefs =
            PrefsSyncMerge.jsonToFeedPrefsRecord(feedId, o).prefs
    }
}
