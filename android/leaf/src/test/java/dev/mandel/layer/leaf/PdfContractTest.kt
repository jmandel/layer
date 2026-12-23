@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.mandel.layer.leaf

import kotlinx.coroutines.runBlocking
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
