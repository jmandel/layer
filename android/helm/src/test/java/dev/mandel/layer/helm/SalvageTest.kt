package dev.mandel.layer.helm

import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.random.Random

/** What's left of the chats when their database is damaged. */
@RunWith(RobolectricTestRunner::class)
class SalvageTest {
    private val roots = ArrayList<File>()
    private val open = ArrayList<Helm>()

    @After fun done() { open.forEach { it.close() }; roots.forEach { it.deleteRecursively() } }

    private fun folder() = Files.createTempDirectory("salvage").toFile().also { roots += it }

    /** Helm's start, as Agent does it, on the files in [root]. */
    private inner class Helm(val root: File, begin: Boolean = true) {
        val chats = Chats(object : ContextWrapper(null) { override fun getFilesDir(): File = root })
        val db = chats.db
        val store = Store(db)
        private val scope = CoroutineScope(Dispatchers.Default)
        val drafts = Drafts(File(root, "drafts.json"), scope, { !db.unsure && store.absent(it) }, {})
        val listed get() = store.list.value!!.map { it.id }.toSet()

        init { open += this; if (begin) start() }

        fun start() {
            store.found { db.heads() }
            db.import { h -> store.found { listOf(h) } }
            store.found { db.heads() }
            chats.sweep(emptySet())
            if (db.aside.isNotEmpty()) drafts.rescue(store::absent)
            drafts.prune()
            drafts.save()
        }

        fun say(id: String, entry: String = "new") { store.edit(id) { it.with(Entry(entry, it.leaf, Entry.Kind.SAY, "more")) }; db.on {} }
        fun close() { scope.cancel(); runCatching { db.close() } }
        fun again(): Helm { close(); return Helm(root) }
    }

    private fun <T> raw(root: File, f: SQLiteDatabase.() -> T): T = SQLiteDatabase.openDatabase(File(root, "helm.db").path, null, 0) { }.use(f)
    private fun SQLiteDatabase.strings(sql: String, vararg a: String) = rawQuery(sql, a).use { c -> List(c.count) { c.moveToNext(); c.getString(0) } }
    private fun garbage(root: File, page: Long) = RandomAccessFile(File(root, "helm.db"), "rw").use { it.seek((page - 1) * 4096); it.write(ByteArray(4096) { 0x5a }) }

    /** Writes over the first page of each of these tables and indexes. */
    private fun damage(root: File, vararg names: String) {
        val pages = raw(root) { strings("pragma wal_checkpoint(truncate)"); names.map { strings("select rootpage from sqlite_master where name = ?", it).single().toLong() } }
        pages.forEach { garbage(root, it) }
    }

    /** Writes over the page that has [words] in it. */
    private fun damageAt(root: File, words: String) {
        raw(root) { strings("pragma wal_checkpoint(truncate)") }
        garbage(root, String(File(root, "helm.db").readBytes(), Charsets.ISO_8859_1).indexOf(words).also { assertTrue(it > 0) } / 4096 + 1L)
    }

    private fun words(id: String, n: Int = 60) = (0 until n).fold(Chat(id, "about $id", updatedAt = 5, off = setOf(Tools.Group.MEMORY))) { c, i -> c.with(Entry("$id$i", c.leaf, Entry.Kind.OWNER, "$id-words-$i. ".repeat(100), at = 10L + i)) }
    private fun file(root: File, c: Chat) = File(root, "chats2/${c.id}.json").apply { parentFile!!.mkdirs(); writeText(Chats.encode(c).toString()) }
    private fun kept(root: File) = root.list()!!.count { it.startsWith("helm.db.damaged") && !it.endsWith("-wal") && !it.endsWith("-shm") }
    private fun with(vararg c: Chat) = folder().also { r -> Helm(r).run { c.forEach { db.write(null, it) }; close() } }

    // ---- the old files ----

    @Test fun aDamagedRecordOfTheOldFilesCostsNoChat() {
        for (files in listOf(false, true)) for (part in listOf("imports", "sqlite_autoindex_imports_1")) {
            val root = folder()
            val three = listOf("aaaa", "bbbb", "cccc").map { words(it) }
            if (files) three.forEach { file(root, it) }
            var h = Helm(root); if (!files) three.forEach { h.db.write(null, it) }; h.say("bbbb"); h.close()
            damage(root, part)
            h = Helm(root)
            assertEquals(setOf("aaaa", "bbbb", "cccc"), h.listed)
            h.say("aaaa"); h = h.again()
            assertEquals(three.map { it.entries.size + if (it.id == "cccc") 0 else 1 }, three.map { h.store.chat(it.id)!!.entries.size })
            h.db.close()
        }
    }

