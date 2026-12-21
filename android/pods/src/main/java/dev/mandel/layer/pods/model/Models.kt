package dev.mandel.layer.pods.model

enum class AutoDeletePolicy(val wire: String, val label: String) {
    IMMEDIATE("immediate", "Immediately after play"),
    AFTER_24H("24h", "24 h after play"),
    NEVER("never", "Never");

    companion object {
        fun fromWire(v: String?): AutoDeletePolicy = entries.firstOrNull { it.wire == v } ?: AFTER_24H
    }
}

enum class UserAgentMode(val wire: String, val label: String) {
    AUTO("auto", "Auto"),
    ANTENNAPOD("ap", "AntennaPod"),
    NONE("none", "None"),
    CHROME("chrome", "Chrome");

    companion object {
        fun fromWire(v: String?): UserAgentMode = entries.firstOrNull { it.wire == v } ?: AUTO
    }
}

enum class DownloadState(val code: Int) {
    NONE(0),
    QUEUED(1),
    DOWNLOADING(2),
    DOWNLOADED(3),
    FAILED(4);

    companion object {
        fun fromCode(code: Int): DownloadState = entries.firstOrNull { it.code == code } ?: NONE
    }
}

enum class DownloadOrigin(val wire: String) {
    NONE("NONE"),
    AUTO_CACHE("AUTO_CACHE"),
    MANUAL("MANUAL");

    companion object {
        fun fromWire(v: String?): DownloadOrigin = when (v?.uppercase()) {
            "AUTO_CACHE" -> AUTO_CACHE
            "MANUAL" -> MANUAL
            else -> NONE
        }
    }
}

enum class FeedSortMode(val wire: String, val label: String) {
    ALPHABETICAL("alpha", "A–Z"),
    RECENT_RELEASE("new", "New"),
    RECENTLY_PLAYED("played", "Played"),
    UNPLAYED("unplayed", "Unplayed");

    companion object {
        private val LEADING_ARTICLE = Regex("^(?:the|an?)\\s+", RegexOption.IGNORE_CASE)

        fun fromWire(v: String?): FeedSortMode = entries.firstOrNull { it.wire == v } ?: ALPHABETICAL

        /** Canonical alpha sort key ignoring leading English articles ("The ", "A ", "An "). */
        fun alphaSortKey(title: String): String =
            title.trim().replaceFirst(LEADING_ARTICLE, "").trim().lowercase()

        fun sortFeeds(feeds: List<Feed>, mode: FeedSortMode): List<Feed> = when (mode) {
            ALPHABETICAL -> feeds.sortedWith(
                compareBy<Feed> { alphaSortKey(it.title) }.thenBy { it.title.lowercase() }.thenBy { it.id },
            )
            RECENT_RELEASE -> feeds.sortedWith(
                compareByDescending<Feed> { it.newestReleaseAt }.thenBy { alphaSortKey(it.title) },
            )
            RECENTLY_PLAYED -> feeds.sortedWith(
                compareByDescending<Feed> { it.lastListenAt }
                    .thenByDescending { it.newestReleaseAt }
                    .thenBy { alphaSortKey(it.title) },
            )
            UNPLAYED -> feeds.sortedWith(
                compareByDescending<Feed> { it.unplayedCount }
                    .thenByDescending { it.newestReleaseAt }
                    .thenBy { alphaSortKey(it.title) },
            )
        }
    }
}

enum class FeedViewMode(val wire: String, val label: String) {
    TILES("tiles", "Tiles"),
    LIST("list", "List");

    companion object {
        fun fromWire(v: String?): FeedViewMode = entries.firstOrNull { it.wire == v } ?: TILES
    }
}

enum class SearchFilter {
    DOWNLOADED,
    IN_PROGRESS,
    PLAYED,
}

