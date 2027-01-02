package dev.mandel.layer.helm

import org.junit.Assert.*
import org.junit.Test

class WorkRunsTest {
    private var n = 0
    private fun entry(kind: Entry.Kind, text: String = "", at: Long = n * 1000L, tool: ToolRun? = null) =
        Entry("e${n++}", null, kind, text, tool, "t", at = at)
    private fun tool(about: String = "Look", state: ToolRun.State = ToolRun.State.DONE, name: String = "js", at: Long = n * 1000L) =
        entry(Entry.Kind.TOOL, at = at, tool = ToolRun("c$n", name, """{"about":"$about","code":"x"}""", "", state))
    private fun failed(about: String = "Typo", at: Long = n * 1000L) = tool(about, ToolRun.State.FAILED, at = at)
    private fun thought(text: String = "Hm", at: Long = n * 1000L) = entry(Entry.Kind.THINKING, text, at)
    private fun say(at: Long = n * 1000L) = entry(Entry.Kind.SAY, "So.", at)
    private fun ask() = entry(Entry.Kind.OWNER, "Do it")
    /** One letter for each entry: the run it's in, or a dot. */
    private fun shape(path: List<Entry>, live: Boolean = false): String {
        val runs = workRuns(path, live)
        val names = runs.filterNotNull().distinct()
        return runs.joinToString("") { if (it == null) "." else ('a' + names.indexOf(it)).toString() }
    }

    @Test fun everyEntryKeepsItsPlace() {
        val path = listOf(ask(), thought(), tool(), tool(), say(), tool(), thought(), say(), ask(), tool(), failed(), tool(), say())
        for (live in listOf(true, false)) for (size in 0..path.size) {
            val part = path.take(size)
            val runs = workRuns(part, live)
            assertEquals(size, runs.size)
            runs.forEachIndexed { i, run ->
                if (run != null) {
                    assertTrue(i in run.first..run.last)
                    assertEquals("Its key is its first entry's", part[run.first].id, run.key)
                    assertTrue((run.first..run.last).all { runs[it] === run })
                } else assertFalse(runs.filterNotNull().any { i in it.first..it.last })
            }
        }
        assertEquals(".aaa.bb..ccc.", shape(path))
    }

    @Test fun aSingleStepIsAlreadyOneLine() {
        assertEquals("...", shape(listOf(ask(), tool(), say())))
        assertEquals(".aa.", shape(listOf(ask(), tool(), tool(), say())))
    }

    @Test fun theStepUnderWayAndTheOnesCutShortStayInSight() {
        for (state in listOf(ToolRun.State.FORMING, ToolRun.State.RUNNING, ToolRun.State.STOPPED)) {
            assertEquals(state.name, "aa.", shape(listOf(tool(), tool(), tool(state = state)), live = true))
            assertEquals(state.name, "aa.bb", shape(listOf(tool(), tool(), tool(state = state), tool(), tool())))
        }
        val thinking = listOf(tool(), tool(), thought())
        assertEquals("aa.", shape(thinking, live = true))
        assertEquals("aaa", shape(thinking))
    }

    @Test fun aFailureTheAgentGotPastFolds() {
        assertEquals("aaaaa", shape(listOf(tool(), tool(), failed(), tool(), tool())))
        assertEquals("An answer is enough", ".aaa.", shape(listOf(ask(), tool(), tool(), failed(), say())))
        assertEquals("aaaaa.", shape(listOf(tool(), failed(), thought(), failed(), tool(), say())))
        // While live, it folds once the next step begins.
        assertEquals("aa.", shape(listOf(tool(), tool(), failed()), live = true))
        assertEquals("aa..", shape(listOf(tool(), tool(), failed(), thought("")), live = true))
        for (next in listOf(thought(), tool(state = ToolRun.State.FORMING), tool(state = ToolRun.State.RUNNING)))
            assertEquals("aaa.", shape(listOf(tool(), tool(), failed(), next), live = true))
    }

    @Test fun aFailureNothingMadeUpForStaysInSight() {
        assertEquals("aa.", shape(listOf(tool(), tool(), failed())))
        assertEquals("aa..", shape(listOf(tool(), tool(), failed(), failed())))
        assertEquals("Only a thought came after", "aa..", shape(listOf(tool(), tool(), failed(), thought())))
        assertEquals("aa..", shape(listOf(tool(), tool(), failed(), tool(state = ToolRun.State.STOPPED))))
        assertEquals("aa..", shape(listOf(tool(), tool(), failed(), entry(Entry.Kind.PROBLEM, "No connection"))))
        // The next turn doesn't make up for this one.
        for (live in listOf(true, false))
            assertEquals("aa..bb.", shape(listOf(tool(), tool(), failed(), ask(), tool(), tool(), say()), live))
    }

