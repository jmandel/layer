package dev.mandel.layer.leaf

import dev.mandel.layer.leaf.core.*
import dev.mandel.layer.leaf.db.*
import dev.mandel.layer.leaf.reader.Books
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

class LibraryTest {
    @Test fun layouts() {
        assertFalse(layout(360, 800, 1f, null, false).spread)
        assertTrue(layout(673, 800, 1f, null, false).spread)
        assertFalse(layout(673, 800, 1.6f, null, false).spread)
        assertFalse(layout(673, 800, 1f, Hinge(true, 200, 210), false).spread)
        assertTrue(layout(673, 800, 1f, Hinge(false, 400, 420), false).table)
        assertTrue(layout(800, 800, 1f, Hinge(true, 390, 410), false).spread)
        assertFalse(layout(800, 800, 1f, null, true).spread)
    }

    @Test fun exportEscapesTitleQuoteAndNotes() {
        val book = Book("id", "[Title]", "<A>", "PDF", 0, true, false, emptySet(), emptyList())
        val mark = Mark("m", "id", "", 1, "Page 2", "text\n# Here", 1, null,
            listOf(Branch("b", "*note*", 0, emptyMap())))
        val out = markdown(book, listOf(mark))
        assertTrue(out.contains("\\[Title\\]"))
        assertTrue(out.contains("> text\n> \\# Here"))
        assertTrue(out.contains("\\*note\\*"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OfflineTest {
    @Test fun importReopenTagDeleteAndRestore() {
        val app = RuntimeEnvironment.getApplication()
        LeafDb(app).use { db ->
            val importer = Importer(app, db)
            val bytes = epub(app.cacheDir).readBytes()
            runBlocking {
                suspend fun add(expected: String? = null) = importer.import(bytes.inputStream(), "River", -1, expected)
                val id = add()
                assertEquals(id, add())
                val book = db.library().single()
                assertTrue(book.local)
                Books(app).open(db.file(id)).use { assertEquals(book.title, it.publication.metadata.title) }
                assertTrue(runCatching { add("wrong") }.exceptionOrNull() is EditionMismatch)
                assertTrue(runCatching {
                    importer.import(bytes.inputStream(), "River", -1) { if (it.bytes > 0) error("Interrupted") }
                }.isFailure)
                assertTrue(runCatching { importer.import("PK!!!".byteInputStream(), "", 5) }.isFailure)
                assertFalse(db.dir.listFiles()!!.any { it.name.startsWith("import-") })
                db.metadata(book, "R", "A", setOf("Fiction", "#later"), true)
                assertEquals("R", Filter(label = "#later", state = "Finished").apply(db.library()).single().title)
                val key = Key(BOOK, id)
                val old = db.get(key)!!
                db.write { db.change(key, remove = true) }
                assertTrue(db.library().isEmpty())
                db.write { db.change(key, old.fields) }
                assertEquals(old.fields, db.get(key)!!.fields)
                db.file(id).delete()
                db.reconcileCopies()
                assertFalse(db.library().single().local)
                assertEquals(id, add(id))
                assertTrue(db.library().single().local)
            }
        }
    }
}