data class ShowDefaults(
    val autoRefresh: Boolean = DEFAULT_AUTO_REFRESH,
    val autoDownload: Boolean = DEFAULT_AUTO_DOWNLOAD,
    val autoDownloadKeep: Int = DEFAULT_AUTO_DOWNLOAD_KEEP,
    val autoDeletePolicy: AutoDeletePolicy = DEFAULT_AUTO_DELETE_POLICY,
    val removeAds: Boolean = DEFAULT_REMOVE_ADS,
    val playbackSpeed: Float = DEFAULT_PLAYBACK_SPEED,
) {
    companion object {
        const val DEFAULT_AUTO_REFRESH = true
        const val DEFAULT_AUTO_DOWNLOAD = false
        const val DEFAULT_AUTO_DOWNLOAD_KEEP = 3
        val DEFAULT_AUTO_DELETE_POLICY = AutoDeletePolicy.AFTER_24H
        const val DEFAULT_REMOVE_ADS = true
        const val DEFAULT_PLAYBACK_SPEED = 1.2f
        val DEFAULT = ShowDefaults()

        fun clampSpeed(speed: Float): Float =
            (kotlin.math.round(speed.coerceIn(0.5f, 3.0f) * 100f) / 100f)
    }
}

data class EffectiveFeedPrefs(
    val feedId: String,
    val autoRefresh: Boolean,
    val autoDownload: Boolean,
    val keepCount: Int,
    val autoDeletePolicy: AutoDeletePolicy,
    val removeAds: Boolean,
    val playbackSpeed: Float,
    val userAgent: UserAgentMode,
    val pinnedExactWake: Boolean,
)

data class ShowDefaultsSummary(
    val totalActiveShows: Int = 0,
    val autoRefreshCustomCount: Int = 0,
    val autoDownloadCustomCount: Int = 0,
    val autoDeleteCustomCount: Int = 0,
    val removeAdsCustomCount: Int = 0,
    val playbackSpeedCustomCount: Int = 0,
    val anyCustomShowCount: Int = 0,
) {
    val autoRefreshFollowCount: Int get() = (totalActiveShows - autoRefreshCustomCount).coerceAtLeast(0)
    val autoDownloadFollowCount: Int get() = (totalActiveShows - autoDownloadCustomCount).coerceAtLeast(0)
    val autoDeleteFollowCount: Int get() = (totalActiveShows - autoDeleteCustomCount).coerceAtLeast(0)
    val removeAdsFollowCount: Int get() = (totalActiveShows - removeAdsCustomCount).coerceAtLeast(0)
    val playbackSpeedFollowCount: Int get() = (totalActiveShows - playbackSpeedCustomCount).coerceAtLeast(0)
    val fullyFollowingShowCount: Int get() = (totalActiveShows - anyCustomShowCount).coerceAtLeast(0)
}

data class PlayedDownloadsStats(
    val count: Int = 0,
    val totalBytes: Long = 0L,
)

/**
 * Sparse per-show preferences. Nullable inheritable fields (`null` = inherit from [ShowDefaults]);
 * [autoDownload] and [keepCount] are coupled as a single override unit.
 */
data class FeedPrefs(
    val feedId: String,
    val autoDownload: Boolean? = null,
    val keepCount: Int? = null,
    val autoDeletePolicy: AutoDeletePolicy? = null,
    val removeAds: Boolean? = null,
    val userAgent: UserAgentMode = UserAgentMode.AUTO,
    val pinnedExactWake: Boolean = false,
    val autoRefresh: Boolean? = null,
    val playbackSpeed: Float? = null,
) {
    val isAutoRefreshCustom: Boolean get() = autoRefresh != null
    val isAutoDownloadCustom: Boolean get() = autoDownload != null || keepCount != null
    val isAutoDeleteCustom: Boolean get() = autoDeletePolicy != null
    val isRemoveAdsCustom: Boolean get() = removeAds != null
    val isPlaybackSpeedCustom: Boolean get() = playbackSpeed != null

    val customCount: Int
        get() = (if (isAutoRefreshCustom) 1 else 0) +
            (if (isAutoDownloadCustom) 1 else 0) +
            (if (isAutoDeleteCustom) 1 else 0) +
            (if (isRemoveAdsCustom) 1 else 0) +
            (if (isPlaybackSpeedCustom) 1 else 0)

    fun resolve(defaults: ShowDefaults = ShowDefaults.DEFAULT): EffectiveFeedPrefs = EffectiveFeedPrefs(
        feedId = feedId,
        autoRefresh = autoRefresh ?: defaults.autoRefresh,
        autoDownload = autoDownload ?: defaults.autoDownload,
        keepCount = (keepCount ?: defaults.autoDownloadKeep).coerceIn(1, 50),
        autoDeletePolicy = autoDeletePolicy ?: defaults.autoDeletePolicy,
        removeAds = removeAds ?: defaults.removeAds,
        playbackSpeed = ShowDefaults.clampSpeed(playbackSpeed ?: defaults.playbackSpeed),
        userAgent = userAgent,
        pinnedExactWake = pinnedExactWake,
    )
}

