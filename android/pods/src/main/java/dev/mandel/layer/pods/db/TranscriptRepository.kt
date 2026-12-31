package dev.mandel.layer.pods.db

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import dev.mandel.layer.pods.model.AudioTimeRange
import dev.mandel.layer.pods.model.EpisodeQuote
import dev.mandel.layer.pods.model.EpisodeTranscriptMeta
import dev.mandel.layer.pods.model.TranscriptCue
import dev.mandel.layer.pods.model.TranscriptProvenance
import dev.mandel.layer.pods.model.TranscriptSource
import dev.mandel.layer.pods.model.TranscriptStatus
import dev.mandel.layer.pods.sync.Keys
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONArray
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class AutoTranscribeRunEntry(
    val nightKey: String,
    val feedId: String,
    val epId: String,
    val startedAt: Long,
    val finishedAt: Long?,
    val result: String?,
)

data class QuoteActivitySignal(
    val hasSavedQuote: Boolean,
    val hasCopiedQuote: Boolean,
)

/**
 * Dedicated SQLite v8 repository for episode transcripts, publisher sources, local quotes,
 * quote copy signals, and the nightly auto-transcribe ledger.
 *
 * Strictly isolated from [PodsRepository.changes] and [dev.mandel.layer.pods.model.PodsStateCache]:
 * streaming ASR chunk writes notify ONLY observers of the affected `(feedId, epId)` so Home and
 * Show screens never recompose or re-query during transcription.
 */
class TranscriptRepository(private val helper: PodsDbHelper) {

    private val writeLock = Any()
    private val episodeFlows = ConcurrentHashMap<String, MutableSharedFlow<Unit>>()

    private fun db(): SQLiteDatabase = helper.writableDatabase
    private fun rdb(): SQLiteDatabase = helper.readableDatabase

    private fun episodeKey(feedId: String, epId: String): String = Keys.queueId(feedId, epId)

    private fun flowFor(feedId: String, epId: String): MutableSharedFlow<Unit> =
        episodeFlows.computeIfAbsent(episodeKey(feedId, epId)) {
            MutableSharedFlow(extraBufferCapacity = 8)
        }

    fun observeEpisodeUpdates(feedId: String, epId: String): Flow<Unit> =
        flowFor(feedId, epId).asSharedFlow()

    private fun notifyEpisode(feedId: String, epId: String) {
        episodeFlows[episodeKey(feedId, epId)]?.tryEmit(Unit)
    }

    // -------------------------------------------------------------------------
    // Publisher Transcript Sources (`episode_transcript_sources`)
    // -------------------------------------------------------------------------

    fun getTranscriptSources(feedId: String, epId: String): List<TranscriptSource> {
        val out = mutableListOf<TranscriptSource>()
        rdb().rawQuery(
            """
            SELECT url, mime, language, rel, etag, last_modified
            FROM episode_transcript_sources
            WHERE feed_id = ? AND ep_id = ?
            ORDER BY url ASC
            """.trimIndent(),
            arrayOf(feedId, epId),
        ).use { c ->
            while (c.moveToNext()) {
                out += TranscriptSource(
                    url = c.getString(0),
                    mime = c.getString(1),
                    language = c.getString(2),
                    rel = c.getString(3),
                    etag = c.getString(4),
                    lastModified = c.getString(5),
                )
            }
        }
        return out
    }

    fun getSourcesByMediaIds(pairs: Collection<Pair<String, String>>): Map<String, List<TranscriptSource>> {
        if (pairs.isEmpty()) return emptyMap()
        val out = HashMap<String, MutableList<TranscriptSource>>(pairs.size)
        val d = rdb()
        for ((feedId, epId) in pairs) {
            val key = episodeKey(feedId, epId)
            d.rawQuery(
                """
                SELECT url, mime, language, rel, etag, last_modified
                FROM episode_transcript_sources
                WHERE feed_id = ? AND ep_id = ?
                ORDER BY url ASC
                """.trimIndent(),
                arrayOf(feedId, epId),
            ).use { c ->
                while (c.moveToNext()) {
                    out.getOrPut(key) { mutableListOf() }.add(
                        TranscriptSource(
                            url = c.getString(0),
                            mime = c.getString(1),
                            language = c.getString(2),
                            rel = c.getString(3),
                            etag = c.getString(4),
                            lastModified = c.getString(5),
                        ),
                    )
                }
            }
        }
        return out
    }

