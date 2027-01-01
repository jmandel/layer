package dev.mandel.layer.helm

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class SideChatDbTest {
    private val dir = Files.createTempDirectory("sides").toFile()
    private val file = File(dir, "helm.db")
    private var db = ChatDb(file, dir)
    private val root = Chat("root", "Main").with(Entry("q", null, Entry.Kind.OWNER, "hello"))
    private val anchor = SideAnchor("q", null, "hello")
    private val thread = SideThread("root", "one", "First", draft = "private draft", draftAnchor = anchor,
        unread = true, generation = 3, handoff = "proposal", usage = SideUsage("model", 10, 4, 2, 19, 10, "stop"),
        messages = listOf(SideMessage(owner = true, text = "sidequestion", anchor = anchor, snapshotLeaf = "q"),
            SideMessage(owner = false, text = "sideanswer", status = STREAMING)))

    @After fun cleanup() { db.close(); dir.deleteRecursively() }

    @Test fun v8MigrationAndRestartPreserveDraftsAndInterruptIncompleteAnswers() {
        db.write(null, root)
        db.db {
            execSQL("drop table side_messages")
            execSQL("drop table side_threads")
            version = 8
        }
        db.close()
        db = ChatDb(file, dir)
        assertEquals(19, db.db { version })
        db.saveSide(thread)
        db.saveSide(thread.copy(sideId = "two", archivedAt = 100, updatedAt = thread.updatedAt + 1))
        db.close()
        db = ChatDb(file, dir)
        val restored = db.sideThreads("root")
        assertEquals(listOf("two", "one"), restored.map { it.sideId })
        assertEquals(100L, restored.first().archivedAt)
        assertEquals(thread.copy(messages = listOf(thread.messages.first(), thread.messages.last().copy(status = "Interrupted"))),
            restored.last())
        assertEquals(root, db.read("root")!!.copy(seenAt = 0))
    }

    @Test fun lookupCanReadSideChatsAndBrowserTabsWhileSyncExcludesSideChats() {
        db.write(null, root)
        db.saveSide(thread)
        assertEquals(0L, db.db { count("select count(*) from entries_fts where entries_fts match 'sidequestion'") })
        assertEquals(listOf(root.head), db.heads())
        for (name in listOf("SIDE_THREADS", "side_messages", "Browser_Tabs", "tab_cards")) {
            val result = Lookup.answer(file, "select * from main.[$name]", JSONArray())
            assertFalse(name, JSONObject(result).has("error"))
        }
        assertFalse(Sync.shared(db.read("root")!!).contains("sidequestion"))
        val copy = File(dir, "one.db")
        db.only(root.id, copy)
        SQLiteDatabase.openOrCreateDatabase(copy, null).use {
            assertEquals(1L, it.count("select count(*) from side_threads where chat_id='root'"))
            assertEquals(2L, it.count("select count(*) from side_messages where chat_id='root'"))
            it.version = 8
        }
        db.only(root.id, copy)
        SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READONLY).use {
            assertEquals(19, it.version)
            assertEquals(1L, it.count("select count(*) from side_threads where chat_id='root'"))
        }
    }

    @Test fun deletionIsScopedAndParentDeletionCascadesThroughWorkers() {
        val child = Chat("child", "Worker", agent = AgentLink("root", "root", "reader", AgentKind.DIRECT, "read"))
        db.write(null, root)
        db.write(null, child)
        db.saveSide(thread)
        db.saveSide(thread.copy(chatId = child.id))
        db.saveSide(thread.copy(sideId = "two", archivedAt = 10))
        db.deleteSide("root", "one")
        assertEquals("two", db.sideThreads("root").single().sideId)
        assertEquals(2, db.sideThreads("child").single().messages.size)
        db.delete("root")
        db.db {
            assertEquals(0L, count("select count(*) from side_threads"))
            assertEquals(0L, count("select count(*) from side_messages"))
        }
    }
}
