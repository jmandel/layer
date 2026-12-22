package dev.mandel.layer.pods.db

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import dev.mandel.layer.pods.model.EpisodeAiScore
import dev.mandel.layer.pods.model.TasteProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest

/**
 * Dedicated SQLite v8 repository for the human-readable [TasteProfile] and cached
 * [EpisodeAiScore] entries (both `"cloud"` and `"local"` overnight passes).
 */
class TasteRepository(private val helper: PodsDbHelper) {

    private val writeLock = Any()

    private val _profile = MutableStateFlow(TasteProfile())
    val profile: StateFlow<TasteProfile> = _profile.asStateFlow()

    private val _scores = MutableStateFlow<Map<String, EpisodeAiScore>>(emptyMap())
    val scores: StateFlow<Map<String, EpisodeAiScore>> = _scores.asStateFlow()

    private fun db(): SQLiteDatabase = helper.writableDatabase
    private fun rdb(): SQLiteDatabase = helper.readableDatabase

    /** Hydrates in-memory flows from SQLite (call off the main thread during startup). */
    fun hydrate(now: Long = System.currentTimeMillis()) {
        val p = getProfile()
        _profile.value = p
        _scores.value = getValidScores(p.revision, now)
    }

    fun getProfile(): TasteProfile =
        rdb().rawQuery(
            """
            SELECT manual_text, learned_text, updated_at, revision, reset_at,
                   manual_updated_at, learned_updated_at, learned_from_revision
            FROM taste_profile WHERE id = 1 LIMIT 1
            """.trimIndent(),
            null,
        ).use { c ->
            if (!c.moveToFirst()) return TasteProfile()
            TasteProfile(
                manualText = c.getString(0).orEmpty(),
                learnedText = c.getString(1).orEmpty(),
                updatedAt = c.getLong(2),
                revision = c.getString(3).orEmpty(),
                resetAt = c.getLong(4),
                manualUpdatedAt = c.getLong(5),
                learnedUpdatedAt = c.getLong(6),
                learnedFromRevision = c.getString(7),
            )
        }

    /**
     * Saves user edits to manual and/or learned sections, enforcing the 2,048-byte UTF-8 budget
     * with priority reserved for `manualText`. Clears stale AI scores immediately when the
     * effective profile revision changes.
     */
    fun saveProfile(
        manualText: String,
        learnedText: String,
        now: Long = System.currentTimeMillis(),
    ): TasteProfile {
        val saved: TasteProfile
        val revisionChanged: Boolean
        synchronized(writeLock) {
            val cur = getProfile()
            val (boundedManual, boundedLearned) = enforceSizeBudget(manualText.trim(), learnedText.trim())
            val nextRev = computeRevision(boundedManual, boundedLearned)
            revisionChanged = nextRev != cur.revision
            val manualChanged = boundedManual != cur.manualText
            val learnedChanged = boundedLearned != cur.learnedText
            val manualTs = if (manualChanged) now else cur.manualUpdatedAt
            val learnedTs = if (learnedChanged) now else cur.learnedUpdatedAt
            val updatedAt = if (manualChanged || learnedChanged) now else cur.updatedAt

            saved = TasteProfile(
                manualText = boundedManual,
                learnedText = boundedLearned,
                updatedAt = updatedAt,
                revision = nextRev,
                resetAt = cur.resetAt,
                manualUpdatedAt = manualTs,
                learnedUpdatedAt = learnedTs,
                learnedFromRevision = if (learnedChanged) cur.revision.takeIf { it.isNotEmpty() } else cur.learnedFromRevision,
            )
            persistProfileLocked(db(), saved, clearScores = revisionChanged)
        }
        _profile.value = saved
        if (revisionChanged) {
            _scores.value = emptyMap()
        }
        return saved
    }

