package dev.mandel.layer.pods.playback

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaConstants
import dev.mandel.layer.pods.art.ArtworkCache
import dev.mandel.layer.pods.art.PodsArtworkProvider
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedSortMode
import dev.mandel.layer.pods.model.PredictedEpisode
import dev.mandel.layer.pods.model.SearchResults
import java.util.Locale
import kotlin.math.abs

/**
 * Pure, framework-independent Android Auto & Media3 `MediaLibrarySession` logic.
 *
 * Kept strictly decoupled from Android `Service`/`Bundle`/`Uri` runtime stubs so every
 * browse-tree route, content-style hint, badge extra, voice search match, speed cycle,
 * and non-autoplay resumption contract is directly unit-testable on the JVM.
 */
@OptIn(UnstableApi::class)
object AndroidAutoLibrary {

    const val ROOT_ID = "root"
    const val NODE_FOR_YOU = "for_you"
    const val NODE_SUBSCRIPTIONS = "subscriptions"
    const val NODE_IN_PROGRESS = "in_progress"
    const val NODE_DOWNLOADED = "downloaded"
    /** Kept directly routable for Nightstand & legacy MediaBrowser compatibility. */
    const val NODE_RECENT = "recent"
    const val FEED_PREFIX = "feed:"
    const val MAX_PAGE_SIZE = 100

    const val GOOGLE_QUICK_SEARCH_BOX = "com.google.android.googlequicksearchbox"

    // Standard Android Auto / MediaBrowser root capability extras
    const val EXTRA_CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
    const val EXTRA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"

    // Verified Media3 1.10.0 MediaConstants keys
    const val EXTRA_COMPLETION_STATUS = MediaConstants.EXTRAS_KEY_COMPLETION_STATUS
    const val EXTRA_COMPLETION_PERCENTAGE = MediaConstants.EXTRAS_KEY_COMPLETION_PERCENTAGE
    const val EXTRA_DOWNLOAD_STATUS = MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS

    // Nightstand & AntennaPod L browse extras
    const val EXTRA_PLAYED = "dev.mandel.antennapod.PLAYED"
    const val EXTRA_POSITION_MS = "dev.mandel.antennapod.POSITION_MS"
    const val EXTRA_DURATION_MS = "dev.mandel.antennapod.DURATION_MS"

    // Custom Media3 SessionCommand actions for Android Auto transport controls
    const val ACTION_CYCLE_SPEED = "dev.mandel.layer.pods.CYCLE_SPEED"
    const val ACTION_UNDO_AD_SKIP = "dev.mandel.layer.pods.UNDO_AD_SKIP"

    val SPEED_CYCLE: FloatArray = floatArrayOf(1.0f, 1.2f, 1.5f, 2.0f)

    data class TopTabSpec(
        val id: String,
        val title: String,
        val iconResName: String,
        val browsableStyle: Int,
        val playableStyle: Int,
    )

    val TOP_LEVEL_TABS: List<TopTabSpec> = listOf(
        TopTabSpec(
            id = NODE_FOR_YOU,
            title = "For You",
            iconResName = "ic_aa_tab_for_you",
            browsableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            playableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
        ),
        TopTabSpec(
            id = NODE_SUBSCRIPTIONS,
            title = "Shows",
            iconResName = "ic_aa_tab_shows",
            browsableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
            playableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
        ),
        TopTabSpec(
            id = NODE_IN_PROGRESS,
            title = "In Progress",
            iconResName = "ic_aa_tab_in_progress",
            browsableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            playableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
        ),
        TopTabSpec(
            id = NODE_DOWNLOADED,
            title = "Downloaded",
            iconResName = "ic_aa_tab_downloaded",
            browsableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            playableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
        ),
    )

    /**
     * Routes `onGetLibraryRoot` requests:
     * - `isRecent == true` → `in_progress`
     * - `isSuggested == true` or `com.google.android.googlequicksearchbox` → `for_you`
     * - otherwise → `root` (4-tab top-level tree)
     */
    fun resolveRootId(
        browserPackage: String?,
        isSuggested: Boolean,
        isRecent: Boolean,
    ): String = when {
        isRecent -> NODE_IN_PROGRESS
        isSuggested || browserPackage == GOOGLE_QUICK_SEARCH_BOX -> NODE_FOR_YOU
        else -> ROOT_ID
    }

