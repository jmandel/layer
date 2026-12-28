package dev.mandel.layer.helm

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class ScratchStoreTest {
    private val root = Files.createTempDirectory("scratch").toFile()
    private val file = root.resolve("scratch.db")
    private var store = ScratchStore(file)
    private fun Chat.step(id: String, parent: String? = leaf) = with(Entry(id, parent, Entry.Kind.TOOL, tool = ToolRun(id, "js", "{}")))
    private val chat = Chat("here", "").step("a").step("b").step("c").step("redo", "a")
    private fun call(entry: String, action: String = "get", json: String? = null, key: String = "work", c: Chat = chat) =
        store.call(c, entry, JSONObject().put("action", action).put("key", key).put("json", json).put("chatId", "elsewhere").put("entry", "redo"))
    private fun put(entry: String, json: String, key: String = "work", c: Chat = chat) = call(entry, "put", json, key, c)
    private fun rejects(f: () -> Unit) = assertTrue(runCatching(f).isFailure)
    @After fun done() { store.close(); root.deleteRecursively() }

    private val plan = """[ { "text": "First" } ]"""
    private val next = """[{"text":"Next"}]"""

    @Test fun planWritesAreAtomicAndOnlyReserveTheChatKey() {
        put("a", plan, "plan")
        for (bad in listOf("[]", "42", "[{}]", """[{"text":"a","status":"active"}]""",
            """[{"text":"a","done":null}]""", """[{"text":"a","done":"true"}]""")) {
            val revision = store.revision.value
            rejects { put("a", bad, "plan") }
            assertEquals(plan, call("a", key = "plan"))
            assertEquals(revision, store.revision.value)
            val args = JSONObject().put("action", "put").put("key", "plan").put("json", bad)
            store.routine("job", args)
            assertEquals(bad, store.routine("job", args.put("action", "get")))
        }
        val done = """[{"text":"First","done":true}]"""
        put("a", done, "plan")
        assertEquals(done, store.chatKey(chat, "plan"))
        assertFalse(store.checklist(chat)!!.active)
        call("a", "remove", key = "plan")
        assertNull(store.chatKey(chat, "plan"))
    }

    @Test fun upgradeKeepsUnrelatedPlansReadable() {
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use {
            it.execSQL("create table changes(chat text,entry text,k text,value text,primary key(chat,entry,k))")
            it.execSQL("insert into changes values('here','a','plan','42')")
            it.execSQL("insert into changes values('here','b','plan',?)", arrayOf("""[{"text":"Legacy"}] trailing"""))
            it.version = 1
        }
        assertEquals("42", call("redo", key = "plan"))
        assertEquals(listOf("plan" to "42"), store.chatEntries(chat))
        assertNull(store.checklist(chat))
        assertNull(store.checklist(chat.copy(leaf = "b")))
        assertEquals("""[{"text":"Legacy"}] trailing""", call("b", key = "plan"))
        store.close()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { assertEquals(2, it.version) }
        store = ScratchStore(file)
    }

    @Test fun clearFollowsTheLeafAcrossRetriesForksAndVersionSwitches() {
        var selected = chat.copy(leaf = "c")
        store = ScratchStore(file) { selected }
        fun checkPlan(c: Chat, expected: String?) {
            assertEquals(expected.orEmpty(), call(c.leaf!!, key = "plan", c = c))
            assertEquals(if (expected == null) "[]" else """["plan"]""", call(c.leaf!!, "keys", c = c))
            assertEquals(expected, store.chatEntries(c).toMap()["plan"])
            assertEquals(expected, store.chatKey(c, "plan"))
            assertEquals(expected?.let { Checklist.parse(it) }, store.checklist(c))
        }
        put("a", plan, "plan")
        put("c", next, "plan")
        val before = selected.branch("c")
        store.branch(chat.id, before)
        val revision = store.revision.value
        assertFalse(store.clearPlan(chat.id, "redo"))
        assertTrue(store.clearPlan(chat.id, "c"))
        assertTrue(store.revision.value > revision)
        checkPlan(selected, null)
        checkPlan(before, next)
        checkPlan(chat, plan)
        checkPlan(chat.step("retry", "b"), plan)
        val early = selected.branch("b")
        store.branch(chat.id, early)
        checkPlan(early, plan)
        val after = selected.branch("c")
        store.branch(chat.id, after)
        checkPlan(after, null)
        store.close()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            assertEquals(listOf(next), db.all("select value from changes where chat='here' and entry='c' and k='plan'") { getString(0) })
        }
        store = ScratchStore(file) { selected }
        selected = chat.copy(leaf = "b")
        assertFalse(store.clearPlan(chat.id, "b"))
        selected = chat.copy(leaf = "c")
        checkPlan(selected, null)
        selected = selected.step("later")
        put("later", plan, "plan", selected)
        checkPlan(selected, plan)
        store.deleteChatKey(chat.id, "plan")
        put("c", next, "plan")
        checkPlan(selected, next)
        store.clear(after.id)
        put("c", plan, "plan", after)
        checkPlan(after, plan)
    }

    @Test fun ownerClearOnANonJsLeafFreesQuotaAndCopiesToFork() {
        val end = chat.with(Entry("end", chat.leaf, Entry.Kind.SAY, text = "Done"))
        store = ScratchStore(file) { end }
        put("a", plan, "plan")
        repeat(63) { put("a", "0", "key$it") }
        assertTrue(store.clearPlan(end.id, "end"))
        val fork = end.branch("end")
        store.branch(end.id, fork)
        assertNull(store.chatKey(fork, "plan"))
        val later = fork.step("new")
        put("new", "1", c = later)
        assertEquals(64, store.chatEntries(later).size)
        rejects { put("new", next, "plan", later) }
    }

    @Test fun deltasFollowOnlyThePathAndSurviveReopening() {
        put("a", "null"); put("b", """{"done":true}"""); call("c", "remove")
        store.close(); store = ScratchStore(file)
        assertEquals("null", call("redo"))
        assertEquals("", call("c"))
        val branch = chat.branch("b")
        store.branch(chat.id, branch)
        assertEquals("""{"done":true}""", call("b", c = branch))
        assertEquals("null", call("a", c = branch))
        put("b", "42", c = branch)
        assertEquals("""{"done":true}""", call("b"))
        store.clear(chat.id)
        assertEquals("[]", call("b", "keys"))
        assertEquals("42", call("b", c = branch))
        store.delete(branch.id)
        rejects { put("b", "1", c = branch) }
        rejects { call("missing") }
        store.close(); store = ScratchStore(file)
        assertEquals("", call("b", c = branch))
    }

    @Test fun nativeValidationAndTransactions() {
        for (bad in listOf("", "undefined", "[1,]", "NaN", "1e9999", "1,2", """{"a":1,"a":2}""", "true] [false", "[]oops")) {
            assertTrue(bad, runCatching { put("a", bad) }.isFailure)
        }
        rejects { put("a", "true", "bad\u0000key") }
        repeat(64) { put("a", "true", "k$it") }
        rejects { put("b", "null") }
        call("b", "remove", key = "k0")
        put("b", "null")
        assertEquals("true", call("redo", key = "k0"))
        store.clear(chat.id)
        val big = "\"" + "é".repeat(65535) + "\""
        rejects { put("a", " $big") }
        repeat(4) { put("a", big, "k$it") }
        rejects { put("b", "true") }
        assertEquals("", call("b"))
        assertEquals(big, call("a", key = "k0"))
        store.clear(chat.id)
        var c = chat
        repeat(31) { c = c.step("x$it"); put("x$it", big, c = c) }
        rejects { put("last", big, c = c.step("last")) }
        put("last", "0", c = c.step("last"))
    }

    @Test fun conversationAndRoutineScratchExcludeGuests() {
        assertTrue(ScratchStore.allowed(chat.id, null, false, false))
        assertFalse(ScratchStore.allowed(chat.id, null, true, false))
        assertFalse(ScratchStore.allowed(chat.id, null, false, true))
    }

    @Test
    fun legacyScratchSurvivesRestartWithoutCrossScopeReads() {
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use {
            it.execSQL("create table changes(chat text,entry text,k text,value text,primary key(chat,entry,k))")
            it.execSQL("insert into changes(chat,entry,k,value) values('here','a','work','42')")
        }
        val args = JSONObject("""{"action":"put","key":"work","json":"true"}""")
        store.routine("one", args)
        args.put("action", "get")
        repeat(2) {
            store.close()
            store = ScratchStore(file)
            assertEquals("42", call("b"))
            assertEquals("true", store.routine("one", args))
            assertEquals("", store.routine("two", args))
        }
        store.sweep(emptySet())
        assertEquals("", store.routine("one", args))
    }
}
