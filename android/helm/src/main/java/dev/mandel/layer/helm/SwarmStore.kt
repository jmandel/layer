package dev.mandel.layer.helm

import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal enum class MemberState { Working, Waiting, Stopped, Killed }

internal data class AgentMember(
    val rootId: String, val chatId: String, val parentId: String, val name: String,
    val kind: AgentKind, val role: String, val state: MemberState, val generation: Int,
    val waitSince: Long?, val mentionsOnly: Boolean,
)

internal data class GroupSummary(
    val generation: Int = 1, val members: List<AgentMember> = emptyList(), val lastSeq: Int = 0,
    val title: String? = null,
)

internal data class AgentMessage(
    val rootId: String, val seq: Int, val senderId: String, val sender: String,
    val channel: String, val body: String,
)

internal data class Posted(val seq: Int, val recipients: Set<String>)

/** All mutations and projection updates are serialized on ChatDb's queue. */
internal class SwarmStore(private val db: ChatDb) {
    private val summaries = mutableMapOf<String, MutableStateFlow<GroupSummary>>()

    private fun SQLiteDatabase.summary(root: String): GroupSummary {
        val group = all("select generation,title from agent_groups where root_id=?", root) {
            getInt(0) to getString(1)
        }.singleOrNull() ?: return GroupSummary()
        val members = all("""select chat_id,parent_id,name,kind,role,state,generation,wait_since,mentions_only
            from agent_members where root_id=? order by created_at,name""", root) {
            AgentMember(root, getString(0), getString(1), getString(2), AgentKind.valueOf(getString(3)),
                getString(4), MemberState.valueOf(getString(5).replaceFirstChar { it.uppercase() }),
                getInt(6), if (isNull(7)) null else getLong(7), getInt(8) != 0)
        }
        return GroupSummary(group.first, members, lastSeq(root), group.second)
    }

    fun groupSummary(rootId: String): StateFlow<GroupSummary> = db.db {
        summaries.getOrPut(rootId) { MutableStateFlow(summary(rootId)) }
    }

    fun forget(rootId: String) = db.on { summaries.remove(rootId)?.value = GroupSummary() }

    private fun refresh(root: String) = db.on {
        summaries[root]?.let { it.value = db.db { summary(root) } }
    }

    private fun <T> change(root: String, block: SQLiteDatabase.() -> T): T = db.on {
        db.db { transact(block) }.also { refresh(root) }
    }

    private fun SQLiteDatabase.lastSeq(root: String) =
        count("select coalesce(max(seq),0) from agent_messages where root_id=?", root).toInt()

    /** The chat, roster entry, first message and inbox appear together. */
    fun register(child: Chat, title: String, task: String) = db.on {
        val link = requireNotNull(child.agent)
        val root = link.rootId
        AgentPolicy.validateName(link.name)
        AgentPolicy.validateBody(task)
        db.write(null, child, listOf({
            val now = System.currentTimeMillis()
            execSQL("insert or ignore into agent_groups(root_id,title,updated_at) values(?,?,?)", arrayOf<Any?>(root, title, now))
            val group = summary(root)
            check(group.members.size < AgentPolicy.MAX_CHILDREN) { "Agent limit reached" }
            check(group.members.none { it.name == link.name }) { "Agent name is already taken" }
            checkCapacity(group)
            execSQL("""insert into agent_members(root_id,chat_id,parent_id,name,kind,role,state,generation,created_at,updated_at)
                values(?,?,?,?,?,?,'working',?,?,?)""",
                arrayOf<Any?>(root, child.id, link.parentId, link.name, link.kind.name, link.role, group.generation, now, now))
            if (link.forkEntryId != null) branched(link.parentId, child.id)
            post(root, link.parentId, "direct", child.id, task, setOf(child.id))
        }))
        refresh(root)
    }

    private fun checkCapacity(group: GroupSummary) {
        check(group.members.count { it.state == MemberState.Working } < AgentPolicy.MAX_RUNNING) {
            "Four agents are already running"
        }
    }

