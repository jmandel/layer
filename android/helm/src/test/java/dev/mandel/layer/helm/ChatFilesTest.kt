package dev.mandel.layer.helm

import android.content.ContextWrapper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

/** What becomes of the files kept beside the chats. */
@RunWith(RobolectricTestRunner::class)
class ChatFilesTest {
    private val root = Files.createTempDirectory("chats").toFile()
    private val chats = Chats(object : ContextWrapper(null) { override fun getFilesDir(): File = root })
    private val store = Store(chats.db)
    private val dir = File(root, "chats2")
    private val long = 25 * 3600_000L

    init { chats.db.import {} }

    @After fun done() { chats.db.close(); root.deleteRecursively() }

    private fun step(id: String, parent: String?, vararg pictures: String) =
        Entry(id, parent, Entry.Kind.TOOL, tool = ToolRun("c", "js", "{}", "", ToolRun.State.DONE, pictures.toList()))
    private fun files(vararg names: String) = names.forEach { n -> File(dir, n).apply { writeText("x"); setLastModified(System.currentTimeMillis() - long) } }
    private fun keep(vararg c: Chat) = c.forEach { store.add(it); store.save(it.id) }
    private fun delete(c: Chat) = chats.delete(store.delete(c.id))
    private fun left() = dir.list()!!.toSet()

    @Test fun aToolDeliverySurvivesSavingSweepingAndBranching() {
        val call = step("s", null)
        val chat = Chat("a", "", listOf(call), leaf = call.id)
        keep(chat)
        val result = Attached.deliver(chats, "result.html", title = "Result") { it.write("hello".toByteArray()) }
        store.edit(chat.id) { it.update(call.id) { e -> e.copy(files = listOf(result)) } }
        store.flush()
        val saved = chats.db.read(chat.id)!!
        assertEquals(listOf(result), saved.path.single().files)
        val original = chats.attachment(result.id)
        original.setLastModified(System.currentTimeMillis() - long)
        chats.sweep(emptySet())
        assertEquals("hello", original.readText())
        val branch = saved.branch(call.id)
        keep(branch)
        delete(saved)
        assertEquals(setOf(result.key), left())
        delete(branch)
        assertTrue(left().isEmpty())
    }

    @Test fun aDeletedChatTakesItsPicturesAndLeavesABranchIts() {
        val c = Chat("a", "", listOf(step("s1", null, "s1.0"), step("s2", "s1", "s2.0")), leaf = "s2", pictureAt = "s2")
        val branch = c.branch("s1")
        files("s1.0.webp", "s1.0.full.webp", "s2.0.webp", "s2.0.full.webp", "left-s2.webp")
        keep(c, branch)
        delete(c)
        assertEquals(setOf("s1.0.webp", "s1.0.full.webp"), left())
        delete(branch)
        assertTrue(left().isEmpty())
    }

    @Test fun aBranchFromAnEditedQuestionKeepsTheAttachment() {
        val given = listOf(Attached("f", "a", "image/png", 1, 1))
        val c = Chat("a", "", listOf(Entry("q", null, Entry.Kind.OWNER, files = given), Entry("q2", null, Entry.Kind.OWNER, files = given)), leaf = "q2")
        files("att-f", "att-f.p0.webp")
        keep(c, c.branch("q2"))
        delete(c)
        assertEquals(setOf("att-f", "att-f.p0.webp"), left())
    }

    @Test fun deletingOnTheOtherPhoneLeavesABranchHereItsPictures() {
        val c = Chat("a", "", listOf(step("s1", null, "s1.0"), step("s2", "s1", "s2.0")), leaf = "s2")
        val branch = c.branch("s1")
        keep(c, branch)
        files("s1.0.webp", "s2.0.webp")
        // Neither is open, as after a start.
        chats.db.on {}
        chats.delete(Store(chats.db).delete(c.id))
        assertEquals(setOf("s1.0.webp"), left())
    }

    @Test fun oldPicturesWithoutAFullOneStillShow() {
        files("s1.0.webp", "s2.0.webp", "s2.0.full.webp")
        assertEquals("s1.0.webp", chats.sharpest("s1.0").name)
        assertEquals("s2.0.full.webp", chats.sharpest("s2.0").name)
    }

    /** While nobody knows what every chat uses, nothing goes. */
    @Test fun nothingGoesWhileAFileOrTheDatabaseCantBeRead() {
        val given = listOf(Attached("f", "a", "text/plain", 1))
        val c = Chat("a", "", listOf(Entry("q", null, Entry.Kind.OWNER, files = given)), leaf = "q")
        files("att-f", "att-old", "p.0.full.webp")
        val all = left()
        for (damage in listOf(false, true)) {
            if (damage) { File(dir, "b.json").delete(); File(root, "helm.db").writeText("no database".repeat(1000)); File(root, "helm.db-wal").delete() }
            else File(dir, "b.json").writeText(Chats.encode(c.copy(id = "b")).toString().replace("OWNER", "UNKNOWN"))
            repeat(2) { // and after another start
                val again = Chats(object : ContextWrapper(null) { override fun getFilesDir(): File = root })
                again.db.import {}
                val s = Store(again.db)
                s.add(c); s.save("a"); again.db.on {}
                again.delete(s.delete("a")); again.sweep(emptySet())
                assertEquals(all, left() - "b.json")
                again.db.close()
            }
        }
    }

    @Test fun sweepingLeavesWhatADraftIsWaitingToSend() {
        files("att-sent", "att-sent.p0.webp", "att-draft", "att-draft.p0.webp", "att-lost", "att-lost.p0.webp", "s1.0.full.webp", "lost.0.full.webp")
        File(dir, "att-new").writeText("x")
        val sent = Entry("q", null, Entry.Kind.OWNER, files = listOf(Attached("sent", "a", "image/png", 1, 1)))
        keep(Chat("a", "", listOf(sent, step("s1", "q", "s1.0"))))
        chats.sweep(setOf("att-draft"))
        assertEquals(setOf("att-sent", "att-sent.p0.webp", "att-draft", "att-draft.p0.webp", "att-new", "s1.0.full.webp"), left())
    }
}
