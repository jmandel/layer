@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.mandel.layer.leaf.reader

import android.content.Context
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import io.legere.pdfiumandroid.PdfPage
import io.legere.pdfiumandroid.PdfiumCore
import io.legere.pdfiumandroid.api.Bookmark
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.publication.services.*
import org.readium.r2.shared.util.*
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.data.Container
import org.readium.r2.shared.util.data.ReadError
import org.readium.r2.shared.util.data.ReadTry
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.shared.util.pdf.PdfDocument
import org.readium.r2.shared.util.pdf.PdfDocumentFactory
import org.readium.r2.shared.util.resource.Resource
import org.readium.r2.shared.util.resource.map
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser

class OpenBook(val publication: Publication, val pdf: PdfFile?) : Closeable {
    override fun close() {
        try { publication.close() } finally { pdf?.close() }
    }
}

class Books(context: Context) {
    private val app = context.applicationContext
    private val http = DefaultHttpClient()
    private val assets = AssetRetriever(app.contentResolver, http)

    suspend fun open(file: File): OpenBook = withContext(Dispatchers.IO) {
        val asset = assets.retrieve(file).getOrNull() ?: error("Unknown format")
        val pdf = PdfFactory(file)
        var book: Publication? = null
        try {
            val parser = DefaultPublicationParser(app, http, assets, pdf)
            book = PublicationOpener(parser).open(asset, allowUserInteraction = false, onCreatePublication = {
                if (pdf.document == null) container = LocalContent(container)
            }).getOrNull() ?: error("Unreadable publication")
            require(!book.isRestricted && book.readingOrder.isNotEmpty())
            require(book.conformsTo(if (pdf.document == null) Publication.Profile.EPUB else Publication.Profile.PDF))
            book.positionsByReadingOrder()
            OpenBook(book, pdf.document)
        } catch (e: Throwable) {
            book?.close() ?: asset.close()
            pdf.document?.close()
            throw e
        }
    }
}

// Render and extract from the same offline document. Readium injects its own scripts afterwards.
private class LocalContent(private val source: Container<Resource>) : Container<Resource> by source {
    override fun get(url: Url): Resource? {
        val resource = source[url] ?: return null
        if (!url.toString().substringBefore('?').substringAfterLast('.').lowercase()
                .let { it in setOf("html", "xhtml", "htm", "xml") }) return resource
        return resource.map { bytes ->
            val doc = Jsoup.parse(bytes.inputStream(), null, "")
            doc.outputSettings().prettyPrint(false)
            doc.select("script, iframe, object, embed, base, meta[http-equiv], [hidden], [aria-hidden=true]").remove()
            doc.head().prependElement("meta").attr("http-equiv", "Content-Security-Policy")
                .attr("content", "default-src 'none'; img-src 'self' data:; font-src 'self' data:; " +
                    "style-src 'self' 'unsafe-inline'; script-src https://readium/assets/readium/scripts/; base-uri 'none'")
            Try.success(doc.outerHtml().toByteArray())
        }
    }
}

private class PdfFactory(val file: File) : PdfDocumentFactory<PdfFile> {
    override val documentType = PdfFile::class
    var document: PdfFile? = null
    override suspend fun open(resource: Resource, password: String?): ReadTry<PdfFile> = try {
        val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val native = try { PdfiumCore().newDocument(fd, password) } catch (e: Throwable) {
            fd.close()
            throw e
        }
        try {
            Try.success(PdfFile(native).also { document = it })
        } catch (e: Throwable) {
            native.close()
            throw e
        }
    } catch (e: Exception) {
        Try.failure(ReadError.Decoding(e))
    }
}

class PdfFile(private val native: io.legere.pdfiumandroid.PdfDocument) : PdfDocument {
    private var closed = false
    override val pageCount = native.getPageCount().also { require(it > 0) }
    private val meta = native.getDocumentMeta()
    override val title = meta.title
    override val author = meta.author
    private fun node(item: Bookmark): PdfDocument.OutlineNode =
        PdfDocument.OutlineNode(item.title, item.pageIdx.toInt() + 1, item.children.map(::node))
    override val outline = native.getTableOfContents().map(::node)

    @Synchronized fun <T> page(index: Int, block: (PdfPage) -> T): T {
        check(!closed)
        return requireNotNull(native.openPage(index)).use(block)
    }

    fun text(index: Int) = page(index) { p ->
        p.openTextPage().use { it.textPageGetText(0, it.textPageCountChars()).orEmpty() }
    }

    fun render(index: Int, maxSide: Int) = page(index) { p ->
        val w = p.getPageWidthPoint().coerceAtLeast(1)
        val h = p.getPageHeightPoint().coerceAtLeast(1)
        val scale = maxSide.coerceIn(1, 3072).toDouble() / maxOf(w, h)
        val bitmap = Bitmap.createBitmap((w * scale).toInt().coerceAtLeast(1),
            (h * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        p.renderPageBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, true)
        bitmap
    }

    override suspend fun cover(context: Context): Bitmap = render(0, 480)
    @Synchronized override fun close() {
        if (!closed) native.close()
        closed = true
    }
}
