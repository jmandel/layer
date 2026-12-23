package dev.mandel.layer.helm

import android.content.ContextWrapper
import dev.mandel.layer.client.inference.ChatMessage
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.ToolUse
import dev.mandel.layer.client.inference.Usage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** What becomes of what the owner says to a chat that's working. */
class WorkerTest {
    private val roots = ArrayList<File>()
    private val scopes = ArrayList<CoroutineScope>()

    @After fun done() { runBlocking { scopes.forEach { it.coroutineContext.job.cancelAndJoin() } }; roots.forEach { it.deleteRecursively() } }

    private fun folder(): File = Files.createTempDirectory("helm").toFile().also { roots += it }

    /** Helm without a phone, on the files in [root]. */
    private inner class Helm(val root: File = folder()) : World {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        val chats = Chats(object : ContextWrapper(null) { override fun getFilesDir(): File = root })
        val store = Store(chats::save)
        val deleted: MutableList<String> = Collections.synchronizedList(ArrayList())
        val drafts = Drafts(File(root, "drafts.json"), scope, { false }, { deleted += it.id })
        val unread = Unread(File(root, "unread.json"))
        val worker = Worker(scope, store, drafts, unread, this, System::currentTimeMillis, { deleted += it.id })
        val history = History(chats, { true }, { false })

        /** What each request to the model had in it. */
        val asked: MutableList<List<ChatMessage>> = Collections.synchronizedList(ArrayList())
        /** The answer to the nth request. */
        @Volatile var model: (n: Int) -> Flow<InferenceEvent> = { says("done") }
        @Volatile var tool: suspend (args: String) -> String = { "ok" }
        val kills = AtomicInteger()
        val cuts = AtomicInteger()
        val left = AtomicInteger()
        var leaving: suspend () -> Unit = {}

        init { store.list.value = chats.all(); worker.recover() }

        override suspend fun arrive(id: String) {}
        override fun ask(id: String, nudge: String?): Flow<InferenceEvent> { asked += history.of(store.chat(id)!!).first; return model(asked.size) }
        override suspend fun perform(id: String, call: Entry): String {
            if (store.run(id)?.screen == null) store.change(id) { it.copy(screen = 7) }
            return tool(call.tool!!.args)
        }
        override suspend fun kill(id: String) { kills.incrementAndGet() }
        override suspend fun cut(id: String): String { cuts.incrementAndGet(); return Told.cutOff("sh(x)", null, "") }
        override suspend fun leave(id: String, leaf: String?) { left.incrementAndGet(); leaving() }
        override fun online() = true

        fun say(text: String, how: How = How.NEXT, files: List<Attached> = emptyList(), at: Int? = null): String {
            val a = Ask(newId(), text, files, how)
            worker.say(C, a, "", at) { if (store.chat(C) == null) store.list.value = listOf(Chat(C, "")) + store.list.value.orEmpty() }
            return a.id
        }
        val queued get() = store.run(C)?.queued.orEmpty()
        val order get() = queued.map { it.text }
        val chat get() = store.chat(C)!!
        val told get() = chat.path.filter { it.kind == Entry.Kind.OWNER }.map { it.text }
        val results get() = chat.path.mapNotNull { it.tool?.output }
        suspend fun over() { withTimeout(20_000) { store.runs.first { it.isEmpty() } } }
        /** Killed, and started again. On a copy of its files, since nothing here can really be killed. */
        fun again() = Helm(folder().also { root.copyRecursively(it, overwrite = true) }).also { scope.cancel() }
    }

    private fun says(text: String) = flow { emit(InferenceEvent.Delta(text)); emit(InferenceEvent.Completed(Usage())) }
    private fun calls(vararg args: String) = flow {
        for ((i, a) in args.withIndex()) emit(InferenceEvent.ToolCall(ToolUse("c$i-${newId()}", "js", "{\"code\":\"$a\"}")))
        emit(InferenceEvent.Carry("[\"signed\"]"))
        emit(InferenceEvent.Completed(Usage()))
    }
    private fun file(id: String) = Attached(id, id, "text/plain", 1)
    /** A run that hangs is caught in 20 s by [Helm.over]. This is only for the rest, and long, since a busy machine is slow. */
    private fun test(f: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(600_000) { f() } }
    private fun spin(n: Int) = repeat(n) { Thread.onSpinWait() }

