package dev.mandel.layer.helm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class DraftsTest {
    private val file = File.createTempFile("drafts", ".json").apply { delete() }
    private val scope = CoroutineScope(Job() + Dispatchers.IO)
    private val gone = mutableSetOf<String>()
    private val deleted = CopyOnWriteArrayList<String>()
    private val problems = CopyOnWriteArrayList<String>()
    private fun open() = Drafts(file, scope, { it in gone }, { deleted += it.id })
    private fun a(id: String) = Attached(id, "$id.png", "image/png", 10, 1)
    private fun Drafts.has(chat: String?, vararg ids: String) = runBlocking { attach(chat, ids.map { { a(it) } }) { problems += it }.join() }

    @After fun done() { scope.cancel(); file.delete() }

    @Test fun eachChatHasItsOwn() {
        val d = open()
        d.write(null, "home"); d.write("a", "in a"); d.has("a", "f1"); d.write(Drafts.SHEET, "sheet")
        assertEquals(Draft("home"), d[null])
        assertEquals(Draft("in a", listOf(a("f1"))), d["a"])
        assertEquals(Draft(), d["b"])
    }

    @Test fun sendingEmptiesOnlyThatOneAndKeepsItsFiles() {
        val d = open()
        d.write(null, "home"); d.write("a", "in a"); d.has("a", "f1")
        assertEquals(Draft("in a", listOf(a("f1"))), d.take("a"))
        assertEquals(Draft(), d["a"])
        assertEquals(Draft("home"), d[null])
        assertTrue(deleted.isEmpty())
    }

    @Test fun deletingAChatDeletesItsFiles() {
        val d = open()
        d.has("a", "f1"); d.has("b", "f2"); d.has(null, "f3"); d.has(Drafts.SHEET, "f4")
        d.drop("a")
        gone += "b" // on the other phone
        d.prune()
        assertEquals(listOf("f1", "f2"), deleted.toList())
        assertEquals(setOf("att-f3", "att-f4"), d.files)
    }

    @Test fun survivesARestart() {
        val d = open()
        d.write(null, "half a\nsentence \"quoted\""); d.write("a", "x"); d.has("a", "f1"); d.write("b", "sent"); d.take("b")
        // Written by itself, soon after the last change.
        val end = System.currentTimeMillis() + 5_000
        while (open().let { it[null] != d[null] || it["a"] != d["a"] } && System.currentTimeMillis() < end) Thread.sleep(50)
        val again = open()
        assertEquals("half a\nsentence \"quoted\"", again[null].text)
        assertEquals(Draft("x", listOf(a("f1"))), again["a"])
        assertEquals(Draft(), again["b"])
        assertEquals(setOf("att-f1"), again.files)
    }

    @Test fun aBrokenFileIsAnEmptyStart() {
        file.writeText("{\"\":")
        assertEquals(Draft(), open()[null])
    }

    @Test fun sharedTextGoesUnderTheDraft() {
        val d = open()
        d.add(null, "https://example.com")
        assertEquals("https://example.com", d[null].text)
        d.write(null, "Look at"); d.add(null, "https://example.com"); d.add(null, "")
        assertEquals("Look at\nhttps://example.com", d[null].text)
    }

    @Test fun aLateFileLandsWhereItWasAdded() = runBlocking {
        val d = open()
        val copied = CompletableDeferred<Unit>()
        val job = d.attach("a", listOf({ runBlocking { copied.await() }; a("f1") })) {}
        d.write("a", "typed since"); d.write("b", "elsewhere")
        copied.complete(Unit); job.join()
        assertEquals(Draft("typed since", listOf(a("f1"))), d["a"])
        assertEquals(Draft("elsewhere"), d["b"])
    }

    @Test fun aLateFileForADeletedChatIsDeleted() = runBlocking {
        val d = open()
        val copied = CompletableDeferred<Unit>()
        val job = d.attach("a", listOf({ runBlocking { copied.await() }; a("f1") })) {}
        gone += "a"; d.drop("a")
        copied.complete(Unit); job.join()
        assertEquals(listOf("f1"), deleted.toList())
        assertEquals(Draft(), d["a"])
    }

    @Test fun saysWhatCouldntBeAdded() {
        val d = open()
        runBlocking { d.attach("a", listOf({ error("no") }, { a("ok") })) { problems += it }.join() }
        d.has("a", *Array(8) { "f$it" })
        assertEquals(8, d["a"].files.size)
        assertEquals(listOf("Couldn't read that file", "8 files at most"), problems.toList())
        d.remove("a", a("ok"))
        assertEquals(listOf("ok"), deleted.toList())
    }
}
