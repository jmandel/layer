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
}
