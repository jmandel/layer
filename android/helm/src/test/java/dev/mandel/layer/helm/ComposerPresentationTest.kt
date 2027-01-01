package dev.mandel.layer.helm

import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

class ComposerPresentationTest {
    private fun file(name: String, mime: String) = Attached(name, name, mime, 24_000)

    @Test fun itIsOneRowUntilThereIsSomethingInIt() {
        assertFalse(composerExpanded(false, Draft(), false))
        assertTrue(composerExpanded(true, Draft(), false))
        assertTrue(composerExpanded(false, Draft(), true))
        assertTrue(composerExpanded(false, Draft("Hi"), false))
        assertTrue(composerExpanded(false, Draft(files = listOf(file("a.png", "image/png"))), false))
        assertTrue(composerExpanded(false, Draft(editing = Editing(Ask("a", "Hi", emptyList(), How.AFTER), 0, Draft())), false))
    }

    @Test fun theMicrophoneIsTheFirstToGo() {
        assertTrue(roomForMic(360.dp, 2))
        assertFalse(roomForMic(319.dp, 4))
        assertTrue(roomForMic(320.dp, 4))
        // Split send counts as two slots: on a 360dp folded screen (~328dp composer) with +, tools, ring, stop, split send (others=6), mic drops first and model yields if cramped.
        assertFalse(roomForMic(328.dp, 6))
        assertFalse(roomForModel(328.dp, 6))
        assertTrue(roomForModel(368.dp, 6))
    }

    @Test fun theSubtitleSaysWhatItIsDoingBeforeWhatItRunsOn() {
        assertEquals("Astra", chatSubtitle("Astra", null, false, 0))
        assertEquals("Running · 2m · Astra", chatSubtitle("Astra", 0, false, 130_000))
        assertEquals("Running · Astra", chatSubtitle("Astra", 0, false, 5_000))
        assertEquals("Needs you · 2m · Astra", chatSubtitle("Astra", 0, true, 130_000))
        assertEquals("Running", chatSubtitle("", 0, false, 0))
    }

    @Test fun theMainResultIsThePageThenTheDocument() {
        val csv = file("data.csv", "text/csv")
        val png = file("plot.png", "image/png")
        val pdf = file("report.pdf", "application/pdf")
        val html = file("report.html", "text/html")
        assertEquals(html, primaryDeliverable(listOf(csv, png, pdf, html)))
        assertEquals(pdf, primaryDeliverable(listOf(csv, png, pdf)))
        assertEquals(png, primaryDeliverable(listOf(csv, png)))
        assertEquals("The first of equals", csv, primaryDeliverable(listOf(csv, csv.copy(id = "2"))))
        assertNull(primaryDeliverable(emptyList()))
    }

    @Test fun aTileSaysWhatTheFileReallyIs() {
        assertEquals("HTML", fileType(file("report.html", "text/html")))
        assertEquals("PDF", fileType(file("report.pdf", "application/pdf")))
        assertEquals("KT", fileType(file("Main.kt", "text/plain")))
        assertNull(fileType(file("blob", "application/octet-stream")))
    }
}
