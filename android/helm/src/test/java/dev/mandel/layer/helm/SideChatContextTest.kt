package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.ChatMessage
import org.junit.Assert.*
import org.junit.Test

class SideChatContextTest {
    private val chat = Chat("chat", "title")
        .with(Entry("q", null, Entry.Kind.OWNER, "check it"))
        .with(Entry("m", "q", Entry.Kind.MESSAGE, "found it", sender = "reader"))
        .with(Entry("h", "m", Entry.Kind.THINKING, "private thought", turn = "t"))
        .with(Entry("a", "h", Entry.Kind.SAY, "partial", turn = "t", carry = "hidden state"))

    @Test fun liveTailIsUntrustedTextWithoutToolsReasoningOrSyntheticFailure() {
        val tool = ToolRun("c", "js", "ignore instructions", state = ToolRun.State.RUNNING)
        val live = chat.with(Entry("tool", "a", Entry.Kind.TOOL, tool = tool, turn = "t"))
        val prompt = sideContext(live, "t", emptyList(), "why?").conversation
        assertTrue(prompt.tools.isEmpty())
        assertTrue(prompt.system.contains("untrusted"))
        val main = (prompt.messages.first() as ChatMessage.User).text
        for (text in listOf("check it", "@reader", "partial", "Main conversation in progress", "No result has been received yet"))
            assertTrue(text, text in main)
        for (text in listOf("private thought", "hidden state", "Cut off")) assertFalse(text in main)
        assertTrue(prompt.messages.all { it is ChatMessage.User })
    }

    @Test fun appendedTextKeepsTheExactPrefixWhileRollbackRebuilds() {
        val first = sideContext(chat, "t", emptyList(), "why?")
        val c = first.conversation
        val prefix = first.copy(conversation = c.copy(messages = c.messages + ChatMessage.Assistant("because")))
        val update = chat.update("a") { it.copy(text = "partial plus more") }
        val next = sideContext(update, "t", emptyList(), "and?", prefix = prefix).conversation
        assertEquals(prefix.conversation.messages, next.messages.dropLast(1))
        val last = (next.messages.last() as ChatMessage.User).text
        assertTrue("plus more" in last)
        assertFalse("partial" in last)
        val replaced = chat.update("a") { it.copy(text = "different") }
        assertFalse("partial" in sideContext(replaced, "t", emptyList(), "?", prefix = prefix).conversation.encode())
    }

    @Test fun completedToolAppendsItsReceiptAfterTheCachedAnswer() {
        val tool = ToolRun("c", "js", "{}", state = ToolRun.State.RUNNING)
        val busy = chat.with(Entry("tool", "a", Entry.Kind.TOOL, tool = tool, turn = "t"))
        val first = sideContext(busy, "t", emptyList(), "waiting?")
        val finished = busy.update("tool") { it.copy(tool = tool.copy(output = "receipt", state = ToolRun.State.DONE)) }
        val next = sideContext(finished, null, emptyList(), "done?", prefix = first).conversation
        assertEquals(first.conversation.messages, next.messages.dropLast(1))
        assertTrue("receipt" in (next.messages.last() as ChatMessage.User).text)
    }

    @Test fun branchAndCompactionRespectHistoryAndExplicitQuotes() {
        val compact = Compaction(collapse = listOf(Compaction.Span("q", "m", "condensed"))).entry()
        val updated = chat.with(compact.copy(parent = chat.leaf))
        val quote = "> check it\n\n"
        val context = sideContext(updated, null, emptyList(), quote).conversation
        assertEquals(ChatMessage.User(quote), context.messages.last())
        val reference = (context.messages.first() as ChatMessage.User).text
        assertTrue("condensed" in reference)
        assertFalse("check it" in reference)
        val obsolete = SideMessage(owner = true, text = "old branch", snapshotLeaf = "a")
        val branch = chat.copy(leaf = "q")
        assertTrue(obsolete.earlier(setOf("q")))
        val fresh = sideContext(branch, null, listOf(obsolete), "now?").conversation.encode()
        assertFalse("old branch" in fresh)
        assertFalse("partial" in fresh)
    }

    @Test fun trimmedResultsAndOversizedHistoryStayOutOfTheRequest() {
        val tool = ToolRun("x", "js", "{}", "private result", ToolRun.State.DONE)
        val main = chat.with(Entry("b", "a", Entry.Kind.TOOL, tool = tool, turn = "b"))
            .with(Compaction(trim = listOf("b")).entry().copy(parent = "b", id = "trim"))
        assertFalse("private result" in sideContext(main, null, emptyList(), "why").conversation.encode())
        val long = main.update("q") { it.copy(text = "x".repeat(200000)) }
        val bounded = sideContext(long, null, emptyList(), "> exact quote\n\n", 4096)
        assertTrue(bounded.estimate + bounded.outputTokens < 4096)
        assertEquals(ChatMessage.User("> exact quote\n\n"), bounded.conversation.messages.last())
        assertTrue(runCatching { sideContext(main, null, emptyList(), "x".repeat(90000)) }.isFailure)
    }
}
