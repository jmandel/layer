package dev.mandel.layer.helm

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

internal const val WINDOW = """{"questions":[{"question":"When?","options":[{"label":"Early"},{"label":"Late","recommended":true}]}]}"""

@RunWith(RobolectricTestRunner::class)
class QuestionsTest {
    private fun invalid(args: String) = assertTrue(args.take(200), runCatching { Questions.parse(args) }.isFailure)

    @Test fun exactSchemaAndDefaults() {
        val schema = JSONObject(Questions.TOOL.parameters)
        val question = schema.getJSONObject("properties").getJSONObject("questions").getJSONObject("items")
        val option = question.getJSONObject("properties").getJSONObject("options").getJSONObject("items")
        for (o in listOf(schema, question, option)) assertFalse(o.getBoolean("additionalProperties"))
        assertEquals("boolean", option.getJSONObject("properties").getJSONObject("recommended").getString("type"))
        val q = Questions.parse(WINDOW).items.single()
        assertFalse(q.multiSelect)
        assertFalse(q.options.first().recommended)
        assertTrue(q.options.last().recommended)
        assertEquals("When?\n- Early\n- Late (Recommended)", q.fallback())
    }

    @Test fun strictObjectsArraysAndTypes() {
        listOf("{}", "[]", """{"questions":[]}""", WINDOW + " garbage",
            WINDOW.replaceFirst("{", """{"extra":1,"""),
            WINDOW.replace("\"question\":", """"recommendFirst":true,"question":"""),
            WINDOW.replace("\"label\":", """"id":"x","label":"""),
            WINDOW.replace("true", "\"true\""), WINDOW.replace("true", "null"),
            WINDOW.replace("\"Late\"", "123"), WINDOW.replace("When?", " "),
            WINDOW.replace("""{"label":"Early"},""", ""),
            WINDOW.replace("""{"label":"Early"}""", (1..4).joinToString { """{"label":"$it"}""" }),
            WINDOW.replace("\"options\":", """"multiSelect":1,"options":"""),
            WINDOW.replace("\"recommended\":true", """"description":"   """"),
        ).forEach(::invalid)
        val one = WINDOW.substringAfter('[').dropLast(2)
        invalid("""{"questions":[$one,${one.replace("When?", "  WHEN? ")}]}""")
        invalid("""{"questions":[${(1..5).joinToString { one.replace("When?", "$it") }}]}""")
        val two = WINDOW.replace("\"Early\"", """"Early","recommended":true""")
        invalid(two)
        assertTrue(Questions.parse(two.replace("\"options\":", """"multiSelect":true,"options":""")).items.single().multiSelect)
    }

    @Test fun normalizedLabelsAndReservedControls() {
        for (label in listOf(" early ", "Other", "OTHER...", "other…", "Skip", "Late (Recommended)", "Late(recommended)  "))
            invalid(WINDOW.replace("Late", label))
        invalid(WINDOW.replace("Early", "A  B").replace("Late", "a b"))
        invalid(WINDOW.replace("Early", "café").replace("Late", "cafe\u0301"))
    }

    @Test fun unicodeAndUtf8Boundaries() {
        val point = "\uD840\uDC00"
        val full = WINDOW.replace("When?", point.repeat(240)).replace("Late", point.repeat(60))
            .replace("\"recommended\":true", """"description":"${point.repeat(160)}"""")
        Questions.parse(full)
        for (n in listOf(60, 160, 240)) invalid(full.replace("\"" + point.repeat(n) + "\"", "\"" + point.repeat(n + 1) + "\""))
        val padded = full + " ".repeat(16384 - full.toByteArray().size)
        Questions.parse(padded)
        invalid(padded + " ")
    }

    @Test fun readableAnswersValidateIndicesOtherAndSkip() {
        val q = Questions.parse(WINDOW).items.single()
        val qs = Questions(listOf(q, q.copy(question = "Where?", multiSelect = true), q.copy(question = "How?")))
        val answers = listOf(Selection(setOf(1)), Selection(setOf(2, 0), "  Home "), Selection(skipped = true))
        assertEquals("When?\nLate\n\nWhere?\n- Early\n- Other: Home\n\nHow?\nSkipped", qs.reply(answers))
        assertNull(qs.reply(List(3) { Selection(skipped = true) }))
        assertNull(qs.reply(answers.drop(1)))
        for (a in listOf(Selection(), Selection(setOf(0, 1)), Selection(setOf(3)), Selection(setOf(2), " "),
            Selection(setOf(2), "x".repeat(2001)))) assertNull(q.answer(a))
        assertEquals("Early", q.answer(Selection(setOf(0), "preserved")))
    }

    @Test fun skippedSetGuardIgnoresOrderButAllowsFreshQuestionsAndCompletedAnswers() {
        val one = WINDOW.substringAfter('[').dropLast(2)
        val two = one.replace("When?", "Where?")
        val args = """{"questions":[$one,$two]}"""
        val tool = ToolRun("call", Questions.NAME, args, Questions.RECEIPT, ToolRun.State.DONE)
        val asked = Entry(parent = null, kind = Entry.Kind.TOOL, tool = tool, turn = "turn")
        fun path(text: String) = listOf(asked, Entry(parent = asked.id, kind = Entry.Kind.OWNER, text = text))
        val reversed = Questions.parse("""{"questions":[$two,$one]}""")
        val skipped = path("When?\nSkipped\n\nWhere?\nEarly")
        assertTrue(reversed.repeats(skipped, "new"))
        assertFalse(Questions.parse(WINDOW).repeats(skipped, "new"))
        assertFalse(reversed.repeats(path("When?\nLate\n\nWhere?\nEarly"), "new"))
    }

    @Test fun streamingNeverDisplaysRawJson() {
        val partial = ToolRun("call", Questions.NAME, WINDOW.dropLast(5))
        for (state in listOf(ToolRun.State.FORMING, ToolRun.State.RUNNING)) {
            assertEquals("Preparing a question", Tools.title(partial.copy(state = state)))
            assertEquals("", Tools.body(partial.copy(state = state)))
        }
    }

    @Test fun draftsAreLocalToBothChatAndEntry() {
        val scope = CoroutineScope(Dispatchers.Default)
        val root = Files.createTempDirectory("question-drafts").toFile()
        try {
            fun open() = QuestionDrafts(File(root, "drafts.json"), scope)
            val draft = QuestionDraft(listOf(Selection(setOf(1), "draft"), Selection(skipped = true)), 2, true)
            open().apply { put("c", "e", draft); save() }
            open().apply {
                assertEquals(draft, get("c", "e", 2))
                assertFalse(get("branch", "e", 2).dismissed)
                assertFalse(get("c", "another", 2).dismissed)
                drop("c", "e")
                save()
            }
            assertFalse(open().get("c", "e", 2).dismissed)
        } finally { scope.cancel(); root.deleteRecursively() }
    }
}
