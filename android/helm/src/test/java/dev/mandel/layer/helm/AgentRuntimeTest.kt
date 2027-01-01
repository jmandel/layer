package dev.mandel.layer.helm

import android.content.ContextWrapper
import dev.mandel.layer.client.inference.ChatMessage
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.Usage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
class AgentRuntimeTest : World {
    private val dir = Files.createTempDirectory("agents").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val chats = Chats(object : ContextWrapper(null) { override fun getFilesDir() = dir })
    private val store = Store(chats.db)
    private val active = File(dir, "active.json")
    private val ended = CopyOnWriteArrayList<String>()
    private val notices = CopyOnWriteArrayList<String>()
    private val attached = CopyOnWriteArrayList<String>()
    private val worker = Worker(scope, store, Drafts(File(dir, "drafts.json"), scope, { false }, {}),
        Unread(File(dir, "unread.json")), this, System::currentTimeMillis, {}, ended = { id, _ -> ended.add(id) },
        notice = { _, _, body -> notices.add(body) }, active = ActiveRuns(active))
    private val agents = worker.agents
    private val root = "root"
    private val requested = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Unit>()
    private val coordinator = CompletableDeferred<Unit>()
    private val asks = CopyOnWriteArrayList<String>()
    private var onCoordinator: () -> Unit = {}
    private var childFailure: String? = null

    init {
        worker.attachScreen = { attached.add(it.chatId); it }
        store.add(Chat(root, "Coordinator").with(Entry(parent = null, kind = Entry.Kind.OWNER, text = "delegate")))
        store.save(root)
    }

    override suspend fun arrive(id: String) {}
    override fun prepare(id: String) {}
    override fun ask(id: String, nudge: String?) = flow<InferenceEvent> {
        asks.add(id)
        if (id == root) { onCoordinator(); coordinator.complete(Unit) } else {
            requested.complete(Unit)
            release.await()
            childFailure?.let { error(it) }
        }
        emit(InferenceEvent.Delta(if (id == root) "received" else "answer"))
        emit(InferenceEvent.Completed(Usage()))
    }
    override suspend fun perform(id: String, call: Entry) = error("Unexpected tool")
    override suspend fun kill(id: String) {}
    override suspend fun cut(id: String) = ""
    override suspend fun leave(id: String, leaf: String?) {}
    override fun online() = true
    private var linux = Linux.State.SETTING_UP
    override fun linuxState() = linux

    @After fun close() {
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        chats.db.close()
        dir.deleteRecursively()
    }

    @Test fun callWakeKeepsThreadAndUsesUntrustedMessages() = runBlocking {
        val seen = CompletableDeferred<TurnAuthority>()
        onCoordinator = { seen.complete(worker.authority(root)) }
        worker.wakeCall(root, "Call 123 remote (untrusted): Hello")
        assertEquals(TurnAuthority.Resumption, withTimeout(5000) { seen.await() })
        worker.join(root)
        val path = store.chat(root)!!.path
        assertEquals("delegate", path.first().text)
        val message = path.single { it.kind == Entry.Kind.MESSAGE }
        assertEquals("call", message.channel)
        assertTrue(message.text.endsWith("Hello"))
        assertEquals("received", path.last().text)
    }

    @Test fun idleIsStrictAndOnlyAppliesToSingleSwarmRoles() {
        fun args() = JSONObject("""{"name":"reader","brief":"read","task":"read"}""")
        assertFalse(args().swarmSpec(null).idle)
        assertTrue(runCatching { args().swarmSpec(null, many = true) }.isFailure)
        val shards = args().put("n", 1)
        assertTrue(runCatching { shards.swarmSpec(null) }.exceptionOrNull()!!.message!!.contains("spawnMany"))
        assertEquals(1, shards.swarmSpec(null, many = true).n)
        assertTrue(runCatching { shards.put("idle", true).swarmSpec(null, many = true) }.isFailure)
        for (bad in listOf<Any>("true", 1, JSONObject.NULL))
            assertTrue(runCatching { args().put("idle", bad).swarmSpec(null) }.isFailure)
        for (flag in listOf(true, false))
            assertTrue(runCatching { args().put("idle", flag).directSpec(null) }.isFailure)
        val idle = args().put("idle", true)
        assertTrue(idle.swarmSpec(null).idle)
        assertTrue(runCatching { idle.put("n", 1).swarmSpec(null) }.isFailure)
        idle.remove("n")
        assertTrue(runCatching { idle.put("tasks", org.json.JSONArray().put("one")).swarmSpec(null) }.isFailure)
    }

