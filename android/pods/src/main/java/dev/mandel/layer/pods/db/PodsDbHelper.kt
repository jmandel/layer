package dev.mandel.layer.pods.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class PodsDbHelper(context: Context, name: String? = DB_NAME) :
    SQLiteOpenHelper(context, name, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(false)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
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
        )

        db.execSQL(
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
        )

        db.execSQL(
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
        )

        db.execSQL("CREATE INDEX idx_episodes_feed_pub ON episodes(feed_id, published_at DESC)")
        db.execSQL("CREATE INDEX idx_episodes_played_at ON episodes(played_at DESC)")
        db.execSQL("CREATE INDEX idx_episodes_download ON episodes(download_state)")

        db.execSQL(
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
        )

        db.execSQL(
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
        )
        db.execSQL("CREATE INDEX idx_queue_sort ON queue_entries(sort_key, feed_id, ep_id)")

        db.execSQL(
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
        )
        db.execSQL("CREATE INDEX idx_usage_feed ON usage_records(feed_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 initial schema
    }

    companion object {
        const val DB_NAME = "pods.db"
        const val DB_VERSION = 1
    }
}
