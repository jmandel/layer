package dev.mandel.layer.pods.model

import android.app.Activity
import android.content.Context
import android.content.Intent
import dev.mandel.layer.client.LayerSession
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Primary boundary between `pods-core` (db, sync, rss, refresh, download, playback)
 * and `pods-ui` (Compose UI, widgets, shortcuts).
 *
 * Obtain the singleton instance via `PodsController.from(context)`.
 */
interface PodsController {
    val homeState: StateFlow<HomeState>
    val recentState: StateFlow<RecentState>
    val predictionsState: StateFlow<PredictionsState>
    val playbackState: StateFlow<PlaybackStateUi>
    val queueState: StateFlow<List<QueuedEpisode>>
    fun isOnline(): Boolean
    val downloadsState: StateFlow<DownloadsActivityState>
    val archivedFeeds: StateFlow<List<Feed>>
    val episodeDisplayPrefs: StateFlow<EpisodeDisplayPrefs>
    val sleepTimerPresets: StateFlow<List<Int>>
    val showDefaults: StateFlow<ShowDefaults>
    val showDefaultsSummary: StateFlow<ShowDefaultsSummary>
    val tasteProfileState: StateFlow<TasteProfileUi>
    val episodeAiScores: StateFlow<Map<String, EpisodeAiScore>>
    val autoTranscribeBlockedReason: StateFlow<String?>

    /** Synchronous, lock-free Frame-0 peek for ShowPage (never touches SQLite). */
    fun peekShow(feedId: String): ShowDetailState?
    /** Synchronous, lock-free Frame-0 peek for EpisodePage (never touches SQLite). */
    fun peekEpisode(feedId: String, episodeId: String): EpisodeDetailState?
    fun observeShow(feedId: String): Flow<ShowDetailState?>
    fun observeEpisode(feedId: String, episodeId: String): Flow<EpisodeDetailState?>
    /** Per-episode reactive transcript & quote state (strictly isolated from Home/Show state). */
    fun observeEpisodeTranscript(feedId: String, episodeId: String): Flow<EpisodeTranscriptUi>
    fun getEpisodeChapters(feedId: String, episodeId: String): List<Chapter>
    fun observeSearch(query: Flow<String>, filters: Flow<Set<SearchFilter>>): Flow<SearchResults>

    // Synchronous snapshots for AppWidgetProvider & launcher shortcuts (safe on background/widget threads)
    fun getFeedSnapshot(feedId: String): Feed?
    fun getAllFeedsSnapshot(): List<Feed>
    fun getRecentSnapshot(limit: Int = 3): List<RecentEpisode> = emptyList()
    fun getTopSuggestedSnapshot(limit: Int = 3): List<PredictedEpisode>
    fun getPlaybackSnapshot(): PlaybackStateUi

    // Home Feed Sorting & View Mode
    fun setFeedSortMode(mode: FeedSortMode)
    fun setFeedViewMode(mode: FeedViewMode)
    fun setEpisodeDisplayPrefs(prefs: EpisodeDisplayPrefs)

    // Predictions & Smart Predictive Cache (Wi-Fi + Charging)
    fun setPredictiveCacheEnabled(enabled: Boolean)
    fun setPredictiveCacheBudgetBytes(bytes: Long)
    fun runPredictiveCacheNow()
    fun clearPredictiveCache()
    /** Promotes an AUTO_CACHE download to MANUAL so the predictive cache never evicts it. Accepts `episode.mediaId` or `episode.id`. */
    fun pinDownload(episodeId: String)
    fun pinDownload(feedId: String, episodeId: String)
    /** Records negative online-learning feedback and hides from top predictions. Accepts `episode.mediaId` or `episode.id`. */
    fun toggleStar(feedId: String, episodeId: String)
    fun setStarred(feedId: String, episodeId: String, starred: Boolean)
    fun dismissPrediction(episodeId: String)
    fun dismissPrediction(feedId: String, episodeId: String)

