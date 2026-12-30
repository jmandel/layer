package dev.mandel.layer.helm

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal enum class MemberState { Working, Waiting, Stopped, Killed }

internal val MemberState.label get() = if (this == MemberState.Stopped) "idle" else name.lowercase()

internal data class AgentMember(
    val rootId: String, val chatId: String, val parentId: String, val name: String,
    val kind: AgentKind, val role: String, val state: MemberState, val generation: Int,
    val waitSince: Long?, val mentionsOnly: Boolean, val originEntryId: String? = null,
)

internal data class GroupSummary(
    val generation: Int = 1, val members: List<AgentMember> = emptyList(), val lastSeq: Int = 0,
    val title: String? = null,
)

internal val GroupSummary.allocated get() = members.filter { it.generation == generation && it.state != MemberState.Killed }
internal val GroupSummary.retired get() = members.filter { it.generation != generation || it.state == MemberState.Killed }
internal val GroupSummary.liveSwarm get() = allocated.filter { it.kind == AgentKind.SWARM }

internal data class AgentCapacity(val running: Int, val queued: Int, val waiting: Int, val idle: Int) {
    val allocated get() = running + queued + waiting + idle
    val available get() = AgentPolicy.MAX_ALLOCATED - allocated
    fun json() = JSONObject().put("allocated", allocated).put("available", available)
        .put("running", running).put("queued", queued).put("waiting", waiting).put("idle", idle)
        .put("maxAllocated", AgentPolicy.MAX_ALLOCATED).put("maxRunning", AgentPolicy.MAX_RUNNING)
}

internal fun GroupSummary.capacity(pending: Set<String>): AgentCapacity {
    val (queued, others) = allocated.partition { it.chatId in pending }
    return AgentCapacity(others.count { it.state == MemberState.Working }, queued.size,
        others.count { it.state == MemberState.Waiting }, others.count { it.state == MemberState.Stopped })
}

internal data class AgentMessage(
    val rootId: String, val seq: Int, val senderId: String, val sender: String,
    val channel: String, val body: String, val createdAt: Long, val recipientId: String? = null,
)

internal data class ParkResult(val alreadyMatched: Boolean)

internal data class Posted(val seq: Int, val recipients: Set<String>, val recipientNames: List<String> = emptyList())

/** All mutations and projection updates are serialized on ChatDb's queue. */
internal class SwarmStore(private val db: ChatDb, private val store: Store? = null) {
    // Board history remains readable across generations. Keep the union for automatic
    // descendants, including undelivered replies restored after process death.
    private fun SQLiteDatabase.restrictions(root: String): Restrictions {
        return all("SELECT disabled,privateData FROM agent_limits WHERE root_id=?", root) {
            Restrictions(getString(0).split(',').filter(String::isNotEmpty).map { Tools.Group.valueOf(it) }.toSet(), getInt(1) != 0)
        }.singleOrNull() ?: Restrictions(emptySet(), false)
    }

    fun restricted(root: String) = db.db { count("SELECT count(*) FROM agent_limits WHERE root_id=?", root) > 0 }

    fun limits(root: String) = db.db { restrictions(root) }

    fun restrict(root: String, value: Restrictions) = db.db {
        val old = restrictions(root)
        execSQL("INSERT OR REPLACE INTO agent_limits VALUES(?,?,?)",
            arrayOf<Any>(root, (old.off + value.off).joinToString(","), if (old.privateData || value.privateData) 1 else 0))
    }

    private val summaries = mutableMapOf<String, MutableStateFlow<GroupSummary>>()

    private val active = MutableStateFlow<Map<String, GroupSummary>>(emptyMap())
    val activeGroups: StateFlow<Map<String, GroupSummary>> = active
    private val feeds = mutableMapOf<String, MutableStateFlow<List<AgentMessage>>>()

    // Owner-only projection. Agents still read only public rows through readBoard.
    private fun SQLiteDatabase.feed(root: String, since: Int) =
        all("""select $fields from agent_messages m $senderJoin
            where m.root_id=? and m.seq > $since order by m.seq""", root) { message() }

