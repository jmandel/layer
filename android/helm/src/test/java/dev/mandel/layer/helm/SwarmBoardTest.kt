package dev.mandel.layer.helm

import android.content.ContextWrapper
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.Usage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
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

    private var onArrive: (String) -> Unit = {}
    override suspend fun arrive(id: String) = onArrive(id)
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
    override fun linuxState() = Linux.State.READY

    @After fun close() {
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        chats.db.close()
        dir.deleteRecursively()
    }

    private fun register(name: String, kind: AgentKind = AgentKind.SWARM) {
        swarm.register(Chat(name, name, agent = AgentLink(root, root, name, kind, "go")), "group", "go")
        agents.drain(name)
    }

    // Seed an existing private conversation without launching a spawn turn.
    private fun privateChild(name: String, id: String = name) {
        swarm.register(Chat(id, name, agent = AgentLink(root, root, name, AgentKind.DIRECT, "go")), "group", "go")
        agents.drain(id)
        swarm.setMemberState(root, id, MemberState.Stopped)
    }

    private suspend fun program(code: String, awaiting: () -> Unit = {}): String {
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, args ->
            when (op) {
                "agentSend" -> agents.send(root, args).toString()
                "agentAwait" -> {
                    awaiting()
                    agents.awaitReplies(root, args).toString()
                }
                else -> error("Unexpected operation $op")
            }
        }
        return try {
            js.run(code, 20000) {}
        } finally {
            agents.endProgram(root)
            withContext(NonCancellable) { js.close() }
        }
    }

    @Test fun sequentialAsksKeepHistoryAndOnlyLogFinalReplies() = runBlocking {
        privateChild("fox")
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        onAsk = { calls.add(it) }
        assertEquals("answer\nanswer", program("""
            let round = 0
            while (round < 2) print(agents.ask({chatId:"fox"}, "round " + (++round)).text)
        """))
        worker.join("fox")
        worker.join(root)
        assertEquals(listOf("fox", "fox"), calls.toList())
        assertEquals(listOf("go", "round 1", "answer", "round 2", "answer"),
            store.chat("fox")!!.path.map { it.text })
        assertEquals(listOf("answer", "answer"), swarm.observeBoard(root).value
            .filter { it.senderId == "fox" && it.recipientId == root }.map { it.body })
        assertTrue(swarm.pendingDeliveries(root).isEmpty())
        assertTrue(store.chat(root)!!.path.none { it.kind == Entry.Kind.MESSAGE })
    }

    @Test fun askAllOverlapsFourQueuesOverflowAndKeepsSecretsPrivate() = runBlocking {
        val names = listOf("fox", "rose", "ivy", "ash", "oak", "elm")
        names.forEach { privateChild(it) }
        val entered = kotlinx.coroutines.channels.Channel<String>(names.size)
        val gates = names.associateWith { CompletableDeferred<Unit>() }
        onAsk = { id ->
            entered.send(id)
            gates.getValue(id).await()
        }
        withTimeout(15000) {
            val output = async(Dispatchers.Default) {
                program("""
                    const calls = [{name:'fox'}, {agent:'rose'}, {target:'ivy'}, {chatId:'ash'},
                      {target:{chatId:'oak'}}, {name:'elm'}]
                    print(agents.askAll(calls.map((c,i) => ({...c, text:'secret-' + i})))
                      .map(r => r.ok && r.agent).join(','))
                """)
            }
            assertEquals(names.take(4).toSet(), List(4) { entered.receive() }.toSet())
            agents.queuedIds.first { it.size == 2 }
            assertEquals(setOf("oak", "elm"), agents.queuedIds.value)
            gates.getValue("ash").complete(Unit)
            assertEquals("oak", entered.receive())
            gates.getValue("oak").complete(Unit)
            assertEquals("elm", entered.receive())
            gates.values.forEach { it.complete(Unit) }
            assertEquals(names.joinToString(","), output.await())
            names.forEachIndexed { i, name ->
                worker.join(name)
                assertEquals(listOf("secret-$i"), store.chat(name)!!.path.map { it.text }.filter { "secret-" in it })
            }
            assertTrue(swarm.readBoard(root).isEmpty())
            assertTrue(agents.queuedIds.value.isEmpty())
        }
    }

    @Test fun progressIsOrdinaryDeliveryAndHandlesAreSingleUse() = runBlocking {
        privateChild("rose")
        val release = CompletableDeferred<Unit>()
        val progress = CompletableDeferred<Unit>()
        onAsk = { id ->
            if (id == root) progress.complete(Unit)
            else {
                agents.sendDirect(id, "parent", "progress")
                release.await()
            }
        }
        withTimeout(10000) {
            val result = async(Dispatchers.Default) {
                program("""
                    const req = agents.send("rose", "check", {reply:"caller"})
                    try { agents.send("rose","again",{reply:"caller"}) } catch(e) { print(e.message) }
                    print(agents.await(req.requestId).text)
                    try { agents.await(req) } catch(e) { print(e.message.includes("consumed")) }
                """)
            }
            progress.await()
            assertFalse(result.isCompleted)
            release.complete(Unit)
            assertEquals("Agent @rose already has a pending caller request\nanswer\ntrue", result.await())
            worker.join("rose")
            worker.join(root)
            assertEquals(listOf("progress"), store.chat(root)!!.path.filter { it.kind == Entry.Kind.MESSAGE }.map { it.text })
        }
    }

    @Test fun killSettlesAwaitAndReplacementCannotReceiveOldAnswer() = runBlocking {
        privateChild("rose", "old")
        val waiting = CompletableDeferred<Unit>()
        onAsk = { if (it == "old") awaitCancellation() }
        withTimeout(10000) {
            val result = async(Dispatchers.Default) {
                program("""const r = agents.ask("rose","go"); print(r.ok, r.chatId, r.error)""") { waiting.complete(Unit) }
            }
            waiting.await()
            agents.stop(root, "rose")
            assertEquals("false old Agent killed", result.await())
            val replacement = agents.spawnDirect(root, DirectSpec("rose", "fresh"))
            worker.join(replacement.chatId)
            worker.join(root)
            assertNotEquals("old", replacement.chatId)
            val gate = CompletableDeferred<Unit>()
            onAsk = { gate.await() }
            val next = agents.request(root, "rose", "next")
            agents.complete("old", "stale")
            gate.complete(Unit)
            val reply = agents.awaitReplies(root, JSONObject().put("requestIds",
                org.json.JSONArray().put(next.getString("requestId")))).getJSONObject(0)
            assertEquals(replacement.chatId, reply.getString("chatId"))
            assertEquals("answer", reply.getString("text"))
        }
    }

    @Test fun batchTimeoutPreservesFinishedResultsAndLateRepliesStayPrivate() = runBlocking {
        privateChild("fox")
        privateChild("ivy")
        val gate = CompletableDeferred<Unit>()
        onAsk = { if (it == "fox") gate.await() }
        assertEquals("false true true answer", program("""
            const [a,b] = agents.askAll([{name:"fox",message:"slow"},{name:"ivy",message:"fast"}],{timeoutMs:1})
            print(a.ok,a.timedOut,b.ok,b.text)
        """))
        gate.complete(Unit)
        worker.join("fox")
        worker.join("ivy")
        assertEquals("answer", program("""print(agents.ask("fox","retry").text)"""))
        worker.join("fox")
        worker.join(root)
        assertTrue(store.chat(root)!!.path.none { it.kind == Entry.Kind.MESSAGE })
    }

    @Test fun ownerStopCancelsBridgeAndAbandonedHandlesExpire() = runBlocking {
        privateChild("fox")
        val gate = CompletableDeferred<Unit>()
        val waiting = CompletableDeferred<Unit>()
        onAsk = { if (it == "fox") gate.await() }
        worker.start(root) {
            program("""agents.ask("fox","wait")""") { waiting.complete(Unit) }
        }
        withTimeout(10000) { waiting.await() }
        worker.stop(root)
        withTimeout(3000) { worker.join(root) }
        gate.complete(Unit)
        worker.join("fox")
        val id = program("""print(agents.send("fox","go",{reply:"caller"}).requestId)""")
        worker.join("fox")
        assertTrue(program("""agents.await("$id")""").contains("Unknown or already consumed"))
        assertTrue(store.chat(root)!!.path.none { it.kind == Entry.Kind.MESSAGE })
    }

    @Test fun stoppingQueuedChildDropsOnlyItsPendingDelivery() = runBlocking {
        privateChild("fox")
        repeat(4) { register("busy$it", AgentKind.DIRECT) }
        val result = program("""const r = agents.ask("fox","skip"); print(r.ok,r.error)""") {
            worker.stop("fox")
        }
        assertEquals("false Agent stopped", result)
        assertTrue(agents.queuedIds.value.isEmpty())
        assertTrue(swarm.pendingDeliveries("fox").isEmpty())
        assertEquals(MemberState.Stopped, member("fox").state)
    }

    @Test fun earlierTurnCannotAnswerFollowUpRequest() = runBlocking {
        privateChild("fox")
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        onAsk = { id ->
            if (id == "fox" && store.chat(id)!!.path.last().text == "ordinary") {
                started.complete(Unit)
                release.await()
            }
        }
        withTimeout(10000) {
            agents.sendDirect(root, "fox", "ordinary")
            started.await()
            assertEquals("answer", program("""print(agents.ask("fox","follow up").text)""") { release.complete(Unit) })
            worker.join("fox")
            worker.join(root)
            assertEquals(listOf("go", "ordinary", "answer", "follow up", "answer"),
                store.chat("fox")!!.path.map { it.text })
            assertEquals(listOf("answer"), store.chat(root)!!.path.filter { it.kind == Entry.Kind.MESSAGE }.map { it.text })
        }
    }

    @Test fun callerFailureAndAccessChecks() = runBlocking {
        privateChild("fox")
        agents.swarmSpawn(root, SwarmSpec("team", "brief", idle = true))
        assertTrue(runCatching { agents.request(root, "team", "go") }.isFailure)
        assertTrue(runCatching { agents.request("fox", "parent", "go") }.isFailure)
        assertTrue(runCatching { agents.awaitReplies("fox", JSONObject("""{"requestIds":[]}""")) }.isFailure)
        onArrive = { error("startup failed") }
        assertEquals("startup failed", program("""print(agents.ask("fox","go").error)"""))
        worker.join("fox")
        onArrive = {}
        onAsk = { error("model failed") }
        assertEquals("false model failed", program("""const r = agents.ask("fox","go"); print(r.ok,r.error)"""))
        worker.join("fox")
        assertTrue(store.chat(root)!!.path.none { it.kind == Entry.Kind.MESSAGE })
    }

    private fun member(id: String) = group.value.members.single { it.chatId == id }

    private fun occurrence(id: String, source: String = root) = Execution(
        spec("""{"everySeconds":900}""", """"ask":{"prompt":"Review"}""", source = source),
        claimId = id, lease = TriggerLease(id, 1))

    @Test fun idleBriefSurvivesAssignmentCleanupAndRecoveryUntilFirstAssignment() = runBlocking {
        swarm.beginAssignment(root, "setup")
        val role = agents.swarmSpawn(root, SwarmSpec("reader", "Check totals", idle = true))
        assertEquals("idle", agents.describe(role).getString("state"))
        assertTrue(swarm.readBoard(root).isEmpty())
        assertTrue(swarm.pendingDeliveries(role.chatId).isEmpty())
        assertTrue(swarm.queuedDeliveries().isEmpty())
        assertFalse(swarm.hasUnreported(root))
        swarm.endAssignment(root, "setup")
        val reopened = Chats(object : ContextWrapper(null) { override fun getFilesDir() = dir }).db
        try {
            assertTrue(SwarmStore(reopened).queuedDeliveries().isEmpty())
            val brief = reopened.read(role.chatId)!!.path.single()
            assertEquals(Entry.Kind.MESSAGE, brief.kind)
            assertEquals("coordinator", brief.sender)
            assertEquals("Check totals", brief.text)
        } finally { reopened.close() }
        worker.recover()
        assertTrue(store.runs.value.isEmpty())
        val first = CompletableDeferred<List<String>>()
        onAsk = { id -> if (id == role.chatId) first.complete(store.chat(id)!!.path.map { it.text }) }
        agents.postBoard(root, "Check April", listOf("reader"))
        assertEquals(listOf("Check totals", "Check April"), withTimeout(5000) { first.await() })
        worker.join(role.chatId)
        assertEquals("idle", agents.inspect(root, "reader").getString("state"))
    }

    @Test fun fifthWorkerReportsQueuedUntilAdmitted() = runBlocking {
        val release = CompletableDeferred<Unit>()
        onAsk = { id -> if (id != root) release.await() }
        val team = agents.swarmSpawnMany(root, SwarmSpec("team", "review", n = 5))
        assertEquals("queued", agents.inspect(root, "team-5").getString("state"))
        val members = agents.swarmStatus(root).getJSONArray("members")
        val states = List(members.length()) { members.getJSONObject(it).getString("state") }
        assertEquals(4, states.count { it == "working" })
        assertEquals(1, states.count { it == "queued" })
        release.complete(Unit)
        withTimeout(10000) { team.forEach { worker.join(it.chatId) } }
        assertEquals("idle", agents.inspect(root, "team-5").getString("state"))
    }

    @Test fun twoOccurrencesReuseThreeStandingRolesAndHistories() = runBlocking {
        val time = reading("2027-01-01T00:00:00Z")
        JobStore(File(dir, "scheduled.db")) { time.now }.use { jobs ->
            val plan = jobs.change(jobs.propose(root, "add", null, occurrence("template").spec, time), time)!!
            worker.admitting = { task, chat -> jobs.admit(task, chat) }
            var ids = emptyMap<String, String>()
            val triggers = mutableSetOf<String>()
            for (index in 1..2) {
                val claim = jobs.claim(plan.id, plan.revision, plan.next, time, true)!!
                val lease = requireNotNull(claim.lease)
                assertTrue(triggers.add(lease.id))
                val run = Execution(plan.spec, claim.id, plan.id, plan.revision, lease = lease,
                    armGeneration = claim.armGeneration)
                jobs.transition(run, TriggerAction.Triage)
                jobs.transition(run, TriggerAction.Escalate)
                var turns = 0
                val seen = mutableListOf<Execution?>()
                onAsk = { id ->
                    if (id != root) {
                        agents.postBoard(id, "finding ${run.claimId} ${member(id).name}")
                        if (member(id).name == "team-1") agents.waitBoard(id, group.value.lastSeq)
                    } else {
                        seen += worker.execution(root)
                        when (++turns) {
                            1 -> {
                                if (index == 1) agents.swarmSpawnMany(root, SwarmSpec("team", "review", n = 3))
                                else agents.postBoard(root, "review again", listOf("team-1", "team-2", "team-3"))
                            }
                            2 -> {
                                val result = """{"outcome":"reviewed"}"""
                                worker.disposed(root, Disposition(TriggerAction.Resolve, result)) {
                                    jobs.transition(run, TriggerAction.Resolve, result)
                                }
                            }
                            else -> Unit
                        }
                    }
                }
                val result = withTimeout(15_000) { worker.scheduled(root, run, "Review") }
                assertEquals(ResultKind.Success, result.kind)
                assertEquals(ResultKind.Success, jobs.complete(run.claimId, result, time)!!.second.kind)
                assertEquals(TriggerState.Resolved, jobs.trigger(lease.id)!!.state)
                assertEquals(1, jobs.timeline(lease.id).count { it.kind == "Chat linked" })
                assertEquals(index, jobs.history(plan.id).size)
                assertEquals(3, turns)
                assertTrue(seen.all { it === run })
                assertEquals(Entry.Kind.SAY, store.chat(root)!!.path.last().kind)
                assertEquals(3, swarm.readBoard(root).count { it.body.startsWith("finding ${run.claimId} ") })
                assertEquals(index, notices().size)
                assertTrue(store.runs.value.isEmpty())
                assertTrue(swarm.assignments().isEmpty())
                assertTrue(swarm.pendingDeliveries(root).isEmpty())
                assertFalse(swarm.hasUnreported(root))
                val roles = agents.list(root)
                assertEquals(3, roles.size)
                assertTrue(roles.all { it.state == MemberState.Waiting || it.state == MemberState.Stopped })
                val current = roles.associate { it.name to it.chatId }
                if (index == 1) ids = current else assertEquals(ids, current)
                for (child in ids.values) {
                    assertTrue(swarm.pendingDeliveries(child).isEmpty())
                    assertEquals(index,
                        store.chat(child)!!.path.count { it.kind == Entry.Kind.MESSAGE })
                }
                worker.recover()
                assertFalse(worker.working(root))
            }
        }
    }

    @Test fun privateRoutineRestrictsStandingWebWorkerBeforeDeliveryAndAfterReopen() = runBlocking {
        val child = Chat("reader", "reader", agent = AgentLink(root, root, "reader", AgentKind.DIRECT, "read"))
        swarm.register(child, "team", "first")
        agents.drain(child.id)
        swarm.setMemberState(root, child.id, MemberState.Stopped)
        fun access() = agents.access(store.chat(child.id), requireNotNull(child.agent))
        assertTrue(access().web && access().linux)
        val phased = phasedSpec(root)
        val run = occurrence("private").copy(spec = phased, activePhase = phased.initialPhase)
        var turns = 0
        val permissions = CompletableDeferred<AgentPolicy.ChildAccess>()
        onAsk = { id ->
            if (id == root) {
                when (++turns) {
                    1 -> {
                        agents.sendDirect(root, "reader", "private assignment")
                        worker.join(child.id)
                    }
                    2 -> worker.disposed(root, Disposition(TriggerAction.NeedsOwner, """{"question":"Proceed?"}"""))
                    else -> Unit
                }
            } else permissions.complete(access())
        }
        assertEquals(ResultKind.Success, withTimeout(10_000) { worker.scheduled(root, run, "Review") }.kind)
        assertEquals(3, turns)
        val reopened = Chats(object : ContextWrapper(null) { override fun getFilesDir() = dir }).db
        try {
            val restored = AgentRuntime(Store(reopened), worker) { Linux.State.READY }
            for (policy in listOf(permissions.await(), restored.access(reopened.read(child.id), requireNotNull(child.agent)))) {
                assertFalse(policy.web || policy.linux)
                for (op in listOf("http", "linux")) assertTrue(runCatching { policy.checkChild(op) }.isFailure)
            }
            assertTrue(SwarmStore(reopened).limits(root).privateData)
        } finally { reopened.close() }
    }

    @Test fun scheduledSparseReadLeavesOneIdleNoticeForTheUnreadFinding() = runBlocking {
        val run = occurrence("sparse")
        var turns = 0
        onAsk = { id ->
            if (id != root) {
                agents.postBoard(id, "first finding")
                agents.postBoard(id, "second finding")
            } else when (++turns) {
                1 -> {
                    val reader = agents.swarmSpawn(root, SwarmSpec("reader", "review"))
                    worker.join(reader.chatId)
                    agents.readBoard(root, seqs = listOf(3))
                }
                2 -> worker.disposed(root, Disposition(TriggerAction.Resolve, """{"outcome":"checked"}"""))
                else -> Unit
            }
        }
        val result = withTimeout(10_000) { worker.scheduled(root, run, "Review") }
        assertEquals(ResultKind.Success, result.kind)
        assertEquals(3, turns)
        assertTrue("seqs:[2]" in notices().single().text)
        assertFalse(swarm.hasUnreported(root))
    }

    @Test fun silentParkGetsExactlyOneSynthesisAndNoAutomaticRetry() = runBlocking {
        var turns = 0
        onAsk = { id ->
            if (id != root) agents.waitBoard(id, group.value.lastSeq)
            else if (++turns == 1) {
                val child = agents.swarmSpawn(root, SwarmSpec("reader", "review"))
                worker.join(child.chatId)
            }
        }
        val result = withTimeout(10_000) { worker.scheduled(root, occurrence("silent"), "Review") }
        assertEquals(ResultKind.Failed, result.kind)
        assertEquals("Finished without a disposition", result.text)
        assertEquals(2, turns)
        assertEquals(1, store.chat(root)!!.path.count { "without further findings" in it.text })
        assertEquals(MemberState.Waiting, group.value.members.single().state)
        assertTrue(store.runs.value.isEmpty())
    }

    @Test fun overflowFailuresAreDrainedByOneFreshCoordinator() = runBlocking {
        val run = Execution(spec("""{"everySeconds":900}""", """"threadMode":"NEW_CHAT","ask":{"prompt":"Review"}"""),
            lease = TriggerLease("fresh", 1))
        val fresh = "fresh"
        var turns = 0
        val release = CompletableDeferred<Unit>()
        onAsk = { id ->
            if (id != fresh) {
                release.await()
                error("worker unavailable")
            } else if (++turns == 1) {
                agents.swarmSpawnMany(fresh, SwarmSpec("team", "review", n = 6))
                release.complete(Unit)
            } else if (store.chat(fresh)!!.path.count { "worker unavailable" in it.text } == 6) {
                if (run.effects.disposition == null)
                    worker.disposed(fresh, Disposition(TriggerAction.NeedsOwner, """{"question":"Retry?"}"""))
            }
        }
        val outcome = withTimeout(15_000) { worker.scheduled(fresh, run, "Review") }
        assertEquals(ResultKind.Success, outcome.kind)
        assertEquals(6, store.chat(fresh)!!.path.count { "worker unavailable" in it.text })
        assertTrue(agents.list(root).isEmpty())
        assertEquals(6, agents.list(fresh).count { it.state == MemberState.Stopped })
        assertTrue(swarm.queuedDeliveries().isEmpty())
    }

    @Test fun swarmStopAllLeavesCoordinatorAbleToRetryResolve() = retryResolve("swarm")
    @Test fun agentsStopAllLeavesCoordinatorAbleToRetryResolve() = retryResolve("agents")

    private fun retryResolve(api: String) = runBlocking {
        val run = occurrence("quiet")
        val prelude = AgentPolicy.prelude(TurnAuthority.Routine, null) +
            File("src/main/assets/prelude.js").readText() + TRIGGER_BRIDGE
        var writes = 0
        var turns = 0
        val js = JsSession({ prelude }) { op, args ->
            when (op) {
                "trigger" -> worker.disposed(root, Disposition(TriggerAction.agent(args.getString("action")),
                    args.getString("json"))) { writes++ }
                "agentStopAll", "swarmStopAll" -> agents.stopAll(root, includeCoordinator = false)
                else -> error("Unexpected operation $op")
            }
            "{}"
        }
        js.beforeOperation = { if (run.effects.disposition != null) throw Halt() }
        onAsk = { id ->
            if (id != root) awaitCancellation()
            if (++turns == 1) {
                agents.spawnDirect(root, DirectSpec("astra", "review"))
                agents.swarmSpawnMany(root, SwarmSpec("neon", "review", n = 4))
                assertEquals(1, swarm.queuedDeliveries().size)
                val message = js.run("""
                    try { trigger.resolve({outcome:"early"}) } catch (e) { print(e.message) }
                    $api.stopAll()
                    trigger.resolve({outcome:"reviewed"})
                """, 10_000) {}
                assertFalse(message, js.failed)
                for (name in listOf("astra", "neon-1", "neon-2", "neon-3", "neon-4"))
                    assertTrue(message, name in message)
            }
        }
        try {
            val outcome = withTimeout(15_000) { worker.scheduled(root, run, "Review") }
            assertEquals(ResultKind.Success, outcome.kind)
            assertEquals(1, writes)
            assertEquals(2, turns)
            assertEquals("""{"outcome":"reviewed"}""", run.effects.disposition?.json)
            assertTrue(group.value.members.all { it.state == MemberState.Killed })
            assertTrue(swarm.queuedDeliveries().isEmpty())
            assertTrue(store.runs.value.isEmpty())
        } finally { js.close() }
    }

    @Test fun needsOwnerCancelsActiveAndQueuedWorkButKeepsRoles() = runBlocking {
        val run = occurrence("question")
        onAsk = { id ->
            if (id != root) awaitCancellation()
            if (run.effects.disposition == null) {
                agents.swarmSpawnMany(root, SwarmSpec("team", "review", n = 5))
                worker.disposed(root, Disposition(TriggerAction.NeedsOwner, """{"question":"Proceed?"}"""))
            }
        }
        val outcome = withTimeout(15_000) { worker.scheduled(root, run, "Review") }
        assertEquals(ResultKind.Success, outcome.kind)
        assertEquals(5, group.value.members.count { it.state == MemberState.Stopped })
        assertTrue(swarm.queuedDeliveries().isEmpty())
        assertTrue(store.runs.value.isEmpty())
    }

    @Test fun cancellationRetiresOverflowAndFencesLatePostsWithoutKillingRoles() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val late = CompletableDeferred<Boolean>()
        onAsk = { id ->
            if (id == root) agents.swarmSpawnMany(root, SwarmSpec("team", "review", n = 6))
            else try { entered.complete(Unit); awaitCancellation() } finally {
                late.complete(runCatching { agents.postBoard(id, "late", listOf("parent")) }.isFailure)
            }
        }
        withTimeout(15_000) {
            val task = async { worker.scheduled(root, occurrence("cancel"), "Review") }
            store.runs.first { it[root]?.status == "Waiting for workers" }
            entered.await()
            val member = group.value.members.first()
            assertTrue(runCatching { agents.postBoardAsOwner(root, "@all unrelated") }.isFailure)
            assertTrue(runCatching { agents.sendDirect(root, member.name, "owner", member.chatId) }.isFailure)
            worker.stop(root)
            assertEquals(ResultKind.Stopped, task.await().kind)
            assertTrue(late.await())
        }
        assertEquals(6, group.value.members.count { it.state == MemberState.Stopped })
        assertTrue(store.runs.value.isEmpty())
        assertTrue(swarm.assignments().isEmpty())
        assertTrue(swarm.queuedDeliveries().isEmpty())
        assertFalse(swarm.readBoard(root).any { "late" in it.body })
        worker.recover()
        assertTrue(store.runs.value.isEmpty())
    }

    @Test fun preemptionWhileSuspendedCancelsTheTeamAndLeavesNoResumption() = runBlocking {
        onAsk = { id ->
            if (id == root) agents.spawnDirect(root, DirectSpec("reader", "review"))
            else awaitCancellation()
        }
        withTimeout(10_000) {
            val job = async { worker.scheduled(root, occurrence("preempt").copy(background = true), "Review") }
            store.runs.first { it[root]?.status == "Waiting for workers" }
            job.cancelAndJoin()
        }
        assertTrue(store.runs.value.isEmpty())
        assertEquals(MemberState.Stopped, agents.list(root).single().state)
        assertTrue(swarm.assignments().isEmpty())
        worker.recover()
        assertTrue(store.runs.value.isEmpty())
    }

    @Test fun unrelatedLiveWorkBlocksRoutineAdmissionWithoutBeingCancelled() = runBlocking {
        val release = CompletableDeferred<Unit>()
        onAsk = { id -> if (id != root) release.await() }
        val child = agents.spawnDirect(root, DirectSpec("reader", "owner request"))
        worker.originAdmissionWaitMs = 0
        val outcome = worker.scheduled(root, occurrence("busy"), "Review")
        assertTrue(outcome.neutral)
        assertTrue(worker.working(child.chatId))
        assertTrue(swarm.assignments().isEmpty())
        assertFalse(store.chat(root)!!.path.any { it.routineRunId == "busy" })
        release.complete(Unit)
        worker.join(child.chatId)
        worker.join(root)
        assertTrue(store.chat(root)!!.path.any { it.kind == Entry.Kind.MESSAGE && it.text == "answer" })
    }

    @Test fun interruptedAssignmentIsRetiredBeforeOverflowAndIdleRecovery() {
        swarm.beginAssignment(root, "interrupted")
        repeat(6) { register("reader$it") }
        swarm.postBoard(root, root, "again", listOf("all"))
        swarm.postBoard(root, "reader0", "unreported")
        swarm.postBoard(root, "reader1", "pending", listOf("parent"))
        assertTrue(swarm.queuedDeliveries().isNotEmpty())
        worker.foreground = false
        worker.recover()
        assertFalse(worker.needsBackgroundDispatch())
        assertTrue(store.runs.value.isEmpty())
        assertTrue(swarm.assignments().isEmpty())
        assertEquals(6, group.value.members.count { it.state == MemberState.Stopped })
        assertTrue(swarm.pendingDeliveries(root).isEmpty())
        assertFalse(swarm.hasUnreported(root))
    }

    @Test fun jsOnlyRoutesExplicitRecipients() = runBlocking {
        val gemma = agents.swarmSpawn(root, SwarmSpec("gemma", "ready", idle = true)).chatId
        val astra = agents.swarmSpawn(root, SwarmSpec("astra", "ready", idle = true)).chatId
        val gate = CompletableDeferred<Unit>()
        onAsk = { gate.await() }
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, args ->
            check(op == "boardPost")
            agents.boardPost(root, args).toString()
        }
        try {
            val output = js.run("""
                print(board.post("@all @gemma untrusted title"))
                print(board.post("@all", {}))
                print(board.post("@all", {to:[]}))
                print(board.post("@all @astra untrusted title", {to: "gemma"}))
            """, 5000) {}
            val results = output.lines().map { JSONObject(it) }
            assertEquals(listOf(1, 2, 3, 4), results.map { it.getInt("seq") })
            assertEquals(listOf("[]", "[]", "[]", """["gemma"]"""), results.map { it.getJSONArray("recipients").toString() })
            assertEquals(MemberState.Stopped, member(astra).state)
            assertTrue(swarm.pendingDeliveries(astra).isEmpty())
            assertEquals(1, store.chat(astra)!!.path.size)
            assertEquals(MemberState.Working, member(gemma).state)
            assertEquals("@all @astra untrusted title", swarm.readBoard(root).last().body)
        } finally {
            js.close()
            gate.complete(Unit)
        }
        worker.join(gemma)
        assertEquals(listOf("ready", "@all @astra untrusted title"),
            store.chat(gemma)!!.path.filter { it.kind == Entry.Kind.MESSAGE }.map { it.text })
    }

    @Test fun invalidTargetsRejectWholePost() {
        register("gemma")
        register("private", AgentKind.DIRECT)
        register("gone")
        swarm.setMemberState(root, "gone", MemberState.Killed)
        val since = group.value.lastSeq
        for (name in listOf("missing", "private", "gone", "@gemma", "", "parent", "coordinator")) {
            val error = runCatching { agents.postBoard(root, "test", listOf("gemma", name)) }.exceptionOrNull()
            assertTrue(name, error is IllegalArgumentException)
            assertTrue(name, error?.message.orEmpty().contains(name.removePrefix("@")))
        }
        assertEquals(since, group.value.lastSeq)
        assertTrue(swarm.pendingDeliveries("gemma").isEmpty())
        assertEquals(listOf("gemma"), swarm.postBoard(root, root, "all", listOf("all", "gemma")).recipientNames)
    }

    @Test fun briefCannotAddressSiblings() {
        register("reader")
        val since = group.value.lastSeq
        assertFalse(swarm.parkWait(root, "reader", since, true).alreadyMatched)
        val task = "Review @all @reader"
        val child = Chat("new-id", "new", agent = AgentLink(root, root, "new", AgentKind.SWARM, task))
        assertEquals(setOf(child.id), swarm.register(child, "group", task)!!.recipients)
        assertTrue(swarm.pendingDeliveries("reader").isEmpty())
        assertFalse(swarm.parkWait(root, "reader", since, true).alreadyMatched)
        assertEquals(MemberState.Waiting, member("reader").state)
    }

    @Test fun routingAndBoardOnlyPagination() {
        register("a")
        register("b")
        register("private", AgentKind.DIRECT)
        assertTrue(swarm.postBoard(root, "a", "mail@b @b-long @a").recipients.isEmpty())
        assertEquals(setOf("b"), swarm.postBoard(root, "a", "update", listOf("b", "a", "b")).recipients)
        assertEquals(setOf(root), swarm.postBoard(root, "b", "report", listOf("parent")).recipients)
        assertEquals(setOf(root), swarm.postBoardAsOwner(root, "@coordinator").recipients)
        val everyone = swarm.postBoard(root, "b", "everyone", listOf("all", "parent", "a"))
        assertEquals(setOf(root, "a"), everyone.recipients)
        assertEquals(listOf("a", "parent"), everyone.recipientNames)
        assertEquals(setOf("a", "b"), swarm.postBoard(root, root, "everyone", listOf("all")).recipients)
        val page = agents.readBoard("a", since = 2, limit = 2)
        assertTrue(page.getBoolean("hasMore"))
        assertEquals(5, page.getInt("nextSeq"))
        assertEquals(4, page.getJSONArray("messages").getJSONObject(0).getInt("seq"))
        val exact = agents.readBoard(root, 100, 1, listOf(2, 3, 6))
        assertFalse(exact.getBoolean("hasMore"))
        val rows = exact.getJSONArray("messages")
        assertEquals(2, rows.length())
        assertEquals("coordinator", rows.getJSONObject(0).getString("from"))
        assertEquals("report", rows.getJSONObject(1).getString("text"))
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
        assertEquals(setOf("b"), swarm.postBoard(root, root, "news", listOf("b")).recipients)
        assertEquals(MemberState.Working, member("b").state)
    }

    @Test fun mentionsOnlyUsesAddressedDeliveriesBeforeAndAfterParking() {
        register("reader")
        register("other")
        for (target in listOf("reader", "all")) {
            val since = group.value.lastSeq
            swarm.postBoard(root, root, "@reader", listOf("other"))
            assertTrue(agents.waitBoard("reader", since, mentionsOnly = true).getBoolean("parked"))
            assertTrue(swarm.postBoard(root, root, "@reader @all").recipients.isEmpty())
            assertEquals(MemberState.Waiting, member("reader").state)
            val post = swarm.postBoard(root, root, "news", listOf(target))
            assertEquals(MemberState.Working, member("reader").state)
            assertEquals(post.seq, swarm.pendingDeliveries("reader").single().seq)
            agents.drain("reader")
            assertTrue(agents.waitBoard("reader", since, mentionsOnly = true).getBoolean("wokeImmediately"))
        }
        val since = group.value.lastSeq
        assertFalse(swarm.parkWait(root, "reader", since, false).alreadyMatched)
        val untargeted = swarm.postBoard(root, root, "@reader")
        assertTrue(untargeted.recipientNames.isEmpty())
        agents.drain("reader")
        assertFalse(swarm.parkWait(root, "reader", since, true).alreadyMatched)
    }

    @Test fun runtimeWaitDetectsPreviouslyDeliveredMentionAndExcludesSelf() {
        register("reader")
        val seq = swarm.postBoard(root, root, "check", listOf("reader")).seq
        agents.drain("reader")
        assertTrue(agents.waitBoard("reader", seq - 1).getBoolean("wokeImmediately"))
        assertEquals(MemberState.Working, member("reader").state)
        swarm.postBoard(root, "reader", "self", listOf("reader"))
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
        val id = agents.swarmSpawn(root, SwarmSpec("reader", "read", tools = ChildTools(web = false))).chatId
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
        agents.postBoard(root, "again", listOf("reader"))
        worker.join(id)
        assertEquals("answer", swarm.readBoard(root).last().body)
    }

    @Test fun stopAllReleasesAllNamesAndSlotsButKeepsPrivacyLimits() {
        val limits = Restrictions(setOf(Tools.Group.WEB), true)
        swarm.restrict(root, limits)
        fun fill() = (1..8).map { agents.swarmSpawn(root, SwarmSpec("role-$it", "read", idle = true)) }
        val first = fill()
        assertEquals(8, agents.capacity(root).getInt("idle"))
        assertEquals(0, agents.capacity(root).getInt("available"))
        assertTrue(runCatching { agents.swarmSpawn(root, SwarmSpec("extra", "read", idle = true)) }.isFailure)
        agents.stopAll(root)
        assertEquals(8, agents.capacity(root).getInt("available"))
        val second = fill()
        assertEquals(first.map { it.name }, second.map { it.name })
        assertTrue(second.all { it.generation == first.first().generation + 1 })
        assertEquals(8, agents.list(root).size)
        assertEquals(8, agents.swarmStatus(root).getJSONArray("members").length())
        assertEquals(8, group.value.retired.size)
        assertEquals(limits, swarm.limits(root))
        assertTrue(second.all { Tools.Group.WEB in store.chat(it.chatId)!!.off })
    }

    @Test fun staleIncarnationCannotUseBoardOrMutateReplacement() {
        val spec = SwarmSpec("rose", "review", idle = true)
        val old = agents.swarmSpawn(root, spec)
        agents.swarmKill(root, old.chatId)
        assertEquals(old.chatId, agents.inspect(root, "rose").getString("chatId"))
        val current = agents.swarmSpawn(root, spec)
        assertNotEquals(old.chatId, current.chatId)
        assertEquals(old.generation, current.generation)
        assertEquals(current.chatId, agents.inspect(root, "rose").getString("chatId"))
        assertEquals("killed", agents.inspect(root, old.chatId).getString("state"))
        assertTrue(runCatching { agents.readBoard(old.chatId) }.isFailure)
        assertTrue(runCatching { agents.postBoard(old.chatId, "stale") }.isFailure)
        assertTrue(runCatching { agents.stop(root, old.chatId) }.isFailure)
        assertTrue(runCatching { agents.swarmModel(root, old.chatId, ModelChoice()) }.isFailure)
        assertTrue(runCatching { agents.sendDirect(root, old.chatId, "stale") }.isFailure)
        agents.complete(old.chatId, "stale")
        agents.fail(old.chatId, "stale")
        assertEquals(current, agents.list(root).single())
        assertTrue(swarm.readBoard(root).isEmpty())
    }

    @Test fun shardsForkSwitchAndCapacity() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        onAsk = { gate.await() }
        agents.swarmTitle(root, "Review")
        assertTrue(runCatching { agents.swarmSpawnMany(root, SwarmSpec("x", "go", tasks = listOf("a"), n = 1)) }.isFailure)
        val pair = agents.swarmSpawnMany(root, SwarmSpec("read", "check", fork = true,
            tools = ChildTools(web = false, linux = true), tasks = listOf("one", "two")))
        val trio = agents.swarmSpawnMany(root, SwarmSpec("write", "draft", n = 3))
        assertEquals(listOf("read-1", "read-2"), pair.map { it.name })
        assertEquals("start", store.chat(pair.first().chatId)!!.path.first().text)
        assertEquals("@read-2 check\ntwo", swarm.readBoard(root)[1].body)
        assertEquals("@write-3 draft\nShard 3 of 3", swarm.readBoard(root).last().body)
        assertEquals("Review", agents.swarmStatus(root).getString("title"))
        assertEquals(4, group.value.members.count { it.state == MemberState.Working })
        val capacity = agents.swarmStatus(root).getJSONObject("capacity")
        assertEquals(4, capacity.getInt("running"))
        assertEquals(1, capacity.getInt("queued"))
        assertEquals(0, capacity.getInt("idle"))
        assertEquals(3, capacity.getInt("available"))
        assertEquals(5, capacity.getInt("allocated"))
        assertEquals("queued", agents.inspect(root, trio.last().chatId).getString("state"))
        val running = pair.first().chatId
        withTimeout(5000) { store.runs.first { it[running]?.attempt == 1 } }
        val live = agents.inspect(root, running)
        assertEquals("Waiting for the model", live.getString("phase"))
        assertEquals(1, live.getInt("attempt"))
        assertTrue(live.getLong("elapsedMs") >= 0)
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
            assertEquals(setOf(Tools.Group.PHONE, Tools.Group.MEMORY, Tools.Group.CALLS, Tools.Group.APPS, Tools.Group.WEB), chats.db.read(it.chatId)!!.off)
        }
        agents.swarmKill(root, "read-1")
        assertTrue(runCatching { agents.swarmModel(root, "read-1", model) }.isFailure)
        assertEquals(4, agents.swarmModel(root, "all", ModelChoice()).size)
    }

    private fun notices() = store.chat(root)!!.path.filter {
        it.kind == Entry.Kind.MESSAGE && it.text.startsWith("Swarm idle.")
    }

    @Test fun parentReportCoversPeerHandoffsButLeavesBoardOnlyFindings() {
        register("fox")
        register("owl")
        repeat(29) { swarm.postBoard(root, "fox", "move $it", listOf("owl")) }
        assertTrue("Unreported worker posts: 29" in swarm.idleNotice(root)!!.text)
        swarm.postBoard(root, "owl", "Game finished", listOf("parent"))
        assertNull(swarm.idleNotice(root))
        val finding = swarm.postBoard(root, "fox", "unrelated finding")
        swarm.postBoard(root, "fox", "handoff", listOf("owl"))
        swarm.postBoard(root, "owl", "done", listOf("all"))
        assertTrue("seqs:[${finding.seq}]" in swarm.idleNotice(root)!!.text)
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
        val pair = agents.swarmSpawnMany(root, SwarmSpec("team", "review", n = 2))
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
        val id = agents.swarmSpawn(root, SwarmSpec("reader", "review")).chatId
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
        val id = agents.swarmSpawn(root, SwarmSpec("reader", "review")).chatId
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
        val id = agents.swarmSpawn(root, SwarmSpec("reader", "review")).chatId
        worker.join(id)
        val finish = CompletableDeferred<Unit>()
        onAsk = { if (it != root) finish.await() }
        agents.postBoard(root, "again", listOf("reader"))
        release.complete(Unit)
        worker.join(root)
        assertTrue(notices().isEmpty())
        assertFalse(worker.working(root))
        finish.complete(Unit)
        worker.join(id)
        worker.join(root)
        assertTrue("seqs:[2,4]" in notices().single().text)
        agents.postBoard(root, "next", listOf("reader"))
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
                agents.postBoard(id, "progress", listOf("parent"))
                agents.postBoard(id, "later")
            }
        }
        val id = agents.swarmSpawn(root, SwarmSpec("reader", "review")).chatId
        worker.join(id)
        agents.readBoard(root, seqs = listOf(3, 4))
        release.complete(Unit)
        worker.join(root)
        worker.join(root)
        val path = store.chat(root)!!.path
        assertTrue("seqs:[2]" in notices().single().text)
        assertEquals(listOf("progress", notices().single().text), path.filter { it.kind == Entry.Kind.MESSAGE }.map { it.text })
        assertEquals(1, path.count { it.kind == Entry.Kind.SAY })
        assertTrue(swarm.pendingDeliveries(root).isEmpty())
    }

    @Test fun failedSwarmWorkerPostsActionableErrorAndWakesCoordinator() = runBlocking {
        val woke = CompletableDeferred<Unit>()
        val sibling = agents.swarmSpawn(root, SwarmSpec("gemma", "stand by", idle = true)).chatId
        onAsk = { id ->
            if (id == root) woke.complete(Unit)
            else if (id != sibling) error("Provider returned HTTP 503 @all")
        }
        val id = agents.swarmSpawn(root, SwarmSpec("astra", "draft couplets")).chatId
        worker.join(id)
        withTimeout(5000) { woke.await() }
        worker.join(root)
        assertEquals(MemberState.Stopped, member(id).state)
        val alert = swarm.readBoard(root).last()
        assertEquals("astra", alert.sender)
        assertTrue(alert.body.contains("[Worker @astra failed]"))
        assertTrue(alert.body.contains("@all"))
        assertEquals(MemberState.Stopped, member(sibling).state)
        assertTrue(swarm.pendingDeliveries(sibling).isEmpty())
        assertEquals(1, store.chat(sibling)!!.path.size)
        assertTrue(alert.body.contains("Provider returned HTTP 503"))
        assertTrue(alert.body.contains("swarm.inspect(\"astra\")"))
        assertTrue(alert.body.contains("swarm.model(...)"))
        assertEquals(alert.body, store.chat(root)!!.path.last { it.kind == Entry.Kind.MESSAGE }.text)
    }

    @Test fun preludeRoundTrip() = runBlocking {
        val ops = mutableListOf<Pair<String, JSONObject>>()
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, args ->
            ops += op to args
            when (op) {
                "swarmSpawn" -> agents.describe(agents.swarmSpawn(root, args.swarmSpec(null))).toString()
                "swarmSpawnMany" -> org.json.JSONArray(agents.swarmSpawnMany(root, args.swarmSpec(null, many = true))
                    .map(agents::describe)).toString()
                else -> JSONObject().put("op", op).toString()
            }
        }
        try {
            val output = js.run("""print(swarm.title("test").op, swarm.spawn({name:"solo",brief:"go",idle:true}).name,
                swarm.spawnMany({name:"a",brief:"go",n:1,tools:{linux:true}}).map(m => m.name).join(),
                swarm.status().op, swarm.inspect("a-1").op, swarm.model("a","auto").op,
                board.post("hi").op, board.read({seqs:[3]}).op,
                swarm.kill("a-1").op, swarm.stopAll().op)""", 20000) {}
            assertEquals("swarmTitle solo a-1 swarmStatus swarmInspect swarmModel boardPost boardRead swarmKill swarmStopAll", output)
            assertTrue(ops[2].second.swarmSpec(null, many = true).tools.linux)
            assertEquals(3, ops[7].second.getJSONArray("seqs").getInt(0))
            assertEquals("undefined", js.run("print(typeof board.wait)", 3000) {})
            val errors = js.run("""
                try { board.post("finding", {to:"@gemma"}) } catch (e) { print(e.message) }
                for (const f of [()=>board.post(), ()=>board.post(1), ()=>board.post("  "),
                  ()=>board.post("x", "parent"), ()=>board.post("x", null), ()=>board.post("x", []),
                  ()=>board.post("x", new Date()), ()=>board.post("x", {}, {}), ()=>board.post("x", {bad:1}),
                  ()=>board.post("x", {to:null}), ()=>board.post("x", {to:42}), ()=>board.post("x", {to:""}),
                  ()=>board.post("x", {to:["a",false]}), ()=>board.post("x", {to:["a"," "]}), ()=>board.read(7),
                  ()=>board.read(null), ()=>board.read([]), ()=>board.read(undefined),
                  ()=>board.read({since:-1}), ()=>board.read({limit:0}), ()=>board.read({seqs:[0]}),
                  ()=>board.read({seqs:[2147483648]}), ()=>board.read({seqs:1}), ()=>board.read({limt:1}),
                  ()=>board.read({},{}), ()=>board.wait({},{}), ()=>board.wait({since:1.2}),
                  ()=>board.wait({since:2147483648}), ()=>board.wait({mentionsOnly:1}),
                  ()=>board.wait({limit:1}), ()=>board.wait(new Date())]) {
                  try { f(); print("accepted") } catch (e) { if (!(e instanceof TypeError)) print(e) }
                }
                print(board.read().op, board.read({since:0,limit:1}).op)
            """, 5000) {}
            assertEquals("board.post: pass \"gemma\" without @\nboardRead boardRead", errors)
            assertEquals(12, ops.size)
        } finally { js.close() }
    }
}
