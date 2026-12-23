@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.mandel.layer.leaf

import dev.mandel.layer.leaf.reader.Books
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

internal fun epub(dir: File) = File(dir, "test.epub").apply {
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
            <item id="b" href="two.xhtml" media-type="application/xhtml+xml"/></manifest>
            <spine><itemref idref="a"/><itemref idref="b"/></spine></package>""")
        for (chapter in listOf("one", "two")) {
            add("$chapter.xhtml", """<html xmlns="http://www.w3.org/1999/xhtml"><head><title>$chapter</title></head>
                <body><p>Nell took the <em>key</em> in $chapter.</p><p hidden="">Invisible</p></body></html>""")
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BooksTest {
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
