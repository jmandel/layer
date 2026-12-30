package dev.mandel.layer.helm

import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/** What a program can and can't look up. */
@RunWith(RobolectricTestRunner::class)
class LookupTest {
    private val root = Files.createTempDirectory("lookup").toFile()
    private val db = ChatDb(File(root, "helm.db"), File(root, "chats2"))
    private val one = Lookup.One(db, "mine", File(root, "one/mine.db"))
    private fun said(id: String, parent: String?, text: String) = Entry(id, parent, Entry.Kind.OWNER, text)
    private fun ran(id: String, parent: String?, output: String) = Entry(id, parent, Entry.Kind.TOOL, tool = ToolRun("c", "js", "{\"about\":\"Looking\",\"code\":\"x\"}", output, ToolRun.State.DONE))
    private val mine = Chat("mine", "Mine").with(said("q", null, "battery drained overnight")).with(ran("a", "q", "mine: wakelock error in line 7")).with(Entry("s", "a", Entry.Kind.SAY, "It was the wakelock", turn = "t"))
    private val theirs = List(40) { Chat("other$it", "SECRET title $it").with(said("q", null, "SECRET question zebra$it")).with(ran("a", "q", "SECRET output")) }

    init { File(root, "chats2").mkdirs(); (theirs.take(20) + mine + theirs.drop(20)).forEach { db.write(null, it) } }

    @After fun done() { one.close(); db.close(); root.deleteRecursively() }

    private fun all(sql: String, vararg p: Any?) = answer(db.file, sql, JSONArray(p.toList()))
    private fun own(sql: String, vararg p: Any?) = answer(one.fresh(), sql, JSONArray(p.toList()))
    private fun answer(f: File, sql: String, p: JSONArray) = JSONObject(Lookup.answer(f, sql, p)).also { if (it.has("error")) error(it.getString("error")) }
    private fun JSONObject.rows() = getJSONArray("rows").let { a -> List(a.length()) { a.getJSONObject(it) } }
    private fun JSONObject.only() = rows().single().let { it.get(it.keys().next()) }

    @Test fun rowsAreObjects() {
        assertEquals(41, (all("select count(*) from chats").only() as Number).toInt())
        val r = all("select seq, text, null as none, 1.5 as x, zeroblob(3) as b from entries where chat_id = ? and seq > ? limit ?;", "mine", 0, 1).rows().single()
        assertEquals(listOf(1, "battery drained overnight", JSONObject.NULL, 1.5, "(3 bytes)"), listOf("seq", "text", "none", "x", "b").map { r.get(it).let { v -> if (v is Long) v.toInt() else if (v is Number && v !is Int) v.toDouble() else v } })
        assertEquals(2, all("select a.id, b.id from entries a join entries b on a.chat_id = b.chat_id limit 1 -- both").rows()[0].length())
        assertTrue(all("explain query plan select * from entries where chat_id = 'x'").rows().isNotEmpty())
        assertEquals("[battery] drained overnight", all("select snippet(entries_fts, '[', ']') as s from entries_fts where entries_fts match 'BATTERY'").only())
    }

    @Test fun whatsCutIsSaid() {
        val r = all("with recursive n(i) as (select 1 union all select i + 1 from n) select i from n") // without end
        assertEquals(1000, r.rows().size); assertTrue("1000" in r.getString("note"))
        val big = all("select hex(zeroblob(400000)) as h from entries")
        assertEquals(2, big.rows().size); assertTrue("substr" in big.getString("note"))
        assertFalse(own("select 1").has("note"))
        assertTrue(runCatching { all("select hex(zeroblob(12000000)) as h") }.exceptionOrNull()!!.message!!.contains("substr"))
    }

    @Test fun aChatsOwnDatabaseIsMadeAgainIfItsGone() {
        own("select 1"); File(root, "one/mine.db").delete()
        assertEquals(3, (own("select count(*) from entries").only() as Number).toInt())
        one.fresh().writeText("no database".repeat(1000))
        db.write(mine, mine.with(said("more", "s", "and then")))
        assertEquals(4, (own("select count(*) from entries").only() as Number).toInt())
        assertEquals(emptyList<String>(), db.aside)
    }

