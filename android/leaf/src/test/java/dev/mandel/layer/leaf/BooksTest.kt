@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.mandel.layer.leaf

import dev.mandel.layer.leaf.reader.Books
import dev.mandel.layer.leaf.reader.LocalContent
import org.readium.r2.shared.util.Url
import org.readium.r2.shared.util.data.Container
import org.readium.r2.shared.util.resource.InMemoryResource
import org.readium.r2.shared.util.resource.Resource
import dev.mandel.layer.leaf.reader.reader
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.services.content.content
import org.readium.r2.shared.publication.services.search.search
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun epub(dir: File, firstBody: String? = null) = File(dir, "test.epub").apply {
    ZipOutputStream(outputStream()).use { out ->
        fun add(path: String, data: String) {
            out.putNextEntry(ZipEntry(path))
            out.write(data.toByteArray())
            out.closeEntry()
        }
        add("mimetype", "application/epub+zip")
        add("META-INF/container.xml", """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
            <rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
        add("book.opf", """<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
            <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">1</dc:identifier>
            <dc:title>The River</dc:title><dc:language>en</dc:language></metadata>
            <manifest><item id="a" href="one.xhtml" media-type="application/xhtml+xml"/>
            <item id="b" href="two.xhtml" media-type="application/xhtml+xml"/>
            <item id="map" href="images/map.svg" media-type="image/svg+xml"/></manifest>
            <spine><itemref idref="a"/><itemref idref="b"/></spine></package>""")
        add("images/map.svg", """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 400 200">
            <rect width="400" height="200" fill="blue"/></svg>""")
        for (chapter in listOf("one", "two")) {
            val body = if (chapter == "one" && firstBody != null) firstBody else
                """<p>Nell took the <em>key</em> in $chapter.</p><p hidden="">Invisible</p>"""
            add("$chapter.xhtml", """<?xml version="1.0" encoding="utf-8"?>
                <!DOCTYPE html><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                <head><title>$chapter</title><meta charset="utf-8"/><script>alert(1)</script></head>
                <body>$body</body></html>""")
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BooksTest {
    @Test fun transformedPagesAreCachedWithinOnePublication() = runBlocking {
        val href = Url("chapter.xhtml")!!
        var opens = 0
        val source = object : Container<Resource> {
            override val entries = setOf(href)
            override fun get(url: Url): Resource {
                opens++
                return InMemoryResource("<html><head/><body><p>$opens</p></body></html>".toByteArray())
            }
            override fun close() {}
        }
        val content = LocalContent(source, emptyMap())
        val page = content[href]!!.read().getOrNull()!!
        assertTrue(page.decodeToString().contains("Content-Security-Policy"))
        val again = content[href]!!
        assertEquals(page.size.toLong(), again.length().getOrNull())
        assertArrayEquals(page.copyOfRange(1, 20), again.read(1L..19L).getOrNull())
        assertEquals(1, opens)
        assertFalse(page.contentEquals(LocalContent(source, emptyMap())[href]!!.read().getOrNull()!!))
    }

    @Test fun onlyStandaloneCoversSpanPagedColumns() {
        val app = RuntimeEnvironment.getApplication()
        val cover = """<img class="cover" src="images/map.svg"/>"""
        runBlocking {
            suspend fun document(body: String) = Books(app).open(epub(app.cacheDir, body)).use { book ->
                val resource = book.publication.get(book.publication.readingOrder.first())!!
                try { resource.read().getOrNull()!!.decodeToString() } finally { resource.close() }
            }
            val page = document(cover)
            assertTrue(page.contains("readium-paged-on"))
            assertEquals(1, Regex("column-span: all").findAll(page).count())
            assertFalse(document("$cover<p>Chapter one</p>").contains("column-span"))
            assertFalse(document("A caption$cover").contains("column-span"))
            assertFalse(document(cover.replace("cover", "tail")).contains("column-span"))
        }
    }

    @Test fun offlineTransformPreservesWellFormedXhtml() {
        val app = RuntimeEnvironment.getApplication()
        runBlocking {
            Books(app).open(epub(app.cacheDir)).use { book ->
                val pub = book.publication
                val resource = pub.get(pub.readingOrder.first())!!
                val data = try { resource.read().getOrNull()!! } finally { resource.close() }
                val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance()
                    .apply { isNamespaceAware = true }.newDocumentBuilder()
                val doc = parser.parse(data.inputStream())
                assertEquals("http://www.w3.org/1999/xhtml", doc.documentElement.namespaceURI)
                assertEquals(0, doc.getElementsByTagName("script").length)
                assertTrue(data.decodeToString().contains("Content-Security-Policy"))
            }
        }
    }

    @Test fun parseSearchAndResume() {
        val app = RuntimeEnvironment.getApplication()
        runBlocking {
            Books(app).open(epub(app.cacheDir)).use { book ->
                val reader = book.reader()
                assertEquals("The River", reader.pub.metadata.title)
                assertEquals(2, reader.positions.size)
                val end = reader.positions.last()
                assertEquals(end, Locator.fromJSON(end.toJSON()))
                val text = reader.pub.content()!!.text().orEmpty()
                assertTrue(text.contains("Nell"))
                assertFalse(text.contains("Invisible"))
                val hits = reader.pub.search("Nell")!!
                try {
                    assertEquals("one.xhtml", hits.next().getOrNull()!!.locators.first().href.toString())
                } finally { hits.close() }
            }
        }
    }
}