data class Feed(
    val id: String,
    val url: String,
    val title: String,
    val author: String = "",
    val description: String = "",
    val imageUrl: String = "",
    val archived: Boolean = false,
    val lastRefreshAt: Long = 0L,
    val etag: String? = null,
    val lastModified: String? = null,
    val nextCheckAt: Long = 0L,
    val consecutiveMisses: Int = 0,
    val medianGapHours: Double = 168.0,
    val cadenceSummary: String = "",
    val newestReleaseAt: Long = 0L,
    val lastListenAt: Long = 0L,
    val unplayedCount: Int = 0,
    val episodeCount: Int = 0,
    val latestEpisodeTitle: String? = null,
    val latestEpisodePublishedAt: Long = 0L,
    val inProgressEpisodeTitle: String? = null,
    val inProgressFraction: Float? = null,
    val lastError: String? = null,
) {
    val recencyAt: Long get() = maxOf(newestReleaseAt, lastListenAt)
}

data class Episode(
    val id: String,
    val feedId: String,
    val guid: String? = null,
    val mediaUrl: String,
    val title: String,
    val showTitle: String = "",
    val summary: String = "",
    val imageUrl: String = "",
    val publishedAt: Long = 0L,
    val durationMs: Long = 0L,
    val programmeDurationMs: Long = 0L,
    val positionMs: Long = 0L,
    val played: Boolean = false,
    val playedAt: Long = 0L,
    val completedAt: Long = 0L,
    val fileSizeBytes: Long = 0L,
    val downloadState: DownloadState = DownloadState.NONE,
    val downloadOrigin: DownloadOrigin = DownloadOrigin.NONE,
    val localPath: String? = null,
    val downloadProgress: Float = 0f,
    val adCutCount: Int = 0,
    val adCutTotalMs: Long = 0L,
    val season: Int? = null,
    val episodeNumber: Int? = null,
) {
    /** Plain-text cleaned episode description snippet (alias for [summary]). */
    val description: String get() = summary

    /** Effective duration in ms: prefers settled ad-free programme duration when known. */
    val effectiveDurationMs: Long get() = if (programmeDurationMs > 0L) programmeDurationMs else durationMs

    /** Stable composite key matching Layer's `antennapod.queue` record id and Media3 mediaId. */
    val mediaId: String get() = "$feedId.$id"

    val progressFraction: Float
        get() {
            val d = effectiveDurationMs
            return if (d > 0L) (positionMs.toFloat() / d.toFloat()).coerceIn(0f, 1f) else 0f
        }

    val isInProgress: Boolean
        get() = !played && positionMs > 10_000L && (effectiveDurationMs <= 0L || positionMs < effectiveDurationMs - 30_000L)

    /**
     * Stopped in the last 30 s (credits, outro) but never marked played: the dead zone
     * [isInProgress] excludes. Pausing or stopping here finishes the episode instead of
     * leaving it neither "in progress" nor "played".
     */
    val isNearEnd: Boolean
        get() = !played && positionMs > 10_000L && effectiveDurationMs > 30_000L && positionMs >= effectiveDurationMs - 30_000L

    val isReadyOffline: Boolean
        get() = downloadState == DownloadState.DOWNLOADED

    val isCachedOrActive: Boolean
        get() = isReadyOffline || downloadState == DownloadState.DOWNLOADING || downloadState == DownloadState.QUEUED

    val isAutoCached: Boolean
        get() = downloadState == DownloadState.DOWNLOADED && downloadOrigin == DownloadOrigin.AUTO_CACHE

    val isPinnedDownload: Boolean
        get() = downloadState == DownloadState.DOWNLOADED && downloadOrigin == DownloadOrigin.MANUAL
}

