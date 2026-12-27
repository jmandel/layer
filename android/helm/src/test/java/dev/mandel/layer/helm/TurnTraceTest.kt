package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.CostSource
import dev.mandel.layer.client.inference.InferenceMetrics
import dev.mandel.layer.client.inference.Usage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class TurnTraceTest {
    private val root = Files.createTempDirectory("turn-traces").toFile()
    private val dbFile = File(root, "helm.db")
    private val db = ChatDb(dbFile, File(root, "old")).also { it.import {} }
    private val store = Store(db)

    @After fun done() {
        db.close()
        root.deleteRecursively()
    }

    @Test fun tracesPersistRoundTripExcludeLookupAndScrubOnPurge() {
        val chatId = "trace-chat-1"
        val sentinelTurn = "SENTINEL_TRACE_TURN_99887766"
        val chat = Chat(chatId, "Timer check").with(Entry(parent = null, kind = Entry.Kind.OWNER, text = "How much time?"))
        store.add(chat)
        store.save(chatId)
        store.trace(
            TurnTrace.model(
                chatId = chatId,
                turnId = sentinelTurn,
                attempt = 1,
                startedAt = 1000L,
                durationMs = 2400L,
                outcome = "ok",
                provider = "gemma",
                modelId = "gemma-4-e4b",
                finishReason = "tool_calls",
                usage = Usage(
                    inputTokens = 1120L,
                    outputTokens = 32L,
                    cachedTokens = 980L,
                    costMicrosUsd = 0L,
                    costSource = CostSource.LOCAL,
                    metrics = InferenceMetrics(
                        loadMs = 0L,
                        prefillMs = 560L,
                        ttftMs = 640L,
                        totalMs = 2310L,
                        prefillTokens = 140L,
                        prefillTokPerSec = 250.0,
                        decodeTokPerSec = 19.2,
                        backend = "gpu",
                        kvCacheHit = true,
                        contextTokensAfter = 1152L,
                    ),
                ),
            ),
        )
        store.trace(TurnTrace(chatId, sentinelTurn, 1, "tool", "e-tool-1", 3400L, 420L, "done"))
        store.flush()

        val (loaded, traces) = db.readWithTraces(chatId)!!
        assertEquals(chatId, loaded.id)
        assertEquals(2, traces.size)
        val modelTrace = traces.first { it.kind == "model" }
        assertEquals(true, modelTrace.kvCacheHit)
        assertEquals(980L, modelTrace.cachedTokens)
        assertEquals("gpu", modelTrace.backend)
        assertEquals(250.0, modelTrace.prefillTokPerSec!!, 0.01)

        // Branched chats do not inherit parent traces.
        val branched = loaded.branch(loaded.leaf!!)
        store.branch(chatId, branched)
        store.save(branched.id)
        store.flush()
        assertTrue(db.traces(branched.id).isEmpty())

        // Lookup temp DB excludes turn_traces table.
        val lookupFile = File(root, "lookup.db")
        db.only(chatId, lookupFile)
        assertFalse(lookupFile.readBytes().toString(Charsets.ISO_8859_1).contains(sentinelTurn))

        // Delete + scrub removes all trace bytes from disk.
        store.delete(chatId)
        store.flush()
        db.scrub()
        assertTrue(db.traces(chatId).isEmpty())
        for (suffix in listOf("", "-wal", "-shm", "-journal")) {
            val f = File(dbFile.path + suffix)
            if (f.exists()) {
                assertFalse("Residual trace sentinel in ${f.name}", f.readBytes().toString(Charsets.ISO_8859_1).contains(sentinelTurn))
            }
        }
    }

    @Test fun servingMetadataPersistsAndMigratesCleanlyFromV4() {
        val migRoot = Files.createTempDirectory("turn-traces-v4").toFile()
        val migFile = File(migRoot, "v4.db")
        try {
            // Build a v4 schema database without offer_id / upstream / served_tier columns.
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(migFile, null).use { raw ->
                ChatDb.TABLES.forEach(raw::execSQL)
                raw.execSQL("create table uses(chat_id text not null, file text not null, primary key(chat_id, file)) without rowid")
                raw.execSQL("create index uses_file on uses(file)")
                raw.execSQL("create table imports(file text primary key not null, size integer not null, modified integer not null, days integer not null, at integer not null)")
                raw.execSQL(
                    """create table turn_traces(
                        chat_id text not null, turn_id text not null, attempt integer not null, kind text not null,
                        entry_id text not null default '', started_at integer not null, duration_ms integer,
                        outcome text not null, provider text, model_id text, finish_reason text,
                        input_tokens integer, output_tokens integer, cached_tokens integer,
                        load_ms integer, prefill_ms integer, ttft_ms integer, total_ms integer,
                        prefill_tokens integer, prefill_tps real, decode_tps real, backend text,
                        kv_cache_hit integer, context_tokens_after integer, cache_miss_reason text,
                        primary key(chat_id, turn_id, attempt, kind, entry_id)
                    ) without rowid""",
                )
                raw.execSQL(
                    """insert into turn_traces(chat_id, turn_id, attempt, kind, entry_id, started_at, duration_ms, outcome, provider, model_id)
                       values('c-v4', 't-old', 1, 'model', '', 100, 500, 'ok', 'openrouter', 'anthropic/claude-sonnet-5.6')""",
                )
                raw.version = 4
            }

            val migrated = ChatDb(migFile, File(migRoot, "old"))
            try {
                migrated.recordTraces(
                    listOf(
                        TurnTrace.model(
                            chatId = "c-v4",
                            turnId = "t-new",
                            attempt = 1,
                            startedAt = 200L,
                            durationMs = 820L,
                            outcome = "ok",
                            provider = "openrouter",
                            modelId = "deepseek/deepseek-v4.1-flash-1214",
                            finishReason = "stop",
                            usage = Usage(inputTokens = 100L, outputTokens = 25L),
                            offerId = "preset:deepseek-modal-fast",
                            upstream = "Modal",
                            servedTier = "priority",
                        ),
                    ),
                )
                val rows = migrated.traces("c-v4")
                assertEquals(2, rows.size)
                assertEquals("t-old", rows[0].turnId)
                assertEquals(null, rows[0].upstream)
                assertEquals("t-new", rows[1].turnId)
                assertEquals("preset:deepseek-modal-fast", rows[1].offerId)
                assertEquals("Modal", rows[1].upstream)
                assertEquals("priority", rows[1].servedTier)
                val encoded = rows[1].encode()
                assertEquals("preset:deepseek-modal-fast", encoded.getString("offerId"))
                assertEquals("Modal", encoded.getString("upstream"))
                assertEquals("priority", encoded.getString("servedTier"))
            } finally {
                migrated.close()
            }
        } finally {
            migRoot.deleteRecursively()
        }
    }
}
