package dev.mandel.layer.helm

import android.content.ContextWrapper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** What becomes of the files kept beside the chats. */
class ChatFilesTest {
    private val root = Files.createTempDirectory("chats").toFile()
    private val chats = Chats(object : ContextWrapper(null) { override fun getFilesDir(): File = root })
    private val dir = File(root, "chats2")
    private val long = 25 * 3600_000L

    @After fun done() { root.deleteRecursively() }

    private fun step(id: String, parent: String?, vararg pictures: String) =
        Entry(id, parent, Entry.Kind.TOOL, tool = ToolRun("c", "js", "{}", "", ToolRun.State.DONE, pictures.toList()))
    private fun files(vararg names: String) = names.forEach { n -> File(dir, n).apply { writeText("x"); setLastModified(System.currentTimeMillis() - long) } }
    private fun left() = dir.list()!!.toSet()

    @Test fun aDeletedChatTakesItsPicturesAndLeavesABranchIts() {
        val c = Chat("a", "", listOf(step("s1", null, "s1.0"), step("s2", "s1", "s2.0")), leaf = "s2", pictureAt = "s2")
        val branch = c.branch("s1")
        files("s1.0.webp", "s1.0.full.webp", "s2.0.webp", "s2.0.full.webp", "left-s2.webp")
        chats.delete(c, listOf(branch))
        assertEquals(setOf("s1.0.webp", "s1.0.full.webp"), left())
        chats.delete(branch, emptyList())
        assertTrue(left().isEmpty())
    }

    @Test fun aBranchFromAnEditedQuestionKeepsTheAttachment() {
        val given = listOf(Attached("f", "a", "image/png", 1, 1))
        val c = Chat("a", "", listOf(Entry("q", null, Entry.Kind.OWNER, files = given), Entry("q2", null, Entry.Kind.OWNER, files = given)), leaf = "q2")
        files("att-f", "att-f.p0.webp")
        chats.delete(c, listOf(c.branch("q2")))
        assertEquals(setOf("att-f", "att-f.p0.webp"), left())
    }

    @Test fun deletingOnTheOtherPhoneLeavesABranchHereItsPictures() {
        val c = Chat("a", "", listOf(step("s1", null, "s1.0"), step("s2", "s1", "s2.0")), leaf = "s2")
        val branch = c.branch("s1")
        chats.save(c); chats.save(branch)
        files("s1.0.webp", "s2.0.webp")
        chats.delete(c, chats.all())
        assertEquals(setOf("s1.0.webp", "${branch.id}.json"), left())
    }

    @Test fun oldPicturesWithoutAFullOneStillShow() {
        files("s1.0.webp", "s2.0.webp", "s2.0.full.webp")
        assertEquals("s1.0.webp", chats.sharpest("s1.0").name)
        assertEquals("s2.0.full.webp", chats.sharpest("s2.0").name)
    }

    @Test fun sweepingLeavesWhatADraftIsWaitingToSend() {
        files("att-sent", "att-sent.p0.webp", "att-draft", "att-draft.p0.webp", "att-lost", "att-lost.p0.webp", "s1.0.full.webp", "lost.0.full.webp")
        File(dir, "att-new").writeText("x")
        val sent = Entry("q", null, Entry.Kind.OWNER, files = listOf(Attached("sent", "a", "image/png", 1, 1)))
        chats.sweep(listOf(Chat("a", "", listOf(sent, step("s1", "q", "s1.0")))), setOf("att-draft"))
        assertEquals(setOf("att-sent", "att-sent.p0.webp", "att-draft", "att-draft.p0.webp", "att-new", "s1.0.full.webp"), left())
    }
}
