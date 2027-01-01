package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
class SideChatTest {
    private val dir = Files.createTempDirectory("side-runtime").toFile()
    private val db = ChatDb(File(dir, "helm.db"), dir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val original = Chat("main", "Main", model = ModelChoice("Phone", "local", "device"))
        .with(Entry("live", null, Entry.Kind.SAY, "in memory", turn = "active"))
    private var main = original
    private val requests = CopyOnWriteArrayList<InferenceRequest>()
    private val done = InferenceEvent.Completed(Usage(10, 5, 3, 7))
    private val anchor = SideAnchor("live", "active", "in memory")

    @After fun cleanup() {
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        db.close()
        dir.deleteRecursively()
    }

    private suspend fun client(generate: (InferenceRequest) -> Flow<InferenceEvent>): SideChatManager {
        val manager = SideChatManager(main.id, db, scope, { main }, { "active" }, { 4096 },
            { Part.Text(it.decodeToString()) }, { requests += it; generate(it) })
        withTimeout(5000) { manager.threads.first { it != null } }
        return manager
    }

    private suspend fun SideChatManager.finished(id: String) = withTimeout(5000) {
        threads.first { list -> list?.any { it.sideId == id && it.busy == null } == true }!!.single { it.sideId == id }
    }

    @Test fun quotesPreserveExistingDraftAndSkipArchivedThreads() = runBlocking {
        val manager = client { error("Opening must never send") }
        val first = manager.create()
        manager.edit(first, "why?")
        val second = manager.create()
        manager.archive(second)
        assertEquals(first, manager.quote(anchor))
        assertEquals("> in memory\n\nwhy?", manager.finished(first).draft)
        manager.archive(first)
        val third = manager.quote(anchor)
        assertTrue(third != first && third != second)
        manager.archive(first)
        assertNull(manager.finished(first).archivedAt)
        assertTrue(requests.isEmpty())
    }

    @Test fun newMovesOnlyTheLatestQuoteAndStopLeavesTheNextDraftAlone() = runBlocking {
        val began = CompletableDeferred<Unit>()
        val manager = client { flow {
            emit(InferenceEvent.Delta("started"))
            began.complete(Unit)
            awaitCancellation()
        } }
        val first = manager.create()
        manager.edit(first, "old draft")
        manager.quote(anchor)
        val second = manager.freshFrom(first)
        assertEquals("old draft", manager.finished(first).draft)
        assertEquals(anchor.quote, manager.finished(second).draft)
        manager.send(second)
        withTimeout(5000) { began.await() }
        manager.edit(second, "later")
        manager.stop(second)
        val stopped = manager.finished(second)
        assertEquals("later", stopped.draft)
        assertEquals("Stopped", stopped.messages.last().status)
        assertEquals(2L, stopped.generation)
    }

    @Test fun concurrentStreamsAndDoubleSendAreIsolatedFromMain() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val manager = client { flow {
            emit(InferenceEvent.Delta("partial"))
            started.complete(Unit)
            gate.await()
            emit(InferenceEvent.Delta(" answer"))
            emit(done)
        } }
        val a = manager.create(anchor)
        val b = manager.create(anchor)
        manager.send(a)
        withTimeout(5000) { started.await() }
        manager.edit(a, "next question")
        manager.send(a)
        manager.send(b)
        manager.archive(a)
        gate.complete(Unit)
        val archived = manager.finished(a)
        assertEquals("Stopped", archived.messages.last().status)
        assertEquals("next question", archived.draft)
        assertEquals("partial answer", manager.finished(b).messages.last().text)
        assertEquals(2, requests.size)
        assertEquals(original, main)
        assertTrue(db.heads().isEmpty())
    }

    @Test fun localOnlyToolFreeAndHandoffRequiresAnOwnerAction() = runBlocking {
        val manager = client {
            flowOf(InferenceEvent.Thinking("secret"), InferenceEvent.Carry("hidden"),
                InferenceEvent.Delta(if (requests.size == 1) "answer" else "proposal"), done)
        }
        val id = manager.create(anchor)
        manager.send(id)
        val reply = manager.finished(id)
        assertEquals("answer", reply.messages.last().text)
        assertTrue(reply.unread)
        manager.read(id)
        assertFalse(manager.finished(id).unread)
        main = main.update("live") { it.copy(text = "in memory extension") }
        manager.send(id, summarize = true)
        val summary = manager.finished(id)
        assertEquals(reply.messages, summary.messages)
        val handoff = summary.handoff!!
        assertEquals(formatSideHandoff(id, "proposal"), handoff)
        assertTrue(handoff.contains(id))
        assertTrue(handoff.contains("""sideChat("$id")"""))
        assertTrue(handoff.contains("proposal"))
        val loaded = db.sideThread("main", id)!!
        val sharedJson = loaded.toSharedJson()
        assertEquals(id, sharedJson.getString("id"))
        assertEquals(2, sharedJson.getJSONArray("messages").length())
        assertEquals("owner", sharedJson.getJSONArray("messages").getJSONObject(0).getString("role"))
        assertEquals("side", sharedJson.getJSONArray("messages").getJSONObject(1).getString("role"))
        assertFalse(sharedJson.getBoolean("truncated"))
        assertNull(db.sideThread("other-chat", id))
        assertEquals(14L, summary.usage.cost)
        assertEquals(6L, summary.usage.cached)
        assertEquals(0L, main.spent)
        assertEquals(1, main.entries.size)
        assertEquals(2, requests.size)
        for (request in requests) {
            assertEquals(Privacy.LOCAL_ONLY, request.privacy)
            assertEquals(id, request.cacheScope)
            assertTrue(request.conversation)
            val c = Conversation.decode((request.parts.single() as Part.Text).text)
            assertTrue(c.tools.isEmpty())
            assertFalse(c.encode().contains("secret"))
            assertFalse(c.encode().contains("hidden"))
        }
        val body = (requests.last().parts.single() as Part.Text).text
        assertTrue("extension" in body && "proposal" !in body && "actionable" in body)
        manager.handoff(id, "edited")
        assertEquals("edited", db.sideThreads("main").single().handoff)
    }

    @Test fun unexpectedToolsFailClosedAndRetryReplacesOnlyTheAnswer() = runBlocking {
        val manager = client {
            if (requests.size == 1) flowOf(InferenceEvent.ToolDelta("c", "js", "{}"))
            else flowOf(InferenceEvent.Delta("ok"), done)
        }
        val id = manager.create(anchor)
        manager.send(id)
        val failed = manager.finished(id).messages
        assertTrue(failed.last().status.orEmpty().contains("cannot use tools"))
        manager.send(id, retry = failed.last().id)
        val retried = manager.finished(id).messages
        assertEquals(2, retried.size)
        assertEquals(failed.first(), retried.first())
        assertEquals("ok", retried.last().text)
        assertEquals(retried, db.sideThreads(main.id).single().messages)
    }

    @Test fun deleteInvalidatesLateCallbacksAndQueuedWrites() = runBlocking {
        val began = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        val manager = client { flow {
            try {
                emit(InferenceEvent.Delta("partial"))
                began.complete(Unit)
                awaitCancellation()
            } finally { ended.complete(Unit) }
        } }
        val id = manager.create(anchor)
        manager.send(id)
        withTimeout(5000) { began.await() }
        manager.delete(id)
        withTimeout(5000) { ended.await() }
        scope.coroutineContext.job.children.toList().joinAll()
        assertTrue(manager.threads.value!!.isEmpty())
        assertTrue(db.sideThreads(main.id).isEmpty())
    }
}