    @Test fun questionsAndMessagesPartRuns() {
        assertEquals("aa.bb", shape(listOf(tool(), tool(), tool(name = Questions.NAME), tool(), tool())))
        for (kind in listOf(Entry.Kind.MESSAGE, Entry.Kind.COMPACTION, Entry.Kind.PROBLEM, Entry.Kind.OWNER, Entry.Kind.SAY)) {
            assertEquals(kind.name, "aa.bb", shape(listOf(tool(), tool(), entry(kind, "x"), tool(), tool())))
        }
    }

    @Test fun whatDrawsNothingNeitherPartsARunNorStartsOne() {
        assertEquals("aaa", shape(listOf(tool(), thought(""), tool())))
        assertEquals(".aa.", shape(listOf(thought(""), tool(), tool(), thought(""))))
        assertEquals("...", shape(listOf(thought(""), tool(), tool(name = Compactor.NAME))))
    }

    @Test fun aRunKeepsItsKeyAsItGrows() {
        val path = listOf(ask(), tool(), tool(), tool(), tool())
        assertEquals(setOf(path[1].id), (3..5).map { workRuns(path.take(it), true)[1]!!.key }.toSet())
    }

    @Test fun aRunKeepsItsKeyWhenAStepFailsAndTheNextRecovers() {
        val path = listOf(ask(), tool(), tool(), failed(), thought(), tool(), say())
        for (size in 3..path.size) assertEquals("$size", path[1].id, workRuns(path.take(size), true)[1]!!.key)
        val done = workRuns(path, false)[1]!!
        assertEquals(path[1].id, done.key)
        assertEquals(5, done.last)
    }

    @Test fun labels() {
        fun label(vararg path: Entry) = workRuns(path.toList(), false).firstNotNullOf { it }.label.let { it.first + it.second }
        assertEquals("Check inbox + 1 more · 12s", label(tool("Open mail", at = 0), tool("Check inbox", at = 5_000), say(at = 12_000)))
        assertEquals("Check inbox · 12s", label(thought(at = 0), tool("Check inbox", at = 5_000), say(at = 12_000)))
        assertEquals("Step 4 + 4 more · 1m", label(*Array(5) { tool("Step $it", at = it * 20_000L) }))
        assertEquals("Thought for 9s", label(thought(at = 0), thought(at = 1_000), say(at = 9_000)))
        assertEquals("The owner's time to answer isn't work", "Check inbox + 1 more · 5s",
            label(tool("Open", at = 0), tool("Check inbox", at = 5_000), entry(Entry.Kind.OWNER, "Thanks", at = 90_000_000)))
        assertEquals("Worked · 2 steps", label(tool("", at = 0), tool("", at = 0)))
        assertEquals("Named for what worked", "Check inbox + 1 more · 12s", label(tool("Check inbox", at = 0), failed("Open mail", at = 5_000), say(at = 12_000)))
        assertEquals("Worked for 12s · 1 step", label(thought(at = 0), failed("Open mail", at = 5_000), say(at = 12_000)))
        assertNull(workDuration(999))
        assertEquals("1h 5m", workDuration(3_900_000))

        // Priority picks CALL over later SHELL/GUIDE steps in the same collapsed run.
        val callStep = entry(Entry.Kind.TOOL, at = 0, tool = ToolRun("c100", "js",
            """{"about":"Call Muramoto Hilldale","code":"call.dial({displayLabel:'Muramoto Hilldale'})"}""", "", ToolRun.State.DONE))
        val guideStep = entry(Entry.Kind.TOOL, at = 5_000, tool = ToolRun("c101", "js",
            """{"about":"Read notes","code":"guide('calls')"}""", "", ToolRun.State.DONE))
        val run = workRuns(listOf(callStep, guideStep, say(at = 15_000)), false).first()!!
        assertEquals(ToolIcon.CALL, run.headlineIcon)
        assertEquals("Call Muramoto Hilldale + 1 more · 15s", run.label.first + run.label.second)
    }
}
