package dev.mandel.layer.pods.download

import dev.mandel.layer.pods.model.DownloadWaitReason
import dev.mandel.layer.pods.model.DownloadOrigin
import dev.mandel.layer.pods.model.DownloadQueueItem
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.DownloadsActivityState
import dev.mandel.layer.pods.model.Episode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure, thread-safe in-memory state machine for [DownloadsActivityState].
 *
 * Driven by:
 * - One-time startup hydration from indexed `getEpisodesByDownloadStates(DOWNLOADING, QUEUED, FAILED)`
 *   (never scans all 30k+ episode rows).
 * - Live in-memory [EpisodeDownloadPatch] emissions from [EpisodeDownloader] (both MANUAL and AUTO_CACHE).
 * - Main-thread-safe (<1 ms) optimistic user actions (`enqueue`, `cancel`, `cancelAll`, `retry`, `dismiss`).
 *
 * Automatically resets `completedInBatch` to `0` as soon as `activeAndQueuedCount == 0`.
 */
class DownloadQueueTracker {
    private val lock = Any()
    private val items = LinkedHashMap<String, DownloadQueueItem>()
    private var completedInBatch: Int = 0

    private val _state = MutableStateFlow(DownloadsActivityState())
    val state: StateFlow<DownloadsActivityState> = _state.asStateFlow()

    /**
     * Hydrates active/queued/failed items from SQLite on startup without clobbering any
     * fresher optimistic in-memory state already recorded for the same mediaId.
     */
    fun hydrateFromDb(
        episodes: List<Episode>,
        feedTitleLookup: (String) -> String = { "" },
        feedImageLookup: (String) -> String = { "" },
    ) = synchronized(lock) {
        for (ep in episodes) {
            if (ep.downloadState != DownloadState.DOWNLOADING &&
                ep.downloadState != DownloadState.QUEUED &&
                ep.downloadState != DownloadState.FAILED
            ) {
                continue
            }
            val existing = items[ep.mediaId]
            val hydrated = fromEpisode(
                ep = ep,
                feedTitle = feedTitleLookup(ep.feedId),
                feedImageUrl = feedImageLookup(ep.feedId),
                error = existing?.error ?: if (ep.downloadState == DownloadState.FAILED) "Download failed" else null,
            )
            if (existing == null) {
                items[ep.mediaId] = hydrated
            } else {
                // Enrich missing metadata (title/feedTitle/image/totalBytes) without reverting live state/progress.
                items[ep.mediaId] = existing.copy(
                    episodeTitle = existing.episodeTitle.ifBlank { hydrated.episodeTitle },
                    feedTitle = existing.feedTitle.ifBlank { hydrated.feedTitle },
                    imageUrl = existing.imageUrl.ifBlank { hydrated.imageUrl },
                    totalBytes = if (existing.totalBytes > 0L) existing.totalBytes else hydrated.totalBytes,
                )
            }
        }
        publishLocked()
    }

    /** Optimistically records newly enqueued episodes synchronously on Frame 0 (<1 ms). */
    fun onEnqueued(queuedItems: List<DownloadQueueItem>) = synchronized(lock) {
        if (queuedItems.isEmpty()) return
        for (item in queuedItems) {
            items[item.mediaId] = item.copy(
                state = DownloadState.QUEUED,
                progress = 0f,
                bytesDownloaded = 0L,
                error = null,
            )
        }
        publishLocked()
    }

    /** Applies a live [EpisodeDownloadPatch] from [EpisodeDownloader] or optimistic controller action. */
    fun onPatch(
        patch: EpisodeDownloadPatch,
        resolveMeta: (feedId: String, episodeId: String) -> DownloadQueueItem? = { _, _ -> null },
    ) = synchronized(lock) {
        val mediaId = "${patch.feedId}.${patch.episodeId}"
        val existing = items[mediaId]

        when (patch.state) {
            DownloadState.DOWNLOADED -> {
                items.remove(mediaId)
                if (existing != null && (existing.state == DownloadState.DOWNLOADING || existing.state == DownloadState.QUEUED)) {
                    completedInBatch++
                }
            }
            DownloadState.NONE -> {
                items.remove(mediaId)
            }
            DownloadState.DOWNLOADING -> {
                val base = resolveEnrichedBase(existing, patch, resolveMeta)
                val bytesDown = patch.bytesDownloaded.coerceAtLeast(0L)
                val totalBytes = resolveTotalBytes(patch, base, bytesDown)
                items[mediaId] = base.copy(
                    state = DownloadState.DOWNLOADING,
                    origin = patch.origin ?: base.origin,
                    progress = patch.progress.coerceIn(0f, 1f),
                    bytesDownloaded = bytesDown,
                    totalBytes = totalBytes,
                    error = null,
                )
            }
            DownloadState.QUEUED -> {
                val base = resolveEnrichedBase(existing, patch, resolveMeta)
                val totalBytes = resolveTotalBytes(patch, base, 0L)
                items[mediaId] = base.copy(
                    state = DownloadState.QUEUED,
                    origin = patch.origin ?: base.origin,
                    progress = 0f,
                    bytesDownloaded = 0L,
                    totalBytes = totalBytes,
                    error = null,
                )
            }
            DownloadState.FAILED -> {
                val base = resolveEnrichedBase(existing, patch, resolveMeta)
                items[mediaId] = base.copy(
                    state = DownloadState.FAILED,
                    origin = patch.origin ?: base.origin,
                    progress = 0f,
                    bytesDownloaded = 0L,
                    error = patch.error?.takeIf { it.isNotBlank() } ?: base.error ?: "Download failed",
                )
            }
        }
        publishLocked()
    }

