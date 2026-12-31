package dev.mandel.layer.pods.sync

import dev.mandel.layer.pods.model.StarState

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
import dev.mandel.layer.pods.db.TasteRepository
import dev.mandel.layer.pods.db.UsageRecord
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.LayerSyncState
import dev.mandel.layer.pods.model.ShowDefaults
import dev.mandel.layer.pods.model.TasteProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-level Layer IPC & observer boundary so [PodsLayerSync] can be unit-tested
 * deterministically on the JVM without Robolectric or an installed Layer APK.
 */
internal interface LayerSyncTransport {
    fun isProviderInstalled(): Boolean
    fun registerObserver(coll: String, onChange: () -> Unit)
    fun unregisterAllObservers()
    fun status(): LayerClient.SyncStatus
    fun describe(coll: String, app: String, title: List<String>, subtitle: List<String>)
    fun list(coll: String): JSONObject
    fun set(coll: String, id: String, fields: JSONObject, lazy: Boolean = false)
    fun batch(writes: List<LayerClient.Write>)
    fun deleted(coll: String): List<LayerClient.Removed>
    fun requestAccess(prefix: String, write: Boolean, reason: String)
}

internal class AndroidLayerSyncTransport(context: Context) : LayerSyncTransport {
    private val app = context.applicationContext
    private val client = LayerClient(app)
    private val main = Handler(Looper.getMainLooper())
    private var observer: ContentObserver? = null
    private val callbacks = ConcurrentHashMap<String, () -> Unit>()
    @Volatile private var fallbackCallback: (() -> Unit)? = null

    override fun isProviderInstalled(): Boolean = LayerClient.isAvailable(app)

    override fun registerObserver(coll: String, onChange: () -> Unit) {
        callbacks[coll] = onChange
        if (fallbackCallback == null) fallbackCallback = onChange
        val obs = observer ?: object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) {
                fallbackCallback?.invoke()
            }

            override fun onChange(selfChange: Boolean, uri: android.net.Uri?) {
                val changedColl = uri?.lastPathSegment
                val cb = if (changedColl != null) callbacks[changedColl] else null
                (cb ?: fallbackCallback)?.invoke()
            }
        }.also { observer = it }
        runCatching {
            app.contentResolver.registerContentObserver(LayerClient.uri(coll), false, obs)
        }
    }

    override fun unregisterAllObservers() {
        val obs = observer ?: return
        observer = null
        callbacks.clear()
        fallbackCallback = null
        runCatching { app.contentResolver.unregisterContentObserver(obs) }
    }

    override fun status(): LayerClient.SyncStatus = client.status()

    override fun describe(coll: String, app: String, title: List<String>, subtitle: List<String>) {
        client.describe(coll, app, title, subtitle)
    }

    override fun list(coll: String): JSONObject = client.list(coll)

    override fun set(coll: String, id: String, fields: JSONObject, lazy: Boolean) {
        client.set(coll, id, fields, lazy = lazy)
    }

    override fun batch(writes: List<LayerClient.Write>) {
        client.batch(writes)
    }

    override fun deleted(coll: String): List<LayerClient.Removed> = client.deleted(coll)

    override fun requestAccess(prefix: String, write: Boolean, reason: String) {
        client.requestAccess(prefix = prefix, write = write, reason = reason)
    }
}

/** Local persistence boundary for [PodsLayerSync] (production backed by SQLite + SharedPreferences). */
internal interface PodsSyncLocalStore {
    fun starChanges(): Map<String, StarState> = emptyMap()
    fun applyStar(feedId: String, episodeId: String, state: StarState) {}
    var layerGranted: Boolean
    fun setPlaybackSpeed(speed: Float)
    fun getAllFeedIds(includeArchived: Boolean, includeDeleted: Boolean = false): List<String>
    fun getAllFeeds(includeArchived: Boolean, includeDeleted: Boolean = false): List<Feed>
    fun softDeleteFeed(feedId: String)
    fun upsertFeedShellsBatch(shells: List<FeedShellInput>)
    fun getUnfetchedFeedIds(): List<String>
    fun getTouchedEpisodesForFeed(feedId: String): List<Episode>
    fun getEpisode(feedId: String, episodeId: String): Episode?
    fun upsertLayerEpisodeStatesBatch(feedId: String, updates: List<LayerEpisodeStateUpdate>)
    fun upsertUsageFromLayer(record: UsageRecord)
    fun getShowDefaultsRecord(): ShowDefaultsRecord
    fun upsertShowDefaults(defaults: ShowDefaults, timestamps: ShowDefaultsTimestamps)
    fun getAllFeedPrefsRecords(): Map<String, FeedPrefsRecord>
    fun upsertFeedPrefs(prefs: FeedPrefs, now: Long)
    fun getTasteProfile(): TasteProfile? = null
    fun upsertSyncedTasteProfile(profile: TasteProfile) {}
}

