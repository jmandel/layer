package dev.mandel.layer.helm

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

    private fun root(id: String): Chat {
        val chat = checkNotNull(store.chat(id)) { "Chat deleted" }
        check(chat.agent == null) { "Only the coordinator can manage agents" }
        return chat
    }

    fun spawnDirect(parentId: String, spec: DirectSpec): AgentMember = synchronized(worker.lock) {
        spawn(root(parentId), spec, AgentKind.DIRECT)
    }

    private fun spawn(parent: Chat, spec: DirectSpec, kind: AgentKind, idle: Boolean = false): AgentMember {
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
        swarm.register(child, parent.title, spec.task, idle)?.let { dispatch(parentId, it) }
        return member(parentId, spec.name)
    }

    private fun dispatch(rootId: String, posted: Posted): Posted {
        if (posted.recipients.any { it != rootId }) worker.swarmChanged(rootId, delegated = true)
        val members = swarm.groupSummary(rootId).value.members
        for (id in posted.recipients) {
            if (id == rootId || members.any { it.chatId == id && it.state == MemberState.Working }) {
                queued[rootId]?.remove(id)
                worker.wake(Wake.Messages(id))
            } else queued.getOrPut(rootId) { linkedSetOf() }.add(id)
        }
        return posted
    }

    fun forgetQueued(rootId: String) {
        queued.remove(rootId)
    }

    fun restoreQueued(deliveries: List<Pair<String, String>>) {
        for ((root, id) in deliveries) queued.getOrPut(root) { linkedSetOf() }.add(id)
        queued.keys.toList().forEach(::resumeQueued)
    }

    fun resumeQueued(rootId: String) {
        val pending = queued[rootId] ?: return
        val group = swarm.groupSummary(rootId).value
        pending.retainAll(group.members.filter {
            it.generation == group.generation && it.kind == AgentKind.SWARM &&
                (it.state == MemberState.Waiting || it.state == MemberState.Stopped)
        }.map { it.chatId }.toSet())
        for (id in swarm.admitQueued(rootId, pending)) {
            pending.remove(id)
            worker.wake(Wake.Messages(id))
        }
        if (pending.isEmpty()) queued.remove(rootId)
    }

    fun activeWorkers(rootId: String): List<AgentMember> {
        val group = swarm.groupSummary(rootId).value
        val pending = queued[rootId].orEmpty()
        return group.members.filter {
            it.generation == group.generation && (it.state == MemberState.Working || it.chatId in pending)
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

    fun swarmSpawn(rootId: String, spec: SwarmSpec): List<AgentMember> = synchronized(worker.lock) {
        val parent = root(rootId)
        require(!spec.idle || (spec.tasks == null && spec.n == null)) { "idle cannot be combined with tasks or n" }
        require(spec.tasks == null || spec.n == null) { "Choose tasks or n" }
        AgentPolicy.validateName(spec.name)
        AgentPolicy.validateBody(spec.brief)
        val count = spec.tasks?.size ?: spec.n ?: 1
        val existing = list(rootId)
        require(count in 1..(AgentPolicy.MAX_CHILDREN - existing.size)) { "Invalid shard count or agent limit reached" }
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
        specs.map { spawn(parent, it, AgentKind.SWARM, spec.idle) }
    }

    fun swarmStatus(rootId: String): JSONObject = synchronized(worker.lock) {
        val group = swarm.groupSummary(root(rootId).id).value
        JSONObject().put("title", group.title ?: root(rootId).title).put("generation", group.generation)
            .put("lastSeq", group.lastSeq).put("members", JSONArray(group.members.map {
                describe(it).put("waitSince", it.waitSince ?: JSONObject.NULL).put("mentionsOnly", it.mentionsOnly)
                    .put("lastSeq", swarm.lastDelivery(rootId, it.chatId))
            }))
    }

    fun swarmModel(rootId: String, targetName: String, model: ModelChoice): List<String> = synchronized(worker.lock) {
        val members = list(rootId)
        val exact = members.singleOrNull { it.name == targetName }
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
        check(link.kind == AgentKind.SWARM && member(link.rootId, link.name).state != MemberState.Killed) {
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
            worker.swarmChanged(rootId)
            JSONObject().put("parked", true).put("since", since).put("mentionsOnly", mentionsOnly)
        }
    }

    private fun member(rootId: String, name: String) =
        swarm.groupSummary(rootId).value.members.singleOrNull { it.name == name } ?: error("Unknown agent @$name")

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
        worker.wake(Wake.Messages(recipient))
        result.seq
    }

    fun drain(id: String, quiescent: Boolean = false): Boolean {
        val messages = swarm.pendingDeliveries(id)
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
        return true
    }

    private fun capBody(text: String): String {
        val bytes = text.toByteArray()
        if (bytes.size <= AgentPolicy.MAX_BYTES) return text
        var end = text.length
        while (end > 0 && text.substring(0, end).toByteArray().size > AgentPolicy.MAX_BYTES - 6) end--
        return text.substring(0, end) + "…"
    }

    fun complete(id: String, text: String) {
        if (text.isBlank()) return
        val reply = capBody(text)
        if (store.chat(id)?.agent?.kind == AgentKind.SWARM) postBoard(id, reply)
        else sendDirect(id, "parent", reply)
    }

    fun fail(id: String, why: String) = synchronized(worker.lock) {
        val link = store.chat(id)?.agent ?: return@synchronized
        val current = swarm.groupSummary(link.rootId).value.members.singleOrNull { it.chatId == id } ?: return@synchronized
        if (current.state == MemberState.Killed) return@synchronized
        val reason = why.trim().ifEmpty { "Unknown error" }.take(1024)
        if (link.kind == AgentKind.SWARM) {
            postBoard(id, capBody("[Worker @${link.name} failed] $reason — inspect with swarm.inspect(\"${link.name}\"), switch model with swarm.model(...), or retry with board.post(text, {to: '${link.name}'})."), to = listOf("parent"))
        } else {
            sendDirect(id, "parent", capBody("[Agent @${link.name} failed] $reason — inspect with agents.inspect(\"${link.name}\"), retry with agents.send(...), or stop it."))
        }
    }

    fun list(rootId: String): List<AgentMember> = swarm.groupSummary(root(rootId).id).value.members

    fun access(child: Chat?, link: AgentLink): AgentPolicy.ChildAccess {
        val parent = store.chat(link.parentId)
        return AgentPolicy.ChildAccess(link.kind, child?.off ?: Tools.Group.entries.toSet(),
            (parent?.off ?: Tools.Group.entries.toSet()) + swarm.limits(link.parentId).effective, linuxState())
    }

    fun describe(member: AgentMember): JSONObject = synchronized(worker.lock) {
        val chat = checkNotNull(store.chat(member.chatId))
        val access = access(chat, checkNotNull(chat.agent))
        JSONObject().put("name", member.name)
            .put("tools", JSONObject().put("web", access.web).put("linux", access.linux))
            .put("state", if (member.chatId in queued[member.rootId].orEmpty()) "queued" else member.state.label)
            .put("kind", member.kind.name.lowercase()).put("role", member.role).put("task", member.role)
            .put("model", chat.model.selector()).put("spent", chat.spent)
            .put("tokensIn", chat.tokensIn).put("tokensOut", chat.tokensOut)
    }

    fun inspect(rootId: String, name: String, limit: Int = 10): JSONObject {
        val member = member(root(rootId).id, name)
        val path = checkNotNull(store.chat(member.chatId)).path
        val recent = path.filter { it.kind != Entry.Kind.THINKING && it.kind != Entry.Kind.COMPACTION }
            .takeLast(limit.coerceIn(0, 50)).map {
                JSONObject().put("kind", it.kind.name).put("sender", it.sender)
                    .put("text", (it.tool?.result ?: it.text).take(2048))
            }
        return describe(member).put("entries", JSONArray(recent))
    }

    fun stop(rootId: String, name: String) = synchronized(worker.lock) {
        val id = member(root(rootId).id, name).chatId
        swarm.setMemberState(rootId, id, MemberState.Killed)
        queued[rootId]?.remove(id)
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
        for (id in targets) {
            worker.cancelWakes(id)
            worker.stop(id)
        }
    }
}