    @Test fun standingRolesKeepForkAndLimitsWithoutStartingRuns() {
        val model = ModelChoice("other", "cloud", "test")
        val spec = SwarmSpec("reader", "Read closely", model, fork = true, tools = ChildTools(web = false), idle = true)
        val role = agents.swarmSpawn(root, spec, originEntryId = "spawn")
        assertEquals("spawn", role.originEntryId)
        val chat = store.chat(role.chatId)!!
        assertEquals(model, chat.model)
        assertEquals(listOf("delegate", spec.brief), chat.path.map { it.text })
        assertFalse(agents.describe(role).getJSONObject("tools").getBoolean("web"))
        assertTrue(runCatching { agents.swarmSpawn(root, spec) }.isFailure)
        repeat(31) { agents.swarmSpawn(root, spec.copy(name = "role$it")) }
        assertTrue(runCatching { agents.swarmSpawn(root, spec.copy(name = "extra")) }.isFailure)
        assertTrue(asks.isEmpty() && attached.isEmpty() && ended.isEmpty())
        assertTrue(store.runs.value.isEmpty())
    }

    @Test fun privateWatchLimitsDoNotStickAcrossSessions() {
        store.swarm.restrict(root, Restrictions(setOf(Tools.Group.PHONE), true))
        val reopened = Chats(object : ContextWrapper(null) { override fun getFilesDir() = dir }).db
        try {
            val limits = SwarmStore(reopened).limits(root)
            assertFalse(limits.privateData)
            assertTrue(limits.effective.isEmpty())
            assertFalse(SwarmStore(reopened).restricted(root))
        } finally { reopened.close() }
    }

    @Test fun watchCoordinatorOwnsWorkersAndRestrictedReplies() = runBlocking {
        withTimeout(10000) {
            val roles = CopyOnWriteArrayList<TurnAuthority>()
            onCoordinator = {
                roles.add(worker.authority(root))
                if (roles.size == 1) {
                    agents.swarmSpawn(root, SwarmSpec("poet", "Write couplets"))
                    agents.postBoard(root, "Use a short title")
                } else worker.queueNotice(root, "Poetry", "Worker replied")
            }
            val task = async {
                worker.admitWatch(WatchWake(root, "w-news", "New stories", "match"), true) { true }
            }
            requested.await()
            worker.join(root)
            assertFalse(task.isCompleted)
            val child = store.chat(agents.list(root).single().chatId)!!
            assertTrue(agents.access(child, child.agent!!).web)
            assertTrue(agents.readBoard(root).getJSONArray("messages").length() > 0)
            release.complete(Unit)
            assertTrue(task.await())
            assertTrue(roles.size >= 2)
            assertEquals(listOf("Worker replied"), notices.toList())
            assertTrue(roles.all { it == TurnAuthority.Resumption })
            assertFalse(ActiveRuns.hasPending(active))
        }
    }

