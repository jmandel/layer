package dev.mandel.layer.helm

import org.junit.Assert.*
import org.junit.Test

class ChecklistTest {
    @Test fun firstOpenStepWinsEvenWhenWorkFinishesOutOfOrder() {
        val plan = Checklist.parse("""[{"text":"A","done":true},{"text":"B"},{"text":"C","done":true},{"text":"D","done":false}]""")
        assertTrue(plan.active)
        assertEquals(Checklist.Step("B"), plan.current)
        assertEquals("2/4", plan.progress)
        val finished = Checklist.parse("""[{"text":"A","done":true}]""")
        assertFalse(finished.active)
        assertNull(finished.current)
    }

    @Test fun strictFieldsAndBounds() {
        val longest = """{"text":"${"x".repeat(120)}"}"""
        fun steps(n: Int) = List(n) { longest }.joinToString(",", "[", "]")
        assertEquals(12, Checklist.parse(steps(12)).steps.size)
        for (bad in listOf("null", "{}", "[]", "[1]", "[{}]", steps(13),
            """[{"text":"${"x".repeat(121)}"}]""", """[{"text":42}]""", """[{"text":"  "}]""",
            """[{"text":"a\rb"}]""", """[{"text":"a\nb"}]""", """[{"text":"a\tb"}]""",
            """[{"text":"a\u0085b"}]""", """[{"text":"a\u007fb"}]""",
            """[{"text":"a","done":1}]""", """[{"text":"a","done":"true"}]""", """[{"text":"a","done":null}]""")) {
            val failure = assertThrows(IllegalArgumentException::class.java) { Checklist.parse(bad) }
            assertTrue(bad, """scratch.remove("plan")""" in failure.message.orEmpty())
        }
        val error = assertThrows(IllegalArgumentException::class.java) {
            Checklist.parse("""[{"text":"A"},{"text":"B","status":"open"}]""")
        }
        assertTrue(error.message.orEmpty().let { "Step 2" in it && "status" in it })
    }
}
