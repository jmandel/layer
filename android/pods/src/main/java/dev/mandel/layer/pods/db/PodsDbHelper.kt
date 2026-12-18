package dev.mandel.layer.pods.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Pure SQL schema and migration statements, kept separate from Android's [SQLiteOpenHelper]
 * so JVM unit tests can execute the exact v1 -> v2 migration against real SQLite.
 */
object PodsDbSchema {
    const val DB_NAME = "pods.db"
    const val DB_VERSION = 6

    val V1_STATEMENTS: List<String> = listOf(
        """
        CREATE TABLE feeds (
            id TEXT PRIMARY KEY,
            url TEXT NOT NULL UNIQUE,
            title TEXT NOT NULL,
            author TEXT NOT NULL DEFAULT '',
            description TEXT NOT NULL DEFAULT '',
            image_url TEXT NOT NULL DEFAULT '',
            archived INTEGER NOT NULL DEFAULT 0,
            deleted INTEGER NOT NULL DEFAULT 0,
            last_refresh_at INTEGER NOT NULL DEFAULT 0,
            etag TEXT,
            last_modified TEXT,
            next_check_at INTEGER NOT NULL DEFAULT 0,
            consecutive_misses INTEGER NOT NULL DEFAULT 0,
            median_gap_hours REAL NOT NULL DEFAULT 168.0,
            pub_hist_json TEXT NOT NULL DEFAULT '[]',
            cadence_summary TEXT NOT NULL DEFAULT '',
            last_listen_at INTEGER NOT NULL DEFAULT 0,
            last_error TEXT,
            added_at INTEGER NOT NULL DEFAULT 0
        )
        """.trimIndent(),
        """
        CREATE TABLE feed_prefs (
            feed_id TEXT PRIMARY KEY,
            auto_download INTEGER NOT NULL DEFAULT 0,
            keep_count INTEGER NOT NULL DEFAULT 3,
            auto_delete_policy TEXT NOT NULL DEFAULT '24h',
            remove_ads INTEGER NOT NULL DEFAULT 1,
            user_agent TEXT NOT NULL DEFAULT 'auto',
            pinned_exact_wake INTEGER NOT NULL DEFAULT 0,
            updated_at INTEGER NOT NULL DEFAULT 0
        )
        """.trimIndent(),
        """
        CREATE TABLE episodes (
            feed_id TEXT NOT NULL,
            id TEXT NOT NULL,
            guid TEXT,
            media_url TEXT NOT NULL,
            title TEXT NOT NULL,
            summary TEXT NOT NULL DEFAULT '',
            image_url TEXT NOT NULL DEFAULT '',
            published_at INTEGER NOT NULL DEFAULT 0,
            duration_ms INTEGER NOT NULL DEFAULT 0,
            programme_duration_ms INTEGER NOT NULL DEFAULT 0,
            position_ms INTEGER NOT NULL DEFAULT 0,
            played INTEGER NOT NULL DEFAULT 0,
            played_at INTEGER NOT NULL DEFAULT 0,
            completed_at INTEGER NOT NULL DEFAULT 0,
            file_size_bytes INTEGER NOT NULL DEFAULT 0,
            download_state INTEGER NOT NULL DEFAULT 0,
            local_path TEXT,
            download_progress REAL NOT NULL DEFAULT 0.0,
            ad_cut_count INTEGER NOT NULL DEFAULT 0,
            ad_cut_total_ms INTEGER NOT NULL DEFAULT 0,
            edit_map_json TEXT,
            chapters_json TEXT,
            PRIMARY KEY (feed_id, id)
        )
        """.trimIndent(),
        "CREATE INDEX idx_episodes_feed_pub ON episodes(feed_id, published_at DESC)",
        "CREATE INDEX idx_episodes_played_at ON episodes(played_at DESC)",
        "CREATE INDEX idx_episodes_download ON episodes(download_state)",
        """
        CREATE VIRTUAL TABLE episodes_fts USING fts4(
            feed_id,
            ep_id,
            title,
            summary,
            show_title,
            tokenize=unicode61
        )
        """.trimIndent(),
        """
        CREATE TABLE queue_entries (
            feed_id TEXT NOT NULL,
            ep_id TEXT NOT NULL,
            sort_key TEXT NOT NULL,
            title TEXT NOT NULL DEFAULT '',
            podcast TEXT NOT NULL DEFAULT '',
            PRIMARY KEY (feed_id, ep_id)
        )
        """.trimIndent(),
        "CREATE INDEX idx_queue_sort ON queue_entries(sort_key, feed_id, ep_id)",
        """
        CREATE TABLE usage_records (
            record_id TEXT PRIMARY KEY,
            feed_id TEXT NOT NULL,
            device_tag TEXT NOT NULL,
            last_at INTEGER NOT NULL,
            decayed_at INTEGER NOT NULL,
            hist_json TEXT NOT NULL
        )
        """.trimIndent(),
        "CREATE INDEX idx_usage_feed ON usage_records(feed_id)",
    )