internal class RepoPodsSyncLocalStore(
    private val repo: PodsRepository,
    private val localPrefs: PodsLocalPrefs,
    private val tasteRepo: TasteRepository? = null,
) : PodsSyncLocalStore {
    override fun starChanges() = repo.getStarChanges()
    override fun applyStar(feedId: String, episodeId: String, state: StarState) {
        repo.setEpisodeStarred(feedId, episodeId, state.starred, state.changedAt)
    }

    override var layerGranted: Boolean
        get() = localPrefs.layerGranted
        set(value) { localPrefs.layerGranted = value }

    override fun setPlaybackSpeed(speed: Float) {
        localPrefs.playbackSpeed = speed
    }

    override fun getAllFeedIds(includeArchived: Boolean, includeDeleted: Boolean): List<String> =
        repo.getAllFeedIds(includeArchived = includeArchived, includeDeleted = includeDeleted)

    override fun getAllFeeds(includeArchived: Boolean, includeDeleted: Boolean): List<Feed> =
        repo.getAllFeeds(includeArchived = includeArchived, includeDeleted = includeDeleted)

    override fun softDeleteFeed(feedId: String) = repo.softDeleteFeed(feedId)

    override fun upsertFeedShellsBatch(shells: List<FeedShellInput>) {
        repo.upsertFeedShellsBatch(shells)
    }

    override fun getUnfetchedFeedIds(): List<String> = repo.getUnfetchedFeedIds()

    override fun getTouchedEpisodesForFeed(feedId: String): List<Episode> = repo.getTouchedEpisodesForFeed(feedId)

    override fun getEpisode(feedId: String, episodeId: String): Episode? = repo.getEpisode(feedId, episodeId)

    override fun upsertLayerEpisodeStatesBatch(feedId: String, updates: List<LayerEpisodeStateUpdate>) =
        repo.upsertLayerEpisodeStatesBatch(feedId, updates)

    override fun upsertUsageFromLayer(record: UsageRecord) = repo.upsertUsageFromLayer(record)

    override fun getShowDefaultsRecord(): ShowDefaultsRecord = repo.getShowDefaultsRecord()

    override fun upsertShowDefaults(defaults: ShowDefaults, timestamps: ShowDefaultsTimestamps) {
        repo.upsertShowDefaults(defaults = defaults, timestamps = timestamps)
    }

    override fun getAllFeedPrefsRecords(): Map<String, FeedPrefsRecord> = repo.getAllFeedPrefsRecords()

    override fun upsertFeedPrefs(prefs: FeedPrefs, now: Long) = repo.upsertFeedPrefs(prefs, now = now)

    override fun getTasteProfile(): TasteProfile? = tasteRepo?.getProfile()

    override fun upsertSyncedTasteProfile(profile: TasteProfile) {
        tasteRepo?.upsertSyncedProfile(profile)
    }
}

/**
 * Bidirectional, strictly optional Layer sync engine for Pods:
 * - When `dev.mandel.layer` is NOT installed: registers zero ContentObservers, makes zero Binder
 *   calls, logs zero warnings, short-circuits all pushes/passes as fast no-ops, and leaves local
 *   data 100% intact.
 * - If Layer is installed later: detects availability on resume / package-added, registers
 *   observers, and merges existing local feeds/history/defaults without wiping anything.
 * - When Layer IS installed & granted: shares `antennapod.feed` and `antennapod.ep.<feedId>`
 *   (with additive `t`, `pub`, `dur`) and owns `pods.usage`, `pods.feedpref`, and `pods.defaults`.
 *   (`antennapod.queue` is intentionally ignored and left untouched in Layer.)
 */