    fun observeBoard(rootId: String): StateFlow<List<AgentMessage>> = db.db {
        feeds.getOrPut(rootId) { MutableStateFlow(feed(rootId, 0)) }
    }

    private fun SQLiteDatabase.summary(root: String): GroupSummary {
        val group = all("select generation,title from agent_groups where root_id=?", root) {
            getInt(0) to getString(1)
        }.singleOrNull() ?: return GroupSummary()
        val members = all("""select chat_id,parent_id,name,kind,role,state,generation,wait_since,mentions_only,origin_entry_id
            from agent_members where root_id=? order by created_at,name,chat_id""", root) {
            AgentMember(root, getString(0), getString(1), getString(2), AgentKind.valueOf(getString(3)),
                getString(4), MemberState.valueOf(getString(5).replaceFirstChar { it.uppercase() }),
                getInt(6), if (isNull(7)) null else getLong(7), getInt(8) != 0, getString(9))
        }
        return GroupSummary(group.first, members, lastSeq(root), group.second)
    }

    fun groupSummary(rootId: String): StateFlow<GroupSummary> = db.db {
        summaries.getOrPut(rootId) { MutableStateFlow(summary(rootId)) }
    }

    fun forget(rootId: String) = db.on {
        active.value = active.value - rootId
        feeds.remove(rootId)?.value = emptyList()
        summaries.remove(rootId)?.value = GroupSummary()
    }

    private fun refresh(root: String) = db.on {
        val current = db.db { summary(root) }
        summaries[root]?.value = current
        active.value = if (current.active) active.value + (root to current) else active.value - root
        feeds[root]?.let { flow ->
            val since = flow.value.lastOrNull()?.seq ?: 0
            if (current.lastSeq != since) {
                val added = db.db { feed(root, since) }
                if (added.isNotEmpty()) flow.value = flow.value + added
            }
        }
    }

    private fun <T> change(root: String, block: SQLiteDatabase.() -> T): T = db.on {
        db.db { transact(block) }.also { refresh(root) }
    }

    private fun SQLiteDatabase.lastSeq(root: String) =
        count("select coalesce(max(seq),0) from agent_messages where root_id=?", root).toInt()

    /** Commit the role with its chat. Only active assignments create deliveries. */
    fun register(child: Chat, title: String, task: String, idle: Boolean = false, originEntryId: String? = null): Posted? = db.on {
        val link = requireNotNull(child.agent)
        val root = link.rootId
        AgentPolicy.validateName(link.name)
        AgentPolicy.validateBody(task)
        require(!idle || link.kind == AgentKind.SWARM)
        val initialChat = if (idle) child.with(Entry(parent = child.leaf, kind = Entry.Kind.MESSAGE,
            sender = "coordinator", channel = "board", text = task)) else child
        var posted: Posted? = null
        db.write(null, initialChat, listOf({
            val now = System.currentTimeMillis()
            execSQL("insert or ignore into agent_groups(root_id,title,updated_at) values(?,?,?)", arrayOf<Any?>(root, title, now))
            val group = summary(root)
            val allocated = group.allocated
            check(allocated.size < AgentPolicy.MAX_ALLOCATED) {
                "${allocated.size}/${AgentPolicy.MAX_ALLOCATED} agent slots allocated. Stop an idle agent or reuse it."
            }
            check(allocated.none { it.name == link.name }) { "Agent name is already taken" }
            if (link.kind == AgentKind.DIRECT) checkCapacity(group)
            val initial = if (link.kind == AgentKind.SWARM) "stopped" else "working"
            execSQL("""insert into agent_members(root_id,chat_id,parent_id,name,kind,role,state,generation,created_at,updated_at,origin_entry_id)
                values(?,?,?,?,?,?,?,?,?,?,?)""",
                arrayOf<Any?>(root, child.id, link.parentId, link.name, link.kind.name, link.role, initial, group.generation, now, now, originEntryId))
            if (link.forkEntryId != null) branched(link.parentId, child.id)
            posted = when {
                idle -> null
                link.kind == AgentKind.SWARM -> board(root, root, "@${link.name} $task", summary(root), setOf(child.id))
                else -> post(root, link.parentId, "direct", child.id, task, setOf(child.id))
            }
        }))
        refresh(root)
        posted
    }

