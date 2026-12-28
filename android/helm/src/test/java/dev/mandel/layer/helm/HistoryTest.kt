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
    @Test fun deeplyFrozenObservationBinding() = kotlinx.coroutines.runBlocking {
        val wake = WatchWake("chat", "id", "Update", "match", org.json.JSONArray("""[{"nested":{"n":1}}]"""))
        val js = JsSession({ File("src/main/assets/prelude.js").readText() + wake.binding() }) { _, _ -> error("no tools") }
        try {
            assertEquals("true", js.run("""
                print([watchWake, watchWake.observations, watchWake.observations[0].nested].every(Object.isFrozen))
            """, 3000) {})
        } finally { js.close() }
    }

    @Test fun automaticContextIsBudgetedWithoutChangingHistory() {
        val root = Files.createTempDirectory("live-history").toFile()
        val chats = Chats(object : ContextWrapper(null) { override fun getFilesDir(): File = root })
        try {
            val history = History(chats, { true }, { false })
            val chat = Chat("c", "").with(Entry(parent = null, kind = Entry.Kind.OWNER, text = "Wait"))
            val event = WatchWake("c", "token", "Wait", "match", org.json.JSONArray("""[{"status":"Complete"},{"status":"Next"}]"""))
            val ordinary = history.request(chat, "system", emptyList(), null, null, 10000)
            val resumed = history.request(chat, "system", emptyList(), null, null, 10000, wake = event)
            assertTrue(resumed.estimate > ordinary.estimate)
            assertTrue("untrusted" in resumed.encoded.decodeToString())
            assertTrue("Complete" in resumed.encoded.decodeToString())
            assertFalse("Complete" in ordinary.encoded.decodeToString())
            assertEquals(1, chat.path.size)
            assertEquals(2, event.json().getJSONArray("observations").length())
            assertTrue("watchWake" in resumed.encoded.decodeToString())
        } finally { chats.db.close(); root.deleteRecursively() }
    }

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
