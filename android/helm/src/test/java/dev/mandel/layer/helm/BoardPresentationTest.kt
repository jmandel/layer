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
        assertEquals("2 working · 1 waiting · 1 idle · 1 killed", roster.counts())
        assertEquals("2 working · 1 waiting", roster.counts(activeOnly = true))
        assertTrue(group(MemberState.Waiting).active)
        assertFalse(group(MemberState.Killed, MemberState.Stopped).active)
        assertFalse(group().active)
    }

    private val direct = AgentMember("root", "one", "root", "reader", AgentKind.DIRECT, "read",
        MemberState.Stopped, 1, null, false)
    private val worker = direct.copy(chatId = "two", name = "writer", kind = AgentKind.SWARM)

    @Test fun defaultTabAndTitleDistinguishDirectHistoryFromSwarmPosts() {
        val agents = GroupSummary(title = "Project", members = listOf(direct), lastSeq = 2)
        assertEquals("Agents", agents.boardTitle("Project"))
        assertEquals(BoardTab.Agents, agents.defaultTab)
        assertTrue(agents.liveSwarm.isEmpty())
        val mixed = agents.copy(members = listOf(direct, worker))
        assertEquals("Agents & board", mixed.boardTitle("Project"))
        assertEquals("Reviewers", mixed.copy(title = "Reviewers").boardTitle("Project"))
        assertEquals(BoardTab.Messages, mixed.defaultTab)
        assertEquals(BoardTab.Agents, mixed.copy(lastSeq = 0).defaultTab)
        assertEquals(listOf(worker), mixed.liveSwarm)
        assertTrue(mixed.copy(generation = 2).liveSwarm.isEmpty())
        assertTrue(mixed.copy(members = listOf(worker.copy(state = MemberState.Killed))).liveSwarm.isEmpty())
    }

    @Test fun activeFilterPreservesOrderAndIncludesWaitingWorkers() {
        val working = direct.copy(state = MemberState.Working)
        val waiting = worker.copy(state = MemberState.Waiting)
        val finished = listOf(direct.copy(chatId = "old"), worker.copy(chatId = "gone", state = MemberState.Killed))
        val group = GroupSummary(members = listOf(waiting) + finished + working)
        assertEquals(group.allocated, group.roster(false))
        assertEquals(listOf(waiting, working), group.roster(true))
        assertTrue(group.copy(members = finished).roster(true).isEmpty())
    }

    @Test fun privateHeadersDependOnDeliveryChannelNotMentions() {
        val child = AgentLink("root", "root", "rose", AgentKind.DIRECT, "task")
        assertEquals(MessageHeader("@rose → coordinator", true), messageHeader(null, "rose", "direct"))
        assertEquals(MessageHeader("@parent → @rose", true), messageHeader(child, "parent", "direct"))
        assertEquals(MessageHeader("@rose · Board"), messageHeader(null, "rose", "board"))
        assertEquals(MessageHeader("Helm"), messageHeader(null, "Helm", "board"))
        val post = AgentMessage("root", 42, "id", "rose", "board", "@parent", 0)
        assertEquals("Board #42", post.badge)
        assertEquals("Private #42", post.copy(channel = "direct").badge)
        assertEquals("84,000 tokens", BoardUsage(84000).label)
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

    @Test fun finishedDirectRosterSurvivesReopeningTheThreadAndDatabase() {
        db.write(null, root)
        val observed = swarm.groupSummary(root.id)
        for (state in listOf(MemberState.Stopped, MemberState.Killed)) {
            val name = state.name.lowercase()
            val link = AgentLink(root.id, root.id, name, AgentKind.DIRECT, "read")
            swarm.register(child.copy(id = name, agent = link), root.title, "read")
            swarm.setMemberState(root.id, name, state)
        }
        val history = observed.value
        assertTrue(swarm.activeGroups.value.isEmpty())
        assertEquals(setOf(MemberState.Stopped, MemberState.Killed), history.members.map { it.state }.toSet())
        assertEquals(history, swarm.groupSummary(root.id).value)
        val reopened = ChatDb(File(dir, "helm.db"), dir)
        try {
            val restored = SwarmStore(reopened).groupSummary(root.id).value
            assertEquals(history, restored)
            assertEquals("2 agents", activitySegments(emptyList(), restored, idle = true).single().full)
        } finally {
            reopened.close()
        }
    }

    @Test fun ownerFeedIsLiveOrderedAndPrivateMessagesStayOffWorkerBoard() {
        db.write(null, root)
        val feed = swarm.observeBoard(root.id)
        assertTrue(feed.value.isEmpty())
        swarm.register(child, root.title, "read")
        assertEquals("coordinator", feed.value.single().sender)
        swarm.postBoard(root.id, child.id, "ready")
        assertEquals("reader", feed.value.last().sender)
        swarm.postBoardAsOwner(root.id, "continue")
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