    private fun hasCapacity(group: GroupSummary) =
        group.allocated.count { it.state == MemberState.Working } < AgentPolicy.MAX_RUNNING

    private fun checkCapacity(group: GroupSummary) {
        check(hasCapacity(group)) {
            "4/4 agents running. Wait for a running agent to finish or stop one."
        }
    }

    fun postMessage(rootId: String, senderId: String, channel: String, recipientId: String?, body: String,
                    recipients: Set<String> = setOfNotNull(recipientId), generation: Int? = null, queueIfBusy: Boolean = false): Posted = change(rootId) {
        AgentPolicy.validateBody(body)
        val group = summary(rootId)
        check(generation == null || generation == group.generation) { "Stale agent generation" }
        fun member(id: String) = checkNotNull(group.allocated.singleOrNull { it.chatId == id }) { "Unknown or killed agent" }
        if (senderId != rootId) member(senderId)
        require(channel == "direct")
        require(recipientId != null && recipients == setOf(recipientId))
        for (id in recipients) if (id != rootId) {
            val target = member(id)
            if (target.state != MemberState.Working) {
                if (queueIfBusy) {
                    if (!hasCapacity(group)) continue
                } else checkCapacity(group)
                state(id, MemberState.Working)
            }
        }
        post(rootId, senderId, channel, recipientId, body, recipients)
    }

    // Keep the private owner feed, without creating a coordinator inbox delivery.
    fun recordCallerReply(member: AgentMember, body: String) = change(member.rootId) {
        check(summary(member.rootId).allocated.any { it.chatId == member.chatId && it.generation == member.generation })
        post(member.rootId, member.chatId, "direct", member.rootId, body, emptySet())
    }

    private fun SQLiteDatabase.post(root: String, sender: String, channel: String, target: String?,
                                    body: String, recipients: Set<String>, addressed: Set<String> = recipients, unreported: Boolean = false): Posted {
        val seq = lastSeq(root) + 1
        val now = System.currentTimeMillis()
        execSQL("""insert into agent_messages(root_id,seq,sender_id,channel,recipient_id,body,created_at,root_unreported)
            values(?,?,?,?,?,?,?,?)""", arrayOf<Any?>(root, seq, sender, channel, target, body.sound(), now, if (unreported) 1 else 0))
        for (id in recipients) execSQL("insert into agent_deliveries(root_id,seq,recipient_id,addressed) values(?,?,?,?)",
            arrayOf<Any?>(root, seq, id, if (id in addressed) 1 else 0))
        execSQL("update agent_groups set updated_at=? where root_id=?", arrayOf<Any?>(now, root))
        return Posted(seq, recipients)
    }

    private val fields = """m.root_id,m.seq,m.sender_id,
        case when m.sender_id='owner' then 'owner' when m.channel='board' and m.sender_id=m.root_id
        then 'coordinator' else coalesce(a.name,'parent') end,m.channel,m.body,m.created_at,m.recipient_id"""
    private val senderJoin = "left join agent_members a on a.chat_id=m.sender_id and a.root_id=m.root_id"
    private fun Cursor.message() = AgentMessage(getString(0), getInt(1), getString(2), getString(3),
        getString(4), getString(5), getLong(6), getString(7))

    fun cancelDelivery(root: String, chatId: String, seq: Int) = db.db {
        delete("agent_deliveries", "root_id=? and recipient_id=? and seq=? and delivered_entry_id is null",
            arrayOf(root, chatId, seq.toString()))
    }

    fun pendingDeliveries(chatId: String) = db.db {
        all("""select $fields from agent_deliveries d join agent_messages m using(root_id,seq)
            $senderJoin where d.recipient_id=? and d.delivered_entry_id is null order by m.seq""", chatId) { message() }
    }

    fun setGroupTitle(rootId: String, title: String) = change(rootId) {
        AgentPolicy.validateBody(title)
        val now = System.currentTimeMillis()
        execSQL("insert or ignore into agent_groups(root_id,title,updated_at) values(?,?,?)", arrayOf<Any?>(rootId, title, now))
        execSQL("update agent_groups set title=?,updated_at=? where root_id=?", arrayOf<Any?>(title, now, rootId))
    }

