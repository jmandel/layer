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
    val playbackState: StateFlow<PlaybackStateUi>
    val queue: StateFlow<List<Episode>>
    val archivedFeeds: StateFlow<List<Feed>>

    fun observeShow(feedId: String): Flow<ShowDetailState?>
    fun observeSearch(query: Flow<String>, filters: Flow<Set<SearchFilter>>): Flow<SearchResults>

    // Synchronous snapshots for AppWidgetProvider & launcher shortcuts (safe on background/widget threads)
    fun getFeedSnapshot(feedId: String): Feed?
    fun getAllFeedsSnapshot(): List<Feed>
    fun getTopSuggestedSnapshot(limit: Int = 3): List<NowPick>
    fun getPlaybackSnapshot(): PlaybackStateUi

    // Playback
    fun play(target: PlayTarget)
    fun playEpisode(feedId: String, episodeId: String)
    fun togglePlayPause()
    fun seekTo(programmePositionMs: Long)
    fun skipForward(deltaMs: Long = 30_000L)
    fun skipBackward(deltaMs: Long = 10_000L)
    fun undoLastAdSkip()
    fun setPlaybackSpeed(speed: Float)
    /** Set sleep timer in minutes; null cancels; -1 means end of current episode. */
    fun setSleepTimer(minutes: Int?)

    // Queue
    fun addToQueue(episodes: List<Pair<String, String>>, playNext: Boolean = false)
    fun removeFromQueue(feedId: String, episodeId: String)
    fun moveQueueItem(fromIndex: Int, toIndex: Int)
    fun clearQueue()

    // Episodes & Downloads
    fun markPlayed(episodes: List<Pair<String, String>>, played: Boolean)
    fun enqueueDownloads(episodes: List<Pair<String, String>>)
    fun deleteDownloads(episodes: List<Pair<String, String>>)
    fun estimateDownloadBytes(episodes: List<Pair<String, String>>): Long

    // Feeds & Preferences
    fun refreshAll(expedited: Boolean = true)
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