    // Playback
    fun play(target: PlayTarget)
    fun playEpisode(feedId: String, episodeId: String)
    /** Plays the episode starting at [positionMs] (or seeks & plays if already loaded). */
    fun playEpisodeAt(feedId: String, episodeId: String, positionMs: Long)
    /** If this episode is currently loaded, toggles play/pause instantly; otherwise starts playing immediately. */
    fun playOrToggleEpisode(feedId: String, episodeId: String)
    /** Immediately pauses playback and cancels any in-flight connect/probe request (<16 ms). */
    fun pause()
    fun togglePlayPause()
    fun seekTo(programmePositionMs: Long)
    fun skipForward(deltaMs: Long = 30_000L)
    fun skipBackward(deltaMs: Long = 10_000L)
    fun undoLastAdSkip()
    fun setPlaybackSpeed(speed: Float)
    fun toggleOneXSpeed()
    fun longPressTargetSpeed(feedId: String?, currentSpeed: Float): Float
    val suggestedSpeeds: List<Float>
    /** Updates the global default playback speed (applies immediately if current show inherits speed). */
    fun setGlobalPlaybackSpeed(speed: Float)
    /** Sets a per-show playback speed override, or clears it (`null`) to inherit the global default. */
    fun setShowPlaybackSpeed(feedId: String, speed: Float?)
    /** Set sleep timer in minutes (`1..480`); null cancels. */
    fun setSleepTimer(minutes: Int?)
    /** Sets a custom sleep timer in minutes (`1..480`) and remembers it in [sleepTimerPresets]. */
    fun setCustomSleepTimer(minutes: Int)
    /** Removes a remembered preset from [sleepTimerPresets]. */
    fun removeSleepTimerPreset(minutes: Int)
    /** Dismisses the mini-player when playback is paused/ended (advances to next queued paused, or clears). */
    fun dismissMiniPlayer()

    // Manual Up Next queue (never auto-advances; pops paused when current episode ends or is dismissed)
    fun enqueueEpisode(feedId: String, episodeId: String)
    fun removeFromQueue(feedId: String, episodeId: String)
    fun reorderQueue(orderedMediaIds: List<String>)
    fun clearQueue(): List<QueuedEpisode>
    fun restoreQueue(items: List<QueuedEpisode>)

    // Episodes & Downloads
    fun markPlayed(episodes: List<Pair<String, String>>, played: Boolean)
    /** Marks a single episode played/unplayed and returns a lossless Undo snapshot synchronously. */
    fun markPlayedWithSnapshot(feedId: String, episodeId: String, played: Boolean): PlayedUndoSnapshot?
    /** Marks multiple episodes played/unplayed and returns lossless Undo snapshots synchronously. */
    fun markPlayedWithSnapshots(episodes: List<Pair<String, String>>, played: Boolean): List<PlayedUndoSnapshot>
    /** Restores exact `(played, positionMs, playedAt, completedAt)` and cancels any pending auto-delete sweep. */
    fun restorePlayedState(snapshot: PlayedUndoSnapshot)
    /** Batch-restores exact played state snapshots and cancels pending auto-delete sweeps. */
    fun restorePlayedStates(snapshots: List<PlayedUndoSnapshot>)
    fun enqueueDownloads(episodes: List<Pair<String, String>>)
    /** Immediately cancels an active or queued download (aborts OkHttp Call, resets state to NONE). */
    fun cancelDownload(feedId: String, episodeId: String)
    /** Immediately cancels all active & queued downloads (aborts active OkHttp calls + clears queue). */
    fun cancelAllDownloads()
    /** Retries a single failed download (re-enqueues as MANUAL immediately). */
    fun retryDownload(feedId: String, episodeId: String)
    /** Retries all currently failed downloads (re-enqueues as MANUAL immediately). */
    fun retryAllFailedDownloads()
    /** Dismisses a single failed download back to NONE immediately. */
    fun dismissFailedDownload(feedId: String, episodeId: String)
    /** Dismisses all failed downloads back to NONE immediately. */
    fun dismissAllFailedDownloads()
    /** Deletes downloads / cancels in-flight downloads, refusing to delete the file actively played by ExoPlayer. */
    fun deleteDownloads(episodes: List<Pair<String, String>>): DeleteDownloadsResult
    /** Count of played downloaded episodes for a feed (used to confirm "Immediately after play" auto-delete). */
    fun countPlayedDownloads(feedId: String): Int
    /** Count + total bytes of played downloads across shows inheriting global `autoDeletePolicy`. */
    fun getGlobalDefaultPlayedDownloadsStats(): PlayedDownloadsStats
    fun estimateDownloadBytes(episodes: List<Pair<String, String>>): Long