    /** Observe groupSummary.lastSeq and read only the new board entries. */
    fun readBoard(rootId: String, since: Int = 0, limit: Int = Int.MAX_VALUE, seqs: List<Int>? = null) = db.db {
        val filter = if (seqs.isNullOrEmpty()) "m.seq > $since order by m.seq limit $limit"
            else "m.seq in (${seqs.joinToString()}) order by m.seq"
        all("""select $fields from agent_messages m $senderJoin
            where m.root_id=? and m.channel='board' and $filter""", rootId) { message() }
    }

    fun boardMessages(rootId: String, since: Int = 0, limit: Int = 20, seqs: List<Int>? = null,
                      coordinator: Boolean = false): JSONObject = db.on {
        val paged = seqs.isNullOrEmpty()
        if (paged) require(limit > 0) { "Expected a positive limit" }
        val rows = readBoard(rootId, since, limit.coerceAtMost(Int.MAX_VALUE - 1) + 1, seqs)
        val page = if (paged) rows.take(limit) else rows
        val result = JSONObject().put("messages", JSONArray(page.map {
            JSONObject().put("seq", it.seq).put("from", it.sender).put("channel", it.channel)
                .put("text", it.body).put("at", it.createdAt)
        })).put("nextSeq", page.lastOrNull()?.seq ?: since).put("hasMore", rows.size > page.size)
        if (coordinator && page.isNotEmpty()) db.db {
            execSQL("""update agent_messages set root_unreported=0 where root_id=? and root_unreported=1
                and seq in (${page.joinToString { it.seq.toString() }})""", arrayOf(rootId))
        }
        result
    }

    private val outstanding = """from agent_messages m
        join agent_members a on a.root_id=m.root_id and a.chat_id=m.sender_id
        join agent_groups g on g.root_id=m.root_id and g.generation=a.generation
        where m.root_unreported=1 and a.state!='killed'"""

    fun hasUnreported(root: String) = db.db {
        count("select exists(select 1 $outstanding and m.root_id=?)", root) != 0L
    }

    fun unreportedRoots() = db.db { all("select distinct m.root_id $outstanding") { getString(0) } }

    data class IdleNotice(val text: String, val acknowledge: SQLiteDatabase.() -> Unit)

    fun idleNotice(root: String): IdleNotice? = db.db {
        val filter = "$outstanding and m.root_id=?"
        val (total, first, last) = all("select count(*),min(m.seq),max(m.seq) $filter", root) {
            Triple(getLong(0), getInt(1), getInt(2))
        }.single()
        if (total == 0L) return@db null
        val instruction = if (total <= 12) {
            val seqs = all("select m.seq $filter order by m.seq limit 12", root) { getInt(0) }
            "Inspect with print(board.read({seqs:[${seqs.joinToString(",")}]}))"
        } else {
            "Posts span #$first through #$last. Start with print(board.read({since:${first - 1}})) and page using nextSeq."
        }
        IdleNotice("Swarm idle. Unreported worker posts: $total. $instruction") {
            execSQL("update agent_messages set root_unreported=0 where root_id=? and root_unreported=1 and seq<=?",
                arrayOf<Any?>(root, last))
        }
    }

    fun postBoard(rootId: String, senderId: String, body: String, to: List<String> = emptyList()) = change(rootId) {
        val group = summary(rootId)
        val live = group.liveSwarm.associateBy { it.name }
        check(senderId == rootId || live.values.any { it.chatId == senderId }) { "Board requires a live swarm member" }
        val addressed = linkedSetOf<String>()
        for (name in to) when (name) {
            "parent" -> {
                require(senderId != rootId) { "Only swarm workers can address parent" }
                addressed += rootId
            }
            "all" -> {
                addressed += rootId
                addressed += live.values.map { it.chatId }
            }
            else -> {
                require(!name.startsWith("@")) { "Pass '${name.drop(1)}' without @" }
                addressed += requireNotNull(live[name]) { "No live swarm worker named '$name'" }.chatId
            }
        }
        addressed.remove(senderId)
        board(rootId, senderId, body, group, addressed)
    }