    /** Working on a call that ends when told to. */
    private suspend fun busy(h: Helm = Helm()): Pair<Helm, CompletableDeferred<Unit>> {
        val inCall = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        h.model = { if (it == 1) calls("one", "two") else says("done") }
        h.tool = { inCall.complete(Unit); go.await(); "ok" }
        h.say("start")
        inCall.await()
        return h to go
    }

    /** Every call has one result, right after its turn and in order; and calls go back only with what the provider signed. */
    private fun paired(messages: List<ChatMessage>) {
        var i = 0
        while (i < messages.size) {
            val m = messages[i++]
            assertFalse("a result without its call: $messages", m is ChatMessage.ToolResult)
            if (m !is ChatMessage.Assistant) continue
            assertTrue(m.text.isNotEmpty() || m.calls.isNotEmpty())
            if (m.calls.isNotEmpty()) assertEquals("[\"signed\"]", m.carry)
            for (c in m.calls) {
                org.json.JSONObject(c.arguments)
                val r = messages.getOrNull(i++)
                assertTrue("a call without its result: $messages", r is ChatMessage.ToolResult && r.callId == c.id && r.output.isNotEmpty())
            }
        }
    }

    // ---- those waiting ----

    @Test fun theyWaitInReadingOrder() = test {
        val (h, _) = busy()
        val a = h.say("a", How.AFTER); val b = h.say("b"); h.say("c"); h.say("d", How.AFTER)
        assertEquals(listOf("b", "c", "a", "d"), h.order)
        h.worker.hasten(C, b, How.AFTER)
        assertEquals(listOf("c", "b", "a", "d"), h.order)
        h.worker.hasten(C, a, How.NEXT)
        assertEquals(listOf("c", "a", "b", "d"), h.order)
        // Past the boundary it's read when its neighbours are; at it, as before.
        h.worker.move(C, a, 3)
        assertEquals(listOf("c", "b", "d", "a"), h.order)
        assertEquals(listOf(How.NEXT, How.AFTER, How.AFTER, How.AFTER), h.queued.map { it.how })
        h.worker.move(C, a, 0)
        assertEquals(listOf("a", "c", "b", "d"), h.order)
        assertEquals(listOf(How.NEXT, How.NEXT, How.AFTER, How.AFTER), h.queued.map { it.how })
        h.say("e", How.AFTER, at = 0); h.say("f", How.NEXT, at = 0); h.say("g", How.NEXT, at = 99)
        assertEquals(listOf("f", "a", "c", "g", "e", "b", "d"), h.order)
    }

    @Test fun changedAndRemoved() = test {
        val (h, go) = busy()
        val a = h.say("a", files = listOf(file("f1"), file("f2"))); val b = h.say("b", files = listOf(file("f3")))
        h.worker.edit(C, a, "a2", listOf(file("f2")))
        assertEquals("b", h.worker.remove(C, b)?.text)
        assertEquals(listOf("f1"), h.deleted.toList()) // the removed one may be sent again
        assertNull(h.worker.remove(C, b))
        go.complete(Unit); h.over()
        assertEquals(listOf("start", "a2"), h.told)
        // Read already.
        assertNull(h.worker.take(C, a))
        h.worker.edit(C, a, "late", emptyList()); h.worker.hasten(C, a, How.NOW); h.worker.move(C, a, 0)
        assertEquals(listOf("start", "a2"), h.told)
    }

    /** Helm was killed while the owner could still undo: nobody holds the files, so the daily sweep has them, and only them. */
    @Test fun filesOfARemovedOneAreSwept() = test {
        val (h, _) = busy()
        val gone = h.say("gone", files = listOf(file("gone"))); h.say("kept", files = listOf(file("kept")))
        h.worker.take(C, h.say("editing", files = listOf(file("editing"))))
        h.worker.remove(C, gone)
        for (n in listOf("gone", "kept", "editing")) h.chats.attachment(n).apply { writeText("x"); setLastModified(System.currentTimeMillis() - 25 * 3600_000L) }
        assertEquals(setOf("att-kept"), Unread(File(h.root, "unread.json")).files) // as Helm starts, before it's put back
        val again = h.again()
        for (n in listOf("gone", "kept", "editing")) again.chats.attachment(n).setLastModified(System.currentTimeMillis() - 25 * 3600_000L)
        assertEquals(setOf("att-kept", "att-editing"), again.drafts.files + again.unread.files)
        again.chats.sweep(again.chats.all(), again.drafts.files + again.unread.files)
        assertEquals(listOf(false, true, true), listOf("gone", "kept", "editing").map { again.chats.attachment(it).exists() })
    }