    /**
     * Clean v1 -> v2 schema migration:
     * - Adds `download_origin TEXT NOT NULL DEFAULT 'MANUAL'` so every existing v1 download is
     *   preserved as MANUAL (never evicted by predictive cache).
     * - Normalizes non-downloaded rows (`download_state = 0`) to `'NONE'`.
     * - Creates `predictor_weights` and `predictor_dismissals` tables for on-device ML learning.
     */
    val MIGRATE_V1_TO_V2_STATEMENTS: List<String> = listOf(
        "ALTER TABLE episodes ADD COLUMN download_origin TEXT NOT NULL DEFAULT 'MANUAL'",
        "UPDATE episodes SET download_origin = 'NONE' WHERE download_state = 0",
        "CREATE INDEX IF NOT EXISTS idx_episodes_download_origin ON episodes(download_state, download_origin)",
        """
        CREATE TABLE IF NOT EXISTS predictor_weights (
            feature TEXT PRIMARY KEY,
            weight REAL NOT NULL,
            updated_at INTEGER NOT NULL DEFAULT 0
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS predictor_dismissals (
            feed_id TEXT NOT NULL,
            ep_id TEXT NOT NULL,
            dismissed_at INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (feed_id, ep_id)
        )
        """.trimIndent(),
    )

    val V2_CREATE_STATEMENTS: List<String> = V1_STATEMENTS + MIGRATE_V1_TO_V2_STATEMENTS

    /**
     * Clean v2 -> v3 additive migration:
     * - Adds nullable `season` and `episode_number` columns (`itunes:season` / `itunes:episode`).
     */
    val MIGRATE_V2_TO_V3_STATEMENTS: List<String> = listOf(
        "ALTER TABLE episodes ADD COLUMN season INTEGER",
        "ALTER TABLE episodes ADD COLUMN episode_number INTEGER",
    )

    val V3_CREATE_STATEMENTS: List<String> = V2_CREATE_STATEMENTS + MIGRATE_V2_TO_V3_STATEMENTS

    /**
     * Clean v3 -> v4 additive migration:
     * - Adds untruncated raw HTML show notes column (`show_notes_html`) for EpisodePage.
     */
    val MIGRATE_V3_TO_V4_STATEMENTS: List<String> = listOf(
        "ALTER TABLE episodes ADD COLUMN show_notes_html TEXT NOT NULL DEFAULT ''",
    )

    val V4_CREATE_STATEMENTS: List<String> = V3_CREATE_STATEMENTS + MIGRATE_V3_TO_V4_STATEMENTS

    /**
     * Clean v4 -> v5 additive index migration:
     * - Partial covering indexes that turn Home feed summary queries, in-progress lookups,
     *   Layer touched-episode sync, and full show episode lists from multi-second table scans
     *   into ~2 ms indexed reads on 30,000+ episode libraries.
     */
    val MIGRATE_V4_TO_V5_STATEMENTS: List<String> = listOf(
        "CREATE INDEX IF NOT EXISTS idx_episodes_feed_played_pub ON episodes(feed_id, published_at DESC) WHERE played = 1",
        "CREATE INDEX IF NOT EXISTS idx_episodes_feed_playable_pub ON episodes(feed_id, published_at DESC) WHERE media_url != ''",
        "CREATE INDEX IF NOT EXISTS idx_episodes_feed_playable_unplayed_pub ON episodes(feed_id, published_at DESC) WHERE media_url != '' AND played = 0",
        "CREATE INDEX IF NOT EXISTS idx_episodes_in_progress ON episodes(feed_id, played_at DESC, published_at) WHERE media_url != '' AND played = 0 AND position_ms > 10000",
        "CREATE INDEX IF NOT EXISTS idx_episodes_feed_touched ON episodes(feed_id, played_at DESC) WHERE played = 1 OR position_ms > 0 OR played_at > 0",
    )

    val V5_CREATE_STATEMENTS: List<String> = V4_CREATE_STATEMENTS + MIGRATE_V4_TO_V5_STATEMENTS

    /**
     * Clean v5 -> v6 additive migration:
     * - Adds `auto_refresh INTEGER NOT NULL DEFAULT 1` to `feed_prefs` so offline, archived,
     *   or completed shows can pause automatic RSS checks without losing local episodes or
     *   showing refresh errors.
     */
    val MIGRATE_V5_TO_V6_STATEMENTS: List<String> = listOf(
        "ALTER TABLE feed_prefs ADD COLUMN auto_refresh INTEGER NOT NULL DEFAULT 1",
    )

    val V6_CREATE_STATEMENTS: List<String> = V5_CREATE_STATEMENTS + MIGRATE_V5_TO_V6_STATEMENTS

