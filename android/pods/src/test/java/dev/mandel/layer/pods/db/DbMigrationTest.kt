package dev.mandel.layer.pods.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Executes the exact v1 -> v2 SQLite migration statements from [PodsDbSchema] against real SQLite
 * and verifies manual-download preservation, new ML tables, and watermarked `unplayedCount`.
 */
class DbMigrationTest {

    private fun runSqlite(dbFile: File, sql: String): String {
        val proc = ProcessBuilder("sqlite3", "-batch", "-noheader", dbFile.absolutePath)
            .redirectErrorStream(true)
            .start()
        proc.outputStream.bufferedWriter().use { it.write(sql) }
        val output = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        assertEquals("sqlite3 failed ($code): $output", 0, code)
        return output.trim()
    }

    @Test
    fun migrateV1ToV2PreservesManualDownloadsAndCreatesMlTables() {
        val db = File.createTempFile("pods-migration-", ".db")
        try {
            // 1. Create v1 database using exact V1_STATEMENTS
            val v1Sql = buildString {
                for (stmt in PodsDbSchema.V1_STATEMENTS) {
                    append(stmt).append(";\n")
                }
                append(
                    """
                    INSERT INTO feeds(id, url, title, added_at, cadence_summary)
                    VALUES ('f1', 'https://example.com/rss', 'Show One', 1000000000, 'Weekly Thu · 100 eps');

                    INSERT INTO episodes(feed_id, id, media_url, title, download_state, local_path)
                    VALUES ('f1', 'ep_dl', 'https://a/1.mp3', 'Downloaded Manual', 3, '/files/f1_ep_dl.audio');

                    INSERT INTO episodes(feed_id, id, media_url, title, download_state, local_path)
                    VALUES ('f1', 'ep_q', 'https://a/2.mp3', 'Queued Manual', 1, NULL);

                    INSERT INTO episodes(feed_id, id, media_url, title, download_state, local_path)
                    VALUES ('f1', 'ep_none', 'https://a/3.mp3', 'Not Downloaded', 0, NULL);
                    """.trimIndent(),
                )
            }
            runSqlite(db, v1Sql)

            // 2. Apply v1 -> v2 migration
            val migrateSql = PodsDbSchema.MIGRATE_V1_TO_V2_STATEMENTS.joinToString(";\n") + ";\n"
            runSqlite(db, migrateSql)

            // 3. Verify existing downloaded/queued episodes preserved as MANUAL, non-downloaded as NONE
            val origins = runSqlite(
                db,
                "SELECT id, download_origin FROM episodes ORDER BY id;",
            ).lines().associate { line ->
                val parts = line.split("|")
                parts[0] to parts[1]
            }
            assertEquals("MANUAL", origins["ep_dl"])
            assertEquals("MANUAL", origins["ep_q"])
            assertEquals("NONE", origins["ep_none"])

            // 4. Verify predictor_weights & predictor_dismissals tables work
            val mlResult = runSqlite(
                db,
                """
                INSERT INTO predictor_weights(feature, weight, updated_at) VALUES ('in_progress', 3.45, 12345);
                INSERT INTO predictor_dismissals(feed_id, ep_id, dismissed_at) VALUES ('f1', 'ep_none', 12345);
                SELECT feature, weight FROM predictor_weights;
                SELECT feed_id || '.' || ep_id FROM predictor_dismissals;
                """.trimIndent(),
            ).lines()
            assertEquals("in_progress|3.45", mlResult[0])
            assertEquals("f1.ep_none", mlResult[1])
        } finally {
            db.delete()
        }
    }

    @Test
    fun watermarkedUnplayedCountAvoidsBackCatalogExplosion() {
        val db = File.createTempFile("pods-unplayed-", ".db")
        try {
            val day = 86_400_000L
            val now = 1_760_000_000_000L
            val setupSql = buildString {
                for (stmt in PodsDbSchema.V2_CREATE_STATEMENTS) {
                    append(stmt).append(";\n")
                }
                // Feed A: freshly imported with 10 ancient back-catalog eps + 2 recent eps in last 7 days
                append("INSERT INTO feeds(id, url, title, added_at) VALUES ('fresh', 'https://fresh', 'Fresh', $now);\n")
                for (i in 1..10) {
                    append("INSERT INTO episodes(feed_id, id, media_url, title, published_at, played) VALUES ('fresh', 'old$i', 'u', 'Old $i', ${now - (20 + i) * day}, 0);\n")
                }
                append("INSERT INTO episodes(feed_id, id, media_url, title, published_at, played) VALUES ('fresh', 'rec1', 'u', 'Recent 1', ${now - 2 * day}, 0);\n")
                append("INSERT INTO episodes(feed_id, id, media_url, title, published_at, played) VALUES ('fresh', 'rec2', 'u', 'Recent 2', ${now - 1 * day}, 0);\n")

                // Feed B: daily show where yesterday's ep was played and today's ep is unplayed (plus 10 old unplayed)
                append("INSERT INTO feeds(id, url, title, added_at) VALUES ('daily', 'https://daily', 'Daily', ${now - 30 * day});\n")
                for (i in 3..12) {
                    append("INSERT INTO episodes(feed_id, id, media_url, title, published_at, played) VALUES ('daily', 'd$i', 'u', 'D $i', ${now - i * day}, 0);\n")
                }
                append("INSERT INTO episodes(feed_id, id, media_url, title, published_at, played) VALUES ('daily', 'd2', 'u', 'Yesterday', ${now - 2 * day}, 1);\n")
                append("INSERT INTO episodes(feed_id, id, media_url, title, published_at, played) VALUES ('daily', 'd1', 'u', 'Today', ${now - 1 * day}, 0);\n")

                // Feed C: serialized show where eps 1..3 are played and eps 4..10 are newer unplayed
                append("INSERT INTO feeds(id, url, title, added_at) VALUES ('serial', 'https://serial', 'Serial', ${now - 60 * day});\n")
                for (i in 1..10) {
                    val played = if (i <= 3) 1 else 0
                    append("INSERT INTO episodes(feed_id, id, media_url, title, published_at, played) VALUES ('serial', 's$i', 'u', 'Ep $i', ${now - (100 - i) * day}, $played);\n")
                }
            }
            runSqlite(db, setupSql)

            val query = """
                SELECT f.id,
                    COALESCE((
                        SELECT COUNT(*) FROM episodes e
                        WHERE e.feed_id = f.id AND e.played = 0 AND (
                            e.position_ms > 10000
                            OR EXISTS (SELECT 1 FROM queue_entries q WHERE q.feed_id = e.feed_id AND q.ep_id = e.id)
                            OR e.published_at > MAX(
                                COALESCE((SELECT MAX(p.published_at) FROM episodes p WHERE p.feed_id = f.id AND p.played = 1), 0),
                                CASE WHEN f.added_at > 0 AND NOT EXISTS (SELECT 1 FROM episodes p2 WHERE p2.feed_id = f.id AND p2.played = 1)
                                     THEN f.added_at - 604800000 ELSE 0 END
                            )
                        )
                    ), 0)
                FROM feeds f ORDER BY f.id;
            """.trimIndent()

            val counts = runSqlite(db, query).lines().associate {
                val (k, v) = it.split("|")
                k to v.toInt()
            }
            assertEquals("freshly imported feed counts only recent eps, not 10 back-catalog", 2, counts["fresh"])
            assertEquals("daily show counts only episode newer than last played", 1, counts["daily"])
            assertEquals("serialized show counts all 7 remaining episodes after Ep 3", 7, counts["serial"])
            assertTrue(counts.size == 3)
        } finally {
            db.delete()
        }
    }