    // ---- when it's read ----

    @Test fun nextIsReadBetweenCalls() = test {
        val (h, go) = busy()
        h.say("wait"); go.complete(Unit); h.over()
        assertEquals(listOf("ok", "Skipped: the owner sent a message."), h.results)
        assertEquals(listOf(ToolRun.State.DONE, ToolRun.State.STOPPED), h.chat.path.mapNotNull { it.tool?.state })
        assertEquals("wait", (h.asked[1].last() as ChatMessage.User).text.substringAfter(") "))
        h.asked.forEach(::paired)
        assertEquals(0, h.kills.get())
    }

    @Test fun nextEndsAProgramWhateverItCatches() = test {
        val h = Helm()
        val steps = AtomicInteger()
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }, nap = { h.worker.nap(C, it) }) { _, _ -> h.worker.check(C); steps.incrementAndGet(); "ok" }
        h.model = { if (it == 1) calls("x", "y") else says("done") }
        h.tool = { js.run("for (let i = 0;; i++) { try { sh('x'); print('step ' + i); sleep(0.05) } catch (e) { print('caught') } }", 20_000) {}.let { if (js.halted) Told.halted("sh(x)") + "\n" + it else it } }
        h.say("start"); while (steps.get() < 3) delay(5)
        h.say("wait"); h.over()
        val (first, second) = h.results
        assertTrue(first, first.startsWith("Stopped here, before its next step: the owner sent a message. What it did so far stands. The last thing it did: sh(x).\nstep 0\nstep 1"))
        assertFalse("caught" in first)
        assertEquals("Skipped: the owner sent a message.", second)
        assertEquals(ToolRun.State.STOPPED, h.chat.path.first { it.tool != null }.tool!!.state)
    }

    @Test fun afterIsReadOneAtATimeInTheSameRun() = test {
        val (h, go) = busy()
        h.say("a", How.AFTER); h.say("b", How.AFTER); go.complete(Unit); h.over()
        assertEquals(listOf("ok", "ok"), h.results)
        assertEquals("OWNER TOOL TOOL SAY OWNER SAY OWNER SAY", h.chat.path.joinToString(" ") { it.kind.name })
        assertEquals(1, h.left.get())
    }

    @Test fun nowDuringACallKeepsTheScreenAndTheRun() = test {
        val (h, _) = busy()
        val run = h.store.run(C)!!
        h.model = { flow { awaitCancellation() } }
        h.say("stop that", How.NOW)
        while (h.asked.size < 2) delay(5)
        assertEquals(7, h.store.run(C)!!.screen)
        assertEquals(run.startedAt, h.store.run(C)!!.startedAt)
        assertEquals(0, h.left.get())
        assertTrue(h.kills.get() > 0)
        assertEquals("Cut off: the owner sent a message while this ran. What it did before that stands. It was in the middle of sh(x), which may or may not have gone through: check before you do it again. What was on keep is gone.", h.results[0])
        assertEquals("Skipped: the owner sent a message.", h.results[1])
        paired(h.asked[1])
    }

    @Test fun nowDuringTheAnswerKeepsItsWordsAndNoCalls() = test {
        val h = Helm()
        val far = CompletableDeferred<Unit>()
        h.model = { n -> if (n > 1) says("done") else flow {
            emit(InferenceEvent.Thinking("hm")); emit(InferenceEvent.Delta("I'll look")); emit(InferenceEvent.ToolDelta("c", "js", "{\"code\":\"a"))
            emit(InferenceEvent.Delta("and more")); far.complete(Unit); awaitCancellation()
        } }
        h.say("start"); far.await(); h.say("no", How.NOW); h.over()
        assertEquals(listOf("start", "hm", "I'll look", "and more", "no", "done"), h.chat.path.map { it.text })
        assertEquals(0, h.cuts.get())
        assertEquals(0, h.kills.get())
        h.asked.forEach(::paired)
    }

    @Test fun nowBringsWhatWasForTheNextStepAndLeavesTheRest() = test {
        val (h, _) = busy()
        h.say("later", How.AFTER); h.say("next"); val c = h.say("c", How.AFTER)
        h.worker.hasten(C, c, How.NOW); h.over()
        assertEquals(listOf("start", "c", "next", "later"), h.told)
    }

    @Test fun nowEndsAWaitToTryAgain() = test {
        val h = Helm()
        h.model = { if (it == 1) flow { emit(InferenceEvent.Failed(InferenceError(InferenceErrorCode.RATE_LIMITED, "busy"))) } else says("done") }
        h.say("start")
        h.store.runs.first { it[C]?.status == "Trying again" }
        h.say("now", How.NOW)
        withTimeout(1_500) { h.over() }
        assertEquals(listOf("start", "now"), h.told)
    }

    // ---- what goes back to the draft ----

    @Test fun stoppingPutsThemUnderTheDraftWithTheirFiles() = test {
        val (h, _) = busy()
        h.drafts.write(C, "half")
        h.say("b", How.AFTER, listOf(file("f2"))); h.say("a", files = listOf(file("f1")))
        h.worker.stop(C); h.over()
        assertEquals(Draft("half\na\nb", listOf(file("f1"), file("f2"))), h.drafts[C])
        assertEquals(listOf("start"), h.told)
        assertEquals(Worker.STOPPED, h.chat.path.last().text)
        assertEquals("Skipped: the owner stopped it.", h.results[1])
        assertTrue(h.deleted.isEmpty())
        assertEquals("half\na\nb", h.again().drafts[C].text)
    }

    @Test fun stoppingAddsToOneBeingChanged() = test {
        val (h, _) = busy()
        val a = h.say("a"); h.say("b")
        assertEquals("a", h.worker.take(C, a)?.text)
        h.worker.stop(C); h.over()
        assertEquals("a\nb", h.drafts[C].text)
        assertEquals(listOf("start"), h.told)
    }

    @Test fun failingDoesToo() = test {
        val h = Helm()
        val go = CompletableDeferred<Unit>()
        h.model = { flow { go.await(); emit(InferenceEvent.Delta("half an")); emit(InferenceEvent.Failed(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "broken"))) } }
        h.say("start"); while (h.asked.isEmpty()) delay(1)
        h.say("a", files = listOf(file("f1"))); go.complete(Unit); h.over()
        assertEquals(Draft("a", listOf(file("f1"))), h.drafts[C])
        assertEquals("broken", h.chat.path.last().text)
    }

    @Test fun beingKilledDoesToo() = test {
        val (h, _) = busy()
        h.say("a", files = listOf(file("f1"))); h.say("b", How.AFTER)
        val again = h.again()
        assertEquals(Draft("a\nb", listOf(file("f1"))), again.drafts[C])
        val third = again.again()
        assertEquals("a\nb", third.drafts[C].text)
        assertTrue(third.unread.files.isEmpty())
    }

    /** Killed at any moment while a message moves, it's in one place on the next start. */
    @Test fun aCrashAtAnyPointNeitherLosesNorDoublesIt() = test {
        val chat = "chats2/$C.json"
        fun disk(h: Helm) = listOf(chat, "drafts.json", "unread.json").associateWith { File(h.root, it).takeIf(File::exists)?.readText() }
        fun check(files: Map<String, String?>, what: String) {
            val root = folder()
            for ((n, s) in files) if (s != null) File(root, n).apply { parentFile!!.mkdirs(); writeText(s) }
            var h = Helm(root)
            repeat(2) {
                val all = h.told + h.drafts[C].text.lines()
                assertEquals("$what: $all", 1, all.count { it == "precious" })
                h = h.again()
            }
        }
        /** [order] is that in which they're written. */
        fun moments(before: Map<String, String?>, after: Map<String, String?>, order: List<String>, what: String) {
            for (n in 0..order.size) check(before + order.take(n).associateWith { after[it] }, "$what, $n written")
        }
        for (what in listOf("stop", "edit", "read")) {
            val (h, go) = busy()
            val a = h.say("precious")
            val before = disk(h)
            when (what) {
                "stop" -> { h.worker.stop(C); moments(before, disk(h), listOf("drafts.json", "unread.json"), what) }
                "edit" -> { h.worker.take(C, a); moments(before, disk(h), listOf("drafts.json", "unread.json"), what) }
                "read" -> { go.complete(Unit); h.over(); moments(before, disk(h), listOf(chat, "unread.json"), what) }
            }
        }
        val (h, _) = busy()
        h.say("precious")
        val before = disk(h)
        moments(before, disk(h.again()), listOf("drafts.json", "unread.json"), "starting")
    }

    // ---- races ----

    @Test fun oneSentAsTheRunEndsIsAnswered() = test {
        repeat(300) { n ->
            val h = Helm()
            h.leaving = { delay(n % 2L) }
            h.say("start")
            launch(Dispatchers.Default) { spin(Random(n).nextInt(40_000)); h.say("late", How.entries[n % 3]) }.join()
            h.over()
            assertEquals(listOf("start", "late"), h.told)
            assertEquals(Entry.Kind.SAY, h.chat.path.last().kind)
            h.scope.cancel()
        }
    }

    @Test fun twoForNowAtOnceAreBothReadOnce() = test {
        repeat(100) {
            val (h, _) = busy()
            val waiting = listOf(h.say("a", How.AFTER), h.say("b", How.AFTER))
            waiting.map { launch(Dispatchers.Default) { h.worker.hasten(C, it, How.NOW) } }.forEach { it.join() }
            h.over()
            assertEquals(listOf("a", "b", "start"), h.told.sorted())
            h.asked.forEach(::paired)
            h.scope.cancel()
        }
    }

    @Test fun stoppingDuringANowLeavesItReadOrInTheDraft() = test {
        repeat(200) { n ->
            val (h, _) = busy()
            h.say("a", How.NOW)
            spin(Random(n).nextInt(40_000))
            h.worker.stop(C); h.over()
            assertEquals(1, h.told.count { it == "a" } + h.drafts[C].text.lines().count { it == "a" })
            paired(h.history.of(h.chat).first)
            h.scope.cancel()
        }
    }

    /** It may be read just before the failure, and then it's in the chat; otherwise it's in the draft, or starts another run. */
    @Test fun oneSentAsARunFailsIsInOnePlace() = test {
        var read = 0
        repeat(300) { n ->
            val h = Helm()
            h.model = { flow { emit(InferenceEvent.Delta("half an")); emit(InferenceEvent.Failed(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "broken"))) } }
            h.say("start")
            spin(Random(n).nextInt(40_000))
            h.say("a"); h.over()
            val told = h.told.count { it == "a" }
            assertEquals(1, told + h.drafts[C].text.lines().count { it == "a" })
            assertTrue(h.unread.files.isEmpty() && h.queued.isEmpty())
            read += told
            h.scope.cancel()
        }
        assertTrue("both happened: $read", read in 1..299)
    }

    @Test fun oneSentRightAfterAStopIsAnswered() = test {
        repeat(100) {
            val (h, _) = busy()
            h.say("old"); h.worker.stop(C); h.say("new"); h.over()
            assertEquals(listOf("start", "new"), h.told)
            assertEquals("old", h.drafts[C].text)
            assertEquals("done", h.chat.path.last().text)
            h.scope.cancel()
        }
    }

    @Test fun oneTakenAsItsReadIsInOnePlace() = test {
        repeat(200) { n ->
            val (h, go) = busy()
            val a = h.say("a")
            go.complete(Unit)
            spin(Random(n).nextInt(20_000))
            val got = h.worker.take(C, a); h.over()
            assertEquals(if (got == null) listOf("start", "a") else listOf("start"), h.told)
            assertEquals(if (got == null) "" else "a", h.drafts[C].text)
            h.scope.cancel()
        }
    }

    // ---- what the model is sent ----

    /** Random answers, cut in on at random moments in every way: each request is one any provider takes, and nothing said is lost or read twice. */
    @Test fun everyRequestIsValidWheneverTheyCutIn() = test {
        var slowest = 0L to 0
        for (seed in 0 until 100) {
            val began = System.nanoTime()
            val r = Random(seed)
            val h = Helm()
            h.model = { n ->
                val m = Random(seed * 1000 + n)
                val events = ArrayList<InferenceEvent>()
                if (m.nextBoolean()) events += InferenceEvent.Thinking("hm")
                if (m.nextBoolean()) events += InferenceEvent.Delta("words")
                if (n < 12) repeat(m.nextInt(4)) { i ->
                    val id = "c$n-$i"
                    events += InferenceEvent.ToolDelta(id, "js", "{\"code\":"); events += InferenceEvent.ToolDelta(id, "js", "\"$n$i\"}"); events += InferenceEvent.ToolCall(ToolUse(id, "js", "{\"code\":\"$n$i\"}"))
                }
                if (events.none { it is InferenceEvent.Delta || it is InferenceEvent.ToolCall }) events += InferenceEvent.Delta("words")
                events += InferenceEvent.Carry("[\"signed\"]"); events += InferenceEvent.Completed(Usage())
                flow { for (e in events) { if (m.nextInt(3) == 0) delay(1); emit(e) } }
            }
            h.tool = { delay((it.hashCode() and 3).toLong()); h.worker.check(C); "ok" }
            h.say("start")
            val said = ArrayList<String>()
            repeat(1 + r.nextInt(5)) { i ->
                if (r.nextInt(3) > 0) delay(r.nextLong(4))
                said += "m$i"
                val a = h.say("m$i", How.entries[r.nextInt(3)])
                when (r.nextInt(8)) { 0 -> h.worker.hasten(C, a, How.NOW); 1 -> h.worker.move(C, a, 0); 2 -> h.worker.stop(C) }
            }
            h.over()
            h.asked.toList().forEach(::paired)
            paired(h.history.of(h.chat).first)
            assertEquals("seed $seed", said.sorted(), (h.told - "start" + h.drafts[C].text.lines().filter { it.isNotEmpty() }).sorted())
            assertTrue(h.chat.entries.none { it.tool?.state == ToolRun.State.FORMING || it.tool?.state == ToolRun.State.RUNNING })
            h.scope.cancel()
            slowest = maxOf(slowest, (System.nanoTime() - began) / 1_000_000 to seed, compareBy { it.first })
        }
        println("slowest: ${slowest.first} ms, seed ${slowest.second}") // a stall would show here before it fails
    }

    @Test fun aCallHalfWrittenWhenHelmWasKilledIsLeftOut() {
        val h = Helm()
        val half = ToolRun("c2", "js", "{\"co", state = ToolRun.State.FAILED)
        val whole = ToolRun("c1", "js", "{}", "ok", ToolRun.State.DONE)
        val c = Chat(C, "").with(Entry("q", null, Entry.Kind.OWNER, "q")).with(Entry("s", "q", Entry.Kind.SAY, "words", turn = "t", model = "Auto", carry = "[\"signed\"]"))
        fun sent(vararg tools: ToolRun) = h.history.of(tools.fold(c) { to, t -> to.with(Entry(t.callId, to.leaf, Entry.Kind.TOOL, tool = t, turn = "t", model = "Auto")) }).first
        assertEquals(ChatMessage.Assistant("words"), sent(half).last())
        paired(sent(whole))
        assertEquals(3, sent(whole).size)
    }

    @Test fun aGuestHearsWithItsNextResult() = test {
        val h = Helm()
        h.store.list.value = listOf(Chat(C, ""))
        val said = CompletableDeferred<String>()
        val made = List(2) { Entry(parent = null, kind = Entry.Kind.TOOL, turn = "t", tool = ToolRun("c$it", "js", "{}")) }
        for (e in made) h.store.edit(C) { it.with(e.copy(parent = it.leaf)) }
        val inCall = CompletableDeferred<Unit>()
        h.tool = { inCall.complete(Unit); awaitCancellation() }
        h.worker.start(C) { said.complete(h.worker.serve(C, made)) }
        inCall.await(); h.say("later", How.AFTER); h.say("now", How.NOW)
        assertEquals("now\nlater", said.await())
        assertEquals("Skipped: the owner sent a message.", h.chat.entry(made[1].id)!!.tool!!.output)
    }

    private companion object { const val C = "chat" }
}