    /**
     * Applies an AI-generated `learnedText` proposal only if [expectedBaseRevision] still matches
     * the current profile revision (rejecting stale updates if the user edited the profile while
     * inference was running). Never touches `manualText`.
     */
    fun applyLearnedProposal(
        proposedLearnedText: String,
        expectedBaseRevision: String,
        now: Long = System.currentTimeMillis(),
    ): TasteProfile? {
        val saved: TasteProfile?
        synchronized(writeLock) {
            val cur = getProfile()
            if (cur.revision != expectedBaseRevision) return null
            val (boundedManual, boundedLearned) = enforceSizeBudget(cur.manualText, proposedLearnedText.trim())
            val nextRev = computeRevision(boundedManual, boundedLearned)
            saved = cur.copy(
                manualText = boundedManual,
                learnedText = boundedLearned,
                updatedAt = now,
                revision = nextRev,
                learnedUpdatedAt = now,
                learnedFromRevision = expectedBaseRevision.takeIf { it.isNotEmpty() },
            )
            persistProfileLocked(db(), saved, clearScores = nextRev != cur.revision)
        }
        if (saved != null) {
            _profile.value = saved
            _scores.value = getValidScores(saved.revision, now)
        }
        return saved
    }

    fun resetLearned(now: Long = System.currentTimeMillis()): TasteProfile {
        val saved: TasteProfile
        synchronized(writeLock) {
            val cur = getProfile()
            val nextRev = computeRevision(cur.manualText, "")
            saved = cur.copy(
                learnedText = "",
                updatedAt = now,
                revision = nextRev,
                learnedUpdatedAt = now,
                learnedFromRevision = null,
            )
            persistProfileLocked(db(), saved, clearScores = true)
        }
        _profile.value = saved
        _scores.value = emptyMap()
        return saved
    }

    fun resetAll(now: Long = System.currentTimeMillis()): TasteProfile {
        val saved: TasteProfile
        synchronized(writeLock) {
            saved = TasteProfile(
                manualText = "",
                learnedText = "",
                updatedAt = now,
                revision = computeRevision("", ""),
                resetAt = now,
                manualUpdatedAt = now,
                learnedUpdatedAt = now,
                learnedFromRevision = null,
            )
            persistProfileLocked(db(), saved, clearScores = true)
        }
        _profile.value = saved
        _scores.value = emptyMap()
        return saved
    }

    /** Restores a full profile snapshot (e.g., Undo after Reset All or Layer sync merge). */
    fun upsertSyncedProfile(profile: TasteProfile, now: Long = System.currentTimeMillis()): TasteProfile {
        val saved: TasteProfile
        val revChanged: Boolean
        synchronized(writeLock) {
            val cur = getProfile()
            val (boundedManual, boundedLearned) = enforceSizeBudget(profile.manualText.trim(), profile.learnedText.trim())
            val nextRev = computeRevision(boundedManual, boundedLearned)
            revChanged = nextRev != cur.revision
            saved = profile.copy(
                manualText = boundedManual,
                learnedText = boundedLearned,
                revision = nextRev,
            )
            persistProfileLocked(db(), saved, clearScores = revChanged)
        }
        _profile.value = saved
        _scores.value = if (revChanged) emptyMap() else getValidScores(saved.revision, now)
        return saved
    }

    // -------------------------------------------------------------------------
    // Cached AI Scores (`episode_ai_scores`)
    // -------------------------------------------------------------------------

    fun getValidScores(
        profileRevision: String = _profile.value.revision,
        now: Long = System.currentTimeMillis(),
    ): Map<String, EpisodeAiScore> {
        val out = LinkedHashMap<String, EpisodeAiScore>()
        rdb().rawQuery(
            """
            SELECT feed_id, ep_id, score, rationale, profile_revision, digest_hash,
                   model_id, prompt_version, scored_at, expires_at, source
            FROM episode_ai_scores
            WHERE profile_revision = ? AND expires_at > ?
            ORDER BY scored_at DESC
            """.trimIndent(),
            arrayOf(profileRevision, now.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val item = EpisodeAiScore(
                    feedId = c.getString(0),
                    epId = c.getString(1),
                    score = c.getDouble(2).toFloat().coerceIn(-1f, 1f),
                    rationale = c.getString(3),
                    profileRevision = c.getString(4),
                    digestHash = c.getString(5),
                    modelId = c.getString(6),
                    promptVersion = c.getInt(7),
                    scoredAt = c.getLong(8),
                    expiresAt = c.getLong(9),
                    source = c.getString(10).ifBlank { EpisodeAiScore.SOURCE_CLOUD },
                )
                out[item.mediaId] = item
            }
        }
        return out
    }