    fun updateSourceCacheHeaders(
        feedId: String,
        epId: String,
        url: String,
        etag: String?,
        lastModified: String?,
    ) {
        synchronized(writeLock) {
            val cv = ContentValues().apply {
                if (etag != null) put("etag", etag)
                if (lastModified != null) put("last_modified", lastModified)
            }
            if (cv.size() > 0) {
                db().update(
                    "episode_transcript_sources",
                    cv,
                    "feed_id = ? AND ep_id = ? AND url = ?",
                    arrayOf(feedId, epId, url),
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // Transcript Metadata & Segments
    // -------------------------------------------------------------------------

    fun getTranscriptMeta(feedId: String, epId: String): EpisodeTranscriptMeta? =
        rdb().rawQuery(
            """
            SELECT feed_id, ep_id, source, source_key, language, model_id, model_revision,
                   media_fingerprint, status, timed, duration_ms, covered_ms, coverage_json,
                   generation, auto_blocked, last_error, updated_at
            FROM episode_transcripts
            WHERE feed_id = ? AND ep_id = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(feedId, epId),
        ).use { c ->
            if (!c.moveToFirst()) null else cursorToMeta(c)
        }

    fun getTranscriptMetaByMediaIds(pairs: Collection<Pair<String, String>>): Map<String, EpisodeTranscriptMeta> {
        if (pairs.isEmpty()) return emptyMap()
        val out = HashMap<String, EpisodeTranscriptMeta>(pairs.size)
        val d = rdb()
        for ((feedId, epId) in pairs) {
            d.rawQuery(
                """
                SELECT feed_id, ep_id, source, source_key, language, model_id, model_revision,
                       media_fingerprint, status, timed, duration_ms, covered_ms, coverage_json,
                       generation, auto_blocked, last_error, updated_at
                FROM episode_transcripts
                WHERE feed_id = ? AND ep_id = ?
                LIMIT 1
                """.trimIndent(),
                arrayOf(feedId, epId),
            ).use { c ->
                if (c.moveToFirst()) {
                    val m = cursorToMeta(c)
                    out[episodeKey(feedId, epId)] = m
                }
            }
        }
        return out
    }

    internal fun hasTranscript(feedId: String, epId: String): Boolean = rdb().rawQuery(
        """SELECT 1 FROM episode_transcripts t JOIN transcript_segments s
           USING (feed_id, ep_id, generation) WHERE t.feed_id = ? AND t.ep_id = ? LIMIT 1""",
        arrayOf(feedId, epId),
    ).use { it.moveToFirst() }

    fun getTranscriptSegments(
        feedId: String,
        epId: String,
        generation: Int? = null,
    ): List<TranscriptCue> {
        val out = mutableListOf<TranscriptCue>()
        visitSegments(feedId, epId, generation) { out.add(it) }
        return out
    }

    /** Stop when the visitor returns false. Returns whether any local cues exist. */
    internal fun visitSegments(
        feedId: String,
        epId: String,
        generation: Int? = null,
        visit: (TranscriptCue) -> Boolean,
    ): Boolean {
        val gen = generation ?: getTranscriptMeta(feedId, epId)?.generation ?: return false
        rdb().rawQuery(
            """
            SELECT sort_ms, ordinal, start_ms, end_ms, speaker, text
            FROM transcript_segments
            WHERE feed_id = ? AND ep_id = ? AND generation = ?
            ORDER BY sort_ms ASC, ordinal ASC
            """.trimIndent(),
            arrayOf(feedId, epId, gen.toString()),
        ).use { c ->
            if (!c.moveToFirst()) return false
            do {
                val cue = TranscriptCue(
                    sortMs = c.getLong(0),
                    ordinal = c.getInt(1),
                    startMs = if (c.isNull(2)) null else c.getLong(2),
                    endMs = if (c.isNull(3)) null else c.getLong(3),
                    speaker = c.getString(4),
                    text = c.getString(5),
                )
            } while (visit(cue) && c.moveToNext())
            return true
        }
    }

    fun getTranscriptSnapshot(feedId: String, epId: String): Pair<EpisodeTranscriptMeta?, List<TranscriptCue>> {
        val meta = getTranscriptMeta(feedId, epId) ?: return null to emptyList()
        val cues = getTranscriptSegments(feedId, epId, meta.generation)
        return meta to cues
    }

    /**
     * Atomically installs a publisher transcript under a new `generation` before switching the
     * active metadata pointer, then deletes obsolete generations so a failed fetch never wipes
     * an existing readable transcript.
     */
    fun replacePublisherTranscriptAtomic(
        feedId: String,
        epId: String,
        sourceKey: String,
        language: String?,
        timed: Boolean,
        durationMs: Long?,
        cues: List<TranscriptCue>,
        now: Long = System.currentTimeMillis(),
    ): EpisodeTranscriptMeta {
        val saved: EpisodeTranscriptMeta
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                val existing = queryMetaLocked(d, feedId, epId)
                val nextGen = (existing?.generation ?: 0) + 1
                val insertStmt = d.compileStatement(
                    """
                    INSERT OR REPLACE INTO transcript_segments
                    (feed_id, ep_id, generation, sort_ms, ordinal, start_ms, end_ms, speaker, text)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                )
                for (cue in cues) {
                    insertStmt.clearBindings()
                    insertStmt.bindString(1, feedId)
                    insertStmt.bindString(2, epId)
                    insertStmt.bindLong(3, nextGen.toLong())
                    insertStmt.bindLong(4, cue.sortMs)
                    insertStmt.bindLong(5, cue.ordinal.toLong())
                    if (cue.startMs != null) insertStmt.bindLong(6, cue.startMs) else insertStmt.bindNull(6)
                    if (cue.endMs != null) insertStmt.bindLong(7, cue.endMs) else insertStmt.bindNull(7)
                    if (cue.speaker != null) insertStmt.bindString(8, cue.speaker) else insertStmt.bindNull(8)
                    insertStmt.bindString(9, cue.text)
                    insertStmt.executeInsert()
                }
                insertStmt.close()

                val inferredDur = durationMs?.takeIf { it > 0L }
                    ?: cues.maxOfOrNull { it.endMs ?: it.startMs ?: 0L }?.takeIf { it > 0L }
                val coverage = if (timed && inferredDur != null && inferredDur > 0L) {
                    listOf(AudioTimeRange(0L, inferredDur))
                } else emptyList()
                val coveredMs = coverage.sumOf { it.durationMs }

                val cv = ContentValues().apply {
                    put("feed_id", feedId)
                    put("ep_id", epId)
                    put("source", TranscriptProvenance.PUBLISHER.wire)
                    put("source_key", sourceKey)
                    if (language != null) put("language", language) else putNull("language")
                    putNull("model_id")
                    putNull("model_revision")
                    putNull("media_fingerprint")
                    put("status", TranscriptStatus.READY.wire)
                    put("timed", if (timed) 1 else 0)
                    if (inferredDur != null) put("duration_ms", inferredDur) else putNull("duration_ms")
                    put("covered_ms", coveredMs)
                    put("coverage_json", encodeCoverage(coverage))
                    put("generation", nextGen)
                    put("auto_blocked", 0)
                    putNull("last_error")
                    put("updated_at", now)
                }
                d.insertWithOnConflict("episode_transcripts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

                // Prune obsolete generations after pointer swap
                d.delete(
                    "transcript_segments",
                    "feed_id = ? AND ep_id = ? AND generation != ?",
                    arrayOf(feedId, epId, nextGen.toString()),
                )

                d.setTransactionSuccessful()
                saved = EpisodeTranscriptMeta(
                    feedId = feedId,
                    epId = epId,
                    source = TranscriptProvenance.PUBLISHER,
                    sourceKey = sourceKey,
                    language = language,
                    status = TranscriptStatus.READY,
                    timed = timed,
                    durationMs = inferredDur,
                    coveredMs = coveredMs,
                    coverage = coverage,
                    generation = nextGen,
                    autoBlocked = false,
                    lastError = null,
                    updatedAt = now,
                )
            } finally {
                d.endTransaction()
            }
        }
        notifyEpisode(feedId, epId)
        return saved
    }

    /**
     * Prepares or resumes an on-device ASR transcript row.
     * If the existing transcript is from a different source, model, revision, or replaced audio
     * fingerprint, bumps `generation` and resets coverage atomically so stale chunks never mix.
     */
    fun beginOrResumeOnDeviceTranscript(
        feedId: String,
        epId: String,
        sourceKey: String,
        language: String,
        modelId: String?,
        modelRevision: String?,
        mediaFingerprint: String,
        durationMs: Long?,
        initialStatus: TranscriptStatus = TranscriptStatus.QUEUED,
        clearAutoBlocked: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): EpisodeTranscriptMeta {
        val meta: EpisodeTranscriptMeta
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                val existing = queryMetaLocked(d, feedId, epId)
                val reusable = existing != null &&
                    existing.source == TranscriptProvenance.ON_DEVICE &&
                    existing.mediaFingerprint == mediaFingerprint &&
                    (modelId == null || existing.modelId == null || existing.modelId == modelId) &&
                    (modelRevision == null || existing.modelRevision == null || existing.modelRevision == modelRevision)

                val nextGen = if (reusable) existing!!.generation else (existing?.generation ?: 0) + 1
                val coverage = if (reusable) existing!!.coverage else emptyList()
                val coveredMs = if (reusable) existing!!.coveredMs else 0L
                val effDur = durationMs?.takeIf { it > 0L } ?: if (reusable) existing?.durationMs else null
                val effModelId = modelId ?: if (reusable) existing?.modelId else null
                val effModelRev = modelRevision ?: if (reusable) existing?.modelRevision else null
                val autoBlocked = if (clearAutoBlocked) false else (existing?.autoBlocked ?: false)

                if (!reusable && existing != null) {
                    d.delete(
                        "transcript_segments",
                        "feed_id = ? AND ep_id = ? AND generation != ?",
                        arrayOf(feedId, epId, nextGen.toString()),
                    )
                }

                val cv = ContentValues().apply {
                    put("feed_id", feedId)
                    put("ep_id", epId)
                    put("source", TranscriptProvenance.ON_DEVICE.wire)
                    put("source_key", sourceKey)
                    put("language", language)
                    if (effModelId != null) put("model_id", effModelId) else putNull("model_id")
                    if (effModelRev != null) put("model_revision", effModelRev) else putNull("model_revision")
                    put("media_fingerprint", mediaFingerprint)
                    put("status", initialStatus.wire)
                    put("timed", 1)
                    if (effDur != null) put("duration_ms", effDur) else putNull("duration_ms")
                    put("covered_ms", coveredMs)
                    put("coverage_json", encodeCoverage(coverage))
                    put("generation", nextGen)
                    put("auto_blocked", if (autoBlocked) 1 else 0)
                    putNull("last_error")
                    put("updated_at", now)
                }
                d.insertWithOnConflict("episode_transcripts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                d.setTransactionSuccessful()
                meta = EpisodeTranscriptMeta(
                    feedId = feedId,
                    epId = epId,
                    source = TranscriptProvenance.ON_DEVICE,
                    sourceKey = sourceKey,
                    language = language,
                    modelId = effModelId,
                    modelRevision = effModelRev,
                    mediaFingerprint = mediaFingerprint,
                    status = initialStatus,
                    timed = true,
                    durationMs = effDur,
                    coveredMs = coveredMs,
                    coverage = coverage,
                    generation = nextGen,
                    autoBlocked = autoBlocked,
                    lastError = null,
                    updatedAt = now,
                )
            } finally {
                d.endTransaction()
            }
        }
        notifyEpisode(feedId, epId)
        return meta
    }

    /**
     * Atomically commits one finalized ASR chunk interval `[range.startMs, range.endMs)`:
     * verifies `generation` matches the active transcript row (rejecting late callbacks from an
     * obsolete run), replaces cues owned by `[range.startMs, range.endMs)`, merges coverage,
     * recomputes `covered_ms`, and wakes ONLY observers of `(feedId, epId)`.
     */
    fun commitChunkAtomic(
        feedId: String,
        epId: String,
        generation: Int,
        range: AudioTimeRange,
        cues: List<TranscriptCue>,
        durationMs: Long? = null,
        modelId: String? = null,
        modelRevision: String? = null,
        now: Long = System.currentTimeMillis(),
    ): EpisodeTranscriptMeta? {
        val updated: EpisodeTranscriptMeta?
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                val cur = queryMetaLocked(d, feedId, epId)
                if (cur == null || cur.generation != generation) {
                    return null
                }

                // Delete any prior cues owned by this finalized interval [startMs, endMs)
                d.delete(
                    "transcript_segments",
                    "feed_id = ? AND ep_id = ? AND generation = ? AND sort_ms >= ? AND sort_ms < ?",
                    arrayOf(feedId, epId, generation.toString(), range.startMs.toString(), range.endMs.toString()),
                )

                if (cues.isNotEmpty()) {
                    val stmt = d.compileStatement(
                        """
                        INSERT OR REPLACE INTO transcript_segments
                        (feed_id, ep_id, generation, sort_ms, ordinal, start_ms, end_ms, speaker, text)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent(),
                    )
                    for ((idx, cue) in cues.withIndex()) {
                        stmt.clearBindings()
                        stmt.bindString(1, feedId)
                        stmt.bindString(2, epId)
                        stmt.bindLong(3, generation.toLong())
                        stmt.bindLong(4, cue.sortMs)
                        stmt.bindLong(5, (if (cue.ordinal >= 0) cue.ordinal else idx).toLong())
                        if (cue.startMs != null) stmt.bindLong(6, cue.startMs) else stmt.bindNull(6)
                        if (cue.endMs != null) stmt.bindLong(7, cue.endMs) else stmt.bindNull(7)
                        if (cue.speaker != null) stmt.bindString(8, cue.speaker) else stmt.bindNull(8)
                        stmt.bindString(9, cue.text)
                        stmt.executeInsert()
                    }
                    stmt.close()
                }

                val mergedCoverage = mergeRanges(cur.coverage + range)
                val coveredMs = mergedCoverage.sumOf { it.durationMs }
                val effDur = durationMs?.takeIf { it > 0L } ?: cur.durationMs
                val effModelId = modelId ?: cur.modelId
                val effModelRev = modelRevision ?: cur.modelRevision

                val cv = ContentValues().apply {
                    put("covered_ms", coveredMs)
                    put("coverage_json", encodeCoverage(mergedCoverage))
                    if (effDur != null) put("duration_ms", effDur)
                    if (effModelId != null) put("model_id", effModelId)
                    if (effModelRev != null) put("model_revision", effModelRev)
                    put("status", TranscriptStatus.RUNNING.wire)
                    putNull("last_error")
                    put("updated_at", now)
                }
                d.update(
                    "episode_transcripts",
                    cv,
                    "feed_id = ? AND ep_id = ? AND generation = ?",
                    arrayOf(feedId, epId, generation.toString()),
                )
                d.setTransactionSuccessful()
                updated = cur.copy(
                    durationMs = effDur,
                    modelId = effModelId,
                    modelRevision = effModelRev,
                    coveredMs = coveredMs,
                    coverage = mergedCoverage,
                    status = TranscriptStatus.RUNNING,
                    lastError = null,
                    updatedAt = now,
                )
            } finally {
                d.endTransaction()
            }
        }
        if (updated != null) {
            notifyEpisode(feedId, epId)
        }
        return updated
    }

    fun updateStatus(
        feedId: String,
        epId: String,
        status: TranscriptStatus,
        generation: Int? = null,
        lastError: String? = null,
        autoBlocked: Boolean? = null,
        durationMs: Long? = null,
        modelId: String? = null,
        modelRevision: String? = null,
        source: TranscriptProvenance = TranscriptProvenance.ON_DEVICE,
        sourceKey: String = "on_device",
        now: Long = System.currentTimeMillis(),
    ) {
        synchronized(writeLock) {
            val d = db()
            val existing = queryMetaLocked(d, feedId, epId)
            if (existing == null) {
                val cv = ContentValues().apply {
                    put("feed_id", feedId)
                    put("ep_id", epId)
                    put("source", source.wire)
                    put("source_key", sourceKey)
                    if (modelId != null) put("model_id", modelId) else putNull("model_id")
                    if (modelRevision != null) put("model_revision", modelRevision) else putNull("model_revision")
                    put("status", status.wire)
                    put("timed", 1)
                    if (durationMs != null && durationMs > 0L) put("duration_ms", durationMs) else putNull("duration_ms")
                    put("covered_ms", 0L)
                    put("coverage_json", "[]")
                    put("generation", 1)
                    put("auto_blocked", if (autoBlocked == true) 1 else 0)
                    if (lastError != null) put("last_error", lastError) else putNull("last_error")
                    put("updated_at", now)
                }
                d.insertWithOnConflict("episode_transcripts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            } else {
                if (generation != null && existing.generation != generation) return
                val cv = ContentValues().apply {
                    put("status", status.wire)
                    if (lastError != null) put("last_error", lastError) else putNull("last_error")
                    if (autoBlocked != null) put("auto_blocked", if (autoBlocked) 1 else 0)
                    if (durationMs != null && durationMs > 0L) put("duration_ms", durationMs)
                    if (modelId != null) put("model_id", modelId)
                    if (modelRevision != null) put("model_revision", modelRevision)
                    put("updated_at", now)
                }
                d.update("episode_transcripts", cv, "feed_id = ? AND ep_id = ?", arrayOf(feedId, epId))
            }
        }
        notifyEpisode(feedId, epId)
    }

    /**
     * Startup hygiene: any transcript left in an active in-flight state (`RUNNING`, `QUEUED`,
     * `FETCHING`, `WAITING_AUDIO`) across process death becomes resumable (`PAUSED` if coverage
     * exists, else `NONE`) so no UI is stuck showing a phantom spinner.
     */
    fun recoverInterruptedJobs(now: Long = System.currentTimeMillis()): Int {
        var count = 0
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                val cvPaused = ContentValues().apply {
                    put("status", TranscriptStatus.PAUSED.wire)
                    put("updated_at", now)
                }
                count += d.update(
                    "episode_transcripts",
                    cvPaused,
                    "status IN (?, ?, ?, ?) AND covered_ms > 0",
                    arrayOf(
                        TranscriptStatus.RUNNING.wire,
                        TranscriptStatus.QUEUED.wire,
                        TranscriptStatus.FETCHING.wire,
                        TranscriptStatus.WAITING_AUDIO.wire,
                    ),
                )
                val cvNone = ContentValues().apply {
                    put("status", TranscriptStatus.NONE.wire)
                    put("updated_at", now)
                }
                count += d.update(
                    "episode_transcripts",
                    cvNone,
                    "status IN (?, ?, ?, ?) AND covered_ms <= 0",
                    arrayOf(
                        TranscriptStatus.RUNNING.wire,
                        TranscriptStatus.QUEUED.wire,
                        TranscriptStatus.FETCHING.wire,
                        TranscriptStatus.WAITING_AUDIO.wire,
                    ),
                )
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        return count
    }

    /** Deletes transcript metadata and segments for an episode while keeping saved quotes intact. */
    fun deleteTranscript(feedId: String, epId: String) {
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                d.delete("transcript_segments", "feed_id = ? AND ep_id = ?", arrayOf(feedId, epId))
                d.delete("episode_transcripts", "feed_id = ? AND ep_id = ?", arrayOf(feedId, epId))
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        notifyEpisode(feedId, epId)
    }

    /**
     * Evicts oldest auto-generated transcripts (`source_key = 'auto_on_device'`) when total
     * automatic transcript text storage exceeds [maxBytes] (100 MB soft cap).
     * Never evicts manual transcripts or saved quotes.
     */
    fun enforceAutomaticRetentionBudget(maxBytes: Long = DEFAULT_AUTO_RETENTION_CAP_BYTES): Int {
        var evicted = 0
        val notified = mutableListOf<Pair<String, String>>()
        synchronized(writeLock) {
            val d = db()
            val candidates = mutableListOf<Triple<String, String, Long>>()
            var totalBytes = 0L
            d.rawQuery(
                """
                SELECT t.feed_id, t.ep_id, COALESCE(SUM(LENGTH(s.text)), 0) AS text_bytes
                FROM episode_transcripts t
                LEFT JOIN transcript_segments s
                  ON s.feed_id = t.feed_id AND s.ep_id = t.ep_id AND s.generation = t.generation
                WHERE t.source_key = ?
                GROUP BY t.feed_id, t.ep_id
                ORDER BY t.updated_at ASC
                """.trimIndent(),
                arrayOf(SOURCE_KEY_AUTO_ON_DEVICE),
            ).use { c ->
                while (c.moveToNext()) {
                    val est = (c.getLong(2) * 3L) / 2L // include SQLite B-tree overhead
                    totalBytes += est
                    candidates += Triple(c.getString(0), c.getString(1), est)
                }
            }
            if (totalBytes <= maxBytes) return 0
            d.beginTransactionNonExclusive()
            try {
                for ((fid, eid, est) in candidates) {
                    if (totalBytes <= maxBytes) break
                    d.delete("transcript_segments", "feed_id = ? AND ep_id = ?", arrayOf(fid, eid))
                    d.delete("episode_transcripts", "feed_id = ? AND ep_id = ?", arrayOf(fid, eid))
                    totalBytes -= est
                    evicted++
                    notified += fid to eid
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        for ((fid, eid) in notified) notifyEpisode(fid, eid)
        return evicted
    }

    // -------------------------------------------------------------------------
    // Local Quotes & Explicit Copy Signals
    // -------------------------------------------------------------------------

    fun getQuotes(feedId: String, epId: String): List<EpisodeQuote> {
        val out = mutableListOf<EpisodeQuote>()
        rdb().rawQuery(
            """
            SELECT quote_id, feed_id, ep_id, start_ms, end_ms, display_ms, body,
                   episode_title, show_title, source_key, created_at, updated_at, deleted_at
            FROM episode_quotes
            WHERE feed_id = ? AND ep_id = ? AND deleted_at IS NULL
            ORDER BY created_at DESC
            """.trimIndent(),
            arrayOf(feedId, epId),
        ).use { c ->
            while (c.moveToNext()) out += cursorToQuote(c)
        }
        return out
    }

    fun getAllQuotes(includeDeleted: Boolean = false): List<EpisodeQuote> {
        val where = if (includeDeleted) "" else "WHERE deleted_at IS NULL"
        val out = mutableListOf<EpisodeQuote>()
        rdb().rawQuery(
            """
            SELECT quote_id, feed_id, ep_id, start_ms, end_ms, display_ms, body,
                   episode_title, show_title, source_key, created_at, updated_at, deleted_at
            FROM episode_quotes
            $where
            ORDER BY created_at DESC
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) out += cursorToQuote(c)
        }
        return out
    }

    fun saveQuote(
        feedId: String,
        epId: String,
        body: String,
        episodeTitle: String,
        showTitle: String,
        startMs: Long? = null,
        endMs: Long? = null,
        displayMs: Long? = null,
        sourceKey: String? = null,
        now: Long = System.currentTimeMillis(),
    ): EpisodeQuote {
        val trimmed = truncateUtf8(body.trim(), MAX_QUOTE_BODY_BYTES)
        val quote = EpisodeQuote(
            quoteId = UUID.randomUUID().toString(),
            feedId = feedId,
            epId = epId,
            startMs = startMs,
            endMs = endMs,
            displayMs = displayMs,
            body = trimmed,
            episodeTitle = episodeTitle,
            showTitle = showTitle,
            sourceKey = sourceKey,
            createdAt = now,
            updatedAt = now,
            deletedAt = null,
        )
        synchronized(writeLock) {
            val cv = ContentValues().apply {
                put("quote_id", quote.quoteId)
                put("feed_id", quote.feedId)
                put("ep_id", quote.epId)
                if (quote.startMs != null) put("start_ms", quote.startMs) else putNull("start_ms")
                if (quote.endMs != null) put("end_ms", quote.endMs) else putNull("end_ms")
                if (quote.displayMs != null) put("display_ms", quote.displayMs) else putNull("display_ms")
                put("body", quote.body)
                put("episode_title", quote.episodeTitle)
                put("show_title", quote.showTitle)
                if (quote.sourceKey != null) put("source_key", quote.sourceKey) else putNull("source_key")
                put("created_at", quote.createdAt)
                put("updated_at", quote.updatedAt)
                putNull("deleted_at")
            }
            db().insertWithOnConflict("episode_quotes", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
        notifyEpisode(feedId, epId)
        return quote
    }

    /** Soft-deletes a quote with `deleted_at` tombstone so Undo restores it losslessly. */
    fun deleteQuote(quoteId: String, now: Long = System.currentTimeMillis()): Pair<String, String>? {
        var pair: Pair<String, String>? = null
        synchronized(writeLock) {
            val d = db()
            d.rawQuery("SELECT feed_id, ep_id FROM episode_quotes WHERE quote_id = ?", arrayOf(quoteId)).use { c ->
                if (c.moveToFirst()) pair = c.getString(0) to c.getString(1)
            }
            val cv = ContentValues().apply {
                put("deleted_at", now)
                put("updated_at", now)
            }
            d.update("episode_quotes", cv, "quote_id = ?", arrayOf(quoteId))
        }
        pair?.let { notifyEpisode(it.first, it.second) }
        return pair
    }

    fun restoreQuote(quoteId: String, now: Long = System.currentTimeMillis()): Pair<String, String>? {
        var pair: Pair<String, String>? = null
        synchronized(writeLock) {
            val d = db()
            d.rawQuery("SELECT feed_id, ep_id FROM episode_quotes WHERE quote_id = ?", arrayOf(quoteId)).use { c ->
                if (c.moveToFirst()) pair = c.getString(0) to c.getString(1)
            }
            val cv = ContentValues().apply {
                putNull("deleted_at")
                put("updated_at", now)
            }
            d.update("episode_quotes", cv, "quote_id = ?", arrayOf(quoteId))
        }
        pair?.let { notifyEpisode(it.first, it.second) }
        return pair
    }

    /**
     * Losslessly imports saved quotes from a Pods backup in one SQLite transaction (P10).
     * Inserts missing quotes and updates existing quotes only when `imported.updatedAt > local.updatedAt`
     * (idempotent on re-import; never regresses newer local edits or tombstones).
     */
    fun importQuotesBatch(quotes: List<EpisodeQuote>): Int {
        if (quotes.isEmpty()) return 0
        var importedCount = 0
        val notified = LinkedHashSet<Pair<String, String>>()
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                for (q in quotes) {
                    val body = truncateUtf8(q.body.trim(), MAX_QUOTE_BODY_BYTES)
                    if (q.quoteId.isBlank() || q.feedId.isBlank() || q.epId.isBlank() || body.isBlank()) continue
                    val existingUpdatedAt = d.rawQuery(
                        "SELECT updated_at FROM episode_quotes WHERE quote_id = ? LIMIT 1",
                        arrayOf(q.quoteId),
                    ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
                    if (existingUpdatedAt != null && q.updatedAt <= existingUpdatedAt) continue

                    val cv = ContentValues().apply {
                        put("quote_id", q.quoteId)
                        put("feed_id", q.feedId)
                        put("ep_id", q.epId)
                        if (q.startMs != null) put("start_ms", q.startMs) else putNull("start_ms")
                        if (q.endMs != null) put("end_ms", q.endMs) else putNull("end_ms")
                        if (q.displayMs != null) put("display_ms", q.displayMs) else putNull("display_ms")
                        put("body", body)
                        put("episode_title", q.episodeTitle)
                        put("show_title", q.showTitle)
                        if (q.sourceKey != null) put("source_key", q.sourceKey) else putNull("source_key")
                        put("created_at", q.createdAt)
                        put("updated_at", q.updatedAt)
                        putNull("deleted_at")
                    }
                    d.insertWithOnConflict("episode_quotes", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    importedCount++
                    notified += q.feedId to q.epId
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        for ((fid, eid) in notified) notifyEpisode(fid, eid)
        return importedCount
    }

    /** Records an explicit "Copy quote" action (never passive clipboard monitoring). */
    fun recordQuoteCopy(feedId: String, epId: String, now: Long = System.currentTimeMillis()) {
        synchronized(writeLock) {
            db().execSQL(
                """
                INSERT INTO episode_quote_activity(feed_id, ep_id, copy_count, last_copy_at)
                VALUES (?, ?, 1, ?)
                ON CONFLICT(feed_id, ep_id) DO UPDATE SET
                    copy_count = copy_count + 1,
                    last_copy_at = excluded.last_copy_at
                """.trimIndent(),
                arrayOf<Any>(feedId, epId, now),
            )
        }
    }

    /** Returns per-episode saved/copied quote indicators for TasteEvidenceBuilder (cap 1 per episode). */
    fun getQuoteSignals(sinceMs: Long): Map<String, QuoteActivitySignal> {
        val saved = HashSet<String>()
        val copied = HashSet<String>()
        val d = rdb()
        d.rawQuery(
            "SELECT DISTINCT feed_id, ep_id FROM episode_quotes WHERE deleted_at IS NULL AND created_at >= ?",
            arrayOf(sinceMs.toString()),
        ).use { c ->
            while (c.moveToNext()) saved += episodeKey(c.getString(0), c.getString(1))
        }
        d.rawQuery(
            "SELECT feed_id, ep_id FROM episode_quote_activity WHERE copy_count > 0 AND last_copy_at >= ?",
            arrayOf(sinceMs.toString()),
        ).use { c ->
            while (c.moveToNext()) copied += episodeKey(c.getString(0), c.getString(1))
        }
        val allKeys = saved + copied
        return allKeys.associateWith { k ->
            QuoteActivitySignal(hasSavedQuote = k in saved, hasCopiedQuote = k in copied)
        }
    }

    // -------------------------------------------------------------------------
    // Nightly Auto-Transcribe Ledger (`auto_transcribe_runs`)
    // -------------------------------------------------------------------------

    fun getNightRuns(nightKey: String): List<AutoTranscribeRunEntry> {
        val out = mutableListOf<AutoTranscribeRunEntry>()
        rdb().rawQuery(
            """
            SELECT night_key, feed_id, ep_id, started_at, finished_at, result
            FROM auto_transcribe_runs
            WHERE night_key = ?
            ORDER BY started_at ASC
            """.trimIndent(),
            arrayOf(nightKey),
        ).use { c ->
            while (c.moveToNext()) {
                out += AutoTranscribeRunEntry(
                    nightKey = c.getString(0),
                    feedId = c.getString(1),
                    epId = c.getString(2),
                    startedAt = c.getLong(3),
                    finishedAt = if (c.isNull(4)) null else c.getLong(4),
                    result = c.getString(5),
                )
            }
        }
        return out
    }

    /**
     * Atomically reserves a slot for `(nightKey, feedId, epId)`.
     * Retrying the same episode reuses its existing slot; distinct episodes are capped at [maxDistinctPerNight].
     */
    fun reserveNightSlot(
        nightKey: String,
        feedId: String,
        epId: String,
        maxDistinctPerNight: Int = 3,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                val exists = d.rawQuery(
                    "SELECT 1 FROM auto_transcribe_runs WHERE night_key = ? AND feed_id = ? AND ep_id = ? LIMIT 1",
                    arrayOf(nightKey, feedId, epId),
                ).use { it.moveToFirst() }
                if (exists) {
                    d.setTransactionSuccessful()
                    return true
                }
                val used = d.rawQuery(
                    "SELECT COUNT(*) FROM auto_transcribe_runs WHERE night_key = ?",
                    arrayOf(nightKey),
                ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
                if (used >= maxDistinctPerNight) {
                    return false
                }
                val cv = ContentValues().apply {
                    put("night_key", nightKey)
                    put("feed_id", feedId)
                    put("ep_id", epId)
                    put("started_at", now)
                }
                d.insertWithOnConflict("auto_transcribe_runs", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                d.setTransactionSuccessful()
                return true
            } finally {
                d.endTransaction()
            }
        }
    }

    fun finishNightSlot(
        nightKey: String,
        feedId: String,
        epId: String,
        result: String,
        now: Long = System.currentTimeMillis(),
    ) {
        synchronized(writeLock) {
            val cv = ContentValues().apply {
                put("finished_at", now)
                put("result", result)
            }
            db().update(
                "auto_transcribe_runs",
                cv,
                "night_key = ? AND feed_id = ? AND ep_id = ?",
                arrayOf(nightKey, feedId, epId),
            )
        }
    }

    fun pruneOldNightRuns(olderThanMs: Long) {
        synchronized(writeLock) {
            db().delete("auto_transcribe_runs", "started_at < ?", arrayOf(olderThanMs.toString()))
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun queryMetaLocked(d: SQLiteDatabase, feedId: String, epId: String): EpisodeTranscriptMeta? =
        d.rawQuery(
            """
            SELECT feed_id, ep_id, source, source_key, language, model_id, model_revision,
                   media_fingerprint, status, timed, duration_ms, covered_ms, coverage_json,
                   generation, auto_blocked, last_error, updated_at
            FROM episode_transcripts
            WHERE feed_id = ? AND ep_id = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(feedId, epId),
        ).use { c ->
            if (!c.moveToFirst()) null else cursorToMeta(c)
        }

    private fun cursorToMeta(c: Cursor): EpisodeTranscriptMeta = EpisodeTranscriptMeta(
        feedId = c.getString(0),
        epId = c.getString(1),
        source = TranscriptProvenance.fromWire(c.getString(2)),
        sourceKey = c.getString(3),
        language = c.getString(4),
        modelId = c.getString(5),
        modelRevision = c.getString(6),
        mediaFingerprint = c.getString(7),
        status = TranscriptStatus.fromWire(c.getString(8)),
        timed = c.getInt(9) != 0,
        durationMs = if (c.isNull(10)) null else c.getLong(10),
        coveredMs = c.getLong(11),
        coverage = decodeCoverage(c.getString(12)),
        generation = c.getInt(13),
        autoBlocked = c.getInt(14) != 0,
        lastError = c.getString(15),
        updatedAt = c.getLong(16),
    )

    private fun cursorToQuote(c: Cursor): EpisodeQuote = EpisodeQuote(
        quoteId = c.getString(0),
        feedId = c.getString(1),
        epId = c.getString(2),
        startMs = if (c.isNull(3)) null else c.getLong(3),
        endMs = if (c.isNull(4)) null else c.getLong(4),
        displayMs = if (c.isNull(5)) null else c.getLong(5),
        body = c.getString(6),
        episodeTitle = c.getString(7),
        showTitle = c.getString(8),
        sourceKey = c.getString(9),
        createdAt = c.getLong(10),
        updatedAt = c.getLong(11),
        deletedAt = if (c.isNull(12)) null else c.getLong(12),
    )

    companion object {
        const val SOURCE_KEY_MANUAL_ON_DEVICE = "manual_on_device"
        const val SOURCE_KEY_AUTO_ON_DEVICE = "auto_on_device"
        const val DEFAULT_AUTO_RETENTION_CAP_BYTES = 100L * 1024L * 1024L
        const val MAX_QUOTE_BODY_BYTES = 4096

        fun mergeRanges(ranges: List<AudioTimeRange>, clampEndMs: Long? = null): List<AudioTimeRange> {
            val valid = ranges.mapNotNull { r ->
                val s = r.startMs.coerceAtLeast(0L)
                val rawE = r.endMs.coerceAtLeast(s)
                val e = if (clampEndMs != null && clampEndMs > 0L) minOf(rawE, clampEndMs) else rawE
                if (e > s) AudioTimeRange(s, e) else null
            }.sortedWith(compareBy<AudioTimeRange> { it.startMs }.thenBy { it.endMs })
            if (valid.isEmpty()) return emptyList()
            val merged = mutableListOf(valid.first())
            for (i in 1 until valid.size) {
                val cur = valid[i]
                val last = merged.last()
                if (cur.startMs <= last.endMs) {
                    if (cur.endMs > last.endMs) {
                        merged[merged.lastIndex] = AudioTimeRange(last.startMs, cur.endMs)
                    }
                } else {
                    merged += cur
                }
            }
            return merged
        }

        fun encodeCoverage(ranges: List<AudioTimeRange>): String {
            val arr = JSONArray()
            for (r in mergeRanges(ranges)) {
                arr.put(JSONArray().put(r.startMs).put(r.endMs))
            }
            return arr.toString()
        }

        fun decodeCoverage(json: String?): List<AudioTimeRange> {
            if (json.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(json)
                val list = ArrayList<AudioTimeRange>(arr.length())
                for (i in 0 until arr.length()) {
                    val pair = arr.optJSONArray(i) ?: continue
                    if (pair.length() < 2) continue
                    val s = pair.optLong(0, -1L)
                    val e = pair.optLong(1, -1L)
                    if (s >= 0L && e > s) list += AudioTimeRange(s, e)
                }
                mergeRanges(list)
            }.getOrDefault(emptyList())
        }

        internal fun truncateUtf8(text: String, maxBytes: Int): String {
            if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
            val sb = StringBuilder()
            var used = 0
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val charLen = Character.charCount(cp)
                val s = text.substring(i, i + charLen)
                val b = s.toByteArray(Charsets.UTF_8).size
                if (used + b > maxBytes) break
                sb.append(s)
                used += b
                i += charLen
            }
            return sb.toString().trimEnd()
        }
    }
}
