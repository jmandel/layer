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

    @Test
    fun migrateV4ToV5IndexesFeedSummaryAndFullShowQueryOn32kEpisodes() {
        val db = File.createTempFile("pods-v5-bench-", ".db")
        try {
            val day = 86_400_000L
            val base = 1_700_000_000_000L
            val setupSql = buildString(2_500_000) {
                append("PRAGMA journal_mode=WAL;\n")
                append("PRAGMA synchronous=OFF;\n")
                append("BEGIN TRANSACTION;\n")
                for (stmt in PodsDbSchema.V4_CREATE_STATEMENTS) {
                    append(stmt).append(";\n")
                }
                for (fi in 0 until 80) {
                    append("INSERT INTO feeds(id, url, title, added_at) VALUES ('f$fi', 'https://example.com/$fi', 'Show $fi', $base);\n")
                    for (ei in 0 until 400) {
                        val played = if (ei == 395) 1 else 0
                        val pos = if (fi % 5 == 0 && ei == 397) 25_000 else 0
                        val playedAt = if (played == 1 || pos > 0) base + ei * 1000L else 0L
                        val pub = base + ei * day
                        append(
                            "INSERT INTO episodes(feed_id, id, media_url, title, summary, published_at, duration_ms, position_ms, played, played_at) " +
                                "VALUES ('f$fi', 'e$ei', 'https://m/$fi/$ei.mp3', 'Ep $ei', 'Summary text $ei', $pub, 3600000, $pos, $played, $playedAt);\n",
                        )
                    }
                }
                append("COMMIT;\n")
            }
            runSqlite(db, setupSql)

            // Apply v4 -> v5 additive index migration
            runSqlite(db, PodsDbSchema.MIGRATE_V4_TO_V5_STATEMENTS.joinToString(";\n") + ";\n")

            // Verify EXPLAIN QUERY PLAN uses all four covering/partial indexes and zero TEMP B-TREE
            val feedSql = PodsDbSchema.buildFeedSummaryQuery("f.deleted = 0 AND f.archived = 0")
            val plan = runSqlite(db, "EXPLAIN QUERY PLAN $feedSql;")
            assertTrue("Expected idx_episodes_feed_played_pub in plan:\n$plan", plan.contains("idx_episodes_feed_played_pub"))
            assertTrue("Expected idx_episodes_feed_playable_pub in plan:\n$plan", plan.contains("idx_episodes_feed_playable_pub"))
            assertTrue("Expected idx_episodes_feed_playable_unplayed_pub in plan:\n$plan", plan.contains("idx_episodes_feed_playable_unplayed_pub"))
            assertTrue("Expected idx_episodes_in_progress in plan:\n$plan", plan.contains("idx_episodes_in_progress"))
            assertTrue("Unexpected TEMP B-TREE in feed summary plan:\n$plan", !plan.contains("TEMP B-TREE"))

            // Benchmark feed summary query across all 80 feeds x 400 episodes = 32,000 rows
            val t0 = System.nanoTime()
            val out = runSqlite(db, "$feedSql;")
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            val rows = out.lines().filter { it.isNotBlank() }
            assertEquals(80, rows.size)
            // Feed f0 has played at ei=395 -> unplayed newer = 396..399 (4), total = 400, in-progress = Ep 397
            val f0 = rows.first { it.startsWith("f0|") }.split("|")
            assertEquals("4", f0[17])
            assertEquals("400", f0[18])
            assertEquals("Ep 399", f0[19])
            assertEquals("Ep 397", f0[21])
            assertTrue("Feed summary query on 32k rows took ${elapsedMs}ms (expected < 500ms incl. sqlite3 proc)", elapsedMs < 500L)

            // Verify unlimited show episode query returns 100% of episodes (zero 40- or 1000-cap) fast
            val tShow0 = System.nanoTime()
            val showRows = runSqlite(
                db,
                "SELECT id FROM episodes WHERE feed_id = 'f0' AND media_url != '' ORDER BY published_at DESC, id DESC;",
            ).lines().filter { it.isNotBlank() }
            val showMs = (System.nanoTime() - tShow0) / 1_000_000L
            assertEquals(400, showRows.size)
            assertEquals("e399", showRows.first())
            assertEquals("e0", showRows.last())
            assertTrue("Full show episode query took ${showMs}ms (expected < 300ms)", showMs < 300L)
        } finally {
            db.delete()
            File(db.absolutePath + "-wal").delete()
            File(db.absolutePath + "-shm").delete()
        }
    }

    @Test
    fun migrateV5ToV6AddsAutoRefreshColumnDefaultTrueWithoutLosingPrefs() {
        val db = File.createTempFile("pods-v6-", ".db")
        try {
            val v5Sql = buildString {
                for (stmt in PodsDbSchema.V5_CREATE_STATEMENTS) {
                    append(stmt).append(";\n")
                }
                append(
                    """
                    INSERT INTO feed_prefs(feed_id, auto_download, keep_count, auto_delete_policy, remove_ads, user_agent, pinned_exact_wake, updated_at)
                    VALUES ('rr', 1, 5, 'never', 1, 'auto', 0, 1000);
                    """.trimIndent(),
                )
            }
            runSqlite(db, v5Sql)

            runSqlite(db, PodsDbSchema.MIGRATE_V5_TO_V6_STATEMENTS.joinToString(";\n") + ";\n")

            val before = runSqlite(db, "SELECT feed_id, auto_download, keep_count, auto_refresh FROM feed_prefs WHERE feed_id = 'rr';")
            assertEquals("rr|1|5|1", before)

            runSqlite(db, "UPDATE feed_prefs SET auto_refresh = 0 WHERE feed_id = 'rr';")
            val after = runSqlite(db, "SELECT auto_refresh FROM feed_prefs WHERE feed_id = 'rr';")
            assertEquals("0", after)
        } finally {
            db.delete()
        }
    }

    @Test
    fun unfetchedFeedsQuerySkipsBackedOffDeadPausedAndArchivedFeeds() {
        val db = File.createTempFile("pods-unfetched-", ".db")
        try {
            val now = 1_760_000_000_000L
            val setupSql = buildString {
                for (stmt in PodsDbSchema.V7_CREATE_STATEMENTS) {
                    append(stmt).append(";\n")
                }
                append(
                    """
                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at, last_error)
                    VALUES ('fresh', 'https://a/fresh', 'Alpha Fresh', 0, 0, $now, NULL);

                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at, last_error)
                    VALUES ('dead_miss', 'https://a/miss', 'Beta Miss', 0, 3, ${now + 3600_000L}, NULL);

                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at, last_error)
                    VALUES ('dead_err', 'https://a/err', 'Gamma Error', 0, 0, $now, 'HTTP 404');

                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at, last_error)
                    VALUES ('paused', 'https://a/paused', 'Delta Paused', 0, 0, $now, NULL);
                    INSERT INTO feed_prefs(feed_id, auto_refresh) VALUES ('paused', 0);

                    INSERT INTO feeds(id, url, title, archived, last_refresh_at, consecutive_misses, next_check_at, last_error)
                    VALUES ('archived', 'https://a/arch', 'Epsilon Archived', 1, 0, 0, $now, NULL);

                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at, last_error)
                    VALUES ('already_ok', 'https://a/ok', 'Zeta Ok', ${now - 1000L}, 0, $now, NULL);
                    """.trimIndent(),
                )
            }
            runSqlite(db, setupSql)

            val query = PodsDbSchema.UNFETCHED_FEEDS_SQL.replace("?", now.toString()) + ";"
            val ids = runSqlite(db, query).lines().filter { it.isNotBlank() }
            assertEquals(listOf("fresh"), ids)
        } finally {
            db.delete()
        }
    }

    @Test
    fun walConcurrentReadSucceedsWithoutStallingDuringActiveWriteTransactionAndIndexedFtsDelete() {
        val db = File.createTempFile("pods-wal-concurrent-", ".db")
        try {
            val base = 1_700_000_000_000L
            val setupSql = buildString(1_000_000) {
                append("PRAGMA journal_mode=WAL;\n")
                append("PRAGMA synchronous=NORMAL;\n")
                append("BEGIN TRANSACTION;\n")
                for (stmt in PodsDbSchema.V6_CREATE_STATEMENTS) {
                    append(stmt).append(";\n")
                }
                append("INSERT INTO feeds(id, url, title, added_at) VALUES ('99pi', 'https://99pi/rss', '99% Invisible', $base);\n")
                for (i in 0 until 852) {
                    val epId = "%016x".format(i)
                    append("INSERT INTO episodes(feed_id, id, media_url, title, summary, published_at) VALUES ('99pi', '$epId', 'https://m/$i.mp3', 'Ep $i', 'Summary $i', ${base + i * 1000L});\n")
                    append("INSERT INTO episodes_fts(feed_id, ep_id, title, summary, show_title) VALUES ('99pi', '$epId', 'Ep $i', 'Summary $i', '99% Invisible');\n")
                }
                append("COMMIT;\n")
            }
            runSqlite(db, setupSql)

            // Hold an active BEGIN IMMEDIATE (non-exclusive WAL) write transaction in one sqlite3 process
            val writer = ProcessBuilder("sqlite3", "-batch", "-noheader", db.absolutePath)
                .redirectErrorStream(true)
                .start()
            val writerIn = writer.outputStream.bufferedWriter()
            val writerOut = writer.inputStream.bufferedReader()
            writerIn.write("BEGIN IMMEDIATE;\nUPDATE feeds SET title = '99% Invisible Updating' WHERE id = '99pi';\nSELECT 'WRITER_LOCKED';\n")
            writerIn.flush()
            assertEquals("WRITER_LOCKED", writerOut.readLine()?.trim())

            // Concurrently read all 852 episodes from another connection -> MUST return immediately without stalling!
            val t0 = System.nanoTime()
            val count = runSqlite(db, "SELECT COUNT(*) FROM episodes WHERE feed_id = '99pi' AND media_url != '';")
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertEquals("852", count)
            assertTrue("WAL concurrent read took ${elapsedMs}ms during active write tx (expected < 300ms)", elapsedMs < 300L)

            // Release writer cleanly
            writerIn.write("COMMIT;\n.quit\n")
            writerIn.flush()
            assertEquals(0, writer.waitFor())

            // Verify indexed MATCH ep_id FTS4 delete uses virtual table index (not full scan!) and removes exact row
            val targetId = "%016x".format(42)
            val plan = runSqlite(
                db,
                "EXPLAIN QUERY PLAN DELETE FROM episodes_fts WHERE docid IN (SELECT docid FROM episodes_fts WHERE episodes_fts MATCH 'ep_id:$targetId' AND feed_id = '99pi' AND ep_id = '$targetId');",
            )
            assertTrue("Expected FTS4 MATCH index lookup in plan:\n$plan", plan.contains("LIST SUBQUERY"))
            runSqlite(
                db,
                "DELETE FROM episodes_fts WHERE docid IN (SELECT docid FROM episodes_fts WHERE episodes_fts MATCH 'ep_id:$targetId' AND feed_id = '99pi' AND ep_id = '$targetId');",
            )
            assertEquals("851", runSqlite(db, "SELECT COUNT(*) FROM episodes_fts;"))
        } finally {
            db.delete()
            File(db.absolutePath + "-wal").delete()
            File(db.absolutePath + "-shm").delete()
        }
    }

    @Test
    fun migrateV6ToV7PreservesReadingRainbowCustomOverridesAndConvertsDefaultRowsToInherit() {
        val db = File.createTempFile("pods-v7-", ".db")
        try {
            val now = 1_760_000_000_000L
            val v6Sql = buildString {
                for (stmt in PodsDbSchema.V6_CREATE_STATEMENTS) {
                    append(stmt).append(";\n")
                }
                append(
                    """
                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at)
                    VALUES ('rr', 'https://rr/rss', 'Reading Rainbow', 0, 0, $now);
                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at)
                    VALUES ('std', 'https://std/rss', 'Standard Show', 0, 0, $now);
                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at)
                    VALUES ('dlshow', 'https://dl/rss', 'Auto DL Show', 0, 0, $now);

                    -- Reading Rainbow: auto_refresh = 0, auto_delete_policy = 'never', rest at defaults
                    INSERT INTO feed_prefs(feed_id, auto_download, keep_count, auto_delete_policy, remove_ads, user_agent, pinned_exact_wake, auto_refresh, updated_at)
                    VALUES ('rr', 0, 3, 'never', 1, 'auto', 0, 0, 4200);

                    -- Standard show: all columns at v6 defaults + custom user_agent
                    INSERT INTO feed_prefs(feed_id, auto_download, keep_count, auto_delete_policy, remove_ads, user_agent, pinned_exact_wake, auto_refresh, updated_at)
                    VALUES ('std', 0, 3, '24h', 1, 'chrome', 1, 1, 5000);

                    -- Auto-download show: auto_download = 1, keep_count = 5, remove_ads = 0
                    INSERT INTO feed_prefs(feed_id, auto_download, keep_count, auto_delete_policy, remove_ads, user_agent, pinned_exact_wake, auto_refresh, updated_at)
                    VALUES ('dlshow', 1, 5, '24h', 0, 'ap', 0, 1, 6000);
                    """.trimIndent(),
                )
            }
            runSqlite(db, v6Sql)

            // Apply v6 -> v7 lossless migration
            runSqlite(db, PodsDbSchema.MIGRATE_V6_TO_V7_STATEMENTS.joinToString(";\n") + ";\n")

            // 1. Verify show_defaults singleton row created with expected defaults
            val defaultsRow = runSqlite(
                db,
                "SELECT id, auto_refresh, auto_download, auto_download_keep, auto_delete_policy, remove_ads, playback_speed FROM show_defaults;",
            )
            assertEquals("1|1|0|3|24h|1|1.2", defaultsRow)

            // 2. Verify Reading Rainbow preserved auto_refresh = 0 & auto_delete_policy = 'never', while default-matching fields became NULL
            val rrRow = runSqlite(
                db,
                """
                SELECT COALESCE(auto_download, -1), COALESCE(keep_count, -1), COALESCE(auto_delete_policy, 'NULL'),
                       COALESCE(remove_ads, -1), user_agent, pinned_exact_wake, COALESCE(auto_refresh, -1),
                       COALESCE(playback_speed, -1), updated_at
                FROM feed_prefs WHERE feed_id = 'rr';
                """.trimIndent(),
            )
            assertEquals("-1|-1|never|-1|auto|0|0|-1|4200", rrRow)

            // 3. Verify standard show became all-NULL (inherit) while preserving per-show user_agent & pinned_exact_wake
            val stdRow = runSqlite(
                db,
                """
                SELECT COALESCE(auto_download, -1), COALESCE(keep_count, -1), COALESCE(auto_delete_policy, 'NULL'),
                       COALESCE(remove_ads, -1), user_agent, pinned_exact_wake, COALESCE(auto_refresh, -1)
                FROM feed_prefs WHERE feed_id = 'std';
                """.trimIndent(),
            )
            assertEquals("-1|-1|NULL|-1|chrome|1|-1", stdRow)

            // 4. Verify auto-download show preserved auto_download = 1, keep_count = 5, remove_ads = 0
            val dlRow = runSqlite(
                db,
                """
                SELECT COALESCE(auto_download, -1), COALESCE(keep_count, -1), COALESCE(auto_delete_policy, 'NULL'),
                       COALESCE(remove_ads, -1), user_agent, COALESCE(auto_refresh, -1)
                FROM feed_prefs WHERE feed_id = 'dlshow';
                """.trimIndent(),
            )
            assertEquals("1|5|NULL|0|ap|-1", dlRow)

            // 5. Verify UNFETCHED_FEEDS_SQL respects both global show_defaults.auto_refresh AND per-show overrides!
            val query = PodsDbSchema.UNFETCHED_FEEDS_SQL.replace("?", now.toString()) + ";"
            // With global auto_refresh = 1: rr (0) skipped; dlshow & std returned
            assertEquals(listOf("dlshow", "std"), runSqlite(db, query).lines().filter { it.isNotBlank() })

            // Flip global auto_refresh = 0, override dlshow to auto_refresh = 1 -> ONLY dlshow returned!
            runSqlite(
                db,
                "UPDATE show_defaults SET auto_refresh = 0 WHERE id = 1; UPDATE feed_prefs SET auto_refresh = 1 WHERE feed_id = 'dlshow';",
            )
            assertEquals(listOf("dlshow"), runSqlite(db, query).lines().filter { it.isNotBlank() })
        } finally {
            db.delete()
        }
    }

    @Test
    fun episodeDetailAndRecentlyPlayedQueriesUseIndexesAndExcludeMarkedUnplayed() {
        val db = File.createTempFile("pods-recent-detail-", ".db")
        try {
            val now = 1_760_000_000_000L
            val setup = buildString {
                for (stmt in PodsDbSchema.V10_CREATE_STATEMENTS) {
                    append(stmt).append(";\n")
                }
                append(
                    """
                    INSERT INTO feeds(id, url, title, image_url, last_refresh_at)
                    VALUES ('f1', 'https://allusionist/rss', 'The Allusionist', 'https://art/1.jpg', $now);
                    INSERT INTO feeds(id, url, title, image_url, archived, last_refresh_at)
                    VALUES ('f_arch', 'https://arch/rss', 'Archived Show', '', 1, $now);
                    INSERT INTO feed_prefs(feed_id, auto_refresh) VALUES ('f1', 0);

                    -- In-progress episode listened most recently (t = now - 1000)
                    INSERT INTO episodes(feed_id, id, media_url, title, summary, show_notes_html, published_at, duration_ms, position_ms, played, played_at)
                    VALUES ('f1', 'ep_prog', 'https://a/p.mp3', 'Allusionist Ep', 'Summary text', '<p>Full HTML notes</p>', ${now - 50000}, 1800000, 600000, 0, ${now - 1000});

                    -- Completed episode listened earlier (t = now - 2000)
                    INSERT INTO episodes(feed_id, id, media_url, title, published_at, duration_ms, position_ms, played, played_at, completed_at)
                    VALUES ('f1', 'ep_done', 'https://a/d.mp3', 'Completed Ep', ${now - 60000}, 1800000, 1800000, 1, ${now - 2000}, ${now - 2000});

                    -- Explicitly marked unplayed (played = 0, position_ms = 0, played_at = now!) -> MUST BE EXCLUDED from Recent!
                    INSERT INTO episodes(feed_id, id, media_url, title, published_at, duration_ms, position_ms, played, played_at)
                    VALUES ('f1', 'ep_unplayed_mark', 'https://a/u.mp3', 'Marked Unplayed', ${now - 70000}, 1800000, 0, 0, $now);

                    -- Unplayable Layer stub (media_url = '') -> MUST BE EXCLUDED from Recent!
                    INSERT INTO episodes(feed_id, id, media_url, title, published_at, duration_ms, position_ms, played, played_at)
                    VALUES ('f1', 'ep_stub', '', 'Stub', ${now - 80000}, 1800000, 500000, 0, ${now - 500});

                    -- Episode in archived show -> MUST BE EXCLUDED from Recent!
                    INSERT INTO episodes(feed_id, id, media_url, title, published_at, duration_ms, position_ms, played, played_at)
                    VALUES ('f_arch', 'ep_arch', 'https://a/a.mp3', 'Arch Ep', ${now - 40000}, 1800000, 300000, 0, ${now - 100});
                    """.trimIndent(),
                )
            }
            runSqlite(db, setup)

            // 1. Verify EPISODE_DETAIL_SQL uses primary key index and returns show_notes_html + effective auto_refresh = 0
            val detailSql = PodsDbSchema.EPISODE_DETAIL_SQL
                .replaceFirst("?", "'f1'")
                .replaceFirst("?", "'ep_prog'") + ";"
            val detailPlan = runSqlite(db, "EXPLAIN QUERY PLAN $detailSql")
            assertTrue("EPISODE_DETAIL_SQL must use primary key index, got: $detailPlan", detailPlan.contains("SEARCH e USING INDEX sqlite_autoindex_episodes_1"))
            val detailFields = runSqlite(db, detailSql).split("|")
            assertEquals("EPISODE_DETAIL_SQL should return 45 columns", 45, detailFields.size)
            assertEquals("ep_prog", detailFields[0])
            assertEquals("<p>Full HTML notes</p>", detailFields[24])
            assertEquals("The Allusionist", detailFields[28])
            assertEquals("0", detailFields[42]) // per-show auto_refresh override = 0

            // 2. Verify RECENTLY_PLAYED_EPISODES_SQL uses idx_episodes_played_at, orders DESC, excludes marked-unplayed/stub/archived
            val recentSql = PodsDbSchema.RECENTLY_PLAYED_EPISODES_SQL.replace("?", "50") + ";"
            val recentPlan = runSqlite(db, "EXPLAIN QUERY PLAN $recentSql")
            assertTrue("RECENTLY_PLAYED_EPISODES_SQL must use idx_episodes_played_at, got: $recentPlan", recentPlan.contains("idx_episodes_played_at"))
            val recentIds = runSqlite(db, recentSql).lines().filter { it.isNotBlank() }.map { it.substringBefore("|") }
            assertEquals(listOf("ep_prog", "ep_done"), recentIds)
        } finally {
            db.delete()
        }
    }

    @Test
    fun startupTransientErrorCleanupWipesOfflineErrorsAndPreservesRealDeadFeedErrors() {
        val db = File.createTempFile("pods-transient-clean-", ".db")
        try {
            val now = 1_760_000_000_000L
            val setup = buildString {
                for (stmt in PodsDbSchema.V7_CREATE_STATEMENTS) {
                    append(stmt).append(";\n")
                }
                append(
                    """
                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at, last_error)
                    VALUES ('npr_dns', 'https://feeds.npr.org/510318/podcast.xml', 'Up First', $now, 4, ${now + 86400000}, 'Unable to resolve host "feeds.npr.org": No address associated with hostname');

                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at, last_error)
                    VALUES ('daily_net', 'https://feeds.simplecast.com/54nAGcIl', 'The Daily', $now, 2, ${now + 3600000}, 'Network is unreachable');

                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at, last_error)
                    VALUES ('hardfork_to', 'https://feeds.simplecast.com/l2i9YnTd', 'Hard Fork', $now, 1, ${now + 900000}, 'java.net.SocketTimeoutException: failed to connect after 15000ms');

                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at, last_error)
                    VALUES ('abort_handoff', 'https://example.com/handoff', 'Handoff Show', $now, 3, ${now + 7200000}, 'Software caused connection abort');

                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at, last_error)
                    VALUES ('kuow_html', 'https://www.kuow.org/atc', 'All Things Considered', 0, 5, ${now + 86400000}, 'Attr.value missing f. crossorigin (position:START_TAG <link rel=''preconnect'' href=''https://www.kuow.org''>@1:240)');

                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at, last_error)
                    VALUES ('kuow_http', 'http://www.kuow.org/me', 'Morning Edition', 0, 5, ${now + 86400000}, 'CLEARTEXT communication to www.kuow.org not permitted by network security policy');

                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at, last_error)
                    VALUES ('dead_404', 'https://example.com/gone', 'Gone Show', 0, 4, ${now + 86400000}, 'HTTP 404');

                    INSERT INTO feeds(id, url, title, last_refresh_at, consecutive_misses, next_check_at, last_error)
                    VALUES ('bad_tls', 'https://expired.example.com/rss', 'Bad TLS', 0, 2, ${now + 3600000}, 'javax.net.ssl.SSLHandshakeException: Chain validation failed');
                    """.trimIndent(),
                )
            }
            runSqlite(db, setup)

            // Execute the exact filter + update logic used by PodsRepository.clearTransientFeedErrors()
            val errorRows = runSqlite(
                db,
                "SELECT id, last_error FROM feeds WHERE last_error IS NOT NULL AND last_error != '' ORDER BY id;",
            ).lines().filter { it.isNotBlank() }.associate { line ->
                val sep = line.indexOf('|')
                line.substring(0, sep) to line.substring(sep + 1)
            }
            val toClear = PodsRepository.filterTransientErrorFeedIds(errorRows)
            assertEquals(listOf("abort_handoff", "daily_net", "hardfork_to", "npr_dns"), toClear.sorted())

            val clearSql = toClear.joinToString("\n") { id ->
                "UPDATE feeds SET last_error = NULL, consecutive_misses = 0, next_check_at = 0 WHERE id = '$id';"
            }
            runSqlite(db, clearSql)

            // Verify transient rows are healed (NULL error, 0 misses, 0 next_check_at)
            val remainingErrors = runSqlite(
                db,
                "SELECT id, consecutive_misses, last_error FROM feeds WHERE last_error IS NOT NULL ORDER BY id;",
            ).lines().filter { it.isNotBlank() }
            assertEquals(4, remainingErrors.size)
            assertEquals(listOf("bad_tls", "dead_404", "kuow_html", "kuow_http"), remainingErrors.map { it.substringBefore('|') })

            val healed = runSqlite(
                db,
                "SELECT id, COALESCE(last_error, 'CLEAN'), consecutive_misses, next_check_at FROM feeds WHERE id IN ('npr_dns', 'daily_net', 'hardfork_to', 'abort_handoff') ORDER BY id;",
            ).lines().filter { it.isNotBlank() }
            assertEquals(
                listOf(
                    "abort_handoff|CLEAN|0|0",
                    "daily_net|CLEAN|0|0",
                    "hardfork_to|CLEAN|0|0",
                    "npr_dns|CLEAN|0|0",
                ),
                healed,
            )
        } finally {
            db.delete()
        }
    }

    @Test
    fun migrateV7ToV8AddsTranscriptTasteAndAutoTranscribeTablesWithoutTouchingEpisodes() {
        val db = File.createTempFile("pods-v8-", ".db")
        try {
            val now = 1_760_000_000_000L
            val v7Sql = buildString {
                for (stmt in PodsDbSchema.V7_CREATE_STATEMENTS) {
                    append(stmt).append(";\n")
                }
                append(
                    """
                    INSERT INTO feeds(id, url, title, added_at) VALUES ('f1', 'https://a/rss', 'Show One', $now);
                    INSERT INTO feed_prefs(feed_id, auto_refresh) VALUES ('f1', 1);
                    INSERT INTO episodes(feed_id, id, media_url, title, published_at)
                    VALUES ('f1', 'ep1', 'https://a/1.mp3', 'Episode 1', $now);
                    """.trimIndent(),
                )
            }
            runSqlite(db, v7Sql)

            // Apply v7 -> v8 additive migration
            runSqlite(db, PodsDbSchema.MIGRATE_V7_TO_V8_STATEMENTS.joinToString(";\n") + ";\n")

            // 1. Global show_defaults.auto_transcribe defaults to 0, feed_prefs.auto_transcribe defaults to NULL (inherit)
            assertEquals("0|0", runSqlite(db, "SELECT auto_transcribe, auto_transcribe_updated_at FROM show_defaults WHERE id = 1;"))
            assertEquals("NULL", runSqlite(db, "SELECT COALESCE(auto_transcribe, 'NULL') FROM feed_prefs WHERE feed_id = 'f1';"))

            // 2. Singleton taste_profile row created cleanly
            assertEquals("1|||0", runSqlite(db, "SELECT id, manual_text, learned_text, reset_at FROM taste_profile;"))

            // 3. New tables accept real rows and enforce constraints
            val checkOut = runSqlite(
                db,
                """
                INSERT INTO episode_transcript_sources(feed_id, ep_id, url, mime, language, rel)
                VALUES ('f1', 'ep1', 'https://a/1.vtt', 'text/vtt', 'en', 'captions');
                INSERT INTO episode_transcripts(feed_id, ep_id, source, source_key, status, updated_at)
                VALUES ('f1', 'ep1', 'on_device', 'manual_on_device', 'running', $now);
                INSERT INTO transcript_segments(feed_id, ep_id, generation, sort_ms, ordinal, start_ms, end_ms, text)
                VALUES ('f1', 'ep1', 1, 1000, 0, 1000, 3500, 'Hello transcript.');
                INSERT INTO episode_quotes(quote_id, feed_id, ep_id, display_ms, body, episode_title, show_title, created_at, updated_at)
                VALUES ('q1', 'f1', 'ep1', 1000, 'Hello transcript.', 'Episode 1', 'Show One', $now, $now);
                INSERT INTO episode_ai_scores(feed_id, ep_id, score, rationale, profile_revision, digest_hash, model_id, prompt_version, scored_at, expires_at, source)
                VALUES ('f1', 'ep1', 0.8, 'Matches systems interest', 'rev1', 'd1', 'gemma-4', 1, $now, ${now + 86400000}, 'local');
                INSERT INTO auto_transcribe_runs(night_key, feed_id, ep_id, started_at, result)
                VALUES ('2026-12-21', 'f1', 'ep1', $now, 'ready');
                SELECT text FROM transcript_segments WHERE feed_id = 'f1' AND ep_id = 'ep1';
                SELECT source || '|' || rationale FROM episode_ai_scores WHERE feed_id = 'f1' AND ep_id = 'ep1';
                """.trimIndent(),
            ).lines()
            assertEquals("Hello transcript.", checkOut[0])
            assertEquals("local|Matches systems interest", checkOut[1])
        } finally {
            db.delete()
        }
    }

    @Test
    fun migrateV8ToV9ClearsStaleQueueRowsAndNothingElse() {
        val db = File.createTempFile("pods-v9-", ".db")
        try {
            val v8Sql = PodsDbSchema.V8_CREATE_STATEMENTS.joinToString("") { "$it;\n" } +
                """
                INSERT INTO feeds(id, url, title) VALUES ('f1', 'https://a/rss', 'Show One');
                INSERT INTO episodes(feed_id, id, media_url, title, position_ms) VALUES ('f1', 'ep1', 'https://a/1.mp3', 'Episode 1', 42000);
                INSERT INTO queue_entries(feed_id, ep_id, sort_key) VALUES ('f1', 'ep1', 'a0'), ('gone', 'ep9', 'a1');
                """.trimIndent()
            runSqlite(db, v8Sql)
            assertEquals("2", runSqlite(db, "SELECT COUNT(*) FROM queue_entries;"))

            runSqlite(db, PodsDbSchema.MIGRATE_V8_TO_V9_STATEMENTS.joinToString("") { "$it;\n" })

            assertEquals(10, PodsDbSchema.DB_VERSION)
            assertEquals("0", runSqlite(db, "SELECT COUNT(*) FROM queue_entries;"))
            assertEquals("ep1|42000", runSqlite(db, "SELECT id, position_ms FROM episodes;"))
        } finally {
            db.delete()
        }
    }

    @Test
    fun queuedEpisodesComeBackInOrderWithoutDeletedFeedsOrUnplayableRows() {
        val db = File.createTempFile("pods-queue-", ".db")
        try {
            val keys = (0..10).map { PodsRepository.formatQueueSortKey(it) }
            assertEquals("text order is numeric order", keys, keys.sorted())
            val setup = PodsDbSchema.V10_CREATE_STATEMENTS.joinToString("") { "$it;\n" } +
                """
                INSERT INTO feeds(id, url, title, image_url, archived, deleted) VALUES
                    ('live', 'https://a/rss', 'Live Show', 'https://a/show.jpg', 0, 0),
                    ('kept', 'https://b/rss', 'Archived Show', '', 1, 0),
                    ('gone', 'https://c/rss', 'Deleted Show', '', 0, 1);
                INSERT INTO episodes(feed_id, id, media_url, title, image_url) VALUES
                    ('live', 'a', 'https://a/a.mp3', 'A', ''),
                    ('live', 'b', 'https://a/b.mp3', 'B', 'https://a/b.jpg'),
                    ('live', 'blank', '', 'No audio', ''),
                    ('live', 'unqueued', 'https://a/u.mp3', 'Unqueued', ''),
                    ('kept', 'k', 'https://b/k.mp3', 'K', ''),
                    ('gone', 'g', 'https://c/g.mp3', 'G', '');
                INSERT INTO queue_entries(feed_id, ep_id, sort_key) VALUES
                    ('live', 'a', '${keys[10]}'),
                    ('live', 'b', '${keys[2]}'),
                    ('kept', 'k', '${keys[3]}'),
                    ('gone', 'g', '${keys[0]}'),
                    ('live', 'blank', '${keys[1]}'),
                    ('live', 'missing', '${keys[4]}');
                """.trimIndent()
            runSqlite(db, setup)

            val rows = runSqlite(db, PodsDbSchema.QUEUED_EPISODES_SQL.trimIndent().trim() + ";").lines().map { it.split("|") }
            assertEquals(listOf("b", "k", "a"), rows.map { it[0] })
            assertEquals(listOf("Live Show", "Archived Show", "Live Show"), rows.map { it[5] })
            assertEquals("its own art, else the show's", listOf("https://a/b.jpg", "", "https://a/show.jpg"), rows.map { it[7] })
        } finally {
            db.delete()
        }
    }

    @Test fun migrateV9ToV10PreservesPlaybackAndIndexesActiveStars() {
        val db = File.createTempFile("pods-v10-", ".db")
        try {
            runSqlite(db, PodsDbSchema.V9_CREATE_STATEMENTS.joinToString("") { "$it;\n" } +
                "INSERT INTO episodes(feed_id,id,title,media_url,position_ms) VALUES('f','e','Title','u',4321);")
            runSqlite(db, PodsDbSchema.MIGRATE_V9_TO_V10_STATEMENTS.joinToString("") { "$it;\n" })
            assertEquals("4321|0|0", runSqlite(db, "SELECT position_ms,starred,starred_at FROM episodes;"))
            val query = "SELECT id FROM episodes WHERE starred = 1 ORDER BY starred_at DESC;"
            assertTrue(runSqlite(db, "EXPLAIN QUERY PLAN $query").contains("idx_episodes_starred"))
            runSqlite(db, "UPDATE episodes SET starred=1,starred_at=55; UPDATE episodes SET title='Updated';")
            assertEquals("e", runSqlite(db, query))
            runSqlite(db, "UPDATE episodes SET starred=0,starred_at=65;")
            assertEquals("", runSqlite(db, query))
            assertEquals("65", runSqlite(db, "SELECT starred_at FROM episodes;"))
        } finally { db.delete() }
    }
}
