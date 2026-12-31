package dev.mandel.layer.pods.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import dev.mandel.layer.pods.backup.BackupEpisode
import dev.mandel.layer.pods.backup.LocalEpisodeState
import dev.mandel.layer.pods.backup.PodsBackup
import dev.mandel.layer.pods.download.CachePlanner
import dev.mandel.layer.pods.model.AutoDeletePolicy
import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.model.DownloadOrigin
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.EffectiveFeedPrefs
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.LibraryExportStats
import dev.mandel.layer.pods.model.PlayedDownloadsStats
import dev.mandel.layer.pods.model.PlayedUndoSnapshot
import dev.mandel.layer.pods.model.PredictedEpisode
import dev.mandel.layer.pods.model.QueuedEpisode
import dev.mandel.layer.pods.model.RecentEpisode
import dev.mandel.layer.pods.model.RefreshErrorClassifier
import dev.mandel.layer.pods.model.SearchFilter
import dev.mandel.layer.pods.model.StarState
import dev.mandel.layer.pods.model.SearchResults
import dev.mandel.layer.pods.model.ShowDefaults
import dev.mandel.layer.pods.model.ShowDefaultsSummary
import dev.mandel.layer.pods.model.UserAgentMode
import dev.mandel.layer.pods.playback.AdCutPlaybackEngine
import dev.mandel.layer.pods.predict.ListenPredictor
import dev.mandel.layer.pods.refresh.RefreshPlanner
import dev.mandel.layer.pods.rss.ParsedEpisode
import dev.mandel.layer.pods.rss.ParsedFeed
import dev.mandel.layer.pods.sync.FeedPrefsRecord
import dev.mandel.layer.pods.sync.Keys
import dev.mandel.layer.pods.sync.ShowDefaultsRecord
import dev.mandel.layer.pods.sync.ShowDefaultsTimestamps
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.ZoneId
import java.util.Locale

data class EpisodeDetailRow(
    val episode: Episode,
    val feed: Feed,
    val chapters: List<Chapter>,
    val showNotesHtml: String,
    val autoRefresh: Boolean,
)

data class CacheUsageSummary(
    val autoUsedBytes: Long = 0L,
    val autoCount: Int = 0,
    val manualUsedBytes: Long = 0L,
    val manualCount: Int = 0,
    val manualMediaIds: Set<String> = emptySet(),
)

data class FeedShellInput(
    val url: String,
    val title: String,
    val archived: Boolean = false,
)

data class LayerEpisodeStateUpdate(
    val episodeId: String,
    val positionMs: Long,
    val played: Boolean,
    val playedAt: Long,
    val programmeDurationMs: Long = 0L,
    val title: String? = null,
    val publishedAt: Long = 0L,
    /**
     * Compare-and-set guard on local `played_at`: when non-null, if SQLite's current `played_at`
     * has advanced past this value (e.g., local playback paused concurrently), play/position fields
     * are NOT overwritten by this sync update.
     */
    val expectedLocalPlayedAt: Long? = null,
)

/**
 * Local-first SQLite + FTS4 repository for Pods.
 * Zero codegen; every mutation emits changed table names on [changes].
 */
class PodsRepository(private val helper: PodsDbHelper) {
    constructor(context: Context) : this(PodsDbHelper(context.applicationContext))

    internal val dbHelper: PodsDbHelper get() = helper

    private val _changes = MutableSharedFlow<Set<String>>(extraBufferCapacity = 64)
    val changes: SharedFlow<Set<String>> = _changes.asSharedFlow()

    /**
     * Serializes write transactions cleanly in-process while WAL mode + `beginTransactionNonExclusive()`
     * allow all read-only queries (`rdb()`) to execute concurrently without ever stalling behind
     * background RSS writes, Layer sync batches, or predictions!
     */
    private val writeLock = Any()

    private fun db(): SQLiteDatabase = helper.writableDatabase
    private fun rdb(): SQLiteDatabase = helper.readableDatabase

    private fun notifyTables(vararg tables: String) {
        _changes.tryEmit(tables.toSet())
    }

    // -------------------------------------------------------------------------
    // Feeds
    // -------------------------------------------------------------------------

