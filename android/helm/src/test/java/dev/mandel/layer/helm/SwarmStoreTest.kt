package dev.mandel.layer.helm

import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class SwarmStoreTest {
    private val dir = Files.createTempDirectory("swarm").toFile()
    private val file = File(dir, "helm.db")
    private val db = ChatDb(file, dir)
    private val store = Store(db)
    private val swarm = store.swarm
    private val root = Chat("root", "Coordinator").with(Entry(parent = null, kind = Entry.Kind.OWNER, text = "research"))
    private val child = Chat("child", "reader", agent = AgentLink("root", "root", "reader", AgentKind.DIRECT, "read"))

    @After fun close() {
        db.close()
        dir.deleteRecursively()
    }

    @Test fun migrateFiveAndRestrictLookupCopy() {
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            ChatDb.V5_TABLES.forEach(old::execSQL)
            old.execSQL("create table uses(chat_id text, file text)")
            old.execSQL("insert into chats(id,title,summary,updated_at,model,spent,tokens_in,tokens_out,tools_off,seqs) values('root','Coordinator','',0,'Auto',0,0,0,'',0)")
            old.version = 5
        }
        val before = db.read("root")!!
        assertNull(before.agent)
        assertEquals(18, db.db { version })
        val after = before.copy(pinnedAt = 3, archivedAt = 6)
        db.write(before, after)
        assertEquals(after.head, db.heads().single())
        swarm.register(child, root.title, "read")
        val copy = File(dir, "copy.db")
        db.only("child", copy)
        SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READONLY).use {
            assertEquals(0L, it.count("select count(*) from sqlite_master where name like 'agent_%'"))
            assertEquals(1L, it.count("select count(*) from chats"))
            assertEquals(child, it.chat("child", true))
        }
    }

    @Test fun migrateSixLeavesHistoricalPostsReported() {
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            ChatDb.TABLES.forEach(old::execSQL)
            old.execSQL("""create table agent_messages(root_id text not null, seq integer not null,
                sender_id text not null, channel text not null, recipient_id text, body text not null,
                created_at integer not null, primary key(root_id,seq))""")
            old.execSQL("""insert into agent_messages(root_id,seq,sender_id,channel,body,created_at)
                values('root',1,'child','board','historical',0)""")
            old.version = 6
        }
        db.db {
            assertEquals(18, version)
            assertEquals(0L, count("select root_unreported from agent_messages"))
            assertEquals(1L, count("select count(*) from sqlite_master where name='unreported_board'"))
        }
        assertEquals("historical", swarm.readBoard("root").single().body)
    }

    @Test fun migrateElevenKeepsIncarnationsAndEnforcesLiveNamesOnly() {
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            ChatDb.TABLES.forEach(old::execSQL)
            old.execSQL("create table agent_groups(root_id text primary key, generation integer, title text)")
            old.execSQL("insert into agent_groups values('root',2,'group')")
            old.execSQL("create table agent_messages(root_id text,seq integer)")
            old.execSQL("""create table agent_members(root_id text, chat_id text unique, parent_id text,
                name text, kind text, role text, state text, generation integer, wait_since integer,
                mentions_only integer, created_at integer, updated_at integer, primary key(root_id,name))""")
            old.execSQL("""insert into agent_members values
                ('root','old','root','rose','SWARM','read','working',1,null,1,10,20),
                ('root','other','root','blue','SWARM','check','waiting',2,7,0,30,40)""")
            old.version = 11
        }
        val summary = swarm.groupSummary("root").value
        assertEquals("old", summary.retired.single().chatId)
        assertEquals(MemberState.Killed, summary.retired.single().state)
        assertEquals(AgentMember("root", "other", "root", "blue", AgentKind.SWARM, "check",
            MemberState.Waiting, 2, 7, false), summary.allocated.single())
        db.db {
            assertEquals(18, version)
            assertEquals(listOf("chat_id"), all("pragma table_info(agent_members)") { getString(1) to getInt(5) }
                .filter { it.second == 1 }.map { it.first })
            fun insert(id: String) = execSQL("""insert into agent_members values
                ('root','$id','root','rose','SWARM','new','stopped',2,null,1,50,60,null)""")
            insert("new")
            assertTrue(runCatching { insert("duplicate") }.isFailure)
            assertEquals(3L, count("select count(*) from agent_members"))
        }
    }

    @Test fun migrateTenPreservesDeliveredAddresses() {
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            ChatDb.TABLES.forEach(old::execSQL)
            old.execSQL("""create table agent_deliveries(root_id text, seq integer, recipient_id text,
                delivered_entry_id text, primary key(root_id,seq,recipient_id))""")
            old.execSQL("insert into agent_deliveries values('root',1,'child','entry')")
            old.version = 10
        }
        db.db {
            assertEquals(18, version)
            assertEquals(1L, count("select addressed from agent_deliveries where delivered_entry_id='entry'"))
        }
    }

    private fun board() {
        db.write(null, root)
        swarm.register(child.copy(agent = child.agent!!.copy(kind = AgentKind.SWARM)), root.title, "go")
    }

    @Test fun claimCleanupIsScopedAndKeepsHistoryRolesAndRestrictionUnion() {
        board()
        swarm.restrict(root.id, Restrictions(setOf(Tools.Group.PHONE), false))
        swarm.restrict(root.id, Restrictions(emptySet(), true))
        swarm.beginAssignment(root.id, "active")
        swarm.beginAssignment("other", "unrelated")
        swarm.postBoard(root.id, child.id, "finding")
        swarm.postBoard(root.id, child.id, "pending", listOf("parent"))
        val before = swarm.readBoard(root.id)
        swarm.endAssignment(root.id, "stale")
        assertTrue(swarm.hasUnreported(root.id))
        assertTrue(swarm.pendingDeliveries(root.id).isNotEmpty())
        swarm.endAssignment(root.id, "active")
        swarm.restrict(root.id, Restrictions(emptySet(), false))
        val restored = SwarmStore(db)
        assertEquals(listOf("other" to "unrelated"), restored.assignments())
        assertTrue(restored.pendingDeliveries(root.id).isEmpty())
        assertTrue(restored.pendingDeliveries(child.id).isEmpty())
        assertFalse(restored.hasUnreported(root.id))
        assertEquals(before, restored.readBoard(root.id))
        assertEquals(Tools.Group.entries.toSet() - Tools.Group.APPS, restored.limits(root.id).effective)
        val member = restored.groupSummary(root.id).value.members.single()
        assertEquals(MemberState.Stopped, member.state)
        assertEquals("reader", member.name)
        assertEquals(setOf(child.id), restored.postBoard(root.id, root.id, "again", listOf("reader")).recipients)
    }

    @Test fun routingAndExactPageAcknowledgement() {
        board()
        swarm.postBoard("root", "root", "assignment")
        swarm.postBoardAsOwner("root", "@reader follow up")
        swarm.postMessage("root", "child", "direct", "root", "private")
        for (target in listOf("all", "parent")) swarm.postBoard("root", "child", "update", listOf(target))
        val seqs = List(3) { swarm.postBoard("root", "child", "finding $it").seq }
        swarm.observeBoard("root")
        swarm.readBoard("root")
        swarm.boardMessages("root")
        fun pending() = db.db { all("select seq from agent_messages where root_unreported=1 order by seq") { getInt(0) } }
        assertEquals(seqs, pending())
        assertTrue(swarm.boardMessages("root", seqs.first() - 1, 1, coordinator = true).getBoolean("hasMore"))
        assertEquals(seqs.drop(1), pending())
        swarm.boardMessages("root", seqs = listOf(seqs.last()), coordinator = true)
        assertEquals(listOf(seqs[1]), pending())
        swarm.boardMessages("root", coordinator = true)
        assertNull(swarm.idleNotice("root"))
    }

    @Test fun idleNoticeIsBoundedTransactionalAndGenerationScoped() {
        board()
        repeat(15) { swarm.postBoard("root", "child", "private body $it") }
        val notice = swarm.idleNotice("root")!!
        assertTrue("nextSeq" in notice.text && "private body" !in notice.text)
        val next = root.with(Entry(parent = root.leaf, kind = Entry.Kind.MESSAGE, text = notice.text))
        assertTrue(runCatching { db.write(root, next, listOf(notice.acknowledge, { error("rollback") })) }.isFailure)
        assertEquals(notice.text, swarm.idleNotice("root")!!.text)
        val later = swarm.postBoard("root", "child", "later").seq
        db.write(root, next, listOf(notice.acknowledge))
        assertTrue("seqs:[$later]" in swarm.idleNotice("root")!!.text)
        swarm.bumpGeneration("root")
        assertTrue(swarm.unreportedRoots().isEmpty())
        assertEquals(0L, db.db { count("select count(*) from agent_messages where root_unreported=1") })
    }

    @Test fun onlyUnacknowledgedFindingsSurviveReopenAndDeletionClearsThem() {
        val original = ChatDb(file, dir)
        try {
            original.write(null, root)
            val before = SwarmStore(original)
            before.register(child.copy(agent = child.agent!!.copy(kind = AgentKind.SWARM)), root.title, "go")
            before.postBoard("root", "child", "reported")
            val notice = before.idleNotice("root")!!
            original.write(root, root.with(Entry(parent = root.leaf, kind = Entry.Kind.MESSAGE, text = notice.text)),
                listOf(notice.acknowledge))
            before.postBoard("root", "child", "outstanding")
        } finally { original.close() }
        assertTrue("seqs:[3]" in swarm.idleNotice("root")!!.text)
        db.delete("root")
        assertTrue(swarm.unreportedRoots().isEmpty())
        assertEquals(0L, db.db { count("select count(*) from agent_messages") })
    }

    @Test fun hiddenAndCascaded() {
        store.add(root)
        store.save(root.id)
        swarm.register(child, root.title, "read")
        val projection = swarm.groupSummary(root.id)
        assertEquals(child, store.chat(child.id))
        assertEquals(child, Chats.decode(Chats.encode(child)))
        store.add(child)
        store.found { db.heads() }
        assertEquals(listOf(root.head), store.list.value)
        assertEquals(listOf(root.head), db.heads())
        db.recordTraces(listOf(TurnTrace("child", "turn", 1, "tool", "call", 1, 2L, "done")))
        store.delete(root.id)
        store.flush()
        assertNull(store.chat(child.id))
        assertTrue(projection.value.members.isEmpty())
        db.db {
            for (table in listOf("agent_groups", "agent_members", "agent_messages", "agent_deliveries",
                "entries", "chats", "turn_traces", "uses")) assertEquals(table, 0L, count("select count(*) from $table"))
        }
    }

    @Test fun sequenceAndTransactionalAcknowledgement() = runBlocking {
        db.write(null, root)
        swarm.register(child, root.title, "read")
        val projection = swarm.groupSummary(root.id)
        val seqs = (1..12).map { n ->
            async(Dispatchers.Default) { swarm.postMessage("root", "child", "direct", "root", "result $n").seq }
        }.awaitAll()
        assertEquals((2..13).toList(), seqs.sorted())
        assertEquals(13, projection.value.lastSeq)
        assertEquals(seqs.sorted(), swarm.pendingDeliveries("root").map { it.seq })
        val entry = Entry(parent = root.leaf, kind = Entry.Kind.MESSAGE, text = "batch",
            sender = "reader", messageSeq = 2, channel = "direct")
        val next = root.with(entry)
        val ack = swarm.markDelivered("root", seqs, "root", entry.id)
        assertTrue(runCatching { db.write(root, next, listOf(ack, { error("rollback") })) }.isFailure)
        assertEquals(root, db.read("root"))
        assertEquals(12, swarm.pendingDeliveries("root").size)
        db.write(root, next, listOf(ack))
        assertEquals(next, db.read("root"))
        assertTrue(swarm.pendingDeliveries("root").isEmpty())
        assertEquals(next, Chats.decode(Chats.encode(next)))
    }
}