    fun upsertScores(scores: List<EpisodeAiScore>, now: Long = System.currentTimeMillis()) {
        if (scores.isEmpty()) return
        synchronized(writeLock) {
            val d = db()
            d.beginTransactionNonExclusive()
            try {
                for (s in scores) {
                    val cv = ContentValues().apply {
                        put("feed_id", s.feedId)
                        put("ep_id", s.epId)
                        put("score", s.score.coerceIn(-1f, 1f).toDouble())
                        put("rationale", s.rationale.trim().take(90))
                        put("profile_revision", s.profileRevision)
                        put("digest_hash", s.digestHash)
                        put("model_id", s.modelId)
                        put("prompt_version", s.promptVersion)
                        put("scored_at", s.scoredAt)
                        put("expires_at", s.expiresAt)
                        put("source", s.source)
                    }
                    d.insertWithOnConflict("episode_ai_scores", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
                d.delete("episode_ai_scores", "expires_at <= ?", arrayOf(now.toString()))
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        }
        _scores.value = getValidScores(_profile.value.revision, now)
    }

    fun clearAllScores() {
        synchronized(writeLock) {
            db().delete("episode_ai_scores", null, null)
        }
        _scores.value = emptyMap()
    }

    fun pruneExpiredScores(now: Long = System.currentTimeMillis()): Int {
        val removed = synchronized(writeLock) {
            db().delete("episode_ai_scores", "expires_at <= ?", arrayOf(now.toString()))
        }
        if (removed > 0) {
            _scores.value = getValidScores(_profile.value.revision, now)
        }
        return removed
    }

    private fun persistProfileLocked(d: SQLiteDatabase, p: TasteProfile, clearScores: Boolean) {
        d.beginTransactionNonExclusive()
        try {
            val cv = ContentValues().apply {
                put("id", 1)
                put("manual_text", p.manualText)
                put("learned_text", p.learnedText)
                put("updated_at", p.updatedAt)
                put("revision", p.revision)
                put("reset_at", p.resetAt)
                put("manual_updated_at", p.manualUpdatedAt)
                put("learned_updated_at", p.learnedUpdatedAt)
                if (p.learnedFromRevision != null) put("learned_from_revision", p.learnedFromRevision)
                else putNull("learned_from_revision")
            }
            d.insertWithOnConflict("taste_profile", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            if (clearScores) {
                d.delete("episode_ai_scores", null, null)
            }
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
    }

    companion object {
        fun computeRevision(manualText: String, learnedText: String): String {
            if (manualText.isBlank() && learnedText.isBlank()) return ""
            val raw = "v1\n${manualText.trim()}\n---\n${learnedText.trim()}"
            return MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray(Charsets.UTF_8))
                .take(8)
                .joinToString("") { "%02x".format(it) }
        }

        /** Enforces the 2,048-byte UTF-8 profile cap, reserving capacity for manual rules first. */
        fun enforceSizeBudget(
            manualText: String,
            learnedText: String,
            maxBytes: Int = TasteProfile.MAX_UTF8_BYTES,
        ): Pair<String, String> {
            val manual = TranscriptRepository.truncateUtf8(manualText, maxBytes)
            val remaining = (maxBytes - manual.toByteArray(Charsets.UTF_8).size).coerceAtLeast(0)
            val learned = if (remaining > 0) TranscriptRepository.truncateUtf8(learnedText, remaining) else ""
            return manual to learned
        }
    }
}