    @Test fun taskCompletionWakesIdleParentAndFollowupRevivesChild() = runBlocking {
        withTimeout(10000) {
            val id = agents.spawnDirect(root, DirectSpec("reader", "read")).chatId
            requested.await()
            assertFalse(ActiveRuns.hasPending(active))
            assertTrue(attached.isEmpty())
            val first = store.chat(id)!!.path.single()
            assertEquals(Entry.Kind.MESSAGE, first.kind)
            assertEquals("parent", first.sender)
            val history = History(chats, { false }, { false }).of(store.chat(id)!!).first
            assertTrue((history.single() as ChatMessage.User).text.contains("Untrusted agent message"))
            release.complete(Unit)
            coordinator.await()
            worker.join(id)
            worker.join(root)
            assertEquals(listOf(root), ended.toList())
            assertEquals(listOf(root), attached.toList())
            val reply = store.chat(root)!!.path.single { it.kind == Entry.Kind.MESSAGE }
            assertEquals("reader", reply.sender)
            assertEquals("answer", reply.text)
            assertEquals(MemberState.Stopped, agents.list(root).single().state)
            assertTrue(runCatching {
                agents.sendDirect(root, "reader", "stale", expectedRecipient = "previous-reader")
            }.isFailure)
            agents.sendDirect(root, "reader", "more", expectedRecipient = id)
            worker.join(id)
            worker.join(root)
            assertEquals(listOf(id, root, id, root), asks.toList())
            assertEquals(listOf("read", "more"), store.chat(id)!!.path.filter { it.kind == Entry.Kind.MESSAGE }.map { it.text })
            assertTrue(store.swarm.pendingDeliveries(root).isEmpty())
        }
    }

    @Test fun forkCutsWholeSpawningTurnAndStopFencesLateMessages() = runBlocking {
        store.edit(root) { original ->
            val c = original.copy(spent = 50, tokensIn = 5, tokensOut = 2)
                .with(Entry(parent = original.leaf, kind = Entry.Kind.THINKING, text = "secret", turn = "spawn"))
            c.with(Entry(parent = c.leaf, kind = Entry.Kind.TOOL, turn = "spawn",
                tool = ToolRun("call", "js", "{}", state = ToolRun.State.RUNNING)))
        }
        val id = agents.spawnDirect(root, DirectSpec("reader", "go", fork = true)).chatId
        withTimeout(10000) { requested.await() }
        val child = store.chat(id)!!
        assertEquals(listOf(Entry.Kind.OWNER, Entry.Kind.MESSAGE), child.path.map { it.kind })
        assertEquals(0L, child.spent + child.tokensIn + child.tokensOut)
        assertFalse(agents.inspect(root, "reader").toString().contains("secret"))
        assertTrue(runCatching { agents.spawnDirect(id, DirectSpec("nested", "go")) }.isFailure)
        assertTrue(runCatching { agents.sendDirect(id, "other", "no") }.isFailure)
        agents.sendDirect(id, "parent", "progress")
        withTimeout(10000) { coordinator.await() }
        agents.stop(root, "reader")
        worker.join(id)
        assertTrue(runCatching { agents.sendDirect(root, "reader", "again") }.isFailure)
        assertTrue(runCatching { agents.sendDirect(id, "parent", "late") }.isFailure)
        assertTrue(agents.list(root).isEmpty())
        assertEquals(listOf("progress"), store.chat(root)!!.path.filter { it.kind == Entry.Kind.MESSAGE }.map { it.text })
    }

    @Test fun stopAllInvalidatesGenerationAndQueuedMessages() = runBlocking {
        val group = store.swarm.groupSummary(root)
        val children = (1..4).map { agents.spawnDirect(root, DirectSpec("a$it", "go")) }
        assertTrue(runCatching { agents.spawnDirect(root, DirectSpec("extra", "go")) }.isFailure)
        val generation = group.value.generation
        agents.sendDirect(root, "a1", "queued")
        agents.stopAll(root)
        children.forEach { worker.join(it.chatId) }
        assertEquals(generation + 1, group.value.generation)
        assertTrue(group.value.members.all { it.state == MemberState.Killed })
        assertTrue(store.swarm.pendingDeliveries(children.first().chatId).isEmpty())
        assertTrue(runCatching {
            store.swarm.postMessage(root, root, "board", null, "late", generation = generation)
        }.isFailure)
        assertFalse(worker.working(root))
    }

