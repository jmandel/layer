package dev.mandel.layer.pods.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import dev.mandel.layer.pods.download.CachePlanner
import dev.mandel.layer.pods.model.AutoDeletePolicy
import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.model.DownloadOrigin
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.PredictedEpisode
import dev.mandel.layer.pods.model.SearchFilter
import dev.mandel.layer.pods.model.SearchResults
import dev.mandel.layer.pods.model.UserAgentMode
import dev.mandel.layer.pods.playback.AdCutPlaybackEngine
import dev.mandel.layer.pods.predict.ListenPredictor
import dev.mandel.layer.pods.refresh.RefreshPlanner
import dev.mandel.layer.pods.rss.ParsedEpisode
import dev.mandel.layer.pods.rss.ParsedFeed
import dev.mandel.layer.pods.sync.Keys
import dev.mandel.layer.pods.sync.SortKeys
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.ZoneId
import java.util.Locale

data class QueueEntryRow(
    val feedId: String,
    val episodeId: String,
    val sortKey: String,
    val title: String,
    val podcast: String,
) {
    val queueId: String get() = Keys.queueId(feedId, episodeId)
}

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
)

/**
 * Local-first SQLite + FTS4 repository for Pods.
 * Zero codegen; every mutation emits changed table names on [changes].
 */
class PodsRepository(private val helper: PodsDbHelper) {
    constructor(context: Context) : this(PodsDbHelper(context.applicationContext))

    private val _changes = MutableSharedFlow<Set<String>>(extraBufferCapacity = 64)
    val changes: SharedFlow<Set<String>> = _changes.asSharedFlow()