    fun postBoardAsOwner(rootId: String, body: String) = change(rootId) {
        val group = summary(rootId)
        val names = boardMention.findAll(body.lowercase()).map { it.groupValues[1] }.toSet()
        val addressed = group.liveSwarm.filter { "all" in names || it.name in names }.mapTo(linkedSetOf()) { it.chatId }
        if (addressed.isEmpty() || "all" in names || "parent" in names || "coordinator" in names) addressed += rootId
        board(rootId, "owner", body, group, addressed)
    }

    private fun SQLiteDatabase.board(root: String, sender: String, body: String, group: GroupSummary,
                                     addressed: Set<String>): Posted {
        AgentPolicy.validateBody(body)
        execSQL("insert or ignore into agent_groups(root_id,updated_at) values(?,?)",
            arrayOf<Any?>(root, System.currentTimeMillis()))
        // Any-post subscribers receive a delivery but are not addressed by this post.
        val recipients = linkedSetOf<String>()
        val names = mutableListOf<String>()
        var slots = AgentPolicy.MAX_RUNNING - group.allocated.count { it.state == MemberState.Working }
        for (m in group.liveSwarm) {
            if (m.chatId == sender) continue
            if (m.chatId in addressed) names += m.name
            else if (m.state != MemberState.Waiting || m.mentionsOnly) continue
            recipients += m.chatId
            if (m.state != MemberState.Working && slots > 0) {
                state(m.chatId, MemberState.Working)
                slots--
            }
        }
        if (root in addressed) {
            // A report to the coordinator covers earlier peer handoffs. Board-only
            // findings still need an idle notice, even if a subscriber saw them.
            if (sender != "owner" && sender != root) {
                execSQL("""update agent_messages set root_unreported=0 where root_id=? and root_unreported=1
                    and exists (select 1 from agent_deliveries d
                        where d.root_id=agent_messages.root_id and d.seq=agent_messages.seq
                        and d.addressed=1 and d.recipient_id!=d.root_id)""", arrayOf(root))
            }
            recipients += root
            names += "parent"
        }
        return post(root, sender, "board", null, body, recipients, addressed,
            unreported = sender != root && sender != "owner" && root !in recipients)
            .copy(recipientNames = names.sorted())
    }

    /** Snapshot overflow before interrupted Working members are reconciled to Stopped. */
    fun queuedDeliveries() = db.db {
        all("""select a.root_id,a.chat_id from agent_members a join agent_deliveries d
            on d.recipient_id=a.chat_id and d.root_id=a.root_id
            where a.kind='SWARM' and (a.state='stopped' or (a.state='waiting' and d.seq>a.wait_since))
            and d.delivered_entry_id is null group by a.root_id,a.chat_id order by min(d.seq)""") {
            getString(0) to getString(1)
        }
    }

    fun admitQueued(root: String, queued: Set<String>): List<String> = change(root) {
        val group = summary(root)
        val slots = AgentPolicy.MAX_RUNNING - group.allocated.count { it.state == MemberState.Working }
        val eligible = group.allocated.filter { it.state != MemberState.Working }.map { it.chatId }
        queued.filter { it in eligible }.take(slots.coerceAtLeast(0)).onEach { state(it, MemberState.Working) }
    }

    fun parkWait(rootId: String, chatId: String, since: Int, mentionsOnly: Boolean): ParkResult = change(rootId) {
        val coordinator = rootId == chatId
        if (!coordinator) check(summary(rootId).liveSwarm.any { it.chatId == chatId })
        val matches = if (mentionsOnly) {
            count("""select exists(select 1 from agent_deliveries d join agent_messages m using(root_id,seq)
                where d.root_id=? and d.recipient_id=? and d.addressed=1 and d.seq>? and m.channel='board'
                and m.sender_id!=?)""", rootId, chatId, since.toString(), chatId) != 0L
        } else {
            val seqs = all("""select seq from agent_messages where root_id=? and channel='board'
                and seq>? and sender_id!=?""", rootId, since.toString(), chatId) { getInt(0) }
            for (seq in seqs) execSQL("""insert or ignore into agent_deliveries(root_id,seq,recipient_id,addressed)
                values(?,?,?,0)""", arrayOf<Any?>(rootId, seq, chatId))
            seqs.isNotEmpty()
        }
        if (!matches && !coordinator) {
            execSQL("""update agent_members set state='waiting',wait_since=?,mentions_only=?,updated_at=?
                where chat_id=?""", arrayOf<Any?>(since, if (mentionsOnly) 1 else 0, System.currentTimeMillis(), chatId))
        }
        ParkResult(matches)
    }