    private val writes = listOf(
        "insert into chats(id) values('x')", "update entries set text = ''", "delete from entries", "drop table entries", "create table t(a)", "create temp table t(a)", "replace into chats(id) values('x')",
        "with x as (select 1) delete from entries", "with x as (select 1) insert into chats(id) select 1", "with x as (select 1) update entries set text = '' returning seq",
        "attach '%s' as o", "attach database '%s' as o", "detach main", "pragma query_only = 0", "pragma writable_schema = 1", "pragma journal_mode = delete", "vacuum", "vacuum into '%s.copy'", "reindex", "analyze", "begin", "commit",
        "savepoint s", "insert into entries_fts(entries_fts) values('optimize')", "select load_extension('x')", "select 1; delete from entries", "select fts3_tokenizer('simple')",
        "explain pragma query_only = 0", "explain attach '%s' as o", "select * from bytecode('pragma query_only = 0')", "select * from \"BYTECODE\"('x')", "select * from tables_used('pragma query_only = 0')", "select _delete_file('%s')", "select \"_delete_file\"('%s')", "select [_Delete_File]/**/('%s')", "select optimize(entries_fts) from entries_fts", "select icu_load_collation('en', 'x')",
        "select * from pragma_query_only", "select * from pragma_optimize", "select * from \"PRAGMA_database_list\"", "select * from dbstat", "select * from fts4aux", "",
    )
    /** Ways to make a statement look like something else. */
    private val guises = listOf<(String) -> String>({ it }, { "/* select */ $it" }, { "-- select\n$it" }, { "  \n\t$it ;" }, { "select 1) ; $it; --" }, { "select 1); $it; select * from (select 1" }, { "select 1 union $it" }, { "select ($it)" }, { "explain $it" }, { "select 1\u0000) ; $it" }, { "\uFEFF$it" })

    @Test fun nothingCanBeWritten() {
        val was = db.file.readBytes().toList() to File(root, "helm.db-wal").readBytes().toList()
        own("select 1")
        val files = root.list()!!.toSet()
        val whole = theirs.map { db.read(it.id) }
        for (w in writes) for (g in guises) {
            val sql = g(w.replace("%s", db.file.path))
            runCatching { all(sql) }; runCatching { own(sql) }
            if (g === guises[0]) { assertTrue(sql, runCatching { all(sql) }.isFailure); assertTrue(sql, runCatching { own(sql) }.isFailure) }
        }
        assertEquals(files, root.list()!!.toSet())
        assertEquals(was, db.file.readBytes().toList() to File(root, "helm.db-wal").readBytes().toList())
        assertEquals(whole, theirs.map { db.read(it.id) })
        assertEquals(3, (own("select count(*) from entries").only() as Number).toInt())
    }

    @Test fun withMemoryOffNothingShowsOfOtherChats() {
        assertEquals(listOf("mine"), own("select id from chats").rows().map { it.getString("id") })
        assertEquals("3 1 3", own("select count(*) || ' ' || min(n) || ' ' || max(n) from entries").only()) // not where they are among all of them
        assertEquals(0, own("select * from entries_fts where entries_fts match 'secret OR zebra7 OR zebra*'").rows().size)
        assertEquals(1, own("select * from entries_fts where entries_fts match 'overnight'").rows().size)
        // Everything there is, table by table, whatever it's called.
        val tables = own("select name from sqlite_master where type = 'table'").rows().map { it.getString("name") }
        assertTrue(tables.containsAll(listOf("chats", "entries", "entries_fts", "entries_fts_segdir", "entries_fts_segments")))
        assertFalse("uses" in tables || "imports" in tables)
        for (q in listOf("database_list", "function_list", "module_list", "query_only", "compile_options")) assertTrue(runCatching { all("select * from pragma_$q") }.isFailure)
        val queries = tables.map { "select * from \"$it\"" } + tables.map { "select *, rowid from \"$it\"" } +
            listOf("segdir", "segments", "stat", "docsize", "content").map { "select hex(root) as x, * from entries_fts_$it" } + "select hex(block) from entries_fts_segments" + "select hex(root) from entries_fts_segdir" +
            listOf("database_list", "table_list", "table_info('entries')", "index_list('entries')", "module_list", "function_list", "collation_list", "query_only", "journal_mode", "page_count", "freelist_count", "wal_checkpoint", "database_list('main')", "table_xinfo('chats')").map { "select * from pragma_$it" } +
            listOf("sqlite_schema", "sqlite_temp_master", "sqlite_temp_schema", "main.sqlite_master", "temp.sqlite_master", "dbstat", "json_each('[1]')", "fts3tokenize", "fts4aux", "sqlite_sequence", "sqlite_stat1", "uses", "imports", "o.chats", "'${db.file.path}'", "\"file:${db.file.path}\"").map { "select * from $it" } +
            "select * from entries a left join chats b left join (select * from entries_fts)" + "select (select group_concat(title) from chats), (select group_concat(text) from entries), (select group_concat(output) from entries)"
        var ran = 0
        for (q in queries) {
            val said = runCatching { own(q).toString().also { ran++ } }.getOrElse { "$it" }.replace(db.file.path.takeIf { it in q } ?: "\u0000", "")
            for (leak in listOf("SECRET", "zebra", "other", root.name, "helm.db", "SECRET".toByteArray().joinToString("") { "%02X".format(it) }, "zebra".toByteArray().joinToString("") { "%02X".format(it) }))
                assertFalse("$q: ${said.take(300)}", said.contains(leak, ignoreCase = true) && !(leak == "other" && "function" in q))
        }
        assertTrue("$ran", ran > 20)
    }

