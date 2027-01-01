package dev.mandel.layer.helm

import android.database.sqlite.SQLiteDatabase
import dev.mandel.layer.helm.call.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/** Random chats, with everything one can hold. */
internal object Made {
    private val WORDS = listOf("battery", "drain", "Café", "naïve", "日本", "🙂", "\u0000", "\n", "\"quoted\"", "'it''s'", "%s", "\\", "-- not", "error:", "x\ty", "")
    fun text(r: Random, most: Int = 12) = List(r.nextInt(most)) { WORDS.random(r) }.joinToString(" ")

    fun entry(r: Random, parent: String?, at: Long): Entry {
        val kind = Entry.Kind.entries.random(r)
        return Entry(
            newId(), parent, kind, text(r),
            tool = if (kind == Entry.Kind.TOOL) ToolRun(newId(), listOf("js", "shell", "linux").random(r), text(r), text(r, 200), listOf(ToolRun.State.DONE, ToolRun.State.FAILED, ToolRun.State.STOPPED).random(r), List(r.nextInt(3)) { "p${r.nextInt(50)}.$it" }) else null,
            turn = if (r.nextBoolean()) "t${r.nextInt(5)}" else "", model = text(r, 2), carry = if (r.nextInt(3) == 0) "[\"${newId()}\"]" else null, seen = text(r),
            files = List(maxOf(0, r.nextInt(6) - 3)) { Attached("f${r.nextInt(50)}", text(r, 3), "image/png", r.nextLong(1L shl 40), r.nextInt(5), r.nextInt(9)) }, at = at,
        )
    }

    fun chat(r: Random, id: String = newId(), size: Int = r.nextInt(30)): Chat {
        var c = Chat(id, text(r), model = ModelChoice("M" + text(r, 2), listOf(null, "local", "a").random(r), listOf(null, "m").random(r)), updatedAt = r.nextLong(1L shl 41),
            lastApp = listOf(null, "com.app").random(r), spent = r.nextLong(1L shl 40), tokensIn = r.nextLong(1 shl 30), tokensOut = 7, off = Tools.Group.entries.filter { r.nextBoolean() }.toSet())
        repeat(size) { c = c.with(entry(r, c.entries.randomOrNull(r)?.id, r.nextLong(1L shl 41))) }
        return if (size == 0) c else c.copy(leaf = c.entries.random(r).id, pictureAt = listOf(null, c.entries.random(r).id).random(r))
    }

    /** Something that can happen to a chat. */
    fun change(r: Random, c: Chat): Chat = when (r.nextInt(8)) {
        0, 1 -> c.with(entry(r, c.leaf, r.nextLong(1L shl 41)))
        2 -> if (c.entries.isEmpty()) c else c.update(c.entries.random(r).id) { e -> e.copy(text = text(r), tool = e.tool?.copy(output = text(r, 200), state = ToolRun.State.DONE)) }
        3 -> c.entries.randomOrNull(r)?.turn?.takeIf { it.isNotEmpty() }?.let { t -> c.copy(entries = c.entries.filter { it.turn != t }) } ?: c // a retry
        4 -> c.path.lastOrNull { it.turn.isNotEmpty() }?.let { c.withoutCalls(it.turn) } ?: c
        5 -> c.copy(title = text(r), leaf = c.entries.randomOrNull(r)?.id, spent = c.spent + 1, off = emptySet())
        6 -> Sync.merge(c, JSONObject().put("updatedAt", c.updatedAt + r.nextLong(-5, 5)).put("title", "theirs").put("entries", JSONArray(List(r.nextInt(3)) { Chats.encode(entry(r, c.leaf, r.nextLong(1L shl 41))) })))
        else -> c.update(c.leaf.orEmpty()) { it.copy(carry = "[]") }
    }
}