    fun switchModel(rootId: String, chatId: String, model: ModelChoice) = db.on {
        val group = db.db { summary(rootId) }
        val m = group.allocated.single { it.chatId == chatId }
        check(m.state == MemberState.Waiting || m.state == MemberState.Stopped) { "Worker must be waiting or idle" }
        checkNotNull(store).edit(chatId) { it.copy(model = model) }
    }

    fun lastDelivery(rootId: String, chatId: String) = db.db {
        count("select coalesce(max(seq),0) from agent_deliveries where root_id=? and recipient_id=?", rootId, chatId)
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
            arrayOf<Any?>(state.name.lowercase(), 0L.takeIf { state == MemberState.Waiting }, now, chatId))
        if (state == MemberState.Killed) {
            delete("agent_deliveries", "recipient_id=? and delivered_entry_id is null", arrayOf(chatId))
            execSQL("update agent_messages set root_unreported=0 where sender_id=? and root_unreported=1", arrayOf(chatId))
        }
    }

    fun setMemberState(rootId: String, chatId: String, state: MemberState) = change(rootId) {
        val group = summary(rootId)
        val member = group.allocated.singleOrNull { it.chatId == chatId } ?: return@change
        if (state == MemberState.Working && member.state != state) checkCapacity(group)
        state(chatId, state)
    }

    fun assignments() = db.db {
        all("select root_id,scheduled_claim from agent_groups where scheduled_claim is not null") {
            getString(0) to getString(1)
        }
    }

    fun beginAssignment(root: String, claim: String) = change(root) {
        execSQL("insert or ignore into agent_groups(root_id,updated_at) values(?,?)",
            arrayOf<Any>(root, System.currentTimeMillis()))
        check(count("select count(*) from agent_groups where root_id=? and scheduled_claim is null", root) == 1L)
        execSQL("update agent_groups set scheduled_claim=? where root_id=?", arrayOf<Any>(claim, root))
    }

    // Exclusive admission makes all outstanding deliveries here part of this claim.
    // Retain history, parked subscriptions, generation and the monotonic restrictions.
    fun endAssignment(root: String, claim: String) = change(root) {
        if (count("select count(*) from agent_groups where root_id=? and scheduled_claim=?", root, claim) == 0L)
            return@change
        execSQL("update agent_members set state='stopped',updated_at=? where root_id=? and state='working'",
            arrayOf<Any>(System.currentTimeMillis(), root))
        delete("agent_deliveries", "root_id=? and delivered_entry_id is null", arrayOf(root))
        execSQL("update agent_messages set root_unreported=0 where root_id=? and root_unreported=1", arrayOf(root))
        execSQL("update agent_groups set scheduled_claim=null where root_id=?", arrayOf(root))
    }

    fun bumpGeneration(rootId: String): Int = change(rootId) {
        val now = System.currentTimeMillis()
        execSQL("update agent_groups set generation=generation+1,updated_at=? where root_id=?", arrayOf<Any?>(now, rootId))
        execSQL("update agent_members set state='killed',wait_since=null,updated_at=? where root_id=? and state!='killed'", arrayOf<Any?>(now, rootId))
        execSQL("update agent_messages set root_unreported=0 where root_id=? and root_unreported=1", arrayOf(rootId))
        delete("agent_deliveries", "root_id=? and delivered_entry_id is null", arrayOf(rootId))
        summary(rootId).generation
    }

    fun working() = db.db {
        // Rehydrate parked rosters for notifications without starting workers.
        all("select distinct root_id from agent_members where state='waiting'") { getString(0) }.forEach { refresh(it) }
        all("select root_id,chat_id from agent_members where state='working'") { getString(0) to getString(1) }
    }
}
