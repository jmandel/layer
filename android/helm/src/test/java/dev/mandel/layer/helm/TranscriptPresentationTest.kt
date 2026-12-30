package dev.mandel.layer.helm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TranscriptPresentationTest {
    private fun tool(state: ToolRun.State, output: String) = ToolRun("1", "run", "{}", output, state)

    @Test fun onlyAStepThatFailedOrWasStoppedSaysMore() {
        for (state in listOf(ToolRun.State.FORMING, ToolRun.State.RUNNING, ToolRun.State.DONE))
            assertNull(state.name, toolNote(tool(state, """{"seq":7}""")))
        assertEquals("no such file", toolNote(tool(ToolRun.State.FAILED, "error: no such file\nat line 2")))
        for (nothing in listOf("", "\n", PRINTED_NOTHING))
            assertEquals("Didn't finish", toolNote(tool(ToolRun.State.FAILED, nothing)))
        assertEquals("You stopped this", toolNote(tool(ToolRun.State.STOPPED, "")))
    }

    private fun numeric(vararg cells: String) = numericColumns(listOf(listOf("Heading")) + cells.map { listOf(it) }).single()

    @Test fun columnsOfNumbersAreFound() {
        for (cell in listOf("7", "1,200", "0.5", ".5", "-3", "−$1,200.50", "$-4", "+12%", "1.18 lb", "24 KB", "3.2M", "~40ms", "(12)", "**9**", "`42`"))
            assertEquals(cell, true, numeric(cell))
        for (cell in listOf("", "—", "lb", "$", "%", ".", "2026-12-29", "3:55", "1.2.3", "12 chairs left", "Astra 5", "5 minutes"))
            assertEquals(cell, false, numeric(cell))
    }

    @Test fun oneWordMakesAColumnTextAndAGapDoesNot() {
        assertEquals(true, numeric("1", "—", "", "N/A", "3"))
        assertEquals(false, numeric("1", "about 3"))
        // Rows can be ragged, and a table can still be only its heading.
        assertEquals(listOf(false, true, false), numericColumns(listOf(listOf("a", "b"), listOf("x", "1", "y"), listOf("z"))))
        assertEquals(listOf(false, false), numericColumns(listOf(listOf("1", "2"))))
    }
}
