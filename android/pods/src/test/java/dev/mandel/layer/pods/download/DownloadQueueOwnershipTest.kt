package dev.mandel.layer.pods.download

import dev.mandel.layer.pods.db.PodsDbSchema
import dev.mandel.layer.pods.model.DownloadOrigin
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class DownloadQueueOwnershipTest {

    private fun downloadedEp(
        id: String,
        origin: DownloadOrigin,
        feedId: String = "f1",
    ) = Episode(
        id = id,
        feedId = feedId,
        mediaUrl = "https://cdn.example/$id.mp3",
        title = "Ep $id",
        downloadState = DownloadState.DOWNLOADED,
        downloadOrigin = origin,
        localPath = "/tmp/${feedId}_$id.audio",
    )

    @Test
    fun trimKeepCountTrimsOnlyAutoDownloadsAndProtectsManualAndLoadedEpisodes() {
        val downloaded = listOf(
            downloadedEp("ep1", DownloadOrigin.AUTO),
            downloadedEp("ep2", DownloadOrigin.MANUAL),
            downloadedEp("ep3", DownloadOrigin.AUTO),
            downloadedEp("ep4", DownloadOrigin.AUTO), // currently loaded!
            downloadedEp("ep5", DownloadOrigin.MANUAL),
            downloadedEp("ep6", DownloadOrigin.AUTO),
        )

        val toDelete = selectAutoTrimCandidates(
            downloaded = downloaded,
            keepCount = 2,
            protectedMediaIds = setOf("f1.ep4"),
        )

        // Auto episodes in order: ep1, ep3 (kept), ep4 (protected/loaded!), ep6 (trimmed!)
        // Manual episodes ep2 & ep5 MUST NEVER be deleted!
        assertEquals(listOf("ep6"), toDelete.map { it.id })
    }

    @Test
    fun downloadOriginWireRoundTripsAutoManualAndAutoCache() {
        assertEquals(DownloadOrigin.AUTO, DownloadOrigin.fromWire("AUTO"))
        assertEquals(DownloadOrigin.AUTO, DownloadOrigin.fromWire("auto"))
        assertEquals(DownloadOrigin.MANUAL, DownloadOrigin.fromWire("MANUAL"))
        assertEquals(DownloadOrigin.AUTO_CACHE, DownloadOrigin.fromWire("AUTO_CACHE"))
        assertEquals(DownloadOrigin.NONE, DownloadOrigin.fromWire("NONE"))
        assertEquals(DownloadOrigin.NONE, DownloadOrigin.fromWire(null))
    }

    @Test
    fun ownershipGatePreventsTwoWorkersFromClaimingSameEpisodeConcurrently() {
        val gate = DownloadOwnershipGate()
        assertTrue(gate.tryAcquire("f1.ep1", "worker-manual"))
        // Second worker MUST NOT acquire the same mediaId (prevents concurrent .part writes)
        assertFalse(gate.tryAcquire("f1.ep1", "worker-auto"))
        assertTrue(gate.isOwnedBy("f1.ep1", "worker-manual"))
        assertFalse(gate.isOwnedBy("f1.ep1", "worker-auto"))
        assertEquals(setOf("f1.ep1"), gate.activeMediaIds())
        assertEquals(listOf("f1.ep1"), gate.mediaIdsOwnedBy("worker-manual"))
        assertEquals(emptyList<String>(), gate.mediaIdsOwnedBy("worker-auto"))

        // Releasing with wrong token is a no-op
        gate.release("f1.ep1", "worker-auto")
        assertTrue(gate.isOwnedBy("f1.ep1", "worker-manual"))

        // Releasing with owner token frees it for next worker
        gate.release("f1.ep1", "worker-manual")
        assertTrue(gate.tryAcquire("f1.ep1", "worker-auto"))
    }

    @Test
    fun runWithSafeForegroundHandlesBackgroundFgsRefusalWithoutAbortingAndRethrowsCancellation() = runBlocking {
        var refusedErr: Throwable? = null
        val allowedAfterIllegalState = runWithSafeForeground(
            setForegroundBlock = { throw IllegalStateException("ForegroundServiceStartNotAllowedException") },
            onForegroundRefused = { refusedErr = it },
        )
        assertFalse(allowedAfterIllegalState)
        assertTrue(refusedErr is IllegalStateException)

        val allowedAfterSecurity = runWithSafeForeground(
            setForegroundBlock = { throw SecurityException("missing FGS permission") },
        )
        assertFalse(allowedAfterSecurity)

        val allowedOk = runWithSafeForeground(setForegroundBlock = { })
        assertTrue(allowedOk)

        try {
            runWithSafeForeground(setForegroundBlock = { throw CancellationException("worker stopped") })
            fail("CancellationException must be rethrown")
        } catch (_: CancellationException) {
            // expected
        }
    }

    @Test
    fun sqliteQueuedOriginPolicyPreventsCellularManualWorkerFromClaimingWifiOnlyAutoRows() {
        val db = File.createTempFile("pods-dl-queue-policy-", ".db")
        try {
            val sql = buildString {
                for (stmt in PodsDbSchema.V8_CREATE_STATEMENTS) {
                    append(stmt).append(";\n")
                }
                append(
                    """
                    INSERT INTO feeds(id, url, title) VALUES ('f1', 'https://a/rss', 'Show');
                    INSERT INTO episodes(feed_id, id, media_url, title, published_at, download_state, download_origin)
                    VALUES ('f1', 'auto_ep', 'https://a/auto.mp3', 'Auto Ep', 2000, ${DownloadState.QUEUED.code}, 'AUTO');
                    INSERT INTO episodes(feed_id, id, media_url, title, published_at, download_state, download_origin)
                    VALUES ('f1', 'manual_ep', 'https://a/man.mp3', 'Manual Ep', 1000, ${DownloadState.QUEUED.code}, 'MANUAL');
                    INSERT INTO episodes(feed_id, id, media_url, title, published_at, download_state, download_origin)
                    VALUES ('f1', 'cache_ep', 'https://a/cache.mp3', 'Cache Ep', 3000, ${DownloadState.QUEUED.code}, 'AUTO_CACHE');
                    """.trimIndent(),
                )
            }
            runSqlite(db, sql)

            // Metered / cellular claim query (allowAuto = false): MUST select ONLY manual_ep (never auto_ep or cache_ep)
            val cellularCandidates = runSqlite(
                db,
                """
                SELECT id FROM episodes
                WHERE download_state = ${DownloadState.QUEUED.code}
                  AND download_origin NOT IN ('AUTO', 'AUTO_CACHE')
                ORDER BY CASE WHEN download_origin = 'AUTO' THEN 1 ELSE 0 END ASC, published_at DESC, id DESC;
                """.trimIndent(),
            ).lines().filter { it.isNotBlank() }
            assertEquals(listOf("manual_ep"), cellularCandidates)

            // Unmetered Wi-Fi claim query (allowAuto = true): prioritizes manual_ep, then auto_ep, never cache_ep
            val wifiCandidates = runSqlite(
                db,
                """
                SELECT id FROM episodes
                WHERE download_state = ${DownloadState.QUEUED.code}
                  AND download_origin != 'AUTO_CACHE'
                ORDER BY CASE WHEN download_origin = 'AUTO' THEN 1 ELSE 0 END ASC, published_at DESC, id DESC;
                """.trimIndent(),
            ).lines().filter { it.isNotBlank() }
            assertEquals(listOf("manual_ep", "auto_ep"), wifiCandidates)
        } finally {
            db.delete()
        }
    }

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
}