    /** Root `LibraryParams` extras map: grid for Shows, overridden to list for episode containers. */
    fun rootExtrasMap(): Map<String, Any> = mapOf(
        EXTRA_CONTENT_STYLE_SUPPORTED to true,
        EXTRA_SEARCH_SUPPORTED to true,
        MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE to MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
        MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE to MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
    )

    /** Per-node content style hint override (`GRID_ITEM` for Shows, `LIST_ITEM` for episode lists). */
    fun contentStyleForNode(nodeId: String): Pair<Int, Int> = when (nodeId) {
        NODE_SUBSCRIPTIONS ->
            MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM to MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
        else ->
            MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM to MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
    }

    data class EpisodeBadgeExtras(
        val completionStatus: Int,
        val completionPercentage: Double?,
        val downloadStatus: Long,
        val played: Boolean,
        val positionMs: Long,
        val durationMs: Long,
    )

    /** Computes Media3 1.10.0 completion/download extras + Nightstand compat extras for [ep]. */
    fun computeEpisodeExtras(ep: Episode): EpisodeBadgeExtras {
        val dur = ep.effectiveDurationMs
        val status = when {
            ep.played -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED
            ep.positionMs > 0L -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED
            else -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
        }
        val pct = when {
            ep.played -> 1.0
            dur > 0L -> (ep.positionMs.toDouble() / dur.toDouble()).coerceIn(0.0, 1.0)
            else -> null
        }
        val dlStatus = when (ep.downloadState) {
            DownloadState.DOWNLOADED -> MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED
            DownloadState.DOWNLOADING -> MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADING
            else -> MediaConstants.EXTRAS_VALUE_STATUS_NOT_DOWNLOADED
        }
        return EpisodeBadgeExtras(
            completionStatus = status,
            completionPercentage = pct,
            downloadStatus = dlStatus,
            played = ep.played,
            positionMs = ep.positionMs,
            durationMs = dur,
        )
    }

    /** Resolves raw artwork URL with feed fallback when an episode lacks per-episode artwork. */
    fun resolveArtworkUrl(ep: Episode, feed: Feed?): String =
        ep.imageUrl.trim().ifBlank { feed?.imageUrl?.trim().orEmpty() }

    /**
     * Resolves an Android Auto–safe `content://dev.mandel.layer.pods.artwork/...` URI string
     * for [ep] (falling back to [feed] artwork when episode artwork is blank).
     */
    fun resolveArtworkUriString(
        ep: Episode,
        feed: Feed? = null,
        size: Int = ArtworkCache.TILE,
    ): String? = PodsArtworkProvider.uriStringFor(resolveArtworkUrl(ep, feed), size)

    /** Resolves an Android Auto–safe `content://` URI string for a show's [feed] cover art. */
    fun resolveFeedArtworkUriString(
        feed: Feed,
        size: Int = ArtworkCache.TILE,
    ): String? = PodsArtworkProvider.uriStringFor(feed.imageUrl, size)

    /** Data-source abstraction for browse tree & resumption resolution (backed by `PodsRepository`). */
    interface BrowseDataSource {
        fun getPredictions(maxResults: Int): List<PredictedEpisode>
        fun getParkedEpisode(): Episode? = null
        fun getAllActiveFeeds(): List<Feed>
        fun getFeedSortMode(): FeedSortMode
        fun getInProgressEpisodes(limit: Int): List<Episode>
        fun getDownloadedEpisodes(): List<Episode>
        fun getRecentEpisodes(limit: Int, offset: Int): List<Episode>
        fun getEpisodesForFeed(feedId: String, limit: Int, offset: Int): List<Episode>
        fun getFeed(feedId: String): Feed?
    }

    sealed interface BrowseChild {
        data class Tab(val spec: TopTabSpec) : BrowseChild
        data class Show(val feed: Feed) : BrowseChild
        data class EpisodeEntry(val episode: Episode, val feed: Feed? = null) : BrowseChild
    }

