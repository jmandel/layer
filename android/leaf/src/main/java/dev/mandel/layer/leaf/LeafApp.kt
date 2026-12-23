package dev.mandel.layer.leaf

import android.app.Application
import android.net.Uri
import android.util.LruCache
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.mandel.layer.leaf.core.*
import dev.mandel.layer.leaf.db.*
import dev.mandel.layer.leaf.reader.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import org.readium.r2.shared.publication.Locator

class LeafApp : Application() {
    val controller by lazy { LeafController(this) }
}

class Open(val item: Book, val reader: Reader, @Volatile var clock: Vector) {
    val drafts = mutableMapOf<String,String>()
}
data class Notice(val message: String, val undo: (() -> Unit)? = null)

class LeafController(val app: Application) {
    val db = LeafDb(app)
    val marginPreferences = lazy { app.getSharedPreferences("margin", 0) }
    val importer = Importer(app, db)
    val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val sync = dev.mandel.layer.leaf.sync.LeafSync(app, db, io)
    private val writes = Dispatchers.IO.limitedParallelism(1)
    private val covers = LruCache<String, Bitmap>(32)
    val books = MutableStateFlow<List<Book>?>(null)
    val marks = MutableStateFlow<List<Mark>>(emptyList())
    val opened = MutableStateFlow<Open?>(null)
    val transfer = MutableStateFlow<Transfer?>(null)
    val notice = MutableStateFlow<Notice?>(null)
    val opening = MutableStateFlow<Book?>(null)
    private var job: Job? = null
    private var openingJob: Job? = null

    init {
        io.launch {
            db.reconcileCopies()
            db.changes.collect {
                books.value = db.library()
                opened.value?.let { marks.value = db.marks(it.item.id) }
            }
        }
    }

    fun cover(id: String): Bitmap? = covers[id]
    fun loadCover(id: String): Bitmap? = cover(id) ?: BitmapFactory.decodeFile(db.cover(id).path)?.also { covers.put(id, it) }
    fun message(text: String, undo: (() -> Unit)? = null) { notice.value = Notice(text, undo) }
    fun edit(block: LeafDb.() -> Unit) = io.launch(writes) {
        try { db.block() } catch (_: Exception) { message("Couldn’t save changes. Check storage and try again.") }
    }

    fun import(uris: List<Uri>, expected: String? = null) = transfer {
        var failed = 0
        for (uri in uris) {
            try { importer.fromUri(uri, expected) { transfer.value = it } }
            catch (e: CancellationException) { throw e }
            catch (e: EditionMismatch) { throw e }
            catch (_: Exception) { failed++ }
        }
        message(if (failed > 0) "Couldn’t read $failed file(s). Choose an unlocked EPUB or PDF."
            else if (uris.size == 1) "Book ready" else "${uris.size} books ready")
    }

    fun transfer(block: suspend () -> Unit) {
        if (job?.isActive == true) return
        transfer.value = Transfer("Opening…")
        job = io.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: EditionMismatch) { message("Different edition. Choose the original file to restore your place.") }
            catch (_: Exception) { message("Couldn’t get the book. Please try again.") }
            finally { transfer.value = null }
        }
    }

    fun cancelTransfer() { job?.cancel() }

    fun open(book: Book, from: Branch? = book.current) {
        if (opening.value != null) return
        opening.value = book
        openingJob = io.launch {
            var handle: OpenBook? = null
            try {
                handle = Books(app).open(db.file(book.id))
                val loc = from?.let { runCatching { Locator.fromJSON(JSONObject(it.value)) }.getOrNull() }
                val reader = handle.reader(loc)
                var clock = from?.vector.orEmpty()
                if (from != null && book.places.size > 1 && book.places.all { it.value == from.value }) {
                    val joined = from.vector.advance(db.writer, book.places.map { it.vector })
                    db.savePlace(book.id, from.copy(writer = db.writer, vector = joined))
                    clock = joined
                }
                val saved = db.marks(book.id)
                ensureActive()
                marks.value = saved
                opened.value = Open(book, reader, clock)
                handle = null
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message("Can’t open this copy. Try importing the book again.") }
            finally { handle?.close(); opening.value = null }
        }
    }

    fun close() {
        openingJob?.cancel()
        opened.value?.let { current ->
            opened.value = null
            io.launch { delay(500); current.reader.book.close() }
        }
    }

    fun save(current: Open, loc: Locator, join: List<Branch> = emptyList()) = edit {
        val clock = current.clock.advance(writer, join.map { it.vector })
        savePlace(current.item.id, Branch(writer, loc.toJSON().toString(), System.currentTimeMillis(),
            clock, loc.locations.totalProgression ?: 0.0))
        current.clock = clock
    }

    fun remove(key: Key) = edit {
        val old = get(key) ?: return@edit
        write { change(key, remove = true, delay = 6000) }
        message("Removed") { edit { write { change(key, old.fields) } } }
    }

    fun dropCopy(id: String) = edit {
        write { delete("copy", "book=?", arrayOf(id)) }
        val pending = io.launch {
            delay(6000)
            write {
                if (rawQuery("SELECT 1 FROM copy WHERE book=?", arrayOf(id)).use { !it.moveToFirst() }) {
                    delete("block", "book=?", arrayOf(id))
                    file(id).delete()
                    cover(id).delete()
                    covers.remove(id)
                }
            }
        }
        message("Local copy removed") {
            pending.cancel()
            edit { write { if (file(id).exists()) execSQL("INSERT OR IGNORE INTO copy VALUES(?,?)", arrayOf<Any?>(id, file(id).length())) } }
        }
    }

    fun toggleBookmark(current: Open, loc: Locator) = edit {
        // Resolve each tap on the serial writer, even if Compose hasn't seen the last one.
        val saved = marks(current.item.id).filter { it.ink == -1 && current.reader.target(it)?.bookmarks(loc) == true }
        if (saved.isEmpty()) {
            storeMark(current, loc, null, -1, "")
            message("Bookmark saved")
        } else {
            // Older versions allowed duplicate bookmarks. Undo restores their notes as well.
            val removed = write {
                saved.mapNotNull { get(Key(MARK, it.id)) }.onEach { change(it.key, remove = true, delay = 6000) }
            }
            message("Bookmark removed") {
                edit { write { removed.forEach { change(it.key, it.fields) } } }
            }
        }
    }

    fun mark(current: Open, loc: Locator, range: Passage?, ink: Int, note: String) = edit {
        storeMark(current, loc, range, ink, note)
    }

    private fun LeafDb.storeMark(current: Open, loc: Locator, range: Passage?, ink: Int, note: String) {
        val r = current.reader
        val unit = range?.page ?: if (r.pdf != null) (loc.locations.position ?: 1) - 1
            else r.pub.readingOrder.indexOfFirst { it.url() == loc.href }
        val label = if (r.pdf != null) "Page ${unit + 1}" else loc.title ?: "Section ${unit + 1}"
        saveMark(Mark(UUID.randomUUID().toString(), current.item.id, loc.toJSON().toString(), unit,
            label, range?.quote ?: loc.text.highlight.orEmpty(), ink, range, emptyList()), note)
    }
}
