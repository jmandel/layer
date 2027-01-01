package dev.mandel.layer.helm.web

import dev.mandel.layer.helm.AgentKind
import dev.mandel.layer.helm.AgentLink
import dev.mandel.layer.helm.Chat
import dev.mandel.layer.helm.ChatDb
import dev.mandel.layer.helm.Entry
import dev.mandel.layer.helm.Run
import dev.mandel.layer.helm.count
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

class BrowserTabsTest {
    private val tab = BrowserTabSummary("a", "chat", "https://www.example.org/form", "Form", loading = false, usedAt = 100)
    private val card = TabCard("1", "chat", "step", "a", TabCard.Kind.REVIEW, "Check it", tab.url, tab.title, false, 1)

    @Test fun theTabToOpenOnGoesByWhatTheOwnerAskedFor() {
        val used = tab.copy(id = "used", usedAt = 900)
        val viewed = tab.copy(id = "viewed", viewedAt = 500)
        val older = tab.copy(id = "older", viewedAt = 300)
        val asked = tab.copy(id = "asked", handoffAt = 600, handoffReason = "Sign in")
        val askedBefore = tab.copy(id = "before", handoffAt = 550, handoffReason = "Pay")
        val all = listOf(older, used, askedBefore, viewed, asked)
        assertEquals("older", pickTab(all, "older"))
        assertEquals("asked", pickTab(all))
        assertEquals("A tab that's gone doesn't count", "asked", pickTab(all, "gone"))
        assertEquals("before", pickTab(all - asked))
        assertEquals("Once it's been seen it's a tab like the others", "asked",
            pickTab(listOf(viewed, asked.copy(viewedAt = 650))))
        assertEquals("viewed", pickTab(listOf(viewed.copy(viewedAt = 700), asked.copy(viewedAt = 650))))
        assertEquals("viewed", pickTab(listOf(older, used, viewed)))
        assertEquals("used", pickTab(listOf(tab, used)))
        assertEquals("used", pickTab(listOf(used, tab.copy(id = "broken", crashed = true, usedAt = 999))))
        assertEquals("broken", pickTab(listOf(tab.copy(id = "broken", crashed = true))))
        assertNull(pickTab(emptyList(), "gone"))
    }

    @Test fun cardsSayHowTheirPageStands() {
        val run = Run("chat", 50, "Reading", statusAt = 0)
        assertEquals(TabCardStatus.Reopens, tabCardStatus(null, run))
        assertEquals(TabCardStatus.Reopens, tabCardStatus(tab.copy(asleep = true), run))
        assertEquals("It still waits while it sleeps", TabCardStatus.NeedsYou,
            tabCardStatus(tab.copy(asleep = true, ownerControl = true, handoffReason = "Sign in"), null))
        assertEquals(TabCardStatus.You, tabCardStatus(tab.copy(ownerControl = true), null))
        assertEquals(TabCardStatus.Open, tabCardStatus(tab.copy(ownerControl = true, onLoan = true), null))
        assertEquals(TabCardStatus.Live, tabCardStatus(tab, run))
        assertEquals(TabCardStatus.Open, tabCardStatus(tab, run.copy(startedAt = 101)))
        assertNull(tabCardStatus(tab, null).label)
        assertEquals("example.org", cardHost(tab.url))
        assertEquals("Web page", cardHost("nowhere"))
    }

    @Test fun onlyTheNewestCardOfATabIsWhole() {
        fun entry(id: String, kind: Entry.Kind) = Entry(id, null, kind, id)
        val path = listOf(entry("q1", Entry.Kind.OWNER), entry("s1", Entry.Kind.TOOL), entry("s2", Entry.Kind.TOOL), entry("a1", Entry.Kind.SAY),
            entry("q2", Entry.Kind.OWNER), entry("s3", Entry.Kind.TOOL))
        val cards = listOf(card.copy(id = "1", entryId = "s1"), card.copy(id = "2", entryId = "s2", tabId = "b"),
            card.copy(id = "3", entryId = "s3"), card.copy(id = "4", entryId = "elsewhere", tabId = "b"))
        val rows = tabCardRows(path, cards)
        assertEquals("Under the answer, or under the step until there is one", setOf("a1", "s3"), rows.keys)
        assertEquals(listOf("1" to false, "2" to true), rows.getValue("a1").map { it.card.id to it.full })
        assertEquals(listOf("3" to true), rows.getValue("s3").map { it.card.id to it.full })
        assertTrue("On its own branch it's the newest", tabCardRows(path.take(4), cards).getValue("a1").all { it.full })
        assertTrue(tabCardRows(path, emptyList()).isEmpty())
    }

    @Test fun returningResumesOnlyAfterAHandoffWithNothingGoingOn() {
        assertTrue(resumesAfterReturn(handedOff = true, working = false, asking = false))
        assertFalse(resumesAfterReturn(handedOff = false, working = false, asking = false))
        assertFalse(resumesAfterReturn(handedOff = true, working = true, asking = false))
        assertFalse(resumesAfterReturn(handedOff = true, working = false, asking = true))
        assertEquals("Done, back to you.", HANDED_BACK)
    }