    /** Resolves paginated children for any browse node, preserving Nightstand's `subscriptions` & `recent`. */
    fun resolveChildren(
        parentId: String,
        page: Int,
        pageSize: Int,
        source: BrowseDataSource,
    ): List<BrowseChild> {
        val safePage = page.coerceAtLeast(0)
        val safeSize = pageSize.coerceIn(1, MAX_PAGE_SIZE)
        val offset = safePage * safeSize

        return when {
            parentId == ROOT_ID -> TOP_LEVEL_TABS.drop(offset).take(safeSize).map { BrowseChild.Tab(it) }
            parentId == NODE_FOR_YOU -> source.getPredictions(maxResults = 30)
                .filter { it.episode.isCachedOrActive }
                .drop(offset)
                .take(safeSize)
                .map { BrowseChild.EpisodeEntry(it.episode, it.feed) }
            parentId == NODE_SUBSCRIPTIONS -> {
                val sorted = FeedSortMode.sortFeeds(source.getAllActiveFeeds(), source.getFeedSortMode())
                sorted.drop(offset).take(safeSize).map { BrowseChild.Show(it) }
            }
            parentId == NODE_IN_PROGRESS -> source.getInProgressEpisodes(limit = 50)
                .drop(offset)
                .take(safeSize)
                .map { BrowseChild.EpisodeEntry(it) }
            parentId == NODE_DOWNLOADED -> source.getDownloadedEpisodes()
                .drop(offset)
                .take(safeSize)
                .map { BrowseChild.EpisodeEntry(it) }
            parentId == NODE_RECENT -> source.getRecentEpisodes(limit = safeSize, offset = offset)
                .map { BrowseChild.EpisodeEntry(it) }
            parentId.startsWith(FEED_PREFIX) -> {
                val feedId = parentId.removePrefix(FEED_PREFIX)
                val feed = source.getFeed(feedId)
                source.getEpisodesForFeed(feedId, limit = safeSize, offset = offset)
                    .map { BrowseChild.EpisodeEntry(it, feed) }
            }
            else -> emptyList()
        }
    }

    sealed interface VoiceSearchResult {
        data object Resume : VoiceSearchResult
        data class MatchedEpisode(val episode: Episode, val feed: Feed? = null) : VoiceSearchResult
        data object NoMatch : VoiceSearchResult
    }

    private fun isPlayable(ep: Episode): Boolean =
        ep.mediaUrl.isNotBlank() || !ep.localPath.isNullOrBlank()

    /**
     * Resolves a voice / `MEDIA_PLAY_FROM_SEARCH` query:
     * 1. Empty / blank query → [VoiceSearchResult.Resume].
     * 2. Matches show title first (exact > article-stripped exact > prefix > first FTS feed match),
     *    picking that show's latest unplayed/in-progress playable episode (falling back to latest playable).
     * 3. Otherwise picks the first playable matching episode from [searchResults].
     */
    fun resolveVoiceQuery(
        rawQuery: String?,
        searchResults: SearchResults,
        episodesForFeed: (feedId: String) -> List<Episode>,
    ): VoiceSearchResult {
        val trimmed = rawQuery?.trim().orEmpty()
        if (trimmed.isEmpty()) return VoiceSearchResult.Resume

        val qLower = trimmed.lowercase(Locale.ROOT)
        val qAlpha = FeedSortMode.alphaSortKey(trimmed)

        if (searchResults.feeds.isNotEmpty()) {
            val rankedFeeds = searchResults.feeds.sortedBy { feed ->
                val titleLower = feed.title.trim().lowercase(Locale.ROOT)
                val titleAlpha = FeedSortMode.alphaSortKey(feed.title)
                when {
                    titleLower == qLower -> 0
                    titleAlpha == qAlpha -> 1
                    titleLower.startsWith(qLower) || titleAlpha.startsWith(qAlpha) -> 2
                    else -> 3
                }
            }
            for (feed in rankedFeeds) {
                val eps = episodesForFeed(feed.id)
                val picked = eps.firstOrNull { !it.played && isPlayable(it) }
                    ?: eps.firstOrNull { isPlayable(it) }
                if (picked != null) {
                    return VoiceSearchResult.MatchedEpisode(picked, feed)
                }
            }
        }

        val epMatch = searchResults.episodes.firstOrNull { isPlayable(it) }
        if (epMatch != null) {
            val matchedFeed = searchResults.feeds.firstOrNull { it.id == epMatch.feedId }
            return VoiceSearchResult.MatchedEpisode(epMatch, matchedFeed)
        }
        return VoiceSearchResult.NoMatch
    }