@RunWith(RobolectricTestRunner::class)
class ChatDbTest {
    @Test fun versionThirteenAddsLocalPendingArtifactComments() {
        val dir = folder()
        val old = db(dir)
        val root = Chat("root", "Review")
        old.write(null, root)
        old.db {
            execSQL("drop table artifact_comments")
            version = 13
        }
        old.close()
        val db = db(dir)
        assertEquals(19, db.db { version })
        assertEquals(root, db.read(root.id)!!.copy(seenAt = 0))
        assertEquals("artifact_comments_target", one(db, "select name from sqlite_master where type='index' and tbl_name='artifact_comments' and name='artifact_comments_target'"))
        db.write(null, Chat("child", "Reader", agent = AgentLink("root", "root", "reader", AgentKind.DIRECT, "read")))
        db.write(null, Chat("other", "Other"))
        val pending = db.artifactComments
        val row = ArtifactComment("a", "root", "helm:file/f", "sha", 2, 1, "quote", "comment", 10)
        pending.insert(row)
        pending.insert(row.copy(id = "b", createdAt = 5))
        pending.insert(row.copy(id = "c", target = "/work/root/x"))
        pending.insert(row.copy(id = "d", chatId = "child"))
        pending.insert(row.copy(id = "e", chatId = "other"))
        pending.update("a", "edited")
        assertEquals(listOf(row.copy(id = "b", createdAt = 5), row.copy(comment = "edited")), pending.list("root", row.target))
        assertEquals(6L, pending.revision.value)
        val copy = File(dir, "export.db")
        db.only("root", copy)
        SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READONLY).use {
            assertEquals(0L, it.count("select count(*) from sqlite_master where name='artifact_comments'"))
        }
        pending.delete("b")
        assertEquals("a", pending.list("root", row.target).single().id)
        pending.insert(row.copy(id = "f"))
        pending.delete(listOf("a", "f"))
        assertTrue(pending.list("root", row.target).isEmpty())
        assertEquals("c", pending.list("root", "/work/root/x").single().id)
        db.delete("root")
        assertTrue(pending.list("root", "/work/root/x").isEmpty())
        assertTrue(pending.list("child", row.target).isEmpty())
        assertEquals("e", pending.list("other", row.target).single().id)
    }

    @Test fun optionalCallLimitUsesZeroWithoutChangingHistoricalLimits() {
        val store = db(folder())
        val call = CallSummary("call", "root", "123", "123", "Clinic", "Book", emptyList(),
            DriverConfig.Script(), CallState.ENDED, DriverState.CLOSED, CallPhase.HUMAN, AudioControl(), 10, 40, "Done")
        store.upsertCall(call)
        assertEquals(call, store.getCall(call.id))
        store.db {
            rawQuery("select max_duration_sec from voice_calls", null).use {
                assertTrue(it.moveToFirst())
                assertFalse(it.isNull(0))
                assertEquals(0, it.getInt(0))
            }
            execSQL("update voice_calls set max_duration_sec = -1")
        }
        assertNull(store.getCall(call.id)!!.maxDurationSec)
        store.upsertCall(call.copy(maxDurationSec = 600))
        assertEquals(600, store.getCall(call.id)!!.maxDurationSec)
    }

    @Test fun versionSixteenBackfillsOnlyCallsWithRemoteSpeech() {
        val root = folder()
        val old = db(root)
        val call = CallSummary("answered", "root", "123", "123", "Clinic", "Book", emptyList(),
            DriverConfig.Script(), CallState.ENDED, DriverState.CLOSED, CallPhase.HUMAN, AudioControl(), 10, 40, "Done", 600)
        old.upsertCall(call)
        old.upsertCall(call.copy(id = "denied", endReason = "Denied"))
        old.upsertCall(call.copy(id = "silent"))
        old.upsertCall(call.copy(id = "active", state = CallState.ACTIVE, endedAt = null))
        val remote = TranscriptEntry("turn", 1, TranscriptSpeaker.REMOTE, "Hello", TranscriptStatus.FINAL, 20)
        old.upsertCallEntry("answered", remote)
        old.upsertCallEntry("active", remote)
        old.upsertCallEntry("silent", remote.copy(speaker = TranscriptSpeaker.AGENT))
        old.db {
            execSQL("alter table voice_calls drop column attached")
            execSQL("alter table voice_calls drop column origin_entry_id")
            execSQL("alter table voice_calls drop column connected_at")
            execSQL("alter table agent_members drop column origin_entry_id")
            version = 16
        }
        old.close()
        val upgraded = db(root)
        assertEquals(19, upgraded.db { version })
        assertEquals(call.copy(connectedAt = 10), upgraded.getCall(call.id))
        assertEquals("Cut off by the update, and ended by recovery next", 10L, upgraded.getCall("active")!!.connectedAt)
        for (id in listOf("denied", "silent")) assertNull(upgraded.getCall(id)!!.connectedAt)
        val saved = call.copy(connectedAt = 15, originEntryId = "step", attached = true)
        upgraded.upsertCall(saved)
        assertTrue(upgraded.getCall(saved.id)!!.attached)
        val swarm = SwarmStore(upgraded)
        val parent = Chat("root", "Research")
        upgraded.write(null, parent)
        swarm.register(Chat("worker", "Reader", agent = AgentLink("root", "root", "reader", AgentKind.SWARM, "read")),
            parent.title, "read", originEntryId = "spawn")
        upgraded.db {
            // Simulate a partial upgrade with only origin_entry_id and no transcript table.
            execSQL("alter table voice_calls drop column connected_at")
            execSQL("drop table voice_call_entries")
            version = 16
        }
        upgraded.close()
        val reopened = db(root)
        assertEquals(saved.copy(connectedAt = null), reopened.getCall(saved.id))
        reopened.upsertCall(saved)
        assertEquals(saved, reopened.listCalls("root").single { it.id == saved.id })
        assertEquals("spawn", SwarmStore(reopened).groupSummary("root").value.members.single().originEntryId)
    }

    /** As a Helm from before unread chats left it. */
    private fun toFifteen(db: ChatDb) = db.db {
        execSQL("alter table chats drop column answered_at")
        execSQL("alter table chats drop column seen_at")
        version = 15
    }

    @Test fun versionFifteenCountsEveryOldChatAsRead() {
        val root = folder()
        val first = db(root)
        val said = Chat("a", "One", updatedAt = 40, pinnedAt = 3)
            .with(Entry("q", null, Entry.Kind.OWNER, "find it", at = 30))
            .with(Entry("s", "q", Entry.Kind.SAY, "Here's what I found:\n\n- The blue one is **cheaper**", at = 40))
        first.write(null, said)
        first.write(null, Chat("b", "Two", updatedAt = 50, archivedAt = 7))
        first.db { execSQL("update chats set summary = 'Here''s what I found:' where id = 'a'") }
        toFifteen(first)
        first.close()

        val before = System.currentTimeMillis()
        val db = db(root)
        val heads = db.heads()
        assertEquals(19, db.db { version })
        assertEquals(listOf("b", "a"), heads.map { it.id })
        for (head in heads) {
            assertFalse(head.unread)
            assertEquals(0L, head.answeredAt)
            assertTrue(head.seenAt in before..System.currentTimeMillis())
        }
        assertEquals("The blue one is cheaper", heads.last().summary)
        assertEquals(said, db.read("a")!!.copy(seenAt = 0))
        val seen = heads.map { it.seenAt }
        db.close()
        assertEquals("it's done once", seen, db(root).heads().map { it.seenAt })
    }

    @Test fun aDamagedOneFromBeforeUnreadKeepsItsChats() {
        val root = folder()
        val old = db(root)
        val chat = words("aaaa")
        old.write(null, chat)
        toFifteen(old)
        old.close()
        val fresh = File(root, "fresh.db")
        ChatDb(fresh, old(root)).also { dbs += it }.db {
            val told = salvage(File(root, "helm.db"))
            assertTrue(told, told.startsWith("kept 1 chats of 1 "))
            assertEquals(chat, chat("aaaa", whole = true))
        }
    }

    @Test fun anAnswerIsUnreadUntilSeenAndOtherChangesAreNot() {
        val root = folder()
        val db = db(root).apply { import {} }
        val store = Store(db)
        fun head() = store.list.value!!.single().also { store.flush(); assertEquals(it, db.heads().single()) }
        store.add(Chat("a", "Before", updatedAt = 42))
        store.save("a")
        assertFalse(head().unread)
        store.rename("a", "After")
        store.setPinned("a", true)
        assertFalse(head().unread)

        store.answered("a", 1000)
        assertTrue(head().unread)
        assertEquals(1000L, head().answeredAt)
        assertEquals("the order is by what was said", 42L, head().updatedAt)
        store.markSeen("a", 1500)
        assertFalse(head().unread)
        assertEquals(1500L, head().seenAt)
        store.markSeen("a", 9000)
        assertEquals("nothing new to see, nothing to write", 1500L, head().seenAt)

        // The clock was set back in between.
        store.answered("a", 700)
        assertTrue(head().unread)
        store.markSeen("a", 600)
        assertFalse(head().unread)
        store.answered("a", 2000)
        store.markSeen("nobody")

        // It's this phone's own: neither synced nor given to programs, and kept when the other phone's comes.
        val chat = store.chat("a")!!
        assertFalse(Regex("answered|seenAt").containsMatchIn(Sync.shared(chat) + Chats.encode(chat)))
        val merged = Sync.merge(chat, JSONObject(Sync.shared(chat.copy(title = "Theirs", updatedAt = 99))))
        assertEquals("Theirs", merged.title)
        assertTrue(merged.unread)
        assertFalse(chat.with(Entry("x", null, Entry.Kind.SAY, "hi")).branch("x").unread)
        val copy = File(root, "only.db")
        db.only("a", copy)
        SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READONLY).use {
            assertEquals(0L, it.count("select answered_at + seen_at from chats"))
        }
        db.close()
        assertTrue(db(root).heads().single().unread)
    }

    @Test fun versionTwelveAddsCrossChatRangeIndex() {
        val root = folder()
        val old = db(root)
        old.db {
            execSQL("DROP INDEX turn_traces_started")
            version = 12
        }
        old.close()
        db(root).db {
            assertEquals(19, version)
            val plan = all("EXPLAIN QUERY PLAN $ACTIVITY_SQL", "1", "2") { getString(3) }
            assertTrue(plan.toString(), plan.any { "SEARCH" in it && "turn_traces_started" in it })
        }
    }

    @Test fun activityUsesDistinctChatTurnsAndLocalDaysWithoutDoubleCountingCache() {
        val db = db()
        val noon = java.time.LocalDate.of(2026, 3, 10).atTime(12, 0).atZone(java.time.ZoneId.systemDefault())
        val now = noon.toInstant().toEpochMilli()
        val firstDay = noon.minusDays(6).toLocalDate().atStartOfDay(noon.zone).toInstant().toEpochMilli()
        val model = TurnTrace("a", "same", 1, "model", startedAt = now - 2 * HOUR,
            durationMs = 5, outcome = "ok", modelId = "A", inputTokens = 80, outputTokens = 20, cachedTokens = 40)
        val revision = db.traceRevision.value
        db.recordTraces(listOf(model, model.copy(attempt = 2, startedAt = now),
            model.copy(kind = "tool", startedAt = now),
            model.copy(chatId = "b", modelId = "B", kind = "direct_model", cachedTokens = null),
            model.copy(turnId = "old", modelId = "C", startedAt = firstDay, inputTokens = 10, cachedTokens = null),
            model.copy(turnId = "outside", startedAt = firstDay - 1),
            model.copy(turnId = "future", startedAt = now + 1)))
        assertEquals(revision + 1, db.traceRevision.value)
        val a = db.activitySnapshot(now)
        assertEquals(24, a.hourly.size)
        assertEquals(2, a.turns24h)
        assertEquals(2, a.activeChats24h)
        assertEquals(1, a.tools24h)
        assertEquals(2, a.hourly[22].turns)
        assertEquals(HourlyActivity(now - HOUR, 0, 1, 1), a.hourly.last())
        assertEquals(7, a.dailyTokens7d.size)
        assertEquals(listOf(0L, 0L, 30L), a.dailyTokens7d.first().tokens)
        assertEquals(listOf(200L, 100L, 0L), a.dailyTokens7d.last().tokens)
        assertEquals(listOf("A", "B", "Other"), a.topModels7d.map { it.label })
        assertEquals(listOf(61, 30, 9), a.topModels7d.map { it.percent })
        assertEquals(330L, a.tokens7dTotal)
        assertEquals(250L, a.inputTokens7d)
        assertEquals(80L, a.cachedInputTokens7d)
        assertEquals(50, a.cachePercent)
        db.delete("a")
        assertEquals(1, db.activitySnapshot(now).turns24h)
        db.import {}
        assertEquals(revision + 3, db.traceRevision.value)
    }

    @Test fun v9AddsNullableClaimWithoutReplacingExistingGroup() {
        val root = folder()
        val original = db(root)
        original.db {
            execSQL("drop table agent_groups")
            execSQL("""create table agent_groups(root_id text primary key, title text,
                generation integer not null default 1, updated_at integer not null)""")
            execSQL("insert into agent_groups values('root','Team',7,0)")
            version = 9
        }
        original.close()
        val upgraded = db(root)
        val swarm = SwarmStore(upgraded)
        assertEquals(19, upgraded.db { version })
        assertTrue(swarm.assignments().isEmpty())
        swarm.beginAssignment("root", "claim")
        assertEquals(listOf("root" to "claim"), swarm.assignments())
        assertEquals(7, swarm.groupSummary("root").value.generation)
        assertEquals("Team", swarm.groupSummary("root").value.title)
    }

    @Test fun partialV2UpgradeAndPeerOmissionsRetainProvenance() {
        val root = folder()
        val original = Chat("a","routine",originRoutineId="r",originRunId="one")
            .with(Entry(parent=null,kind=Entry.Kind.OWNER,text="approved",routineRunId="one"))
        val first = db(root)
        first.write(null,original)
        first.close()
        SQLiteDatabase.openOrCreateDatabase(File(root,"helm.db"),null).use {
            it.execSQL("DROP INDEX routine_chats")
            it.execSQL("ALTER TABLE chats ADD COLUMN promoted_at INTEGER")
            it.execSQL("UPDATE chats SET promoted_at=42")
            it.execSQL("CREATE INDEX routine_chats ON chats(origin_routine_id,promoted_at,updated_at DESC)")
            it.version = 2
        }
        repeat(2) {
            val opened = db(root)
            assertEquals(original,opened.read("a")!!.copy(seenAt = 0))
            assertEquals(original,opened.skeleton("a")!!.copy(seenAt = 0))
            assertEquals("r", opened.heads().single().originRoutineId)
            assertEquals(original,Chats.decode(Chats.encode(original)))
            opened.close()
        }
        assertEquals(original, Sync.merge(original, JSONObject()))
        assertEquals("r", original.branch(original.leaf!!).head.originRoutineId)
    }
    private val roots = ArrayList<File>()
    private val dbs = ArrayList<ChatDb>()

    @After fun done() { dbs.forEach { runCatching { it.close() } }; roots.forEach { it.deleteRecursively() } }

    private fun folder() = Files.createTempDirectory("db").toFile().also { roots += it; old(it).mkdirs() }
    private fun old(root: File) = File(root, "chats2")
    private fun db(root: File = folder()) = ChatDb(File(root, "helm.db"), old(root)).also { dbs += it }

    /** The words found are those of the rows, by SQLite's own check, and so is all the rest. */
    private fun sound(db: ChatDb) = db.on {
        SQLiteDatabase.openDatabase(db.file.path, null, 0).use { d ->
            d.execSQL("insert into entries_fts(entries_fts) values('integrity-check')")
            d.rawQuery("pragma integrity_check", null).use { it.moveToFirst(); assertEquals("ok", it.getString(0)) }
        }
    }

    private fun one(db: ChatDb, sql: String, vararg a: String) = SQLiteDatabase.openDatabase(db.file.path, null, SQLiteDatabase.OPEN_READONLY).use { d -> d.rawQuery(sql, a).use { it.moveToFirst(); it.getString(0) } }

    @Test fun homeSearchUsesLiveHeadsAndIndexedConversationText() = runBlocking {
        val db = db()
        val chat = Chat("c", "Packing")
            .with(Entry("q", null, Entry.Kind.OWNER, "Where is the café receipt?"))
            .with(Entry("a", "q", Entry.Kind.SAY, "I found it.\nThe receipt is in Downloads."))
            .with(Entry("t", "a", Entry.Kind.THINKING, "secret"))
            .with(Entry("u", "t", Entry.Kind.TOOL, tool = ToolRun("1", "js", "{}", "secret")))
        db.write(null, chat)
        val title = Head("a", "Café receipts", "", 3)
        val summary = Head("b", "Trip", "The CAFÉ RECEIPT is ready", 2)
        val heads = listOf(title, chat.head, summary)
        assertEquals(heads, db.search(heads, "  "))
        assertEquals(heads, db.search(heads, " café rec "))
        assertEquals(listOf(chat.head), db.search(heads, "in down"))
        assertEquals(listOf(chat.head), db.search(heads, "CAFE rece"))
        assertTrue(db.search(heads, "secret").isEmpty())
        assertTrue(db.search(heads, "packing OR receipt").isEmpty())
        assertTrue(db.search(heads, "\"*()-%").isEmpty())
        db.delete(chat.id)
        assertEquals(listOf(title, summary), db.search(heads, "café rec"))
    }

    @Test fun legacyEntriesMigrateOnceAndKeepOwnerAndModelResultsSeparate() {
        val root = folder()
        val file = File(root, "helm.db")
        val tool = ToolRun("call", "js", "{}", "full tree", ToolRun.State.DONE)
        val c = Chat("test", "").with(Entry("one", null, Entry.Kind.TOOL, turn = "first", tool = tool))
        SQLiteDatabase.openOrCreateDatabase(file, null).use { d ->
            ChatDb.V5_TABLES.filterNot { it.contains("routine_chats") }.forEach { d.execSQL(it.replace("printed text, shown text, routine_run_id text,", "printed text,").replace(", origin_routine_id text, origin_run_id text","")) }
            d.version = 1
            d.execSQL("""insert into chats values('test','','',${c.updatedAt},'one','Auto',null,null,null,null,0,0,0,'',1)""")
            d.execSQL("""insert into entries(chat_id, seq, place, id, kind, turn, model, at, tool, call_id, state, pictures, text, args, seen, output)
                values('test',1,0,'one','TOOL','first','',1,'js','call','DONE','[]','','{}','','full tree')""")
        }
        val db = db(root)
        val old = db.read("test")!!
        assertEquals("full tree", old.path.single().tool!!.result)
        val changed = old.update("one") { it.copy(tool = tool.copy(shown = "short receipt")) }
        db.write(old, changed)
        db.close()
        val opened = db(root)
        val back = opened.read("test")!!
        assertEquals(changed, back)
        assertEquals("full tree", back.path.single().tool!!.output)
        assertEquals("short receipt", back.path.single().tool!!.result)
        assertFalse(Sync.shared(back).contains("short receipt"))
        val copy = File(root, "only.db")
        opened.only("test", copy)
        SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READONLY).use {
            assertEquals(19, it.version)
            assertEquals(0L, it.count("select count(*) from sqlite_master where name like 'agent_%'"))
            assertEquals(back.copy(seenAt = 0), it.chat("test", true))
        }
    }

    // ---- saving ----

    @Test fun everythingComesBackHoweverAChatChanges() {
        for (seed in 0 until 60) {
            val r = Random(seed)
            val db = db().apply { import {} }
            val chats = List(3) { Made.chat(r) }.associateBy { it.id }.toMutableMap()
            for (c in chats.values) { db.write(null, c); assertEquals(c, db.read(c.id)) }
            val seqs = HashMap<Pair<String, Int>, String>()
            repeat(25) {
                val was = chats.values.random(r)
                val now = Made.change(r, was)
                db.write(was, now)
                chats[was.id] = now
                assertEquals("seed $seed", now, db.read(was.id))
                for (e in now.entries) assertEquals("a number was given twice", e.id, seqs.getOrPut(now.id to e.seq) { e.id })
                assertEquals(now.entries.size, now.entries.map { it.seq }.toSet().size)
            }
            for (c in chats.values) assertEquals(emptySet<String>(), db.unused(c.uses))
            assertEquals(setOf("nobodys"), db.unused(chats.values.flatMap { it.uses }.toSet() + "nobodys"))
            assertEquals(chats.values.map { it.head }.sortedByDescending { it.updatedAt }.map { it.updatedAt }, db.heads().map { it.updatedAt })
            assertEquals(chats.values.map { it.head }.toSet(), db.heads().toSet())
            sound(db)
            val gone = chats.keys.first()
            db.delete(gone)
            assertNull(db.read(gone))
            assertEquals("0", one(db, "select count(*) from entries where chat_id = ?", gone))
            sound(db)
            db.close()
        }
    }

    @Test fun aStepWritesOnlyItself() {
        val db = db()
        val c = Made.chat(Random(1), size = 500)
        db.write(null, c)
        val before = one(db, "select max(n) from entries")
        val next = c.with(Entry("new", c.leaf, Entry.Kind.SAY, "hello there"))
        // What isn't new isn't touched, so a row changed behind its back stays so.
        db.on { SQLiteDatabase.openDatabase(db.file.path, null, 0).use { it.execSQL("update entries set model = 'mark'") } }
        db.write(c, next)
        assertEquals("500", one(db, "select count(*) from entries where model = 'mark'"))
        assertEquals("${before.toInt() + 1}", one(db, "select max(n) from entries"))
    }

    @Test fun largeOutputsStayWhole() {
        val db = db()
        val big = "line é\n".repeat(3_000_000) // 24 MB
        val c = Chat("c", "").with(Entry("x", null, Entry.Kind.TOOL, tool = ToolRun("1", "js", "{}", big, ToolRun.State.DONE)))
        db.write(null, c)
        assertEquals(c, db.read("c"))
    }

    @Test fun halfACharacterDoesNoHarm() {
        val db = db()
        db.write(null, Chat("c", "🙂".take(1)).with(Entry("x", null, Entry.Kind.SAY, "a🙂b" + "🙂".drop(1))))
        assertEquals("a🙂b?", db.read("c")!!.entries[0].text)
    }

    @Test fun oneStillGoingWhenHelmWasClosedReadsAsFailed() {
        val db = db()
        db.write(null, Chat("c", "").with(Entry("x", null, Entry.Kind.TOOL, tool = ToolRun("1", "js", "{}", state = ToolRun.State.RUNNING))))
        assertEquals(ToolRun.State.FAILED, db.read("c")!!.entries[0].tool!!.state)
    }

    @Test fun theNewestIsWhatStaysWhateverOrderItsSavedIn() {
        repeat(20) {
            val db = db()
            val store = Store(db)
            store.add(Chat("c", "").with(Entry("a", null, Entry.Kind.SAY, "")))
            val threads = List(4) { t -> thread {
                repeat(100) { n ->
                    // One streams words while the others change and save.
                    if (t == 0) store.edit("c", save = false) { c -> c.update("a") { it.copy(text = it.text + "w") } }
                    else store.edit("c", save = n % 3 == 0) { c -> c.with(Entry("$t-$n", c.leaf, Entry.Kind.SAY, "$t $n")) }
                }
            } }
            threads.forEach { it.join() }
            db.on {}
            assertEquals(301, store.chat("c")!!.entries.size)
            assertEquals("w".repeat(100), store.chat("c")!!.entry("a")!!.text)
            assertEquals(store.chat("c"), db.read("c"))
            sound(db)
            db.close()
        }
    }

    @Test fun deletedWhileItsChangedItStaysGone() {
        repeat(50) {
            val db = db()
            val store = Store(db)
            store.add(Chat("c", "")); store.save("c")
            val writing = thread { repeat(50) { n -> store.edit("c") { c -> c.with(Entry("$n", c.leaf, Entry.Kind.SAY, "x")) } } }
            store.delete("c")
            writing.join(); db.on {}
            assertNull(store.chat("c")); assertNull(db.read("c")); assertEquals(emptyList<Head>(), store.list.value)
            db.close()
        }
    }

    @Test fun aChatWithTheSameIdIsNeverWrittenOver() {
        val db = db()
        val c = Made.chat(Random(3), "c", 9)
        db.write(null, c)
        assertTrue(runCatching { db.write(null, Chat("c", "")) }.isFailure)
        assertEquals(c, db.read("c"))
    }

    @Test fun aDamagedOneIsPutAside() {
        val root = folder()
        File(root, "helm.db").writeText("this is no database, though it once was one".repeat(100))
        write(root, Made.chat(Random(1), "a"))
        val db = db(root)
        db.import {}
        assertEquals(listOf("a"), db.heads().map { it.id })
        assertEquals(1, db.aside.size); assertTrue(db.unsure)
        assertEquals(1, root.list()!!.count { it.startsWith("helm.db.damaged") && !it.endsWith("-wal") && !it.endsWith("-shm") })
    }

    // ---- bringing over the old files ----

    private fun write(root: File, c: Chat) = File(old(root), "${c.id}.json").writeText(Chats.encode(c).toString())
    private fun texts(root: File) = old(root).listFiles()!!.filter { it.extension == "json" }.associate { it.name to it.readText() }

    /** Killed at any moment, as far as its files are concerned: they're copied while it goes on. */
    @Test fun itGoesOnFromWhereverItWasKilled() {
        val chats = List(25) { Made.chat(Random(it), "c$it") }
        for (seed in 0 until 12) {
            val r = Random(seed)
            var root = folder()
            chats.forEach { write(root, it) }
            val files = texts(root)
            repeat(4) {
                val db = db(root)
                val at = r.nextInt(8)
                var n = 0
                val next = folder()
                // In its thread and so between two chats, or in the middle of one, from outside.
                fun copy() = root.copyRecursively(next, overwrite = true)
                if (r.nextBoolean()) { runCatching { db.import { if (n++ == at) { copy(); error("killed") } } }; if (n <= at) copy() }
                else { val t = thread { db.import {} }; Thread.sleep(r.nextLong(30)); crash(root, next); t.join() }
                root = next
            }
            val db = db(root)
            db.import {}
            for (c in chats) assertEquals(c, db.read(c.id))
            assertEquals(chats.size, db.heads().size)
            assertTrue(db.unread.isEmpty())
            assertEquals(files, texts(root)) // as they were
            assertEquals("a kill is no damage", emptyList<String>(), db.aside)
            sound(db)
            db.import { error("again") }
        }
    }

    /** What a kill leaves: the log as far as it got, perhaps in the middle of a page. The database file changes only when the log is folded into it, which this keeps out of. */
    private fun crash(from: File, to: File) {
        old(from).copyRecursively(old(to), overwrite = true)
        for (i in 0 until 200) {
            val main = File(from, "helm.db")
            if (!main.exists()) return
            val before = main.lastModified() to main.length()
            val wal = File(from, "helm.db-wal").takeIf { it.exists() }?.readBytes()
            val all = main.readBytes()
            if (before != main.lastModified() to main.length()) continue
            // A kill can't leave a log that's half from before it was begun anew and half from after, as reading it slowly can.
            if (wal != null && !File(from, "helm.db-wal").readBytes().copyOf(wal.size).contentEquals(wal)) continue
            File(to, "helm.db").writeBytes(all)
            if (wal != null) File(to, "helm.db-wal").writeBytes(wal.copyOf(maxOf(0, wal.size - (i * 37 + 11) % 5000)))
            return
        }
    }

    @Test fun oneThatWontParseIsKeptAndStopsNothing() {
        val root = folder()
        write(root, Made.chat(Random(1), "a")); write(root, Made.chat(Random(2), "b"))
        File(old(root), "bad.json").writeText("{\"id\":\"bad\",\"entries\":[{")
        File(old(root), "worse.json").writeText(Chats.encode(Made.chat(Random(4), "worse", 4)).toString().replace(Regex("OWNER|SAY|TOOL|THINKING|PROBLEM"), "NEW"))
        val db = db(root)
        db.import {}
        assertEquals(setOf("a", "b"), db.heads().map { it.id }.toSet())
        assertEquals(setOf("bad.json", "worse.json"), db.unread)
        age(db); db.import {}
        assertEquals(setOf("bad.json", "worse.json"), texts(root).keys)
        // The other phone's copy of it can be deleted, and then the file goes too.
        db.write(null, Chat("bad", "")); db.delete("bad")
        assertEquals(setOf("worse.json"), db.unread); assertEquals(setOf("worse.json"), texts(root).keys)
    }

    /** As many days on which Helm was started. */
    private fun age(db: ChatDb, days: Int = 15) = repeat(days) { clock(db, -DAY); db.import {} }
    private fun clock(db: ChatDb, ms: Long) = db.on { SQLiteDatabase.openDatabase(db.file.path, null, 0).use { it.execSQL("update imports set at = at + $ms") } }

    @Test fun theOldFilesGoAfterTwoWeeksOfUseAndThePicturesStay() {
        val root = folder()
        val c = Made.chat(Random(1), "a"); write(root, c)
        File(old(root), "att-x").writeText("x")
        val db = db(root)
        db.import {}; db.import {}
        age(db, 12)
        clock(db, -3000 * DAY); db.import {} // it was wrong, and is set right
        assertEquals(setOf("a.json", "att-x"), old(root).list()!!.toSet())
        clock(db, 3000 * DAY); db.import {}
        assertEquals(setOf("att-x"), old(root).list()!!.toSet())
        assertEquals(c, db.read("a"))
    }

    @Test fun oneWantedBeforeItsTurnIsBroughtOverThen() {
        val root = folder()
        val c = Made.chat(Random(1), "a", 5); write(root, c)
        val store = Store(db(root))
        assertEquals(c, store.chat("a"))
    }

    @Test fun aDeletedOneNeverComesBack() {
        val root = folder()
        val chats = List(6) { Made.chat(Random(it), "c$it") }.onEach { write(root, it) }
        val db = db(root)
        // While it's under way: one that's over, and one still to come.
        var n = 0
        runCatching { db.import { if (n++ == 2) error("stop") } }
        val over = db.heads().first().id
        val toCome = chats.first { c -> db.heads().none { it.id == c.id } }.id
        db.delete(over); db.delete(toCome)
        assertFalse(File(old(root), "$over.json").exists() || File(old(root), "$toCome.json").exists())
        db.import {}
        assertEquals(chats.map { it.id }.toSet() - over - toCome, db.heads().map { it.id }.toSet())
        // After it. Then the database is lost, and it's all brought over again.
        val later = db.heads().first().id
        db.delete(later)
        db.close()
        for (f in root.listFiles()!!) if (f.name.startsWith("helm.db")) f.delete()
        val again = db(root); again.import {}
        assertEquals(chats.map { it.id }.toSet() - over - toCome - later, again.heads().map { it.id }.toSet())
    }

    // ---- an older Helm, for a while ----

    @Test fun whatAnOlderHelmDidMeanwhileIsPutWithWhatsHere() {
        for (seed in 0 until 40) {
            val r = Random(seed)
            val root = folder()
            val a = Made.chat(r, "a", 8); write(root, a)
            var db = db(root); db.import {}
            var here = db.read("a")!!
            repeat(3) { here = here.with(Made.entry(r, here.leaf, r.nextLong(1L shl 41))) }
            db.write(db.read("a"), here)
            db.close()
            var there = a
            repeat(3) { there = there.with(Made.entry(r, there.leaf, r.nextLong(1L shl 41))) }
            write(root, there)
            val new = Made.chat(r, "z"); write(root, new)
            db = db(root); db.import {}
            assertEquals(setOf("a", "z"), db.heads().map { it.id }.toSet())
            assertEquals(new, db.read("z"))
            val now = db.read("a")!!
            fun Chat.said() = entries.map { it.copy(seq = 0) }.toSet()
            assertEquals(here.said() + there.said(), now.said())
            for (e in here.entries) assertEquals("its number changed", e.seq, now.entry(e.id)!!.seq)
            assertEquals(now.entries.size, now.entries.map { it.seq }.toSet().size)
            assertEquals(if (there.updatedAt > here.updatedAt) there.leaf else here.leaf, now.leaf)
            sound(db)
            // Nothing more to do, and later their files go like any other.
            db.import { error("again") }
            age(db, 13); assertEquals(setOf("a.json", "z.json"), texts(root).keys)
            age(db, 1); assertEquals(emptySet<String>(), texts(root).keys)
            db.close()
        }
    }

    @Test fun oneThatCouldntBeReadOnceIsTriedAgain() {
        val root = folder()
        val c = Made.chat(Random(1), "a"); write(root, c)
        val f = File(old(root), "a.json"); f.setReadable(false)
        assumeFalse(f.canRead())
        var db = db(root); db.import {}
        assertEquals(setOf("a.json"), db.unread); assertTrue(db.unsure)
        db.close(); f.setReadable(true)
        db = db(root); db.import {}
        assertEquals(emptySet<String>(), db.unread); assertFalse(db.unsure)
        assertEquals(c, db.read("a"))
    }

    // ---- damage ----

    /** Writes over whole pages of the database, those that have [what] in them. */
    private fun damage(f: File, what: String): Int {
        SQLiteDatabase.openDatabase(f.path, null, 0).use { d -> d.rawQuery("pragma wal_checkpoint(truncate)", null).use { it.moveToFirst() } }
        var n = 0
        RandomAccessFile(f, "rw").use { r ->
            val page = ByteArray(4096)
            for (i in 1 until r.length() / 4096) {
                r.seek(i * 4096); r.readFully(page)
                if (what.toByteArray().toList() !in page.toList().windowed(what.length)) continue
                r.seek(i * 4096); r.write(ByteArray(4096) { (it * 31 + 7).toByte() }); n++
            }
        }
        return n
    }

    private fun words(id: String) = (0 until 60).fold(Chat(id, "about $id", updatedAt = 5)) { c, i -> c.with(Entry("$i", c.leaf, Entry.Kind.OWNER, "$id-words ".repeat(300), at = i.toLong())) }

    @Test fun oneUnreadableChatLeavesTheRest() {
        val root = folder()
        val chats = listOf("aaaa", "bbbb", "cccc").map(::words)
        var db = db(root); chats.forEach { db.write(null, it) }; db.close()
        SQLiteDatabase.openDatabase(File(root, "helm.db").path, null, 0).use { it.execSQL("update entries set kind = 'NEWS' where chat_id = 'bbbb' and seq = 9") } // from a newer Helm
        db = db(root); db.import {}
        val store = Store(db); store.found { db.heads() }
        assertEquals(3, store.list.value!!.size)
        assertNull(store.chat("bbbb")); assertNull(db.skeleton("bbbb"))
        assertEquals(setOf("bbbb"), db.lost.value); assertTrue(db.unsure)
        assertEquals(chats[0], store.chat("aaaa"))
        // Nothing takes its place: not a message, nor what the other phone has of it.
        store.add(Chat("bbbb", "")); store.edit("bbbb") { it.copy(title = "x") }
        assertEquals("about bbbb", one(db, "select title from chats where id = 'bbbb'"))
        store.edit("aaaa") { it.with(Entry("new", it.leaf, Entry.Kind.SAY, "more")) }; db.on {}
        assertEquals(61, db.read("aaaa")!!.entries.size); assertNull(store.problem.value)
        store.delete("bbbb"); db.on {}
    }

    /** What can't be read stays in the damaged file, all else goes on in a new one, and what's saved then is there. */
    @Test fun aWriteThatMeetsDamageGetsANewDatabase() {
        val root = folder()
        val chats = listOf("aaaa", "bbbb", "cccc").map(::words)
        write(root, chats[2]) // its old file is still there
        var db = db(root); db.import {}; chats.take(2).forEach { db.write(null, it) }
        Store(db).run { chat("aaaa"); printed("aaaa", "3", "all of it") }; db.on {}; db.close()
        // The words' index, which every save goes through, and two chats.
        val f = File(root, "helm.db")
        assertTrue(damage(f, "bbbb-words") > 0); assertTrue(damage(f, "cccc-words") > 0)
        val roots = SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.OPEN_READONLY).use { d -> d.rawQuery("select rootpage from sqlite_master where name in ('entries_fts_segdir', 'entries_fts_docsize')", null).use { c -> List(c.count) { c.moveToNext(); c.getLong(0) } } }
        RandomAccessFile(f, "rw").use { r -> for (p in roots) { r.seek((p - 1) * 4096); r.write(ByteArray(4096) { 0x5a }) } }
        db = db(root)
        val store = Store(db); store.found { db.heads() }
        store.edit("aaaa") { it.with(Entry("new", it.leaf, Entry.Kind.SAY, "more")) }; db.on {}
        assertNull(store.problem.value)
        assertEquals("new", db.read("aaaa")!!.leaf)
        assertEquals("all of it", one(db, "select printed from entries where chat_id = 'aaaa' and id = '3'"))
        assertEquals(1, db.aside.count { !it.endsWith("-wal") && !it.endsWith("-shm") })
        sound(db)
        val now = db.read("aaaa"); db.close()
        db = db(root); db.import {}
        assertEquals(now, db.read("aaaa")); assertEquals(chats[2].path.map { it.copy(seq = 0) }, db.read("cccc")!!.path.map { it.copy(seq = 0) })
        assertTrue(db.read("bbbb")!!.path.single().standsIn)
        assertTrue(db.unsure)
    }

    @Test fun withoutTheListWhatWasSaidIsStillThere() {
        val root = folder()
        val chats = listOf("aaaa", "bbbb", "cccc").map(::words)
        var db = db(root); chats.forEach { db.write(null, it) }; db.close()
        assertEquals(1, damage(File(root, "helm.db"), "about bbbb"))
        db = db(root)
        assertEquals(setOf("aaaa", "bbbb", "cccc"), db.heads().map { it.id }.toSet())
        for (c in chats) assertEquals(c.path, db.read(c.id)!!.path)
    }

    @Test fun replacingADamagedOneCanBeCutShortAnywhere() {
        // As it stood when the mended one was whole, with 0 to 3 of the old one's files put aside.
        for (n in 0..3) {
            val root = folder()
            val mended = folder().let { r -> db(r).let { it.write(null, words("aaaa")); it.close() }; File(r, "helm.db") }.copyTo(File(root, "helm.db.mended"))
            val stamp = mended.lastModified()
            for ((i, end) in listOf("", "-wal", "-shm").withIndex()) File(root, if (i < n) "helm.db.damaged-$stamp$end" else "helm.db$end").writeText("damaged$end")
            val db = db(root)
            assertEquals(words("aaaa"), db.read("aaaa"))
            assertEquals("damaged-wal", File(root, "helm.db.damaged-$stamp-wal").readText())
            assertEquals(3, db.aside.size)
        }
    }

    // ---- those open ----

    @Test fun onlyAFewStayOpen() {
        val db = db().apply { import {} }
        val store = Store(db)
        store.shown = setOf("shown", "worker")
        store.shown.forEach { store.add(Chat(it, "")); store.save(it) }
        store.add(Chat("works", "")); store.begin(Run("works", 0, "")); store.save("works")
        repeat(300) { store.add(Chat("c$it", "$it")); store.save("c$it") }
        db.on {}
        assertTrue("${store.open.value.size}", store.open.value.size <= 11)
        assertTrue(store.open.value.keys.containsAll(listOf("shown", "worker", "works", "c299")))
        assertEquals(303, store.list.value!!.size)
        // Let go again and again while they're changed, nothing goes missing.
        val threads = List(4) { t -> thread { repeat(200) { n -> store.edit("c${(n * 7 + t) % 40}") { c -> c.with(Entry("$t-$n", c.leaf, Entry.Kind.SAY, "x")) } } } }
        threads.forEach { it.join() }; db.on {}
        assertEquals(800, (0 until 40).sumOf { db.read("c$it")!!.entries.size })
    }

    @Test fun theNoticeGoesOnceItsSaved() {
        val db = db().apply { import {} }
        val store = Store(db)
        store.add(Chat("a", "")); store.save("a"); db.on {}
        outside(db, "create trigger full before insert on entries begin select raise(abort, 'full'); end")
        store.edit("a") { it.with(Entry("x", null, Entry.Kind.SAY, "x")) }; db.on {}
        assertTrue("full" in store.problem.value!!)
        outside(db, "drop trigger full")
        val end = System.currentTimeMillis() + 20_000
        while (store.problem.value != null && System.currentTimeMillis() < end) Thread.sleep(50) // by itself
        assertNull(store.problem.value)
        assertEquals("x", db.read("a")!!.leaf)
    }

    private fun outside(db: ChatDb, sql: String) = db.on { SQLiteDatabase.openDatabase(db.file.path, null, 0).use { it.execSQL(sql) } }

    @Test fun allThatWasPrintedStaysWhateverHappensToTheEntry() {
        val db = db().apply { import {} }
        val c = Chat("c", "").with(Entry("x", null, Entry.Kind.TOOL, tool = ToolRun("1", "js", "{}", state = ToolRun.State.RUNNING)))
        val store = Store(db); store.add(c); store.save("c")
        store.printed("c", "x", "all of it")
        store.edit("c") { c -> c.update("x") { it.copy(tool = it.tool!!.copy(output = "ends", state = ToolRun.State.DONE)) } }
        val b = store.chat("c")!!.branch("x"); store.branch("c", b); db.on {}
        for (id in listOf("c", b.id)) assertEquals("all of it", one(db, "select printed from entries where chat_id = ?", id))
        assertEquals("ends", db.read("c")!!.entries[0].tool!!.output)
        sound(db)
    }

    // ---- what the other phone gets ----

    @Test fun whatsSharedIsTheSameFromDisk() {
        for (seed in 0 until 100) {
            val db = db()
            var c = Made.chat(Random(seed), size = if (seed % 10 == 0) 450 else 20).let { m -> if (seed % 3 > 0) m else m.copy(entries = m.entries.map { if (it.kind == Entry.Kind.COMPACTION) it.copy(kind = Entry.Kind.SAY) else it }) }
            db.write(null, c)
            repeat(5) { val was = c; c = Made.change(Random(seed * 10 + it), c); db.write(was, c) }
            assertEquals(Sync.shared(c), Sync.shared(db.skeleton(c.id)!!))
            if (c.entries.none { it.kind == Entry.Kind.COMPACTION }) {
                // Older phones may send orphaned thoughts. Compare the legacy format after
                // repeatedly removing thoughts with no child left in the shared window.
                var kept = c.entries.takeLast(400)
                while (true) {
                    val parents = kept.map { it.parent }.toSet()
                    val next = kept.filter { it.kind != Entry.Kind.THINKING || it.id in parents }
                    if (next.size == kept.size) break
                    kept = next
                }
                assertEquals(Before.shared(c.copy(entries = kept)), Sync.shared(db.skeleton(c.id)!!))
            }
            db.close()
        }
    }
}

