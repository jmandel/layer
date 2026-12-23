@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.mandel.layer.leaf.reader

import android.content.Context
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.util.LruCache
import io.legere.pdfiumandroid.PdfPage
import io.legere.pdfiumandroid.PdfiumCore
import io.legere.pdfiumandroid.api.Bookmark
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Entities
import org.jsoup.parser.Parser
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.publication.services.*
import org.readium.r2.shared.util.*
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.data.Container
import org.readium.r2.shared.util.data.ReadError
import org.readium.r2.shared.util.data.ReadTry
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.shared.util.mediatype.MediaType
import org.readium.r2.shared.util.pdf.PdfDocument
import org.readium.r2.shared.util.pdf.PdfDocumentFactory
import org.readium.r2.shared.util.resource.InMemoryResource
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
                if (pdf.document == null) {
                    val types = (manifest.readingOrder + manifest.resources)
                        .associate { it.url().removeFragment() to it.mediaType }
                    // Position estimates use archive lengths, even when ZIP metadata is
                    // missing. Only rendered/extracted content needs the transformed length.
                    val archive = container
                    servicesBuilder.positionsServiceFactory?.let { factory ->
                        servicesBuilder.positionsServiceFactory = {
                            factory(Publication.Service.Context(it.manifest, archive, it.services))
                        }
                    }
                    container = LocalContent(archive, types)
                }
            }).getOrNull() ?: error("Unreadable publication")
            require(!book.isRestricted && book.readingOrder.isNotEmpty())
            require(book.conformsTo(if (pdf.document == null) Publication.Profile.EPUB else Publication.Profile.PDF))
            OpenBook(book, pdf.document)
        } catch (e: Throwable) {
            book?.close() ?: asset.close()
            pdf.document?.close()
            throw e
        }
    }
}

// Render and extract from the same offline document. Readium injects its own scripts afterwards.
internal class LocalContent(
    private val source: Container<Resource>,
    private val types: Map<Url, MediaType?>,
) : Container<Resource> by source {
    private val pages = object : LruCache<Url, ByteArray>(6 * 1024 * 1024) {
        override fun sizeOf(key: Url, value: ByteArray) = value.size
    }

    override fun get(url: Url): Resource? {
        pages[url]?.let { return InMemoryResource(it) }
        val resource = source[url] ?: return null
        val type = types[url.removeQuery().removeFragment()]
        val ext = url.toString().substringBefore('?').substringBefore('#').substringAfterLast('.').lowercase()
        if (type?.isHtml != true && ext !in setOf("html", "xhtml", "htm")) return resource
        return resource.map { bytes ->
            // WebView parses application/xhtml+xml strictly. Keep namespace prefixes, case
            // and XML empty elements, and never serialize a lowercase HTML doctype.
            val xml = if (type != null) type.subtype == MediaType.XHTML.subtype else ext == "xhtml"
            val doc = Jsoup.parse(bytes.inputStream(), null, "", if (xml) Parser.xmlParser() else Parser.htmlParser())
            doc.outputSettings().prettyPrint(false).charset(Charsets.UTF_8)
            if (xml) doc.outputSettings().syntax(Document.OutputSettings.Syntax.xml).escapeMode(Entities.EscapeMode.xhtml)
            doc.select("script, iframe, object, embed, base, meta[http-equiv], [hidden], [aria-hidden=true]").remove()
            doc.head().prependElement("meta").attr("http-equiv", "Content-Security-Policy")
                .attr("content", "default-src 'none'; img-src 'self' data:; font-src 'self' data:; " +
                    "style-src 'self' 'unsafe-inline'; script-src https://readium/assets/readium/scripts/; base-uri 'none'")
            // A standalone cover has no facing text. Span the spread without changing
            // the navigator's column count or the layout of fixed pages and chapters.
            val body = doc.selectFirst("body")
            if (body != null && body.childrenSize() == 1 && body.child(0).`is`("img.cover") && body.ownText().isBlank()) {
                doc.head().select("style[data-leaf-cover]").remove()
                doc.head().appendElement("style").attr("data-leaf-cover", "").appendText(
                    ":root[style*=readium-paged-on] body { column-span: all; height: 100vh; " +
                        "display: flex; align-items: center; justify-content: center }"
                )
            }
            val root = doc.selectFirst("html") ?: return@map Try.failure(ReadError.Decoding(IllegalArgumentException()))
            val page = root.outerHtml().toByteArray()
            if (page.size <= pages.maxSize()) pages.put(url, page)
            Try.success(page)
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
