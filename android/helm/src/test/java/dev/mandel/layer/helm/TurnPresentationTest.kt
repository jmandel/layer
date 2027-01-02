package dev.mandel.layer.helm

import org.junit.Assert.*
import org.junit.Test

class TurnPresentationTest {
    private fun entry(
        id: String,
        kind: Entry.Kind,
        turn: String = "",
        text: String = "",
        tool: ToolRun? = null,
    ) = Entry(id = id, parent = null, kind = kind, text = text, tool = tool, turn = turn)

    private fun jsTool(id: String, turn: String, about: String) =
        entry(id, Entry.Kind.TOOL, turn = turn, tool = ToolRun("c_$id", "js", """{"about":"$about","code":"x"}""", "", ToolRun.State.DONE))

    private fun trace(kind: String, turnId: String, entryId: String = "", durationMs: Long?) =
        TurnTrace(chatId = "c", turnId = turnId, attempt = 1, kind = kind, entryId = entryId, startedAt = 0L, durationMs = durationMs, outcome = "ok")

    @Test fun foldsThinkingIntoToolsAndTurnEndWithoutLosingAnyBlock() {
        val path = listOf(
            entry("o1", Entry.Kind.OWNER, text = "Does Metcalf have origin bread"),
            entry("th1", Entry.Kind.THINKING, turn = "t1", text = "Let me search first"),
            jsTool("tl1", "t1", "Searching for Metcalf origin bread"),
            entry("th2", Entry.Kind.THINKING, turn = "t2", text = "Now open the bakery site"),
            jsTool("tl2", "t2", "Opening originbreads.com"),
            entry("th3", Entry.Kind.THINKING, turn = "t3", text = "Confirmed both stores"),
            entry("s1", Entry.Kind.SAY, turn = "t3", text = "Yes — Metcalfe's carries Origin Breads."),
        )
        val timings = TurnTimings.from(listOf(
            trace("model", "t1", durationMs = 2_800L),
            trace("tool", "t1", entryId = "tl1", durationMs = 1_340L),
            trace("model", "t2", durationMs = 366L), // rate_limited retry attempt
            trace("model", "t2", durationMs = 2_610L),
            trace("tool", "t2", entryId = "tl2", durationMs = 991L),
            trace("model", "t3", durationMs = 8_100L),
        ))

        val fold = foldThinking(path, live = false, timings = timings)
        assertEquals(setOf("th1", "th2", "th3"), fold.hiddenThinkingIds)
        assertEquals("Let me search first", fold.forTool["tl1"]?.single()?.text)
        assertEquals(2_800L, fold.forTool["tl1"]?.single()?.durationMs)
        assertEquals("Now open the bakery site", fold.forTool["tl2"]?.single()?.text)
        assertEquals(2_976L, fold.forTool["tl2"]?.single()?.durationMs)
        assertEquals("Confirmed both stores", fold.forTurnEnd["s1"]?.single()?.text)
        assertEquals(8_100L, fold.forTurnEnd["s1"]?.single()?.durationMs)

        assertEquals("1s", timings.toolLabel("tl1"))
        assertEquals("<1s", timings.toolLabel("tl2"))
        val summary = timings.turnSummary(path, ownerIndex = 0, endInclusive = path.lastIndex)!!
        assertEquals("14s think · 2s tools", summary.label)
    }

    @Test fun keepsLiveAndInterruptedThinkingVisible() {
        val livePath = listOf(
            entry("o1", Entry.Kind.OWNER, text = "Hi"),
            entry("th1", Entry.Kind.THINKING, turn = "t1", text = "Still reasoning..."),
        )
        assertTrue(foldThinking(livePath, live = true).hiddenThinkingIds.isEmpty())

        val abortedPath = listOf(
            entry("o1", Entry.Kind.OWNER, text = "Hi"),
            entry("th1", Entry.Kind.THINKING, turn = "t1", text = "Started thinking"),
            entry("p1", Entry.Kind.PROBLEM, text = "No connection"),
        )
        assertTrue(foldThinking(abortedPath, live = false).hiddenThinkingIds.isEmpty())
    }

    @Test fun formatsDurationsCompactly() {
        assertEquals("<1s", formatStepDuration(0L))
        assertEquals("<1s", formatStepDuration(23L))
        assertEquals("<1s", formatStepDuration(999L))
        assertEquals("1s", formatStepDuration(1_000L))
        assertEquals("1s", formatStepDuration(1_340L))
        assertEquals("2s", formatStepDuration(1_600L))
        assertEquals("1m 04s", formatStepDuration(64_000L))
        assertEquals("1h 5m", formatStepDuration(3_900_000L))
    }
}