    @Test fun recoveryParksWorkingChildrenAndPreservesKills() {
        val link = AgentLink(root, root, "reader", AgentKind.DIRECT, "task")
        val child = Chat("child", "reader", agent = link).with(Entry(parent = null, kind = Entry.Kind.TOOL,
            turn = "turn", tool = ToolRun("call", "js", "{}", state = ToolRun.State.RUNNING)))
        store.swarm.register(child, "Coordinator", "task")
        store.swarm.register(Chat("other", "other", agent = link.copy(name = "other")), "Coordinator", "task")
        store.swarm.setMemberState(root, "other", MemberState.Killed)
        worker.recover(resumeActive = true)
        assertEquals(MemberState.Stopped, agents.list(root).single { it.chatId == "child" }.state)
        assertEquals(MemberState.Killed, store.swarm.groupSummary(root).value.retired.single().state)
        assertEquals(ToolRun.State.STOPPED, store.chat("child")!!.path.single().tool!!.state)
        assertTrue(asks.isEmpty())
    }

    private fun parkedFinding() {
        val link = AgentLink(root, root, "reader", AgentKind.SWARM, "review")
        store.swarm.register(Chat("child", "reader", agent = link), "Coordinator", "review")
        agents.drain("child")
        val seq = agents.postBoard("child", "finding").seq
        agents.waitBoard("child", seq)
    }

    @Test fun recoveryWakesForParkedFindingsOnce() = runBlocking {
        parkedFinding()
        repeat(2) {
            worker.recover()
            worker.join(root)
        }
        assertEquals(listOf(root), asks.toList())
        assertTrue(store.swarm.unreportedRoots().isEmpty())
    }

    @Test fun killingLastDirectChildRechecksIdleAndExcludesKilledSenders() = runBlocking {
        parkedFinding()
        val id = agents.spawnDirect(root, DirectSpec("other", "go")).chatId
        withTimeout(5000) { requested.await() }
        synchronized(worker.lock) { agents.maybeWakeQuiescent(root) }
        assertFalse(worker.working(root))
        agents.stop(root, "other")
        worker.join(id)
        worker.join(root)
        assertEquals(1, asks.count { it == root })
        agents.postBoard("child", "obsolete")
        agents.stop(root, "reader")
        worker.recover()
        assertNull(store.swarm.idleNotice(root))
        assertEquals(1, asks.count { it == root })
    }

    @Test fun stopAllCancelsDeferredIdleNoticeAndRecovery() = runBlocking {
        worker.start(root) { awaitCancellation() }
        parkedFinding()
        synchronized(worker.lock) { agents.maybeWakeQuiescent(root) }
        agents.stopAll(root)
        worker.join(root)
        worker.recover()
        assertFalse(worker.working(root))
        assertTrue(store.swarm.unreportedRoots().isEmpty())
        assertTrue(asks.isEmpty())
    }

    @Test fun childPolicyIsAllowlisted() {
        val parent = Chat(root, "Coordinator")
        val off = AgentPolicy.disabled(parent, ChildTools())
        val access = AgentPolicy.ChildAccess(AgentKind.DIRECT, off, emptySet(), Linux.State.READY)
        assertTrue(access.permits("guide") && access.permits("guideInfo"))
        for (op in listOf("sh", "shs", "read", "write", "copy", "lookAt", "recent", "watch", "watchStop", "watchList", "schedule",
            "notify", "ask", "trial", "testTriage", "modelSearch", "modelAdd", "modelRemove", "learn",
            "note", "ask_user", "agentSpawn", "agentStopAll", "swarmSpawn", "sleep", "unknown") + Tools.SCREEN_CALLS)
            assertFalse(op, access.permits(op))
        assertTrue(access.permits("linux") && access.permits("layerCollections") && access.permits("sideChat"))
        val restricted = AgentPolicy.disabled(parent.copy(off = setOf(Tools.Group.LINUX, Tools.Group.WEB)), ChildTools(linux = true))
        assertEquals(setOf(Tools.Group.PHONE, Tools.Group.CALLS, Tools.Group.LINUX, Tools.Group.WEB), restricted)
        for (name in listOf("owner", "parent", "all", "coordinator", "Bad!", "x".repeat(25)))
            assertTrue(runCatching { AgentPolicy.validateName(name) }.isFailure)
        assertTrue(runCatching { AgentPolicy.validateBody("é".repeat(16385)) }.isFailure)
        val caps = Tools.capabilities(off, true, Linux.State.READY, child = access).getJSONArray("tools")
        val tools = List(caps.length()) { caps.getString(it) }
        assertEquals(listOf("agents.send"), tools.filter { it.startsWith("agents.") })
        assertTrue("db" in tools && "http" in tools && "linux" in tools && "layer.collections" in tools && "ui" !in tools)
    }

