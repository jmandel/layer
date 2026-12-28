package dev.mandel.layer.helm

import android.content.ContextWrapper
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.Usage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class SwarmBoardTest : World {
    private val dir = Files.createTempDirectory("board").toFile()
    private val chats = Chats(object : ContextWrapper(null) { override fun getFilesDir() = dir })
    private val store = Store(chats.db)
    private val swarm = store.swarm
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val worker = Worker(scope, store, Drafts(File(dir, "drafts"), scope, { false }, {}),
        Unread(File(dir, "unread")), this, System::currentTimeMillis, {})
    private val agents = worker.agents
    private val root = "root"
    private val group = swarm.groupSummary(root)
    private var onAsk: suspend (String) -> Unit = {}

    init {
        store.add(Chat(root, "Coordinator").with(Entry(parent = null, kind = Entry.Kind.OWNER, text = "start")))
        store.save(root)
    }

    override suspend fun arrive(id: String) {}
    override fun prepare(id: String) {}
    override fun ask(id: String, nudge: String?) = flow<InferenceEvent> {
        onAsk(id)
        emit(InferenceEvent.Delta("answer"))
        emit(InferenceEvent.Completed(Usage()))
    }
    override suspend fun perform(id: String, call: Entry) = error("Unexpected tool")
    override suspend fun kill(id: String) {}
    override suspend fun cut(id: String) = ""
    override suspend fun leave(id: String, leaf: String?) {}
    override fun online() = true

    @After fun close() {
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        chats.db.close()
        dir.deleteRecursively()
    }

    private fun register(name: String, kind: AgentKind = AgentKind.SWARM) {
        swarm.register(Chat(name, name, agent = AgentLink(root, root, name, kind, "go")), "group", "go")
        agents.drain(name)
    }

    private fun member(id: String) = group.value.members.single { it.chatId == id }

    @Test fun routingAndBoardOnlyPagination() {
        register("a")
        register("b")
        register("private", AgentKind.DIRECT)
        assertTrue(swarm.postBoard(root, "a", "mail@b @b-long @a").recipients.isEmpty())
        assertEquals(setOf("b"), swarm.postBoard(root, "a", "(@B)").recipients)
        assertEquals(setOf(root), swarm.postBoard(root, "b", "@parent").recipients)
        assertEquals(setOf(root), swarm.postBoard(root, "b", "@coordinator").recipients)
        assertEquals(setOf(root, "a"), swarm.postBoard(root, "b", "@all").recipients)
        assertEquals(setOf("a", "b"), swarm.postBoard(root, root, "@all").recipients)
        val page = agents.readBoard("a", since = 2, limit = 2)
        assertTrue(page.getBoolean("hasMore"))
        assertEquals(5, page.getInt("nextSeq"))
        assertEquals(4, page.getJSONArray("messages").getJSONObject(0).getInt("seq"))
        val exact = agents.readBoard(root, 100, 1, listOf(2, 3, 6))
        assertFalse(exact.getBoolean("hasMore"))
        val rows = exact.getJSONArray("messages")
        assertEquals(2, rows.length())
        assertEquals("coordinator", rows.getJSONObject(0).getString("from"))
        assertEquals("@parent", rows.getJSONObject(1).getString("text"))
        assertTrue(rows.getJSONObject(1).getLong("at") > 0)
        assertTrue(runCatching { swarm.postBoard(root, "a", "é".repeat(4097)) }.isFailure)
    }

    @Test fun privateChildrenCannotAccessBoard() {
        register("private", AgentKind.DIRECT)
        fun access(kind: AgentKind) = AgentPolicy.ChildAccess(kind, emptySet(), emptySet(), Linux.State.NONE)
        for (op in listOf("boardPost", "boardRead", "boardWait")) {
            assertFalse(access(AgentKind.DIRECT).permits(op))
            assertTrue(access(AgentKind.SWARM).permits(op))
        }
        assertFalse(access(AgentKind.SWARM).permits("agentSend"))
        register("peer")
        assertTrue(runCatching { agents.sendDirect("peer", "parent", "hi") }.isFailure)
        assertTrue(runCatching { agents.postBoard("private", "hi") }.isFailure)
        assertTrue(runCatching { agents.readBoard("private") }.isFailure)
        assertTrue(runCatching { agents.waitBoard("private") }.isFailure)
        assertTrue(runCatching { swarm.postBoard(root, "private", "hi") }.isFailure)
    }

    @Test fun checkBeforeParkAndRecovery() {
        register("a")
        register("b")
        val since = group.value.lastSeq
        val post = swarm.postBoard(root, "b", "news")
        assertTrue(swarm.parkWait(root, "a", since, false).alreadyMatched)
        assertEquals(post.seq, swarm.pendingDeliveries("a").single().seq)
        agents.drain("a")
        assertTrue(swarm.parkWait(root, "a", since, false).alreadyMatched)
        assertTrue(swarm.pendingDeliveries("a").isEmpty())
        assertFalse(swarm.parkWait(root, "a", post.seq, false).alreadyMatched)
        worker.recover()
        val restored = SwarmStore(chats.db).groupSummary(root).value.members.associateBy { it.name }
        assertEquals(MemberState.Stopped, restored.getValue("b").state)
        val waiting = restored.getValue("a")
        assertEquals(MemberState.Waiting, waiting.state)
        assertEquals(post.seq.toLong(), waiting.waitSince)
        assertFalse(waiting.mentionsOnly)
        assertEquals(setOf("a"), swarm.postBoard(root, root, "untargeted").recipients)
        assertEquals(MemberState.Working, member("a").state)
        assertEquals(setOf("b"), swarm.postBoard(root, root, "@b").recipients)
        assertEquals(MemberState.Working, member("b").state)
    }

    @Test fun runtimeWaitDetectsPreviouslyDeliveredMentionAndExcludesSelf() {
        register("reader")
        val seq = swarm.postBoard(root, root, "@reader check").seq
        agents.drain("reader")
        assertTrue(agents.waitBoard("reader", seq - 1).getBoolean("wokeImmediately"))
        assertEquals(MemberState.Working, member("reader").state)
        swarm.postBoard(root, "reader", "@reader")
        assertTrue(agents.waitBoard("reader", seq).getBoolean("parked"))
        assertEquals(MemberState.Waiting, member("reader").state)
        assertTrue(runCatching { agents.waitBoard(root, group.value.lastSeq) }.isFailure)
    }

    @Test fun recoveryAdmitsOnlyOverflow() = runBlocking {
        for (i in 1..5) {
            val name = "task-$i"
            swarm.register(Chat(name, name, agent = AgentLink(root, root, name, AgentKind.SWARM, "go")), "group", "go")
        }
        worker.recover()
        worker.join("task-5")
        assertEquals(listOf("task-5"), swarm.readBoard(root).filter { it.body == "answer" }.map { it.sender })
        assertTrue(group.value.members.all { it.state == MemberState.Stopped })
    }

    @Test fun finishPreservesWaitAndOwnerRevivesWithoutDuplicateReply() = runBlocking {
        val parked = CompletableDeferred<JSONObject>()
        onAsk = { id -> parked.complete(agents.waitBoard(id, group.value.lastSeq)) }
        val id = agents.swarmSpawn(root, SwarmSpec("reader", "read", tools = ChildTools(web = false))).single().chatId
        worker.join(id)
        assertTrue(withTimeout(5000) { parked.await() }.getBoolean("parked"))
        assertEquals(MemberState.Waiting, member(id).state)
        assertEquals(1, group.value.lastSeq)
        val model = ModelChoice("New", "acc", "id")
        agents.swarmModel(root, "reader", model)
        assertEquals(model, store.chat(id)!!.model)
        onAsk = { sender -> if (sender != root) agents.postBoard(sender, "result") }
        val feed = swarm.observeBoard(root)
        assertEquals(setOf(id), agents.postBoardAsOwner(root, "@reader continue").recipients)
        worker.join(id)
        assertEquals(MemberState.Stopped, member(id).state)
        assertEquals(listOf("coordinator", "owner", "reader"), swarm.readBoard(root).map { it.sender })
        assertEquals(listOf("coordinator", "owner", "reader"), feed.value.map { it.sender })
        assertFalse(agents.describe(member(id)).getJSONObject("tools").getBoolean("web"))
        assertEquals("owner", store.chat(id)!!.path.last { it.kind == Entry.Kind.MESSAGE }.sender)
        onAsk = {}
        assertEquals(setOf(root), agents.postBoardAsOwner(root, "update?").recipients)
        worker.join(root)
        agents.postBoard(root, "@reader again")
        worker.join(id)
        assertEquals("answer", swarm.readBoard(root).last().body)
    }

    @Test fun shardsForkSwitchAndCapacity() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        onAsk = { gate.await() }
        agents.swarmTitle(root, "Review")
        assertTrue(runCatching { agents.swarmSpawn(root, SwarmSpec("x", "go", tasks = listOf("a"), n = 1)) }.isFailure)
        val pair = agents.swarmSpawn(root, SwarmSpec("read", "check", fork = true,
            tools = ChildTools(web = false, linux = true), tasks = listOf("one", "two")))
        val trio = agents.swarmSpawn(root, SwarmSpec("write", "draft", n = 3))
        assertEquals(listOf("read-1", "read-2"), pair.map { it.name })
        assertEquals("start", store.chat(pair.first().chatId)!!.path.first().text)
        assertEquals("@read-2 check\ntwo", swarm.readBoard(root)[1].body)
        assertEquals("@write-3 draft\nShard 3 of 3", swarm.readBoard(root).last().body)
        assertEquals("Review", agents.swarmStatus(root).getString("title"))
        assertEquals(4, group.value.members.count { it.state == MemberState.Working })
        assertEquals(5, swarm.pendingDeliveries(trio.last().chatId).single().seq)
        val model = ModelChoice("New", "acc", "id")
        assertTrue(runCatching { agents.swarmModel(root, "read-1", model) }.isFailure)
        gate.complete(Unit)
        (pair + trio).forEach { worker.join(it.chatId) }
        worker.join(root)
        assertEquals(5, swarm.readBoard(root).count { it.body == "answer" })
        assertTrue("seqs:[6,7,8,9,10]" in notices().single().text)
        agents.swarmModel(root, "read", model)
        pair.forEach {
            assertEquals(model, store.chat(it.chatId)!!.model)
            assertEquals(setOf(Tools.Group.PHONE, Tools.Group.MEMORY, Tools.Group.WEB), chats.db.read(it.chatId)!!.off)
        }
        agents.swarmKill(root, "read-1")
        assertTrue(runCatching { agents.swarmModel(root, "read-1", model) }.isFailure)
        assertEquals(4, agents.swarmModel(root, "all", ModelChoice()).size)
    }

    private fun notices() = store.chat(root)!!.path.filter {
        it.kind == Entry.Kind.MESSAGE && it.text.startsWith("Swarm idle.")
    }

    @Test fun lastWorkerWaitCoalescesBothFindingsAndRecoveryDoesNotRepeat() = runBlocking {
        val first = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val turns = java.util.concurrent.atomic.AtomicInteger()
        onAsk = { id ->
            when {
                id == root -> { turns.incrementAndGet(); Unit }
                member(id).name == "team-1" -> {
                    agents.postBoard(id, "first finding")
                    first.complete(Unit)
                }
                else -> {
                    first.await()
                    agents.readBoard(id)
                    agents.postBoard(id, "second finding")
                    release.await()
                    agents.waitBoard(id, group.value.lastSeq)
                }
            }
        }
        val pair = agents.swarmSpawn(root, SwarmSpec("team", "review", n = 2))
        worker.join(pair.first().chatId)
        assertEquals(0, turns.get())
        assertTrue(notices().isEmpty())
        release.complete(Unit)
        worker.join(pair.last().chatId)
        worker.join(root)
        assertEquals(MemberState.Waiting, member(pair.last().chatId).state)
        assertEquals(4, group.value.lastSeq)
        assertTrue("seqs:[3,4]" in notices().single().text)
        worker.recover()
        worker.join(root)
        assertEquals(1, turns.get())
    }

    @Test fun busyCoordinatorReadInvalidatesPendingWakeWithoutEmptyTurn() = runBlocking {
        val release = CompletableDeferred<Unit>()
        worker.start(root) { release.await() }
        val id = agents.swarmSpawn(root, SwarmSpec("reader", "review")).single().chatId
        worker.join(id)
        assertNotNull(swarm.idleNotice(root))
        agents.readBoard(root)
        release.complete(Unit)
        worker.join(root)
        worker.join(root)
        assertEquals(listOf(Entry.Kind.OWNER), store.chat(root)!!.path.map { it.kind })
    }

    @Test fun readingDuringAnActiveTurnDoesNotExtendItForAnEmptySummary() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        onAsk = { id ->
            if (id == root) {
                entered.complete(Unit)
                release.await()
                agents.readBoard(root)
            }
        }
        worker.start(root)
        withTimeout(5000) { entered.await() }
        val id = agents.swarmSpawn(root, SwarmSpec("reader", "review")).single().chatId
        worker.join(id)
        release.complete(Unit)
        worker.join(root)
        assertEquals(1, store.chat(root)!!.path.count { it.kind == Entry.Kind.SAY })
        assertTrue(notices().isEmpty())
        assertNull(swarm.idleNotice(root))
    }

    @Test fun restartDefersPendingSummaryUntilNextIdleTransition() = runBlocking {
        val release = CompletableDeferred<Unit>()
        worker.start(root) { release.await() }
        val id = agents.swarmSpawn(root, SwarmSpec("reader", "review")).single().chatId
        worker.join(id)
        val finish = CompletableDeferred<Unit>()
        onAsk = { if (it != root) finish.await() }
        agents.postBoard(root, "@reader again")
        release.complete(Unit)
        worker.join(root)
        assertTrue(notices().isEmpty())
        assertFalse(worker.working(root))
        finish.complete(Unit)
        worker.join(id)
        worker.join(root)
        assertTrue("seqs:[2,4]" in notices().single().text)
        agents.postBoard(root, "@reader next")
        worker.join(id)
        worker.join(root)
        assertEquals(2, notices().size)
        assertTrue("seqs:[6]" in notices().last().text)
    }

    @Test fun addressedDeliveryAndSparseReadLeaveOnlyEarlierGap() = runBlocking {
        val release = CompletableDeferred<Unit>()
        worker.start(root) { release.await() }
        onAsk = { id ->
            if (id != root) {
                agents.postBoard(id, "earlier")
                agents.postBoard(id, "@parent progress")
                agents.postBoard(id, "later")
            }
        }
        val id = agents.swarmSpawn(root, SwarmSpec("reader", "review")).single().chatId
        worker.join(id)
        agents.readBoard(root, seqs = listOf(3, 4))
        release.complete(Unit)
        worker.join(root)
        worker.join(root)
        val path = store.chat(root)!!.path
        assertTrue("seqs:[2]" in notices().single().text)
        assertEquals(listOf("@parent progress", notices().single().text), path.filter { it.kind == Entry.Kind.MESSAGE }.map { it.text })
        assertEquals(1, path.count { it.kind == Entry.Kind.SAY })
        assertTrue(swarm.pendingDeliveries(root).isEmpty())
    }

    @Test fun failedSwarmWorkerPostsActionableErrorAndWakesCoordinator() = runBlocking {
        val woke = CompletableDeferred<Unit>()
        onAsk = { id ->
            if (id == root) woke.complete(Unit)
            else error("Provider returned HTTP 503")
        }
        val id = agents.swarmSpawn(root, SwarmSpec("astra", "draft couplets")).single().chatId
        worker.join(id)
        withTimeout(5000) { woke.await() }
        worker.join(root)
        assertEquals(MemberState.Stopped, member(id).state)
        val alert = swarm.readBoard(root).last()
        assertEquals("astra", alert.sender)
        assertTrue(alert.body.contains("@parent [Worker @astra failed]"))
        assertTrue(alert.body.contains("Provider returned HTTP 503"))
        assertTrue(alert.body.contains("swarm.inspect(\"astra\")"))
        assertTrue(alert.body.contains("swarm.model(...)"))
        assertEquals(alert.body, store.chat(root)!!.path.last { it.kind == Entry.Kind.MESSAGE }.text)
    }

    @Test fun preludeRoundTrip() = runBlocking {
        val ops = mutableListOf<Pair<String, JSONObject>>()
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, args ->
            ops += op to args
            JSONObject().put("op", op).toString()
        }
        try {
            val output = js.run("""print(swarm.title("test").op, swarm.spawn({name:"a",brief:"go",n:2,tools:{linux:true}}).op,
                swarm.status().op, swarm.inspect("a-1").op, swarm.model("a","auto").op,
                board.post("hi").op, board.read({seqs:[3]}).op, board.wait({since:4,mentionsOnly:false}).op,
                swarm.kill("a-1").op, swarm.stopAll().op)""", 20000) {}
            assertEquals("swarmTitle swarmSpawn swarmStatus swarmInspect swarmModel boardPost boardRead boardWait swarmKill swarmStopAll", output)
            assertTrue(ops[1].second.swarmSpec(null).tools.linux)
            assertEquals(3, ops[6].second.getJSONArray("seqs").getInt(0))
            assertFalse(ops[7].second.getBoolean("mentionsOnly"))
            val errors = js.run("""
                try { board.post("finding", "@parent") } catch (e) { print(e.message) }
                for (const f of [()=>board.post(), ()=>board.post(1), ()=>board.read(7),
                  ()=>board.read(null), ()=>board.read([]), ()=>board.read(undefined),
                  ()=>board.read({since:-1}), ()=>board.read({limit:0}), ()=>board.read({seqs:[0]}),
                  ()=>board.read({seqs:[2147483648]}), ()=>board.read({seqs:1}), ()=>board.read({limt:1}),
                  ()=>board.read({},{}), ()=>board.wait({},{}), ()=>board.wait({since:1.2}),
                  ()=>board.wait({since:2147483648}), ()=>board.wait({mentionsOnly:1}),
                  ()=>board.wait({limit:1}), ()=>board.wait(new Date())]) {
                  try { f(); print("accepted") } catch (e) { if (!(e instanceof TypeError)) print(e) }
                }
                print(board.read().op, board.wait().op, board.read({since:0,limit:1}).op)
            """, 5000) {}
            assertEquals("board.post(text) takes one string; include @parent or @name inside text\nboardRead boardWait boardRead", errors)
            assertEquals(13, ops.size)
        } finally { js.close() }
    }
}