    @Test fun whatWasDroppedOrDeletedDoesntComeBackWithANewDatabase() {
        val root = folder()
        val a = words("aaaa"); val c = words("cccc")
        file(root, a); val deleted = file(root, c)
        var h = Helm(root)
        h.store.edit("aaaa") { it.copy(entries = it.entries.dropLast(5), leaf = "aaaa54") }; h.db.on {}
        // One whose file can't go.
        deleted.parentFile!!.setWritable(false); assumeTrue(!deleted.delete())
        h.store.delete("cccc"); h.db.on {}
        deleted.parentFile!!.setWritable(true); assertTrue(deleted.exists())
        h.close()
        damage(root, "entries_fts_docsize")
        h = Helm(root); h.say("aaaa"); assertEquals(1, kept(root))
        h = h.again()
        assertEquals(setOf("aaaa"), h.listed)
        assertEquals(a.entries.dropLast(5).map { it.id } + "new", h.store.chat("aaaa")!!.path.map { it.id })
    }

    /** Every way in, not only those that write. */
    @Test fun damageIsMetTheSameWayEverywhere() {
        val ways = listOf<Pair<String, (Helm) -> Unit>>(
            "imports" to { it.start() }, "uses" to { it.db.delete("cccc") }, "uses_file" to { it.db.unused(setOf("x")) }, "chats" to { it.db.heads() }, "sqlite_autoindex_chats_1" to { it.db.heads(); it.store.chat("aaaa") },
            "entries_id sqlite_autoindex_entries_1" to { it.db.listing() }, "entries_id sqlite_autoindex_entries_1" to { it.db.only("aaaa", File(it.root, "one.db")) }, "sqlite_autoindex_entries_1" to { it.store.chat("aaaa") }, "entries" to { it.db.skeleton("aaaa") },
        )
        for ((part, way) in ways) {
            val root = with(words("aaaa"), words("bbbb"), words("cccc").with(Entry("f", null, Entry.Kind.OWNER, files = listOf(Attached("f", "f", "text/plain", 1)))))
            damage(root, *part.split(' ').toTypedArray())
            val h = Helm(root, begin = false)
            way(h)
            assertTrue(part, h.db.aside.isNotEmpty())
            if (part == "chats" || part == "entries") continue // all of it is lost
            assertEquals(part, words("aaaa").path, h.db.read("aaaa")!!.path)
            assertEquals(part, setOf("aaaa", "bbbb"), h.db.heads().map { it.id }.toSet() - "cccc")
            h.close()
        }
    }

    // ---- those open ----

    @Test fun oneOpenedBeforeTheListIsInIt() {
        val root = with(words("aaaa"), words("bbbb"))
        File(root, "drafts.json").writeText("""{"aaaa":{"text":"half-written","files":[]},"nochat":{"text":"x","files":[]}}""")
        var h = Helm(root, begin = false)
        h.store.chat("aaaa")
        h.start()
        assertEquals(setOf("aaaa", "bbbb"), h.listed)
        assertEquals("half-written", h.drafts["aaaa"].text); assertEquals("", h.drafts["nochat"].text)
        // Nor is it dropped for want of a line in the list.
        h.store.list.value = emptyList(); h.drafts.prune()
        assertEquals("half-written", h.drafts["aaaa"].text)
        h.store.delete("aaaa"); h.db.on {}; h.drafts.prune()
        assertEquals("", h.drafts["aaaa"].text)
    }

    /** It's whole in memory, and so it is on disk again. */
    @Test fun oneThatsOpenLosesNothing() {
        val root = with(words("aaaa", 200), words("bbbb"))
        val h = Helm(root); val a = h.store.chat("aaaa")!!; h.store.chat("bbbb")
        damageAt(root, "aaaa-words-100. aaaa"); damage(root, "entries_fts_docsize")
        h.db.on { }
        // As another connection would leave it: what's cached is let go.
        raw(root) { runCatching { execSQL("pragma user_version = 1") } }
        h.say("bbbb"); h.db.on {}; h.db.on {}
        assertNull(h.store.problem.value); assertEquals(1, kept(root))
        val now = h.again()
        assertEquals(a.path, now.db.read("aaaa")!!.path)
        assertEquals("new", now.db.read("bbbb")!!.leaf)
    }