    /** Synchronously removes an active or queued item on user cancel. */
    fun cancelItem(feedId: String, episodeId: String) = synchronized(lock) {
        items.remove("$feedId.$episodeId")
        publishLocked()
    }

    /**
     * Synchronously cancels all active & queued items, resetting `completedInBatch` to `0`
     * while preserving any failed items for explicit Retry/Dismiss.
     *
     * @return all `(feedId, episodeId)` pairs that were active or queued.
     */
    fun cancelAllActiveAndQueued(): List<Pair<String, String>> = synchronized(lock) {
        val cancelled = mutableListOf<Pair<String, String>>()
        val iter = items.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val st = entry.value.state
            if (st == DownloadState.DOWNLOADING || st == DownloadState.QUEUED) {
                cancelled += entry.value.feedId to entry.value.episodeId
                iter.remove()
            }
        }
        completedInBatch = 0
        publishLocked()
        cancelled
    }

    /** Moves a single failed item back to QUEUED immediately on main thread. */
    fun retryItem(
        feedId: String,
        episodeId: String,
        resolveMeta: (feedId: String, episodeId: String) -> DownloadQueueItem? = { _, _ -> null },
    ): Boolean = synchronized(lock) {
        val mediaId = "$feedId.$episodeId"
        val base = items[mediaId] ?: resolveMeta(feedId, episodeId) ?: return false
        items[mediaId] = base.copy(
            state = DownloadState.QUEUED,
            origin = DownloadOrigin.MANUAL,
            progress = 0f,
            bytesDownloaded = 0L,
            error = null,
        )
        publishLocked()
        true
    }

    /** Moves all failed items back to QUEUED immediately on main thread and returns their `(feedId, episodeId)` pairs. */
    fun retryAllFailed(): List<Pair<String, String>> = synchronized(lock) {
        val retried = mutableListOf<Pair<String, String>>()
        for ((key, item) in items.entries.toList()) {
            if (item.state == DownloadState.FAILED) {
                retried += item.feedId to item.episodeId
                items[key] = item.copy(
                    state = DownloadState.QUEUED,
                    origin = DownloadOrigin.MANUAL,
                    progress = 0f,
                    bytesDownloaded = 0L,
                    error = null,
                )
            }
        }
        if (retried.isNotEmpty()) {
            publishLocked()
        }
        retried
    }

    /** Dismisses a single failed item immediately on main thread. */
    fun dismissFailed(feedId: String, episodeId: String): Boolean = synchronized(lock) {
        val mediaId = "$feedId.$episodeId"
        val cur = items[mediaId] ?: return false
        if (cur.state != DownloadState.FAILED) return false
        items.remove(mediaId)
        publishLocked()
        true
    }

    /** Dismisses all failed items immediately on main thread and returns their `(feedId, episodeId)` pairs. */
    fun dismissAllFailed(): List<Pair<String, String>> = synchronized(lock) {
        val dismissed = mutableListOf<Pair<String, String>>()
        val iter = items.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value.state == DownloadState.FAILED) {
                dismissed += entry.value.feedId to entry.value.episodeId
                iter.remove()
            }
        }
        if (dismissed.isNotEmpty()) {
            publishLocked()
        }
        dismissed
    }

    private var online = true
    private var unmetered = true

    fun updateNetwork(online: Boolean, unmetered: Boolean) = synchronized(lock) {
        this.online = online
        this.unmetered = unmetered
        publishLocked()
    }

    private fun publishLocked() {
        val active = mutableListOf<DownloadQueueItem>()
        val queued = mutableListOf<DownloadQueueItem>()
        val failed = mutableListOf<DownloadQueueItem>()
        for (item in items.values) {
            when (item.state) {
                DownloadState.DOWNLOADING -> active += item
                DownloadState.QUEUED -> queued += item
                DownloadState.FAILED -> failed += item
                DownloadState.NONE, DownloadState.DOWNLOADED -> Unit
            }
        }
        if (active.isEmpty() && queued.isEmpty()) {
            completedInBatch = 0
        }
        _state.value = DownloadsActivityState(
            active = active,
            queued = queued,
            failed = failed,
            completedInBatch = completedInBatch,
            waitReason = when {
                active.isNotEmpty() || queued.isEmpty() -> DownloadWaitReason.NONE
                !online -> DownloadWaitReason.OFFLINE
                !unmetered && queued.none { it.origin == DownloadOrigin.MANUAL } -> DownloadWaitReason.NEEDS_WIFI
                else -> DownloadWaitReason.NONE
            },
        )
    }

    private fun resolveEnrichedBase(
        existing: DownloadQueueItem?,
        patch: EpisodeDownloadPatch,
        resolveMeta: (feedId: String, episodeId: String) -> DownloadQueueItem?,
    ): DownloadQueueItem {
        if (existing == null) {
            return resolveMeta(patch.feedId, patch.episodeId) ?: placeholderItem(patch)
        }
        if (existing.episodeTitle.isNotBlank() && existing.feedTitle.isNotBlank() && existing.totalBytes > 0L) {
            return existing
        }
        val meta = resolveMeta(patch.feedId, patch.episodeId) ?: return existing
        return existing.copy(
            episodeTitle = existing.episodeTitle.ifBlank { meta.episodeTitle },
            feedTitle = existing.feedTitle.ifBlank { meta.feedTitle },
            imageUrl = existing.imageUrl.ifBlank { meta.imageUrl },
            totalBytes = if (existing.totalBytes > 0L) existing.totalBytes else meta.totalBytes,
        )
    }

    private fun resolveTotalBytes(
        patch: EpisodeDownloadPatch,
        base: DownloadQueueItem,
        bytesDown: Long,
    ): Long = when {
        patch.totalBytes > 0L -> maxOf(patch.totalBytes, bytesDown)
        patch.fileSizeBytes != null && patch.fileSizeBytes > 0L -> maxOf(patch.fileSizeBytes, bytesDown)
        base.totalBytes > 0L -> maxOf(base.totalBytes, bytesDown)
        else -> 0L
    }

    private fun placeholderItem(patch: EpisodeDownloadPatch): DownloadQueueItem = DownloadQueueItem(
        feedId = patch.feedId,
        episodeId = patch.episodeId,
        mediaId = "${patch.feedId}.${patch.episodeId}",
        episodeTitle = "",
        feedTitle = "",
        imageUrl = "",
        state = patch.state,
        origin = patch.origin ?: DownloadOrigin.MANUAL,
        progress = patch.progress.coerceIn(0f, 1f),
        bytesDownloaded = patch.bytesDownloaded.coerceAtLeast(0L),
        totalBytes = patch.totalBytes.takeIf { it > 0L } ?: (patch.fileSizeBytes ?: 0L),
        error = patch.error,
    )

    companion object {
        fun fromEpisode(
            ep: Episode,
            feedTitle: String = "",
            feedImageUrl: String = "",
            error: String? = null,
        ): DownloadQueueItem {
            val resolvedTotal = ep.fileSizeBytes.takeIf { it > 0L }
                ?: estimateBytesFromDuration(ep.effectiveDurationMs)
            return DownloadQueueItem(
                feedId = ep.feedId,
                episodeId = ep.id,
                mediaId = ep.mediaId,
                episodeTitle = ep.title,
                feedTitle = feedTitle.ifBlank { ep.showTitle },
                imageUrl = ep.imageUrl.ifBlank { feedImageUrl },
                state = ep.downloadState,
                origin = if (ep.downloadOrigin == DownloadOrigin.NONE) DownloadOrigin.MANUAL else ep.downloadOrigin,
                progress = ep.downloadProgress.coerceIn(0f, 1f),
                bytesDownloaded = if (ep.downloadState == DownloadState.DOWNLOADING && resolvedTotal > 0L) {
                    (resolvedTotal.toDouble() * ep.downloadProgress.coerceIn(0f, 1f)).toLong()
                } else 0L,
                totalBytes = resolvedTotal,
                error = error,
            )
        }

        internal fun estimateBytesFromDuration(durationMs: Long): Long =
            if (durationMs > 0L) (durationMs / 1000L) * 16_000L else 0L
    }
}
