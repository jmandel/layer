package dev.mandel.layer.helm

import android.content.ContextWrapper
import dev.mandel.layer.client.inference.ChatMessage
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class HistoryTest {
    @Test fun syncedQuestionKeepsOneReceiptAndOnlyItsOwnBranchIsActionable() {
        val root = Files.createTempDirectory("questions").toFile()
        val chats = Chats(object : ContextWrapper(null) { override fun getFilesDir(): File = root })
        try {
            val tool = ToolRun("call", Questions.NAME, WINDOW, Questions.RECEIPT, ToolRun.State.DONE)
            val e = Entry(parent = null, kind = Entry.Kind.TOOL, turn = "turn", tool = tool, text = Tools.body(tool))
            val c = Chat("c", "").with(e).with(Entry(parent = e.id, kind = Entry.Kind.SAY, text = "Your choice", turn = "turn"))
            val synced = Sync.merge(Chat("c", "", updatedAt = 0), JSONObject(Sync.shared(c)))
            assertEquals("", synced.pendingQuestions()?.tool?.output)
            assertEquals("Question · When?", synced.summary)
            val history = History(chats, { true }, { false })
            val result = history.of(synced).first.filterIsInstance<ChatMessage.ToolResult>().single()
            assertEquals("call", result.callId)
            assertEquals(Questions.RECEIPT, result.output)
            val answered = synced.with(Entry(parent = synced.leaf, kind = Entry.Kind.OWNER, text = "Explain"))
            assertNull(answered.pendingQuestions())
            assertEquals(e.id, answered.branch(synced.leaf!!).pendingQuestions()?.id)
            assertNull(synced.with(Entry(parent = synced.leaf, kind = Entry.Kind.PROBLEM, text = "Stopped")).pendingQuestions())
        } finally { chats.db.close(); root.deleteRecursively() }
    }
}
