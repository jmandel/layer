package dev.mandel.layer.helm.server

import dev.mandel.layer.helm.Line
import dev.mandel.layer.helm.Sight
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingTest {
    private val window = Box(0, 0, 1000, 2000)
    private fun box(vararg kids: El, at: Box = window, visible: Boolean = true) = El(at, "FrameLayout", visible = visible, kids = kids.toList())
    private fun text(s: String, at: Box = Box(0, 100, 500, 150)) = El(at, "TextView", text = s)
    private fun button(label: String?, vararg kids: El, id: String? = null) = El(Box(0, 100, 500, 300), "View", desc = label, can = true, id = id, kids = kids.toList())
    private fun read(vararg tops: El) = Reading(tops.flatMap { it.shown(window) })

    @Test fun foldedRunsKeepTheirFirstSpellingAndAllJsonNodes() {
        val labels = List(63) { if (it == 0) "Loading" else " loading " }
        val r = read(button("Gallery", *labels.map { text(it) }.toTypedArray()))
        assertEquals("[1] button Gallery · Loading ×63\n", r.text)
        var ref = 0
        val nodes = JSONArray(r.json { ++ref })
        assertEquals(64, nodes.length())
        assertEquals("Gallery · " + labels.joinToString(" · "), nodes.getJSONObject(0).getString("name"))
        labels.forEachIndexed { i, label -> assertEquals(label, nodes.getJSONObject(i + 1).getString("text")) }
    }

    @Test fun passiveRunsAndPairsCompactOnBothPagesAndInsideControls() {
        val pair = List(3) { listOf(text("Image"), text("Loading")) }.flatten().toTypedArray()
        val r = read(box(text("Please wait"), text("Please  wait"), text("PLEASE WAIT"),
            button(null, *pair), *pair, *List(3) { text("Later").copy(place = 1) }.toTypedArray()))
        assertEquals("Please wait ×3\n[1] button Image · Loading ×3\nImage · Loading ×3\n",
            r.text.substringBefore("\nFurther"))
        assertTrue(r.text.endsWith("Later ×3\n"))
    }

    @Test fun distinctValuesShortRunsAndControlBoundariesSurvive() {
        val prices = arrayOf(text("$10"), text("$11"), text("$12"))
        val two = arrayOf(text("A"), text("A"))
        val r = read(*prices, *two, button(null, *two, button("Link"), *two, *prices), *two,
            button("Link"), button("Link"), button("Link"))
        assertEquals("$10\n$11\n$12\nA\nA\n[1] button A · A · A · A · $10 · $11 · $12\n" +
            "[2] button Link\nA\nA\n[3] button Link\n[4] button Link\n[5] button Link\n", r.text)
    }

    @Test fun stateDescriptionsTakePrecedenceAndSkipEchoes() {
        val r = read(button("Contents").copy(canExpand = true),
            button("More").copy(canCollapse = true, state = " "),
            button("Progress").copy(state = "50%", canExpand = true),
            button("Details (Expanded)").copy(state = "expanded"),
            button("Sound").copy(checkable = true, checked = true, state = "On"),
            button("Mail").copy(checkable = true, state = "Not checked"),
            button("Options").copy(canExpand = true, canCollapse = true))
        assertEquals("[1] button Contents (collapsed)\n[2] button More (expanded)\n" +
            "[3] button Progress (50%)\n[4] button Details (Expanded)\n[5] on Sound\n[6] off Mail\n[7] button Options\n", r.text)
        assertEquals("collapsed", JSONArray(r.json { 1 }).getJSONObject(0).getString("state"))
    }

    @Test fun aHiddenHolderDoesntHideWhatShowsInIt() {
        val page = box(text("Store"), button("Buy"))
        assertEquals("Store\n[1] button Buy\n", read(box(box(page, visible = false))).text)
        assertEquals("Store\n[1] button Buy\n", read(box(box(box(page, visible = false), visible = false), visible = false)).text)
        assertEquals("Shown\n", read(box(text("Shown"), text("Not").copy(visible = false))).text)
    }

    @Test fun whatsOutsideTheWindowIsLeftOut() {
        val beside = Box(1000, 0, 2000, 2000)
        assertEquals("Here\n", read(box(text("Here"), box(text("Next page", beside), at = beside))).text)
        // A holder without a size can still have something in it.
        assertEquals("Here\n", read(box(box(text("Here"), at = Box(0, 0, 0, 0)))).text)
    }

    @Test fun furtherDownThePageIsListedApart() {
        val edge = Box(0, 2000, 500, 2000)
        val r = read(box(text("Top"), text("Past", Box(0, 0, 500, 0)).copy(place = -1), text("Later", edge).copy(place = 1), button("More").copy(at = edge, place = 1), button("Now")))
        assertEquals("Top\n[2] button Now\n\nFurther down the page, not on your screen yet (tapping one scrolls to it):\nLater\n[1] button More\n", r.text)
        assertEquals("More", r.items[0].desc)
    }

    @Test fun anUnlabelledControlIsNamedByAllThatsInIt() {
        val r = read(button(null, box(text("Alaska 330"), box(text("5:30 PM"))), button("Details"), text("$129")))
        assertEquals("[1] button Alaska 330 · 5:30 PM · $129\n[2] button Details\n", r.text)
    }

    @Test fun aLabelledCardKeepsTheTextItsLabelLeavesOut() {
        val r = read(button("Flight 330, 15 min late", text("Flight 330"), box(text("5"), button("Details"), text("Gate C9"))))
        assertEquals("[1] button Flight 330, 15 min late · 5 · Gate C9\n[2] button Details\n", r.text)
    }

    @Test fun aLabelledCardIsFoundByTheTextInItToo() {
        val r = read(button("Bradbury's", text("4.7 (870)")))
        assertEquals("[1] button Bradbury's · 4.7 (870)\n", r.text)
        assertEquals("Bradbury's · 4.7 (870)", JSONArray(r.json { 1 }).getJSONObject(0).getString("name"))
    }

    @Test fun textWithNothingToSeeIsNoText() {
        for (s in listOf("\u00a0", "\u202f", "\u200b", " \u200b\u00a0", "\u2009")) {
            assertEquals("[1] button Buy\n", read(button("Buy", text(s))).text)
            assertEquals("[1] button (no words)\n", read(button(s, text(s))).text)
        }
        assertEquals("[1] button Leaves 5:30 PM\n", read(button("Leaves 5:30\u202fPM", text("5:30\u00a0PM"))).text.replace('\u202f', ' '))
    }

    @Test fun aLongCardIsWhole() {
        val words = (1..200).map { "word$it" }
        val r = read(button(null, *words.map { text(it) }.toTypedArray()))
        assertTrue(r.text.length > 1_000)
        assertEquals("[1] button " + words.joinToString(" · ") + "\n", r.text)
    }

    @Test fun adjacentLongBoilerplateDuplicatesCollapseWithoutTouchingShortTokensOrJson() {
        val dup = "FREE delivery Tuesday, Jan 5 for Prime members"
        val r = read(button("Item", text(dup), text("  $dup  "), text("In stock"), text("In stock")))
        assertEquals("[1] button Item · $dup · In stock · In stock\n", r.text)
        var ref = 0
        val nodes = JSONArray(r.json { ++ref })
        assertTrue(nodes.getJSONObject(0).getString("name").contains("$dup ·   $dup  "))
    }

    @Test fun aListInAControlHasItsOwnLines() {
        val list = El(window, "RecyclerView", scrolls = true, kids = listOf(text("One"), text("Two")))
        assertEquals("[1] button Inbox\n[2] list\nOne\nTwo\n", read(button(null, text("Inbox"), list)).text)
        val json = JSONArray(read(list).json { 1 })
        assertFalse(json.getJSONObject(0).has("name"))
    }

    @Test fun fieldsSayWhatTheyreForAndWhatTheyHold() {
        val f = El(Box(0, 0, 500, 100), "EditText", edit = true)
        assertEquals("[1] field \"Email\" (empty)\n", read(f.copy(text = "Email", hint = "Email", hinting = true)).text)
        assertEquals("[1] field \"Email\" holds \"a@b.c\"\n", read(f.copy(text = "a@b.c", kids = listOf(text("Email")))).text)
        assertEquals("[1] field (no words) (empty)\n", read(f).text)
    }

    @Test fun saysHowMuchIsntInWords() {
        val r = read(box(text("Hello"), button(null, id = "menu"), button("Named")))
        assertEquals("Hello\n[1] button (no words) id:menu\n[2] button Named\n", r.text)
        assertEquals("(1 control has no words. ui.ocr() reads what's drawn.)", r.note)
        assertFalse(r.wordless)
        assertTrue(read(box(button(null))).wordless)
        assertEquals("", read(text("Hello")).note)
        assertTrue(read(box()).run { empty && wordless })
    }

    @Test fun saysWhatWasCut() {
        val r = read(*(1..1000).map { button("Button number $it") }.toTypedArray())
        val (kept, cut) = r.text.split("\n(Cut here: ")
        val next = kept.lines().size + 1
        assertTrue(cut, cut.matches(Regex("\\d+ more characters, with ${1001 - next} of the controls from \\[$next] to \\[1000]\\. ui\\.all\\(\\) has everything\\.\\)\n")))
        assertEquals(1000, r.items.size)
    }

    @Test fun elementsAsJson() {
        var n = 0
        val j = JSONArray(read(box(button(null, text("Say \"hi\"")), at = window)).json { ++n })
        assertEquals(3, j.length())
        assertEquals("Say \"hi\"", j.getJSONObject(1).getString("name"))
        assertEquals(1, j.getJSONObject(1).getInt("in"))
        assertEquals("[0,100,500,300]", j.getJSONObject(1).getJSONArray("at").toString())
    }

    @Test fun drawnLinesComeInReadingOrder() {
        fun l(s: String, x: Int, y: Int) = Line(s, Box(x, y, x + 100, y + 40))
        assertEquals("a b c d", Sight.inOrder(listOf(l("d", 0, 200), l("b", 300, 95), l("c", 600, 104), l("a", 0, 100))).joinToString(" ") { it.text })
    }

    // Rows of dark marks on white, moved up by [by].
    private fun list(by: Int, also: (Int, Int) -> Boolean = { _, _ -> false }) = Light.of(window) { x, y ->
        val v = y + by
        if (also(x, y) || (v % 100 in 20..60 && x in 50..600 && (x * 31 + v / 100 * 17) / 8 % 5 == 0)) 0 else 0xffffff
    }

    @Test fun tellsScrollingFromSomethingMovingInPlace() {
        assertTrue(list(300).moved(list(0)))
        assertTrue(list(30).moved(list(0)))
        assertFalse(list(0).moved(list(0)))
        val spinner = list(0) { x, y -> x in 700..900 && y in 900..1100 }
        assertFalse(spinner.moved(list(0)))
        assertTrue(spinner.differs(list(0)))
        val bar = list(0) { x, y -> x in 990..995 && y in 500..1500 }
        assertFalse(bar.moved(list(0)))
    }

    @Test fun keysByName() {
        assertEquals(listOf(66, 0), Keys.parse("Enter").toList())
        assertEquals(listOf(29, 0x3000), Keys.parse("ctrl+a").toList())
        assertEquals(listOf(61, 0x41), Keys.parse("shift+tab").toList())
        for (bad in listOf("entr", "alt+tab", "", "ctrl+")) assertTrue(assertThrows(IllegalArgumentException::class.java) { Keys.parse(bad) }.message!!.contains("page_down"))
    }

    @Test fun knowsWhetherAFieldTookIt() {
        assertTrue(Keys.took("6085551234", "", "(608) 555-1234"))
        assertTrue(Keys.took("exam", "", "example.com"))
        assertFalse(Keys.took("ab", "abc", "abc"))
        assertFalse(Keys.took("new", "old", "oldnew"))
        assertTrue(Keys.took("", "old", ""))
        assertFalse(Keys.took("", "old", "old"))
    }
}