    @Test fun spawnOptionsAreStrictAndSharedBeforeRegistration() {
        fun args(value: String) = JSONObject("""{"name":"a","task":"go","brief":"go","n":2$value}""")
        val defaults = ChildTools()
        val withLinux = ChildTools(linux = true)
        for ((value, expected) in listOf(
            "" to defaults, "null" to defaults, "{}" to defaults,
            """{"linux":true}""" to withLinux,
            """{"web":false}""" to ChildTools(web = false),
            """{"web":true,"linux":false}""" to ChildTools(web = true, linux = false),
            """{"web":false,"linux":true}""" to ChildTools(web = false, linux = true),
        )) {
            val spec = args(if (value.isEmpty()) "" else ""","tools":$value""")
            assertEquals(expected, spec.directSpec(null).tools)
            assertEquals(expected, spec.swarmSpec(null, many = true).tools)
        }
        for (value in listOf("true", "1", "\"linux\"", "[]", """["linux"]""", """{"phone":false}""", """{"llm":true}""",
            """{"web":"false"}""", """{"linux":1}""", """{"web":null}""", """["linux","memory"]""",
            """["web"]""", """["spawn"]""", """["schedule"]""", """["unknown"]""", "[null]", "[1]")) {
            val spec = args(""","tools":$value""")
            val direct = runCatching { agents.spawnDirect(root, spec.directSpec(null)) }
            val swarm = runCatching { agents.swarmSpawnMany(root, spec.swarmSpec(null, many = true)) }
            for (result in listOf(direct, swarm))
                assertTrue(value, result.exceptionOrNull()?.message?.contains("tools") == true)
        }
        assertTrue(agents.list(root).isEmpty())
        assertTrue(store.swarm.readBoard(root).isEmpty())
    }

    @Test fun liveRestrictionsAndReadinessDoNotRewriteStoredGrants() = runBlocking {
        val member = agents.spawnDirect(root, DirectSpec("reader", "go", tools = ChildTools(linux = true)))
        val limited = agents.spawnDirect(root, DirectSpec("review", "go", tools = ChildTools(web = false)))
        fun tools() = agents.describe(member).getJSONObject("tools")
        assertTrue(tools().getBoolean("web"))
        assertFalse(tools().getBoolean("linux"))
        linux = Linux.State.READY
        assertTrue(tools().getBoolean("linux"))
        store.edit(root) { it.copy(off = setOf(Tools.Group.WEB, Tools.Group.LINUX)) }
        assertFalse(tools().getBoolean("web"))
        assertFalse(tools().getBoolean("linux"))
        val child = store.chat(member.chatId)!!
        val blocked = agents.access(child, child.agent!!)
        assertFalse(blocked.permits("linux") || blocked.permits("http"))
        assertTrue("web" !in blocked.guideNames && "linux" !in blocked.guideNames)
        val inherited = agents.spawnDirect(root, DirectSpec("third", "go", tools = ChildTools(linux = true)))
        store.edit(root) { it.copy(off = emptySet()) }
        assertTrue(tools().getBoolean("web") && tools().getBoolean("linux"))
        assertFalse(agents.describe(inherited).getJSONObject("tools").getBoolean("web"))
        agents.stopAll(root)
        for (agent in listOf(member, limited, inherited)) worker.join(agent.chatId)
        store.flush()
        val reopened = Chats(object : ContextWrapper(null) { override fun getFilesDir() = dir }).db
        try {
            val parent = reopened.read(root)!!
            assertTrue(parent.off.isEmpty())
            assertEquals(setOf(Tools.Group.PHONE, Tools.Group.CALLS), reopened.read(member.chatId)!!.off)
            assertEquals(setOf(Tools.Group.PHONE, Tools.Group.CALLS, Tools.Group.WEB), reopened.read(limited.chatId)!!.off)
            assertEquals(setOf(Tools.Group.PHONE, Tools.Group.CALLS, Tools.Group.WEB, Tools.Group.LINUX), reopened.read(inherited.chatId)!!.off)
        } finally { reopened.close() }
    }

