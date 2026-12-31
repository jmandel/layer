package dev.mandel.layer.leaf.api

import dev.mandel.layer.leaf.core.Book
import dev.mandel.layer.client.appapi.AppApiError
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LeafApiTest {
    @Test fun filtersAndPaginatesMetadataWithoutPrivateFields() {
        val books = (0..149).map {
            Book("$it", "River", "Author", "EPUB", it.toLong(), true, false, setOf("Novel"), emptyList())
        }
        val args = JSONObject("""{"query":"river","format":"epub","status":"unread","label":"Novel","limit":300}""")
        val first = listBooks(books, args)
        assertEquals(100, first.getJSONArray("items").length())
        val book = first.getJSONArray("items").getJSONObject(0)
        assertTrue(book.getBoolean("local"))
        assertFalse(book.has("marks") || book.has("locator"))
        assertEquals(50, listBooks(books, args.put("cursor", first.getString("nextCursor"))).getJSONArray("items").length())
        assertEquals(0, listBooks(books, args.put("label", "Other")).getJSONArray("items").length())
    }

    @Test fun spoilerCutIsExclusiveAndNeverGuessed() {
        assertEquals(0, searchEnd("readSoFar", 5, null))
        assertEquals(2, searchEnd("readSoFar", 5, 2))
        assertEquals(0, searchEnd("readSoFar", 5, 100))
        assertEquals(5, searchEnd("wholeBook", 5, 2))
        assertThrows(AppApiError::class.java) { searchEnd("invalid", 5, 2) }
    }
}