    // ---- one page ----

    @Test fun aBadPageCostsOnlyWhatWasOnIt() {
        for (file in listOf(false, true)) {
            val root = folder(); val a = words("aaaa", 400)
            if (file) file(root, a)
            var h = Helm(root); if (!file) h.db.write(null, a); h.say("aaaa"); h.close()
            damageAt(root, "aaaa-words-200. aaaa")
            h = Helm(root)
            val now = h.store.chat("aaaa")!!
            val there = now.entries.filter { !it.standsIn }
            assertTrue("${there.size}", there.size in 390..400)
            assertEquals("what's kept is reached from the end, in order", there.map { it.id }, now.path.filter { !it.standsIn }.map { it.id })
            assertEquals(1, now.path.count { it.standsIn })
            assertEquals(there.map { it.seq }, there.map { e -> if (e.id == "new") 401 else a.entry(e.id)!!.seq })
            assertEquals(emptySet<String>(), h.db.lost.value)
            // It goes on from there, and the old file has the rest.
            h.say("aaaa", "newer"); h = h.again()
            val then = h.store.chat("aaaa")!!
            assertEquals("newer", then.leaf)
            if (file) { assertEquals(a.path.map { it.id } + "new" + "newer", then.path.map { it.id }); assertEquals(a.path.map { it.text }, then.path.dropLast(2).map { it.text }) }
            else assertEquals(now.path.map { it.id } + "newer", then.path.map { it.id })
            assertEquals(then.entries.size, then.entries.map { it.seq }.toSet().size)
            h.close()
        }
    }

    @Test fun whatsMissingAtTheEndIsSaidToo() {
        for (last in listOf(true, false)) {
            val end = if (last) words("aaaa", 41) else words("aaaa", 41).copy(leaf = "aaaa3") // or on another branch
            val root = with(end, words("bbbb"))
            damageAt(root, "aaaa-words-40. aaaa")
            val now = Helm(root).store.chat("aaaa")!!
            assertEquals(1, now.path.count { it.standsIn })
            assertTrue(now.path.last().standsIn && "aaaa3" in now.path.map { it.id })
        }
    }

    @Test fun theOtherPhonesCopyFillsAGapAndIsntReplacedByOne() {
        val a = words("aaaa", 5)
        val here = a.copy(entries = a.entries.filter { it.id != "aaaa2" }).joined()
        assertEquals(listOf("aaaa0", "aaaa1", "aaaa2", "aaaa3", "aaaa4"), here.path.map { it.id }); assertTrue(here.entry("aaaa2")!!.standsIn)
        val there = org.json.JSONObject(Sync.shared(a))
        val now = Sync.merge(here, there)
        assertEquals(a.path.map { it.text }, now.path.map { it.text })
        assertEquals(now, Sync.merge(now, there))
        assertEquals(here, Sync.merge(here, org.json.JSONObject(Sync.shared(here))))
        assertEquals(a, Sync.merge(a, org.json.JSONObject(Sync.shared(here))))
    }

    // ---- what isn't damage ----

    @Test fun whatMayPassIsNoReasonToLoseAnything() {
        val a = words("aaaa"); val b = words("bbbb")
        val root = with(a, b)
        // Reading any entry fails, but not for damage.
        raw(root) { execSQL("alter table entries rename to put_by"); execSQL("create view entries as select * from put_by where abs(-9223372036854775807 - n / n)") }
        damage(root, "entries_fts_docsize", "sqlite_autoindex_chats_1")
        val h = Helm(root, begin = false)
        val e = runCatching { h.db.heads(); h.db.write(a, a.copy(title = "x")) }.exceptionOrNull()
        assertNotNull(e); assertEquals(0, kept(root)); assertFalse(File(root, "helm.db.new").exists())
        h.close()
        raw(root) { execSQL("drop view entries"); execSQL("alter table put_by rename to entries") }
        val now = Helm(root)
        now.say("aaaa"); now.db.on {}
        assertEquals(1, kept(root)); assertEquals(a.path, now.db.read("aaaa")!!.path.dropLast(1)); assertEquals(b.path, now.db.read("bbbb")!!.path)
    }

