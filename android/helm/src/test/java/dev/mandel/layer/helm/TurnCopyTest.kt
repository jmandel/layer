package dev.mandel.layer.helm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnCopyTest {
    @Test
    fun extractsWholeTurnAndFormatsSingleVsMultiPartCleanly() {
        val path = listOf(
            Entry("q1", null, Entry.Kind.OWNER, "Check status"),
            Entry("th1", "q1", Entry.Kind.THINKING, "Need to inspect endpoint", turn = "t1"),
            Entry("comp", "th1", Entry.Kind.TOOL, turn = "t1", tool = ToolRun("c0", Compactor.NAME, "{}", "Done", ToolRun.State.DONE)),
            Entry(
                "tl1",
                "comp",
                Entry.Kind.TOOL,
                turn = "t1",
                tool = ToolRun("c1", "js", """{"about":"Fetching status","code":"print(http('https://example.org'))"}""", "ok 200", ToolRun.State.DONE),
            ),
            Entry("s1", "tl1", Entry.Kind.SAY, "Service is up.", turn = "t1"),
        )
        val slice = TurnSlice.from(path, questionIndex = 0, endIndex = 4)
        assertEquals(listOf(TurnPart.PROMPT, TurnPart.THINKING, TurnPart.STEPS, TurnPart.ANSWER), slice.available)
        assertEquals(setOf(TurnPart.ANSWER), slice.defaultSelection())

        // Single selected part omits wrapper headings.
        assertEquals("Service is up.", slice.format(setOf(TurnPart.ANSWER)))
        assertEquals("Check status", slice.format(setOf(TurnPart.PROMPT)))

        // Multi-part formatting adds clear Markdown headings and excludes internal compactor tool.
        val whole = slice.wholeTurn()
        assertTrue(whole.contains("**You**\nCheck status"))
        assertTrue(whole.contains("**Thinking**\nNeed to inspect endpoint"))
        assertTrue(whole.contains("**Steps**\n### Fetching status"))
        assertTrue(whole.contains("print(http('https://example.org'))"))
        assertTrue(whole.contains("Output:\nok 200"))
        assertTrue(whole.contains("**Assistant**\nService is up."))
        assertFalse(Compactor.NAME in whole)

        // Sub-selection of Prompt + Answer skips Thinking and Steps cleanly.
        val qa = slice.format(setOf(TurnPart.PROMPT, TurnPart.ANSWER))
        assertEquals("**You**\nCheck status\n\n**Assistant**\nService is up.", qa)
    }

    @Test
    fun toolOnlyTurnFallsBackDefaultSelectionToAvailableParts() {
        val path = listOf(
            Entry("q1", null, Entry.Kind.OWNER, "Run check"),
            Entry(
                "tl1",
                "q1",
                Entry.Kind.TOOL,
                turn = "t1",
                tool = ToolRun("c1", "js", """{"about":"Checking","code":"print(1)"}""", "1", ToolRun.State.DONE),
            ),
            Entry("p1", "tl1", Entry.Kind.PROBLEM, Agent.STOPPED),
        )
        val slice = TurnSlice.from(path, questionIndex = 0, endIndex = 2)
        assertEquals(listOf(TurnPart.PROMPT, TurnPart.STEPS), slice.available)
        assertEquals(setOf(TurnPart.PROMPT, TurnPart.STEPS), slice.defaultSelection())
        assertTrue(slice.wholeTurn().contains("Run check"))
        assertTrue(slice.wholeTurn().contains("### Checking"))
        assertFalse(Agent.STOPPED in slice.wholeTurn())
    }
}
