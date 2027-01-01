package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.*
import dev.mandel.layer.client.inference.Target
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ModelCallsTest {
    private val ctx = ModelCalls.Context()
    private val models = listOf(ModelChoice(), ModelChoice("Cloud", "api", "one"), ModelChoice("Phone", "local", "two"))
    private val usage = Usage(12, 4, costMicrosUsd = 5)
    private val done = InferenceEvent.Completed(usage)
    private fun calls(generate: (InferenceRequest) -> Flow<InferenceEvent>) =
        ModelCalls({ resolveModelChoice(models, it) }, { Part.Text(it.decodeToString()) }, generate)
    private fun InferenceRequest.body() = (parts.single() as Part.Text).text

    @Test fun callModelUsesChatCloudModelAndSkipsPhoneModels() {
        val local = listOf(ModelChoice(), ModelChoice("Mini", ModelChoice.ON_PHONE, "gemma"),
            ModelChoice("Incomplete", "api", null))
        assertNull(selectCallModel(null, local))
        assertNull(selectCallModel(ModelChoice("Gemma", ModelChoice.ON_PHONE, "gemma"), local))
        val chatgpt = ModelChoice("GPT-6.3-Astra · ChatGPT plan", "chatgpt", "gpt-6.3-astra")
        val other = ModelChoice("Other", "api", "other")
        assertEquals(chatgpt, selectCallModel(chatgpt, local + other + chatgpt))
        assertEquals(other, selectCallModel(ModelChoice("Gemma", ModelChoice.ON_PHONE, "gemma"), local + other))
    }

    @Test fun callModelPrefersFastTierCloudModel() {
        val phone = ModelChoice("Gemma", ModelChoice.ON_PHONE, "gemma")
        val chat = ModelChoice("Chat", "api", "chat")
        val fast = ModelChoice("Fast", "api", "fast")
        val models = listOf(ModelChoice(), phone, chat, fast)
        val tier = setOf(ModelChoice.ON_PHONE to "gemma", "api" to "fast")
        assertEquals(fast, selectCallModel(chat, models, tier))
        assertEquals(chat, selectCallModel(chat, models, setOf(ModelChoice.ON_PHONE to "gemma")))
        assertEquals(fast, selectCallModel(fast, models))
        assertEquals(chat, selectCallModel(phone, models))
    }

    @Test fun fastTierIsReadFromOptions() {
        assertTrue(isFastTier("""{"serviceTier":"fast"}"""))
        assertTrue(isFastTier("""{"serviceTier":"FAST"}"""))
        for (json in listOf(null, "", "nope", "{}", """{"serviceTier":null}""", """{"serviceTier":"flex"}""")) assertFalse(isFastTier(json))
    }

    @Test fun plainAndSystemCalls() = runBlocking {
        val sent = mutableListOf<InferenceRequest>()
        val calls = calls {
            sent += it
            flowOf(InferenceEvent.Thinking("secret"), InferenceEvent.Delta("Hi"),
                InferenceEvent.Carry("state"), InferenceEvent.Delta("!"), done)
        }
        val result = calls.ask(ctx, ModelRequest("one", "hello", maxTokens = 50000))
        assertEquals(ModelResult(true, "api/one", "Cloud", "Hi!", "stop", usage), result)
        with(sent.single()) {
            assertEquals("hello", body())
            assertFalse(conversation)
            assertEquals(Target.Model("api", "one"), target)
            assertEquals(Privacy.ALLOW_CLOUD, privacy)
            assertEquals(16000, maxOutputTokens)
        }
        assertTrue(calls.ask(ctx, ModelRequest("local", "hello", "brief", 9999)).ok)
        with(sent.last()) {
            assertTrue(conversation)
            assertEquals(Conversation("brief", listOf(ChatMessage.User("hello")), emptyList()), Conversation.decode(body()))
            assertEquals(Privacy.LOCAL_ONLY, privacy)
            assertEquals(4096, maxOutputTokens)
        }
        calls.ask(ctx, ModelRequest("auto", "hello", maxTokens = -1))
        assertEquals(1, sent.last().maxOutputTokens)
        assertEquals(Target.TierTarget(Tier.SMART_CLOUD), sent.last().target)
    }

    @Test fun defaultsDependOnResolvedRoute() = runBlocking {
        val sent = mutableListOf<InferenceRequest>()
        val calls = calls { sent += it; flowOf(done) }
        for (system in listOf(null, "brief")) {
            for ((selector, tokens) in listOf("auto" to 4096, "one" to 4096, "local" to 2048)) {
                assertTrue(calls.ask(ctx, ModelRequest(selector, "hello", system)).ok)
                assertEquals(tokens, sent.last().maxOutputTokens)
            }
        }
    }

    @Test fun batchDefaultsAndPerItemOverridesRespectRouteCaps() = runBlocking {
        val sent = mutableMapOf<String, Int>()
        val calls = calls { sent[it.body()] = it.maxOutputTokens; flowOf(done) }
        calls.call(ctx, "llmAskAll", JSONObject("""{"maxTokens":20000,"requests":[
            {"model":"one","prompt":"cloud"},{"model":"local","prompt":"phone"},
            {"model":"auto","prompt":"short","maxTokens":50}]}"""))
        assertEquals(mapOf("cloud" to 16000, "phone" to 4096, "short" to 50), sent)
    }

    @Test fun blankLengthFailsAndChargesUsageWhilePartialAndEmptyStopSucceed() = runBlocking {
        val length = done.copy(finishReason = FinishReason.LENGTH)
        val records = mutableListOf<DirectModelCall>()
        val context = ModelCalls.Context { records.add(it) }
        val req = ModelRequest("one", "test")
        for (stream in listOf(flowOf(length), flowOf(InferenceEvent.Delta(" \n"), length),
            flowOf(InferenceEvent.Thinking("private"), length))) {
            val result = calls { stream }.ask(context, req)
            assertFalse(result.ok)
            assertEquals(usage, result.usage)
            assertEquals("length", result.finishReason)
            assertTrue("maxTokens" in result.error!!)
            assertEquals(setOf("ok", "model", "error"), result.json().keys().asSequence().toSet())
            val call = records.last()
            assertEquals(5L, call.charge(Chat("id", "title")).spent)
            assertEquals("length", call.trace("id", "turn").finishReason)
            assertEquals("error", call.trace("id", "turn").outcome)
        }
        val partial = calls { flowOf(InferenceEvent.Delta("part"), length) }.ask(ctx, req)
        assertEquals(ModelResult(true, "api/one", "Cloud", "part", "length", usage), partial)
        assertEquals(ModelResult(true, "api/one", "Cloud", "", "stop", usage), calls { flowOf(done) }.ask(ctx, req))
    }

    @Test fun parallelResultsStayOrderedAndFailuresStayIsolated() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val calls = calls { request ->
            flow {
                when (val prompt = request.body()) {
                    "first" -> { gate.await(); emit(InferenceEvent.Delta(prompt)); emit(done) }
                    "throw" -> error("offline")
                    "fail" -> emit(InferenceEvent.Failed(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "busy"), usage))
                    else -> { gate.complete(Unit); emit(InferenceEvent.Delta(prompt)); emit(done) }
                }
            }
        }
        val results = withTimeout(3000) {
            calls.askAll(ctx, listOf("first", "throw", "fail", "last").map { ModelRequest("one", it) })
        }
        assertEquals(listOf("first", "offline", "busy", "last"), results.map { it.error ?: it.text })
        assertEquals(usage, results[2].usage)
        assertEquals(setOf("model", "ok", "error"), results[2].json().keys().asSequence().toSet())
    }

    @Test fun failedAndSuccessfulCallsChargeUsageWithoutChangingHistory() = runBlocking {
        val records = mutableListOf<DirectModelCall>()
        val route = Route(Provider.OPENROUTER, "served", "Served", false)
        val failed = InferenceEvent.Failed(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "busy"), usage)
        val calls = calls { flowOf(InferenceEvent.Started(route), if (it.body() == "a") done else failed) }
        calls.askAll(ModelCalls.Context { records.add(it) }, listOf(ModelRequest("one", "a"), ModelRequest("one", "b")))
        val chat = Chat("id", "title", spent = 10)
        assertEquals(chat.copy(spent = 20, tokensIn = 24, tokensOut = 8), records.fold(chat) { c, call -> call.charge(c) })
        val traces = records.map { it.trace(chat.id, "turn") }
        assertEquals(2, traces.distinctBy { it.entryId }.size)
        assertEquals(setOf("ok", "error"), traces.map { it.outcome }.toSet())
        assertTrue(traces.all { it.kind == "direct_model" && it.modelId == "served" && it.provider == "openrouter" })
    }

    @Test fun admissionIsSharedAcrossBatchesAndIndependentByRoute() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val full = CompletableDeferred<Unit>()
        var local = 0
        var cloud = 0
        val calls = calls { req ->
            flow {
                val phone = req.privacy == Privacy.LOCAL_ONLY
                if (phone) local++ else cloud++
                assertTrue(local <= 1 && cloud <= 4)
                if (local == 1 && cloud == 4) full.complete(Unit)
                gate.await()
                if (phone) local-- else cloud--
                emit(done)
            }
        }
        val batches = List(2) {
            async { calls.askAll(ctx, List(8) { ModelRequest(if (it < 3) "local" else "one", "test") }) }
        }
        withTimeout(3000) { full.await() }
        gate.complete(Unit)
        assertTrue(batches.awaitAll().flatten().all { it.ok })
    }

    @Test fun deadlinesAndParentCancellationReleasePermits(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val calls = calls { request ->
            flow {
                if (request.body() == "block") { entered.complete(Unit); awaitCancellation() }
                emit(done)
            }
        }
        val job = launch { calls.askAll(ctx, listOf(ModelRequest("local", "block"))) }
        entered.await()
        withTimeout(3000) {
            assertTrue(calls.ask(ctx, ModelRequest("local", "queued", timeoutMs = 25)).error!!.contains("timed out"))
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            assertTrue(calls.ask(ctx, ModelRequest("local", "ready")).ok)
            assertFalse(calls.ask(ModelCalls.Context(ProgramBudget(25)), ModelRequest("one", "block")).ok)
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { calls { throw CancellationException() }.ask(ctx, ModelRequest("one", "test")) }
        }
    }

    @Test fun rejectsToolCallsCancellationAndIncompleteStreams() = runBlocking {
        val tool = InferenceEvent.ToolCall(ToolUse("id", "js", "{}"))
        for (events in listOf(flowOf(tool, done), flowOf(InferenceEvent.Cancelled), flowOf(InferenceEvent.Delta("partial")))) {
            val result = calls { events }.ask(ctx, ModelRequest("one", "test"))
            assertFalse(result.ok)
            assertTrue(result.text.isEmpty())
            assertNotNull(result.error)
        }
    }

    @Test fun validatesBeforeGenerating() = runBlocking {
        val calls = calls { throw AssertionError("unexpected inference") }
        val bad = listOf(ModelRequest(" ", "prompt"), ModelRequest("one", "\n"), ModelRequest("unknown", "test"),
            ModelRequest("one", "é".repeat(102401)), ModelRequest("one", "a", timeoutMs = 0))
        assertTrue(calls.askAll(ctx, bad).none { it.ok })
        assertTrue(calls.askAll(ctx, bad + bad).none { it.ok })
        val tooMany = List(65) { ModelRequest("one", "a") }
        assertTrue(runCatching { calls.askAll(ctx, tooMany) }.exceptionOrNull() is IllegalArgumentException)
        val args = JSONObject("""{"model":"one","prompt":"a","temperature":0}""")
        assertTrue(runCatching { calls.call(ctx, "llmAsk", args) }.exceptionOrNull()!!.message!!.contains("temperature"))
    }

    @Test fun preludeRoundTrip() = runBlocking {
        val calls = calls {
            if (it.body() == "blank") flowOf(done.copy(finishReason = FinishReason.LENGTH))
            else flowOf(InferenceEvent.Delta(it.body() + it.maxOutputTokens), done)
        }
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, args ->
            calls.call(ctx, op, args)
        }
        try {
            val result = js.run("""
                const r = llm.ask("one", "hi", {maxTokens: 3});
                print(r.ok, r.model, r.label, r.text, r.finishReason, r.usage.costMicrosUsd);
                const rows = llm.askAll([{model:"one",prompt:"a"}, {model:"bad",prompt:"b"},
                    {model:"one",prompt:"c",maxTokens:4}], {maxTokens:2});
                print(rows[0].text, rows[1].ok, rows[1].model, !!rows[1].error, rows[2].text);
                let n = 0;
                for (const f of [()=>llm.ask("bad","hi"), ()=>llm.askAll({}), ()=>llm.askAll([null]),
                    ()=>llm.ask("one","hi",{bad:true}), ()=>llm.askAll([],null)]) {
                    try { f() } catch (_) { n++ }
                }
                print(n);
                try { llm.ask("one","blank") } catch (e) { print(String(e).includes("maxTokens")) }
                const pair = llm.askAll([{model:"one",prompt:"blank"},{model:"one",prompt:"ok"}]);
                print(pair[0].ok, pair[1].text);
            """.trimIndent(), 5000) {}
            assertEquals("true api/one Cloud hi3 stop 5\na2 false bad true c4\n5\ntrue\nfalse ok4096", result)
        } finally { js.close() }
    }
}