data class PredictedEpisode(
    val episode: Episode,
    val feed: Feed,
    val score: Float,
    val reason: String,
    val downloadOrigin: DownloadOrigin = episode.downloadOrigin,
    val estimatedBytes: Long = 0L,
)

data class PredictiveCacheStatus(
    val enabled: Boolean = true,
    val budgetBytes: Long = DEFAULT_BUDGET_BYTES,
    val usedBytes: Long = 0L,
    val cachedCount: Int = 0,
    val manualUsedBytes: Long = 0L,
    val manualCount: Int = 0,
    val isRunning: Boolean = false,
    val currentTitle: String? = null,
    val lastRunAt: Long = 0L,
    val lastError: String? = null,
) {
    val usageFraction: Float
        get() = if (budgetBytes > 0L) (usedBytes.toFloat() / budgetBytes.toFloat()).coerceIn(0f, 1f) else 0f

    companion object {
        const val DEFAULT_BUDGET_BYTES: Long = 5L * 1024L * 1024L * 1024L // 5 GiB
    }
}

data class PredictionsState(
    val predictions: List<PredictedEpisode> = emptyList(),
    val cacheStatus: PredictiveCacheStatus = PredictiveCacheStatus(),
    val isRefreshing: Boolean = false,
)

data class RecentEpisode(
    val episode: Episode,
    val feed: Feed,
)

data class RecentState(
    val episodes: List<RecentEpisode> = emptyList(),
    val loaded: Boolean = false,
    val isRefreshing: Boolean = false,
)

data class Chapter(
    val title: String,
    val startMs: Long,
    val endMs: Long = 0L,
    val url: String? = null,
)

data class AdCutSegment(
    val startMs: Long,
    val endMs: Long,
    val label: String = "Ad",
    val confidence: Float = 1f,
)

data class PlaybackStateUi(
    val episode: Episode? = null,
    val feed: Feed? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isLoading: Boolean = false,
    val statusText: String? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val speed: Float = ShowDefaults.DEFAULT_PLAYBACK_SPEED,
    val isSpeedCustomForShow: Boolean = false,
    val sleepTimerRemainingMs: Long? = null,
    val chapters: List<Chapter> = emptyList(),
    val adCutCount: Int = 0,
    val adCutTotalMs: Long = 0L,
    val adCutSegments: List<AdCutSegment> = emptyList(),
    val canUndoAdSkip: Boolean = false,
    val lastSkippedAdLabel: String? = null,
    val error: String? = null,
) {
    /** Active chapter at [positionMs], or null when no chapter covers the current position. */
    val currentChapter: Chapter?
        get() {
            if (chapters.isEmpty()) return null
            val candidate = chapters
                .filter { it.startMs <= positionMs }
                .maxByOrNull { it.startMs }
                ?: return null
            if (candidate.endMs > candidate.startMs && positionMs >= candidate.endMs) return null
            return candidate
        }

    /** Trimmed title of [currentChapter], or null when none/blank. */
    val currentChapterTitle: String?
        get() = currentChapter?.title?.trim()?.takeIf { it.isNotEmpty() }

    /** True during the ~15 s window after an automatic ad skip when Undo is available. */
    val recentAdSkipActive: Boolean
        get() = canUndoAdSkip
}

