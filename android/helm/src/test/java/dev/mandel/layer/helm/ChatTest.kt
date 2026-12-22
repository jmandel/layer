package dev.mandel.layer.helm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTest {
    private fun e(id: String, parent: String?, kind: Entry.Kind, at: Long, text: String = id, turn: String = "") = Entry(id, parent, kind, text, turn = turn, at = at)
    private val chat = Chat(
        "c", "T", listOf(
            e("q1", null, Entry.Kind.OWNER, 1), e("a1", "q1", Entry.Kind.SAY, 2, turn = "t1"),
            e("q2", "a1", Entry.Kind.OWNER, 3), e("a2", "q2", Entry.Kind.SAY, 4, turn = "t2"),
            e("a1b", "q1", Entry.Kind.SAY, 5, turn = "t3"), // q1 answered again
            e("q1b", null, Entry.Kind.OWNER, 6), // q1 edited
        ), leaf = "a2", updatedAt = 6,
    )

    @Test fun showsOneBranchAndCountsTheOthers() {
        assertEquals(listOf("q1", "a1", "q2", "a2"), chat.path.map { it.id })
        assertEquals(listOf("a1", "a1b"), chat.versions(chat.entry("a1")!!).map { it.id })
        assertEquals(listOf("q1", "q1b"), chat.versions(chat.entry("q1")!!).map { it.id })
        assertEquals("a2", chat.newestLeaf("a1"))
        assertEquals("q1", chat.question("a1b")!!.id)
    }

    @Test fun aBranchHoldsOnlyItsOwnPath() {
        val b = chat.branch("a1")
        assertEquals(listOf("q1", "a1"), b.path.map { it.id })
        assertEquals(2, b.entries.size)
    }

    @Test fun savesAndSyncsEveryBranch() {
        val t = chat.with(Entry("x", "a2", Entry.Kind.TOOL, tool = ToolRun("c1", "shell", "{\"command\":\"ls\"}", "secret output", ToolRun.State.DONE), at = 7))
        assertEquals(t, Chats.decode(Chats.encode(t)))
        val shared = Sync.shared(t)
        assertTrue("secret output" !in shared)
        val other = Sync.merge(Chat("c", ""), JSONObject(shared))
        assertEquals(t.path.map { it.id }, other.path.map { it.id })
        assertEquals(t, Sync.merge(t, JSONObject(shared))) // details here survive
    }

    @Test fun toolsReadWellWhileStillBeingWritten() {
        fun t(name: String, args: String) = ToolRun("c", name, args)
        assertEquals("Running a command", Tools.title(t("shell", "{\"ab")))
        assertEquals("Reading battery hist", Tools.title(t("shell", "{\"about\":\"Reading battery hist")))
        assertEquals("dumpsys \"x\"\nls", Tools.body(t("shell", "{\"about\":\"a\",\"command\":\"dumpsys \\\"x\\\"\\nls")))
        assertEquals("Tap Send message", Tools.title(t("tap", "{\"item\":12}"), "[1] button Back\n[12] button Send message (focused)\n"))
        assertEquals("Open example.com/a", Tools.title(t("open", "{\"target\":\"https://example.com/a\"}")))
    }

    @Test fun whatsOffIsNeitherOfferedNorMentioned() {
        val grouped = Tools.Group.entries.flatMap { it.tools }
        assertEquals(Tools.all.map { it.name }.toSet(), grouped.toSet() + setOf("skill", "apps"))
        val noScreens = setOf(Tools.Group.SCREENS)
        assertTrue(Tools.offered(noScreens).none { it.name in Tools.SCREEN })
        assertTrue("browser" !in Tools.system("- g: x", emptyList(), "Pixel", noScreens))
        assertTrue(Tools.offered(Tools.Group.entries.toSet()).isEmpty())
        val c = chat.copy(off = noScreens)
        assertEquals(c, Chats.decode(Chats.encode(c)))
    }

    @Test fun appsAreFoundByName() {
        val apps = listOf("Google Calendar" to "com.google.android.calendar", "Calculator" to "com.android.calc", "Signal" to "org.thoughtcrime.securesms")
        assertEquals("Google Calendar", Apps.rank(apps, "calendar").first().first)
        assertEquals(listOf("Signal"), Apps.rank(apps, "signal messenger").map { it.first })
        assertEquals(3, Apps.rank(apps, "").size)
    }

    @Test fun toolSchemasAreValid() {
        for (d in Tools.all) {
            val s = JSONObject(d.parameters)
            for (i in 0 until s.getJSONArray("required").length()) assertTrue(d.name, s.getJSONObject("properties").has(s.getJSONArray("required").getString(i)))
        }
        assertTrue(Tools.all.map { it.name }.containsAll(Tools.SCREEN))
    }

    @Test fun markdown() {
        val b = parseMarkdown("# Hi\n\nOne\ntwo\n- a\n  more\n1. b\n\n| x | y |\n|---|---|\n| 1 | 2 |\n\n```sh\nls\nstill writing")
        assertEquals(
            listOf(
                Block.Heading(1, "Hi"), Block.Paragraph("One\ntwo"), Block.Item("•", 0, "a more"), Block.Item("1.", 0, "b"),
                Block.Table(listOf(listOf("x", "y"), listOf("1", "2"))), Block.Code("ls\nstill writing"),
            ),
            b,
        )
    }
}