    @Test fun popupsChangeHandsWithTheirOpener() {
        val child = tab.copy(id = "b", openerId = "a")
        val nested = tab.copy(id = "c", openerId = "b")
        val orphan = tab.copy(id = "d", openerId = "closed")
        val all = listOf(tab, child, nested, orphan)
        for (id in listOf("a", "b", "c")) assertEquals(setOf("a", "b", "c"), controlGroup(all, id))
        assertEquals(setOf("d"), controlGroup(all, "d"))
        assertTrue(controlGroup(all, "gone").isEmpty())
    }

    @Test fun sleepingTabsAreToldApartAndStayPrivate() {
        assertTrue(tab.copy(asleep = true).toJson(redactForAgent = true).getBoolean("asleep"))
        assertFalse(tab.toJson(redactForAgent = true).has("asleep"))
        val owned = tab.copy(asleep = true, ownerControl = true).toJson(redactForAgent = true)
        assertTrue(owned.getBoolean("asleep"))
        assertFalse(owned.has("url") || owned.has("title"))
    }

    @Test fun aLoanIsNotRemembered() {
        assertFalse(tab.copy(ownerControl = true, onLoan = true).kept().ownerControl)
        val taken = tab.copy(ownerControl = true, handoffReason = "Sign in", handoffAt = 4, viewedAt = 3, position = 2, openerId = "x").kept()
        assertEquals(tab.copy(ownerControl = true, handoffReason = "Sign in", handoffAt = 4, viewedAt = 3, position = 2, asleep = true), taken)
    }
}

@RunWith(RobolectricTestRunner::class)
class BrowserTabStoreTest {
    private val dir = Files.createTempDirectory("tabs").toFile()
    private val file = File(dir, "helm.db")
    private var db = ChatDb(file, dir)
    private val tab = BrowserTabSummary("a", "root", "https://example.org/", "Example", loading = false, usedAt = 10,
        ownerControl = true, asleep = true, viewedAt = 20, handoffReason = "Sign in", handoffAt = 30, position = 1)
    private val card = TabCard("card", "root", "step", "a", TabCard.Kind.HANDOFF, "Sign in", tab.url, tab.title, false, 40)

    @After fun cleanup() { db.close(); dir.deleteRecursively() }

    private fun chats() {
        db.write(null, Chat("root", "Main"))
        db.write(null, Chat("child", "Reader", agent = AgentLink("root", "root", "reader", AgentKind.DIRECT, "read")))
        db.write(null, Chat("other", "Other"))
    }

    @Test fun versionSeventeenGainsTabsThatOutliveARestart() {
        chats()
        db.db {
            execSQL("drop table browser_tabs")
            execSQL("drop table tab_cards")
            version = 17
        }
        db.close()
        db = ChatDb(file, dir)
        assertEquals(19, db.db { version })
        val first = tab.copy(id = "b", chatId = "other", position = 0, ownerControl = false, handoffReason = null, handoffAt = 0)
        db.browserTabs.write(listOf(tab, first))
        db.browserTabs.add(card)
        db.close()
        db = ChatDb(file, dir)
        assertEquals("In their order, and as they were left", listOf(first, tab), db.browserTabs.load())
        assertEquals(listOf(card), db.browserTabs.cards("root"))
        db.browserTabs.write(listOf(first))
        assertEquals("A closed one is gone", listOf(first), db.browserTabs.load())
        val copy = File(dir, "export.db")
        db.only("root", copy)
        android.database.sqlite.SQLiteDatabase.openDatabase(copy.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use {
            assertEquals(0L, it.count("select count(*) from sqlite_master where name like 'browser_tabs%' or name like 'tab_cards%'"))
        }
    }

    @Test fun deletedChatsAndClearedDataLeaveNothing() {
        chats()
        val all = listOf(tab, tab.copy(id = "b", chatId = "child"), tab.copy(id = "c", chatId = "other"))
        db.browserTabs.write(all)
        for (chat in listOf("root", "child", "other")) db.browserTabs.add(card.copy(id = chat, chatId = chat))
        db.delete("root")
        assertEquals(listOf("c"), db.browserTabs.load().map { it.id })
        assertTrue(db.browserTabs.cards("root").isEmpty() && db.browserTabs.cards("child").isEmpty())
        db.browserTabs.write(all)
        assertEquals("A late write doesn't bring them back", listOf("c"), db.browserTabs.load().map { it.id })
        assertTrue(runCatching { db.browserTabs.add(card) }.isFailure)
        db.browserTabs.save(all)
        db.browserTabs.clear()
        Thread.sleep(700)
        assertTrue(db.browserTabs.load().isEmpty())
        assertTrue(db.browserTabs.cards("other").isEmpty())
    }

    @Test fun aStepHasOneCardForATab() {
        chats()
        db.browserTabs.add(card)
        val revision = db.browserTabs.revision.value
        db.browserTabs.add(card.copy(id = "again", kind = TabCard.Kind.REVIEW, note = "Look"))
        db.browserTabs.add(card.copy(id = "later", entryId = "next", createdAt = 50))
        assertEquals(listOf("again", "later"), db.browserTabs.cards("root").map { it.id })
        assertEquals(revision + 2, db.browserTabs.revision.value)
    }

    @Test fun savesAreWrittenTogetherAndTheLastWins() {
        chats()
        db.browserTabs.save(listOf(tab))
        db.browserTabs.save(listOf(tab.copy(title = "Newer")))
        assertTrue(db.browserTabs.load().isEmpty())
        Thread.sleep(900)
        assertEquals("Newer", db.browserTabs.load().single().title)
    }
}
