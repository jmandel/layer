package dev.mandel.layer.helm

import android.content.ContextWrapper
import dev.mandel.layer.client.inference.FinishReason
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.ToolUse
import dev.mandel.layer.client.inference.Usage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class ActiveRunsTest {
    private val roots = ArrayList<File>()
    private val scopes = ArrayList<CoroutineScope>()
    private val dbs = ArrayList<ChatDb>()

    @After
    fun tearDown() {
        runBlocking { scopes.forEach { it.coroutineContext.job.cancelAndJoin() } }
        dbs.forEach { runCatching { it.close() } }
        roots.forEach { it.deleteRecursively() }
    }

    private fun folder(): File = Files.createTempDirectory("helm-resume").toFile().also { roots += it }

    @Test fun handoffSuspendsAutoResumeUntilReturnAndStopInvalidatesIt() {
        val file = File(folder(), ActiveRuns.FILE_NAME)
        val active = ActiveRuns(file)
        active.mark("chat", 1000, 2000, 1)
        active.pause("chat")
        assertFalse(ActiveRuns.hasPending(file))
        active.resume("chat")
        assertEquals(1, ActiveRuns(file).left.getValue("chat").resumeCount)
        active.pause("chat")
        active.clear("chat")
        active.resume("chat")
        assertFalse(ActiveRuns.hasPending(file))
    }

    private fun says(text: String): Flow<InferenceEvent> = flow {
        emit(InferenceEvent.Delta(text))
        emit(InferenceEvent.Completed(Usage(10, 5)))
    }

    private inner class Instance(
        val root: File,
        val updateTime: Long,
        resumeActive: Boolean = false,
        var model: Instance.(Int) -> Flow<InferenceEvent> = { says("resumed answer") },
        var tool: suspend (String) -> String = { "ok" },
    ) : World {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        val chats = Chats(object : ContextWrapper(null) { override fun getFilesDir(): File = root })
        val store = Store(chats.db.also { dbs += it })
        val drafts = Drafts(File(root, "drafts.json"), scope, { false }, {})
        val unread = Unread(File(root, "unread.json"))
        val active = ActiveRuns(File(root, ActiveRuns.FILE_NAME))
        val worker = Worker(scope, store, drafts, unread, this, System::currentTimeMillis, {}, active = active, appUpdateTime = updateTime)
        val asks = AtomicInteger()
        val toolsRun: MutableList<String> = Collections.synchronizedList(ArrayList())

        init {
            chats.db.import {}
            store.found { chats.db.heads() }
            worker.recover(resumeActive = resumeActive)
        }

        override suspend fun arrive(id: String) {}
        override fun prepare(id: String) {}
        override fun ask(id: String, nudge: String?): Flow<InferenceEvent> = model(asks.incrementAndGet())
        override suspend fun perform(id: String, call: Entry): String {
            toolsRun += call.tool!!.args
            return tool(call.tool.args)
        }
        override suspend fun kill(id: String) {}
        override suspend fun cut(id: String): String = ""
        override suspend fun leave(id: String, leaf: String?) {}
        override fun online() = true

        fun flush() = chats.db.on {}
    }

    @Test
    fun updateAfterOwnerCommitResumesRunAndPreservesQueuedMessage() = runBlocking {
        val root = folder()
        val id = "chat-owner"
        val entered = CountDownLatch(1)
        val block = CountDownLatch(1)
        val old = Instance(root, updateTime = 1_000L, model = {
            flow {
                entered.countDown()
                block.await(5, TimeUnit.SECONDS)
            }
        })
        old.worker.say(id, Ask("a1", "Plan the party", emptyList(), How.NEXT), "", null) {
            old.store.add(Chat(id, "Party"))
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        old.worker.say(id, Ask("a2", "Also add balloons", emptyList(), How.AFTER), "", null) {}
        old.flush()
        assertTrue(ActiveRuns.hasPending(File(root, ActiveRuns.FILE_NAME)))

        // Simulate SIGKILL on package update: close DB while the old coroutine is frozen on `block`,
        // so no cancellation cleanup can run before the new process starts.
        old.chats.db.close()
        try {
            val answers = listOf("First part done", "Balloons added")
            val fresh = Instance(root, updateTime = 2_000L, resumeActive = true, model = { n -> says(answers[n - 1]) })
            fresh.worker.join(id)
            fresh.flush()

            val chat = fresh.store.chat(id)!!
            assertEquals(2, fresh.asks.get())
            assertTrue(chat.path.any { it.kind == Entry.Kind.SAY && it.text == "First part done" })
            assertTrue(chat.path.any { it.kind == Entry.Kind.OWNER && it.text == "Also add balloons" })
            assertTrue(chat.path.any { it.kind == Entry.Kind.SAY && it.text == "Balloons added" })
            assertTrue("Queued message should not be bounced to drafts when resumed", fresh.drafts[id].text.isEmpty())
            assertFalse(ActiveRuns.hasPending(File(root, ActiveRuns.FILE_NAME)))
        } finally {
            old.scope.coroutineContext.job.cancel()
            block.countDown()
        }
    }

    @Test
    fun updateMidToolMarksInterruptedToolsStoppedWithoutReplayingAndResumesModel() = runBlocking {
        val root = folder()
        val id = "chat-mid-tool"
        val inTool = CountDownLatch(1)
        val holdTool = CountDownLatch(1)
        val old = Instance(
            root,
            updateTime = 1_000L,
            model = {
                flow {
                    emit(InferenceEvent.ToolCall(ToolUse("c1", "js", """{"about":"first","code":"1"}""")))
                    emit(InferenceEvent.ToolCall(ToolUse("c2", "js", """{"about":"second","code":"2"}""")))
                    emit(InferenceEvent.Completed(Usage(10, 5)))
                }
            },
            tool = {
                inTool.countDown()
                holdTool.await(5, TimeUnit.SECONDS)
                "should not reach"
            },
        )
        old.worker.say(id, Ask("a1", "Edit the doc", emptyList(), How.NEXT), "", null) {
            old.store.add(Chat(id, "Doc"))
        }
        assertTrue(inTool.await(5, TimeUnit.SECONDS))
        // Deliberately DO NOT call old.flush() here: Worker.answer must have flushed finalized
        // tool calls to SQLite BEFORE dispatching JS, so SIGKILL mid-tool still sees them on disk.

        // Simulate SIGKILL while tool c1 is running and c2 is still FORMING:
        // close DB first while c1 is blocked on `holdTool` so nothing else commits.
        old.chats.db.close()
        try {
            val fresh = Instance(root, updateTime = 2_000L, resumeActive = true, model = { says("Checked state and finished") })
            fresh.worker.join(id)
            fresh.flush()

            // Interrupted tools must NOT be blindly replayed; model sees honest STOPPED results and continues.
            assertTrue(fresh.toolsRun.isEmpty())
            assertEquals(1, fresh.asks.get())
            val tools = fresh.store.chat(id)!!.path.filter { it.kind == Entry.Kind.TOOL }
            assertEquals(2, tools.size)
            assertEquals(ToolRun.State.STOPPED, tools[0].tool!!.state)
            assertTrue(tools[0].tool!!.output.contains("Helm was updated"))
            assertEquals(ToolRun.State.STOPPED, tools[1].tool!!.state)
            assertTrue(tools[1].tool!!.output.contains("Helm was updated"))
            assertEquals("Checked state and finished", fresh.store.chat(id)!!.path.last().text)
        } finally {
            old.scope.coroutineContext.job.cancel()
            holdTool.countDown()
        }
    }

    @Test
    fun explicitStopIsNotResurrectedAfterUpdate() = runBlocking {
        val root = folder()
        val id = "chat-stopped"
        val entered = CountDownLatch(1)
        val old = Instance(root, updateTime = 1_000L, model = {
            flow {
                entered.countDown()
                kotlinx.coroutines.awaitCancellation()
            }
        })
        old.worker.say(id, Ask("a1", "Do work", emptyList(), How.NEXT), "", null) {
            old.store.add(Chat(id, "Work"))
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        old.worker.stop(id)
        old.worker.join(id)
        old.flush()
        assertFalse(ActiveRuns.hasPending(File(root, ActiveRuns.FILE_NAME)))
        old.chats.db.close()

        val fresh = Instance(root, updateTime = 2_000L, resumeActive = true)
        assertEquals(0, fresh.asks.get())
    }

    @Test
    fun nonUpdateRestartDoesNotAutoResume() = runBlocking {
        val root = folder()
        val id = "chat-crash"
        val entered = CountDownLatch(1)
        val block = CountDownLatch(1)
        val old = Instance(root, updateTime = 1_000L, model = {
            flow {
                entered.countDown()
                block.await(5, TimeUnit.SECONDS)
            }
        })
        old.worker.say(id, Ask("a1", "Crash test", emptyList(), How.NEXT), "", null) {
            old.store.add(Chat(id, "Crash"))
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        old.flush()
        old.chats.db.close()
        try {
            val fresh = Instance(root, updateTime = 1_000L, resumeActive = false)
            assertEquals(0, fresh.asks.get())
        } finally {
            old.scope.coroutineContext.job.cancel()
            block.countDown()
        }
    }

    @Test
    fun remoteCancelledEventRetriesCleanlyInsteadOfAcceptingEmptyAnswer() = runBlocking {
        val root = folder()
        val id = "chat-cancel"
        val inst = Instance(root, updateTime = 1_000L, model = { n ->
            if (n == 1) flow { emit(InferenceEvent.Cancelled) } else says("recovered after cancel")
        })
        inst.worker.say(id, Ask("a1", "Where is the doc?", emptyList(), How.NEXT), "", null) {
            inst.store.add(Chat(id, "Party"))
        }
        inst.worker.join(id)
        inst.flush()
        assertEquals(2, inst.asks.get())
        assertEquals("recovered after cancel", inst.store.chat(id)!!.path.last().text)
    }

    @Test
    fun guestSessionIsNotRecordedOrResumedAsOwnerChat() = runBlocking {
        val root = folder()
        val id = "chat-guest"
        val entered = CountDownLatch(1)
        val hold = CountDownLatch(1)
        val old = Instance(root, updateTime = 1_000L)
        old.store.add(Chat(id, "Guest"))
        old.store.edit(id) { it.with(Entry(parent = null, kind = Entry.Kind.OWNER, text = "Guest task")) }
        old.worker.start(id, resumable = false) {
            entered.countDown()
            hold.await(5, TimeUnit.SECONDS)
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        old.flush()
        assertFalse(ActiveRuns.hasPending(File(root, ActiveRuns.FILE_NAME)))
        old.chats.db.close()
        try {
            val fresh = Instance(root, updateTime = 2_000L, resumeActive = true)
            assertEquals(0, fresh.asks.get())
        } finally {
            old.scope.coroutineContext.job.cancel()
            hold.countDown()
        }
    }

    @Test
    fun recoveredNowNextAfterOrderingRunsUrgentAskFirst() = runBlocking {
        val root = folder()
        val id = "chat-queue-order"
        val entered = CountDownLatch(1)
        val block = CountDownLatch(1)
        val old = Instance(root, updateTime = 1_000L, model = {
            flow {
                entered.countDown()
                block.await(5, TimeUnit.SECONDS)
            }
        })
        old.worker.say(id, Ask("a1", "Initial request", emptyList(), How.NEXT), "", null) {
            old.store.add(Chat(id, "Queue"))
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        old.worker.say(id, Ask("a-after", "After done", emptyList(), How.AFTER), "", null) {}
        old.worker.say(id, Ask("a-next", "Next step", emptyList(), How.NEXT), "", null) {}
        old.worker.say(id, Ask("a-now", "Urgent stop", emptyList(), How.NOW), "", null) {}
        old.flush()
        old.chats.db.close()
        try {
            val seenOwnersPerAsk = ArrayList<List<String>>()
            val fresh = Instance(root, updateTime = 2_000L, resumeActive = true, model = { n ->
                seenOwnersPerAsk += store.chat(id)!!.path.filter { it.kind == Entry.Kind.OWNER }.map { it.text }
                says("reply $n")
            })
            fresh.worker.join(id)
            fresh.flush()

            assertEquals(2, fresh.asks.get())
            // On the first resumed model call, NOW was prioritized ahead of NEXT, while AFTER waited.
            assertEquals(listOf("Initial request", "Urgent stop", "Next step"), seenOwnersPerAsk[0])
            assertEquals(listOf("Initial request", "Urgent stop", "Next step", "After done"), seenOwnersPerAsk[1])
        } finally {
            old.scope.coroutineContext.job.cancel()
            block.countDown()
        }
    }

    @Test
    fun incompleteSiblingAndEofRetryAndRunFinalToolOnce() = runBlocking {
        val root = folder()
        val id = "chat-incomplete"
        val inst = Instance(
            root,
            updateTime = 1_000L,
            model = { n ->
                when (n) {
                    // Valid sibling + delta-only incomplete sibling must NOT execute either tool.
                    1 -> flow {
                        emit(InferenceEvent.ToolCall(ToolUse("c1", "js", """{"code":"1"}""")))
                        emit(InferenceEvent.ToolDelta("c2", "js", """{"code":"""))
                        emit(InferenceEvent.Completed(Usage(5, 5)))
                    }
                    // Unexpected EOF without Completed must retry, not accept partial words/calls.
                    2 -> flow {
                        emit(InferenceEvent.ToolCall(ToolUse("c1", "js", """{"code":"1"}""")))
                    }
                    3 -> flow {
                        emit(InferenceEvent.ToolCall(ToolUse("c1", "js", """{"code":"final"}""")))
                        emit(InferenceEvent.Completed(Usage(5, 5)))
                    }
                    else -> says("all good")
                }
            },
            tool = { "ok" },
        )
        inst.worker.say(id, Ask("a1", "Run once", emptyList(), How.NEXT), "", null) {
            inst.store.add(Chat(id, "Incomplete"))
        }
        inst.worker.join(id)
        inst.flush()

        assertEquals(4, inst.asks.get())
        assertEquals(listOf("""{"code":"final"}"""), inst.toolsRun)
        assertEquals("all good", inst.store.chat(id)!!.path.last().text)
    }

    @Test
    fun finishReasonLengthWithToolCallFailsCleanlyWithoutExecuting() = runBlocking {
        val root = folder()
        val id = "chat-length"
        val inst = Instance(
            root,
            updateTime = 1_000L,
            model = {
                flow {
                    emit(InferenceEvent.ToolCall(ToolUse("c1", "js", """{"code":"truncated"}""")))
                    emit(InferenceEvent.Completed(Usage(5, 5), FinishReason.LENGTH))
                }
            },
        )
        inst.worker.say(id, Ask("a1", "Big step", emptyList(), How.NEXT), "", null) {
            inst.store.add(Chat(id, "Length"))
        }
        inst.worker.join(id)
        inst.flush()

        assertEquals(1, inst.asks.get())
        assertTrue(inst.toolsRun.isEmpty())
        val last = inst.store.chat(id)!!.path.last()
        assertEquals(Entry.Kind.PROBLEM, last.kind)
        assertTrue(last.text.contains("output limit"))
    }
}