    /**
     * Active (non-deleted, non-archived, auto-refreshing) feeds that have NEVER been attempted yet
     * (`last_refresh_at = 0`, `consecutive_misses = 0`, no recorded `last_error`) and are due now.
     * Dead/failing feeds with backoff are intentionally excluded so cold launch never hammers them.
     */
    const val UNFETCHED_FEEDS_SQL = """
        SELECT f.id FROM feeds f
        LEFT JOIN feed_prefs p ON p.feed_id = f.id
        WHERE f.deleted = 0
          AND f.archived = 0
          AND f.last_refresh_at = 0
          AND COALESCE(p.auto_refresh, 1) != 0
          AND f.consecutive_misses = 0
          AND (f.last_error IS NULL OR f.last_error = '')
          AND (f.next_check_at <= 0 OR f.next_check_at <= ?)
        ORDER BY LOWER(f.title) ASC
    """

    /**
     * Builds the indexed single-watermark feed summary query used by [PodsRepository].
     * Kept in [PodsDbSchema] so JVM unit tests execute the exact SQL against 32k+ rows.
     */
    fun buildFeedSummaryQuery(where: String?): String {
        val whereClause = if (where != null) "WHERE $where" else ""
        return """
            SELECT
                f.id, f.url, f.title, f.author, f.description, f.image_url,
                f.archived, f.last_refresh_at, f.etag, f.last_modified,
                f.next_check_at, f.consecutive_misses, f.median_gap_hours, f.cadence_summary,
                f.last_listen_at, f.last_error,
                COALESCE((SELECT MAX(e.published_at) FROM episodes e WHERE e.feed_id = f.id AND e.media_url != ''), 0) AS newest_rel,
                COALESCE((
                    SELECT COUNT(*) FROM episodes e
                    WHERE e.feed_id = f.id AND e.media_url != '' AND e.played = 0 AND e.published_at > f.watermark
                ), 0) + COALESCE((
                    SELECT COUNT(*) FROM episodes e
                    WHERE e.feed_id = f.id AND e.media_url != '' AND e.played = 0 AND e.position_ms > 10000 AND +e.published_at <= f.watermark
                ), 0) AS unplayed_cnt,
                COALESCE((SELECT COUNT(*) FROM episodes e WHERE e.feed_id = f.id AND e.media_url != ''), 0) AS ep_cnt,
                (SELECT e.title FROM episodes e WHERE e.feed_id = f.id AND e.media_url != '' ORDER BY e.published_at DESC LIMIT 1) AS latest_title,
                COALESCE((SELECT e.published_at FROM episodes e WHERE e.feed_id = f.id AND e.media_url != '' ORDER BY e.published_at DESC LIMIT 1), 0) AS latest_pub,
                (SELECT e.title FROM episodes e WHERE e.feed_id = f.id AND e.media_url != '' AND e.played = 0 AND e.position_ms > 10000 ORDER BY e.played_at DESC LIMIT 1) AS prog_title,
                (SELECT CASE WHEN (CASE WHEN e.programme_duration_ms > 0 THEN e.programme_duration_ms ELSE e.duration_ms END) > 0
                             THEN CAST(e.position_ms AS REAL) / (CASE WHEN e.programme_duration_ms > 0 THEN e.programme_duration_ms ELSE e.duration_ms END)
                             ELSE NULL END
                 FROM episodes e WHERE e.feed_id = f.id AND e.media_url != '' AND e.played = 0 AND e.position_ms > 10000 ORDER BY e.played_at DESC LIMIT 1) AS prog_frac
            FROM (
                SELECT
                    f.*,
                    MAX(
                        COALESCE((SELECT MAX(p.published_at) FROM episodes p WHERE p.feed_id = f.id AND p.played = 1), 0),
                        CASE WHEN f.added_at > 0 AND NOT EXISTS (SELECT 1 FROM episodes p2 WHERE p2.feed_id = f.id AND p2.played = 1)
                             THEN f.added_at - 604800000 ELSE 0 END
                    ) AS watermark
                FROM feeds f
                $whereClause
                GROUP BY f.id
            ) f
        """.trimIndent()
    }
}

class PodsDbHelper(context: Context, name: String? = DB_NAME) :
    SQLiteOpenHelper(context, name, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(false)
    }

    override fun onCreate(db: SQLiteDatabase) {
        for (sql in PodsDbSchema.V6_CREATE_STATEMENTS) {
            db.execSQL(sql)
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            for (sql in PodsDbSchema.MIGRATE_V1_TO_V2_STATEMENTS) {
                db.execSQL(sql)
            }
        }
        if (oldVersion < 3) {
            for (sql in PodsDbSchema.MIGRATE_V2_TO_V3_STATEMENTS) {
                db.execSQL(sql)
            }
        }
        if (oldVersion < 4) {
            for (sql in PodsDbSchema.MIGRATE_V3_TO_V4_STATEMENTS) {
                db.execSQL(sql)
            }
        }
        if (oldVersion < 5) {
            for (sql in PodsDbSchema.MIGRATE_V4_TO_V5_STATEMENTS) {
                db.execSQL(sql)
            }
        }
        if (oldVersion < 6) {
            for (sql in PodsDbSchema.MIGRATE_V5_TO_V6_STATEMENTS) {
                db.execSQL(sql)
            }
        }
    }

    companion object {
        const val DB_NAME = PodsDbSchema.DB_NAME
        const val DB_VERSION = PodsDbSchema.DB_VERSION
    }
}
