package dev.mandel.layer.helm

import org.junit.Assert.assertEquals
import org.junit.Test

class PlainTest {
    private fun same(vararg text: String) { for (t in text) assertEquals(t, plain(t)) }

    @Test fun dropsMarksAndKeepsWords() {
        assertEquals("The official menu is open", plain("The [official menu](https://lovethaipg.com/our-menu) is **open**"))
        assertEquals("A Thai place and more", plain("A [Thai place](https://en.wikipedia.org/wiki/Thai_(food) \"Thai\") and [**more**](tel:+1555)"))
        assertEquals("A red door", plain("![A red door](https://x.org/a_b_c.png)"))
        assertEquals("one two three four five run_it()", plain("*one* _two_ __three__ ***four*** **five** `run_it()`"))
        assertEquals("All bold and italic too", plain("**All bold and *italic* too**"))
        assertEquals("$5 and #1", plain("\\$5 and \\#1"))
    }

    @Test fun dropsWhatStartsALine() {
        assertEquals("Hours\nOpen now\nMilk\nEggs\nBread\nDone", plain("## Hours\n\n> Open now\n\n- Milk\n* [x] Eggs\n1. Bread\n\n---\n\nDone"))
        assertEquals("Day, Opens\nMon, 11:30", plain("| Day | Opens |\n|---|:--:|\n| Mon | **11:30** |"))
        assertEquals("a * b", plain("```kotlin\na * b\n```"))
    }

    @Test fun leavesWhatOnlyLooksLikeMarkdown() = same(
        "Set snake_case_name and _private", "2*3*4 = 24", "2 * 3 * 4 = 24", "2**3**4", "a lone [ bracket", "a lone ] bracket", "[sic] and f[0](1)",
        "https://x.org/a_b_c/_d_?q=*e*", "from *$5 a head", "*$5 or *$6", "5 > 3", "C# and #1", "Rated 4* or 5*", "~20 min", "a | b", "unfinished **bold",
    )

    @Test fun aChatIsSummedUpByItsAnswersFirstLine() {
        fun summary(text: String) = Chat("c", "T", listOf(Entry("a", null, Entry.Kind.SAY, text)), "a").summary
        assertEquals("From the official menu: Pad Thai, $14", summary("\n\nFrom the [official menu](https://x.org/m): **Pad Thai**, $14\n\n- more"))
        assertEquals("", summary(""))
        assertEquals("", Chat("c", "T").summary)
    }
}
