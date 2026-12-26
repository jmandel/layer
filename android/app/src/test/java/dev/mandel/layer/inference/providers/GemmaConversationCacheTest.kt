package dev.mandel.layer.inference.providers

import dev.mandel.layer.client.inference.ChatMessage
import dev.mandel.layer.client.inference.Conversation
import dev.mandel.layer.client.inference.CostSource
import dev.mandel.layer.client.inference.FinishReason
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.InferenceMetrics
import dev.mandel.layer.client.inference.InferenceRequest
import dev.mandel.layer.client.inference.InferenceWire
import dev.mandel.layer.client.inference.Part
import dev.mandel.layer.client.inference.Privacy
import dev.mandel.layer.client.inference.Target
import dev.mandel.layer.client.inference.ToolDef
import dev.mandel.layer.client.inference.ToolUse
import dev.mandel.layer.client.inference.Usage
import dev.mandel.layer.inference.LocalInferenceScheduler
import dev.mandel.layer.inference.LocalModelSlot
import dev.mandel.layer.inference.LocalWorkPriority
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GemmaConversationCacheTest {
    private class FakeConv(var alive: Boolean = true) {
        var closed = 0
        fun close() {
            closed++
            alive = false
        }
    }

    private fun resolved(
        messages: List<ChatMessage>,
        system: String = "sys",
        tools: List<ToolDef> = listOf(ToolDef("js", "run", """{"type":"object","properties":{"code":{"type":"string"}}}""")),
        images: List<ByteArray> = emptyList(),
    ): ResolvedConversation {
        val conv = Conversation(system, messages, tools)
        val parts = listOf(ResolvedInputPart(text = conv.encode())) + images.map { ResolvedInputPart(imageBytes = it, imageMime = "image/jpeg") }
        return ResolvedConversation.from(parts)
    }

    @Test fun exactAppendHitsAndCanonicalizesJsonArgs() {
        val slot = GemmaConversationCache.Slot<FakeConv>({ it.alive }, { it.close() })
        val c1 = resolved(listOf(ChatMessage.User("timer?")))
        val k1 = GemmaConversationCache.buildKey(1001, "pkg", "scope-a", 1L, "gemma-4-e4b", 16384, c1, 0.2f, 40, 0.95, 2048)!!
        val fp1 = GemmaConversationCache.fingerprintMessages(c1)!!
        assertEquals(GemmaConversationCache.TakeResult.Miss("cold"), slot.takeIfReusable(k1, fp1))

        val handle = FakeConv()
        val a1 = GemmaConversationCache.fingerprintAssistant("", listOf("js" to """{"about":"check","code":"print(1)","n":2}"""))
        slot.put(GemmaConversationCache.Entry(k1, handle, fp1 + a1, tokenCount = 900, lastUsedElapsedMs = 10L))

        // Different key order and whole double 2.0 vs integer 2 still matches canonically.
        val c2 = resolved(
            listOf(
                ChatMessage.User("timer?"),
                ChatMessage.Assistant("", listOf(ToolUse("call_diff", "js", """{"n":2.0,"code":"print(1)","about":"check"}"""))),
                ChatMessage.ToolResult("call_diff", "js", "28:37"),
            ),
        )
        val k2 = GemmaConversationCache.buildKey(1001, "pkg", "scope-a", 1L, "gemma-4-e4b", 16384, c2, 0.2f, 40, 0.95, 2048)!!
        val fp2 = GemmaConversationCache.fingerprintMessages(c2)!!
        val res = slot.takeIfReusable(k2, fp2)
        assertTrue(res is GemmaConversationCache.TakeResult.Hit)
        assertEquals(handle, (res as GemmaConversationCache.TakeResult.Hit).entry.handle)
        assertEquals(0, handle.closed)
    }

    @Test fun callerScopeConfigImageAndHistoryMismatchesCloseOldHandle() {
        val slot = GemmaConversationCache.Slot<FakeConv>({ it.alive }, { it.close() })
        val imgA = byteArrayOf(1, 2, 3)
        val imgB = byteArrayOf(1, 2, 4)
        val c1 = resolved(listOf(ChatMessage.User("look", listOf(0))), images = listOf(imgA))
        val k1 = GemmaConversationCache.buildKey(1001, "pkg", "scope-a", 1L, "gemma-4-e4b", 16384, c1, 0.2f, 40, 0.95, 2048)!!
        val fp1 = GemmaConversationCache.fingerprintMessages(c1)!!
        val a1 = GemmaConversationCache.fingerprintAssistant("ok", emptyList())

        // Different caller UID -> scope miss.
        val h1 = FakeConv()
        slot.put(GemmaConversationCache.Entry(k1, h1, fp1 + a1, 500, 1L))
        val cNext = resolved(listOf(ChatMessage.User("look", listOf(0)), ChatMessage.Assistant("ok"), ChatMessage.User("more")), images = listOf(imgA))
        val kOtherCaller = GemmaConversationCache.buildKey(1002, "pkg", "scope-a", 1L, "gemma-4-e4b", 16384, cNext, 0.2f, 40, 0.95, 2048)!!
        assertEquals(GemmaConversationCache.TakeResult.Miss("scope"), slot.takeIfReusable(kOtherCaller, GemmaConversationCache.fingerprintMessages(cNext)))
        assertEquals(1, h1.closed)

        // Changed image bytes at index 0 -> history miss.
        val h2 = FakeConv()
        slot.put(GemmaConversationCache.Entry(k1, h2, fp1 + a1, 500, 1L))
        val cChangedImg = resolved(listOf(ChatMessage.User("look", listOf(0)), ChatMessage.Assistant("ok"), ChatMessage.User("more")), images = listOf(imgB))
        val kSame = GemmaConversationCache.buildKey(1001, "pkg", "scope-a", 1L, "gemma-4-e4b", 16384, cChangedImg, 0.2f, 40, 0.95, 2048)!!
        assertEquals(GemmaConversationCache.TakeResult.Miss("history"), slot.takeIfReusable(kSame, GemmaConversationCache.fingerprintMessages(cChangedImg)))
        assertEquals(1, h2.closed)

        // Temperature change -> config miss.
        val h3 = FakeConv()
        slot.put(GemmaConversationCache.Entry(k1, h3, fp1 + a1, 500, 1L))
        val kHot = GemmaConversationCache.buildKey(1001, "pkg", "scope-a", 1L, "gemma-4-e4b", 16384, cNext, 0.7f, 40, 0.95, 2048)!!
        assertEquals(GemmaConversationCache.TakeResult.Miss("config"), slot.takeIfReusable(kHot, GemmaConversationCache.fingerprintMessages(cNext)))
        assertEquals(1, h3.closed)

        // Channel discard reason surfaces on next turn.
        slot.recordDiscardReason("channels")
        assertEquals(GemmaConversationCache.TakeResult.Miss("channels"), slot.takeIfReusable(k1, fp1))
    }

    @Test fun inferenceWireMetricsAndScopeRoundTripAndRemainBackwardCompatible() {
        val req = InferenceRequest(
            target = Target.Model("local", "gemma-4-e4b"),
            parts = listOf(Part.Text("hi")),
            privacy = Privacy.LOCAL_ONLY,
            conversation = true,
            cacheScope = "opaque-scope-123",
        )
        val (reqJson, _) = InferenceWire.encodeRequestJson(req)
        val decodedReq = InferenceWire.decodeRequestJson(reqJson, null)
        assertEquals("opaque-scope-123", decodedReq.cacheScope)

        val metrics = InferenceMetrics(
            loadMs = 0L,
            prefillMs = 420L,
            ttftMs = 510L,
            totalMs = 1800L,
            prefillTokens = 110L,
            prefillTokPerSec = 261.9,
            decodeTokPerSec = 18.4,
            backend = "gpu",
            kvCacheHit = false,
            contextTokensAfter = 1040L,
            cacheMissReason = "cold",
        )
        val ev = InferenceEvent.Completed(
            Usage(inputTokens = 1000L, outputTokens = 40L, cachedTokens = 0L, costMicrosUsd = 0L, costSource = CostSource.LOCAL, metrics = metrics),
            FinishReason.TOOL_CALLS,
        )
        val (type, payload) = InferenceWire.encodeEventPayload(ev)
        val decoded = InferenceWire.decodeEventPayload(type, payload) as InferenceEvent.Completed
        assertEquals(1000L, decoded.usage.inputTokens)
        assertEquals(0L, decoded.usage.cachedTokens)
        assertNotNull(decoded.usage.metrics)
        assertEquals(0L, decoded.usage.metrics!!.loadMs)
        assertEquals(false, decoded.usage.metrics!!.kvCacheHit)
        assertEquals("cold", decoded.usage.metrics!!.cacheMissReason)

        // Legacy payload without metrics still decodes cleanly.
        val legacy = InferenceWire.decodeEventPayload(
            InferenceWire.TYPE_COMPLETED,
            """{"usage":{"in":50,"out":10,"cached":null,"cost":0,"source":"local"},"finishReason":"stop"}""",
        ) as InferenceEvent.Completed
        assertEquals(50L, legacy.usage.inputTokens)
        assertNull(legacy.usage.metrics)
    }

    @Test fun failedGemmaUnloadBlocksAsrAdmission() = runBlocking {
        val scheduler = LocalInferenceScheduler(
            unloadGemma = { throw IllegalStateException("quarantined") },
            unloadAsr = {},
        )
        scheduler.withSlot(LocalModelSlot.GEMMA, LocalWorkPriority.INTERACTIVE) { }
        var asrRan = false
        val err = runCatching {
            scheduler.withSlot(LocalModelSlot.ASR, LocalWorkPriority.INTERACTIVE) { asrRan = true }
        }.exceptionOrNull()
        assertFalse(asrRan)
        assertTrue(err is IllegalStateException)
    }

    @Test fun prefaceSlotMatchesAcrossChatsAndIsolatesCallersAndConfigs() {
        val slot = GemmaConversationCache.PrefaceSlot<FakeConv>({ it.alive }, { it.close() })
        val chatA = resolved(listOf(ChatMessage.User("how much time is left on my timer?")))
        val chatB = resolved(listOf(ChatMessage.User("what is the weather today?")))
        val keyA = GemmaConversationCache.buildPrefaceKey(1001, "dev.mandel.layer.helm", 1L, "gemma-4-e4b", 16384, chatA, 0.2f, 40, 0.95, 2048)!!
        val keyB = GemmaConversationCache.buildPrefaceKey(1001, "dev.mandel.layer.helm", 1L, "gemma-4-e4b", 16384, chatB, 0.2f, 40, 0.95, 2048)!!
        assertEquals(keyA, keyB)
        assertNull(slot.peekMatching(keyA))

        val h1 = FakeConv()
        slot.put(GemmaConversationCache.PrefaceEntry(keyA, h1, lastUsedElapsedMs = 10L))
        assertTrue(slot.hasResident)
        assertEquals(h1, slot.peekMatching(keyB))

        // Different caller UID or package never shares preface KV cache.
        val keyOtherCaller = GemmaConversationCache.buildPrefaceKey(1002, "dev.mandel.layer.helm", 1L, "gemma-4-e4b", 16384, chatB, 0.2f, 40, 0.95, 2048)!!
        assertNull(slot.peekMatching(keyOtherCaller))

        // Changed system prompt or tools or engine generation misses.
        val chatOtherSys = resolved(listOf(ChatMessage.User("hi")), system = "different sys")
        val keyOtherSys = GemmaConversationCache.buildPrefaceKey(1001, "dev.mandel.layer.helm", 1L, "gemma-4-e4b", 16384, chatOtherSys, 0.2f, 40, 0.95, 2048)!!
        assertNull(slot.peekMatching(keyOtherSys))
        val keyNextGen = GemmaConversationCache.buildPrefaceKey(1001, "dev.mandel.layer.helm", 2L, "gemma-4-e4b", 16384, chatB, 0.2f, 40, 0.95, 2048)!!
        assertNull(slot.peekMatching(keyNextGen))

        // Replacing closes previous handle; dead handle is evicted without throwing.
        val h2 = FakeConv()
        slot.put(GemmaConversationCache.PrefaceEntry(keyOtherSys, h2, lastUsedElapsedMs = 20L))
        assertEquals(1, h1.closed)
        assertEquals(0, h2.closed)
        h2.alive = false
        assertNull(slot.peekMatching(keyOtherSys))
        assertFalse(slot.hasResident)

        // Explicit clear closes live handle.
        val h3 = FakeConv()
        slot.put(GemmaConversationCache.PrefaceEntry(keyA, h3, lastUsedElapsedMs = 30L))
        slot.clear()
        assertEquals(1, h3.closed)
        assertFalse(slot.hasResident)
    }
}
