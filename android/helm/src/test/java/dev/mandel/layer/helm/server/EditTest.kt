package dev.mandel.layer.helm.server

import android.content.ClipData
import android.text.SpannableString
import android.text.style.UnderlineSpan
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class EditTest {
    @Test fun exactUnicodeAndOnlyKnownPlainSelections() {
        val text = "•–’🙂e\u0301"
        assertEquals(text, ExactText.change(null, -1, -1, text, "replace"))
        assertEquals("A${text}B", ExactText.change("A🙂B", 3, 1, text, "selection"))
        assertEquals("X${text}Y", ExactText.change("XY", 1, 1, text, "selection"))
        for (i in listOf(-1, 2, 5)) assertNull(ExactText.change("A🙂B", i, 3, text, "selection"))
        val rich = SpannableString("abc").apply { setSpan(UnderlineSpan(), 0, 2, 0) }
        assertNull(ExactText.change(rich, 0, 1, text, "selection"))
        assertNull(ExactText.change(null, 0, 0, text, "selection"))
        assertEquals("verified", ExactText.verify(text, text))
        for (changed in listOf(null, text.trimEnd('́'), "•–’🙂é", "$text ")) assertEquals("uncertain", ExactText.verify(text, changed))
    }

    private open class Port : ClipboardPaste.Port {
        var clip: ClipData? = ClipData.newHtmlText("owner", "private", "<i>private</i>")
        var during: ClipData? = null
        override fun read() = clip
        override fun write(value: ClipData) { clip = value }
        override fun clear() { clip = null }
        override fun paste(): Boolean { during = clip; return true }
        override fun waitForReader() {}
    }

    @Test fun blockedReadbackNeverPastesOrRestoresAnUnverifiedClip() {
        var reads = 0
        val port = object : Port() {
            override fun read(): ClipData? = if (++reads == 1) clip else null
        }
        val result = ClipboardPaste.run(port, "new", null)
        assertTrue(result.startsWith("error:") && "ui.setText" in result && "ui.keys" in result)
        assertFalse("private" in result)
        assertNull(port.during)
        assertEquals("new", port.clip!!.getItemAt(0).text)
    }

    @Test fun temporaryHtmlAndPlainTextNeverExposeTheSnapshot() {
        val port = Port()
        val prior = port.clip
        assertEquals("ok", ClipboardPaste.run(port, "hi", "<b>hi</b>"))
        assertEquals("<b>hi</b>", port.during!!.getItemAt(0).htmlText)
        assertSame(prior, port.clip)
        port.clip = null
        assertEquals("ok", ClipboardPaste.run(port, "hi", null))
        assertEquals("hi", port.during!!.getItemAt(0).text)
        assertNull(port.clip)
        val failure = object : Port() { override fun paste(): Boolean = error("private") }
        assertEquals("error: paste unavailable", ClipboardPaste.run(failure, "hi", null))
        assertEquals("private", failure.clip!!.getItemAt(0).text)
    }

    @Test fun ownerCopyWinsEvenWithIdenticalLabelAndText() {
        val owner = ClipData.newPlainText("helm", "same")
        val port = object : Port() { override fun waitForReader() { clip = owner } }
        assertEquals("ok", ClipboardPaste.run(port, "same", null))
        assertSame(owner, port.clip)
        val early = object : Port() { override fun write(value: ClipData) { clip = owner } }
        assertTrue(ClipboardPaste.run(early, "same", null).startsWith("error:"))
        assertNull(early.during)
        assertSame(owner, early.clip)
    }

    @Test fun chatsCannotInterleaveClipboardTransactions() {
        val active = AtomicInteger()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = List(8) {
                pool.submit<String> {
                    start.await()
                    ClipboardPaste.run(object : Port() {
                        override fun paste(): Boolean { assertEquals(1, active.incrementAndGet()); return true }
                        override fun waitForReader() { Thread.sleep(10); active.decrementAndGet() }
                    }, "test $it", null)
                }
            }
            start.countDown()
            tasks.forEach { assertEquals("ok", it.get(5, TimeUnit.SECONDS)) }
        } finally { pool.shutdownNow() }
    }

    @Test fun transientNullAndStalePriorRecoverWithoutRewriting() {
        val transientNull = object : Port() {
            var writesBeforePaste = 0
            var pasted = false
            var verifyReads = 0
            override fun write(value: ClipData) { if (!pasted) writesBeforePaste++; super.write(value) }
            override fun paste(): Boolean { pasted = true; return super.paste() }
            override fun read(): ClipData? {
                if (writesBeforePaste > 0 && !pasted && verifyReads++ == 0) return null
                return super.read()
            }
        }
        assertEquals("ok", ClipboardPaste.run(transientNull, "hi", "<b>hi</b>"))
        assertEquals(1, transientNull.writesBeforePaste)

        val prior = ClipData.newPlainText("owner", "old")
        val stalePrior = object : Port() {
            var writesBeforePaste = 0
            var pasted = false
            var verifyReads = 0
            init { clip = prior }
            override fun write(value: ClipData) { if (!pasted) writesBeforePaste++; super.write(value) }
            override fun paste(): Boolean { pasted = true; return super.paste() }
            override fun read(): ClipData? {
                if (writesBeforePaste > 0 && !pasted && verifyReads++ == 0) return prior
                return super.read()
            }
        }
        assertEquals("ok", ClipboardPaste.run(stalePrior, "hi", null))
        assertEquals(1, stalePrior.writesBeforePaste)
        assertSame(prior, stalePrior.clip)
    }

    @Test fun lostMarkerHtmlMismatchAndComplexPriorHandledSafely() {
        val lostMarker = object : Port() {
            override fun write(value: ClipData) { clip = ClipData.newPlainText("helm", value.getItemAt(0).text) }
        }
        assertTrue(ClipboardPaste.run(lostMarker, "hi", null).contains("marker lost"))
        assertNull(lostMarker.during)

        val badHtml = object : Port() {
            override fun write(value: ClipData) {
                val mutated = ClipData.newHtmlText("helm", value.getItemAt(0).text, "<i>mutated</i>")
                mutated.description.extras = value.description.extras
                clip = mutated
            }
        }
        assertTrue(ClipboardPaste.run(badHtml, "hi", "<b>hi</b>").contains("html mismatch"))
        assertNull(badHtml.during)

        val complex = object : Port() {
            init { clip = ClipData.newRawUri("img", android.net.Uri.parse("content://media/1")) }
        }
        assertEquals("ok", ClipboardPaste.run(complex, "hi", null))
        assertNull(complex.clip) // temporary clip cleared rather than left behind
    }
}
