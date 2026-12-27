package dev.mandel.layer.helm

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class ChatManagementTest {
    private val root = Files.createTempDirectory("chatManagement").toFile()
    private val db = ChatDb(root.resolve("helm.db"), root.resolve("chats2"))
    private val store = Store(db)

    @After fun close() {
        db.close()
        root.deleteRecursively()
    }

    @Test fun renameAndOrganizationPreserveActivityAndPersist() {
        val id = "organize"
        store.add(Chat(id, "Before", updatedAt = 42))
        for (invalid in listOf("  ", "x".repeat(121))) {
            assertTrue(runCatching { store.rename(id, invalid) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals("Before", store.chat(id)!!.title)
        store.rename(id, "  New title  ")
        store.setPinned(id, true)
        store.flush()
        val pinned = db.read(id)!!
        assertEquals("New title", pinned.title)
        assertEquals(42L, pinned.updatedAt)
        assertNotNull(pinned.pinnedAt)
        assertEquals(pinned.pinnedAt, db.heads().single().pinnedAt)

        store.setArchived(id, true)
        store.flush()
        val archived = db.read(id)!!
        assertNull(archived.pinnedAt)
        assertNotNull(archived.archivedAt)
        assertEquals(archived.archivedAt, db.heads().single().archivedAt)
        store.setPinned(id, true)
        assertNull(store.chat(id)!!.archivedAt)
        assertNotNull(store.chat(id)!!.pinnedAt)
        store.setPinned(id, false)
        assertNull(store.chat(id)!!.pinnedAt)
        store.setArchived(id, true)
        store.setArchived(id, false)
        store.flush()
        assertNull(db.read(id)!!.archivedAt)
        assertEquals(42L, store.list.value!!.single().updatedAt)
    }

    @Test fun pinnedFirstAndArchivedSearchable() = runBlocking {
        val chats = listOf(
            Chat("a", "Hidden receipt", updatedAt = 90, archivedAt = 12),
            Chat("b", "Earlier pin", updatedAt = 80, pinnedAt = 2),
            Chat("c", "Later pin", updatedAt = 10, pinnedAt = 7),
            Chat("d", "Recent", updatedAt = 100),
            Chat("e", "Older", updatedAt = 20),
        )
        chats.forEach { db.write(null, it) }
        val heads = db.heads()
        val sections = chatSections(heads, searching = false)
        assertEquals(listOf("c", "b", "d", "e"), (sections.pinned + sections.recent).map { it.id })
        assertEquals("a", sections.archived.single().id)
        val matches = chatSections(db.search(heads, "receipt"), searching = true)
        assertTrue(matches.archived.isEmpty())
        val match = matches.recent.single()
        assertEquals("a", match.id)
        assertTrue(chatMetaSegments(match, null, 100).any { it.text == "Archived" })
    }

    @Test fun scratchFollowsBranchAndDeletionRemovesAllVersionsOnlyInThisChat() {
        fun Chat.step(id: String, parent: String?) =
            with(Entry(id, parent, Entry.Kind.TOOL, tool = ToolRun(id, "js", "{}")))
        val chat = Chat("one", "").step("a", null).step("b", "a").step("c", "a")
        val other = chat.copy(id = "two")
        ScratchStore(root.resolve("scratch.db")).use { scratch ->
            fun change(entry: String, key: String, json: String?, c: Chat = chat) {
                scratch.call(c, entry, JSONObject().put("action", if (json == null) "remove" else "put")
                    .put("key", key).put("json", json))
            }
            change("a", "z", "1")
            change("b", "z", "2")
            change("c", "z", "3")
            change("a", "a", "null")
            change("b", "a", null)
            change("a", "z", "4", other)
            val branch = chat.copy(leaf = "b")
            assertEquals(listOf("a" to "null", "z" to "3"), scratch.chatEntries(chat))
            assertEquals(listOf("z" to "2"), scratch.chatEntries(branch))
            scratch.deleteChatKey(chat.id, "z")
            assertTrue(scratch.chatEntries(branch).isEmpty())
            assertEquals(listOf("a" to "null"), scratch.chatEntries(chat))
            assertEquals(listOf("z" to "4"), scratch.chatEntries(other))
        }
    }

    @Test fun activityGroupsCardsAndCountsAgents() {
        assertNull(activitySummary(true, 0, 0, 0))
        assertNull(activitySummary(false, 0, 2, 0))
        assertNull(activitySummary(false, 1, 0, 0))
        assertEquals("1 watch · 2 agents working", activitySummary(true, 0, 2, 0))
        assertEquals("1 watch · 1 wait · 1 agent waiting", activitySummary(true, 1, 0, 1))
        assertEquals("2 waits", activitySummary(false, 2, 0, 0))
    }

    @Test fun exportFormatsEachTurnAndKeepsStepsOutOfAnswers() {
        val path = listOf(
            Entry("a", null, Entry.Kind.OWNER, "Check"),
            Entry("b", "a", Entry.Kind.TOOL, tool = ToolRun("t", "js",
                """{"about":"Inspect","code":"print(5)"}""", "5", ToolRun.State.DONE)),
            Entry("c", "b", Entry.Kind.SAY, "Five"),
            Entry("d", "c", Entry.Kind.OWNER, "Again"),
            Entry("e", "d", Entry.Kind.SAY, "Still five"),
        )
        val full = chatTranscript(path)
        assertEquals(TurnSlice.from(path, 0, 2).wholeTurn() + "\n\n" + TurnSlice.from(path, 3, 4).wholeTurn(), full)
        assertTrue("**Steps**\n### Inspect" in full)
        assertTrue("Output:\n5" in full)
        assertEquals("Five\n\nStill five", chatTranscript(path, answersOnly = true))
        assertEquals("", chatTranscript(emptyList()))
    }
}