    fun upsertFeedShell(
        url: String,
        title: String,
        archived: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): Feed {
        val id = Keys.feed(url)
        synchronized(writeLock) {
            val existing = queryFeedRaw(id)
            val cv = ContentValues().apply {
                put("id", id)
                put("url", url)
                if (existing == null || existing.title.isBlank() || existing.title == existing.url) {
                    put("title", title.ifBlank { url })
                }
                put("archived", if (archived) 1 else 0)
                put("deleted", 0)
                if (existing == null) {
                    put("added_at", now)
                    put("next_check_at", now)
                }
            }
            if (existing == null) {
                db().insertWithOnConflict("feeds", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            } else {
                db().update("feeds", cv, "id = ?", arrayOf(id))
            }
        }
        notifyTables(TABLE_FEEDS)
        return getFeed(id)!!
    }

    /**
     * Lossless batch upsert for library import (OPML / `.pods.json`):
     * - Never deletes existing feeds.
     * - Preserves `archived` and RSS-populated `title` for feeds that already exist locally and are not deleted.
     * - Returns IDs of feeds that were newly added or restored from soft-deleted state.
     */
    fun upsertImportedFeedShellsBatch(
        inputs: List<FeedShellInput>,
        now: Long = System.currentTimeMillis(),
    ): List<String> {
        if (inputs.isEmpty()) return emptyList()
        val newlyAdded = mutableListOf<String>()
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                for (input in inputs) {
                    val id = Keys.feed(input.url)
                    var existingTitle: String? = null
                    var existingUrl: String? = null
                    var existingDeleted = 0
                    var exists = false
                    d.rawQuery("SELECT url, title, deleted FROM feeds WHERE id = ?", arrayOf(id)).use { c ->
                        if (c.moveToFirst()) {
                            exists = true
                            existingUrl = c.getString(0)
                            existingTitle = c.getString(1)
                            existingDeleted = c.getInt(2)
                        }
                    }
                    if (!exists) {
                        val cv = ContentValues().apply {
                            put("id", id)
                            put("url", input.url)
                            put("title", input.title.ifBlank { input.url })
                            put("archived", if (input.archived) 1 else 0)
                            put("deleted", 0)
                            put("added_at", now)
                            put("next_check_at", now)
                        }
                        d.insertWithOnConflict("feeds", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                        newlyAdded += id
                    } else {
                        val cv = ContentValues()
                        if (existingTitle.isNullOrBlank() || existingTitle == existingUrl) {
                            cv.put("title", input.title.ifBlank { input.url })
                        }
                        if (existingDeleted != 0) {
                            cv.put("deleted", 0)
                            cv.put("archived", if (input.archived) 1 else 0)
                            newlyAdded += id
                        }
                        if (cv.size() > 0) {
                            d.update("feeds", cv, "id = ?", arrayOf(id))
                        }
                    }
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        notifyTables(TABLE_FEEDS)
        return newlyAdded
    }

    /**
     * Batch-upserts feed shells in a single SQLite transaction and emits a single change notification.
     * Returns the IDs of feeds that did not previously exist locally.
     */
    fun upsertFeedShellsBatch(
        inputs: List<FeedShellInput>,
        now: Long = System.currentTimeMillis(),
    ): List<String> {
        if (inputs.isEmpty()) return emptyList()
        val newlyAdded = mutableListOf<String>()
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                for (input in inputs) {
                    val id = Keys.feed(input.url)
                    var existingTitle: String? = null
                    var existingUrl: String? = null
                    var exists = false
                    d.rawQuery("SELECT url, title FROM feeds WHERE id = ?", arrayOf(id)).use { c ->
                        if (c.moveToFirst()) {
                            exists = true
                            existingUrl = c.getString(0)
                            existingTitle = c.getString(1)
                        }
                    }
                    val cv = ContentValues().apply {
                        put("id", id)
                        put("url", input.url)
                        if (!exists || existingTitle.isNullOrBlank() || existingTitle == existingUrl) {
                            put("title", input.title.ifBlank { input.url })
                        }
                        put("archived", if (input.archived) 1 else 0)
                        put("deleted", 0)
                        if (!exists) {
                            put("added_at", now)
                            put("next_check_at", now)
                        }
                    }
                    if (!exists) {
                        d.insertWithOnConflict("feeds", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                        newlyAdded += id
                    } else {
                        d.update("feeds", cv, "id = ?", arrayOf(id))
                    }
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        notifyTables(TABLE_FEEDS)
        return newlyAdded
    }

    /**
     * Merges a freshly parsed RSS feed into SQLite (append-only episodes: aged-out episodes remain
     * in local history + FTS4). Recomputes `pubHist[168]`, `medianGapHours`, `cadenceSummary`,
     * and `nextCheckAt` on Day 1 from the feed's episode `pubDate` history.
     *
     * @return list of newly discovered episode IDs (for auto-download & backoff reset).
     */
    fun applyParsedFeed(
        feedId: String,
        feedUrl: String,
        parsed: ParsedFeed,
        etag: String?,
        lastModified: String?,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        unarchiveAndRestore: Boolean = false,
    ): List<String> {
        val newEpIds = mutableListOf<String>()
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                val existingFeed = queryFeedRaw(feedId)
                val effectiveTitle = parsed.title.ifBlank { existingFeed?.title.orEmpty().ifBlank { feedUrl } }
                val showTitleChanged = existingFeed != null && existingFeed.title != effectiveTitle

                // Snapshot existing episode metadata in one indexed pass so unchanged back-catalog
                // episodes do NOT trigger redundant row rewrites or FTS4 updates.
                class ExistingEpMeta(
                    val guid: String?,
                    val mediaUrl: String,
                    val title: String,
                    val summary: String,
                    val imageUrl: String,
                    val publishedAt: Long,
                    val durationMs: Long,
                    val fileSizeBytes: Long,
                    val season: Int?,
                    val episodeNumber: Int?,
                    val showNotesLen: Int,
                    val chaptersLen: Int,
                )
                val existingById = HashMap<String, ExistingEpMeta>()
                d.rawQuery(
                    """
                    SELECT id, guid, media_url, title, summary, image_url, published_at, duration_ms,
                           file_size_bytes, season, episode_number, LENGTH(show_notes_html), COALESCE(LENGTH(chapters_json), 0)
                    FROM episodes WHERE feed_id = ?
                    """.trimIndent(),
                    arrayOf(feedId),
                ).use { c ->
                    while (c.moveToNext()) {
                        existingById[c.getString(0)] = ExistingEpMeta(
                            guid = c.getString(1),
                            mediaUrl = c.getString(2),
                            title = c.getString(3),
                            summary = c.getString(4),
                            imageUrl = c.getString(5),
                            publishedAt = c.getLong(6),
                            durationMs = c.getLong(7),
                            fileSizeBytes = c.getLong(8),
                            season = if (c.isNull(9)) null else c.getInt(9),
                            episodeNumber = if (c.isNull(10)) null else c.getInt(10),
                            showNotesLen = c.getInt(11),
                            chaptersLen = c.getInt(12),
                        )
                    }
                }

                for (ep in parsed.episodes) {
                    val existing = existingById[ep.id]
                    if (existing == null) {
                        newEpIds.add(ep.id)
                        val cv = ContentValues().apply {
                            put("feed_id", feedId)
                            put("id", ep.id)
                            put("guid", ep.guid)
                            put("media_url", ep.mediaUrl)
                            put("title", ep.title)
                            put("summary", ep.summary)
                            put("show_notes_html", ep.showNotesHtml)
                            put("image_url", ep.imageUrl)
                            put("published_at", ep.publishedAt)
                            put("duration_ms", ep.durationMs)
                            put("file_size_bytes", ep.fileSizeBytes)
                            put("download_origin", DownloadOrigin.NONE.wire)
                            if (ep.season != null) put("season", ep.season)
                            if (ep.episodeNumber != null) put("episode_number", ep.episodeNumber)
                            if (ep.chapters.isNotEmpty()) put("chapters_json", chaptersToJson(ep.chapters))
                        }
                        d.insertWithOnConflict("episodes", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                        insertFtsLocked(d, feedId, ep.id, ep.title, ep.summary, effectiveTitle)
                    } else {
                        val chaptersJson = if (ep.chapters.isNotEmpty()) chaptersToJson(ep.chapters) else null
                        val cv = ContentValues().apply {
                            if (ep.guid != null && ep.guid != existing.guid) put("guid", ep.guid)
                            if (ep.mediaUrl.isNotEmpty() && ep.mediaUrl != existing.mediaUrl) put("media_url", ep.mediaUrl)
                            if (ep.title.isNotEmpty() && ep.title != existing.title) put("title", ep.title)
                            if (ep.summary.isNotEmpty() && ep.summary != existing.summary) put("summary", ep.summary)
                            if (ep.showNotesHtml.isNotEmpty() && ep.showNotesHtml.length != existing.showNotesLen) {
                                put("show_notes_html", ep.showNotesHtml)
                            }
                            if (ep.imageUrl.isNotEmpty() && ep.imageUrl != existing.imageUrl) put("image_url", ep.imageUrl)
                            if (ep.publishedAt > 0L && ep.publishedAt != existing.publishedAt) put("published_at", ep.publishedAt)
                            if (ep.durationMs > 0L && ep.durationMs != existing.durationMs) put("duration_ms", ep.durationMs)
                            if (ep.fileSizeBytes > 0L && ep.fileSizeBytes != existing.fileSizeBytes) put("file_size_bytes", ep.fileSizeBytes)
                            if (ep.season != null && ep.season != existing.season) put("season", ep.season)
                            if (ep.episodeNumber != null && ep.episodeNumber != existing.episodeNumber) put("episode_number", ep.episodeNumber)
                            if (chaptersJson != null && chaptersJson.length != existing.chaptersLen) put("chapters_json", chaptersJson)
                        }
                        if (cv.size() > 0) {
                            d.update("episodes", cv, "feed_id = ? AND id = ?", arrayOf(feedId, ep.id))
                        }
                        val ftsChanged = showTitleChanged ||
                            (ep.title.isNotEmpty() && ep.title != existing.title) ||
                            (ep.summary.isNotEmpty() && ep.summary != existing.summary) ||
                            existing.mediaUrl.isEmpty() // Layer stub promoted to full RSS episode
                        if (ftsChanged) {
                            upsertFtsLocked(
                                d,
                                feedId,
                                ep.id,
                                ep.title.ifEmpty { existing.title },
                                ep.summary.ifEmpty { existing.summary },
                                effectiveTitle,
                            )
                        }
                    }

                    // Persist Podcasting 2.0 <podcast:transcript> sources discovered in RSS
                    // (preserving existing ETag / Last-Modified headers without fetching bodies,
                    // and pruning sources removed by the publisher).
                    if (ep.transcriptSources.isNotEmpty()) {
                        upsertTranscriptSourcesLocked(d, feedId, ep.id, ep.transcriptSources)
                    } else {
                        d.delete(
                            "episode_transcript_sources",
                            "feed_id = ? AND ep_id = ?",
                            arrayOf(feedId, ep.id),
                        )
                    }
                }

                // Recompute cadence from ALL stored episodes of this feed (including just-inserted)
                val pubDates = mutableListOf<Long>()
                d.rawQuery(
                    "SELECT published_at FROM episodes WHERE feed_id = ? AND published_at > 0 ORDER BY published_at DESC LIMIT 200",
                    arrayOf(feedId),
                ).use { c ->
                    while (c.moveToNext()) pubDates.add(c.getLong(0))
                }
                val cadence = Suggest.computePubCadence(pubDates, now, zone)
                val foundNew = newEpIds.isNotEmpty()
                val missesAfter = if (foundNew) 0 else (existingFeed?.consecutiveMisses ?: 0) + 1
                val newestRelease = pubDates.firstOrNull() ?: 0L
                val nextCheck = RefreshPlanner.computeNextCheckAt(
                    pubHist = cadence.pubHist,
                    medianGapHours = cadence.medianGapHours,
                    newestReleaseAt = newestRelease,
                    foundNewEpisode = foundNew,
                    missesAfter = missesAfter,
                    now = now,
                    zone = zone,
                )

                val feedCv = ContentValues().apply {
                    put("id", feedId)
                    put("url", feedUrl)
                    put("title", effectiveTitle)
                    if (parsed.author.isNotEmpty()) put("author", parsed.author)
                    if (parsed.description.isNotEmpty()) put("description", parsed.description)
                    if (parsed.imageUrl.isNotEmpty()) put("image_url", parsed.imageUrl)
                    put("last_refresh_at", now)
                    put("etag", etag)
                    put("last_modified", lastModified)
                    put("next_check_at", nextCheck)
                    put("consecutive_misses", missesAfter)
                    put("median_gap_hours", cadence.medianGapHours)
                    put("pub_hist_json", doubleArrayToJson(cadence.pubHist))
                    put("cadence_summary", cadence.summary)
                    putNull("last_error")
                    if (unarchiveAndRestore) {
                        put("deleted", 0)
                        put("archived", 0)
                    }
                    if (existingFeed == null) {
                        put("added_at", now)
                        if (!unarchiveAndRestore) {
                            put("deleted", 0)
                            put("archived", 0)
                        }
                    }
                }
                if (existingFeed == null) {
                    d.insertWithOnConflict("feeds", null, feedCv, SQLiteDatabase.CONFLICT_REPLACE)
                } else {
                    d.update("feeds", feedCv, "id = ?", arrayOf(feedId))
                }

                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        notifyTables(TABLE_FEEDS, TABLE_EPISODES)
        return newEpIds
    }

    /**
     * Record HTTP 304 Not Modified or persistent feed error without rewriting episodes; advances backoff ladder.
     * Transient device/network connectivity errors are never persisted into SQLite `feeds.last_error`.
     */
    fun recordFeedRefreshMiss(
        feedId: String,
        error: String?,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ) {
        if (error != null && RefreshErrorClassifier.isTransientConnectivityError(error)) {
            return
        }
        synchronized(writeLock) {
            val d = db()
            val cur = queryScheduleInputLocked(d, feedId) ?: return
            val missesAfter = cur.consecutiveMisses + 1
            val nextCheck = RefreshPlanner.computeNextCheckAt(
                pubHist = cur.pubHist,
                medianGapHours = cur.medianGapHours,
                newestReleaseAt = cur.newestReleaseAt,
                foundNewEpisode = false,
                missesAfter = missesAfter,
                now = now,
                zone = zone,
                isError = error != null,
            )
            val cv = ContentValues().apply {
                if (error == null) put("last_refresh_at", now)
                put("consecutive_misses", missesAfter)
                put("next_check_at", nextCheck)
                if (error == null) putNull("last_error") else put("last_error", error)
            }
            d.update("feeds", cv, "id = ?", arrayOf(feedId))
        }
        notifyTables(TABLE_FEEDS)
    }

    /**
     * Startup hygiene: clears any previously stored transient connectivity `last_error` strings
     * (e.g. `UnknownHostException`, `network is unreachable`, timeouts) from `feeds` and resets
     * their error-induced backoff while preserving genuine persistent feed errors (HTTP 404/410,
     * HTML/XML parse errors, cleartext policy, TLS cert mismatch).
     */
    fun clearTransientFeedErrors(): Int {
        val clearedCount = synchronized(writeLock) {
            val d = db()
            val rows = LinkedHashMap<String, String>()
            d.rawQuery(
                "SELECT id, last_error FROM feeds WHERE last_error IS NOT NULL AND last_error != ''",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    rows[c.getString(0)] = c.getString(1)
                }
            }
            val transientIds = filterTransientErrorFeedIds(rows)
            if (transientIds.isEmpty()) return 0
            d.beginTransactionNonExclusive()
            try {
                val cv = ContentValues().apply {
                    putNull("last_error")
                    put("consecutive_misses", 0)
                    put("next_check_at", 0L)
                }
                for (id in transientIds) {
                    d.update("feeds", cv, "id = ?", arrayOf(id))
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
            transientIds.size
        }
        if (clearedCount > 0) {
            notifyTables(TABLE_FEEDS)
        }
        return clearedCount
    }

    fun setFeedArchived(feedId: String, archived: Boolean) {
        synchronized(writeLock) {
            val cv = ContentValues().apply { put("archived", if (archived) 1 else 0) }
            db().update("feeds", cv, "id = ?", arrayOf(feedId))
        }
        notifyTables(TABLE_FEEDS)
    }

    fun softDeleteFeed(feedId: String) {
        synchronized(writeLock) {
            val cv = ContentValues().apply { put("deleted", 1) }
            db().update("feeds", cv, "id = ?", arrayOf(feedId))
        }
        notifyTables(TABLE_FEEDS)
    }

    fun restoreFeed(feedId: String) {
        synchronized(writeLock) {
            val cv = ContentValues().apply { put("deleted", 0) }
            db().update("feeds", cv, "id = ?", arrayOf(feedId))
        }
        notifyTables(TABLE_FEEDS)
    }

    fun getFeed(feedId: String): Feed? =
        queryFeedsLocked(where = "f.id = ? AND f.deleted = 0", args = arrayOf(feedId)).firstOrNull()

    fun getAllFeeds(includeArchived: Boolean = false, includeDeleted: Boolean = false): List<Feed> {
        val clauses = mutableListOf<String>()
        if (!includeDeleted) clauses.add("f.deleted = 0")
        if (!includeArchived) clauses.add("f.archived = 0")
        val where = if (clauses.isEmpty()) null else clauses.joinToString(" AND ")
        return queryFeedsLocked(where, emptyArray()).sortedByDescending { it.recencyAt }
    }

    fun getArchivedFeeds(): List<Feed> =
        queryFeedsLocked(where = "f.deleted = 0 AND f.archived = 1", args = emptyArray())
            .sortedByDescending { it.recencyAt }

    /** Lightweight feed ID lookup (never touches the episodes table). */
    fun getAllFeedIds(includeArchived: Boolean = false, includeDeleted: Boolean = false): List<String> {
        val clauses = mutableListOf<String>()
        if (!includeDeleted) clauses.add("deleted = 0")
        if (!includeArchived) clauses.add("archived = 0")
        val where = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
        val out = mutableListOf<String>()
        rdb().rawQuery("SELECT id FROM feeds $where", null).use { c ->
            while (c.moveToNext()) out += c.getString(0)
        }
        return out
    }

    /**
     * IDs of active (non-deleted, non-archived, auto-refreshing) feeds that have never been
     * attempted yet (`last_refresh_at = 0`, `consecutive_misses = 0`, no `last_error`) and are due now.
     */
    fun getUnfetchedFeedIds(now: Long = System.currentTimeMillis()): List<String> {
        val out = mutableListOf<String>()
        rdb().rawQuery(PodsDbSchema.UNFETCHED_FEEDS_SQL, arrayOf(now.toString())).use { c ->
            while (c.moveToNext()) out += c.getString(0)
        }
        return out
    }

    /** True when the feed has at least one playable RSS-populated episode (`media_url != ''`). */
    fun hasPlayableEpisodes(feedId: String): Boolean =
        rdb().rawQuery(
            "SELECT 1 FROM episodes WHERE feed_id = ? AND media_url != '' LIMIT 1",
            arrayOf(feedId),
        ).use { it.moveToFirst() }

    fun getFeedScheduleInputs(): List<RefreshPlanner.FeedScheduleInput> {
        val out = mutableListOf<RefreshPlanner.FeedScheduleInput>()
        val sql = """
            SELECT f.id, f.archived, f.last_refresh_at, f.next_check_at, f.consecutive_misses,
                   f.median_gap_hours, f.pub_hist_json,
                   COALESCE((SELECT MAX(e.published_at) FROM episodes e WHERE e.feed_id = f.id AND e.media_url != ''), 0),
                   COALESCE(p.pinned_exact_wake, 0),
                   COALESCE(p.auto_refresh, d.auto_refresh, 1),
                   f.last_error
            FROM feeds f
            LEFT JOIN feed_prefs p ON p.feed_id = f.id
            LEFT JOIN show_defaults d ON d.id = 1
            WHERE f.deleted = 0
        """.trimIndent()
        rdb().rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                out += RefreshPlanner.FeedScheduleInput(
                    feedId = c.getString(0),
                    archived = c.getInt(1) != 0,
                    lastRefreshAt = c.getLong(2),
                    nextCheckAt = c.getLong(3),
                    consecutiveMisses = c.getInt(4),
                    medianGapHours = c.getDouble(5),
                    pubHist = jsonToDoubleArray(c.getString(6)),
                    newestReleaseAt = c.getLong(7),
                    pinnedExactWake = c.getInt(8) != 0,
                    autoRefresh = c.getInt(9) != 0,
                    lastError = c.getString(10),
                )
            }
        }
        return out
    }

    private fun queryScheduleInputLocked(d: SQLiteDatabase, feedId: String): RefreshPlanner.FeedScheduleInput? {
        val sql = """
            SELECT f.id, f.archived, f.last_refresh_at, f.next_check_at, f.consecutive_misses,
                   f.median_gap_hours, f.pub_hist_json,
                   COALESCE((SELECT MAX(e.published_at) FROM episodes e WHERE e.feed_id = f.id AND e.media_url != ''), 0),
                   COALESCE(p.pinned_exact_wake, 0),
                   COALESCE(p.auto_refresh, d.auto_refresh, 1),
                   f.last_error
            FROM feeds f
            LEFT JOIN feed_prefs p ON p.feed_id = f.id
            LEFT JOIN show_defaults d ON d.id = 1
            WHERE f.id = ?
        """.trimIndent()
        d.rawQuery(sql, arrayOf(feedId)).use { c ->
            if (!c.moveToNext()) return null
            return RefreshPlanner.FeedScheduleInput(
                feedId = c.getString(0),
                archived = c.getInt(1) != 0,
                lastRefreshAt = c.getLong(2),
                nextCheckAt = c.getLong(3),
                consecutiveMisses = c.getInt(4),
                medianGapHours = c.getDouble(5),
                pubHist = jsonToDoubleArray(c.getString(6)),
                newestReleaseAt = c.getLong(7),
                pinnedExactWake = c.getInt(8) != 0,
                autoRefresh = c.getInt(9) != 0,
                lastError = c.getString(10),
            )
        }
    }

    private fun queryFeedRaw(feedId: String): Feed? {
        return queryFeedsLocked("f.id = ?", arrayOf(feedId)).firstOrNull()
    }

    private fun queryFeedsLocked(where: String?, args: Array<String>): List<Feed> {
        val sql = PodsDbSchema.buildFeedSummaryQuery(where)
        val out = mutableListOf<Feed>()
        rdb().rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                out += Feed(
                    id = c.getString(0),
                    url = c.getString(1),
                    title = c.getString(2),
                    author = c.getString(3),
                    description = c.getString(4),
                    imageUrl = c.getString(5),
                    archived = c.getInt(6) != 0,
                    lastRefreshAt = c.getLong(7),
                    etag = c.getString(8),
                    lastModified = c.getString(9),
                    nextCheckAt = c.getLong(10),
                    consecutiveMisses = c.getInt(11),
                    medianGapHours = c.getDouble(12),
                    cadenceSummary = Suggest.cleanCadenceSummary(c.getString(13)),
                    lastListenAt = c.getLong(14),
                    lastError = c.getString(15),
                    newestReleaseAt = c.getLong(16),
                    unplayedCount = c.getInt(17),
                    episodeCount = c.getInt(18),
                    latestEpisodeTitle = c.getString(19),
                    latestEpisodePublishedAt = c.getLong(20),
                    inProgressEpisodeTitle = c.getString(21),
                    inProgressFraction = if (c.isNull(22)) null else c.getFloat(22).coerceIn(0f, 1f),
                )
            }
        }
        return out
    }

    // -------------------------------------------------------------------------
    // Global Show Defaults & Sparse Feed Prefs
    // -------------------------------------------------------------------------

    fun getShowDefaults(): ShowDefaults = getShowDefaultsRecord().defaults

    fun getShowDefaultsRecord(): ShowDefaultsRecord =
        rdb().rawQuery(
            """
            SELECT auto_refresh, auto_download, auto_download_keep, auto_delete_policy, remove_ads, playback_speed,
                   auto_transcribe,
                   auto_refresh_updated_at, auto_download_updated_at, auto_delete_policy_updated_at,
                   remove_ads_updated_at, playback_speed_updated_at, auto_transcribe_updated_at
            FROM show_defaults WHERE id = 1
            """.trimIndent(),
            null,
        ).use { c ->
            if (!c.moveToFirst()) return ShowDefaultsRecord()
            ShowDefaultsRecord(
                defaults = ShowDefaults(
                    autoRefresh = c.getInt(0) != 0,
                    autoDownload = c.getInt(1) != 0,
                    autoDownloadKeep = c.getInt(2).coerceIn(1, 50),
                    autoDeletePolicy = AutoDeletePolicy.fromWire(c.getString(3)),
                    removeAds = c.getInt(4) != 0,
                    playbackSpeed = ShowDefaults.clampSpeed(c.getDouble(5).toFloat()),
                    autoTranscribe = c.getInt(6) != 0,
                ),
                timestamps = ShowDefaultsTimestamps(
                    autoRefreshUpdatedAt = c.getLong(7),
                    autoDownloadUpdatedAt = c.getLong(8),
                    autoDeletePolicyUpdatedAt = c.getLong(9),
                    removeAdsUpdatedAt = c.getLong(10),
                    playbackSpeedUpdatedAt = c.getLong(11),
                    autoTranscribeUpdatedAt = c.getLong(12),
                ),
            )
        }

    /**
     * Persists [defaults] with per-field LWW timestamps (automatically advancing timestamps for
     * fields that changed unless explicit [timestamps] are supplied, e.g., from Layer sync).
     */
    fun upsertShowDefaults(
        defaults: ShowDefaults,
        timestamps: ShowDefaultsTimestamps? = null,
        now: Long = System.currentTimeMillis(),
    ): ShowDefaultsRecord {
        var clearedErrors = false
        val saved: ShowDefaultsRecord
        synchronized(writeLock) {
            val d = db()
            val cur = getShowDefaultsRecord()
            val ts = timestamps ?: ShowDefaultsTimestamps(
                autoRefreshUpdatedAt = if (defaults.autoRefresh != cur.defaults.autoRefresh) now else cur.timestamps.autoRefreshUpdatedAt,
                autoDownloadUpdatedAt = if (defaults.autoDownload != cur.defaults.autoDownload || defaults.autoDownloadKeep != cur.defaults.autoDownloadKeep) now else cur.timestamps.autoDownloadUpdatedAt,
                autoDeletePolicyUpdatedAt = if (defaults.autoDeletePolicy != cur.defaults.autoDeletePolicy) now else cur.timestamps.autoDeletePolicyUpdatedAt,
                removeAdsUpdatedAt = if (defaults.removeAds != cur.defaults.removeAds) now else cur.timestamps.removeAdsUpdatedAt,
                playbackSpeedUpdatedAt = if (kotlin.math.abs(defaults.playbackSpeed - cur.defaults.playbackSpeed) >= 0.005f) now else cur.timestamps.playbackSpeedUpdatedAt,
                autoTranscribeUpdatedAt = if (defaults.autoTranscribe != cur.defaults.autoTranscribe) now else cur.timestamps.autoTranscribeUpdatedAt,
            )
            val clamped = defaults.copy(
                autoDownloadKeep = defaults.autoDownloadKeep.coerceIn(1, 50),
                playbackSpeed = ShowDefaults.clampSpeed(defaults.playbackSpeed),
            )
            val cv = ContentValues().apply {
                put("id", 1)
                put("auto_refresh", if (clamped.autoRefresh) 1 else 0)
                put("auto_download", if (clamped.autoDownload) 1 else 0)
                put("auto_download_keep", clamped.autoDownloadKeep)
                put("auto_delete_policy", clamped.autoDeletePolicy.wire)
                put("remove_ads", if (clamped.removeAds) 1 else 0)
                put("playback_speed", clamped.playbackSpeed.toDouble())
                put("auto_transcribe", if (clamped.autoTranscribe) 1 else 0)
                put("auto_refresh_updated_at", ts.autoRefreshUpdatedAt)
                put("auto_download_updated_at", ts.autoDownloadUpdatedAt)
                put("auto_delete_policy_updated_at", ts.autoDeletePolicyUpdatedAt)
                put("remove_ads_updated_at", ts.removeAdsUpdatedAt)
                put("playback_speed_updated_at", ts.playbackSpeedUpdatedAt)
                put("auto_transcribe_updated_at", ts.autoTranscribeUpdatedAt)
            }
            d.insertWithOnConflict("show_defaults", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            if (!clamped.autoRefresh) {
                val clearCv = ContentValues().apply {
                    putNull("last_error")
                    put("consecutive_misses", 0)
                }
                clearedErrors = d.update(
                    "feeds",
                    clearCv,
                    "id NOT IN (SELECT feed_id FROM feed_prefs WHERE auto_refresh = 1)",
                    null,
                ) > 0
            }
            saved = ShowDefaultsRecord(clamped, ts)
        }
        if (clearedErrors) {
            notifyTables(TABLE_SHOW_DEFAULTS, TABLE_FEEDS)
        } else {
            notifyTables(TABLE_SHOW_DEFAULTS)
        }
        return saved
    }

    fun getShowDefaultsSummary(): ShowDefaultsSummary =
        rdb().rawQuery(
            """
            SELECT
                COUNT(*) AS total,
                SUM(CASE WHEN p.auto_refresh IS NOT NULL THEN 1 ELSE 0 END) AS c_refresh,
                SUM(CASE WHEN p.auto_download IS NOT NULL OR p.keep_count IS NOT NULL THEN 1 ELSE 0 END) AS c_dl,
                SUM(CASE WHEN p.auto_delete_policy IS NOT NULL THEN 1 ELSE 0 END) AS c_del,
                SUM(CASE WHEN p.remove_ads IS NOT NULL THEN 1 ELSE 0 END) AS c_ads,
                SUM(CASE WHEN p.playback_speed IS NOT NULL THEN 1 ELSE 0 END) AS c_speed,
                SUM(CASE WHEN p.auto_transcribe IS NOT NULL THEN 1 ELSE 0 END) AS c_transcribe,
                SUM(CASE WHEN p.auto_refresh IS NOT NULL OR p.auto_download IS NOT NULL OR p.keep_count IS NOT NULL
                              OR p.auto_delete_policy IS NOT NULL OR p.remove_ads IS NOT NULL OR p.playback_speed IS NOT NULL
                              OR p.auto_transcribe IS NOT NULL
                         THEN 1 ELSE 0 END) AS c_any
            FROM feeds f
            LEFT JOIN feed_prefs p ON p.feed_id = f.id
            WHERE f.deleted = 0 AND f.archived = 0
            """.trimIndent(),
            null,
        ).use { c ->
            if (!c.moveToFirst()) return ShowDefaultsSummary()
            ShowDefaultsSummary(
                totalActiveShows = c.getInt(0),
                autoRefreshCustomCount = c.getInt(1),
                autoDownloadCustomCount = c.getInt(2),
                autoDeleteCustomCount = c.getInt(3),
                removeAdsCustomCount = c.getInt(4),
                playbackSpeedCustomCount = c.getInt(5),
                autoTranscribeCustomCount = c.getInt(6),
                anyCustomShowCount = c.getInt(7),
            )
        }

    fun getFeedPrefs(feedId: String): FeedPrefs =
        rdb().rawQuery(
            """
            SELECT auto_download, keep_count, auto_delete_policy, remove_ads, user_agent, pinned_exact_wake, auto_refresh, playback_speed, auto_transcribe
            FROM feed_prefs WHERE feed_id = ?
            """.trimIndent(),
            arrayOf(feedId),
        ).use { c ->
            if (!c.moveToNext()) return FeedPrefs(feedId = feedId)
            cursorToFeedPrefs(feedId, c, offset = 0)
        }

    fun getEffectiveFeedPrefs(feedId: String): EffectiveFeedPrefs =
        getFeedPrefs(feedId).resolve(getShowDefaults())

    fun getAllFeedPrefs(): Map<String, FeedPrefs> =
        getAllFeedPrefsRecords().mapValues { it.value.prefs }

    fun getAllEffectiveFeedPrefs(): Map<String, EffectiveFeedPrefs> {
        val defaults = getShowDefaults()
        return getAllFeedPrefs().mapValues { it.value.resolve(defaults) }
    }

    fun getAllFeedPrefsRecords(): Map<String, FeedPrefsRecord> {
        val out = mutableMapOf<String, FeedPrefsRecord>()
        rdb().rawQuery(
            """
            SELECT feed_id, auto_download, keep_count, auto_delete_policy, remove_ads, user_agent, pinned_exact_wake, auto_refresh, playback_speed, auto_transcribe, updated_at
            FROM feed_prefs
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val fid = c.getString(0)
                out[fid] = FeedPrefsRecord(
                    prefs = cursorToFeedPrefs(fid, c, offset = 1),
                    updatedAt = c.getLong(10),
                )
            }
        }
        return out
    }

    private fun cursorToFeedPrefs(feedId: String, c: Cursor, offset: Int): FeedPrefs {
        val autoDl = if (c.isNull(offset + 0)) null else c.getInt(offset + 0) != 0
        val keep = if (c.isNull(offset + 1)) null else c.getInt(offset + 1).coerceIn(1, 50)
        val del = if (c.isNull(offset + 2)) null else AutoDeletePolicy.fromWire(c.getString(offset + 2))
        val ads = if (c.isNull(offset + 3)) null else c.getInt(offset + 3) != 0
        val ua = UserAgentMode.fromWire(c.getString(offset + 4))
        val exactWake = c.getInt(offset + 5) != 0
        val autoRefresh = if (c.isNull(offset + 6)) null else c.getInt(offset + 6) != 0
        val speed = if (c.isNull(offset + 7)) null else ShowDefaults.clampSpeed(c.getDouble(offset + 7).toFloat())
        val autoTranscribe = if (c.isNull(offset + 8)) null else c.getInt(offset + 8) != 0
        return FeedPrefs(
            feedId = feedId,
            autoDownload = autoDl,
            keepCount = if (autoDl != null || keep != null) keep else null,
            autoDeletePolicy = del,
            removeAds = ads,
            userAgent = ua,
            pinnedExactWake = exactWake,
            autoRefresh = autoRefresh,
            playbackSpeed = speed,
            autoTranscribe = autoTranscribe,
        )
    }

    fun upsertFeedPrefs(prefs: FeedPrefs, now: Long = System.currentTimeMillis()) {
        var clearedFeedError = false
        synchronized(writeLock) {
            val d = db()
            val cv = ContentValues().apply {
                put("feed_id", prefs.feedId)
                if (prefs.autoDownload == null) putNull("auto_download") else put("auto_download", if (prefs.autoDownload) 1 else 0)
                if (prefs.keepCount == null) putNull("keep_count") else put("keep_count", prefs.keepCount.coerceIn(1, 50))
                if (prefs.autoDeletePolicy == null) putNull("auto_delete_policy") else put("auto_delete_policy", prefs.autoDeletePolicy.wire)
                if (prefs.removeAds == null) putNull("remove_ads") else put("remove_ads", if (prefs.removeAds) 1 else 0)
                put("user_agent", prefs.userAgent.wire)
                put("pinned_exact_wake", if (prefs.pinnedExactWake) 1 else 0)
                if (prefs.autoRefresh == null) putNull("auto_refresh") else put("auto_refresh", if (prefs.autoRefresh) 1 else 0)
                if (prefs.playbackSpeed == null) putNull("playback_speed") else put("playback_speed", ShowDefaults.clampSpeed(prefs.playbackSpeed).toDouble())
                if (prefs.autoTranscribe == null) putNull("auto_transcribe") else put("auto_transcribe", if (prefs.autoTranscribe) 1 else 0)
                put("updated_at", now)
            }
            d.insertWithOnConflict("feed_prefs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            val effectiveAutoRefresh = prefs.autoRefresh ?: getShowDefaults().autoRefresh
            if (!effectiveAutoRefresh) {
                val clearCv = ContentValues().apply {
                    putNull("last_error")
                    put("consecutive_misses", 0)
                }
                clearedFeedError = d.update("feeds", clearCv, "id = ?", arrayOf(prefs.feedId)) > 0
            }
        }
        if (clearedFeedError) {
            notifyTables(TABLE_FEED_PREFS, TABLE_FEEDS)
        } else {
            notifyTables(TABLE_FEED_PREFS)
        }
    }

    // -------------------------------------------------------------------------
    // Episodes
    // -------------------------------------------------------------------------

    fun getEpisode(feedId: String, episodeId: String): Episode? =
        queryEpisodesLocked(
            where = "e.feed_id = ? AND e.id = ?",
            args = arrayOf(feedId, episodeId),
            orderBy = null,
            limit = 1,
        ).firstOrNull()

    /**
     * Single-query primary-key hydration for EpisodePage (~0.3 ms even on 175 MB / 30k+ episode DBs):
     * reads episode, raw HTML show notes, chapters, feed header, and effective `auto_refresh` in one pass.
     */
    fun getEpisodeDetail(feedId: String, episodeId: String): EpisodeDetailRow? =
        rdb().rawQuery(PodsDbSchema.EPISODE_DETAIL_SQL, arrayOf(feedId, episodeId)).use { c ->
            if (!c.moveToFirst()) return null
            val ep = cursorToEpisode(c)
            val showNotesHtml = c.getString(24).orEmpty()
            val chaptersRaw = c.getString(25)
            val chapters = if (chaptersRaw.isNullOrBlank()) emptyList() else jsonToChapters(chaptersRaw)
            val feed = Feed(
                id = c.getString(26),
                url = c.getString(27),
                title = c.getString(28),
                author = c.getString(29),
                description = c.getString(30),
                imageUrl = c.getString(31),
                archived = c.getInt(32) != 0,
                lastRefreshAt = c.getLong(33),
                etag = c.getString(34),
                lastModified = c.getString(35),
                nextCheckAt = c.getLong(36),
                consecutiveMisses = c.getInt(37),
                medianGapHours = c.getDouble(38),
                cadenceSummary = Suggest.cleanCadenceSummary(c.getString(39)),
                lastListenAt = c.getLong(40),
                lastError = c.getString(41),
            )
            val autoRefresh = c.getInt(42) != 0
            EpisodeDetailRow(
                episode = ep,
                feed = feed,
                chapters = chapters,
                showNotesHtml = showNotesHtml,
                autoRefresh = autoRefresh,
            )
        }

    fun getEpisodeByMediaId(mediaId: String): Episode? {
        val (feedId, epId) = Keys.parseQueueId(mediaId) ?: return null
        return getEpisode(feedId, epId)
    }

    /** Resolves an episode from either composite `mediaId` (`"$feedId.$id"`) or raw `episode.id`. */
    fun findEpisodeByIdOrMediaId(idOrMediaId: String): Episode? {
        getEpisodeByMediaId(idOrMediaId)?.let { return it }
        return queryEpisodesLocked(
            where = "e.id = ?",
            args = arrayOf(idOrMediaId),
            orderBy = "e.published_at DESC",
            limit = 1,
        ).firstOrNull()
    }

    fun getEpisodesForFeed(feedId: String, limit: Int? = null, offset: Int = 0): List<Episode> =
        queryEpisodesLocked(
            where = "e.feed_id = ? AND e.media_url != ''",
            args = arrayOf(feedId),
            orderBy = "e.published_at DESC, e.id DESC",
            limit = limit,
            offset = offset,
        )

    fun getDownloadedEpisodesForFeed(feedId: String, origin: DownloadOrigin? = null): List<Episode> {
        val where = if (origin != null) {
            "e.feed_id = ? AND e.download_state = ? AND e.download_origin = ?"
        } else {
            "e.feed_id = ? AND e.download_state = ?"
        }
        val args = if (origin != null) {
            arrayOf(feedId, DownloadState.DOWNLOADED.code.toString(), origin.wire)
        } else {
            arrayOf(feedId, DownloadState.DOWNLOADED.code.toString())
        }
        return queryEpisodesLocked(
            where = where,
            args = args,
            orderBy = "e.published_at DESC, e.id DESC",
            limit = null,
        )
    }

    fun getEpisodesByDownloadStates(
        states: Collection<DownloadState>,
        excludeOrigin: DownloadOrigin? = null,
    ): List<Episode> {
        if (states.isEmpty()) return emptyList()
        val placeholders = states.joinToString(",") { "?" }
        val where = buildString {
            append("e.download_state IN (").append(placeholders).append(")")
            if (excludeOrigin != null) append(" AND e.download_origin != ?")
        }
        val args = buildList {
            for (st in states) add(st.code.toString())
            if (excludeOrigin != null) add(excludeOrigin.wire)
        }.toTypedArray()
        return queryEpisodesLocked(
            where = where,
            args = args,
            orderBy = "e.published_at DESC, e.id DESC",
            limit = null,
        )
    }

    /** Page after filtering, with a stable tie-breaker for releases sharing a timestamp. */
    internal fun listEpisodes(
        show: String?, query: String?, starred: Boolean?, unplayed: Boolean?, downloaded: Boolean?,
        since: Long?, limit: Int, offset: Int,
    ): List<Episode> {
        val clauses = mutableListOf("f.deleted = 0", "e.media_url != ''")
        val args = mutableListOf<String>()
        if (show != null) {
            clauses += "e.feed_id = ?"
            args += show
        }
        if (!query.isNullOrBlank()) {
            clauses += "(instr(lower(e.title), lower(?)) OR instr(lower(e.summary), lower(?)) OR instr(lower(f.title), lower(?)))"
            args.addAll(listOf(query, query, query))
        }
        if (starred != null) clauses += if (starred) "e.starred = 1" else "e.starred = 0"
        if (unplayed != null) clauses += if (unplayed) "e.played = 0" else "e.played = 1"
        if (downloaded != null) {
            val op = if (downloaded) "=" else "!="
            clauses += "e.download_state $op ${DownloadState.DOWNLOADED.code}"
        }
        if (since != null) {
            clauses += "e.published_at >= ?"
            args += since.toString()
        }
        return queryEpisodesLocked(clauses.joinToString(" AND "), args.toTypedArray(),
            "e.published_at DESC, e.feed_id, e.id", limit, offset)
    }

    fun getRecentEpisodes(limit: Int = 100, offset: Int = 0): List<Episode> =
        queryEpisodesLocked(
            where = "f.deleted = 0 AND f.archived = 0 AND e.media_url != ''",
            args = emptyArray(),
            orderBy = "e.published_at DESC",
            limit = limit,
            offset = offset,
        )

    fun getInProgressEpisodes(limit: Int = 20): List<Episode> =
        queryEpisodesLocked(
            where = "f.deleted = 0 AND f.archived = 0 AND e.media_url != '' AND e.played = 0 AND e.position_ms > 10000",
            args = emptyArray(),
            orderBy = "e.played_at DESC, e.published_at DESC",
            limit = limit,
        )

    /**
     * Indexed recently-played / in-progress episodes ordered by most recently listened (`played_at DESC`),
     * merging any legacy in-progress episode whose `played_at == 0` via `idx_episodes_in_progress`.
     * Excludes episodes explicitly marked unplayed (`played = 0 AND position_ms = 0`).
     */
    fun getRecentlyPlayedEpisodes(limit: Int = 200): List<Episode> {
        val out = LinkedHashMap<String, Episode>()
        rdb().rawQuery(PodsDbSchema.RECENTLY_PLAYED_EPISODES_SQL, arrayOf(limit.toString())).use { c ->
            while (c.moveToNext()) {
                val ep = cursorToEpisode(c)
                out[ep.mediaId] = ep
            }
        }
        // Also capture any in-progress episode that may have position_ms > 10s with played_at == 0 (e.g. legacy import)
        for (ep in getInProgressEpisodes(limit = 50)) {
            if (out.size >= limit && ep.mediaId !in out) break
            out.putIfAbsent(ep.mediaId, ep)
        }
        return out.values.toList()
    }

    /** Recently-played / in-progress episodes paired with their [Feed] for the `Recent` tab. */
    fun getRecentlyPlayedWithFeeds(
        limit: Int = 200,
        preloadedFeeds: List<Feed>? = null,
    ): List<RecentEpisode> {
        val feedsById = (preloadedFeeds ?: getAllFeeds(includeArchived = false)).associateBy { it.id }
        if (feedsById.isEmpty()) return emptyList()
        return getRecentlyPlayedEpisodes(limit = limit).mapNotNull { ep ->
            val feed = feedsById[ep.feedId] ?: return@mapNotNull null
            RecentEpisode(episode = ep, feed = feed)
        }
    }

    // -------------------------------------------------------------------------
    // Manual Up Next Queue (local SQLite only; never auto-advances)
    // -------------------------------------------------------------------------

    fun getQueuedEpisodes(preloadedFeeds: List<Feed>? = null): List<QueuedEpisode> {
        val episodes = mutableListOf<Episode>()
        rdb().rawQuery(PodsDbSchema.QUEUED_EPISODES_SQL, null).use { c ->
            while (c.moveToNext()) {
                episodes += cursorToEpisode(c)
            }
        }
        if (episodes.isEmpty()) return emptyList()
        val feedsById = (preloadedFeeds ?: getAllFeeds(includeArchived = true)).associateBy { it.id }.toMutableMap()
        return episodes.mapNotNull { ep ->
            val feed = feedsById[ep.feedId] ?: getFeed(ep.feedId)?.also { feedsById[it.id] = it } ?: return@mapNotNull null
            QueuedEpisode(episode = ep, feed = feed)
        }
    }

    fun getQueuedMediaIds(): Set<String> {
        val out = LinkedHashSet<String>()
        rdb().rawQuery("SELECT feed_id, ep_id FROM queue_entries ORDER BY sort_key ASC, feed_id ASC, ep_id ASC", null).use { c ->
            while (c.moveToNext()) {
                out += Keys.queueId(c.getString(0), c.getString(1))
            }
        }
        return out
    }

    fun enqueueEpisode(feedId: String, episodeId: String): Boolean {
        val inserted = synchronized(writeLock) {
            val d = db()
            val exists = d.rawQuery(
                "SELECT 1 FROM queue_entries WHERE feed_id = ? AND ep_id = ? LIMIT 1",
                arrayOf(feedId, episodeId),
            ).use { it.moveToFirst() }
            if (exists) return@synchronized false

            val currentOrdered = readQueueKeysLocked(d)
            val nextSortKey = formatQueueSortKey(currentOrdered.size)
            val cv = ContentValues().apply {
                put("feed_id", feedId)
                put("ep_id", episodeId)
                put("sort_key", nextSortKey)
                put("title", "")
                put("podcast", "")
            }
            d.insertWithOnConflict("queue_entries", null, cv, SQLiteDatabase.CONFLICT_IGNORE) >= 0L
        }
        if (inserted) notifyTables(TABLE_QUEUE)
        return inserted
    }

    fun removeFromQueue(targets: List<Pair<String, String>>): Int {
        if (targets.isEmpty()) return 0
        val removed = synchronized(writeLock) {
            val d = db()
            var count = 0
            d.beginTransactionNonExclusive()
            try {
                for ((feedId, epId) in targets) {
                    count += d.delete("queue_entries", "feed_id = ? AND ep_id = ?", arrayOf(feedId, epId))
                }
                if (count > 0) {
                    rewriteQueueSortKeysLocked(d, readQueueKeysLocked(d))
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
            count
        }
        if (removed > 0) notifyTables(TABLE_QUEUE)
        return removed
    }

    fun reorderQueue(orderedTargets: List<Pair<String, String>>) {
        synchronized(writeLock) {
            val d = db()
            val existing = readQueueKeysLocked(d)
            if (existing.isEmpty()) return@synchronized
            val existingSet = existing.toHashSet()
            val seen = HashSet<Pair<String, String>>(existing.size)
            val merged = ArrayList<Pair<String, String>>(existing.size)
            for (pair in orderedTargets) {
                if (pair in existingSet && seen.add(pair)) {
                    merged += pair
                }
            }
            for (pair in existing) {
                if (seen.add(pair)) {
                    merged += pair
                }
            }
            d.beginTransactionNonExclusive()
            try {
                rewriteQueueSortKeysLocked(d, merged)
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        notifyTables(TABLE_QUEUE)
    }

    fun replaceQueue(orderedTargets: List<Pair<String, String>>) {
        synchronized(writeLock) {
            val d = db()
            val deduped = LinkedHashSet<Pair<String, String>>(orderedTargets).toList()
            d.beginTransactionNonExclusive()
            try {
                d.delete("queue_entries", null, null)
                for ((idx, pair) in deduped.withIndex()) {
                    val cv = ContentValues().apply {
                        put("feed_id", pair.first)
                        put("ep_id", pair.second)
                        put("sort_key", formatQueueSortKey(idx))
                        put("title", "")
                        put("podcast", "")
                    }
                    d.insert("queue_entries", null, cv)
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        notifyTables(TABLE_QUEUE)
    }

    private fun readQueueKeysLocked(d: SQLiteDatabase): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        d.rawQuery("SELECT feed_id, ep_id FROM queue_entries ORDER BY sort_key ASC, feed_id ASC, ep_id ASC", null).use { c ->
            while (c.moveToNext()) {
                out += c.getString(0) to c.getString(1)
            }
        }
        return out
    }

    private fun rewriteQueueSortKeysLocked(d: SQLiteDatabase, ordered: List<Pair<String, String>>) {
        for ((idx, pair) in ordered.withIndex()) {
            val cv = ContentValues().apply { put("sort_key", formatQueueSortKey(idx)) }
            d.update("queue_entries", cv, "feed_id = ? AND ep_id = ?", arrayOf(pair.first, pair.second))
        }
    }

    fun getLatestUnplayedByFeed(): Map<String, Episode> {
        val out = mutableMapOf<String, Episode>()
        val eps = queryEpisodesLocked(
            where = "f.deleted = 0 AND f.archived = 0 AND e.media_url != '' AND e.played = 0",
            args = emptyArray(),
            orderBy = "e.feed_id ASC, e.published_at DESC",
            limit = 4000,
        )
        for (ep in eps) {
            if (ep.feedId !in out) out[ep.feedId] = ep
        }
        return out
    }

    fun getTouchedEpisodesForFeed(feedId: String): List<Episode> =
        queryEpisodesLocked(
            where = "e.feed_id = ? AND (e.played = 1 OR e.position_ms > 0 OR e.played_at > 0)",
            args = arrayOf(feedId),
            orderBy = "e.played_at DESC",
            limit = null,
        )

    /** Returns all touched (played or in-progress) episodes grouped by feedId across non-deleted feeds. */
    fun getAllTouchedEpisodesByFeed(includePlaybackHistory: Boolean = true): Map<String, List<Episode>> {
        val eps = queryEpisodesLocked(
            where = if (includePlaybackHistory) {
                "f.deleted = 0 AND (e.played = 1 OR e.position_ms > 0 OR e.played_at > 0 OR e.completed_at > 0 OR e.starred_at > 0)"
            } else "f.deleted = 0 AND e.starred_at > 0",
            args = emptyArray(),
            orderBy = "e.feed_id ASC, e.played_at DESC, e.published_at DESC",
            limit = null,
        )
        return eps.groupBy { it.feedId }
    }

    /** Fast summary counts for the Export Library chooser sheet. */
    fun getLibraryExportStats(): LibraryExportStats {
        val db = rdb()
        var active = 0
        var archived = 0
        db.rawQuery(
            """
            SELECT
                SUM(CASE WHEN archived = 0 THEN 1 ELSE 0 END),
                SUM(CASE WHEN archived != 0 THEN 1 ELSE 0 END)
            FROM feeds WHERE deleted = 0
            """.trimIndent(),
            null,
        ).use { c ->
            if (c.moveToFirst()) {
                active = c.getInt(0)
                archived = c.getInt(1)
            }
        }
        val customPrefs = db.rawQuery(
            """
            SELECT COUNT(*) FROM feed_prefs p
            INNER JOIN feeds f ON f.id = p.feed_id
            WHERE f.deleted = 0
              AND (p.auto_refresh IS NOT NULL OR p.auto_download IS NOT NULL OR p.keep_count IS NOT NULL
                   OR p.auto_delete_policy IS NOT NULL OR p.remove_ads IS NOT NULL OR p.playback_speed IS NOT NULL
                   OR p.auto_transcribe IS NOT NULL
                   OR (p.user_agent IS NOT NULL AND p.user_agent != 'auto') OR p.pinned_exact_wake != 0)
            """.trimIndent(),
            null,
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        val touchedEps = db.rawQuery(
            """
            SELECT COUNT(*) FROM episodes e
            INNER JOIN feeds f ON f.id = e.feed_id
            WHERE f.deleted = 0
              AND (e.played = 1 OR e.position_ms > 0 OR e.played_at > 0 OR e.completed_at > 0 OR e.starred_at > 0)
            """.trimIndent(),
            null,
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        return LibraryExportStats(
            activeFeedCount = active,
            archivedFeedCount = archived,
            customPrefsCount = customPrefs,
            touchedEpisodeCount = touchedEps,
        )
    }

    /**
     * Losslessly merges imported playback history from a `.pods.json` backup into SQLite.
     * Matches existing episodes by canonical [Keys.episode] ID, explicit ID, `guid`, or `media_url`,
     * and applies [PodsBackup.mergeEpisodeState] so newer local progress is never regressed.
     *
     * @return number of episodes inserted or updated.
     */
    fun mergeImportedEpisodesBatch(
        episodesByFeedId: Map<String, List<BackupEpisode>>,
    ): Int {
        if (episodesByFeedId.isEmpty()) return 0
        var updatedCount = 0
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                for ((feedId, importedList) in episodesByFeedId) {
                    if (importedList.isEmpty()) continue
                    val showTitle = d.rawQuery("SELECT title FROM feeds WHERE id = ?", arrayOf(feedId)).use {
                        if (it.moveToFirst()) it.getString(0) else ""
                    }
                    val byId = HashMap<String, LocalEpisodeState>()
                    val byGuid = HashMap<String, String>()
                    val byMediaUrl = HashMap<String, String>()
                    d.rawQuery(
                        """
                        SELECT id, guid, media_url, title, published_at, played, played_at, completed_at,
                               position_ms, duration_ms, programme_duration_ms
                        FROM episodes WHERE feed_id = ?
                        """.trimIndent(),
                        arrayOf(feedId),
                    ).use { c ->
                        while (c.moveToNext()) {
                            val id = c.getString(0)
                            val guid = c.getString(1)?.takeIf { it.isNotBlank() }
                            val mediaUrl = c.getString(2).orEmpty()
                            val dur = c.getLong(10).takeIf { it > 0L } ?: c.getLong(9)
                            val st = LocalEpisodeState(
                                id = id,
                                guid = guid,
                                mediaUrl = mediaUrl,
                                title = c.getString(3).orEmpty(),
                                publishedAt = c.getLong(4),
                                played = c.getInt(5) != 0,
                                playedAt = c.getLong(6),
                                completedAt = c.getLong(7),
                                positionMs = c.getLong(8),
                                durationMs = dur,
                            )
                            byId[id] = st
                            if (guid != null) byGuid.putIfAbsent(guid, id)
                            if (mediaUrl.isNotBlank()) byMediaUrl.putIfAbsent(mediaUrl, id)
                        }
                    }

                    var maxPlayedAt = 0L
                    for (imp in importedList) {
                        val canonicalId = imp.resolveId() ?: continue
                        val matchedId = when {
                            canonicalId in byId -> canonicalId
                            !imp.id.isNullOrBlank() && imp.id in byId -> imp.id
                            !imp.guid.isNullOrBlank() && imp.guid in byGuid -> byGuid.getValue(imp.guid)
                            imp.mediaUrl.isNotBlank() && imp.mediaUrl in byMediaUrl -> byMediaUrl.getValue(imp.mediaUrl)
                            else -> null
                        }
                        val local = matchedId?.let { byId[it] }
                        val merged = PodsBackup.mergeEpisodeState(local, imp)
                        if (local != null) {
                            val cv = ContentValues().apply {
                                if (merged.changed) {
                                    put("played", if (merged.played) 1 else 0)
                                    put("played_at", merged.playedAt)
                                    put("completed_at", merged.completedAt)
                                    put("position_ms", merged.positionMs)
                                    if (merged.durationMs > 0L && local.durationMs <= 0L) {
                                        put("duration_ms", merged.durationMs)
                                    }
                                }
                                if (local.guid.isNullOrBlank() && !imp.guid.isNullOrBlank()) {
                                    put("guid", imp.guid)
                                }
                                if (local.mediaUrl.isBlank() && imp.mediaUrl.isNotBlank()) {
                                    put("media_url", imp.mediaUrl)
                                }
                                if ((local.title.isBlank() || local.title == "Archived episode") && imp.title.isNotBlank()) {
                                    put("title", imp.title)
                                }
                                if (local.publishedAt == 0L && imp.publishedAt > 0L) {
                                    put("published_at", imp.publishedAt)
                                }
                            }
                            if (cv.size() > 0) {
                                d.update("episodes", cv, "feed_id = ? AND id = ?", arrayOf(feedId, local.id))
                            }
                            if (merged.changed) {
                                updatedCount++
                                byId[local.id] = local.copy(
                                    played = merged.played,
                                    playedAt = merged.playedAt,
                                    completedAt = merged.completedAt,
                                    positionMs = merged.positionMs,
                                    durationMs = merged.durationMs,
                                )
                            }
                            if (merged.playedAt > maxPlayedAt) maxPlayedAt = merged.playedAt
                        } else {
                            val resolvedTitle = imp.title.ifBlank { "Archived episode" }
                            val cv = ContentValues().apply {
                                put("feed_id", feedId)
                                put("id", canonicalId)
                                if (!imp.guid.isNullOrBlank()) put("guid", imp.guid)
                                put("media_url", imp.mediaUrl)
                                put("title", resolvedTitle)
                                put("published_at", imp.publishedAt)
                                put("duration_ms", merged.durationMs)
                                put("position_ms", merged.positionMs)
                                put("played", if (merged.played) 1 else 0)
                                put("played_at", merged.playedAt)
                                put("completed_at", merged.completedAt)
                                put("download_origin", DownloadOrigin.NONE.wire)
                            }
                            d.insertWithOnConflict("episodes", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                            if (imp.title.isNotBlank()) {
                                upsertFtsLocked(d, feedId, canonicalId, resolvedTitle, "", showTitle)
                            }
                            byId[canonicalId] = LocalEpisodeState(
                                id = canonicalId,
                                guid = imp.guid,
                                mediaUrl = imp.mediaUrl,
                                title = resolvedTitle,
                                publishedAt = imp.publishedAt,
                                played = merged.played,
                                playedAt = merged.playedAt,
                                completedAt = merged.completedAt,
                                positionMs = merged.positionMs,
                                durationMs = merged.durationMs,
                            )
                            if (!imp.guid.isNullOrBlank()) byGuid.putIfAbsent(imp.guid, canonicalId)
                            if (imp.mediaUrl.isNotBlank()) byMediaUrl.putIfAbsent(imp.mediaUrl, canonicalId)
                            updatedCount++
                            if (merged.playedAt > maxPlayedAt) maxPlayedAt = merged.playedAt
                        }
                        if (imp.starredAt > 0 && applyStarLocked(d, feedId, matchedId ?: canonicalId, StarState(imp.starred, imp.starredAt))) {
                            if (local != null && !merged.changed) updatedCount++
                        }
                    }

                    if (maxPlayedAt > 0L) {
                        d.execSQL(
                            "UPDATE feeds SET last_listen_at = MAX(last_listen_at, ?) WHERE id = ?",
                            arrayOf<Any>(maxPlayedAt, feedId),
                        )
                    }
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        if (updatedCount > 0) {
            notifyTables(TABLE_EPISODES, TABLE_FEEDS)
        }
        return updatedCount
    }

    fun upsertLayerEpisodeState(
        feedId: String,
        episodeId: String,
        positionMs: Long,
        played: Boolean,
        playedAt: Long,
        programmeDurationMs: Long = 0L,
        title: String? = null,
        publishedAt: Long = 0L,
    ) {
        upsertLayerEpisodeStatesBatch(
            feedId = feedId,
            updates = listOf(
                LayerEpisodeStateUpdate(
                    episodeId = episodeId,
                    positionMs = positionMs,
                    played = played,
                    playedAt = playedAt,
                    programmeDurationMs = programmeDurationMs,
                    title = title,
                    publishedAt = publishedAt,
                ),
            ),
        )
    }

    /**
     * Batch-applies Layer episode play/position/duration history for a single feed in one SQLite
     * transaction and emits a single change notification. Rows without RSS yet are stored with
     * `media_url = ''` so `applyParsedFeed` merges their play state cleanly once RSS arrives,
     * while UI queries (`getEpisodesForFeed`, etc.) exclude unplayable stub rows.
     */
    fun upsertLayerEpisodeStatesBatch(
        feedId: String,
        updates: List<LayerEpisodeStateUpdate>,
    ) {
        if (updates.isEmpty()) return
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                val showTitle = d.rawQuery("SELECT title FROM feeds WHERE id = ?", arrayOf(feedId)).use {
                    if (it.moveToFirst()) it.getString(0) else ""
                }
                val existingMeta = HashMap<String, Triple<String, Long, Long>>()
                d.rawQuery(
                    "SELECT id, title, published_at, played_at FROM episodes WHERE feed_id = ?",
                    arrayOf(feedId),
                ).use { c ->
                    while (c.moveToNext()) {
                        existingMeta[c.getString(0)] = Triple(c.getString(1), c.getLong(2), c.getLong(3))
                    }
                }
                var maxPlayedAt = 0L
                for (u in updates) {
                    val existing = existingMeta[u.episodeId]
                    if (existing != null) {
                        val (curTitle, curPub, curPlayedAt) = existing
                        val staleConcurrentWrite = u.expectedLocalPlayedAt != null && curPlayedAt > u.expectedLocalPlayedAt
                        val staleRemote = curPlayedAt > 0L && u.playedAt > 0L && curPlayedAt > u.playedAt
                        val applyPlayState = !staleConcurrentWrite && !staleRemote
                        val cv = ContentValues().apply {
                            if (applyPlayState) {
                                put("position_ms", u.positionMs.coerceAtLeast(0L))
                                put("played", if (u.played) 1 else 0)
                                if (u.playedAt > 0L) put("played_at", u.playedAt)
                                if (u.played) put("completed_at", if (u.playedAt > 0L) u.playedAt else System.currentTimeMillis())
                            }
                            if (u.programmeDurationMs > 0L) put("programme_duration_ms", u.programmeDurationMs)
                            if (!u.title.isNullOrBlank() && (curTitle.isBlank() || curTitle == "Archived episode")) {
                                put("title", u.title)
                            }
                            if (u.publishedAt > 0L && curPub == 0L) put("published_at", u.publishedAt)
                        }
                        if (cv.size() > 0) {
                            d.update("episodes", cv, "feed_id = ? AND id = ?", arrayOf(feedId, u.episodeId))
                        }
                        if (applyPlayState && u.playedAt > maxPlayedAt) maxPlayedAt = u.playedAt
                    } else {
                        // Layer history row before RSS arrives (or aged out of RSS): store with media_url=""
                        // so applyParsedFeed preserves played/position/duration state once RSS arrives.
                        val resolvedTitle = u.title?.takeIf { it.isNotBlank() } ?: "Archived episode"
                        val cv = ContentValues().apply {
                            put("feed_id", feedId)
                            put("id", u.episodeId)
                            put("media_url", "")
                            put("title", resolvedTitle)
                            put("published_at", u.publishedAt)
                            put("programme_duration_ms", u.programmeDurationMs)
                            put("position_ms", u.positionMs.coerceAtLeast(0L))
                            put("played", if (u.played) 1 else 0)
                            put("played_at", u.playedAt)
                            put("completed_at", if (u.played) u.playedAt else 0L)
                            put("download_origin", DownloadOrigin.NONE.wire)
                        }
                        d.insertWithOnConflict("episodes", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                        existingMeta[u.episodeId] = Triple(resolvedTitle, u.publishedAt, u.playedAt)
                        if (!u.title.isNullOrBlank()) {
                            upsertFtsLocked(d, feedId, u.episodeId, resolvedTitle, "", showTitle)
                        }
                        if (u.playedAt > maxPlayedAt) maxPlayedAt = u.playedAt
                    }
                }
                if (maxPlayedAt > 0L) {
                    d.execSQL(
                        "UPDATE feeds SET last_listen_at = MAX(last_listen_at, ?) WHERE id = ?",
                        arrayOf<Any>(maxPlayedAt, feedId),
                    )
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        notifyTables(TABLE_EPISODES, TABLE_FEEDS)
    }

    fun updateEpisodeProgress(
        feedId: String,
        episodeId: String,
        positionMs: Long,
        programmeDurationMs: Long = 0L,
        played: Boolean? = null,
        now: Long = System.currentTimeMillis(),
    ) {
        synchronized(writeLock) {
            val d = db()
            val cv = ContentValues().apply {
                put("position_ms", positionMs.coerceAtLeast(0L))
                put("played_at", now)
                if (programmeDurationMs > 0L) put("programme_duration_ms", programmeDurationMs)
                if (played != null) {
                    put("played", if (played) 1 else 0)
                    put("completed_at", if (played) now else 0L)
                }
            }
            d.update("episodes", cv, "feed_id = ? AND id = ?", arrayOf(feedId, episodeId))
            d.execSQL(
                "UPDATE feeds SET last_listen_at = MAX(last_listen_at, ?) WHERE id = ?",
                arrayOf<Any>(now, feedId),
            )
        }
        if (played != null) {
            notifyTables(TABLE_EPISODES, TABLE_FEEDS)
        } else {
            notifyTables(TABLE_PROGRESS)
        }
    }

    fun markEpisodesPlayed(
        episodes: List<Pair<String, String>>,
        played: Boolean,
        now: Long = System.currentTimeMillis(),
    ) {
        if (episodes.isEmpty()) return
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                for ((feedId, epId) in episodes) {
                    val cv = ContentValues().apply {
                        put("played", if (played) 1 else 0)
                        put("played_at", now)
                        put("completed_at", if (played) now else 0L)
                        if (!played) put("position_ms", 0L)
                    }
                    d.update("episodes", cv, "feed_id = ? AND id = ?", arrayOf(feedId, epId))
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        notifyTables(TABLE_EPISODES, TABLE_FEEDS)
    }

    fun getPlayedUndoSnapshot(feedId: String, episodeId: String): PlayedUndoSnapshot? =
        rdb().rawQuery(
            "SELECT played, position_ms, played_at, completed_at FROM episodes WHERE feed_id = ? AND id = ?",
            arrayOf(feedId, episodeId),
        ).use { c ->
            if (!c.moveToFirst()) return null
            PlayedUndoSnapshot(
                feedId = feedId,
                episodeId = episodeId,
                played = c.getInt(0) != 0,
                positionMs = c.getLong(1),
                playedAt = c.getLong(2),
                completedAt = c.getLong(3),
            )
        }

    fun restorePlayedStates(snapshots: List<PlayedUndoSnapshot>) {
        if (snapshots.isEmpty()) return
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                for (s in snapshots) {
                    val cv = ContentValues().apply {
                        put("played", if (s.played) 1 else 0)
                        put("position_ms", s.positionMs.coerceAtLeast(0L))
                        put("played_at", s.playedAt)
                        put("completed_at", s.completedAt)
                    }
                    d.update("episodes", cv, "feed_id = ? AND id = ?", arrayOf(s.feedId, s.episodeId))
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        notifyTables(TABLE_EPISODES, TABLE_FEEDS)
    }

    fun countPlayedDownloads(feedId: String): Int =
        rdb().rawQuery(
            "SELECT COUNT(*) FROM episodes WHERE feed_id = ? AND played = 1 AND download_state = ?",
            arrayOf(feedId, DownloadState.DOWNLOADED.code.toString()),
        ).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    /**
     * Count & total bytes of played downloaded episodes across non-deleted shows that inherit
     * the global `autoDeletePolicy` (i.e. `feed_prefs.auto_delete_policy IS NULL`).
     */
    fun getGlobalDefaultPlayedDownloadsStats(): PlayedDownloadsStats =
        rdb().rawQuery(
            """
            SELECT COUNT(*), COALESCE(SUM(e.file_size_bytes), 0)
            FROM episodes e
            JOIN feeds f ON f.id = e.feed_id
            LEFT JOIN feed_prefs p ON p.feed_id = e.feed_id
            WHERE f.deleted = 0
              AND e.played = 1
              AND e.download_state = ?
              AND p.auto_delete_policy IS NULL
            """.trimIndent(),
            arrayOf(DownloadState.DOWNLOADED.code.toString()),
        ).use { c ->
            if (c.moveToFirst()) PlayedDownloadsStats(count = c.getInt(0), totalBytes = c.getLong(1))
            else PlayedDownloadsStats()
        }

    fun updateDownloadState(
        feedId: String,
        episodeId: String,
        state: DownloadState,
        localPath: String? = null,
        progress: Float = 0f,
        fileSizeBytes: Long? = null,
        origin: DownloadOrigin? = null,
    ) {
        synchronized(writeLock) {
            val cv = ContentValues().apply {
                put("download_state", state.code)
                put("download_progress", progress.coerceIn(0f, 1f))
                if (state == DownloadState.NONE) {
                    putNull("local_path")
                    put("download_origin", DownloadOrigin.NONE.wire)
                } else {
                    if (localPath != null) put("local_path", localPath)
                    // A pin can race the HTTP worker between its last read and this write.
                    if (origin != null && (origin == DownloadOrigin.MANUAL ||
                            getEpisode(feedId, episodeId)?.downloadOrigin != DownloadOrigin.MANUAL)
                    ) put("download_origin", origin.wire)
                }
                if (fileSizeBytes != null && fileSizeBytes > 0L) {
                    put("file_size_bytes", fileSizeBytes)
                }
            }
            db().update("episodes", cv, "feed_id = ? AND id = ?", arrayOf(feedId, episodeId))
        }
        val tag = if (state == DownloadState.DOWNLOADING && progress > 0f && progress < 1f) {
            TABLE_DOWNLOAD_PROGRESS
        } else {
            TABLE_EPISODES
        }
        notifyTables(tag)
    }

    /**
     * Batch-resets download state to NONE in a single SQLite transaction (emitting a single table change).
     * When [onlyIfStates] is non-empty, only rows currently in those states are reset so concurrent
     * re-enqueues or completed downloads are never clobbered.
     */
    fun clearDownloadStates(
        episodes: List<Pair<String, String>>,
        onlyIfStates: Collection<DownloadState> = emptyList(),
    ): Int {
        if (episodes.isEmpty()) return 0
        var updated = 0
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                val cv = ContentValues().apply {
                    put("download_state", DownloadState.NONE.code)
                    put("download_progress", 0f)
                    putNull("local_path")
                    put("download_origin", DownloadOrigin.NONE.wire)
                }
                val stateClause = if (onlyIfStates.isNotEmpty()) {
                    " AND download_state IN (${onlyIfStates.joinToString(",") { it.code.toString() }})"
                } else ""
                for ((feedId, epId) in episodes) {
                    updated += d.update(
                        "episodes",
                        cv,
                        "feed_id = ? AND id = ?$stateClause",
                        arrayOf(feedId, epId),
                    )
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        if (updated > 0) notifyTables(TABLE_EPISODES)
        return updated
    }

    /** Promotes an AUTO_CACHE or AUTO download to MANUAL so keep-count trim and predictive cache never evict it. */
    fun pinDownload(feedId: String, episodeId: String): Boolean {
        val updated = synchronized(writeLock) {
            val cv = ContentValues().apply {
                put("download_origin", DownloadOrigin.MANUAL.wire)
            }
            db().update(
                "episodes",
                cv,
                "feed_id = ? AND id = ? AND download_state != ?",
                arrayOf(feedId, episodeId, DownloadState.NONE.code.toString()),
            ) > 0
        }
        if (updated) notifyTables(TABLE_EPISODES)
        return updated
    }

    /**
     * Atomically claims the next eligible `QUEUED` episode (`QUEUED -> DOWNLOADING`) inside
     * SQLite `writeLock` so two workers can never dequeue or write the same episode concurrently (P4).
     *
     * Network policy is enforced per-row via `download_origin`:
     * - When [allowAuto] is `false` (metered / cellular), ONLY `MANUAL` rows are eligible; Wi-Fi-only
     *   `AUTO` rows stay `QUEUED` untouched.
     * - When [allowAuto] is `true` (unmetered Wi-Fi), `MANUAL` rows are prioritized first, followed by `AUTO`.
     * - `AUTO_CACHE` rows are never claimed here (owned exclusively by `PredictiveCacheWorker`).
     */
    fun claimNextQueuedDownload(
        allowAuto: Boolean,
        excludedMediaIds: Set<String> = emptySet(),
    ): Episode? {
        val claimed: Episode? = synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                val (originFilter, originArgs) = if (allowAuto) {
                    "e.download_origin != ?" to arrayOf(DownloadOrigin.AUTO_CACHE.wire)
                } else {
                    "e.download_origin NOT IN (?, ?)" to arrayOf(DownloadOrigin.AUTO.wire, DownloadOrigin.AUTO_CACHE.wire)
                }
                val exclusions = if (excludedMediaIds.isEmpty()) "" else
                    " AND (e.feed_id || '.' || e.id) NOT IN (${excludedMediaIds.joinToString { "?" }})"
                val candidates = queryEpisodesLocked(
                    where = "e.download_state = ? AND $originFilter$exclusions",
                    args = arrayOf(DownloadState.QUEUED.code.toString(), *originArgs, *excludedMediaIds.toTypedArray()),
                    orderBy = "CASE WHEN e.download_origin = 'AUTO' THEN 1 ELSE 0 END ASC, e.published_at DESC, e.id DESC",
                    limit = 1,
                )
                val next = candidates.firstOrNull()
                if (next != null) {
                    val cv = ContentValues().apply {
                        put("download_state", DownloadState.DOWNLOADING.code)
                        put("download_progress", 0f)
                    }
                    val updated = d.update(
                        "episodes",
                        cv,
                        "feed_id = ? AND id = ? AND download_state = ?",
                        arrayOf(next.feedId, next.id, DownloadState.QUEUED.code.toString()),
                    )
                    if (updated > 0) {
                        d.setTransactionSuccessful()
                        next.copy(downloadState = DownloadState.DOWNLOADING, downloadProgress = 0f)
                    } else {
                        null
                    }
                } else {
                    null
                }
            } finally {
                d.endTransaction()
            }
        }
        if (claimed != null) notifyTables(TABLE_EPISODES)
        return claimed
    }

    /**
     * Reverts orphaned `DOWNLOADING` rows (left behind by process death or OS worker preemption)
     * back to `QUEUED`, excluding any episode actively owned in-process by [activeMediaIds].
     */
    fun recoverOrphanedDownloadingRows(activeMediaIds: Set<String> = emptySet()): Int {
        var recovered = 0
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                val stale = mutableListOf<Pair<String, String>>()
                d.rawQuery(
                    "SELECT feed_id, id FROM episodes WHERE download_state = ? AND download_origin != ?",
                    arrayOf(DownloadState.DOWNLOADING.code.toString(), DownloadOrigin.AUTO_CACHE.wire),
                ).use { c ->
                    while (c.moveToNext()) {
                        val fid = c.getString(0)
                        val eid = c.getString(1)
                        if (Keys.queueId(fid, eid) !in activeMediaIds) {
                            stale += fid to eid
                        }
                    }
                }
                if (stale.isNotEmpty()) {
                    val cv = ContentValues().apply {
                        put("download_state", DownloadState.QUEUED.code)
                        put("download_progress", 0f)
                    }
                    for ((fid, eid) in stale) {
                        recovered += d.update(
                            "episodes",
                            cv,
                            "feed_id = ? AND id = ? AND download_state = ?",
                            arrayOf(fid, eid, DownloadState.DOWNLOADING.code.toString()),
                        )
                    }
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        if (recovered > 0) notifyTables(TABLE_EPISODES)
        return recovered
    }

    /** Reverts a single `DOWNLOADING` row back to `QUEUED` when a worker is preempted (not user-cancelled). */
    fun requeueDownloadIfDownloading(feedId: String, episodeId: String): Boolean =
        finishDownloadAttempt(feedId, episodeId, DownloadState.QUEUED) != null

    fun clearSpeculativeDownload(feedId: String, episodeId: String): Boolean = synchronized(writeLock) {
        val current = getEpisode(feedId, episodeId) ?: return false
        if (current.downloadOrigin != DownloadOrigin.AUTO_CACHE ||
            current.downloadState !in listOf(DownloadState.QUEUED, DownloadState.DOWNLOADING)
        ) return false
        updateDownloadState(feedId, episodeId, DownloadState.NONE)
        true
    }

    fun finishDownloadAttempt(feedId: String, episodeId: String, state: DownloadState): DownloadOrigin? {
        require(state == DownloadState.QUEUED || state == DownloadState.FAILED)
        val updated = synchronized(writeLock) {
            val cv = ContentValues().apply {
                put("download_state", state.code)
                put("download_progress", 0f)
            }
            db().update(
                "episodes",
                cv,
                "feed_id = ? AND id = ? AND download_state = ?",
                arrayOf(feedId, episodeId, DownloadState.DOWNLOADING.code.toString()),
            ).takeIf { it > 0 }?.let { getEpisode(feedId, episodeId)?.downloadOrigin }
        }
        if (updated != null) notifyTables(TABLE_EPISODES)
        return updated
    }

    /** Returns `(manualQueuedCount, autoQueuedCount)` of pending `QUEUED` rows (excluding `AUTO_CACHE`). */
    fun countQueuedDownloadsByOrigin(): Pair<Int, Int> {
        var manual = 0
        var auto = 0
        rdb().rawQuery(
            """
            SELECT download_origin, COUNT(*)
            FROM episodes
            WHERE download_state = ? AND download_origin != ?
            GROUP BY download_origin
            """.trimIndent(),
            arrayOf(DownloadState.QUEUED.code.toString(), DownloadOrigin.AUTO_CACHE.wire),
        ).use { c ->
            while (c.moveToNext()) {
                when (DownloadOrigin.fromWire(c.getString(0))) {
                    DownloadOrigin.AUTO -> auto += c.getInt(1)
                    DownloadOrigin.AUTO_CACHE -> Unit
                    else -> manual += c.getInt(1)
                }
            }
        }
        return manual to auto
    }

    fun getCacheUsageSummary(): CacheUsageSummary {
        var autoBytes = 0L
        var autoCount = 0
        var manualBytes = 0L
        var manualCount = 0
        val manualIds = HashSet<String>()
        rdb().rawQuery(
            """
            SELECT feed_id, id, local_path, file_size_bytes, download_origin
            FROM episodes
            WHERE download_state = ?
            """.trimIndent(),
            arrayOf(DownloadState.DOWNLOADED.code.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val fid = c.getString(0)
                val eid = c.getString(1)
                val path = c.getString(2)
                val dbBytes = c.getLong(3)
                val origin = DownloadOrigin.fromWire(c.getString(4))
                val fileLen = path?.let(::File)?.takeIf { it.exists() }?.length() ?: dbBytes
                val effectiveBytes = fileLen.coerceAtLeast(0L)
                if (origin == DownloadOrigin.AUTO_CACHE) {
                    autoBytes += effectiveBytes
                    autoCount++
                } else {
                    manualBytes += effectiveBytes
                    manualCount++
                    manualIds += Keys.queueId(fid, eid)
                }
            }
        }
        return CacheUsageSummary(
            autoUsedBytes = autoBytes,
            autoCount = autoCount,
            manualUsedBytes = manualBytes,
            manualCount = manualCount,
            manualMediaIds = manualIds,
        )
    }

    /** Check the same row under the writer lock so a concurrent pin or new star wins. */
    fun evictAutoCacheIfUnchanged(entry: CachePlanner.CachedEntry, delete: () -> Unit) {
        synchronized(writeLock) {
            val fresh = getEpisode(entry.feedId, entry.episodeId) ?: return
            if (fresh.downloadOrigin != DownloadOrigin.AUTO_CACHE || fresh.downloadState != DownloadState.DOWNLOADED ||
                fresh.localPath != entry.localPath || fresh.starredAt != entry.starredAt ||
                fresh.isInProgress != entry.inProgress || fresh.played != entry.played ||
                entry.mediaId in getQueuedMediaIds() || (getFeed(entry.feedId)?.archived == false) != entry.subscribed
            ) return
            delete()
            updateDownloadState(entry.feedId, entry.episodeId, DownloadState.NONE)
        }
    }

    fun getCachePriorityEpisodes() = queryEpisodesLocked(
        where = "f.deleted = 0 AND f.archived = 0 AND e.media_url != '' AND e.played = 0 " +
            "AND (e.starred = 1 OR e.position_ms > 10000)",
        args = emptyArray(), orderBy = "e.starred_at DESC",
    )

    fun getAutoCachedEntries(): List<CachePlanner.CachedEntry> {
        val out = mutableListOf<CachePlanner.CachedEntry>()
        rdb().rawQuery(
            """
            SELECT e.feed_id, e.id, e.local_path, e.file_size_bytes, e.played,
                   CASE WHEN f.id IS NOT NULL AND f.deleted = 0 AND f.archived = 0 THEN 1 ELSE 0 END,
                   e.starred, e.starred_at, e.position_ms,
                   CASE WHEN e.programme_duration_ms > 0 THEN e.programme_duration_ms ELSE e.duration_ms END
            FROM episodes e
            LEFT JOIN feeds f ON f.id = e.feed_id
            WHERE e.download_state = ? AND e.download_origin = ?
            """.trimIndent(),
            arrayOf(DownloadState.DOWNLOADED.code.toString(), DownloadOrigin.AUTO_CACHE.wire),
        ).use { c ->
            while (c.moveToNext()) {
                val fid = c.getString(0)
                val eid = c.getString(1)
                val path = c.getString(2).orEmpty()
                val dbBytes = c.getLong(3)
                val played = c.getInt(4) != 0
                val subscribed = c.getInt(5) != 0
                val diskBytes = path.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() }?.length()
                val sizeBytes = (diskBytes ?: dbBytes).coerceAtLeast(1L)
                out += CachePlanner.CachedEntry(
                    feedId = fid,
                    episodeId = eid,
                    localPath = path,
                    sizeBytes = sizeBytes,
                    played = played,
                    subscribed = subscribed,
                    starred = c.getInt(6) != 0,
                    starredAt = c.getLong(7),
                    inProgress = !played && c.getLong(8) > 10_000 &&
                        (c.getLong(9) <= 0 || c.getLong(8) < c.getLong(9) - 30_000),
                )
            }
        }
        return out
    }

    fun updateAdCutInfo(
        feedId: String,
        episodeId: String,
        adCutCount: Int,
        adCutTotalMs: Long,
        programmeDurationMs: Long,
        editMapJson: String?,
    ) {
        synchronized(writeLock) {
            val cv = ContentValues().apply {
                put("ad_cut_count", adCutCount.coerceAtLeast(0))
                put("ad_cut_total_ms", adCutTotalMs.coerceAtLeast(0L))
                if (programmeDurationMs > 0L) put("programme_duration_ms", programmeDurationMs)
                if (editMapJson != null) put("edit_map_json", editMapJson)
            }
            db().update("episodes", cv, "feed_id = ? AND id = ?", arrayOf(feedId, episodeId))
        }
        notifyTables(TABLE_EPISODES)
    }

    fun getEditMapJson(feedId: String, episodeId: String): String? =
        rdb().rawQuery(
            "SELECT edit_map_json FROM episodes WHERE feed_id = ? AND id = ?",
            arrayOf(feedId, episodeId),
        ).use { if (it.moveToFirst()) it.getString(0) else null }

    /** Returns `feedId -> added_at` for active (non-deleted, non-archived) feeds. */
    fun getActiveFeedAddedAtMap(): Map<String, Long> {
        val out = HashMap<String, Long>()
        rdb().rawQuery(
            "SELECT id, added_at FROM feeds WHERE deleted = 0 AND archived = 0",
            null,
        ).use { c ->
            while (c.moveToNext()) out[c.getString(0)] = c.getLong(1)
        }
        return out
    }

    /**
     * Bounded query for [dev.mandel.layer.pods.transcript.AutoTranscribePlanner]:
     * returns recent unplayed downloaded episodes published since [publishedSinceMs] across active feeds.
     */
    fun getRecentDownloadedUnplayedEpisodes(publishedSinceMs: Long): List<Episode> =
        queryEpisodesLocked(
            where = "f.deleted = 0 AND f.archived = 0 AND e.media_url != '' AND e.played = 0 AND e.download_state = ? AND e.published_at >= ?",
            args = arrayOf(DownloadState.DOWNLOADED.code.toString(), publishedSinceMs.toString()),
            orderBy = "e.published_at DESC, e.id DESC",
            limit = 500,
        )

    /**
     * Bounded query for [dev.mandel.layer.pods.taste.TasteEvidenceBuilder]:
     * returns playable episodes from active subscribed feeds that were either touched or published
     * within the 90-day observation window (never scans multi-year untouched backlogs).
     */
    fun getEpisodesForTasteEvidence(windowStartMs: Long): Map<String, List<Episode>> {
        val eps = queryEpisodesLocked(
            where = "f.deleted = 0 AND f.archived = 0 AND e.media_url != '' AND (e.played_at >= ? OR e.completed_at >= ? OR e.published_at >= ?)",
            args = arrayOf(windowStartMs.toString(), windowStartMs.toString(), windowStartMs.toString()),
            orderBy = "MAX(e.played_at, e.completed_at, e.published_at) DESC, e.published_at DESC",
            limit = 4000,
        )
        return eps.groupBy { it.feedId }
    }

    private fun upsertTranscriptSourcesLocked(
        d: SQLiteDatabase,
        feedId: String,
        epId: String,
        sources: List<dev.mandel.layer.pods.model.TranscriptSource>,
    ) {
        val existingCache = HashMap<String, Pair<String?, String?>>()
        d.rawQuery(
            "SELECT url, etag, last_modified FROM episode_transcript_sources WHERE feed_id = ? AND ep_id = ?",
            arrayOf(feedId, epId),
        ).use { c ->
            while (c.moveToNext()) {
                existingCache[c.getString(0)] = c.getString(1) to c.getString(2)
            }
        }
        val keepUrls = HashSet<String>(sources.size)
        for (src in sources) {
            keepUrls += src.url
            val cached = existingCache[src.url]
            val cv = ContentValues().apply {
                put("feed_id", feedId)
                put("ep_id", epId)
                put("url", src.url)
                put("mime", src.mime)
                if (src.language != null) put("language", src.language) else putNull("language")
                if (src.rel != null) put("rel", src.rel) else putNull("rel")
                if (cached?.first != null) put("etag", cached.first) else putNull("etag")
                if (cached?.second != null) put("last_modified", cached.second) else putNull("last_modified")
            }
            d.insertWithOnConflict("episode_transcript_sources", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
        for (oldUrl in existingCache.keys) {
            if (oldUrl !in keepUrls) {
                d.delete(
                    "episode_transcript_sources",
                    "feed_id = ? AND ep_id = ? AND url = ?",
                    arrayOf(feedId, epId, oldUrl),
                )
            }
        }
    }

    fun getChapters(feedId: String, episodeId: String): List<Chapter> {
        val raw = rdb().rawQuery(
            "SELECT chapters_json FROM episodes WHERE feed_id = ? AND id = ?",
            arrayOf(feedId, episodeId),
        ).use { if (it.moveToFirst()) it.getString(0) else null }
        if (raw.isNullOrBlank()) return emptyList()
        return jsonToChapters(raw)
    }

    fun getShowNotesHtml(feedId: String, episodeId: String): String =
        rdb().rawQuery(
            "SELECT show_notes_html FROM episodes WHERE feed_id = ? AND id = ?",
            arrayOf(feedId, episodeId),
        ).use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }

    fun saveChapters(feedId: String, episodeId: String, chapters: List<Chapter>) {
        if (chapters.isEmpty()) return
        synchronized(writeLock) {
            val cv = ContentValues().apply { put("chapters_json", chaptersToJson(chapters)) }
            db().update("episodes", cv, "feed_id = ? AND id = ?", arrayOf(feedId, episodeId))
        }
        notifyTables(TABLE_EPISODES)
    }

    fun estimateDownloadBytes(episodes: List<Pair<String, String>>): Long {
        var total = 0L
        for ((feedId, epId) in episodes) {
            rdb().rawQuery(
                "SELECT file_size_bytes, duration_ms, download_state FROM episodes WHERE feed_id = ? AND id = ?",
                arrayOf(feedId, epId),
            ).use { c ->
                if (c.moveToFirst() && c.getInt(2) != DownloadState.DOWNLOADED.code) {
                    val bytes = c.getLong(0)
                    val durMs = c.getLong(1)
                    total += when {
                        bytes > 0L -> bytes
                        durMs > 0L -> (durMs / 1000L) * 16_000L // ~128 kbps estimate
                        else -> 30L * 1024L * 1024L // 30 MB default fallback
                    }
                }
            }
        }
        return total
    }

    /**
     * Deletes downloaded files eligible under each show's resolved `AutoDeletePolicy`
     * (IMMEDIATE, AFTER_24H, NEVER). When [globalImmediateSinceMs] > 0, shows inheriting global
     * IMMEDIATE only auto-delete episodes finished at or after that cutoff ("Only from now on").
     */
    fun sweepAutoDeleteDownloads(
        now: Long = System.currentTimeMillis(),
        excludeMediaIds: Set<String> = emptySet(),
        globalImmediateSinceMs: Long = 0L,
    ): Int {
        val toDelete = mutableListOf<Triple<String, String, String>>() // feedId, epId, localPath
        val defaults = getShowDefaults()
        val prefs = getAllFeedPrefs()
        rdb().rawQuery(
            """
            SELECT feed_id, id, local_path, played, completed_at, played_at
            FROM episodes
            WHERE download_state = ? AND local_path IS NOT NULL
            """.trimIndent(),
            arrayOf(DownloadState.DOWNLOADED.code.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val feedId = c.getString(0)
                val epId = c.getString(1)
                if (Keys.queueId(feedId, epId) in excludeMediaIds) continue
                val path = c.getString(2) ?: continue
                val played = c.getInt(3) != 0
                val completedAt = c.getLong(4).takeIf { it > 0L } ?: c.getLong(5)
                if (!played) continue
                val overridePolicy = prefs[feedId]?.autoDeletePolicy
                val policy = overridePolicy ?: defaults.autoDeletePolicy
                val eligible = when (policy) {
                    AutoDeletePolicy.IMMEDIATE -> {
                        if (overridePolicy == null && globalImmediateSinceMs > 0L) {
                            completedAt >= globalImmediateSinceMs
                        } else {
                            true
                        }
                    }
                    AutoDeletePolicy.AFTER_24H -> completedAt > 0L && now - completedAt >= 24 * 3_600_000L
                    AutoDeletePolicy.NEVER -> false
                }
                if (eligible) toDelete += Triple(feedId, epId, path)
            }
        }
        var deleted = 0
        for ((feedId, epId, path) in toDelete) {
            val file = File(path)
            runCatching { file.delete() }
            runCatching { AdCutPlaybackEngine.sidecarFor(file).delete() }
            updateDownloadState(feedId, epId, DownloadState.NONE, localPath = null, progress = 0f)
            deleted++
        }
        return deleted
    }

    private fun queryEpisodesLocked(
        where: String?,
        args: Array<String>,
        orderBy: String?,
        limit: Int? = null,
        offset: Int = 0,
    ): List<Episode> {
        val whereClause = if (where != null) "WHERE $where" else ""
        val orderClause = if (orderBy != null) "ORDER BY $orderBy" else ""
        val limitClause = when {
            limit != null && offset > 0 -> "LIMIT $limit OFFSET $offset"
            limit != null -> "LIMIT $limit"
            offset > 0 -> "LIMIT -1 OFFSET $offset"
            else -> ""
        }
        val sql = """
            SELECT
                e.id, e.feed_id, e.guid, e.media_url, e.title, COALESCE(f.title, ''),
                e.summary, CASE WHEN e.image_url != '' THEN e.image_url ELSE COALESCE(f.image_url, '') END,
                e.published_at, e.duration_ms, e.programme_duration_ms,
                e.position_ms, e.played, e.played_at, e.file_size_bytes,
                e.download_state, e.local_path, e.download_progress,
                e.ad_cut_count, e.ad_cut_total_ms, e.download_origin,
                e.season, e.episode_number, e.completed_at, e.starred, e.starred_at
            FROM episodes e
            LEFT JOIN feeds f ON f.id = e.feed_id
            $whereClause
            $orderClause
            $limitClause
        """.trimIndent()
        val out = mutableListOf<Episode>()
        rdb().rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                out += cursorToEpisode(c)
            }
        }
        return out
    }

    private fun cursorToEpisode(c: Cursor): Episode {
        val id = c.getString(0)
        val feedId = c.getString(1)
        val dlState = DownloadState.fromCode(c.getInt(15))
        val dlOrigin = if (dlState == DownloadState.NONE) DownloadOrigin.NONE else DownloadOrigin.fromWire(c.getString(20))
        return Episode(
            id = id,
            feedId = feedId,
            guid = c.getString(2),
            mediaUrl = c.getString(3),
            title = c.getString(4),
            showTitle = c.getString(5),
            summary = c.getString(6),
            imageUrl = c.getString(7),
            publishedAt = c.getLong(8),
            durationMs = c.getLong(9),
            programmeDurationMs = c.getLong(10),
            positionMs = c.getLong(11),
            played = c.getInt(12) != 0,
            playedAt = c.getLong(13),
            starred = c.getInt(c.getColumnIndexOrThrow("starred")) != 0,
            starredAt = c.getLong(c.getColumnIndexOrThrow("starred_at")),
            completedAt = if (c.columnCount > 23) c.getLong(23) else 0L,
            fileSizeBytes = c.getLong(14),
            downloadState = dlState,
            downloadOrigin = dlOrigin,
            localPath = c.getString(16),
            downloadProgress = c.getFloat(17),
            adCutCount = c.getInt(18),
            adCutTotalMs = c.getLong(19),
            season = if (c.isNull(21)) null else c.getInt(21),
            episodeNumber = if (c.isNull(22)) null else c.getInt(22),
        )
    }

    // -------------------------------------------------------------------------
    // FTS4 Search + Filter Chips
    // -------------------------------------------------------------------------

    fun getStarChanges(): Map<String, StarState> = buildMap {
        rdb().rawQuery("SELECT feed_id, id, starred, starred_at FROM episodes WHERE starred_at > 0", null).use { c ->
            while (c.moveToNext()) put(Keys.queueId(c.getString(0), c.getString(1)), StarState(c.getInt(2) != 0, c.getLong(3)))
        }
    }

    // An empty media URL keeps pre-hydration rows invisible until the normal RSS metadata update.
    private fun applyStarLocked(d: SQLiteDatabase, feedId: String, episodeId: String, state: StarState): Boolean {
        d.execSQL("INSERT OR IGNORE INTO episodes(feed_id,id,title,media_url,download_origin) VALUES(?,?,'','','NONE')",
            arrayOf(feedId, episodeId))
        val values = ContentValues().apply {
            put("starred", state.starred)
            put("starred_at", state.changedAt)
        }
        val time = state.changedAt.toString()
        val changed = d.update("episodes", values,
            "feed_id=? AND id=? AND (starred_at < ? OR (starred_at = ? AND starred < ?))",
            arrayOf(feedId, episodeId, time, time, if (state.starred) "1" else "0")) > 0
        if (changed && state.starred) d.delete("predictor_dismissals", "feed_id=? AND ep_id=?", arrayOf(feedId, episodeId))
        return changed
    }

    fun setEpisodeStarred(feedId: String, episodeId: String, starred: Boolean, nowMs: Long): Boolean {
        val changed = synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                val result = applyStarLocked(d, feedId, episodeId, StarState(starred, nowMs))
                d.setTransactionSuccessful()
                result
            } finally { d.endTransaction() }
        }
        if (changed) notifyTables(TABLE_EPISODES, TABLE_STARS)
        return changed
    }

    fun search(query: String, filters: Set<SearchFilter>): SearchResults {
        val trimmed = query.trim()
        val allFeeds = getAllFeeds(includeArchived = false)
        val matchingFeeds = if (trimmed.isEmpty()) {
            emptyList()
        } else {
            val tokens = trimmed.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }
            allFeeds.filter { f ->
                val hay = "${f.title} ${f.author}".lowercase(Locale.ROOT)
                tokens.all { t -> hay.contains(t) }
            }
        }

        val whereParts = mutableListOf("f.deleted = 0", "e.media_url != ''")
        val args = mutableListOf<String>()

        val starred = SearchFilter.STARRED in filters
        if (starred) whereParts.add("e.starred = 1")
        if (SearchFilter.DOWNLOADED in filters) {
            whereParts.add("e.download_state = ${DownloadState.DOWNLOADED.code}")
        }
        if (SearchFilter.IN_PROGRESS in filters) {
            whereParts.add("e.played = 0 AND e.position_ms > 10000")
        }
        if (SearchFilter.PLAYED in filters) {
            whereParts.add("e.played = 1")
        }

        val matchingEpisodes = if (trimmed.isEmpty()) {
            if (filters.isEmpty()) {
                emptyList()
            } else {
                queryEpisodesLocked(
                    where = whereParts.joinToString(" AND "),
                    args = args.toTypedArray(),
                    orderBy = if (starred) "e.starred_at DESC, e.id" else "e.played_at DESC, e.published_at DESC",
                    limit = if (starred) null else SEARCH_EPISODE_LIMIT,
                )
            }
        } else {
            val (parsedSeason, parsedEpNum, remainingText) = parseSeasonEpisodeQuery(trimmed)
            val filterSql = whereParts.joinToString(" AND ")
            val seen = LinkedHashMap<String, Episode>()

            // 1. Direct season/episode-number lookup when the query specifies S<n> / E<n> / S<n>E<m>
            if (parsedSeason != null || parsedEpNum != null) {
                val seClauses = mutableListOf<String>()
                val seArgs = mutableListOf<String>()
                if (parsedSeason != null) {
                    seClauses.add("e.season = ?")
                    seArgs.add(parsedSeason.toString())
                }
                if (parsedEpNum != null) {
                    seClauses.add("e.episode_number = ?")
                    seArgs.add(parsedEpNum.toString())
                }
                val remFts = buildFtsQuery(remainingText)
                if (remFts.isEmpty()) {
                    val seEps = queryEpisodesLocked(
                        where = "$filterSql AND ${seClauses.joinToString(" AND ")}",
                        args = (args + seArgs).toTypedArray(),
                        orderBy = "e.published_at DESC",
                        limit = SEARCH_EPISODE_LIMIT,
                    )
                    for (ep in seEps) seen[ep.mediaId] = ep
                } else {
                    val sql = """
                        SELECT
                            e.id, e.feed_id, e.guid, e.media_url, e.title, COALESCE(f.title, ''),
                            e.summary, CASE WHEN e.image_url != '' THEN e.image_url ELSE COALESCE(f.image_url, '') END,
                            e.published_at, e.duration_ms, e.programme_duration_ms,
                            e.position_ms, e.played, e.played_at, e.file_size_bytes,
                            e.download_state, e.local_path, e.download_progress,
                            e.ad_cut_count, e.ad_cut_total_ms, e.download_origin,
                            e.season, e.episode_number, e.completed_at, e.starred, e.starred_at
                        FROM episodes_fts fts
                        JOIN episodes e ON e.feed_id = fts.feed_id AND e.id = fts.ep_id
                        LEFT JOIN feeds f ON f.id = e.feed_id
                        WHERE episodes_fts MATCH ? AND $filterSql AND ${seClauses.joinToString(" AND ")}
                        ORDER BY e.published_at DESC
                        LIMIT $SEARCH_EPISODE_LIMIT
                    """.trimIndent()
                    runCatching {
                        rdb().rawQuery(sql, arrayOf(remFts) + args + seArgs).use { c ->
                            while (c.moveToNext()) {
                                val ep = cursorToEpisode(c)
                                seen[ep.mediaId] = ep
                            }
                        }
                    }
                }
            }

            // 2. Full-text FTS4 search across title, summary/description, and show_title
            val ftsQuery = buildFtsQuery(trimmed)
            if (ftsQuery.isNotEmpty() && seen.size < SEARCH_EPISODE_LIMIT) {
                val sql = """
                    SELECT
                        e.id, e.feed_id, e.guid, e.media_url, e.title, COALESCE(f.title, ''),
                        e.summary, CASE WHEN e.image_url != '' THEN e.image_url ELSE COALESCE(f.image_url, '') END,
                        e.published_at, e.duration_ms, e.programme_duration_ms,
                        e.position_ms, e.played, e.played_at, e.file_size_bytes,
                        e.download_state, e.local_path, e.download_progress,
                        e.ad_cut_count, e.ad_cut_total_ms, e.download_origin,
                        e.season, e.episode_number, e.completed_at, e.starred, e.starred_at
                    FROM episodes_fts fts
                    JOIN episodes e ON e.feed_id = fts.feed_id AND e.id = fts.ep_id
                    LEFT JOIN feeds f ON f.id = e.feed_id
                    WHERE episodes_fts MATCH ? AND $filterSql
                    ORDER BY e.published_at DESC
                    LIMIT $SEARCH_EPISODE_LIMIT
                """.trimIndent()
                runCatching {
                    rdb().rawQuery(sql, arrayOf(ftsQuery) + args).use { c ->
                        while (c.moveToNext() && seen.size < SEARCH_EPISODE_LIMIT) {
                            val ep = cursorToEpisode(c)
                            seen.putIfAbsent(ep.mediaId, ep)
                        }
                    }
                }
            }
            seen.values.toList()
        }

        return SearchResults(
            query = query,
            activeFilters = filters,
            feeds = matchingFeeds,
            episodes = matchingEpisodes,
        )
    }

    private fun insertFtsLocked(
        d: SQLiteDatabase,
        feedId: String,
        epId: String,
        title: String,
        summary: String,
        showTitle: String,
    ) {
        val cv = ContentValues().apply {
            put("feed_id", feedId)
            put("ep_id", epId)
            put("title", title)
            put("summary", summary)
            put("show_title", showTitle)
        }
        d.insert("episodes_fts", null, cv)
    }

    /**
     * Replaces an existing episode's FTS4 row using an indexed `MATCH ep_id` docid lookup
     * (~0.09 ms vs ~16 ms full-table scan on 32k+ rows).
     */
    private fun upsertFtsLocked(
        d: SQLiteDatabase,
        feedId: String,
        epId: String,
        title: String,
        summary: String,
        showTitle: String,
    ) {
        if (epId.isNotEmpty() && epId.all { it.isLetterOrDigit() }) {
            d.execSQL(
                """
                DELETE FROM episodes_fts
                WHERE docid IN (
                    SELECT docid FROM episodes_fts
                    WHERE episodes_fts MATCH ? AND feed_id = ? AND ep_id = ?
                )
                """.trimIndent(),
                arrayOf("ep_id:$epId", feedId, epId),
            )
        } else {
            d.delete("episodes_fts", "feed_id = ? AND ep_id = ?", arrayOf(feedId, epId))
        }
        insertFtsLocked(d, feedId, epId, title, summary, showTitle)
    }

    // -------------------------------------------------------------------------
    // Usage (`Suggest` 168-bucket)
    // -------------------------------------------------------------------------

    fun getAllUsageByFeed(): Map<String, List<UsageRecord>> {
        val out = mutableMapOf<String, MutableList<UsageRecord>>()
        rdb().rawQuery(
            "SELECT feed_id, device_tag, last_at, decayed_at, hist_json FROM usage_records",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val rec = UsageRecord(
                    feedId = c.getString(0),
                    deviceTag = c.getString(1),
                    last = c.getLong(2),
                    at = c.getLong(3),
                    hist = jsonToDoubleArray(c.getString(4)),
                )
                out.getOrPut(rec.feedId) { mutableListOf() }.add(rec)
            }
        }
        return out
    }

    fun recordListenUsage(
        feedId: String,
        deviceTag: String,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): UsageRecord {
        val updated = synchronized(writeLock) {
            val recordId = "$feedId~$deviceTag"
            val existing = rdb().rawQuery(
                "SELECT last_at, decayed_at, hist_json FROM usage_records WHERE record_id = ?",
                arrayOf(recordId),
            ).use { c ->
                if (!c.moveToNext()) null
                else UsageRecord(feedId, deviceTag, c.getLong(0), c.getLong(1), jsonToDoubleArray(c.getString(2)))
            }
            val next = Suggest.record(existing, feedId, deviceTag, now, zone)
            upsertUsageLocked(next)
            next
        }
        notifyTables(TABLE_USAGE)
        return updated
    }

    fun upsertUsageFromLayer(record: UsageRecord) {
        synchronized(writeLock) { upsertUsageLocked(record) }
        notifyTables(TABLE_USAGE)
    }

    private fun upsertUsageLocked(record: UsageRecord) {
        val cv = ContentValues().apply {
            put("record_id", record.recordId)
            put("feed_id", record.feedId)
            put("device_tag", record.deviceTag)
            put("last_at", record.last)
            put("decayed_at", record.at)
            put("hist_json", doubleArrayToJson(record.hist))
        }
        db().insertWithOnConflict("usage_records", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // -------------------------------------------------------------------------
    // On-Device ML Next-Listen Predictor Weights, Dismissals & Ranking
    // -------------------------------------------------------------------------

    fun loadPredictorWeights(): ListenPredictor.PredictorWeights {
        val map = HashMap<String, Double>()
        rdb().rawQuery("SELECT feature, weight FROM predictor_weights", null).use { c ->
            while (c.moveToNext()) {
                map[c.getString(0)] = c.getDouble(1)
            }
        }
        return ListenPredictor.PredictorWeights.fromMap(map)
    }

    fun savePredictorWeights(
        weights: ListenPredictor.PredictorWeights,
        now: Long = System.currentTimeMillis(),
    ) {
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                for ((feature, w) in weights.toMap()) {
                    val cv = ContentValues().apply {
                        put("feature", feature)
                        put("weight", w)
                        put("updated_at", now)
                    }
                    d.insertWithOnConflict("predictor_weights", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        notifyTables(TABLE_PREDICTOR)
    }

    fun getDismissedMediaIds(): Set<String> {
        val out = HashSet<String>()
        rdb().rawQuery("SELECT feed_id, ep_id FROM predictor_dismissals", null).use { c ->
            while (c.moveToNext()) {
                out += Keys.queueId(c.getString(0), c.getString(1))
            }
        }
        return out
    }

    fun recordDismissal(feedId: String, episodeId: String, now: Long = System.currentTimeMillis()) {
        synchronized(writeLock) {
            val cv = ContentValues().apply {
                put("feed_id", feedId)
                put("ep_id", episodeId)
                put("dismissed_at", now)
            }
            db().insertWithOnConflict("predictor_dismissals", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
        notifyTables(TABLE_PREDICTOR)
    }

    fun clearDismissal(feedId: String, episodeId: String) {
        val deleted = synchronized(writeLock) {
            db().delete("predictor_dismissals", "feed_id = ? AND ep_id = ?", arrayOf(feedId, episodeId)) > 0
        }
        if (deleted) notifyTables(TABLE_PREDICTOR)
    }

    /**
     * Online learning feedback hook: extracts the episode's feature vector at [now],
     * applies one regularized logistic gradient step toward [label] (1.0=played/completed, 0.0=dismissed),
     * and persists the bounded weights to `predictor_weights`.
     */
    fun recordOnlineFeedback(
        feedId: String,
        episodeId: String,
        label: Double,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ) {
        val feed = getFeed(feedId) ?: return
        val ep = getEpisode(feedId, episodeId) ?: return
        val feedEps = getCompactEpisodesForActiveFeed(feedId)
        val usages = getAllUsageByFeed()[feedId].orEmpty()
        val features = ListenPredictor.extractFeaturesForEpisode(
            episode = ep,
            feed = feed,
            feedEpisodes = feedEps,
            usages = usages,
            now = now,
            zone = zone,
        )
        val current = loadPredictorWeights()
        val updated = current.update(features, label = label)
        savePredictorWeights(updated, now = now)
    }

    /**
     * Targeted, index-backed episode loader for [ListenPredictor]:
     * Loads all touched (played / in-progress) episodes via `idx_episodes_feed_touched`,
     * plus the newest unplayed episodes and (for shows with play history) the next chronological
     * unplayed episodes after the latest played episode via `idx_episodes_feed_playable_unplayed_pub`.
     * Avoids scanning 30,000+ untouched back-catalog rows and allocating tens of MB of garbage.
     */
    private fun getCompactEpisodesByActiveFeedsLocked(activeFeeds: List<Feed>, cachedOrActiveOnly: Boolean): Map<String, List<Episode>> {
        val byFeed = HashMap<String, LinkedHashMap<String, Episode>>(activeFeeds.size * 2)
        val latestPlayedPubByFeed = HashMap<String, Long>()
        val db = rdb()

        // 1. All touched episodes across active feeds (history for order pattern, time-slot & show affinity + in-progress)
        val activeEpisodesSql = """
            SELECT
                e.id, e.feed_id, e.guid, e.media_url, e.title, COALESCE(f.title, ''),
                '', CASE WHEN e.image_url != '' THEN e.image_url ELSE COALESCE(f.image_url, '') END,
                e.published_at, e.duration_ms, e.programme_duration_ms,
                e.position_ms, e.played, e.played_at, e.file_size_bytes,
                e.download_state, e.local_path, e.download_progress,
                e.ad_cut_count, e.ad_cut_total_ms, e.download_origin,
                e.season, e.episode_number, e.completed_at, e.starred, e.starred_at
            FROM episodes e
            INNER JOIN feeds f ON f.id = e.feed_id
            WHERE f.deleted = 0 AND f.archived = 0
        """.trimIndent()
        val touchedSql = "$activeEpisodesSql AND (e.played = 1 OR e.position_ms > 0 OR e.played_at > 0)"
        db.rawQuery(touchedSql, null).use { c ->
            while (c.moveToNext()) {
                val ep = cursorToEpisode(c)
                byFeed.getOrPut(ep.feedId) { LinkedHashMap() }[ep.id] = ep
                if (ep.played && ep.publishedAt > 0L) {
                    val prev = latestPlayedPubByFeed[ep.feedId] ?: 0L
                    if (ep.publishedAt > prev) latestPlayedPubByFeed[ep.feedId] = ep.publishedAt
                }
            }
        }

        // Older pins and active transfers may fall outside both unplayed windows.
        // Query separately so SQLite can use idx_episodes_download and the partial history index.
        if (cachedOrActiveOnly) {
            val states = listOf(DownloadState.QUEUED, DownloadState.DOWNLOADING, DownloadState.DOWNLOADED)
            val downloadsSql = "$activeEpisodesSql AND e.played = 0 AND e.position_ms = 0 " +
                "AND e.download_state IN (${states.joinToString { it.code.toString() }})"
            db.rawQuery(downloadsSql, null).use { c ->
                while (c.moveToNext()) {
                    val ep = cursorToEpisode(c)
                    byFeed.getOrPut(ep.feedId) { LinkedHashMap() }[ep.id] = ep
                }
            }
        }

        // 2. Per-feed newest unplayed candidates (indexed probe on idx_episodes_feed_playable_unplayed_pub)
        val newestUnplayedSql = """
            SELECT
                e.id, e.feed_id, e.guid, e.media_url, e.title, ?,
                '', CASE WHEN e.image_url != '' THEN e.image_url ELSE ? END,
                e.published_at, e.duration_ms, e.programme_duration_ms,
                e.position_ms, e.played, e.played_at, e.file_size_bytes,
                e.download_state, e.local_path, e.download_progress,
                e.ad_cut_count, e.ad_cut_total_ms, e.download_origin,
                e.season, e.episode_number, e.completed_at, e.starred, e.starred_at
            FROM episodes e
            WHERE e.feed_id = ? AND e.media_url != '' AND e.played = 0
            ORDER BY e.published_at DESC
            LIMIT 15
        """.trimIndent()
        val nextSerializedSql = """
            SELECT
                e.id, e.feed_id, e.guid, e.media_url, e.title, ?,
                '', CASE WHEN e.image_url != '' THEN e.image_url ELSE ? END,
                e.published_at, e.duration_ms, e.programme_duration_ms,
                e.position_ms, e.played, e.played_at, e.file_size_bytes,
                e.download_state, e.local_path, e.download_progress,
                e.ad_cut_count, e.ad_cut_total_ms, e.download_origin,
                e.season, e.episode_number, e.completed_at, e.starred, e.starred_at
            FROM episodes e
            WHERE e.feed_id = ? AND e.media_url != '' AND e.played = 0 AND e.published_at > ?
            ORDER BY e.published_at ASC
            LIMIT 10
        """.trimIndent()

        for (feed in activeFeeds) {
            val map = byFeed.getOrPut(feed.id) { LinkedHashMap() }
            db.rawQuery(newestUnplayedSql, arrayOf(feed.title, feed.imageUrl, feed.id)).use { c ->
                while (c.moveToNext()) {
                    val ep = cursorToEpisode(c)
                    map.putIfAbsent(ep.id, ep)
                }
            }
            val lastPlayedPub = latestPlayedPubByFeed[feed.id]
            if (lastPlayedPub != null && lastPlayedPub > 0L) {
                db.rawQuery(
                    nextSerializedSql,
                    arrayOf(feed.title, feed.imageUrl, feed.id, lastPlayedPub.toString()),
                ).use { c ->
                    while (c.moveToNext()) {
                        val ep = cursorToEpisode(c)
                        map.putIfAbsent(ep.id, ep)
                    }
                }
            }
        }

        val out = HashMap<String, List<Episode>>(byFeed.size)
        for ((fid, map) in byFeed) {
            out[fid] = map.values.sortedByDescending { it.publishedAt }
        }
        return out
    }

    private fun getCompactEpisodesForActiveFeed(feedId: String): List<Episode> {
        val out = mutableListOf<Episode>()
        val sql = """
            SELECT
                e.id, e.feed_id, e.guid, e.media_url, e.title, COALESCE(f.title, ''),
                '', CASE WHEN e.image_url != '' THEN e.image_url ELSE COALESCE(f.image_url, '') END,
                e.published_at, e.duration_ms, e.programme_duration_ms,
                e.position_ms, e.played, e.played_at, e.file_size_bytes,
                e.download_state, e.local_path, e.download_progress,
                e.ad_cut_count, e.ad_cut_total_ms, e.download_origin,
                e.season, e.episode_number, e.completed_at, e.starred, e.starred_at
            FROM episodes e
            LEFT JOIN feeds f ON f.id = e.feed_id
            WHERE e.feed_id = ?
            ORDER BY e.published_at DESC
        """.trimIndent()
        rdb().rawQuery(sql, arrayOf(feedId)).use { c ->
            while (c.moveToNext()) out += cursorToEpisode(c)
        }
        return out
    }

    /**
     * Unified next-listen predictions across BOTH in-progress and unstarted episodes.
     * Used by Predictive Smart Cache so storage budget is allocated purely by predicted play probability.
     */
    fun computePredictions(
        maxResults: Int = 40,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        preloadedFeeds: List<Feed>? = null,
        dayAheadTimeSlot: Boolean = false,
    ): List<PredictedEpisode> = computePredictionsInternal(
        maxResults = maxResults,
        unstartedOnly = false,
        cachedOrActiveOnly = false,
        dayAheadTimeSlot = dayAheadTimeSlot,
        now = now,
        zone = zone,
        preloadedFeeds = preloadedFeeds,
    )

    /**
     * Strictly unstarted next-listen predictions (`!played && positionMs == 0L`) for the `For You` UI tab.
     * When [cachedOrActiveOnly] is `true` (default), enforces the `For You === Cached` invariant by
     * filtering candidates to cached/downloading/queued episodes BEFORE applying [maxResults] and
     * BEFORE hydrating summaries, while ranking all cached unstarted picks by live current-time score.
     */
    fun computeUnstartedPredictions(
        maxResults: Int = 40,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        preloadedFeeds: List<Feed>? = null,
        cachedOrActiveOnly: Boolean = true,
    ): List<PredictedEpisode> = computePredictionsInternal(
        maxResults = maxResults,
        unstartedOnly = true,
        cachedOrActiveOnly = cachedOrActiveOnly,
        dayAheadTimeSlot = false,
        now = now,
        zone = zone,
        preloadedFeeds = preloadedFeeds,
    )

    private fun computePredictionsInternal(
        maxResults: Int,
        unstartedOnly: Boolean,
        cachedOrActiveOnly: Boolean,
        dayAheadTimeSlot: Boolean,
        now: Long,
        zone: ZoneId,
        preloadedFeeds: List<Feed>?,
    ): List<PredictedEpisode> {
        val feeds = preloadedFeeds ?: getAllFeeds(includeArchived = false)
        if (feeds.isEmpty()) return emptyList()
        val episodesByFeed = getCompactEpisodesByActiveFeedsLocked(feeds, cachedOrActiveOnly)
        val usageByFeed = getAllUsageByFeed()
        val dismissed = getDismissedMediaIds()
        val weights = loadPredictorWeights()
        val ranked = ListenPredictor.predict(
            feeds = feeds,
            episodesByFeed = episodesByFeed,
            usageByFeed = usageByFeed,
            dismissedMediaIds = dismissed,
            weights = weights,
            now = now,
            zone = zone,
            maxResults = maxResults,
            unstartedOnly = unstartedOnly,
            dayAheadTimeSlot = dayAheadTimeSlot,
            cachedOrActiveOnly = cachedOrActiveOnly,
        )
        return hydratePredictionSummaries(ranked)
    }

    /**
     * Hydrates real `summary` strings for the final <= [maxResults] ranked predictions via indexed
     * PK lookups (~<1 ms for 40 rows) so opening an episode from `For You` has its summary on Frame 0
     * and never poisons `PodsStateCache` with empty summaries.
     */
    private fun hydratePredictionSummaries(preds: List<PredictedEpisode>): List<PredictedEpisode> {
        if (preds.isEmpty()) return preds
        val d = rdb()
        return preds.map { p ->
            if (p.episode.summary.isNotEmpty()) return@map p
            val summary = d.rawQuery(
                "SELECT summary FROM episodes WHERE feed_id = ? AND id = ? LIMIT 1",
                arrayOf(p.episode.feedId, p.episode.id),
            ).use { c -> if (c.moveToFirst()) c.getString(0).orEmpty() else "" }
            if (summary.isEmpty()) p else p.copy(episode = p.episode.copy(summary = summary))
        }
    }

    companion object {
        const val TABLE_STARS = "stars"
        const val TABLE_FEEDS = "feeds"
        const val TABLE_EPISODES = "episodes"
        const val TABLE_FEED_PREFS = "feed_prefs"
        const val TABLE_SHOW_DEFAULTS = "show_defaults"
        const val TABLE_PROGRESS = "progress"
        const val TABLE_USAGE = "usage"
        const val TABLE_PREDICTOR = "predictor"
        const val TABLE_DOWNLOAD_PROGRESS = "download_progress"
        const val TABLE_QUEUE = "queue_entries"

        internal fun formatQueueSortKey(index: Int): String =
            String.format(Locale.US, "%012d", index.coerceAtLeast(0))
        private const val SEARCH_EPISODE_LIMIT = 300
        private val SE_COMBINED = Regex("^s(\\d{1,3})e(\\d{1,4})$", RegexOption.IGNORE_CASE)
        private val SE_SEASON = Regex("^(?:s|season)(\\d{1,3})$", RegexOption.IGNORE_CASE)
        private val SE_EPISODE = Regex("^(?:e|ep|#)(\\d{1,4})$", RegexOption.IGNORE_CASE)

        internal fun parseSeasonEpisodeQuery(raw: String): Triple<Int?, Int?, String> {
            var season: Int? = null
            var episode: Int? = null
            val rest = mutableListOf<String>()
            for (tok in raw.trim().split(Regex("\\s+"))) {
                if (tok.isEmpty()) continue
                val comb = SE_COMBINED.matchEntire(tok)
                if (comb != null) {
                    season = comb.groupValues[1].toIntOrNull()
                    episode = comb.groupValues[2].toIntOrNull()
                    continue
                }
                val sMatch = SE_SEASON.matchEntire(tok)
                if (sMatch != null && season == null) {
                    season = sMatch.groupValues[1].toIntOrNull()
                    continue
                }
                val eMatch = SE_EPISODE.matchEntire(tok)
                if (eMatch != null && episode == null) {
                    episode = eMatch.groupValues[1].toIntOrNull()
                    continue
                }
                rest += tok
            }
            return Triple(season, episode, rest.joinToString(" "))
        }

        internal fun buildFtsQuery(raw: String): String {
            val tokens = raw.trim()
                .replace(Regex("[^\\p{L}\\p{N}\\s]+"), " ")
                .trim()
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
            return tokens.joinToString(" ") { "$it*" }
        }

        internal fun doubleArrayToJson(arr: DoubleArray): String {
            val ja = JSONArray()
            for (v in arr) ja.put(Math.round(v * 1000.0) / 1000.0)
            return ja.toString()
        }

        internal fun jsonToDoubleArray(raw: String?): DoubleArray {
            if (raw.isNullOrBlank()) return DoubleArray(Suggest.BUCKETS)
            return runCatching {
                val ja = JSONArray(raw)
                DoubleArray(Suggest.BUCKETS) { i -> if (i < ja.length()) ja.optDouble(i, 0.0) else 0.0 }
            }.getOrElse { DoubleArray(Suggest.BUCKETS) }
        }

        internal fun chaptersToJson(chapters: List<Chapter>): String {
            val ja = JSONArray()
            for (ch in chapters) {
                ja.put(
                    JSONObject()
                        .put("title", ch.title)
                        .put("startMs", ch.startMs)
                        .put("endMs", ch.endMs)
                        .apply { if (ch.url != null) put("url", ch.url) },
                )
            }
            return ja.toString()
        }

        internal fun filterTransientErrorFeedIds(errorsByFeedId: Map<String, String>): List<String> =
            errorsByFeedId.entries
                .filter { (_, err) -> RefreshErrorClassifier.isTransientConnectivityError(err) }
                .map { (id, _) -> id }

        internal fun jsonToChapters(raw: String): List<Chapter> = runCatching {
            val ja = JSONArray(raw)
            (0 until ja.length()).mapNotNull { i ->
                val o = ja.optJSONObject(i) ?: return@mapNotNull null
                Chapter(
                    title = o.optString("title"),
                    startMs = o.optLong("startMs"),
                    endMs = o.optLong("endMs"),
                    url = o.optString("url").takeIf { it.isNotEmpty() },
                )
            }
        }.getOrDefault(emptyList())
    }
}
