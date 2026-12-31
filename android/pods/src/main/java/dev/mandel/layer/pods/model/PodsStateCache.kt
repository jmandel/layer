package dev.mandel.layer.pods.model

import dev.mandel.layer.pods.download.EpisodeDownloadPatch
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Lock-free in-memory cache powering Frame-0 synchronous `peekShow` / `peekEpisode`,
 * shared per-feed `StateFlow<ShowDetailState?>`, in-memory download progress patching (H4),
 * stale-while-revalidate during refreshes, and optimistic Played/Undo updates (C5).
 *
 * Pure JVM (zero Android/SQLite dependencies) so every invariant is deterministically unit-testable.
 */
class PodsStateCache(
    private val maxCachedShows: Int = 128,
    private val maxCachedEpisodes: Int = 8_000,
) {
    private val feeds = ConcurrentHashMap<String, Feed>()
    private val episodes = ConcurrentHashMap<String, Episode>()
    private val feedPrefs = ConcurrentHashMap<String, FeedPrefs>()
    @Volatile
    private var showDefaults: ShowDefaults = ShowDefaults.DEFAULT
    private val chapters = ConcurrentHashMap<String, List<Chapter>>()
    private val showNotes = ConcurrentHashMap<String, String>()
    private val hydratedShowNotes = ConcurrentHashMap.newKeySet<String>()
    private val shows = ConcurrentHashMap<String, ShowDetailState>()
    private val showAccessOrder = ConcurrentHashMap<String, Long>()
    private val showFlows = ConcurrentHashMap<String, MutableStateFlow<ShowDetailState?>>()
    private var accessCounter = java.util.concurrent.atomic.AtomicLong(0L)

    fun putFeeds(list: List<Feed>) {
        for (f in list) {
            feeds[f.id] = f
            shows[f.id]?.let { existing ->
                val updated = existing.copy(feed = f)
                shows[f.id] = updated
                showFlows[f.id]?.value = updated
            }
        }
    }

    fun putFeed(feed: Feed) {
        feeds[feed.id] = feed
        shows[feed.id]?.let { existing ->
            val updated = existing.copy(feed = feed)
            shows[feed.id] = updated
            showFlows[feed.id]?.value = updated
        }
    }

    fun getShowDefaults(): ShowDefaults = showDefaults

    fun putShowDefaults(defaults: ShowDefaults) {
        if (showDefaults == defaults) return
        showDefaults = defaults
        for ((feedId, existing) in shows) {
            val effective = existing.prefs.resolve(defaults)
            val updatedFeed = if (!effective.autoRefresh && (existing.feed.lastError != null || existing.feed.consecutiveMisses != 0)) {
                existing.feed.copy(lastError = null, consecutiveMisses = 0).also { feeds[feedId] = it }
            } else {
                existing.feed
            }
            val updated = existing.copy(
                feed = updatedFeed,
                defaults = defaults,
                lastFetchError = if (!effective.autoRefresh) null else existing.lastFetchError,
            )
            shows[feedId] = updated
            showFlows[feedId]?.value = updated
        }
        for ((feedId, flow) in showFlows) {
            if (shows.containsKey(feedId)) continue
            val existing = flow.value ?: continue
            val effective = existing.prefs.resolve(defaults)
            flow.value = existing.copy(
                defaults = defaults,
                lastFetchError = if (!effective.autoRefresh) null else existing.lastFetchError,
            )
        }
    }

    fun getFeedPrefs(feedId: String): FeedPrefs? = feedPrefs[feedId]

    fun putFeedPrefs(prefs: FeedPrefs) {
        feedPrefs[prefs.feedId] = prefs
        val defaults = showDefaults
        val effective = prefs.resolve(defaults)
        if (!effective.autoRefresh) {
            feeds.computeIfPresent(prefs.feedId) { _, f ->
                if (f.lastError != null || f.consecutiveMisses != 0) f.copy(lastError = null, consecutiveMisses = 0) else f
            }
        }
        shows[prefs.feedId]?.let { existing ->
            val updated = if (!effective.autoRefresh) {
                existing.copy(
                    feed = existing.feed.copy(lastError = null, consecutiveMisses = 0),
                    prefs = prefs,
                    defaults = defaults,
                    lastFetchError = null,
                )
            } else {
                existing.copy(prefs = prefs, defaults = defaults)
            }
            shows[prefs.feedId] = updated
            showFlows[prefs.feedId]?.value = updated
        }
    }

    fun putEpisodes(list: List<Episode>) {
        for (ep in list) {
            episodes.compute(ep.mediaId) { _, existing -> preserveSummary(existing, ep) }
        }
        trimEpisodesIfNeeded()
    }

    fun putEpisode(ep: Episode) {
        episodes.compute(ep.mediaId) { _, existing -> preserveSummary(existing, ep) }
        trimEpisodesIfNeeded()
    }

    private fun preserveSummary(existing: Episode?, incoming: Episode): Episode {
        val current = incoming.withLatestStar(existing)
        return if (current.summary.isEmpty() && existing != null && existing.summary.isNotEmpty()) {
            current.copy(summary = existing.summary)
        } else current
    }

    fun putEpisodeDetails(
        episode: Episode,
        feed: Feed,
        episodeChapters: List<Chapter>,
        showNotesHtml: String,
    ) {
        feeds.putIfAbsent(feed.id, feed)
        putEpisode(episode)
        if (episodeChapters.isNotEmpty()) {
            chapters[episode.mediaId] = episodeChapters
        }
        if (showNotesHtml.isNotEmpty()) {
            showNotes[episode.mediaId] = showNotesHtml
        } else {
            showNotes.remove(episode.mediaId)
        }
        hydratedShowNotes.add(episode.mediaId)
        trimEpisodesIfNeeded()
    }

    fun hasHydratedShowNotes(feedId: String, episodeId: String): Boolean {
        val mediaId = "$feedId.$episodeId"
        return mediaId in hydratedShowNotes || showNotes.containsKey(mediaId)
    }

    fun putShow(state: ShowDetailState) {
        feeds[state.feed.id] = state.feed
        feedPrefs[state.feed.id] = state.prefs
        val previous = shows[state.feed.id]
        // Stale-while-revalidate: never wipe painted episodes while a refresh is in progress
        val mergedEpisodes = if (state.episodes.isEmpty() && state.isRefreshing && previous != null && previous.episodes.isNotEmpty()) {
            previous.episodes
        } else {
            state.episodes
        }
        val mergedLoaded = state.episodesLoaded || (previous?.episodesLoaded == true)
        val merged = if (mergedEpisodes !== state.episodes || mergedLoaded != state.episodesLoaded) {
            state.copy(episodes = mergedEpisodes, episodesLoaded = mergedLoaded)
        } else {
            state
        }
        for (ep in merged.episodes) {
            episodes.compute(ep.mediaId) { _, existing -> preserveSummary(existing, ep) }
        }
        shows[merged.feed.id] = merged
        showAccessOrder[merged.feed.id] = accessCounter.incrementAndGet()
        showFlows[merged.feed.id]?.value = merged
        trimShowsIfNeeded()
        trimEpisodesIfNeeded()
    }

    /** True once [feedId] has a DB-hydrated [ShowDetailState] in RAM. */
    fun hasLoadedShow(feedId: String): Boolean = shows[feedId]?.episodesLoaded == true

    /**
     * Startup pre-warm insertion: stores [state] only if [feedId] does not already have a
     * DB-hydrated show entry, so pre-warming never overwrites an actively viewed full episode list.
     */
    fun putShowIfAbsent(state: ShowDetailState): Boolean {
        val feedId = state.feed.id
        feeds.putIfAbsent(feedId, state.feed)
        feedPrefs.putIfAbsent(feedId, state.prefs)
        val existing = shows.putIfAbsent(feedId, state)
        if (existing != null) return false
        for (ep in state.episodes) {
            episodes.putIfAbsent(ep.mediaId, ep)
        }
        showAccessOrder[feedId] = accessCounter.incrementAndGet()
        showFlows[feedId]?.let { flow ->
            val cur = flow.value
            if (cur == null || !cur.episodesLoaded) {
                flow.value = state
            }
        }
        trimShowsIfNeeded()
        trimEpisodesIfNeeded()
        return true
    }

    /**
     * Synchronously flips `isRefreshing = true` on both `shows[feedId]` and any active
     * `showFlows[feedId]` (even an unhydrated synthesized shell) so the UI paints a progress
     * indicator on Frame 0 before background IO starts.
     */
    fun markRefreshing(feedId: String) {
        val updatedShow = shows.computeIfPresent(feedId) { _, existing ->
            if (existing.isRefreshing && existing.lastFetchError == null) existing
            else existing.copy(isRefreshing = true, lastFetchError = null)
        }
        val flow = showFlows[feedId] ?: return
        if (updatedShow != null) {
            flow.value = updatedShow
        } else {
            val cur = flow.value
            if (cur != null && (!cur.isRefreshing || cur.lastFetchError != null)) {
                flow.value = cur.copy(isRefreshing = true, lastFetchError = null)
            }
        }
    }

    fun getOrCreateShowFlow(feedId: String, initialProvider: () -> ShowDetailState?): MutableStateFlow<ShowDetailState?> =
        showFlows.computeIfAbsent(feedId) {
            showAccessOrder[feedId] = accessCounter.incrementAndGet()
            MutableStateFlow(initialProvider())
        }.also { flow ->
            val cur = flow.value
            if (cur == null || (!cur.episodesLoaded && shows[feedId]?.episodesLoaded == true)) {
                initialProvider()?.let { flow.value = it }
            }
        }

    fun getFeed(feedId: String): Feed? = feeds[feedId]

    fun getEpisode(feedId: String, episodeId: String): Episode? {
        val mediaId = "$feedId.$episodeId"
        episodes[mediaId]?.let { return it }
        return shows[feedId]?.episodes?.firstOrNull { it.id == episodeId }
    }

    fun getChapters(feedId: String, episodeId: String): List<Chapter> =
        chapters["$feedId.$episodeId"].orEmpty()

    fun getShowNotes(feedId: String, episodeId: String): String =
        showNotes["$feedId.$episodeId"].orEmpty()

    /**
     * Synchronous, lock-free Frame-0 peek for ShowPage.
     * - Returns cached [ShowDetailState] if present (with latest refresh state overlaid).
     * - Otherwise synthesizes an initial [ShowDetailState] shell from [homeFeeds]/[archivedFeeds]
     *   with `episodes = emptyList(), episodesLoaded = false` — NEVER leaking 1–2 partial cached
     *   episodes from predictions/playback that would flash before SQLite hydration completes.
     */
    fun peekShow(
        feedId: String,
        homeFeeds: List<Feed>,
        archivedFeeds: List<Feed>,
        feedFetch: FeedFetchState?,
        refreshProgress: RefreshProgress,
    ): ShowDetailState? {
        showAccessOrder[feedId] = accessCounter.incrementAndGet()
        val cached = shows[feedId]
        val defaults = showDefaults
        if (cached != null) {
            val latestFeed = feeds[feedId] ?: cached.feed
            val latestPrefs = feedPrefs[feedId] ?: cached.prefs
            val effective = latestPrefs.resolve(defaults)
            val isRefreshing = feedFetch?.isRefreshing == true ||
                (refreshProgress.active && refreshProgress.currentTitle == latestFeed.title)
            val lastErr = if (isRefreshing || !effective.autoRefresh) null else (feedFetch?.lastFetchError ?: latestFeed.lastError)
            return if (
                latestFeed != cached.feed ||
                latestPrefs != cached.prefs ||
                defaults != cached.defaults ||
                isRefreshing != cached.isRefreshing ||
                lastErr != cached.lastFetchError
            ) {
                cached.copy(
                    feed = latestFeed,
                    prefs = latestPrefs,
                    defaults = defaults,
                    isRefreshing = isRefreshing,
                    lastFetchError = lastErr,
                )
            } else {
                cached
            }
        }

        val feed = feeds[feedId]
            ?: homeFeeds.firstOrNull { it.id == feedId }
            ?: archivedFeeds.firstOrNull { it.id == feedId }
            ?: return null
        val prefs = feedPrefs[feedId] ?: FeedPrefs(feedId = feedId)
        val effective = prefs.resolve(defaults)
        val isRefreshing = feedFetch?.isRefreshing == true ||
            (refreshProgress.active && refreshProgress.currentTitle == feed.title)
        val lastErr = if (isRefreshing || !effective.autoRefresh) null else (feedFetch?.lastFetchError ?: feed.lastError)
        return ShowDetailState(
            feed = feed,
            prefs = prefs,
            episodes = emptyList(),
            isRefreshing = isRefreshing,
            lastFetchError = lastErr,
            episodesLoaded = false,
            defaults = defaults,
        )
    }

    /**
     * Synchronous, lock-free Frame-0 peek for EpisodePage.
     * Searches playback state, `showCache`, `episodeCache`, `recentEpisodes`, and `predictions` so an
     * opened episode NEVER yields `null` on Frame 0, immediately showing `episode.summary` while
     * `showNotesHtml` and chapters hydrate off-main, with truthful [EpisodeDetailState.showNotesLoaded]
     * and [EpisodeDetailState.isFeedRefreshing] flags so EpisodePage never lies "no show notes" while
     * loading or refreshing.
     */
    fun peekEpisode(
        feedId: String,
        episodeId: String,
        predictions: List<PredictedEpisode>,
        playback: PlaybackStateUi,
        homeFeeds: List<Feed> = emptyList(),
        archivedFeeds: List<Feed> = emptyList(),
        recentEpisodes: List<RecentEpisode> = emptyList(),
        feedFetch: FeedFetchState? = null,
        refreshProgress: RefreshProgress = RefreshProgress(),
        builder: (Episode, Feed, List<Chapter>, String, PlaybackStateUi, Boolean, Boolean, Boolean) -> EpisodeDetailState,
    ): EpisodeDetailState? {
        val mediaId = "$feedId.$episodeId"
        val ep = episodes[mediaId]
            ?: shows[feedId]?.episodes?.firstOrNull { it.id == episodeId }
            ?: playback.episode?.takeIf { it.feedId == feedId && it.id == episodeId }
            ?: recentEpisodes.firstOrNull { it.episode.feedId == feedId && it.episode.id == episodeId }?.episode
            ?: predictions.firstOrNull { it.episode.feedId == feedId && it.episode.id == episodeId }?.episode
            ?: return null
        val feed = shows[feedId]?.feed
            ?: feeds[feedId]
            ?: playback.feed?.takeIf { it.id == feedId }
            ?: recentEpisodes.firstOrNull { it.feed.id == feedId }?.feed
            ?: predictions.firstOrNull { it.feed.id == feedId }?.feed
            ?: homeFeeds.firstOrNull { it.id == feedId }
            ?: archivedFeeds.firstOrNull { it.id == feedId }
            ?: Feed(
                id = feedId,
                url = "",
                title = ep.showTitle,
                imageUrl = ep.imageUrl,
            )
        val cachedChapters = chapters[mediaId].orEmpty()
        val cachedNotes = showNotes[mediaId].orEmpty()
        val showNotesLoaded = (mediaId in hydratedShowNotes) || cachedNotes.isNotEmpty()
        val isFeedRefreshing = feedFetch?.isRefreshing == true ||
            (refreshProgress.active && refreshProgress.currentTitle == feed.title)
        val canAutoRefresh = (feedPrefs[feedId]?.autoRefresh ?: showDefaults.autoRefresh) &&
            feed.lastError.isNullOrBlank() &&
            feed.consecutiveMisses == 0
        return builder(ep, feed, cachedChapters, cachedNotes, playback, showNotesLoaded, isFeedRefreshing, canAutoRefresh)
    }

    fun patchStar(feedId: String, episodeId: String, starred: Boolean, at: Long) {
        fun patch(ep: Episode) = ep.copy(starred = starred, starredAt = at)
        episodes.computeIfPresent("$feedId.$episodeId") { _, ep -> patch(ep) }
        shows.computeIfPresent(feedId) { _, state ->
            state.copy(episodes = state.episodes.map { if (it.id == episodeId) patch(it) else it })
                .also { showFlows[feedId]?.value = it }
        }
    }

    /** Patch episode and show caches without re-querying SQLite. */
    fun patchDownload(patch: EpisodeDownloadPatch) {
        val mediaId = "${patch.feedId}.${patch.episodeId}"
        episodes.computeIfPresent(mediaId) { _, ep -> applyDownloadPatch(ep, patch) }
        shows.computeIfPresent(patch.feedId) { _, state ->
            val idx = state.episodes.indexOfFirst { it.id == patch.episodeId }
            if (idx < 0) return@computeIfPresent state
            val updatedList = state.episodes.toMutableList()
            val patched = applyDownloadPatch(updatedList[idx], patch)
            updatedList[idx] = patched
            episodes[mediaId] = patched
            val next = state.copy(episodes = updatedList)
            showFlows[patch.feedId]?.value = next
            next
        }
    }

    /**
     * Stale-while-revalidate: flips `isRefreshing` and `lastFetchError` on cached shows
     * and any active `showFlows` (including synthesized shells) without ever clearing existing `episodes`.
     */
    fun patchRefreshStates(
        feedStates: Map<String, FeedFetchState>,
        refreshProgress: RefreshProgress,
    ) {
        for ((feedId, existing) in shows) {
            val feedFetch = feedStates[feedId]
            val isRefreshing = feedFetch?.isRefreshing == true ||
                (refreshProgress.active && refreshProgress.currentTitle == existing.feed.title)
            val lastErr = if (isRefreshing || !existing.effectivePrefs.autoRefresh) null else (feedFetch?.lastFetchError ?: existing.feed.lastError)
            if (isRefreshing != existing.isRefreshing || lastErr != existing.lastFetchError) {
                val updated = existing.copy(isRefreshing = isRefreshing, lastFetchError = lastErr)
                shows[feedId] = updated
                showFlows[feedId]?.value = updated
            }
        }
        for ((feedId, flow) in showFlows) {
            if (shows.containsKey(feedId)) continue
            val existing = flow.value ?: continue
            val feedFetch = feedStates[feedId]
            val isRefreshing = feedFetch?.isRefreshing == true ||
                (refreshProgress.active && refreshProgress.currentTitle == existing.feed.title)
            val lastErr = if (isRefreshing || !existing.effectivePrefs.autoRefresh) null else (feedFetch?.lastFetchError ?: existing.feed.lastError)
            if (isRefreshing != existing.isRefreshing || lastErr != existing.lastFetchError) {
                flow.value = existing.copy(isRefreshing = isRefreshing, lastFetchError = lastErr)
            }
        }
    }

    /** Optimistically patches played state in memory on Frame 0 (zero DB wait). */
    fun patchPlayed(
        targets: List<Pair<String, String>>,
        played: Boolean,
        now: Long,
        resetPosition: Boolean = !played,
    ) {
        val byFeed = targets.groupBy({ it.first }, { it.second })
        for ((feedId, epIds) in byFeed) {
            val idSet = epIds.toHashSet()
            for (epId in idSet) {
                episodes.computeIfPresent("$feedId.$epId") { _, ep ->
                    ep.copy(
                        played = played,
                        playedAt = now,
                        completedAt = if (played) now else 0L,
                        positionMs = if (resetPosition) 0L else ep.positionMs,
                    )
                }
            }
            shows.computeIfPresent(feedId) { _, state ->
                var changed = false
                val updatedList = state.episodes.map { ep ->
                    if (ep.id in idSet) {
                        changed = true
                        val nextEp = ep.copy(
                            played = played,
                            playedAt = now,
                            completedAt = if (played) now else 0L,
                            positionMs = if (resetPosition) 0L else ep.positionMs,
                        )
                        episodes[nextEp.mediaId] = nextEp
                        nextEp
                    } else ep
                }
                if (!changed) state
                else state.copy(episodes = updatedList).also { showFlows[feedId]?.value = it }
            }
        }
    }

    /** Optimistically restores exact `(played, positionMs, playedAt, completedAt)` in memory on Undo (C5). */
    fun restorePlayed(snapshots: List<PlayedUndoSnapshot>) {
        val byFeed = snapshots.groupBy { it.feedId }
        for ((feedId, list) in byFeed) {
            val map = list.associateBy { it.episodeId }
            for (s in list) {
                episodes.computeIfPresent("${s.feedId}.${s.episodeId}") { _, ep ->
                    ep.copy(
                        played = s.played,
                        positionMs = s.positionMs.coerceAtLeast(0L),
                        playedAt = s.playedAt,
                        completedAt = s.completedAt,
                    )
                }
            }
            shows.computeIfPresent(feedId) { _, state ->
                var changed = false
                val updatedList = state.episodes.map { ep ->
                    val s = map[ep.id]
                    if (s != null) {
                        changed = true
                        val nextEp = ep.copy(
                            played = s.played,
                            positionMs = s.positionMs.coerceAtLeast(0L),
                            playedAt = s.playedAt,
                            completedAt = s.completedAt,
                        )
                        episodes[nextEp.mediaId] = nextEp
                        nextEp
                    } else ep
                }
                if (!changed) state
                else state.copy(episodes = updatedList).also { showFlows[feedId]?.value = it }
            }
        }
    }

    fun countPlayedDownloadsIfCached(feedId: String): Int? =
        shows[feedId]?.episodes?.count { it.played && it.downloadState == DownloadState.DOWNLOADED }

    private fun applyDownloadPatch(ep: Episode, patch: EpisodeDownloadPatch): Episode =
        if (patch.state == DownloadState.NONE) {
            ep.copy(
                downloadState = DownloadState.NONE,
                downloadProgress = 0f,
                localPath = null,
                downloadOrigin = DownloadOrigin.NONE,
            )
        } else {
            ep.copy(
                downloadState = patch.state,
                downloadProgress = patch.progress.coerceIn(0f, 1f),
                localPath = patch.localPath ?: ep.localPath,
                downloadOrigin = patch.origin ?: ep.downloadOrigin,
                fileSizeBytes = patch.fileSizeBytes?.takeIf { it > 0L } ?: ep.fileSizeBytes,
            )
        }

    private fun trimShowsIfNeeded() {
        if (shows.size <= maxCachedShows) return
        val evictCandidates = showAccessOrder.entries
            .filter { (fid, _) -> (showFlows[fid]?.subscriptionCount?.value ?: 0) == 0 }
            .sortedBy { it.value }
        val toDrop = (shows.size - maxCachedShows).coerceAtLeast(0)
        for ((fid, _) in evictCandidates.take(toDrop)) {
            shows.remove(fid)
            showFlows.remove(fid)
            showAccessOrder.remove(fid)
        }
    }

    private fun trimEpisodesIfNeeded() {
        if (episodes.size <= maxCachedEpisodes) return
        val activeIds = HashSet<String>()
        for (state in shows.values) {
            for (ep in state.episodes) activeIds.add(ep.mediaId)
        }
        val iter = episodes.keys.iterator()
        while (episodes.size > maxCachedEpisodes && iter.hasNext()) {
            val key = iter.next()
            if (key !in activeIds) iter.remove()
        }
    }
}