    fun postMessage(rootId: String, senderId: String, channel: String, recipientId: String?, body: String,
                    recipients: Set<String> = setOfNotNull(recipientId), generation: Int? = null): Posted = change(rootId) {
        AgentPolicy.validateBody(body)
        val group = summary(rootId)
        check(generation == null || generation == group.generation) { "Stale agent generation" }
        fun member(id: String) = checkNotNull(group.members.singleOrNull {
            it.chatId == id && it.generation == group.generation && it.state != MemberState.Killed
        }) { "Unknown or killed agent" }
        if (senderId != rootId) member(senderId)
        if (channel == "direct") require(recipientId != null && recipients == setOf(recipientId))
        for (id in recipients) if (id != rootId) {
            val target = member(id)
            if (channel == "direct" && target.state != MemberState.Working) {
                checkCapacity(group)
                state(id, MemberState.Working)
            }
        }
        post(rootId, senderId, channel, recipientId, body, recipients)
    }

    private fun SQLiteDatabase.post(root: String, sender: String, channel: String, target: String?,
                                    body: String, recipients: Set<String>): Posted {
        val seq = lastSeq(root) + 1
        val now = System.currentTimeMillis()
        execSQL("insert into agent_messages values(?,?,?,?,?,?,?)", arrayOf<Any?>(root, seq, sender, channel, target, body.sound(), now))
        for (id in recipients) execSQL("insert into agent_deliveries values(?,?,?,null)", arrayOf<Any?>(root, seq, id))
        execSQL("update agent_groups set updated_at=? where root_id=?", arrayOf<Any?>(now, root))
        return Posted(seq, recipients)
    }

    fun pendingDeliveries(chatId: String) = db.db {
        all("""select m.root_id,m.seq,m.sender_id,coalesce(a.name,'parent'),m.channel,m.body
            from agent_deliveries d join agent_messages m using(root_id,seq)
            left join agent_members a on a.chat_id=m.sender_id and a.root_id=m.root_id
            where d.recipient_id=? and d.delivered_entry_id is null order by m.seq""", chatId) {
            AgentMessage(getString(0), getInt(1), getString(2), getString(3), getString(4), getString(5))
        }
    }

    /** Pass as ChatDb.write's also so a failed transcript write leaves the inbox intact. */
    fun markDelivered(rootId: String, seqs: List<Int>, recipientId: String, entryId: String): SQLiteDatabase.() -> Unit = {
        for (seq in seqs) execSQL("""update agent_deliveries set delivered_entry_id=?
            where root_id=? and seq=? and recipient_id=? and delivered_entry_id is null""",
            arrayOf<Any?>(entryId, rootId, seq, recipientId))
    }

    private fun SQLiteDatabase.state(chatId: String, state: MemberState) {
        val now = System.currentTimeMillis()
        execSQL("""update agent_members set state=?,wait_since=?,updated_at=?
            where chat_id=? and state!='killed'""",
            arrayOf<Any?>(state.name.lowercase(), now.takeIf { state == MemberState.Waiting }, now, chatId))
        if (state == MemberState.Killed)
            delete("agent_deliveries", "recipient_id=? and delivered_entry_id is null", arrayOf(chatId))
    }

    fun setMemberState(rootId: String, chatId: String, state: MemberState) = change(rootId) {
        val group = summary(rootId)
        val member = group.members.single { it.chatId == chatId }
        if (member.state != MemberState.Killed && member.generation == group.generation) {
            if (state == MemberState.Working && member.state != state) checkCapacity(group)
            state(chatId, state)
        }
    }

    fun bumpGeneration(rootId: String): Int = change(rootId) {
        val now = System.currentTimeMillis()
        execSQL("update agent_groups set generation=generation+1,updated_at=? where root_id=?", arrayOf<Any?>(now, rootId))
        execSQL("update agent_members set state='killed',wait_since=null,updated_at=? where root_id=?", arrayOf<Any?>(now, rootId))
        delete("agent_deliveries", "root_id=? and delivered_entry_id is null", arrayOf(rootId))
        summary(rootId).generation
    }

    fun working() = db.db {
        all("select root_id,chat_id from agent_members where state='working'") { getString(0) to getString(1) }
    }
}