class PodsLayerSync internal constructor(
    private val transport: LayerSyncTransport,
    private val localStore: PodsSyncLocalStore,
    baseDir: File,
    deviceTagProvider: () -> String,
    private val currentlyPlayingMediaId: () -> String?,
    private val onNewSubscriptionsFromLayer: (List<String>) -> Unit,
    private val execute: (() -> Unit) -> Unit,
    private val postDelayed: (Long, () -> Unit) -> Unit,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val onRemoteEpisodeProgressApplied: (feedId: String, updates: List<LayerEpisodeStateUpdate>) -> Unit = { _, _ -> },
) {
    constructor(
        context: Context,
        repo: PodsRepository,
        localPrefs: PodsLocalPrefs,
        currentlyPlayingMediaId: () -> String?,
        onNewSubscriptionsFromLayer: (List<String>) -> Unit,
        tasteRepo: TasteRepository? = null,
        onRemoteEpisodeProgressApplied: (feedId: String, updates: List<LayerEpisodeStateUpdate>) -> Unit = { _, _ -> },
    ) : this(
        transport = AndroidLayerSyncTransport(context),
        localStore = RepoPodsSyncLocalStore(repo, localPrefs, tasteRepo),
        baseDir = File(context.applicationContext.filesDir, "layer"),
        deviceTagProvider = defaultDeviceTagProvider(context),
        currentlyPlayingMediaId = currentlyPlayingMediaId,
        onNewSubscriptionsFromLayer = onNewSubscriptionsFromLayer,
        execute = defaultExecutor(),
        postDelayed = defaultMainPoster(),
        onRemoteEpisodeProgressApplied = onRemoteEpisodeProgressApplied,
    )

    private val base: BaseStore by lazy { BaseStore(baseDir) }
    private val feedPrefsBase: FeedPrefsBaseStore by lazy { FeedPrefsBaseStore(baseDir) }
    private val scheduled = AtomicBoolean(false)

    val deviceTag: String by lazy(deviceTagProvider)

    private val _state = MutableStateFlow(
        LayerSyncState(
            granted = localStore.layerGranted,
            available = localStore.layerGranted,
            checked = localStore.layerGranted,
        ),
    )
    val state: StateFlow<LayerSyncState> = _state.asStateFlow()

    @Volatile
    private var providerConfirmedAbsent = false
    private var observing = false
    private var feedsSynced = false
    private val observedEpColls = HashSet<String>()
    private val autoRefreshTriggeredIds = HashSet<String>()
    private val selfEchoSuppressUntilMs = ConcurrentHashMap<String, Long>()

    /**
     * Off-main startup: checks whether `dev.mandel.layer` is installed BEFORE registering any
     * ContentObservers or touching Layer Binder IPC.
     */
    fun start(initialPassDelayMs: Long = 250L) {
        execute {
            if (!safeIsProviderInstalled()) {
                handleProviderAbsentLocked()
                return@execute
            }
            providerConfirmedAbsent = false
            ensureObserversRegisteredLocked()
            if (initialPassDelayMs <= 0L) {
                runPassLocked()
            } else {
                schedulePass(delayMs = initialPassDelayMs)
            }
        }
    }

    /**
     * Re-probes `dev.mandel.layer` availability off-main (called on Activity resume and
     * package install/uninstall broadcasts). Seamlessly transitions standalone <-> Layer-backed
     * without wiping local data.
     */
    fun refreshAvailability() {
        execute {
            val installed = safeIsProviderInstalled()
            if (!installed) {
                handleProviderAbsentLocked()
                return@execute
            }
            providerConfirmedAbsent = false
            val cur = _state.value
            val becameAvailable = !cur.available || !observing
            ensureObserversRegisteredLocked()
            when {
                becameAvailable -> {
                    _state.value = cur.copy(available = true, error = null)
                    runPassLocked()
                }
                !cur.checked -> runPassLocked()
                !cur.granted -> schedulePass(delayMs = 200L)
            }
        }
    }

    private fun safeIsProviderInstalled(): Boolean =
        runCatching { transport.isProviderInstalled() }.getOrDefault(false)

    private fun handleProviderAbsentLocked() {
        providerConfirmedAbsent = true
        feedsSynced = false
        if (observing || observedEpColls.isNotEmpty()) {
            runCatching { transport.unregisterAllObservers() }
            observing = false
            synchronized(observedEpColls) { observedEpColls.clear() }
        }
        if (localStore.layerGranted) {
            localStore.layerGranted = false
        }
        val standalone = LayerSyncState(
            granted = false,
            available = false,
            checked = true,
            stale = false,
            lastOkAt = 0L,
            error = null,
            feedsSynced = false,
        )
        if (_state.value != standalone) {
            _state.value = standalone
        }
    }

    private fun onObservedCollectionChanged(coll: String) {
        val suppressUntil = selfEchoSuppressUntilMs[coll] ?: 0L
        if (nowMs() < suppressUntil) return
        schedulePass(delayMs = 300L)
    }

    private fun markSelfWrite(coll: String) {
        selfEchoSuppressUntilMs[coll] = nowMs() + SELF_ECHO_SUPPRESS_MS
    }

    private fun ensureObserversRegisteredLocked() {
        if (!observing) {
            observing = true
            for (coll in listOf(Keys.COLL_FEED, Keys.COLL_USAGE, Keys.COLL_FEEDPREF, Keys.COLL_DEFAULTS, Keys.COLL_TASTE, Keys.COLL_STARS)) {
                runCatching { transport.registerObserver(coll) { onObservedCollectionChanged(coll) } }
            }
        }
        runCatching {
            observeFeedEpisodeCollectionsLocked(localStore.getAllFeedIds(includeArchived = true))
        }
    }

    private fun observeFeedEpisodeCollectionsLocked(feedIds: List<String>) {
        synchronized(observedEpColls) {
            for (fid in feedIds) {
                val coll = Keys.epColl(fid)
                if (observedEpColls.add(coll)) {
                    runCatching { transport.registerObserver(coll) { onObservedCollectionChanged(coll) } }
                }
            }
        }
    }

    /**
     * Checks whether `antennapod.` access is already granted before requesting access,
     * preventing duplicate prompts when the grant already exists across app reinstalls.
     */
    fun requestAccess() {
        execute {
            if (!safeIsProviderInstalled()) {
                handleProviderAbsentLocked()
                return@execute
            }
            providerConfirmedAbsent = false
            try {
                val alreadyGranted = runCatching { transport.list(Keys.COLL_FEED) }.isSuccess
                if (alreadyGranted) {
                    localStore.layerGranted = true
                    ensureObserversRegisteredLocked()
                    refreshStatusLocked(grantedOverride = true)
                    schedulePass(delayMs = 0L)
                    return@execute
                }
                transport.requestAccess(
                    prefix = "antennapod.",
                    write = true,
                    reason = "Sync subscriptions and listening progress across devices",
                )
                ensureObserversRegisteredLocked()
                refreshStatusLocked(grantedOverride = null)
            } catch (t: Throwable) {
                if (!safeIsProviderInstalled()) {
                    handleProviderAbsentLocked()
                    return@execute
                }
                val unavail = (t as? LayerError)?.let(::isUnavailableError) == true || t is SecurityException
                if (unavail) {
                    handleProviderAbsentLocked()
                } else {
                    Log.w(TAG, "requestAccess failed: ${t.message}")
                    _state.value = _state.value.copy(
                        available = true,
                        checked = true,
                        error = t.message,
                    )
                }
            }
        }
    }

    /** Synchronous check (for background thread in Activity) whether Layer already grants `antennapod.`. */
    fun hasGrantNow(): Boolean {
        if (!safeIsProviderInstalled()) {
            execute { handleProviderAbsentLocked() }
            return false
        }
        providerConfirmedAbsent = false
        val ok = runCatching { transport.list(Keys.COLL_FEED) }.isSuccess
        if (ok) {
            localStore.layerGranted = true
            _state.value = _state.value.copy(
                granted = true,
                available = true,
                checked = true,
                error = null,
            )
        }
        return ok
    }

    fun schedulePass(delayMs: Long = 2_000L) {
        if (providerConfirmedAbsent) return
        if (!scheduled.compareAndSet(false, true)) return
        if (delayMs <= 0L) {
            scheduled.set(false)
            execute { runPassLocked() }
            return
        }
        postDelayed(delayMs) {
            scheduled.set(false)
            if (providerConfirmedAbsent) return@postDelayed
            execute { runPassLocked() }
        }
    }

    /**
     * Targeted O(1) fast path for playback progress updates: writes ONLY the single changed
     * episode's record via `transport.set(...)` (1 Binder IPC, zero feed scanning) and patches
     * that feed's local 3-way merge base. Full [runPassLocked] remains for startup, manual
     * refresh, and feed subscription changes.
     */
    fun pushEpisodeProgress(episode: Episode) {
        if (providerConfirmedAbsent) return
        val fields = episodeToLayerFields(episode)
        if (fields.isEmpty()) return
        // Explicitly send played=false on replay progress so remote devices clear prior played=true immediately.
        val wireFields = if (!episode.played && episode.positionMs > 0L) fields + ("played" to false) else fields
        val coll = Keys.epColl(episode.feedId)
        execute {
            if (!safeIsProviderInstalled()) {
                handleProviderAbsentLocked()
                return@execute
            }
            if (!_state.value.granted && !localStore.layerGranted) return@execute
            markSelfWrite(coll)
            val ok = runCatching {
                transport.set(coll, episode.id, LayerJson.obj(wireFields))
            }.isSuccess
            if (ok) {
                runCatching { base.patchSingle(coll, episode.id, fields) }
            }
        }
    }

    fun pushUsageRecord(record: UsageRecord) {
        if (providerConfirmedAbsent) return
        execute {
            if (!safeIsProviderInstalled()) {
                handleProviderAbsentLocked()
                return@execute
            }
            markSelfWrite(Keys.COLL_USAGE)
            runCatching {
                transport.set(Keys.COLL_USAGE, record.recordId, record.toJson(), lazy = true)
            }
        }
    }

    fun pushShowDefaults(
        previous: ShowDefaults,
        next: ShowDefaults,
        timestamps: ShowDefaultsTimestamps,
    ) {
        if (providerConfirmedAbsent) return
        val diff = PrefsSyncMerge.showDefaultsDiffJson(previous, next, timestamps) ?: return
        execute {
            if (!safeIsProviderInstalled()) {
                handleProviderAbsentLocked()
                return@execute
            }
            markSelfWrite(Keys.COLL_DEFAULTS)
            runCatching {
                transport.set(Keys.COLL_DEFAULTS, Keys.ID_GLOBAL_DEFAULTS, diff)
            }
        }
    }

    fun pushFeedPrefs(
        previous: FeedPrefs,
        next: FeedPrefs,
        updatedAt: Long = nowMs(),
    ) {
        if (providerConfirmedAbsent) return
        val diff = PrefsSyncMerge.feedPrefsDiffJson(previous, next, updatedAt = updatedAt) ?: return
        execute {
            if (!safeIsProviderInstalled()) {
                handleProviderAbsentLocked()
                return@execute
            }
            markSelfWrite(Keys.COLL_FEEDPREF)
            val ok = runCatching {
                transport.set(Keys.COLL_FEEDPREF, next.feedId, diff)
            }.isSuccess
            if (ok) {
                runCatching { feedPrefsBase.patchSingle(next) }
            }
        }
    }

    fun pushTasteProfile(profile: TasteProfile) {
        if (providerConfirmedAbsent) return
        val payload = PrefsSyncMerge.tasteProfileToJson(profile)
        execute {
            if (!safeIsProviderInstalled()) {
                handleProviderAbsentLocked()
                return@execute
            }
            markSelfWrite(Keys.COLL_TASTE)
            runCatching {
                transport.set(Keys.COLL_TASTE, Keys.ID_TASTE_PROFILE, payload)
            }
        }
    }

    private fun runPassLocked() {
        if (!safeIsProviderInstalled()) {
            handleProviderAbsentLocked()
            return
        }
        providerConfirmedAbsent = false
        ensureObserversRegisteredLocked()

        try {
            val status = transport.status()
            val now = nowMs()
            val stale = status.stale(now)

            // Sync Pods-owned collections first (always allowed for dev.mandel.layer.pods)
            runCatching {
                transport.describe(Keys.COLL_DEFAULTS, "Pods", listOf("id"), listOf("autoDeletePolicy"))
                transport.describe(Keys.COLL_FEEDPREF, "Pods", listOf("feedId"), listOf("autoDeletePolicy"))
                transport.describe(Keys.COLL_TASTE, "Pods", listOf("manualText"), listOf("learnedText"))
            }
            syncUsageLocked()
            syncShowDefaultsLocked()
            syncFeedPrefsLocked()
            syncTasteProfileLocked()
            syncStarsLocked()

            // Now attempt antennapod.* (requires one-time owner grant)
            val remoteFeedsObj = try {
                transport.list(Keys.COLL_FEED)
            } catch (e: LayerError) {
                if (isDeniedError(e)) {
                    feedsSynced = false
                    localStore.layerGranted = false
                    _state.value = LayerSyncState(
                        granted = false,
                        available = true,
                        checked = true,
                        stale = stale,
                        lastOkAt = status.lastOkAt,
                        error = null,
                        feedsSynced = false,
                    )
                    return
                }
                throw e
            }

            // Persist & publish granted=true immediately (before feed/episode sync work)
            localStore.layerGranted = true
            _state.value = LayerSyncState(
                granted = true,
                available = true,
                checked = true,
                stale = stale,
                lastOkAt = status.lastOkAt,
                error = if (stale) status.error else null,
                feedsSynced = feedsSynced,
            )

            val newlySubscribed = syncFeedsLocked(remoteFeedsObj)
            if (!feedsSynced) {
                feedsSynced = true
                _state.value = _state.value.copy(feedsSynced = true)
            }

            // Trigger eager RSS refresh immediately after feeds land — do NOT block behind
            // syncing historical antennapod.ep.* collections across all 79+ feeds!
            val toRefresh = selectFeedsForPostSyncRefresh(
                newlySubscribedIds = newlySubscribed,
                unfetchedActiveFeedIds = localStore.getUnfetchedFeedIds(),
                alreadyTriggeredIds = autoRefreshTriggeredIds,
            )
            if (toRefresh.isNotEmpty()) {
                onNewSubscriptionsFromLayer(toRefresh)
            }

            val allFeedIds = localStore.getAllFeedIds(includeArchived = true, includeDeleted = false)
            observeFeedEpisodeCollectionsLocked(allFeedIds)
            for (feedId in allFeedIds) {
                syncFeedEpisodesLocked(feedId)
            }
        } catch (e: LayerError) {
            if (!safeIsProviderInstalled()) {
                handleProviderAbsentLocked()
                return
            }
            val unavail = isUnavailableError(e)
            if (unavail && isSignatureOrPermissionError(e)) {
                handleProviderAbsentLocked()
                return
            }
            Log.w(TAG, "sync pass failed: ${e.message}")
            _state.value = _state.value.copy(
                available = !unavail,
                checked = true,
                stale = if (unavail) false else _state.value.stale,
                error = if (unavail) null else e.message,
            )
        } catch (t: Throwable) {
            if (!safeIsProviderInstalled()) {
                handleProviderAbsentLocked()
                return
            }
            if (t is SecurityException) {
                handleProviderAbsentLocked()
                return
            }
            Log.w(TAG, "sync pass error: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun syncFeedsLocked(remoteObj: JSONObject): List<String> {
        val coll = Keys.COLL_FEED
        val baseRecs = base.load(coll)
        val first = baseRecs == null
        val remoteRecs = LayerJson.records(remoteObj)
        val tombstones = runCatching { transport.deleted(coll).map { it.id }.toSet() }.getOrDefault(emptySet())

        val localAll = localStore.getAllFeeds(includeArchived = true, includeDeleted = true)
        val localLive = localAll.associateBy { it.id }
        val localLiveVisible = localStore.getAllFeeds(includeArchived = true, includeDeleted = false).associateBy { it.id }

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
                if (inLocal) localStore.softDeleteFeed(id)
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
            localStore.upsertFeedShellsBatch(shellsToUpsert)
        }
        if (writes.isNotEmpty()) transport.batch(writes)
        base.save(coll, newBase, baseRecs)
        return newlyAddedFeedIds
    }

    private fun syncFeedEpisodesLocked(feedId: String) {
        val coll = Keys.epColl(feedId)
        val remoteObj = runCatching { transport.list(coll) }.getOrNull() ?: return
        val remoteRecs = LayerJson.records(remoteObj)
        val baseRecs = base.load(coll)
        val first = baseRecs == null

        val localTouched = localStore.getTouchedEpisodesForFeed(feedId).associateBy { it.id }
        val allIds = localTouched.keys + baseRecs.orEmpty().keys + remoteRecs.keys
        if (allIds.isEmpty()) return

        val activelyPlayingMediaId = currentlyPlayingMediaId()
        val writes = mutableListOf<LayerClient.Write>()
        val newBase = mutableMapOf<String, Fields>()
        val epUpdates = mutableListOf<LayerEpisodeStateUpdate>()

        for (epId in allIds) {
            val localEp = localTouched[epId] ?: localStore.getEpisode(feedId, epId)
            val remote = remoteRecs[epId]
            val localFields: Fields = localEp?.let(::episodeToLayerFields) ?: emptyMap()

            if (localFields.isEmpty() && remote == null) continue

            val localPlayedAt = (localFields["playedAt"] as? Long) ?: 0L
            val remotePlayedAt = (remote?.get("playedAt") as? Long) ?: 0L
            val keepLocal = keepLocalFieldsForEpisode(activelyPlayingMediaId, feedId, epId)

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
            localStore.upsertLayerEpisodeStatesBatch(feedId, epUpdates)
            runCatching { onRemoteEpisodeProgressApplied(feedId, epUpdates) }
        }
        if (writes.isNotEmpty()) transport.batch(writes)
        base.save(coll, newBase, baseRecs)
    }

    private fun writeStar(id: String, state: StarState) {
        transport.set(Keys.COLL_STARS, id, JSONObject()
            .put("starred", state.starred).put("changedAt", state.changedAt))
    }

    fun pushStar(feedId: String, episodeId: String, state: StarState) {
        if (providerConfirmedAbsent) return
        execute {
            if (safeIsProviderInstalled()) runCatching { writeStar(Keys.queueId(feedId, episodeId), state) }
        }
    }

    private fun syncStarsLocked() {
        val remote = runCatching { transport.list(Keys.COLL_STARS) }.getOrNull() ?: return
        val local = localStore.starChanges()
        // Absence is never a deletion. Only an explicit newer false clears a star.
        for (id in local.keys + remote.keys().asSequence()) {
            val (feedId, episodeId) = Keys.parseQueueId(id) ?: continue
            val obj = remote.optJSONObject(id)
            val theirs = obj?.let {
                val value = it.opt("starred") as? Boolean ?: return@let null
                StarState(value, it.optLong("changedAt")).takeIf { state -> state.changedAt > 0 }
            }
            val ours = local[id]
            when {
                theirs != null && (ours == null || theirs > ours) -> localStore.applyStar(feedId, episodeId, theirs)
                ours != null && (theirs == null || ours > theirs) -> runCatching { writeStar(id, ours) }
            }
        }
    }

    private fun syncUsageLocked() {
        val remote = runCatching { transport.list(Keys.COLL_USAGE) }.getOrNull() ?: return
        for (recordId in remote.keys()) {
            val obj = remote.optJSONObject(recordId) ?: continue
            val rec = UsageRecord.fromJson(recordId, obj) ?: continue
            // Adopt other devices' histograms (and our own if newer)
            if (rec.deviceTag != deviceTag) {
                localStore.upsertUsageFromLayer(rec)
            }
        }
    }

    private fun syncShowDefaultsLocked() {
        val remoteAll = runCatching { transport.list(Keys.COLL_DEFAULTS) }.getOrNull() ?: return
        val remoteObj = remoteAll.optJSONObject(Keys.ID_GLOBAL_DEFAULTS)
        val local = localStore.getShowDefaultsRecord()
        val outcome = PrefsSyncMerge.mergeShowDefaults(local = local, remoteJson = remoteObj)
        if (outcome.writeLocal) {
            localStore.upsertShowDefaults(
                defaults = outcome.merged.defaults,
                timestamps = outcome.merged.timestamps,
            )
            localStore.setPlaybackSpeed(outcome.merged.defaults.playbackSpeed)
        }
        outcome.toLayer?.let { payload ->
            runCatching { transport.set(Keys.COLL_DEFAULTS, Keys.ID_GLOBAL_DEFAULTS, payload) }
        }
    }

    private fun syncFeedPrefsLocked() {
        val remoteAll = runCatching { transport.list(Keys.COLL_FEEDPREF) }.getOrNull() ?: return
        val baseRecs = feedPrefsBase.load()
        val first = baseRecs == null
        val localRecs = localStore.getAllFeedPrefsRecords()
        val remoteIds = buildSet {
            for (k in remoteAll.keys()) add(k)
        }
        val allIds = localRecs.keys + baseRecs.orEmpty().keys + remoteIds
        if (allIds.isEmpty()) return

        val writes = mutableListOf<LayerClient.Write>()
        val newBase = mutableMapOf<String, FeedPrefs>()
        val now = nowMs()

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
                localStore.upsertFeedPrefs(outcome.merged, now = outcome.mergedUpdatedAt)
            }
            outcome.toLayer?.let { payload ->
                writes += LayerClient.Write(Keys.COLL_FEEDPREF, feedId, payload)
            }
        }

        if (writes.isNotEmpty()) {
            runCatching { transport.batch(writes) }
        }
        feedPrefsBase.save(newBase, baseRecs)
    }

    private fun syncTasteProfileLocked() {
        val local = localStore.getTasteProfile() ?: return
        val remoteAll = runCatching { transport.list(Keys.COLL_TASTE) }.getOrNull() ?: return
        val remoteObj = remoteAll.optJSONObject(Keys.ID_TASTE_PROFILE)
        val outcome = PrefsSyncMerge.mergeTasteProfile(local = local, remoteJson = remoteObj)
        if (outcome.writeLocal) {
            localStore.upsertSyncedTasteProfile(outcome.merged)
        }
        outcome.toLayer?.let { payload ->
            markSelfWrite(Keys.COLL_TASTE)
            runCatching { transport.set(Keys.COLL_TASTE, Keys.ID_TASTE_PROFILE, payload) }
        }
    }

    private fun refreshStatusLocked(grantedOverride: Boolean?) {
        runCatching {
            val st = transport.status()
            val now = nowMs()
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
        internal const val SELF_ECHO_SUPPRESS_MS = 1_500L

        internal fun episodeToLayerFields(ep: Episode): Fields =
            if (ep.played || ep.positionMs > 0L || ep.playedAt > 0L) {
                buildMap {
                    if (ep.positionMs > 0L) put("pos", ep.positionMs)
                    if (ep.played) put("played", true)
                    if (ep.playedAt > 0L) put("playedAt", ep.playedAt)
                    if (ep.effectiveDurationMs > 0L) put("dur", ep.effectiveDurationMs)
                    if (ep.title.isNotBlank()) put("t", ep.title)
                    if (ep.publishedAt > 0L) put("pub", ep.publishedAt)
                }
            } else emptyMap()

        private fun defaultDeviceTagProvider(context: Context): () -> String {
            val app = context.applicationContext
            return {
                val androidId = runCatching {
                    Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
                }.getOrNull().orEmpty()
                val raw = "${Build.MODEL}-$androidId"
                Keys.feed(raw).take(8)
            }
        }

        private fun defaultExecutor(): (() -> Unit) -> Unit {
            val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "pods-layer-sync") }
            return { block -> exec.execute(block) }
        }

        private fun defaultMainPoster(): (Long, () -> Unit) -> Unit {
            val main = Handler(Looper.getMainLooper())
            return { delayMs, r -> main.postDelayed(r, delayMs) }
        }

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

        private fun isSignatureOrPermissionError(e: LayerError): Boolean {
            val m = e.message?.lowercase().orEmpty()
            return m.contains("permission denial") || m.contains("securityexception")
        }

        /**
         * Protects the episode's local position ONLY while it is actively playing
         * (`playWhenReady` / playing). When paused, newer remote progress from another device
         * is allowed to win and update local SQLite, UI state, and ExoPlayer (P2).
         */
        internal fun keepLocalFieldsForEpisode(
            activeMediaId: String?,
            feedId: String,
            episodeId: String,
            isPlaying: Boolean = true,
        ): Set<String> =
            if (isPlaying && activeMediaId != null && activeMediaId == Keys.queueId(feedId, episodeId)) {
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
