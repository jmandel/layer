package dev.mandel.layer.helm

import org.json.JSONArray
import org.json.JSONObject

internal data class DirectSpec(
    val name: String, val task: String, val model: ModelChoice? = null,
    val fork: Boolean = false, val tools: Set<String> = emptySet(),
)

/** Roster transitions and wake admission share Worker.lock. Never wait for a run to finish here. */
internal class AgentRuntime(private val store: Store, private val worker: Worker) {
    private val swarm = store.swarm

    private fun root(id: String): Chat {
        val chat = checkNotNull(store.chat(id)) { "Chat deleted" }
        check(chat.agent == null) { "Only the coordinator can manage agents" }
        return chat
    }

    fun spawnDirect(parentId: String, spec: DirectSpec): AgentMember = synchronized(worker.lock) {
        val parent = root(parentId)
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
        val link = AgentLink(parentId, parentId, spec.name, AgentKind.DIRECT, spec.task, boundary)
        val child = base.copy(title = spec.name, agent = link, model = spec.model ?: parent.model,
            off = AgentPolicy.disabled(parent, spec.tools), updatedAt = System.currentTimeMillis(),
            originRoutineId = null, originRunId = null, promotedAt = null,
            spent = 0, tokensIn = 0, tokensOut = 0)
        swarm.register(child, parent.title, spec.task)
        val member = member(parentId, spec.name)
        worker.wake(Wake.Messages(child.id))
        member
    }

    private fun member(rootId: String, name: String) =
        swarm.groupSummary(rootId).value.members.singleOrNull { it.name == name } ?: error("Unknown agent @$name")

    fun sendDirect(senderChatId: String, target: String, text: String): Int = synchronized(worker.lock) {
        val sender = checkNotNull(store.chat(senderChatId)) { "Chat deleted" }
        val link = sender.agent
        val rootId = link?.rootId ?: senderChatId
        val recipient = if (link == null) member(rootId, target).chatId else {
            require(target == "parent") { "Send only to parent" }
            link.parentId
        }
        checkNotNull(store.chat(recipient)) { "Recipient deleted" }
        val result = swarm.postMessage(rootId, senderChatId, "direct", recipient, text)
        worker.wake(Wake.Messages(recipient))
        result.seq
    }

    fun drain(id: String) {
        val messages = swarm.pendingDeliveries(id)
        if (messages.isEmpty()) return
        val entries = messages.map {
            Entry(parent = null, kind = Entry.Kind.MESSAGE, sender = it.sender,
                messageSeq = it.seq, channel = it.channel, text = it.body)
        }
        store.appendMessages(id, entries, messages.zip(entries) { m, e ->
            swarm.markDelivered(m.rootId, listOf(m.seq), id, e.id)
        })
    }

    fun complete(id: String, text: String) {
        if (text.isBlank()) return
        val bytes = text.toByteArray()
        val reply = if (bytes.size <= AgentPolicy.MAX_BYTES) text else
            String(bytes, 0, AgentPolicy.MAX_BYTES - 6, Charsets.UTF_8) + "…"
        sendDirect(id, "parent", reply)
    }

    fun list(rootId: String): List<AgentMember> = swarm.groupSummary(root(rootId).id).value.members

    fun describe(member: AgentMember): JSONObject {
        val chat = checkNotNull(store.chat(member.chatId))
        return JSONObject().put("name", member.name).put("state", member.state.name.lowercase())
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
        worker.cancelWakes(id)
        worker.stop(id)
    }

    fun stopAll(rootId: String) = synchronized(worker.lock) {
        val members = list(rootId)
        swarm.bumpGeneration(rootId)
        for (id in members.map { it.chatId } + rootId) {
            worker.cancelWakes(id)
            worker.stop(id)
        }
    }
}