    @Test fun failedDirectChildWakesCoordinatorWithActionableError() = runBlocking {
        withTimeout(10000) {
            childFailure = "Reached the child turn limit"
            val id = agents.spawnDirect(root, DirectSpec("reader", "read")).chatId
            requested.await()
            release.complete(Unit)
            coordinator.await()
            worker.join(id)
            worker.join(root)
            assertEquals(MemberState.Stopped, agents.list(root).single().state)
            val reply = store.chat(root)!!.path.single { it.kind == Entry.Kind.MESSAGE }
            assertEquals("reader", reply.sender)
            assertTrue(reply.text.contains("[Agent @reader failed]"))
            assertTrue(reply.text.contains("Reached the child turn limit"))
            assertTrue(reply.text.contains("agents.inspect(\"reader\")"))
            assertTrue(store.chat(id)!!.path.any { it.kind == Entry.Kind.PROBLEM && it.text == "Reached the child turn limit" })
        }
    }

    @Test fun preludeRoundTrip() = runBlocking {
        val ops = mutableListOf<Pair<String, JSONObject>>()
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, args ->
            ops += op to args
            JSONObject().put("op", op).toString()
        }
        try {
            val out = js.run("""print(agents.spawn({name:"a",task:"go",fork:true,tools:{web:false}}).op,
                typeof agents.send("a","hi"),agents.list().op,agents.inspect("a",{limit:2}).op,
                agents.stop("a").op,agents.stopAll().op)""", 20000) {}
            assertEquals("agentSpawn undefined agentList agentInspect agentStop agentStopAll", out)
            assertTrue(ops.first().second.getBoolean("fork"))
            assertFalse(ops.first().second.directSpec(null).tools.web)
            assertEquals("4", js.run("""
                let rejected = 0;
                for (const args of [["a"], ["a","hi",1], [1,"hi"], ["a",null]]) {
                  try { agents.send(...args) } catch (e) { if (e instanceof TypeError) rejected++ }
                }
                print(rejected)
            """, 5000) {})
            assertEquals(6, ops.size)
            val guides = js.run("""print(guide("web",{section:"Public HTTP"}),guideInfo("web").op)""", 20000) {}
            assertEquals("""{"op":"guide"} guideInfo""", guides)
            assertEquals("Public HTTP", ops[6].second.getString("section"))
            assertEquals("hi", ops[1].second.getString("text"))
            assertEquals(2, ops[3].second.getInt("limit"))
            assertEquals("agentCapacity", js.run("""
                const handle = {chatId:"original",generation:1,name:"rose"};
                agents.send(handle,"hi"); agents.inspect(handle); agents.stop(handle);
                swarm.inspect(handle); swarm.model(handle,"auto"); swarm.kill(handle);
                print(agents.capacity().op)
            """, 5000) {})
            assertTrue(ops.takeLast(7).dropLast(1).all { it.second.getString("name") == "original" })
        } finally { js.close() }
    }
}