    private val lock = Any()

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
        synchronized(lock) {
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
     * Batch-upserts feed shells in a single SQLite transaction and emits a single change notification.
     * Returns the IDs of feeds that did not previously exist locally.
     */
    fun upsertFeedShellsBatch(
        inputs: List<FeedShellInput>,
        now: Long = System.currentTimeMillis(),
    ): List<String> {
        if (inputs.isEmpty()) return emptyList()
        val newlyAdded = mutableListOf<String>()
        synchronized(lock) {
            val d = db()
            d.beginTransaction()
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
    ): List<String> {
        val newEpIds = mutableListOf<String>()
        synchronized(lock) {
            val d = db()
            d.beginTransaction()
            try {
                val existingFeed = queryFeedRaw(feedId)
                val effectiveTitle = parsed.title.ifBlank { existingFeed?.title.orEmpty().ifBlank { feedUrl } }

                // Determine which episodes are genuinely new
                val existingEpIds = HashSet<String>()
                d.rawQuery("SELECT id FROM episodes WHERE feed_id = ?", arrayOf(feedId)).use { c ->
                    while (c.moveToNext()) existingEpIds.add(c.getString(0))
                }

                for (ep in parsed.episodes) {
                    val isNew = ep.id !in existingEpIds
                    if (isNew) {
                        newEpIds.add(ep.id)
                        val cv = ContentValues().apply {
                            put("feed_id", feedId)
                            put("id", ep.id)
                            put("guid", ep.guid)
                            put("media_url", ep.mediaUrl)
                            put("title", ep.title)
                            put("summary", ep.summary)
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
                    } else {
                        val cv = ContentValues().apply {
                            if (ep.guid != null) put("guid", ep.guid)
                            if (ep.mediaUrl.isNotEmpty()) put("media_url", ep.mediaUrl)
                            if (ep.title.isNotEmpty()) put("title", ep.title)
                            if (ep.summary.isNotEmpty()) put("summary", ep.summary)
                            if (ep.imageUrl.isNotEmpty()) put("image_url", ep.imageUrl)
                            if (ep.publishedAt > 0L) put("published_at", ep.publishedAt)
                            if (ep.durationMs > 0L) put("duration_ms", ep.durationMs)
                            if (ep.fileSizeBytes > 0L) put("file_size_bytes", ep.fileSizeBytes)
                            if (ep.season != null) put("season", ep.season)
                            if (ep.episodeNumber != null) put("episode_number", ep.episodeNumber)
                            if (ep.chapters.isNotEmpty()) put("chapters_json", chaptersToJson(ep.chapters))
                        }
                        if (cv.size() > 0) {
                            d.update("episodes", cv, "feed_id = ? AND id = ?", arrayOf(feedId, ep.id))
                        }
                    }
                    upsertFtsLocked(d, feedId, ep.id, ep.title, ep.summary, effectiveTitle)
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
                    if (existingFeed == null) put("added_at", now)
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

    /** Record HTTP 304 Not Modified or error without rewriting episodes; advances backoff ladder. */
    fun recordFeedRefreshMiss(
        feedId: String,
        error: String?,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ) {
        synchronized(lock) {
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

    fun setFeedArchived(feedId: String, archived: Boolean) {
        synchronized(lock) {
            val cv = ContentValues().apply { put("archived", if (archived) 1 else 0) }
            db().update("feeds", cv, "id = ?", arrayOf(feedId))
        }
        notifyTables(TABLE_FEEDS)
    }

    fun softDeleteFeed(feedId: String) {
        synchronized(lock) {
            val cv = ContentValues().apply { put("deleted", 1) }
            db().update("feeds", cv, "id = ?", arrayOf(feedId))
        }
        notifyTables(TABLE_FEEDS)
    }

    fun restoreFeed(feedId: String) {
        synchronized(lock) {
            val cv = ContentValues().apply { put("deleted", 0) }
            db().update("feeds", cv, "id = ?", arrayOf(feedId))
        }
        notifyTables(TABLE_FEEDS)
    }

    fun getFeed(feedId: String): Feed? = synchronized(lock) {
        queryFeedsLocked(where = "f.id = ? AND f.deleted = 0", args = arrayOf(feedId)).firstOrNull()
    }

    fun getAllFeeds(includeArchived: Boolean = false, includeDeleted: Boolean = false): List<Feed> =
        synchronized(lock) {
            val clauses = mutableListOf<String>()
            if (!includeDeleted) clauses.add("f.deleted = 0")
            if (!includeArchived) clauses.add("f.archived = 0")
            val where = if (clauses.isEmpty()) null else clauses.joinToString(" AND ")
            queryFeedsLocked(where, emptyArray()).sortedByDescending { it.recencyAt }
        }

    fun getArchivedFeeds(): List<Feed> = synchronized(lock) {
        queryFeedsLocked(where = "f.deleted = 0 AND f.archived = 1", args = emptyArray())
            .sortedByDescending { it.recencyAt }
    }

    /** IDs of active (non-deleted, non-archived) feeds that have never successfully fetched RSS yet. */
    fun getUnfetchedFeedIds(): List<String> = synchronized(lock) {
        val out = mutableListOf<String>()
        rdb().rawQuery(
            "SELECT id FROM feeds WHERE deleted = 0 AND archived = 0 AND last_refresh_at = 0 ORDER BY LOWER(title) ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) out += c.getString(0)
        }
        out
    }

    /** True when the feed has at least one playable RSS-populated episode (`media_url != ''`). */
    fun hasPlayableEpisodes(feedId: String): Boolean = synchronized(lock) {
        rdb().rawQuery(
            "SELECT 1 FROM episodes WHERE feed_id = ? AND media_url != '' LIMIT 1",
            arrayOf(feedId),
        ).use { it.moveToFirst() }
    }

    fun getFeedScheduleInputs(): List<RefreshPlanner.FeedScheduleInput> = synchronized(lock) {
        val out = mutableListOf<RefreshPlanner.FeedScheduleInput>()
        val sql = """
            SELECT f.id, f.archived, f.last_refresh_at, f.next_check_at, f.consecutive_misses,
                   f.median_gap_hours, f.pub_hist_json,
                   COALESCE((SELECT MAX(e.published_at) FROM episodes e WHERE e.feed_id = f.id), 0),
                   COALESCE(p.pinned_exact_wake, 0)
            FROM feeds f
            LEFT JOIN feed_prefs p ON p.feed_id = f.id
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
                )
            }
        }
        out
    }

    private fun queryScheduleInputLocked(d: SQLiteDatabase, feedId: String): RefreshPlanner.FeedScheduleInput? {
        val sql = """
            SELECT f.id, f.archived, f.last_refresh_at, f.next_check_at, f.consecutive_misses,
                   f.median_gap_hours, f.pub_hist_json,
                   COALESCE((SELECT MAX(e.published_at) FROM episodes e WHERE e.feed_id = f.id), 0),
                   COALESCE(p.pinned_exact_wake, 0)
            FROM feeds f
            LEFT JOIN feed_prefs p ON p.feed_id = f.id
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
            )
        }
    }

    private fun queryFeedRaw(feedId: String): Feed? {
        return queryFeedsLocked("f.id = ?", arrayOf(feedId)).firstOrNull()
    }

    private fun queryFeedsLocked(where: String?, args: Array<String>): List<Feed> {
        val whereClause = if (where != null) "WHERE $where" else ""
        val sql = """
            SELECT
                f.id, f.url, f.title, f.author, f.description, f.image_url,
                f.archived, f.last_refresh_at, f.etag, f.last_modified,
                f.next_check_at, f.consecutive_misses, f.median_gap_hours, f.cadence_summary,
                f.last_listen_at, f.last_error,
                COALESCE((SELECT MAX(e.published_at) FROM episodes e WHERE e.feed_id = f.id AND e.media_url != ''), 0) AS newest_rel,
                COALESCE((
                    SELECT COUNT(*) FROM episodes e
                    WHERE e.feed_id = f.id AND e.media_url != '' AND e.played = 0 AND (
                        e.position_ms > 10000
                        OR EXISTS (SELECT 1 FROM queue_entries q WHERE q.feed_id = e.feed_id AND q.ep_id = e.id)
                        OR e.published_at > MAX(
                            COALESCE((SELECT MAX(p.published_at) FROM episodes p WHERE p.feed_id = f.id AND p.played = 1), 0),
                            CASE WHEN f.added_at > 0 AND NOT EXISTS (SELECT 1 FROM episodes p2 WHERE p2.feed_id = f.id AND p2.played = 1)
                                 THEN f.added_at - 604800000 ELSE 0 END
                        )
                    )
                ), 0) AS unplayed_cnt,
                COALESCE((SELECT COUNT(*) FROM episodes e WHERE e.feed_id = f.id AND e.media_url != ''), 0) AS ep_cnt,
                (SELECT e.title FROM episodes e WHERE e.feed_id = f.id AND e.media_url != '' ORDER BY e.published_at DESC LIMIT 1) AS latest_title,
                COALESCE((SELECT e.published_at FROM episodes e WHERE e.feed_id = f.id AND e.media_url != '' ORDER BY e.published_at DESC LIMIT 1), 0) AS latest_pub,
                (SELECT e.title FROM episodes e WHERE e.feed_id = f.id AND e.media_url != '' AND e.played = 0 AND e.position_ms > 10000 ORDER BY e.played_at DESC LIMIT 1) AS prog_title,
                (SELECT CASE WHEN (CASE WHEN e.programme_duration_ms > 0 THEN e.programme_duration_ms ELSE e.duration_ms END) > 0
                             THEN CAST(e.position_ms AS REAL) / (CASE WHEN e.programme_duration_ms > 0 THEN e.programme_duration_ms ELSE e.duration_ms END)
                             ELSE NULL END
                 FROM episodes e WHERE e.feed_id = f.id AND e.media_url != '' AND e.played = 0 AND e.position_ms > 10000 ORDER BY e.played_at DESC LIMIT 1) AS prog_frac
            FROM feeds f
            $whereClause
        """.trimIndent()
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
    // Feed Prefs
    // -------------------------------------------------------------------------

    fun getFeedPrefs(feedId: String): FeedPrefs = synchronized(lock) {
        rdb().rawQuery(
            "SELECT auto_download, keep_count, auto_delete_policy, remove_ads, user_agent, pinned_exact_wake FROM feed_prefs WHERE feed_id = ?",
            arrayOf(feedId),
        ).use { c ->
            if (!c.moveToNext()) return FeedPrefs(feedId = feedId)
            FeedPrefs(
                feedId = feedId,
                autoDownload = c.getInt(0) != 0,
                keepCount = c.getInt(1).coerceAtLeast(1),
                autoDeletePolicy = AutoDeletePolicy.fromWire(c.getString(2)),
                removeAds = c.getInt(3) != 0,
                userAgent = UserAgentMode.fromWire(c.getString(4)),
                pinnedExactWake = c.getInt(5) != 0,
            )
        }
    }

    fun getAllFeedPrefs(): Map<String, FeedPrefs> = synchronized(lock) {
        val out = mutableMapOf<String, FeedPrefs>()
        rdb().rawQuery(
            "SELECT feed_id, auto_download, keep_count, auto_delete_policy, remove_ads, user_agent, pinned_exact_wake FROM feed_prefs",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val fid = c.getString(0)
                out[fid] = FeedPrefs(
                    feedId = fid,
                    autoDownload = c.getInt(1) != 0,
                    keepCount = c.getInt(2).coerceAtLeast(1),
                    autoDeletePolicy = AutoDeletePolicy.fromWire(c.getString(3)),
                    removeAds = c.getInt(4) != 0,
                    userAgent = UserAgentMode.fromWire(c.getString(5)),
                    pinnedExactWake = c.getInt(6) != 0,
                )
            }
        }
        out
    }

    fun upsertFeedPrefs(prefs: FeedPrefs, now: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val cv = ContentValues().apply {
                put("feed_id", prefs.feedId)
                put("auto_download", if (prefs.autoDownload) 1 else 0)
                put("keep_count", prefs.keepCount.coerceAtLeast(1))
                put("auto_delete_policy", prefs.autoDeletePolicy.wire)
                put("remove_ads", if (prefs.removeAds) 1 else 0)
                put("user_agent", prefs.userAgent.wire)
                put("pinned_exact_wake", if (prefs.pinnedExactWake) 1 else 0)
                put("updated_at", now)
            }
            db().insertWithOnConflict("feed_prefs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
        notifyTables(TABLE_FEED_PREFS)
    }

    // -------------------------------------------------------------------------
    // Episodes
    // -------------------------------------------------------------------------

    fun getEpisode(feedId: String, episodeId: String): Episode? = synchronized(lock) {
        queryEpisodesLocked(
            where = "e.feed_id = ? AND e.id = ?",
            args = arrayOf(feedId, episodeId),
            orderBy = null,
            limit = 1,
        ).firstOrNull()
    }

    fun getEpisodeByMediaId(mediaId: String): Episode? {
        val (feedId, epId) = Keys.parseQueueId(mediaId) ?: return null
        return getEpisode(feedId, epId)
    }

    /** Resolves an episode from either composite `mediaId` (`"$feedId.$id"`) or raw `episode.id`. */
    fun findEpisodeByIdOrMediaId(idOrMediaId: String): Episode? {
        getEpisodeByMediaId(idOrMediaId)?.let { return it }
        return synchronized(lock) {
            queryEpisodesLocked(
                where = "e.id = ?",
                args = arrayOf(idOrMediaId),
                orderBy = "e.published_at DESC",
                limit = 1,
            ).firstOrNull()
        }
    }

    fun getEpisodesForFeed(feedId: String, limit: Int = 500, offset: Int = 0): List<Episode> =
        synchronized(lock) {
            queryEpisodesLocked(
                where = "e.feed_id = ? AND e.media_url != ''",
                args = arrayOf(feedId),
                orderBy = "e.published_at DESC, e.id DESC",
                limit = limit,
                offset = offset,
            )
        }

    fun getRecentEpisodes(limit: Int = 100, offset: Int = 0): List<Episode> = synchronized(lock) {
        queryEpisodesLocked(
            where = "f.deleted = 0 AND f.archived = 0 AND e.media_url != ''",
            args = emptyArray(),
            orderBy = "e.published_at DESC",
            limit = limit,
            offset = offset,
        )
    }

    fun getInProgressEpisodes(limit: Int = 20): List<Episode> = synchronized(lock) {
        queryEpisodesLocked(
            where = "f.deleted = 0 AND f.archived = 0 AND e.media_url != '' AND e.played = 0 AND e.position_ms > 10000",
            args = emptyArray(),
            orderBy = "e.played_at DESC, e.published_at DESC",
            limit = limit,
        )
    }

    fun getLatestUnplayedByFeed(): Map<String, Episode> = synchronized(lock) {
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
        out
    }

    fun getTouchedEpisodesForFeed(feedId: String): List<Episode> = synchronized(lock) {
        queryEpisodesLocked(
            where = "e.feed_id = ? AND (e.played = 1 OR e.position_ms > 0 OR e.played_at > 0)",
            args = arrayOf(feedId),
            orderBy = "e.played_at DESC",
            limit = 2000,
        )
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
        synchronized(lock) {
            val d = db()
            d.beginTransaction()
            try {
                val showTitle = d.rawQuery("SELECT title FROM feeds WHERE id = ?", arrayOf(feedId)).use {
                    if (it.moveToFirst()) it.getString(0) else ""
                }
                val existingMeta = HashMap<String, Pair<String, Long>>()
                d.rawQuery(
                    "SELECT id, title, published_at FROM episodes WHERE feed_id = ?",
                    arrayOf(feedId),
                ).use { c ->
                    while (c.moveToNext()) {
                        existingMeta[c.getString(0)] = c.getString(1) to c.getLong(2)
                    }
                }
                var maxPlayedAt = 0L
                for (u in updates) {
                    val existing = existingMeta[u.episodeId]
                    if (existing != null) {
                        val (curTitle, curPub) = existing
                        val cv = ContentValues().apply {
                            put("position_ms", u.positionMs.coerceAtLeast(0L))
                            put("played", if (u.played) 1 else 0)
                            if (u.playedAt > 0L) put("played_at", u.playedAt)
                            if (u.played) put("completed_at", if (u.playedAt > 0L) u.playedAt else System.currentTimeMillis())
                            if (u.programmeDurationMs > 0L) put("programme_duration_ms", u.programmeDurationMs)
                            if (!u.title.isNullOrBlank() && (curTitle.isBlank() || curTitle == "Archived episode")) {
                                put("title", u.title)
                            }
                            if (u.publishedAt > 0L && curPub == 0L) put("published_at", u.publishedAt)
                        }
                        d.update("episodes", cv, "feed_id = ? AND id = ?", arrayOf(feedId, u.episodeId))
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
                        existingMeta[u.episodeId] = resolvedTitle to u.publishedAt
                        if (!u.title.isNullOrBlank()) {
                            upsertFtsLocked(d, feedId, u.episodeId, resolvedTitle, "", showTitle)
                        }
                    }
                    if (u.playedAt > maxPlayedAt) maxPlayedAt = u.playedAt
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
        synchronized(lock) {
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
        notifyTables(TABLE_EPISODES, TABLE_FEEDS)
    }

    fun markEpisodesPlayed(
        episodes: List<Pair<String, String>>,
        played: Boolean,
        now: Long = System.currentTimeMillis(),
    ) {
        if (episodes.isEmpty()) return
        synchronized(lock) {
            val d = db()
            d.beginTransaction()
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

    fun updateDownloadState(
        feedId: String,
        episodeId: String,
        state: DownloadState,
        localPath: String? = null,
        progress: Float = 0f,
        fileSizeBytes: Long? = null,
        origin: DownloadOrigin? = null,
    ) {
        synchronized(lock) {
            val cv = ContentValues().apply {
                put("download_state", state.code)
                put("download_progress", progress.coerceIn(0f, 1f))
                if (state == DownloadState.NONE) {
                    putNull("local_path")
                    put("download_origin", DownloadOrigin.NONE.wire)
                } else {
                    if (localPath != null) put("local_path", localPath)
                    if (origin != null) put("download_origin", origin.wire)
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

    /** Promotes an AUTO_CACHE download to MANUAL so the predictive cache manager will never evict it. */
    fun pinDownload(feedId: String, episodeId: String): Boolean {
        val updated = synchronized(lock) {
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

    fun getCacheUsageSummary(): CacheUsageSummary = synchronized(lock) {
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
        CacheUsageSummary(
            autoUsedBytes = autoBytes,
            autoCount = autoCount,
            manualUsedBytes = manualBytes,
            manualCount = manualCount,
            manualMediaIds = manualIds,
        )
    }

    fun getAutoCachedEntries(): List<CachePlanner.CachedEntry> = synchronized(lock) {
        val out = mutableListOf<CachePlanner.CachedEntry>()
        rdb().rawQuery(
            """
            SELECT e.feed_id, e.id, e.local_path, e.file_size_bytes, e.played,
                   CASE WHEN f.id IS NOT NULL AND f.deleted = 0 AND f.archived = 0 THEN 1 ELSE 0 END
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
                )
            }
        }
        out
    }

    fun updateAdCutInfo(
        feedId: String,
        episodeId: String,
        adCutCount: Int,
        adCutTotalMs: Long,
        programmeDurationMs: Long,
        editMapJson: String?,
    ) {
        synchronized(lock) {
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

    fun getEditMapJson(feedId: String, episodeId: String): String? = synchronized(lock) {
        rdb().rawQuery(
            "SELECT edit_map_json FROM episodes WHERE feed_id = ? AND id = ?",
            arrayOf(feedId, episodeId),
        ).use { if (it.moveToFirst()) it.getString(0) else null }
    }

    fun getChapters(feedId: String, episodeId: String): List<Chapter> = synchronized(lock) {
        val raw = rdb().rawQuery(
            "SELECT chapters_json FROM episodes WHERE feed_id = ? AND id = ?",
            arrayOf(feedId, episodeId),
        ).use { if (it.moveToFirst()) it.getString(0) else null }
        if (raw.isNullOrBlank()) return emptyList()
        jsonToChapters(raw)
    }

    fun saveChapters(feedId: String, episodeId: String, chapters: List<Chapter>) {
        if (chapters.isEmpty()) return
        synchronized(lock) {
            val cv = ContentValues().apply { put("chapters_json", chaptersToJson(chapters)) }
            db().update("episodes", cv, "feed_id = ? AND id = ?", arrayOf(feedId, episodeId))
        }
        notifyTables(TABLE_EPISODES)
    }

    fun estimateDownloadBytes(episodes: List<Pair<String, String>>): Long = synchronized(lock) {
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
        total
    }

    /**
     * Deletes downloaded files eligible under each show's `AutoDeletePolicy` (IMMEDIATE, AFTER_24H, NEVER)
     * plus trims downloads beyond `keepCount` for shows with `autoDownload` enabled.
     */
    fun sweepAutoDeleteDownloads(now: Long = System.currentTimeMillis()): Int {
        val toDelete = mutableListOf<Triple<String, String, String>>() // feedId, epId, localPath
        synchronized(lock) {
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
                    val path = c.getString(2) ?: continue
                    val played = c.getInt(3) != 0
                    val completedAt = c.getLong(4).takeIf { it > 0L } ?: c.getLong(5)
                    if (!played) continue
                    val policy = prefs[feedId]?.autoDeletePolicy ?: AutoDeletePolicy.AFTER_24H
                    val eligible = when (policy) {
                        AutoDeletePolicy.IMMEDIATE -> true
                        AutoDeletePolicy.AFTER_24H -> completedAt > 0L && now - completedAt >= 24 * 3_600_000L
                        AutoDeletePolicy.NEVER -> false
                    }
                    if (eligible) toDelete += Triple(feedId, epId, path)
                }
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
        limit: Int = 200,
        offset: Int = 0,
    ): List<Episode> {
        val whereClause = if (where != null) "WHERE $where" else ""
        val orderClause = if (orderBy != null) "ORDER BY $orderBy" else ""
        val queueRank = getQueueRankMapLocked()
        val sql = """
            SELECT
                e.id, e.feed_id, e.guid, e.media_url, e.title, COALESCE(f.title, ''),
                e.summary, CASE WHEN e.image_url != '' THEN e.image_url ELSE COALESCE(f.image_url, '') END,
                e.published_at, e.duration_ms, e.programme_duration_ms,
                e.position_ms, e.played, e.played_at, e.file_size_bytes,
                e.download_state, e.local_path, e.download_progress,
                e.ad_cut_count, e.ad_cut_total_ms, e.download_origin,
                e.season, e.episode_number
            FROM episodes e
            LEFT JOIN feeds f ON f.id = e.feed_id
            $whereClause
            $orderClause
            LIMIT $limit OFFSET $offset
        """.trimIndent()
        val out = mutableListOf<Episode>()
        rdb().rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                out += cursorToEpisode(c, queueRank)
            }
        }
        return out
    }

    private fun cursorToEpisode(c: Cursor, queueRank: Map<String, Int>): Episode {
        val id = c.getString(0)
        val feedId = c.getString(1)
        val qIdx = queueRank[Keys.queueId(feedId, id)] ?: -1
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
            fileSizeBytes = c.getLong(14),
            downloadState = dlState,
            downloadOrigin = dlOrigin,
            localPath = c.getString(16),
            downloadProgress = c.getFloat(17),
            adCutCount = c.getInt(18),
            adCutTotalMs = c.getLong(19),
            inQueue = qIdx >= 0,
            queueIndex = qIdx,
            season = if (c.isNull(21)) null else c.getInt(21),
            episodeNumber = if (c.isNull(22)) null else c.getInt(22),
        )
    }

    // -------------------------------------------------------------------------
    // FTS4 Search + Filter Chips
    // -------------------------------------------------------------------------

    fun search(query: String, filters: Set<SearchFilter>): SearchResults = synchronized(lock) {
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
                    orderBy = "e.played_at DESC, e.published_at DESC",
                    limit = 100,
                )
            }
        } else {
            val ftsQuery = buildFtsQuery(trimmed)
            if (ftsQuery.isEmpty()) {
                emptyList()
            } else {
                val queueRank = getQueueRankMapLocked()
                val filterSql = whereParts.joinToString(" AND ")
                val sql = """
                    SELECT
                        e.id, e.feed_id, e.guid, e.media_url, e.title, COALESCE(f.title, ''),
                        e.summary, CASE WHEN e.image_url != '' THEN e.image_url ELSE COALESCE(f.image_url, '') END,
                        e.published_at, e.duration_ms, e.programme_duration_ms,
                        e.position_ms, e.played, e.played_at, e.file_size_bytes,
                        e.download_state, e.local_path, e.download_progress,
                        e.ad_cut_count, e.ad_cut_total_ms, e.download_origin,
                        e.season, e.episode_number
                    FROM episodes_fts fts
                    JOIN episodes e ON e.feed_id = fts.feed_id AND e.id = fts.ep_id
                    LEFT JOIN feeds f ON f.id = e.feed_id
                    WHERE episodes_fts MATCH ? AND $filterSql
                    ORDER BY e.published_at DESC
                    LIMIT 80
                """.trimIndent()
                val out = mutableListOf<Episode>()
                runCatching {
                    rdb().rawQuery(sql, arrayOf(ftsQuery) + args).use { c ->
                        while (c.moveToNext()) out += cursorToEpisode(c, queueRank)
                    }
                }
                out
            }
        }

        SearchResults(
            query = query,
            activeFilters = filters,
            feeds = matchingFeeds,
            episodes = matchingEpisodes,
        )
    }

    private fun upsertFtsLocked(
        d: SQLiteDatabase,
        feedId: String,
        epId: String,
        title: String,
        summary: String,
        showTitle: String,
    ) {
        d.delete("episodes_fts", "feed_id = ? AND ep_id = ?", arrayOf(feedId, epId))
        val cv = ContentValues().apply {
            put("feed_id", feedId)
            put("ep_id", epId)
            put("title", title)
            put("summary", summary)
            put("show_title", showTitle)
        }
        d.insert("episodes_fts", null, cv)
    }

    // -------------------------------------------------------------------------
    // Queue
    // -------------------------------------------------------------------------

    fun getQueueEntries(): List<QueueEntryRow> = synchronized(lock) {
        val out = mutableListOf<QueueEntryRow>()
        rdb().rawQuery(
            "SELECT feed_id, ep_id, sort_key, title, podcast FROM queue_entries ORDER BY sort_key ASC, feed_id ASC, ep_id ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out += QueueEntryRow(
                    feedId = c.getString(0),
                    episodeId = c.getString(1),
                    sortKey = c.getString(2),
                    title = c.getString(3),
                    podcast = c.getString(4),
                )
            }
        }
        out
    }

    fun getQueue(): List<Episode> = synchronized(lock) {
        val entries = getQueueEntries()
        if (entries.isEmpty()) return emptyList()
        val out = mutableListOf<Episode>()
        entries.forEachIndexed { idx, row ->
            val ep = getEpisode(row.feedId, row.episodeId)
            if (ep != null) {
                out += ep.copy(inQueue = true, queueIndex = idx)
            } else {
                // Pending queue entry whose RSS hasn't loaded yet
                out += Episode(
                    id = row.episodeId,
                    feedId = row.feedId,
                    mediaUrl = "",
                    title = row.title.ifBlank { "Queued episode" },
                    showTitle = row.podcast,
                    inQueue = true,
                    queueIndex = idx,
                )
            }
        }
        out
    }

    fun addToQueue(episodes: List<Pair<String, String>>, playNext: Boolean = false) {
        if (episodes.isEmpty()) return
        synchronized(lock) {
            val d = db()
            val current = getQueueEntries()
            val existingIds = current.map { it.queueId }.toHashSet()
            val toAdd = episodes.filter { Keys.queueId(it.first, it.second) !in existingIds }
            if (toAdd.isEmpty()) return

            val keys = if (playNext) {
                val firstKey = current.firstOrNull()?.sortKey
                SortKeys.spread(null, firstKey, toAdd.size)
            } else {
                val lastKey = current.lastOrNull()?.sortKey
                SortKeys.spread(lastKey, null, toAdd.size)
            }

            d.beginTransaction()
            try {
                toAdd.forEachIndexed { idx, (feedId, epId) ->
                    val ep = getEpisode(feedId, epId)
                    val cv = ContentValues().apply {
                        put("feed_id", feedId)
                        put("ep_id", epId)
                        put("sort_key", keys[idx])
                        put("title", ep?.title.orEmpty())
                        put("podcast", ep?.showTitle.orEmpty())
                    }
                    d.insertWithOnConflict("queue_entries", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        notifyTables(TABLE_QUEUE)
    }

    fun removeFromQueue(feedId: String, episodeId: String) {
        synchronized(lock) {
            db().delete("queue_entries", "feed_id = ? AND ep_id = ?", arrayOf(feedId, episodeId))
        }
        notifyTables(TABLE_QUEUE)
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        synchronized(lock) {
            val entries = getQueueEntries().toMutableList()
            if (fromIndex !in entries.indices || toIndex !in entries.indices || fromIndex == toIndex) return
            val item = entries.removeAt(fromIndex)
            entries.add(toIndex, item)
            val prevKey = entries.getOrNull(toIndex - 1)?.sortKey
            val nextKey = entries.getOrNull(toIndex + 1)?.sortKey
            val newKey = if (prevKey != null && nextKey != null && prevKey >= nextKey) {
                // Rebalance cleanly if keys collided
                val fresh = SortKeys.spread(null, null, entries.size)
                val d = db()
                d.beginTransaction()
                try {
                    entries.forEachIndexed { idx, row ->
                        val cv = ContentValues().apply { put("sort_key", fresh[idx]) }
                        d.update("queue_entries", cv, "feed_id = ? AND ep_id = ?", arrayOf(row.feedId, row.episodeId))
                    }
                    d.setTransactionSuccessful()
                } finally {
                    d.endTransaction()
                }
                null
            } else {
                SortKeys.between(prevKey, nextKey)
            }
            if (newKey != null) {
                val cv = ContentValues().apply { put("sort_key", newKey) }
                db().update("queue_entries", cv, "feed_id = ? AND ep_id = ?", arrayOf(item.feedId, item.episodeId))
            }
        }
        notifyTables(TABLE_QUEUE)
    }

    fun clearQueue() {
        synchronized(lock) {
            db().delete("queue_entries", null, null)
        }
        notifyTables(TABLE_QUEUE)
    }

    fun replaceQueueFromSync(entries: List<QueueEntryRow>) {
        synchronized(lock) {
            val d = db()
            d.beginTransaction()
            try {
                d.delete("queue_entries", null, null)
                for (row in entries) {
                    val cv = ContentValues().apply {
                        put("feed_id", row.feedId)
                        put("ep_id", row.episodeId)
                        put("sort_key", row.sortKey)
                        put("title", row.title)
                        put("podcast", row.podcast)
                    }
                    d.insertWithOnConflict("queue_entries", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        notifyTables(TABLE_QUEUE)
    }

    private fun getQueueRankMapLocked(): Map<String, Int> {
        val out = HashMap<String, Int>()
        var idx = 0
        rdb().rawQuery(
            "SELECT feed_id, ep_id FROM queue_entries ORDER BY sort_key ASC, feed_id ASC, ep_id ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out[Keys.queueId(c.getString(0), c.getString(1))] = idx++
            }
        }
        return out
    }

    // -------------------------------------------------------------------------
    // Usage (`Suggest` 168-bucket)
    // -------------------------------------------------------------------------

    fun getAllUsageByFeed(): Map<String, List<UsageRecord>> = synchronized(lock) {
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
        out
    }

    fun recordListenUsage(
        feedId: String,
        deviceTag: String,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): UsageRecord {
        val updated = synchronized(lock) {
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
        synchronized(lock) { upsertUsageLocked(record) }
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

    fun loadPredictorWeights(): ListenPredictor.PredictorWeights = synchronized(lock) {
        val map = HashMap<String, Double>()
        rdb().rawQuery("SELECT feature, weight FROM predictor_weights", null).use { c ->
            while (c.moveToNext()) {
                map[c.getString(0)] = c.getDouble(1)
            }
        }
        ListenPredictor.PredictorWeights.fromMap(map)
    }

    fun savePredictorWeights(
        weights: ListenPredictor.PredictorWeights,
        now: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            val d = db()
            d.beginTransaction()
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

    fun getDismissedMediaIds(): Set<String> = synchronized(lock) {
        val out = HashSet<String>()
        rdb().rawQuery("SELECT feed_id, ep_id FROM predictor_dismissals", null).use { c ->
            while (c.moveToNext()) {
                out += Keys.queueId(c.getString(0), c.getString(1))
            }
        }
        out
    }

    fun recordDismissal(feedId: String, episodeId: String, now: Long = System.currentTimeMillis()) {
        synchronized(lock) {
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
        val deleted = synchronized(lock) {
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
     * Compact episode loader omitting large `summary` text so prediction stays fast even on huge archives.
     */
    private fun getCompactEpisodesByActiveFeedsLocked(): Map<String, List<Episode>> {
        val queueRank = getQueueRankMapLocked()
        val out = HashMap<String, MutableList<Episode>>()
        val sql = """
            SELECT
                e.id, e.feed_id, e.guid, e.media_url, e.title, COALESCE(f.title, ''),
                '', CASE WHEN e.image_url != '' THEN e.image_url ELSE COALESCE(f.image_url, '') END,
                e.published_at, e.duration_ms, e.programme_duration_ms,
                e.position_ms, e.played, e.played_at, e.file_size_bytes,
                e.download_state, e.local_path, e.download_progress,
                e.ad_cut_count, e.ad_cut_total_ms, e.download_origin,
                e.season, e.episode_number
            FROM episodes e
            INNER JOIN feeds f ON f.id = e.feed_id
            WHERE f.deleted = 0 AND f.archived = 0
            ORDER BY e.feed_id ASC, e.published_at DESC
        """.trimIndent()
        rdb().rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                val ep = cursorToEpisode(c, queueRank)
                out.getOrPut(ep.feedId) { mutableListOf() }.add(ep)
            }
        }
        return out
    }

    private fun getCompactEpisodesForActiveFeed(feedId: String): List<Episode> = synchronized(lock) {
        val queueRank = getQueueRankMapLocked()
        val out = mutableListOf<Episode>()
        val sql = """
            SELECT
                e.id, e.feed_id, e.guid, e.media_url, e.title, COALESCE(f.title, ''),
                '', CASE WHEN e.image_url != '' THEN e.image_url ELSE COALESCE(f.image_url, '') END,
                e.published_at, e.duration_ms, e.programme_duration_ms,
                e.position_ms, e.played, e.played_at, e.file_size_bytes,
                e.download_state, e.local_path, e.download_progress,
                e.ad_cut_count, e.ad_cut_total_ms, e.download_origin,
                e.season, e.episode_number
            FROM episodes e
            LEFT JOIN feeds f ON f.id = e.feed_id
            WHERE e.feed_id = ?
            ORDER BY e.published_at DESC
        """.trimIndent()
        rdb().rawQuery(sql, arrayOf(feedId)).use { c ->
            while (c.moveToNext()) out += cursorToEpisode(c, queueRank)
        }
        out
    }

    fun computePredictions(
        maxResults: Int = 40,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<PredictedEpisode> {
        val feeds = getAllFeeds(includeArchived = false)
        if (feeds.isEmpty()) return emptyList()
        val episodesByFeed = synchronized(lock) { getCompactEpisodesByActiveFeedsLocked() }
        val usageByFeed = getAllUsageByFeed()
        val dismissed = getDismissedMediaIds()
        val weights = loadPredictorWeights()
        return ListenPredictor.predict(
            feeds = feeds,
            episodesByFeed = episodesByFeed,
            usageByFeed = usageByFeed,
            dismissedMediaIds = dismissed,
            weights = weights,
            now = now,
            zone = zone,
            maxResults = maxResults,
        )
    }

    companion object {
        const val TABLE_FEEDS = "feeds"
        const val TABLE_EPISODES = "episodes"
        const val TABLE_FEED_PREFS = "feed_prefs"
        const val TABLE_QUEUE = "queue"
        const val TABLE_USAGE = "usage"
        const val TABLE_PREDICTOR = "predictor"
        const val TABLE_DOWNLOAD_PROGRESS = "download_progress"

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