private const val DAY = 24 * 3600_000L

/** What a Helm from before the database sends, copied from it. The owner's other phone may still be one. */
private object Before {
    fun shared(c: Chat): String = JSONObject().put("title", c.title).put("updatedAt", c.updatedAt).put("leaf", c.leaf ?: "")
        .put(
            "entries",
            JSONArray().apply {
                for (e in c.entries.takeLast(400)) if (e.kind != Entry.Kind.THINKING || c.entries.any { it.parent == e.id }) {
                    put(encode(e.copy(text = if (e.kind == Entry.Kind.THINKING) "" else e.text, carry = null, seen = "", tool = e.tool?.copy(output = "", pictures = emptyList()))))
                }
            },
        ).toString()

    private fun encode(e: Entry): JSONObject = JSONObject()
        .put("id", e.id).put("parent", e.parent ?: "").put("kind", e.kind.name).put("text", e.text).put("turn", e.turn)
        .put("model", e.model).put("at", e.at).put("seen", e.seen).put("carry", e.carry ?: "")
        .apply {
            if (e.files.isNotEmpty()) put("files", JSONArray().apply { for (f in e.files) put(f.encode()) })
            e.tool?.let {
                val stopped = it.state == ToolRun.State.STOPPED
                put(
                    "tool",
                    JSONObject().put("callId", it.callId).put("name", it.name).put("args", it.args)
                        .put("output", it.output.take(20_000)).put("pictures", JSONArray(it.pictures))
                        .put("state", (if (stopped) ToolRun.State.DONE else it.state).name).apply { if (stopped) put("stopped", true) },
                )
            }
        }
}
