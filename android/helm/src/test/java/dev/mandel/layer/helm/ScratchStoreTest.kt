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

    @Test fun onlyInteractiveAndSameChatCheckInsInherit() {
        val wait = waitSpec(chat.id)
        assertTrue(ScratchStore.allowed(chat.id, null, false, false))
        assertTrue(ScratchStore.allowed(chat.id, wait, false, false))
        assertFalse(ScratchStore.allowed("other", wait, false, false))
        assertFalse(ScratchStore.allowed(chat.id, wait.copy(waitHop = 0), false, false))
        assertFalse(ScratchStore.allowed(chat.id, null, true, false))
        assertFalse(ScratchStore.allowed(chat.id, wait, false, true))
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
