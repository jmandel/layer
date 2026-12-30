package dev.mandel.layer.helm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

internal data class DirectSpec(
    val name: String, val task: String, val model: ModelChoice? = null,
    val fork: Boolean = false, val tools: ChildTools = ChildTools(),
)

internal data class SwarmSpec(
    val name: String, val brief: String, val model: ModelChoice? = null,
    val fork: Boolean = false, val tools: ChildTools = ChildTools(),
    val tasks: List<String>? = null, val n: Int? = null, val idle: Boolean = false,
)

/** Roster transitions and wake admission share Worker.lock. Never wait for a run to finish here. */
internal class AgentRuntime(
    private val store: Store, private val worker: Worker, private val linuxState: () -> Linux.State,
) {
    private val swarm = store.swarm
    // Worker.lock protects admission order. The deliveries themselves survive process death.
    private val queued = mutableMapOf<String, MutableSet<String>>()

    private val pendingIds = MutableStateFlow<Set<String>>(emptySet())
    val queuedIds: StateFlow<Set<String>> = pendingIds

    private fun publishQueue() {
        pendingIds.value = queued.values.flatten().toSet()
    }

    private fun root(id: String): Chat {
        val chat = checkNotNull(store.chat(id)) { "Chat deleted" }
        check(chat.agent == null) { "Only the coordinator can manage agents" }
        return chat
    }

    fun spawnDirect(parentId: String, spec: DirectSpec, originEntryId: String? = null): AgentMember = synchronized(worker.lock) {
        spawn(root(parentId), spec, AgentKind.DIRECT, originEntryId = originEntryId)
    }

    private fun spawn(parent: Chat, spec: DirectSpec, kind: AgentKind, idle: Boolean = false, originEntryId: String? = null): AgentMember {
        val parentId = parent.id
        worker.checkAssignment(parentId)
        AgentPolicy.validateName(spec.name)
        AgentPolicy.validateBody(spec.task)
        val boundary = if (spec.fork) {
            // A model turn can contain several parallel calls and provider carry naming all of them.
            val last = parent.path.lastOrNull()
            val incomplete = parent.path.firstOrNull {
                it.tool?.state == ToolRun.State.RUNNING || it.tool?.state == ToolRun.State.FORMING
            }
            val cut = incomplete ?: last?.takeIf { it.kind == Entry.Kind.TOOL && it.turn == store.run(parentId)?.turnId }
            if (cut == null) last?.id else parent.path.takeWhile {
                it !== cut && (cut.turn.isEmpty() || it.turn != cut.turn)
            }.lastOrNull()?.id
        } else null
        val base = boundary?.let(parent::branch) ?: Chat(newId(), spec.name)
        val link = AgentLink(parentId, parentId, spec.name, kind, spec.task, boundary)
        val child = base.copy(title = spec.name, agent = link, model = spec.model ?: parent.model,
            off = AgentPolicy.disabled(parent, spec.tools) + swarm.limits(parentId).effective, updatedAt = System.currentTimeMillis(),
            originRoutineId = null, originRunId = null,
            spent = 0, tokensIn = 0, tokensOut = 0)
        swarm.register(child, parent.title, spec.task, idle, originEntryId)?.let { dispatch(parentId, it) }
        return member(parentId, child.id)
    }

    private fun dispatch(rootId: String, posted: Posted, caller: Boolean = false): Posted {
        if (!caller && posted.recipients.any { it != rootId }) worker.swarmChanged(rootId, delegated = true)
        val members = swarm.groupSummary(rootId).value.allocated
        for (id in posted.recipients) {
            if (id == rootId || members.any { it.chatId == id && it.state == MemberState.Working }) {
                queued[rootId]?.remove(id)
                worker.wake(Wake.Messages(id))
            } else queued.getOrPut(rootId) { linkedSetOf() }.add(id)
        }
        publishQueue()
        return posted
    }

    fun forgetQueued(rootId: String) {
        queued.remove(rootId)?.forEach { childStopped(it) }
        publishQueue()
    }

    fun restoreQueued(deliveries: List<Pair<String, String>>) {
        for ((root, id) in deliveries) queued.getOrPut(root) { linkedSetOf() }.add(id)
        queued.keys.toList().forEach(::resumeQueued)
    }

    fun resumeQueued(rootId: String) {
        val pending = queued[rootId] ?: return
        val group = swarm.groupSummary(rootId).value
        pending.retainAll(group.allocated.filter {
            it.state == MemberState.Waiting || it.state == MemberState.Stopped
        }.map { it.chatId }.toSet())
        for (id in swarm.admitQueued(rootId, pending)) {
            pending.remove(id)
            worker.wake(Wake.Messages(id))
        }
        if (pending.isEmpty()) queued.remove(rootId)
        publishQueue()
    }

    fun activeWorkers(rootId: String): List<AgentMember> {
        val group = swarm.groupSummary(rootId).value
        val pending = queued[rootId].orEmpty()
        return group.allocated.filter {
            it.state == MemberState.Working || it.chatId in pending
        }
    }

    fun idle(rootId: String) = store.chat(rootId) != null && activeWorkers(rootId).isEmpty()

    // Called under Worker.lock after admissions. A busy coordinator can read or restart
    // workers before delivery, so only queue intent and recompute the notice in drain.
    fun maybeWakeQuiescent(rootId: String) {
        worker.swarmChanged(rootId)
        if (idle(rootId) && swarm.hasUnreported(rootId)) worker.wake(Wake.Messages(rootId, quiescent = true))
    }

    fun swarmTitle(rootId: String, title: String) = synchronized(worker.lock) {
        swarm.setGroupTitle(root(rootId).id, title)
    }

    fun swarmSpawn(rootId: String, spec: SwarmSpec, originEntryId: String? = null): AgentMember {
        require(spec.tasks == null && spec.n == null) { "Use swarm.spawnMany for tasks or n" }
        return spawnWorkers(rootId, spec, originEntryId).single()
    }

    fun swarmSpawnMany(rootId: String, spec: SwarmSpec, originEntryId: String? = null): List<AgentMember> {
        require(spec.tasks != null || spec.n != null) { "swarm.spawnMany requires tasks or n" }
        require(!spec.idle) { "Use swarm.spawn for idle workers" }
        return spawnWorkers(rootId, spec, originEntryId)
    }

    private fun spawnWorkers(rootId: String, spec: SwarmSpec, originEntryId: String?): List<AgentMember> = synchronized(worker.lock) {
        val parent = root(rootId)
        require(spec.tasks == null || spec.n == null) { "Choose tasks or n" }
        AgentPolicy.validateName(spec.name)
        AgentPolicy.validateBody(spec.brief)
        val count = spec.tasks?.size ?: spec.n ?: 1
        val existing = list(rootId)
        require(count > 0) { "Supply at least one shard" }
        val available = AgentPolicy.MAX_ALLOCATED - existing.size
        require(count <= available) {
            "Need $count slots, only $available of ${AgentPolicy.MAX_ALLOCATED} available. Stop idle agents or reduce shard count."
        }
        val specs = (1..count).map { i ->
            val name = if (spec.n == null && spec.tasks == null) spec.name else "${spec.name}-$i"
            AgentPolicy.validateName(name)
            require(existing.none { it.name == name }) { "Agent name is already taken" }
            val slice = spec.tasks?.get(i - 1)?.also { AgentPolicy.validateBody(it) }
                ?: spec.n?.let { "Shard $i of $it" }
            val task = if (slice == null) spec.brief else "${spec.brief}\n$slice"
            AgentPolicy.validateBody("@$name $task")
            DirectSpec(name, task, spec.model, spec.fork, spec.tools)
        }
        specs.map { spawn(parent, it, AgentKind.SWARM, spec.idle, originEntryId) }
    }

    fun capacity(rootId: String): JSONObject = synchronized(worker.lock) {
        swarm.groupSummary(root(rootId).id).value.capacity(queued[rootId].orEmpty()).json()
    }

    fun swarmStatus(rootId: String): JSONObject = synchronized(worker.lock) {
        val group = swarm.groupSummary(root(rootId).id).value
        JSONObject().put("title", group.title ?: root(rootId).title).put("generation", group.generation)
            .put("capacity", group.capacity(queued[rootId].orEmpty()).json())
            .put("lastSeq", group.lastSeq).put("members", JSONArray(group.allocated.map {
                describe(it).put("waitSince", it.waitSince ?: JSONObject.NULL).put("mentionsOnly", it.mentionsOnly)
                    .put("lastSeq", swarm.lastDelivery(rootId, it.chatId))
            }))
    }

    fun swarmModel(rootId: String, targetName: String, model: ModelChoice): List<String> = synchronized(worker.lock) {
        val group = swarm.groupSummary(root(rootId).id).value
        val members = group.allocated
        val exact = group.resolve(targetName)
        val targets = if (exact != null) listOf(exact) else members.filter {
            it.kind == AgentKind.SWARM && (targetName == "all" || (it.name.startsWith("$targetName-") &&
                it.name.removePrefix("$targetName-").toIntOrNull() != null)) &&
                it.state in setOf(MemberState.Waiting, MemberState.Stopped)
        }
        require(targets.isNotEmpty()) { "No matching idle workers" }
        targets.map { swarm.switchModel(rootId, it.chatId, model); it.name }
    }

    fun swarmKill(rootId: String, name: String) = stop(rootId, name)

    private fun boardRoot(id: String): String {
        val link = checkNotNull(store.chat(id)) { "Chat deleted" }.agent ?: return id
        check(link.kind == AgentKind.SWARM && swarm.groupSummary(link.rootId).value.liveSwarm.any { it.chatId == id }) {
            "Board requires a live swarm member"
        }
        return link.rootId
    }

    fun postBoard(senderChatId: String, text: String, to: List<String> = emptyList()): Posted = synchronized(worker.lock) {
        val rootId = boardRoot(senderChatId)
        worker.checkAssignment(rootId)
        val posted = dispatch(rootId, swarm.postBoard(rootId, senderChatId, text, to))
        worker.boardPosted(senderChatId)
        posted
    }

    fun postBoardAsOwner(rootId: String, text: String): Posted = synchronized(worker.lock) {
        worker.checkAssignment(rootId, fromOwner = true)
        dispatch(rootId, swarm.postBoardAsOwner(root(rootId).id, text))
    }

    fun readBoard(callerChatId: String, since: Int = 0, limit: Int = 20, seqs: List<Int>? = null) =
        synchronized(worker.lock) {
            val rootId = boardRoot(callerChatId)
            swarm.boardMessages(rootId, since, limit, seqs, coordinator = callerChatId == rootId)
        }

    fun waitBoard(callerChatId: String, since: Int = 0, mentionsOnly: Boolean = true): JSONObject = synchronized(worker.lock) {
        val caller = checkNotNull(store.chat(callerChatId)) { "Chat deleted" }
        check(caller.agent?.kind == AgentKind.SWARM) {
            "Only swarm workers call board.wait(); as coordinator, end your turn while workers run. Posts addressed to parent or all wake you automatically."
        }
        val rootId = boardRoot(callerChatId)
        worker.checkAssignment(rootId)
        if (swarm.parkWait(rootId, callerChatId, since, mentionsOnly).alreadyMatched) {
            if (swarm.pendingDeliveries(callerChatId).isNotEmpty()) worker.wake(Wake.Messages(callerChatId))
            JSONObject().put("wokeImmediately", true)
        } else {
            // An already queued direct wake still needs a slot after releasing this one.
            if (worker.yieldAgentWait(callerChatId))
                queued.getOrPut(rootId) { linkedSetOf() }.add(callerChatId)
            publishQueue()
            worker.swarmChanged(rootId)
            JSONObject().put("parked", true).put("since", since).put("mentionsOnly", mentionsOnly)
        }
    }

    // IDs take priority even after retirement. Never reinterpret a stale ID as a name or shard prefix.
    private fun GroupSummary.resolve(target: String, history: Boolean = false): AgentMember? {
        members.firstOrNull { it.chatId == target }?.let {
            check(history || it in allocated) { "Agent retired" }
            return it
        }
        return allocated.firstOrNull { it.name == target }
            ?: if (history) retired.lastOrNull { it.name == target } else null
    }

    private fun member(rootId: String, target: String, history: Boolean = false) =
        swarm.groupSummary(rootId).value.resolve(target, history) ?: error("Unknown agent @$target")

    // Only the routing marker survives a timeout or the end of a JS program.
    // The child still owns its slot and its late answer stays private.
    private class Request(val member: AgentMember, val seq: Int) {
        val id = java.util.UUID.randomUUID().toString()
        val start = System.nanoTime()
        var delivered = false
        fun handle() = JSONObject().put("requestId", id).put("agent", member.name).put("chatId", member.chatId)
        fun result(text: String? = null, error: String? = null) = handle()
            .put("ok", error == null).put("text", text).put("error", error)
            .put("elapsedMs", (System.nanoTime() - start) / 1_000_000)
    }

    private class Waiter(val request: Request) {
        val done = CompletableDeferred<Unit>()
        var result: JSONObject? = null
    }

    private val routes = mutableMapOf<String, Request>() // child chatId -> current request
    private val waiters = mutableMapOf<String, Waiter>() // requestId -> program result

    fun request(rootId: String, target: String, text: String): JSONObject = synchronized(worker.lock) {
        val child = member(root(rootId).id, target)
        require(child.kind == AgentKind.DIRECT) { "Caller replies require a private child" }
        check(child.chatId !in routes) { "Agent @${child.name} already has a pending caller request" }
        worker.checkAssignment(rootId)
        val posted = swarm.postMessage(rootId, rootId, "direct", child.chatId, text,
            generation = child.generation, queueIfBusy = true)
        val request = Request(child, posted.seq)
        routes[child.chatId] = request
        waiters[request.id] = Waiter(request)
        dispatch(rootId, posted, caller = true)
        request.handle()
    }

    fun endProgram(rootId: String) = synchronized(worker.lock) {
        waiters.values.removeAll { it.request.member.rootId == rootId }
    }

    suspend fun awaitReplies(rootId: String, args: JSONObject): JSONArray {
        val ids = args.getJSONArray("requestIds")
        val pending = synchronized(worker.lock) {
            root(rootId)
            List(ids.length()) { i ->
                val id = ids.getString(i)
                requireNotNull(waiters[id]?.takeIf { it.request.member.rootId == rootId }) {
                    "Unknown or already consumed requestId: $id"
                }
            }
        }
        val timeout = args.optLong("timeoutMs", 120_000L).coerceIn(1_000L, 600_000L)
        try {
            withTimeoutOrNull(timeout) { pending.forEach { it.done.await() } }
            return synchronized(worker.lock) {
                JSONArray(pending.map { it.result ?: it.request.result(error = "Timed out").put("timedOut", true) })
            }
        } finally {
            synchronized(worker.lock) { pending.forEach { waiters.remove(it.request.id) } }
        }
    }

    // Stop can also arrive before the child has a job or has read its inbox.
    fun cancelRequest(id: String) {
        val request = routes[id] ?: return
        childStopped(id)
        if (request.delivered) return
        val root = request.member.rootId
        swarm.cancelDelivery(root, id, request.seq)
        if (swarm.pendingDeliveries(id).isEmpty()) {
            queued[root]?.remove(id)
            publishQueue()
            worker.cancelWakes(id)
        }
    }

    fun childStopped(id: String, reason: String = "Agent stopped") {
        settle(id, error = reason)
    }

    private fun settle(id: String, text: String? = null, error: String? = null) {
        val request = routes.remove(id) ?: return
        val waiter = waiters[request.id] ?: return
        waiter.result = request.result(text, error)
        waiter.done.complete(Unit)
    }

    // Give caller messages their own run, even if sent during another turn's tools.
    fun hasRequest(id: String) = id in routes
    fun requestDelivered(id: String) = routes[id]?.delivered == true

    fun send(id: String, args: JSONObject): JSONObject {
        val target = args.getString("name")
        val text = args.getString("text")
        return if (args.optString("reply") == "caller") request(id, target, text)
        else JSONObject().put("seq", sendDirect(id, target, text))
    }

    fun sendDirect(senderChatId: String, target: String, text: String, expectedRecipient: String? = null): Int = synchronized(worker.lock) {
        val sender = checkNotNull(store.chat(senderChatId)) { "Chat deleted" }
        val link = sender.agent
        val rootId = link?.rootId ?: senderChatId
        worker.checkAssignment(rootId, fromOwner = expectedRecipient != null)
        val recipient = if (link == null) member(rootId, target).chatId else {
            access(sender, link).checkChild("agentSend")
            require(target == "parent") { "Send only to parent" }
            link.parentId
        }
        check(expectedRecipient == null || recipient == expectedRecipient) { "Agent changed. Choose the recipient again." }
        checkNotNull(store.chat(recipient)) { "Recipient deleted" }
        val result = swarm.postMessage(rootId, senderChatId, "direct", recipient, text)
        if (recipient != rootId) worker.swarmChanged(rootId, delegated = true)
        queued[rootId]?.remove(recipient)
        publishQueue()
        worker.wake(Wake.Messages(recipient))
        result.seq
    }

    fun drain(id: String, quiescent: Boolean = false): Boolean {
        val inbox = swarm.pendingDeliveries(id)
        val request = routes[id]
        val messages = when {
            request == null -> inbox
            inbox.firstOrNull()?.seq == request.seq -> inbox.take(1)
            else -> inbox.takeWhile { it.seq != request.seq }
        }
        val notice = if (quiescent && idle(id)) swarm.idleNotice(id) else null
        if (messages.isEmpty() && notice == null) return false
        val entries = messages.map {
            Entry(parent = null, kind = Entry.Kind.MESSAGE, sender = it.sender,
                messageSeq = it.seq, channel = it.channel, text = it.body)
        }
        val acknowledgements = messages.zip(entries) { m, e ->
            swarm.markDelivered(m.rootId, listOf(m.seq), id, e.id)
        }
        if (notice == null) store.appendMessages(id, entries, acknowledgements)
        else {
            val summary = Entry(parent = null, kind = Entry.Kind.MESSAGE, sender = "Helm",
                channel = "board", text = notice.text)
            store.appendMessages(id, entries + summary, acknowledgements + notice.acknowledge)
        }
        if (request != null && messages.firstOrNull()?.seq == request.seq) request.delivered = true
        return true
    }

    private fun capBody(text: String): String {
        val bytes = text.toByteArray()
        if (bytes.size <= AgentPolicy.MAX_BYTES) return text
        var end = text.length
        while (end > 0 && text.substring(0, end).toByteArray().size > AgentPolicy.MAX_BYTES - 6) end--
        return text.substring(0, end) + "…"
    }

    fun complete(id: String, text: String): Unit = synchronized(worker.lock) {
        val link = store.chat(id)?.agent ?: return@synchronized
        if (swarm.groupSummary(link.rootId).value.allocated.none { it.chatId == id }) return@synchronized
        val request = routes[id]?.takeIf { it.delivered }
        if (request != null) {
            if (text.isBlank()) childStopped(id, "Agent returned no reply")
            else {
                swarm.recordCallerReply(request.member, capBody(text))
                settle(id, text)
            }
            return@synchronized
        }
        if (text.isBlank()) return@synchronized
        val reply = capBody(text)
        if (link.kind == AgentKind.SWARM) postBoard(id, reply)
        else sendDirect(id, "parent", reply)
    }

    fun fail(id: String, why: String) = synchronized(worker.lock) {
        val link = store.chat(id)?.agent ?: return@synchronized
        swarm.groupSummary(link.rootId).value.allocated.singleOrNull { it.chatId == id } ?: return@synchronized
        val reason = why.trim().ifEmpty { "Unknown error" }.take(1024)
        if (link.kind == AgentKind.SWARM) {
            postBoard(id, capBody("[Worker @${link.name} failed] $reason — inspect with swarm.inspect(\"${link.name}\"), switch model with swarm.model(...), or retry with board.post(text, {to: '${link.name}'})."), to = listOf("parent"))
        } else {
            val request = routes[id]
            if (request == null) sendDirect(id, "parent", capBody("[Agent @${link.name} failed] $reason — inspect with agents.inspect(\"${link.name}\"), retry with agents.send(...), or stop it."))
            else {
                childStopped(id, reason)
                swarm.recordCallerReply(request.member, capBody("[Agent @${link.name} failed] $reason"))
            }
        }
    }

    fun list(rootId: String): List<AgentMember> = swarm.groupSummary(root(rootId).id).value.allocated

    fun access(child: Chat?, link: AgentLink, browser: Boolean = true): AgentPolicy.ChildAccess {
        val parent = store.chat(link.parentId)
        return AgentPolicy.ChildAccess(link.kind, child?.off ?: Tools.Group.entries.toSet(),
            (parent?.off ?: Tools.Group.entries.toSet()) + swarm.limits(link.parentId).effective, linuxState(), browser)
    }

    fun describe(member: AgentMember): JSONObject = synchronized(worker.lock) {
        val chat = checkNotNull(store.chat(member.chatId))
        val access = access(chat, checkNotNull(chat.agent))
        JSONObject().put("name", member.name).put("chatId", member.chatId).put("generation", member.generation)
            .put("tools", JSONObject().put("web", access.web).put("linux", access.linux))
            .put("state", if (member.chatId in queued[member.rootId].orEmpty()) "queued" else member.state.label)
            .put("kind", member.kind.name.lowercase()).put("role", member.role).put("task", member.role)
            .put("model", chat.model.selector()).put("spent", chat.spent)
            .put("tokensIn", chat.tokensIn).put("tokensOut", chat.tokensOut)
            .apply {
                store.run(member.chatId)?.takeIf { member.state == MemberState.Working }?.let { run ->
                    put("phase", run.status).put("attempt", run.attempt)
                    put("elapsedMs", worker.elapsedSince(run.statusAt))
                }
            }
    }

    fun inspect(rootId: String, name: String, limit: Int = 10): JSONObject = synchronized(worker.lock) {
        val member = member(root(rootId).id, name, history = true)
        val path = checkNotNull(store.chat(member.chatId)).path
        val recent = path.filter { it.kind != Entry.Kind.THINKING && it.kind != Entry.Kind.COMPACTION }
            .takeLast(limit.coerceIn(0, 50)).map {
                JSONObject().put("kind", it.kind.name).put("sender", it.sender)
                    .put("text", (it.tool?.result ?: it.text).take(2048))
            }
        describe(member).put("entries", JSONArray(recent))
    }

    fun stop(rootId: String, name: String) = synchronized(worker.lock) {
        val id = member(root(rootId).id, name).chatId
        swarm.setMemberState(rootId, id, MemberState.Killed)
        queued[rootId]?.remove(id)
        publishQueue()
        childStopped(id, "Agent killed")
        worker.cancelWakes(id)
        worker.stop(id)
        resumeQueued(rootId)
        maybeWakeQuiescent(rootId)
    }

    fun stopAll(rootId: String, includeCoordinator: Boolean = true) = synchronized(worker.lock) {
        val targets = list(rootId).mapTo(mutableListOf()) { it.chatId }
        if (includeCoordinator) targets.add(rootId)
        swarm.bumpGeneration(rootId)
        queued.remove(rootId)
        publishQueue()
        for (id in targets) {
            childStopped(id, "Agent killed")
            worker.cancelWakes(id)
            worker.stop(id)
        }
    }
}