    @Test
    fun migrateV2ToV3AddsSeasonEpisodeNumberAndStubFilterHidesUnfetchedLayerStubs() {
        val db = File.createTempFile("pods-v3-", ".db")
        try {
            val v2Sql = buildString {
                for (stmt in PodsDbSchema.V2_CREATE_STATEMENTS) {
                    append(stmt).append(";\n")
                }
                append(
                    """
                    INSERT INTO feeds(id, url, title, added_at) VALUES ('f1', 'https://a/rss', 'Show', 1000);
                    INSERT INTO episodes(feed_id, id, media_url, title, position_ms, played, played_at, programme_duration_ms)
                    VALUES ('f1', 'ep_stub', '', 'Archived episode', 120000, 1, 5000, 1800000);
                    INSERT INTO episodes(feed_id, id, media_url, title, published_at)
                    VALUES ('f1', 'ep_real', 'https://a/real.mp3', 'Real Episode', 2000);
                    """.trimIndent(),
                )
            }
            runSqlite(db, v2Sql)

            // Apply v2 -> v3 migration
            runSqlite(db, PodsDbSchema.MIGRATE_V2_TO_V3_STATEMENTS.joinToString(";\n") + ";\n")

            // Visible episodes query excludes media_url = '' stubs
            val visibleBefore = runSqlite(
                db,
                "SELECT id FROM episodes WHERE feed_id = 'f1' AND media_url != '' ORDER BY id;",
            )
            assertEquals("ep_real", visibleBefore)

            // Simulate RSS arriving for ep_stub: fills media_url, title, season, episode_number while keeping Layer state
            runSqlite(
                db,
                """
                UPDATE episodes
                SET media_url = 'https://a/stub.mp3', title = 'Now Fetched', season = 3, episode_number = 12
                WHERE feed_id = 'f1' AND id = 'ep_stub';
                """.trimIndent(),
            )
            val row = runSqlite(
                db,
                "SELECT id, media_url, title, position_ms, played, programme_duration_ms, season, episode_number FROM episodes WHERE feed_id = 'f1' AND id = 'ep_stub';",
            )
            assertEquals("ep_stub|https://a/stub.mp3|Now Fetched|120000|1|1800000|3|12", row)
        } finally {
            db.delete()
        }
    }

    @Test
    fun migrateV3ToV4AddsShowNotesHtmlColumnWithoutLosingRows() {
        val db = File.createTempFile("pods-v4-", ".db")
        try {
            val v3Sql = buildString {
                for (stmt in PodsDbSchema.V3_CREATE_STATEMENTS) {
                    append(stmt).append(";\n")
                }
                append(
                    """
                    INSERT INTO feeds(id, url, title, added_at) VALUES ('f1', 'https://a/rss', 'Show', 1000);
                    INSERT INTO episodes(feed_id, id, media_url, title, summary)
                    VALUES ('f1', 'ep1', 'https://a/1.mp3', 'Ep 1', 'Plain summary');
                    """.trimIndent(),
                )
            }
            runSqlite(db, v3Sql)

            runSqlite(db, PodsDbSchema.MIGRATE_V3_TO_V4_STATEMENTS.joinToString(";\n") + ";\n")

            val before = runSqlite(db, "SELECT id, summary, show_notes_html FROM episodes WHERE id = 'ep1';")
            assertEquals("ep1|Plain summary|", before)

            runSqlite(
                db,
                "UPDATE episodes SET show_notes_html = '<p>Full <a href=\"https://example.com\">notes</a></p>' WHERE id = 'ep1';",
            )
            val after = runSqlite(db, "SELECT show_notes_html FROM episodes WHERE id = 'ep1';")
            assertEquals("<p>Full <a href=\"https://example.com\">notes</a></p>", after)
        } finally {
            db.delete()
        }
    }
}
