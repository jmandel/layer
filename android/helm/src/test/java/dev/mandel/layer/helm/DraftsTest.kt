package dev.mandel.layer.helm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /** Whether a chat is gone may take the database a while to say. */
    @Test fun typingWaitsForNothingWhileTheyArePruned() {
        val asked = java.util.concurrent.CountDownLatch(1); val go = java.util.concurrent.CountDownLatch(1)
        val d = Drafts(file, scope, { asked.countDown(); go.await(); true }, {})
        d.write("a", "x")
        val prune = kotlin.concurrent.thread { d.prune() }
        asked.await()
        val typing = kotlin.concurrent.thread { d.write("b", "typed") }
        typing.join(5_000); val stuck = typing.isAlive
        go.countDown(); prune.join(); typing.join()
        assertFalse(stuck); assertEquals("typed", d["b"].text)
    }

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

    private fun ask(vararg files: String) = Ask("q", "waiting", files.map(::a), How.AFTER)

    @Test fun returnedMessagesGoUnderTheDraftWithAllTheirFiles() {
        val d = open()
        d.write("a", "typing"); d.has("a", *Array(7) { "f$it" })
        d.add("a", "one\ntwo", listOf(a("x"), a("y"), a("z")))
        assertEquals("typing\none\ntwo", d["a"].text)
        assertEquals(10, d["a"].files.size)
        d.has("a", "more")
        assertEquals(10, d["a"].files.size)
        assertEquals(listOf("8 files at most"), problems.toList())
    }

    @Test fun changingAWaitingMessagePutsTheDraftAsideUntilItsSent() {
        val d = open()
        d.write("a", "half said"); d.has("a", "f1")
        d.edit("a", ask("w1", "w2"), 2)
        assertEquals("waiting", d["a"].text)
        d.write("a", "changed"); d.remove("a", a("w1")); d.has("a", "new")
        assertTrue(deleted.isEmpty())
        assertEquals(setOf("att-f1", "att-w1", "att-w2", "att-new"), d.files)
        val sent = d.take("a")
        assertEquals("changed" to listOf(a("w2"), a("new")), sent.text to sent.files)
        assertEquals(2 to How.AFTER, sent.editing!!.let { it.at to it.ask.how })
        assertEquals(listOf("w1"), deleted.toList())
        assertEquals(Draft("half said", listOf(a("f1"))), d["a"])
    }

    @Test fun givingUpHandsTheMessageBackAsItWas() {
        val d = open()
        d.write("a", "half said")
        d.edit("a", ask("w1"), 0)
        d.write("a", ""); d.remove("a", a("w1")); d.has("a", "new")
        assertEquals(ask("w1"), d.cancel("a")!!.ask)
        assertEquals(listOf("new"), deleted.toList())
        assertEquals(Draft("half said"), d["a"])
        assertEquals(null, d.cancel("a"))
    }

    @Test fun bothComeBackIfTheAppDiesMeanwhile() {
        val d = open()
        d.write("a", "half said"); d.has("a", "f1"); d.edit("a", ask("w1"), 1); d.write("a", "changed")
        d.write("b", "other"); d.edit("b", ask("w2"), 0); d.write("b", ""); d.remove("b", a("w2"))
        d.save()
        val again = open()
        assertEquals(Draft("half said\nchanged", listOf(a("f1"), a("w1"))), again["a"])
        assertEquals(Draft("other\nwaiting", listOf(a("w2"))), again["b"])
        assertTrue(again.has("q"))
    }

    @Test fun deletingTheChatDeletesWhatWasPutAsideToo() {
        val d = open()
        d.has("a", "f1"); d.edit("a", ask("w1"), 0); d.has("a", "new"); d.remove("a", a("w1"))
        d.drop("a")
        assertEquals(setOf("f1", "w1", "new"), deleted.toSet())
        assertEquals(Draft(), d["a"])
    }

    @Test fun remembersWhichMessagesItTookAcrossARestart() {
        val d = open()
        d.add("a", "", id = "none"); d.add("a", "one", id = "i0"); d.edit("a", ask(), 0); d.take("a"); d.take("a")
        assertEquals(Draft(), d["a"])
        d.save()
        var again = open()
        assertTrue(again.has("i0") && again.has("q") && again.has("none") && !again.has("i9"))
        assertEquals(Draft(), again["taken"])
        for (i in 1..50) again.add("a", "x", id = "i$i")
        again.save(); again = open()
        assertTrue(!again.has("i0") && again.has("i1") && again.has("i50"))
    }

    @Test fun messagesReturnedWhileOneIsBeingChangedAllShow() {
        val d = open()
        d.write("a", "half said"); d.edit("a", ask("w1", "w2"), 0); d.write("a", "changed"); d.remove("a", a("w1"))
        d.add("a", "another", listOf(a("f2")), "i1"); d.add("a", "last", id = "i2")
        assertEquals(null, d.cancel("a"))
        assertEquals(Draft("half said\nchanged\nanother\nlast", listOf(a("w2"), a("f2"))), d["a"])
        assertEquals(listOf("w1"), deleted.toList())
    }
}
