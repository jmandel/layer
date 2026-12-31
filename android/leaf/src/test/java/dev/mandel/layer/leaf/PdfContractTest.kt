@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.mandel.layer.leaf

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import android.graphics.Bitmap
import dev.mandel.layer.leaf.reader.PdfBitmaps
import dev.mandel.layer.leaf.reader.pdfTaps
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.readium.r2.shared.publication.services.positions
import org.readium.r2.shared.util.Try
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.data.ReadTry
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.shared.util.pdf.PdfDocument
import org.readium.r2.shared.util.pdf.PdfDocumentFactory
import org.readium.r2.shared.util.resource.Resource
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

// Exercise the real Readium PDF parser, substituting only the Android native document.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PdfContractTest {
    @get:Rule val ui = createComposeRule()

    @Test fun pdfTapsActOnReleaseAndOnlyCenterPairsZoom() {
        var taps = 0
        var zooms = 0
        ui.setContent {
            Box(Modifier.fillMaxSize().pointerInput(Unit) {
                pdfTaps(tap = { taps++; it.x > size.width * .3f }, doubleTap = { zooms++ })
            })
        }
        ui.mainClock.autoAdvance = false
        val page = ui.onRoot()
        page.performTouchInput { click() }
        assertEquals(1, taps)
        page.performTouchInput { advanceEventTime(100); click() }
        assertEquals(2, taps)
        assertEquals(1, zooms)
        page.performTouchInput { doubleClick(centerLeft) }
        assertEquals(4, taps)
        assertEquals(1, zooms)
    }

    @Test fun pageCacheKeysByResolutionAndEvictsLeastRecentlyUsed() {
        var renders = 0
        val cache = PdfBitmaps(800) { _, _ ->
            renders++
            Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
        }
        val first = cache.load(0, 1600)
        assertNotSame(first, cache.load(0, 2400))
        assertSame(first, cache.load(0, 1600))
        cache.load(1, 1600)
        assertEquals(3, renders)
        assertNull(cache.cached(0, 2400))
        assertSame(first, cache.cached(0, 1600))
    }

    @Test fun pageNumbersStartAtOne() {
        val app = RuntimeEnvironment.getApplication()
        val http = DefaultHttpClient()
        val assets = AssetRetriever(app.contentResolver, http)
        val factory = object : PdfDocumentFactory<PdfDocument> {
            override val documentType = PdfDocument::class
            override suspend fun open(resource: Resource, password: String?): ReadTry<PdfDocument> =
                Try.success(object : PdfDocument {
                    override val pageCount = 20
                    override val outline = listOf(PdfDocument.OutlineNode("End", 20, emptyList()))
                    override fun close() {}
                })
        }
        runBlocking {
            val file = File(app.cacheDir, "pages.pdf").apply { writeText("%PDF-1.7\n%%EOF\n") }
            val asset = requireNotNull(assets.retrieve(file).getOrNull())
            val parser = DefaultPublicationParser(app, http, assets, factory)
            val book = requireNotNull(PublicationOpener(parser).open(asset, allowUserInteraction = false).getOrNull())
            try {
                val positions = book.positions()
                assertEquals(20, positions.size)
                positions.forEachIndexed { index, loc ->
                    assertEquals(index + 1, loc.locations.position)
                    assertEquals("page=${index + 1}", loc.locations.fragments.single())
                }
                assertTrue(book.tableOfContents.single().href.toString().endsWith("#page=20"))
            } finally { book.close() }
        }
    }
}