    @Test fun itFollowsTheChatAsItGrows() {
        var c = mine
        val r = Random(5)
        repeat(60) {
            val was = c
            c = Made.change(r, c)
            db.write(was, c)
            val got = answer(one.fresh(), "select group_concat(seq || id || coalesce(thought, text) || coalesce(output, ''), '|') as x from (select * from entries order by place)", JSONArray()).rows().single().get("x")
            assertEquals(c.entries.joinToString("|") { "${it.seq}${it.id}${it.text}${it.tool?.output.orEmpty()}" }.takeIf { c.entries.isNotEmpty() }, got as? String)
        }
    }

    /** Every query in the guide, in the real engine, over every chat and over one. */
    @Test fun theGuidesQueriesWorkAsPasted() = runBlocking {
        val guide = File("src/main/assets/skills/chat-history.md").readText()
        val recipes = guide.lines().map { it.trim() }.filter { it.startsWith("print(db(") && it.endsWith("))") }
        assertTrue("Expected >= 7 print(db(...)) recipes, found ${recipes.size}", recipes.size >= 7)
        val c = (3..20).fold(mine) { to, i -> to.with(ran("more$i", to.leaf, "battery error drained $i ".repeat(900))) }
        db.write(mine, c)
        db.write(c, c, listOf { printed("mine", "more3", "battery error drained ".repeat(4000)) })
        for (memory in listOf(true, false)) {
            val js = JsSession({ File("src/main/assets/prelude.js").readText() + "\ndb.chat = 'mine';" }) { what, a ->
                assertEquals("db", what)
                JSONObject(Lookup.answer(if (memory) db.file else one.fresh(), a.getString("sql"), a.getJSONArray("params"))).let { if (it.has("error")) "error: ${it.getString("error")}" else "$it" }
            }
            for (q in recipes) {
                val pasted = js.run(q, 20_000) {}
                assertTrue("Pasted query produced no output: $q", pasted.isNotBlank() && !pasted.startsWith("error:"))
                val expr = q.removePrefix("print(").removeSuffix(")")
                val said = js.run("const rows = $expr; print(rows.length + ' rows'); print(rows)", 20_000) {}
                assertTrue("$q\n$said", Regex("^[1-9]\\d* rows").containsMatchIn(said))
            }
            assertEquals("88000", js.run("print(db(\"select length(printed) as n from entries where chat_id = ? and printed is not null\", db.chat)[0].n)", 20_000) {})
            assertEquals("error: Error: no such table: nope", js.run("db('select * from nope')", 20_000) {}.lines().first().substringBefore(" (code"))
            js.close()
        }
    }

    @Test fun privateCopyAlsoPreservesRunBoundariesAndProvenance() {
        one.fresh()
        val c = mine.copy(originRoutineId="r",originRunId="first").update("q") { it.copy(routineRunId="first") }
        db.write(mine,c)
        assertEquals("r",own("SELECT origin_routine_id FROM chats").only())
        assertEquals("first",own("SELECT routine_run_id FROM entries WHERE id='q'").only())
        assertEquals("first", own("SELECT origin_run_id FROM chats").only())
    }
}