    /** Builds combined browse search results (matching shows first, then playable episodes). */
    fun buildBrowseSearchResults(searchResults: SearchResults): List<BrowseChild> {
        val out = ArrayList<BrowseChild>(searchResults.feeds.size + searchResults.episodes.size)
        for (feed in searchResults.feeds) {
            out += BrowseChild.Show(feed)
        }
        val seen = HashSet<String>()
        for (ep in searchResults.episodes) {
            if (isPlayable(ep) && seen.add(ep.mediaId)) {
                out += BrowseChild.EpisodeEntry(ep)
            }
        }
        return out
    }

    data class ResumptionPlan(
        val episode: Episode,
        val feed: Feed?,
        val startPositionMs: Long,
        val shouldAutoPlay: Boolean,
    )

    /**
     * Resolves the target episode for `onPlaybackResumption(isForPlayback)`.
     * Never authorizes autoplay when [isForPlayback] is `false`.
     */
    fun resolveResumptionPlan(
        isForPlayback: Boolean,
        currentEpisode: Episode?,
        currentFeed: Feed?,
        source: BrowseDataSource,
    ): ResumptionPlan? {
        val ep = currentEpisode
            ?: source.getParkedEpisode()?.takeIf(::isPlayable)
            ?: source.getInProgressEpisodes(limit = 1).firstOrNull { isPlayable(it) }
            ?: source.getPredictions(maxResults = 1).firstOrNull { isPlayable(it.episode) }?.episode
            ?: source.getRecentEpisodes(limit = 1, offset = 0).firstOrNull { isPlayable(it) }
            ?: return null
        val feed = if (currentFeed != null && currentFeed.id == ep.feedId) currentFeed else source.getFeed(ep.feedId)
        val startPos = if (ep.played) 0L else ep.positionMs.coerceAtLeast(0L)
        return ResumptionPlan(
            episode = ep,
            feed = feed,
            startPositionMs = startPos,
            shouldAutoPlay = isForPlayback,
        )
    }

    /** Cycles through `1.0× → 1.2× → 1.5× → 2.0× → 1.0×`. */
    fun nextCycleSpeed(currentSpeed: Float): Float {
        for (candidate in SPEED_CYCLE) {
            if (candidate > currentSpeed + 0.05f) return candidate
        }
        return SPEED_CYCLE[0]
    }

    /** Maps a playback speed to Media3 1.10.0 built-in `CommandButton` icon constant. */
    fun speedIconConstant(speed: Float): Int = when {
        abs(speed - 1.0f) < 0.06f -> CommandButton.ICON_PLAYBACK_SPEED_1_0
        abs(speed - 1.2f) < 0.06f -> CommandButton.ICON_PLAYBACK_SPEED_1_2
        abs(speed - 1.5f) < 0.06f -> CommandButton.ICON_PLAYBACK_SPEED_1_5
        abs(speed - 1.8f) < 0.06f -> CommandButton.ICON_PLAYBACK_SPEED_1_8
        abs(speed - 2.0f) < 0.06f -> CommandButton.ICON_PLAYBACK_SPEED_2_0
        else -> CommandButton.ICON_PLAYBACK_SPEED
    }

    fun formatSpeedLabel(speed: Float): String {
        val rounded = (speed * 10f).toInt() / 10f
        return if (rounded == rounded.toInt().toFloat()) {
            "${rounded.toInt()}.0× speed"
        } else {
            String.format(Locale.US, "%.1f× speed", rounded)
        }
    }
}