    // Feeds & Preferences
    fun refreshAll(expedited: Boolean = true)
    /**
     * Refreshes only feeds with a non-negligible probability (>= 5%) of having updated since last
     * fetch. Invokes [onNothingDue] on the main thread if 0 feeds qualify right now.
     */
    fun refreshLikelyUpdated(onNothingDue: () -> Unit = {}) {
        refreshAll(expedited = true)
    }
    /** Auto-triggers a high-priority single-feed fetch if the feed has never been fetched or has no playable episodes (deduplicated per feedId). */
    fun ensureFeedLoaded(feedId: String)
    /** Forces an immediate high-priority single-feed fetch, bypassing any background bulk refresh queue (deduplicated per feedId). */
    fun refreshFeed(feedId: String, onError: ((String) -> Unit)? = null)
    fun updateFeedPrefs(prefs: FeedPrefs, refreshAfter: Boolean = false)
    /** Updates global [ShowDefaults]. When switching auto-delete to IMMEDIATE, [deletePlayedDownloadsNow] controls whether pre-existing played downloads are swept immediately or spared ("Only from now on"). */
    fun updateShowDefaults(defaults: ShowDefaults, deletePlayedDownloadsNow: Boolean = false)
    fun setFeedArchived(feedId: String, archived: Boolean)
    fun unsubscribeFeed(feedId: String)
    fun restoreFeed(feedId: String)
    /** Searches Apple Podcasts / iTunes directory for shows matching [query]. */
    suspend fun searchPodcasts(query: String): Result<List<PodcastSearchResult>> = Result.success(emptyList())
    /**
     * Validates [rawUrl] (following redirects, cleartext HTTPS fallback, and HTML RSS auto-discovery),
     * verifies it yields a playable podcast feed, and persists feed + episodes atomically ONLY on success.
     */
    suspend fun addShowByUrl(
        rawUrl: String,
        fallbackTitle: String? = null,
        fallbackArtworkUrl: String? = null,
    ): AddShowResult = AddShowResult.Failure("Not available")
    fun importOpml(xmlContent: String, onResult: (Result<Int>) -> Unit = {})
    fun importFeedsTsv(tsvContent: String, onResult: (Result<Int>) -> Unit = {})

    // Library Export & Import (works identically with or without Layer)
    fun getLibraryExportStats(): LibraryExportStats = LibraryExportStats()
    fun exportLibrary(options: LibraryExportOptions, onResult: (Result<LibraryExportResult>) -> Unit) {}
    fun importLibrary(rawContent: String, onResult: (Result<LibraryImportResult>) -> Unit) {}

    // Transcripts, Quotes & Overnight Charging Auto-Transcribe (Phase 2)
    fun startTranscription(
        feedId: String,
        episodeId: String,
        preferredSourceUrl: String? = null,
        forceOnDevice: Boolean = false,
    ) {}
    fun pauseTranscription(feedId: String, episodeId: String) {}
    fun cancelTranscription(feedId: String, episodeId: String) {}
    fun deleteTranscript(feedId: String, episodeId: String) {}
    fun reprioritizeTranscription(feedId: String, episodeId: String, rawAnchorMs: Long) {}
    fun saveQuote(
        feedId: String,
        episodeId: String,
        body: String,
        startMs: Long? = null,
        endMs: Long? = null,
        displayMs: Long? = null,
    ): EpisodeQuote? = null
    fun deleteQuote(quoteId: String) {}
    fun restoreQuote(quoteId: String) {}
    fun recordQuoteCopy(feedId: String, episodeId: String) {}
    fun setGlobalAutoTranscribe(enabled: Boolean) {}
    fun setFeedAutoTranscribe(feedId: String, enabled: Boolean?) {}
    fun openLayerAiSettingsIntent(): Intent = Intent()
    fun openLayerAiAccessIntent(): Intent = openLayerAiSettingsIntent()

    // Inspectable Taste Memory & Optional Batched Recommendations (Phase 2)
    fun saveTasteProfile(manualText: String, learnedText: String) {}
    fun acceptTasteProposal(editedLearnedText: String? = null) {}
    fun discardTasteProposal() {}
    fun resetLearnedTaste() {}
    /** Resets both manual and learned sections and returns the previous profile for Undo. */
    fun resetAllTaste(): TasteProfile? = null
    fun restoreTasteProfile(snapshot: TasteProfile) {}
    fun setCloudRecommendationsEnabled(enabled: Boolean) {}
    fun setIncludeTranscriptExcerpts(enabled: Boolean) {}
    fun approveCloudRoute(routeKey: String) {}
    fun isCurrentCloudRouteApproved(): Boolean = false
    suspend fun previewTasteProfileUpdate(useLocalOnly: Boolean = false): TastePayloadPreview? = null
    suspend fun previewTasteRecommendations(useLocalOnly: Boolean = false): TastePayloadPreview? = null
    fun generateTasteUpdate(useLocalOnly: Boolean = false) {}
    fun refreshTasteRecommendations(useLocalOnly: Boolean = false) {}
    fun applyPendingTasteRanking() {}
    fun refreshTasteRouteInfo() {}

    // Layer Sync & Trash
    fun requestLayerAccess()
    /** Background-thread check: true if Layer already grants `antennapod.` access (no prompt needed). */
    fun hasLayerAccessNow(): Boolean = false
    /** Re-probes whether Layer is installed (off-main) and seamlessly attaches/detaches sync. */
    fun refreshLayerAvailability() {}
    /** Dismisses the optional Home Layer connect card permanently (Settings always keeps Connect). */
    fun dismissLayerCard() {}
    fun triggerLayerSync()
    fun openLayerAccessIntent(): Intent
    fun openLayerTrash(activity: Activity)
    fun attachSession(activity: Activity): LayerSession

    interface Provider {
        val controller: PodsController
    }

    companion object {
        fun from(context: Context): PodsController =
            (context.applicationContext as Provider).controller
    }
}