    /** Whatever a row has in it, it costs nothing but itself. */
    @Test fun aRowThatMakesNoSenseHoldsUpNothing() {
        for (what in listOf("title = x'ff'", "summary = x'ff'", "leaf = x'00'", "model = x'00'", "tools_off = x'00'", "tools_off = 'nonsense'", "updated_at = x'00'", "seqs = x'00'", "id = x'00'")) {
            val root = with(words("aaaa"), words("bbbb"), words("cccc").copy(spent = 7), words("none", 0)).also { file(it, words("dddd")) }
            Helm(root).close()
            raw(root) {
                execSQL("update chats set $what where id = 'cccc'"); if (!what.startsWith("id")) execSQL("update chats set $what where id = 'none'")
                execSQL("update imports set file = x'00', size = x'00', days = 20")
            }
            var h = Helm(root); if (!what.startsWith("id")) assertEquals(what, setOf("aaaa", "bbbb", "cccc", "dddd", "none"), h.listed); h.db.listing(); h.close()
            raw(root) { for (c in listOf("id", "chat_id", "seq", "place", "at", "text", "parent", "kind")) execSQL("update entries set $c = x'c3' where chat_id = 'bbbb' and id = 'bbbb${c.length * 6}'") }
            damage(root, "entries_fts_docsize")
            h = Helm(root); h.say("aaaa")
            assertNull(what, h.store.problem.value); assertEquals(what, 1, kept(root))
            h = h.again()
            val c = h.store.chat("cccc")!!
            assertEquals(what, words("cccc").path, c.path); assertEquals(what, setOf(Tools.Group.MEMORY), c.off)
            assertEquals(what, setOf(Tools.Group.MEMORY), h.store.chat("none")?.off ?: c.off)
            if (!what.startsWith("id")) assertEquals(what, 7L, c.spent)
            if (what.startsWith("leaf")) assertEquals("about cccc", c.title)
            assertEquals(what, words("aaaa").path, h.store.chat("aaaa")!!.path.dropLast(1))
            val b = h.store.chat("bbbb")!!
            assertTrue("$what ${b.entries.count { !it.standsIn }}", b.entries.count { !it.standsIn } >= 57 && b.path.any { it.standsIn })
            h.close()
        }
    }

    /** A page's header goes to the log before the page. Killed between them, and with the log begun anew, what follows is from before. */
    @Test fun aKillInTheMiddleOfAPageIsNoDamage() {
        val h = Helm(folder())
        repeat(6) { h.db.write(null, words("a$it", 5)) }
        h.db.on { raw(h.root) { strings("pragma wal_checkpoint(restart)") } }
        h.db.write(null, words("c", 1))
        val root = copy(h.root, folder()); File(root, "helm.db.made").createNewFile()
        val log = File(root, "helm.db-wal"); val b = log.readBytes()
        fun at(i: Int) = 32 + i * (24 + 4096)
        fun ours(i: Int) = at(i + 1) <= b.size && b.copyOfRange(at(i) + 8, at(i) + 16).contentEquals(b.copyOfRange(16, 24))
        val n = generateSequence(0) { it + 1 }.first { !ours(it) }
        assertTrue(n > 2 && at(n + 1) < b.size)
        assertFalse(cutShort(log))
        b.copyInto(b, at(n), at(n - 1), at(n - 1) + 24); log.writeBytes(b)
        assertFalse(cutShort(log))
        val now = Helm(root); assertEquals(emptyList<String>(), now.db.aside)
        assertFalse(now.db.unsure); assertEquals(7, now.listed.size); now.close()
        // But with a whole change after it, it is.
        b[at(0) + 100] = (b[at(0) + 100] + 1).toByte(); log.writeBytes(b)
        assertTrue(cutShort(log))
    }

