package dev.mandel.layer.helm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    @Test fun readsActionsFromFencedJson() {
        val t = Protocol.parse("Sure.\n```json\n{\"step\":\"Opening Clock\",\"do\":[{\"open\":\"com.google.android.deskclock\"},{\"tap\":3},{\"type\":\"6:40 {am}\",\"in\":2,\"enter\":true}],\"title\":\"Set alarm\"}\n```")!!
        assertEquals("Opening Clock", t.step)
        assertEquals(
            listOf(Action.Open("com.google.android.deskclock", null), Action.Tap(3, false), Action.Type(2, "6:40 {am}", true)),
            t.actions,
        )
        assertEquals("Set alarm", t.title)
        assertNull(t.reply)
    }

    @Test fun skipsBracesThatAreNotATurn() {
        assertEquals("Done.", Protocol.parse("{thinking} {\"a\":1} {\"reply\":\"Done.\"}")!!.reply)
    }

    @Test fun replyWithEscapedQuotes() {
        assertEquals("It says \"hi\" }", Protocol.parse("{\"reply\":\"It says \\\"hi\\\" }\"}")!!.reply)
    }

    @Test fun rejectsProseAndEmptyTurns() {
        assertNull(Protocol.parse("I will now open the app."))
        assertNull(Protocol.parse("{\"step\":\"hm\",\"do\":[]}"))
        assertNull(Protocol.parse("{\"reply\":\"cut off"))
    }

    @Test fun urlsOpenAsLinksAndUnknownActionsAreReported() {
        val t = Protocol.parse("{\"do\":[{\"open\":\"https://example.com\"},{\"dance\":1}]}")!!
        assertEquals(Action.Open(null, "https://example.com"), t.actions[0])
        assertTrue(t.actions[1] is Action.Bad)
    }

    @Test fun oldResultsAreCutAndRecentOnesKept() {
        val long = "x".repeat(2_000)
        val e = List(4) { Entry(Entry.Kind.STEP, "step $it", "see", long) }
        val s = Protocol.transcript(e)
        assertEquals(2, Regex("x{2000}").findAll(s).count())
        assertEquals(2, Regex("… \\(cut\\)").findAll(s).count())
    }

    @Test fun chatsSurviveSaving() {
        val c = Chat("a", "T", listOf(Entry(Entry.Kind.OWNER, "hi", at = 1), Entry(Entry.Kind.STEP, "s", "d", "r", 2)), 5, "com.x", true)
        assertEquals(c, Chats.decode(Chats.encode(c)))
    }

    @Test fun codeAndSkillsKeepTheirText() {
        val t = Protocol.parse("""{"do":[{"js":"const a = {b: '}'};\nprint(a.b)"},{"skill":"battery"},{"save_skill":"Rail times","text":"When asked about trains.\n1. ..."}]}""")!!
        assertEquals(Action.Js("const a = {b: '}'};\nprint(a.b)", 60), t.actions[0])
        assertEquals(Action.Skill("battery"), t.actions[1])
        assertEquals("rail-times", Skills.clean((t.actions[2] as Action.SaveSkill).name))
    }

    @Test fun twoPhonesKeepBothSetsOfLines() {
        val shared = Entry(Entry.Kind.OWNER, "hi", at = 1)
        val here = Chat("a", "Old", listOf(shared, Entry(Entry.Kind.STEP, "here", "did", "saw", 3)), 3)
        val there = Chat("a", "New", listOf(shared, Entry(Entry.Kind.REPLY, "there", at = 4)), 4)
        val m = Sync.merge(here, org.json.JSONObject(Sync.shared(there)))
        assertEquals(listOf("hi", "here", "there"), m.entries.map { it.text })
        assertEquals("saw", m.entries[1].result) // details stay with the phone that has them
        assertEquals("New", m.title)
        assertEquals(m, Sync.merge(m, org.json.JSONObject(Sync.shared(m))))
        assertTrue("saw" !in Sync.shared(m))
    }
}
