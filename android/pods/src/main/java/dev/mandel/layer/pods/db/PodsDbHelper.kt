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
    const val DB_VERSION = 10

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
     * Clean v6 -> v7 lossless migration:
     * - Creates `show_defaults` (single-row global defaults for the 5 inheritable settings + per-field
     *   LWW timestamps for `pods.defaults/global` Layer sync).
     * - Rebuilds `feed_prefs` so the 5 inheritable settings become nullable (`NULL` = inherit global
     *   default) and adds nullable `playback_speed` override:
     *   - Existing non-default values (e.g. Reading Rainbow `auto_refresh = 0`, `auto_delete_policy = 'never'`)
     *     are preserved verbatim as explicit custom overrides.
     *   - Existing default-matching values (`auto_refresh = 1`, `auto_download = 0`, `auto_delete_policy = '24h'`,
     *     `remove_ads = 1`) become `NULL` so those shows cleanly inherit global defaults.
     *   - Per-show-only fields (`user_agent`, `pinned_exact_wake`, `updated_at`) are preserved verbatim.
     */
    val MIGRATE_V6_TO_V7_STATEMENTS: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS show_defaults (
            id INTEGER PRIMARY KEY CHECK (id = 1),
            auto_refresh INTEGER NOT NULL DEFAULT 1,
            auto_download INTEGER NOT NULL DEFAULT 0,
            auto_download_keep INTEGER NOT NULL DEFAULT 3,
            auto_delete_policy TEXT NOT NULL DEFAULT '24h',
            remove_ads INTEGER NOT NULL DEFAULT 1,
            playback_speed REAL NOT NULL DEFAULT 1.2,
            auto_refresh_updated_at INTEGER NOT NULL DEFAULT 0,
            auto_download_updated_at INTEGER NOT NULL DEFAULT 0,
            auto_delete_policy_updated_at INTEGER NOT NULL DEFAULT 0,
            remove_ads_updated_at INTEGER NOT NULL DEFAULT 0,
            playback_speed_updated_at INTEGER NOT NULL DEFAULT 0
        )
        """.trimIndent(),
        "INSERT OR IGNORE INTO show_defaults(id) VALUES (1)",
        """
        CREATE TABLE feed_prefs_v7 (
            feed_id TEXT PRIMARY KEY,
            auto_download INTEGER,
            keep_count INTEGER,
            auto_delete_policy TEXT,
            remove_ads INTEGER,
            user_agent TEXT NOT NULL DEFAULT 'auto',
            pinned_exact_wake INTEGER NOT NULL DEFAULT 0,
            auto_refresh INTEGER,
            playback_speed REAL,
            updated_at INTEGER NOT NULL DEFAULT 0
        )
        """.trimIndent(),
        """
        INSERT INTO feed_prefs_v7 (
            feed_id, auto_download, keep_count, auto_delete_policy, remove_ads,
            user_agent, pinned_exact_wake, auto_refresh, playback_speed, updated_at
        )
        SELECT
            feed_id,
            CASE WHEN auto_download != 0 THEN 1 ELSE NULL END,
            CASE WHEN auto_download != 0 THEN CASE WHEN keep_count < 1 THEN 3 ELSE keep_count END ELSE NULL END,
            CASE WHEN auto_delete_policy IS NOT NULL AND auto_delete_policy != '' AND auto_delete_policy != '24h' THEN auto_delete_policy ELSE NULL END,
            CASE WHEN remove_ads = 0 THEN 0 ELSE NULL END,
            COALESCE(NULLIF(user_agent, ''), 'auto'),
            COALESCE(pinned_exact_wake, 0),
            CASE WHEN auto_refresh = 0 THEN 0 ELSE NULL END,
            NULL,
            COALESCE(updated_at, 0)
        FROM feed_prefs
        """.trimIndent(),
        "DROP TABLE feed_prefs",
        "ALTER TABLE feed_prefs_v7 RENAME TO feed_prefs",
    )

    val V7_CREATE_STATEMENTS: List<String> = V6_CREATE_STATEMENTS + MIGRATE_V6_TO_V7_STATEMENTS

    /**
     * Clean v7 -> v8 additive migration:
     * - Adds inheritable `auto_transcribe` on `show_defaults` (global default 0) and `feed_prefs` (nullable = inherit).
     * - Adds lean transcript discovery, transcript metadata/segments, local quotes, quote copy activity,
     *   human-readable taste profile (with per-section sync timestamps), cached AI scores (`cloud`/`local`),
     *   and nightly auto-transcribe ledger.
     * - Keeps `episodes` and `episodes_fts` completely unchanged.
     */
    val MIGRATE_V7_TO_V8_STATEMENTS: List<String> = listOf(
        "ALTER TABLE show_defaults ADD COLUMN auto_transcribe INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE show_defaults ADD COLUMN auto_transcribe_updated_at INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE feed_prefs ADD COLUMN auto_transcribe INTEGER",
        """
        CREATE TABLE IF NOT EXISTS episode_transcript_sources (
            feed_id TEXT NOT NULL,
            ep_id TEXT NOT NULL,
            url TEXT NOT NULL,
            mime TEXT NOT NULL,
            language TEXT,
            rel TEXT,
            etag TEXT,
            last_modified TEXT,
            PRIMARY KEY (feed_id, ep_id, url)
        ) WITHOUT ROWID
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS episode_transcripts (
            feed_id TEXT NOT NULL,
            ep_id TEXT NOT NULL,
            source TEXT NOT NULL,
            source_key TEXT NOT NULL,
            language TEXT,
            model_id TEXT,
            model_revision TEXT,
            media_fingerprint TEXT,
            status TEXT NOT NULL,
            timed INTEGER NOT NULL DEFAULT 1,
            duration_ms INTEGER,
            covered_ms INTEGER NOT NULL DEFAULT 0,
            coverage_json TEXT NOT NULL DEFAULT '[]',
            generation INTEGER NOT NULL DEFAULT 1,
            auto_blocked INTEGER NOT NULL DEFAULT 0,
            last_error TEXT,
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (feed_id, ep_id)
        ) WITHOUT ROWID
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS transcript_segments (
            feed_id TEXT NOT NULL,
            ep_id TEXT NOT NULL,
            generation INTEGER NOT NULL,
            sort_ms INTEGER NOT NULL,
            ordinal INTEGER NOT NULL,
            start_ms INTEGER,
            end_ms INTEGER,
            speaker TEXT,
            text TEXT NOT NULL,
            PRIMARY KEY (feed_id, ep_id, generation, sort_ms, ordinal)
        ) WITHOUT ROWID
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS episode_quotes (
            quote_id TEXT PRIMARY KEY,
            feed_id TEXT NOT NULL,
            ep_id TEXT NOT NULL,
            start_ms INTEGER,
            end_ms INTEGER,
            display_ms INTEGER,
            body TEXT NOT NULL,
            episode_title TEXT NOT NULL,
            show_title TEXT NOT NULL,
            source_key TEXT,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            deleted_at INTEGER
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_quotes_episode ON episode_quotes(feed_id, ep_id, created_at DESC)",
        """
        CREATE TABLE IF NOT EXISTS episode_quote_activity (
            feed_id TEXT NOT NULL,
            ep_id TEXT NOT NULL,
            copy_count INTEGER NOT NULL DEFAULT 0,
            last_copy_at INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (feed_id, ep_id)
        ) WITHOUT ROWID
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS taste_profile (
            id INTEGER PRIMARY KEY CHECK (id = 1),
            manual_text TEXT NOT NULL DEFAULT '',
            learned_text TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL DEFAULT 0,
            revision TEXT NOT NULL DEFAULT '',
            reset_at INTEGER NOT NULL DEFAULT 0,
            manual_updated_at INTEGER NOT NULL DEFAULT 0,
            learned_updated_at INTEGER NOT NULL DEFAULT 0,
            learned_from_revision TEXT
        )
        """.trimIndent(),
        "INSERT OR IGNORE INTO taste_profile(id) VALUES (1)",
        """
        CREATE TABLE IF NOT EXISTS episode_ai_scores (
            feed_id TEXT NOT NULL,
            ep_id TEXT NOT NULL,
            score REAL NOT NULL CHECK(score BETWEEN -1 AND 1),
            rationale TEXT NOT NULL,
            profile_revision TEXT NOT NULL,
            digest_hash TEXT NOT NULL,
            model_id TEXT NOT NULL,
            prompt_version INTEGER NOT NULL,
            scored_at INTEGER NOT NULL,
            expires_at INTEGER NOT NULL,
            source TEXT NOT NULL DEFAULT 'cloud',
            PRIMARY KEY (feed_id, ep_id)
        ) WITHOUT ROWID
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_ai_scores_expiry ON episode_ai_scores(expires_at)",
        """
        CREATE TABLE IF NOT EXISTS auto_transcribe_runs (
            night_key TEXT NOT NULL,
            feed_id TEXT NOT NULL,
            ep_id TEXT NOT NULL,
            started_at INTEGER NOT NULL,
            finished_at INTEGER,
            result TEXT,
            PRIMARY KEY (night_key, feed_id, ep_id)
        ) WITHOUT ROWID
        """.trimIndent(),
    )

    val V8_CREATE_STATEMENTS: List<String> = V7_CREATE_STATEMENTS + MIGRATE_V7_TO_V8_STATEMENTS

    /**
     * Clean v8 -> v9 schema migration:
     * - Clears any stale legacy rows from `queue_entries` (the table existed since v1 but nothing
     *   in Pods read or cleared it) so the manual Up Next queue starts clean on upgrade.
     */
    val MIGRATE_V8_TO_V9_STATEMENTS: List<String> = listOf(
        "DELETE FROM queue_entries",
    )

    val V9_CREATE_STATEMENTS: List<String> = V8_CREATE_STATEMENTS

    val MIGRATE_V9_TO_V10_STATEMENTS = listOf(
        "ALTER TABLE episodes ADD COLUMN starred INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE episodes ADD COLUMN starred_at INTEGER NOT NULL DEFAULT 0",
        "CREATE INDEX IF NOT EXISTS idx_episodes_starred ON episodes(starred_at DESC) WHERE starred = 1",
        "CREATE INDEX IF NOT EXISTS idx_episodes_star_changes ON episodes(starred_at) WHERE starred_at > 0",
    )
    val V10_CREATE_STATEMENTS = V9_CREATE_STATEMENTS + MIGRATE_V9_TO_V10_STATEMENTS

    /** Ordered manual Up Next queue joined with playable episodes from non-deleted feeds. */
    const val QUEUED_EPISODES_SQL = """
        SELECT
            e.id, e.feed_id, e.guid, e.media_url, e.title, COALESCE(f.title, ''),
            e.summary, CASE WHEN e.image_url != '' THEN e.image_url ELSE COALESCE(f.image_url, '') END,
            e.published_at, e.duration_ms, e.programme_duration_ms,
            e.position_ms, e.played, e.played_at, e.file_size_bytes,
            e.download_state, e.local_path, e.download_progress,
            e.ad_cut_count, e.ad_cut_total_ms, e.download_origin,
            e.season, e.episode_number, e.completed_at, e.starred, e.starred_at
        FROM queue_entries q
        INNER JOIN episodes e ON e.feed_id = q.feed_id AND e.id = q.ep_id
        INNER JOIN feeds f ON f.id = q.feed_id AND f.deleted = 0
        WHERE e.media_url != ''
        ORDER BY q.sort_key ASC, q.feed_id ASC, q.ep_id ASC
    """

    /**
     * Single-row primary-key episode detail lookup (episode + raw HTML show notes + chapters +
     * feed header + effective autoRefresh) in ONE indexed query (~0.3 ms even on 30k+ episode DBs),
     * avoiding the 7-subquery feed summary scan when opening EpisodePage.
     */
    const val EPISODE_DETAIL_SQL = """
        SELECT
            e.id, e.feed_id, e.guid, e.media_url, e.title, COALESCE(f.title, ''),
            e.summary, CASE WHEN e.image_url != '' THEN e.image_url ELSE COALESCE(f.image_url, '') END,
            e.published_at, e.duration_ms, e.programme_duration_ms,
            e.position_ms, e.played, e.played_at, e.file_size_bytes,
            e.download_state, e.local_path, e.download_progress,
            e.ad_cut_count, e.ad_cut_total_ms, e.download_origin,
            e.season, e.episode_number, e.completed_at,
            e.show_notes_html, e.chapters_json,
            f.id, f.url, f.title, f.author, f.description, f.image_url,
            f.archived, f.last_refresh_at, f.etag, f.last_modified,
            f.next_check_at, f.consecutive_misses, f.median_gap_hours, f.cadence_summary,
            f.last_listen_at, f.last_error,
            COALESCE(p.auto_refresh, d.auto_refresh, 1), e.starred, e.starred_at
        FROM episodes e
        INNER JOIN feeds f ON f.id = e.feed_id AND f.deleted = 0
        LEFT JOIN feed_prefs p ON p.feed_id = f.id
        LEFT JOIN show_defaults d ON d.id = 1
        WHERE e.feed_id = ? AND e.id = ?
        LIMIT 1
    """

    /**
     * Indexed recently-listened query backed by `idx_episodes_played_at` (zero full-table scan,
     * zero temp sort). Includes both in-progress (`position_ms > 0`) and played (`played = 1`)
     * playable episodes with a non-zero `played_at`, excluding episodes explicitly marked unplayed
     * (`played = 0 AND position_ms = 0`).
     */
    const val RECENTLY_PLAYED_EPISODES_SQL = """
        SELECT
            e.id, e.feed_id, e.guid, e.media_url, e.title, COALESCE(f.title, ''),
            e.summary, CASE WHEN e.image_url != '' THEN e.image_url ELSE COALESCE(f.image_url, '') END,
            e.published_at, e.duration_ms, e.programme_duration_ms,
            e.position_ms, e.played, e.played_at, e.file_size_bytes,
            e.download_state, e.local_path, e.download_progress,
            e.ad_cut_count, e.ad_cut_total_ms, e.download_origin,
            e.season, e.episode_number, e.completed_at, e.starred, e.starred_at
        FROM episodes e
        INNER JOIN feeds f ON f.id = e.feed_id
        WHERE e.played_at > 0
          AND f.deleted = 0
          AND f.archived = 0
          AND e.media_url != ''
          AND (e.played = 1 OR e.position_ms > 0)
        ORDER BY e.played_at DESC, e.published_at DESC
        LIMIT ?
    """

    /**
     * Active (non-deleted, non-archived, effectively auto-refreshing) feeds that have NEVER been
     * attempted yet (`last_refresh_at = 0`, `consecutive_misses = 0`, no recorded `last_error`)
     * and are due now. Dead/failing feeds with backoff are intentionally excluded so cold launch
     * never hammers them.
     */
    const val UNFETCHED_FEEDS_SQL = """
        SELECT f.id FROM feeds f
        LEFT JOIN feed_prefs p ON p.feed_id = f.id
        LEFT JOIN show_defaults d ON d.id = 1
        WHERE f.deleted = 0
          AND f.archived = 0
          AND f.last_refresh_at = 0
          AND COALESCE(p.auto_refresh, d.auto_refresh, 1) != 0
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
        db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        for (sql in PodsDbSchema.V10_CREATE_STATEMENTS) {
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
        if (oldVersion < 7) {
            for (sql in PodsDbSchema.MIGRATE_V6_TO_V7_STATEMENTS) {
                db.execSQL(sql)
            }
        }
        if (oldVersion < 8) {
            for (sql in PodsDbSchema.MIGRATE_V7_TO_V8_STATEMENTS) {
                db.execSQL(sql)
            }
        }
        if (oldVersion < 9) {
            for (sql in PodsDbSchema.MIGRATE_V8_TO_V9_STATEMENTS) {
                db.execSQL(sql)
            }
        }
        if (oldVersion < 10) {
            for (sql in PodsDbSchema.MIGRATE_V9_TO_V10_STATEMENTS) db.execSQL(sql)
        }
    }

    companion object {
        const val DB_NAME = PodsDbSchema.DB_NAME
        const val DB_VERSION = PodsDbSchema.DB_VERSION
    }
}
