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
    val predictionsState: StateFlow<PredictionsState>
    val playbackState: StateFlow<PlaybackStateUi>
    val archivedFeeds: StateFlow<List<Feed>>
    val episodeDisplayPrefs: StateFlow<EpisodeDisplayPrefs>

    fun observeShow(feedId: String): Flow<ShowDetailState?>
    fun observeEpisode(feedId: String, episodeId: String): Flow<EpisodeDetailState?>
    fun getEpisodeChapters(feedId: String, episodeId: String): List<Chapter>
    fun observeSearch(query: Flow<String>, filters: Flow<Set<SearchFilter>>): Flow<SearchResults>

    // Synchronous snapshots for AppWidgetProvider & launcher shortcuts (safe on background/widget threads)
    fun getFeedSnapshot(feedId: String): Feed?
    fun getAllFeedsSnapshot(): List<Feed>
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
    /** Set sleep timer in minutes; null cancels; -1 means end of current episode. */
    fun setSleepTimer(minutes: Int?)

    // Episodes & Downloads
    fun markPlayed(episodes: List<Pair<String, String>>, played: Boolean)
    fun enqueueDownloads(episodes: List<Pair<String, String>>)
    fun deleteDownloads(episodes: List<Pair<String, String>>)
    fun estimateDownloadBytes(episodes: List<Pair<String, String>>): Long

    // Feeds & Preferences
    fun refreshAll(expedited: Boolean = true)
    /** Auto-triggers a high-priority single-feed fetch if the feed has never been fetched or has no playable episodes (deduplicated per feedId). */
    fun ensureFeedLoaded(feedId: String)
    /** Forces an immediate high-priority single-feed fetch, bypassing any background bulk refresh queue (deduplicated per feedId). */
    fun refreshFeed(feedId: String)
    fun updateFeedPrefs(prefs: FeedPrefs)
    fun setFeedArchived(feedId: String, archived: Boolean)
    fun unsubscribeFeed(feedId: String)
    fun restoreFeed(feedId: String)
    fun subscribeUrl(url: String, onResult: (Result<Feed>) -> Unit = {})
    fun importOpml(xmlContent: String, onResult: (Result<Int>) -> Unit = {})
    fun importFeedsTsv(tsvContent: String, onResult: (Result<Int>) -> Unit = {})

    // Layer Sync & Trash
    fun requestLayerAccess()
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
