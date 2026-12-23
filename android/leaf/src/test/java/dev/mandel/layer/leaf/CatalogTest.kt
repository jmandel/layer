package dev.mandel.layer.leaf

import dev.mandel.layer.leaf.catalog.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CatalogTest {
    private val base = "https://example.org/books/list"

    @Test fun opds1() {
        val xml = """<feed xmlns="http://www.w3.org/2005/Atom"><title>Library</title>
            <link href="second" rel="next" type="application/atom+xml"/>
            <entry><id>urn:book:1</id><title>River</title>
            <link href="../river.epub" rel="http://opds-spec.org/acquisition/open-access" type="application/epub+zip"/>
            </entry></feed>"""
        val page = parsePage(xml.toByteArray(), base)
        assertEquals("https://example.org/books/second", page.next)
        assertEquals("EPUB" to "https://example.org/river.epub", page.entries.single().files.single())
        assertTrue(runCatching { parsePage("<html>Login</html>".toByteArray(), base) }.isFailure)
    }

    @Test fun gutenbergEditions() {
        val xml = """<feed xmlns="http://www.w3.org/2005/Atom"><title>All Books</title>
            <entry><title>River</title><content type="text">Author</content>
            <link rel="subsection" href="/books/one" type="application/atom+xml;profile=opds-catalog"/></entry>
            <entry><title>River</title><id>urn:1</id>
            <link title="EPUB3 (illustrated)" href="book.epub" rel="http://opds-spec.org/acquisition" type="application/epub+zip"/>
            </entry></feed>"""
        val items = parsePage(xml.toByteArray(), base).entries
        assertEquals("Author", items.first().author)
        assertEquals("EPUB3 (illustrated)", items.last().files.single().first)
    }

    @Test fun opds2() {
        val json = """{"metadata":{"title":"Shelf"},"links":[{"href":"find{?searchTerms}","templated":true,
            "rel":"search","type":"application/opds+json"}],"publications":[{"metadata":{"title":"Sea"},
            "links":[{"rel":"http://opds-spec.org/acquisition","href":"sea.pdf","type":"application/pdf"}]}]}"""
        val page = parsePage(json.toByteArray(), base)
        assertEquals("PDF" to "https://example.org/books/sea.pdf", page.entries.single().files.single())
        assertEquals("https://example.org/books/find?searchTerms=A%20B", searchUrl(base, page.search!!, "A B"))
    }

    @Test fun originOnly() {
        val auth = Connection(base,"me","private")
        fun header(url: String) = request(url, auth, "*/*").header("Authorization")
        assertNotNull(header(base))
        assertNull(header("https://other.org/"))
        assertNull(header("https://example.org:7777/"))
        assertTrue(runCatching { header("http://example.org/") }.isFailure)
        assertFalse(publicUrl("https://example.org/opds?token=abc"))
        assertFalse(publicUrl("https://example.org/opds/secret"))
    }
}
