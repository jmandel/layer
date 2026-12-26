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
}