data class SearchResults(
    val query: String = "",
    val activeFilters: Set<SearchFilter> = emptySet(),
    val feeds: List<Feed> = emptyList(),
    val episodes: List<Episode> = emptyList(),
)

data class RefreshProgress(
    val active: Boolean = false,
    val completed: Int = 0,
    val total: Int = 0,
    val currentTitle: String? = null,
    val lastError: String? = null,
    val succeededCount: Int = 0,
    val failedCount: Int = 0,
    val runSeq: Long = 0L,
) {
    val fraction: Float get() = if (total > 0) (completed.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
    val allFailed: Boolean get() = !active && total > 0 && failedCount == total && succeededCount == 0
}

data class DownloadProgress(
    val activeCount: Int = 0,
    val overallFraction: Float = 0f,
    val currentTitle: String? = null,
)

data class DownloadQueueItem(
    val feedId: String,
    val episodeId: String,
    val mediaId: String,
    val episodeTitle: String,
    val feedTitle: String,
    val imageUrl: String,
    val state: DownloadState, // DOWNLOADING, QUEUED, FAILED
    val origin: DownloadOrigin, // MANUAL or AUTO_CACHE
    val progress: Float, // 0f..1f
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val error: String? = null,
)

data class DownloadsActivityState(
    val active: List<DownloadQueueItem> = emptyList(),
    val queued: List<DownloadQueueItem> = emptyList(),
    val failed: List<DownloadQueueItem> = emptyList(),
    val completedInBatch: Int = 0,
) {
    val activeAndQueuedCount: Int get() = active.size + queued.size
    val batchTotal: Int get() = completedInBatch + activeAndQueuedCount
    val hasActivity: Boolean get() = active.isNotEmpty() || queued.isNotEmpty() || failed.isNotEmpty()
    val overallFraction: Float
        get() {
            val total = batchTotal
            if (total <= 0) return 0f
            val activeSum = active.sumOf { it.progress.coerceIn(0f, 1f).toDouble() }
            return ((completedInBatch.toDouble() + activeSum) / total.toDouble()).toFloat().coerceIn(0f, 1f)
        }
    val remainingBytesEstimate: Long
        get() {
            var remaining = 0L
            for (item in active) {
                val total = item.totalBytes.coerceAtLeast(0L)
                if (total > 0L) {
                    val done = if (item.bytesDownloaded > 0L) {
                        item.bytesDownloaded.coerceAtMost(total)
                    } else {
                        (total.toDouble() * item.progress.coerceIn(0f, 1f)).toLong()
                    }
                    remaining += (total - done).coerceAtLeast(0L)
                }
            }
            for (item in queued) {
                remaining += item.totalBytes.coerceAtLeast(0L)
            }
            return remaining
        }
}

/**
 * Single derived Layer mode shared across every UI surface (UX Manifesto §11):
 * Layer being absent always wins over a remembered grant, and unchecked startup
 * draws the calm standalone UI without flashing Layer prompts.
 */
enum class LayerSyncMode { STANDALONE, OFFERED, CONNECTED }

data class LayerSyncState(
    val granted: Boolean = false,
    val available: Boolean = true,
    val checked: Boolean = false,
    val stale: Boolean = false,
    val lastOkAt: Long = 0L,
    val error: String? = null,
    val feedsSynced: Boolean = false,
) {
    val mode: LayerSyncMode
        get() = when {
            !available -> LayerSyncMode.STANDALONE
            granted -> LayerSyncMode.CONNECTED
            checked -> LayerSyncMode.OFFERED
            else -> LayerSyncMode.STANDALONE
        }
}

data class HomeState(
    val feeds: List<Feed> = emptyList(),
    val sortMode: FeedSortMode = FeedSortMode.ALPHABETICAL,
    val viewMode: FeedViewMode = FeedViewMode.TILES,
    val archivedCount: Int = 0,
    val refresh: RefreshProgress = RefreshProgress(),
    val download: DownloadProgress = DownloadProgress(),
    val sync: LayerSyncState = LayerSyncState(),
    val totalFeedCount: Int = 0,
    val layerCardDismissed: Boolean = false,
)

data class EpisodeDisplayPrefs(
    val showDate: Boolean = true,
    val showDuration: Boolean = true,
    val descriptionLines: Int = 2, // 0 (off), 1, 2, or 3
    val showEpisodeArt: Boolean = true,
    val showEpisodeNumber: Boolean = false,
    val showFileSize: Boolean = false,
    val showAdCutCount: Boolean = true,
)

data class FeedFetchState(
    val isRefreshing: Boolean = false,
    val lastFetchError: String? = null,
)

data class ShowDetailState(
    val feed: Feed,
    val prefs: FeedPrefs,
    val episodes: List<Episode>,
    val isRefreshing: Boolean = false,
    val lastFetchError: String? = null,
    val episodesLoaded: Boolean = true,
    val defaults: ShowDefaults = ShowDefaults.DEFAULT,
) {
    val effectivePrefs: EffectiveFeedPrefs get() = prefs.resolve(defaults)
}

data class EpisodeDetailState(
    val episode: Episode,
    val feed: Feed,
    val chapters: List<Chapter> = emptyList(),
    val showNotesHtml: String = "",
    val isCurrent: Boolean = false,
    val isPlaying: Boolean = false,
    val isLoading: Boolean = false,
    val statusText: String? = null,
    val positionMs: Long = episode.positionMs,
    val durationMs: Long = episode.effectiveDurationMs,
    val showNotesLoaded: Boolean = true,
    val isFeedRefreshing: Boolean = false,
    val canAutoRefresh: Boolean = true,
)

data class PlayedUndoSnapshot(
    val feedId: String,
    val episodeId: String,
    val played: Boolean,
    val positionMs: Long,
    val playedAt: Long,
    val completedAt: Long,
)

data class DeleteDownloadsResult(
    val deletedCount: Int,
    val skippedPlayingCount: Int = 0,
    val message: String? = null,
)

enum class LibraryExportFormat {
    OPML,
    PODS_JSON,
}

data class LibraryExportOptions(
    val format: LibraryExportFormat,
    val includePlaybackHistory: Boolean = true,
)

data class LibraryExportStats(
    val activeFeedCount: Int = 0,
    val archivedFeedCount: Int = 0,
    val customPrefsCount: Int = 0,
    val touchedEpisodeCount: Int = 0,
) {
    val totalFeedCount: Int get() = activeFeedCount + archivedFeedCount
}

data class LibraryExportResult(
    val format: LibraryExportFormat,
    val feedCount: Int,
    val episodeCount: Int,
    val customPrefsCount: Int,
    val includePlaybackHistory: Boolean,
    val content: String,
    val suggestedFileName: String,
    val mimeType: String,
)

data class LibraryImportResult(
    val format: LibraryExportFormat,
    val totalFeedsInFile: Int,
    val feedsAdded: Int,
    val episodesUpdated: Int,
    val feedPrefsUpdated: Int,
    val defaultsUpdated: Boolean,
)

/** One podcast returned by the Apple Podcasts / iTunes directory search. */
data class PodcastSearchResult(
    val title: String,
    val author: String,
    val feedUrl: String,
    val artworkUrl: String,
    val episodeCount: Int,
    val genre: String = "",
)

/** Outcome of validating and subscribing to a podcast URL or search result. */
sealed interface AddShowResult {
    data class Success(
        val feed: Feed,
        val alreadySubscribed: Boolean = false,
    ) : AddShowResult

    /**
     * Platform links without a public RSS feed (e.g. Spotify) resolve to candidate directory results
     * so the user can confirm and add the right show in 1 tap — never silently subscribed.
     */
    data class SearchMatches(
        val query: String,
        val results: List<PodcastSearchResult>,
        val message: String,
    ) : AddShowResult

    data class Failure(
        val message: String,
        val canSuggestSearch: Boolean = false,
        val suggestedSearchQuery: String? = null,
    ) : AddShowResult
}