    @Test fun oneThatsEmptyOrGoneIsntNew() {
        for (how in 0..2) {
            val root = with(words("aaaa"))
            val picture = File(root, "chats2/att-f").apply { parentFile!!.mkdirs(); writeText("x"); setLastModified(1) }
            File(root, "drafts.json").writeText("""{"aaaa":{"text":"half-written","files":[]}}""")
            val f = File(root, "helm.db")
            when (how) {
                0 -> f.writeBytes(ByteArray(0))
                1 -> f.delete()
                2 -> { f.delete(); SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.CREATE_IF_NECESSARY).use { it.execSQL("create table t(a)"); it.execSQL("drop table t") } } // its log was lost
            }
            File(root, "helm.db-wal").writeText("maybe something")
            if (how == 2) File(root, "helm.db-wal").delete()
            var h = Helm(root)
            repeat(2) {
                assertTrue(h.db.unsure); assertEquals(1, kept(root)); assertTrue(picture.exists())
                assertEquals("half-written", h.drafts[null].text)
                h = h.again()
            }
            if (how < 2) assertTrue(root.listFiles()!!.any { it.name.endsWith("-wal") && it.readText() == "maybe something" })
            h.close()
        }
    }

    // ---- memory ----

    @Test fun memoryNeverComesOnByItself() {
        val a = words("aaaa"); var root = with(a, words("bbbb"))
        damage(root, "chats")
        assertEquals(setOf(Tools.Group.MEMORY), Helm(root).store.chat("aaaa")!!.off)
        // Turned off here, and then a newer file from an older Helm.
        root = folder(); file(root, a.copy(off = emptySet()))
        val h = Helm(root); h.store.edit("aaaa") { it.copy(off = setOf(Tools.Group.MEMORY)) }; h.db.on {}; h.close()
        file(root, a.copy(off = setOf(Tools.Group.PHONE), updatedAt = 999))
        assertEquals(setOf(Tools.Group.MEMORY, Tools.Group.PHONE), Helm(root).store.chat("aaaa")!!.off)
        // All of it lost, and only the old file left.
        root = folder(); file(root, a.copy(off = emptySet()))
        Helm(root).run { store.edit("aaaa") { it.copy(off = setOf(Tools.Group.MEMORY)) }; db.on {}; close() }
        File(root, "helm.db").writeText("no database".repeat(1000)); File(root, "helm.db-wal").delete()
        assertEquals(setOf(Tools.Group.MEMORY), Helm(root).store.chat("aaaa")!!.off)
    }

    // ---- what no test noticed ----

    @Test fun nothingIsDeletedUntilTheOldFilesAreOver() {
        val h = Helm(folder(), begin = false)
        assertTrue(h.db.unsure); assertEquals(emptySet<String>(), h.db.unused(setOf("f")))
        h.start()
        assertFalse(h.db.unsure); assertEquals(setOf("f"), h.db.unused(setOf("f")))
    }

    @Test fun anOldFileThatChangedAndCantBeReadIsKept() {
        val root = folder(); val f = file(root, words("aaaa"))
        val h = Helm(root)
        f.writeText("half a ch")
        val now = h.again()
        repeat(16) { raw(root) { execSQL("update imports set at = at - ${24 * 3600_000L}") }; now.db.import {} }
        assertEquals("half a ch", f.readText())
    }

    @Test fun whatWasPrintedIsKeptThoughSavingFailsAtFirst() {
        val root = folder(); val h = Helm(root)
        val run = Entry("t", null, Entry.Kind.TOOL, tool = ToolRun("c", "js", "{}", "ends", ToolRun.State.DONE))
        h.store.add(Chat("aaaa", "")); h.store.save("aaaa"); h.db.on {}
        h.db.on { raw(root) { execSQL("create trigger full before insert on entries begin select raise(abort, 'full'); end") } }
        h.store.edit("aaaa") { it.with(run) }; h.store.printed("aaaa", "t", "all of it")
        h.store.branch("aaaa", h.store.chat("aaaa")!!.branch("t")); h.db.on {}
        assertNotNull(h.store.problem.value)
        h.db.on { raw(root) { execSQL("drop trigger full") } }
        for (id in h.listed) h.store.save(id)
        h.db.on {}
        assertEquals(listOf("all of it", "all of it"), raw(root) { strings("select printed from entries") })
    }

    // ---- anywhere at all ----

    /** The rows of entries that can be read in the database at [f], by table or by index, whatever else is wrong with it. */
    private fun readable(f: File, ns: List<Triple<Long, String, Int>>, ids: Map<Long, String>): Map<Pair<String, Int>, String> {
        val got = HashMap<Pair<String, Int>, String>()
        val d = try { SQLiteDatabase.openDatabase(f.path, null, 0) { } } catch (e: SQLiteException) { return got }
        d.use {
            for ((n, chat, seq) in ns) {
                val ways = listOf("not indexed where n = $n" to emptyArray(), "indexed by sqlite_autoindex_entries_1 where chat_id = ? and seq = $seq" to arrayOf(chat), "indexed by entries_id where chat_id = ? and id = ?" to arrayOf(chat, ids[n]!!))
                for ((w, a) in ways) try {
                    val r = d.rawQuery("select chat_id, seq, $ROW from entries $w and typeof(seq) = 'integer' and typeof(chat_id) = 'text'", a).use { c -> if (c.moveToFirst()) (c.getString(0) to c.getInt(1)) to c.getString(2) else null } ?: continue
                    if (d.legible(n)) got[r.first] = r.second
                    break
                } catch (e: SQLiteException) { /* not this way */ }
            }
        }
        return got
    }

    private fun rows(f: File) = SQLiteDatabase.openDatabase(f.path, null, 0) { }.use { d -> d.rawQuery("select cast(chat_id as text), cast(seq as integer), $ROW from entries", null).use { c -> List(c.count) { c.moveToNext(); (c.getString(0) to c.getInt(1)) to c.getString(2) }.toMap() } }

    private fun copy(from: File, to: File, name: String = "helm.db") = to.also { for (end in listOf("", "-wal")) File(from, name + end).let { if (it.exists()) it.copyTo(File(to, "helm.db$end"), overwrite = true) } }

    @Test fun everyRowThatCanBeReadIsKept() {
        val seeds = System.getenv("HELM_SEEDS")?.toInt() ?: 60
        var mends = 0; var gone = 0; var all = 0
        for (t in 0 until (seeds + 19) / 20) {
            // One of a few databases, part of it still in the log.
            val r = Random(t)
            val whole = folder()
            val chats = List(3 + r.nextInt(8)) { Made.chat(r, "chat$it", r.nextInt(if (it == 0) 300 else 25)) }.map { c -> c.copy(entries = c.entries.map { e -> if (r.nextInt(12) == 0) e.copy(text = "long ${r.nextInt()} ".repeat(r.nextInt(3000))) else e }) }
            val h = Helm(whole)
            chats.forEachIndexed { i, c -> h.db.write(null, c); if (i == chats.size / 2) raw(whole) { strings("pragma wal_checkpoint(truncate)") } }
            // The last change of all may be lost without a word, like one cut off by a kill. So it's none that matters.
            repeat(6) { n -> h.db.on { raw(whole) { execSQL("update chats set tokens_out = ${10 + n}") } } }
            val here = copy(whole, folder())
            h.close()
            val ids = HashMap<Long, String>()
            val ns = raw(whole) { rawQuery("select n, chat_id, seq, id from entries", null).use { c -> List(c.count) { c.moveToNext(); ids[c.getLong(0)] = c.getString(3); Triple(c.getLong(0), c.getString(1), c.getInt(2)) } } }
            for (seed in t * 20 until minOf(seeds, t * 20 + 20)) {
                val s = Random(seed)
                val root = copy(here, folder())
                File(root, "helm.db.made").createNewFile()
                val done = ArrayList<String>()
                // Odd values in some rows. The log is folded in by that.
                val odd = seed % 2 == 1
                if (odd) raw(root) {
                    execSQL("insert into imports values('a.json', 1, 1, 20, 0), ('b.json', 1, 1, 20, 0)")
                    repeat(1 + s.nextInt(4)) {
                        val (table, names) = COLUMNS.entries.random(s)
                        val sql = "update $table set ${names.random(s)} = ${listOf("x'ff00'", "x''", "'zz'", "7", "null", "1.5").random(s)} where rowid = (select rowid from $table order by rowid limit 1 offset ${s.nextInt(200)} % (select count(*) from $table))"
                        if (runCatching { execSQL(sql) }.isSuccess) done += sql
                    }
                }
                repeat(1 + s.nextInt(6)) {
                    val f = File(root, if (!odd && s.nextInt(4) == 0) "helm.db-wal" else "helm.db")
                    val bad = when (s.nextInt(3)) { 0 -> ByteArray(4096); 1 -> s.nextBytes(4096); else -> ByteArray(4096) { -1 } }
                    // The first says that it's a database at all.
                    RandomAccessFile(f, "rw").use { it.seek((if (f.name == "helm.db") 1 + s.nextInt((it.length() / 4096).toInt() - 1) else s.nextInt((it.length() / 4096).toInt())) * 4096L); done += f.name + it.filePointer / 4096 + "/" + it.length() / 4096 + ":" + bad[0]; it.write(bad) }
                }
                val then = readable(File(copy(root, folder()), "helm.db"), ns, ids)
                val files = chats.flatMap { it.uses }.toSet().map { u -> File(root, if (u.startsWith("att-")) "chats2/$u" else "chats2/$u.full.webp").apply { parentFile!!.mkdirs(); writeText("x"); setLastModified(1) } }
                fun look(h: Helm) = h.listed.sorted().associateWith { id -> h.store.chat(id) }
                var helm = Helm(root)
                look(helm); helm.db.on {}
                val now = look(helm); helm.db.on {}
                // With an odd row its chat isn't read, so damage in the rest of it isn't met yet.
                fun rows() = if (odd && kept(root) == 0) readable(File(copy(root, folder()), "helm.db"), ns, ids) else rows(File(root, "helm.db"))
                val rows = rows()
                for ((k, v) in then) assertEquals("seed $seed: $k after $done", v, rows[k])
                if (!odd || kept(root) > 0) assertEquals("seed $seed: after $done", emptySet<String>(), helm.db.lost.value)
                if (kept(root) > 0) assertTrue("seed $seed: not listed", helm.listed.containsAll(then.keys.map { it.first }))
                assertEquals("seed $seed: a file beside them went after $done", emptyList<File>(), files.filter { !it.exists() })
                for (c in now.values.filterNotNull()) {
                    val dangling = c.entries.filter { c.pathTo(it.id).first().parent != null }
                    if (odd) continue // it may have come after "zz"
                    assertTrue("seed $seed: out of reach", dangling.isEmpty())
                    val had = chats.first { it.id == c.id }
                    // A log that ends early leaves an older chat, and nothing to tell by.
                    if (c.entries.count { !it.standsIn } < had.entries.size && kept(root) > 0 && then.size < ns.size && c.path.none { it.standsIn }) assertTrue("seed $seed: ${c.id} doesn't say so", c.entries.all { !it.standsIn } && (0 until c.entries.size).all { c.entries[it].id == had.entries[it].id })
                }
                if (kept(root) > 0) {
                    mends++
                    val aside = root.list()!!.first { it.startsWith("helm.db.damaged") && !it.endsWith("-wal") && !it.endsWith("-shm") }
                    val still = readable(File(copy(root, folder(), aside), "helm.db"), ns, ids)
                    assertEquals("seed $seed: the damaged one isn't as it was", then, still)
                }
                gone += ns.size - then.size; all += ns.size
                helm.close()
                val names = root.walk().map { it.path }.filter { !it.endsWith("-wal") && !it.endsWith("-shm") }.toSet()
                helm = Helm(root)
                assertEquals("seed $seed", now, look(helm)); assertEquals("seed $seed", rows, rows())
                assertEquals("seed $seed", names, root.walk().map { it.path }.filter { !it.endsWith("-wal") && !it.endsWith("-shm") }.toSet())
                helm.close()
                root.deleteRecursively()
            }
        }
        println("salvage: $seeds seeds, $mends new databases, $gone of $all entries couldn't be read")
        assertTrue(mends > seeds / 3 && gone > 0)
    }

    private companion object {
        val COLUMNS = mapOf(
            "chats" to "id title summary updated_at leaf model account model_id last_app picture_at spent tokens_in tokens_out tools_off seqs".split(' '),
            "entries" to "chat_id seq place id parent kind turn model at tool call_id state files pictures text thought args seen carry output printed".split(' '),
            "imports" to "file size modified days at".split(' '),
        )
        const val ROW = "hex(id) || ',' || kind || ',' || hex(text) || ',' || coalesce(hex(thought), '') || ',' || coalesce(hex(args), '') || ',' || hex(seen) || ',' || coalesce(hex(carry), '') || ',' || coalesce(hex(output), '') || ',' || coalesce(hex(parent), '')"
    }

    @Test fun damagedIndexPreservesOriginAndPromotedChats() {
        val c = words("pinned").copy(originRoutineId="job",originRunId="first",promotedAt=50)
            .update("pinned0") { it.copy(routineRunId="first") }
        val root = with(c)
        damage(root,"entries_fts_docsize")
        val h = Helm(root)
        h.say(c.id)
        val recovered = h.again().db.read(c.id)!!
        assertEquals(c.originRoutineId,recovered.originRoutineId)
        assertEquals(c.promotedAt,recovered.promotedAt)
        assertEquals("first",recovered.path.first().routineRunId)
    }
}
