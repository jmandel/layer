package dev.mandel.layer.helm

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

class BoardPresentationTest {
    @Test fun rosterCountsAreOrderedAndOnlyWorkingAndWaitingAreActive() {
        fun group(vararg states: MemberState) = GroupSummary(members = states.mapIndexed { i, state ->
            AgentMember("root", "id$i", "root", "agent$i", AgentKind.SWARM, "read", state, 1, null, true)
        })
        val roster = group(MemberState.Killed, MemberState.Waiting, MemberState.Working, MemberState.Stopped, MemberState.Working)
        assertEquals("2 working · 1 waiting · 1 stopped · 1 killed", roster.counts())
        assertEquals("2 working · 1 waiting", roster.counts(activeOnly = true))
        assertTrue(group(MemberState.Waiting).active)
        assertFalse(group(MemberState.Killed, MemberState.Stopped).active)
        assertFalse(group().active)
    }

    @Test fun companionAvoidsRepeatingTheChatTitleAndPreservesCustomSwarmNames() {
        val summary = GroupSummary(title = "Project")
        assertEquals("Project", summary.boardTitle("Project", companion = false))
        assertEquals("Swarm Board", summary.boardTitle("Project", companion = true))
        assertEquals("Reviewers", summary.copy(title = "Reviewers").boardTitle("Project", companion = true))
        assertEquals("Swarm Board", GroupSummary().boardTitle(null, companion = true))
    }

    @Test fun usageAddsMicrosBeforeRounding() {
        val usage = BoardUsage(1200, 61_000) + BoardUsage(34, 64_000)
        assertEquals("1,234 tokens · $0.13", usage.label)
        assertEquals("$0.00", BoardUsage().cost)
    }

    @Test fun highlightWholeMentionsIncludingAtSign() {
        val text = "📌 @Foo-2, a@host.org (@all) @parent @one_two @ @${"x".repeat(25)}"
        assertEquals(listOf("@Foo-2", "@all", "@parent", "@one_two"), mentionSpans(text).map { text.substring(it) })
    }

    @Test fun latestPreviewCollapsesWhitespaceAndLabelsOwner() {
        val row = AgentMessage("root", 7, "id", "reader", "board", "  first\n  second  ", 0)
        assertEquals("id", row.conversationId)
        assertEquals("root", row.copy(senderId = "owner").conversationId)
        assertEquals("root", row.copy(senderId = "root").conversationId)
        assertEquals("@reader · first second", row.preview())
        assertEquals("You · first second", row.copy(senderId = "owner", sender = "owner").preview())
    }
}

@RunWith(RobolectricTestRunner::class)
class BoardProjectionTest {
    private val dir = Files.createTempDirectory("board-projection").toFile()
    private val db = ChatDb(File(dir, "helm.db"), dir)
    private val store = Store(db)
    private val swarm = store.swarm
    private val root = Chat("root", "Coordinator", tokensIn = 10, spent = 100)
    private val child = Chat("child", "reader", tokensOut = 20, spent = 200,
        agent = AgentLink(root.id, root.id, "reader", AgentKind.SWARM, "read"))

    @After fun close() {
        db.close()
        dir.deleteRecursively()
    }

    @Test fun ownerFeedIsLiveOrderedAndPrivateMessagesStayOffWorkerBoard() {
        db.write(null, root)
        val feed = swarm.observeBoard(root.id)
        assertTrue(feed.value.isEmpty())
        swarm.register(child, root.title, "read")
        assertEquals("coordinator", feed.value.single().sender)
        swarm.postBoard(root.id, child.id, "ready")
        assertEquals("reader", feed.value.last().sender)
        swarm.postBoard(root.id, root.id, "continue", fromOwner = true)
        assertEquals("You", feed.value.last().byline)
        swarm.postMessage(root.id, root.id, "direct", child.id, "private")
        assertEquals(child.id, feed.value.last().recipientId)
        swarm.postMessage(root.id, child.id, "direct", root.id, "reply")
        assertEquals(root.id, feed.value.last().recipientId)
        swarm.postBoard("other", "other", "unrelated")
        assertEquals((1..5).toList(), feed.value.map { it.seq })
        assertEquals(listOf(1, 2, 3), swarm.readBoard(root.id).map { it.seq })
        assertEquals(feed.value, SwarmStore(db).observeBoard(root.id).value)
        swarm.setMemberState(root.id, child.id, MemberState.Waiting)
        assertEquals("1 waiting", swarm.activeGroups.value.getValue(root.id).counts())
        swarm.setMemberState(root.id, child.id, MemberState.Stopped)
        assertTrue(swarm.activeGroups.value.isEmpty())
    }

    @Test fun usageOverridesPersistedChargesWithOpenChatsAndIncludesClosedChildren() {
        db.write(null, root)
        swarm.register(child, root.title, "read")
        db.write(null, child.copy(id = "second", agent = child.agent!!.copy(name = "second")))
        db.write(null, Chat("other", "Other", spent = 999))
        store.edit(child.id, save = false) { it.copy(tokensIn = 3, spent = 250) }
        assertEquals(BoardUsage(53, 550), store.childUsageSummary(root.id))
    }
}
