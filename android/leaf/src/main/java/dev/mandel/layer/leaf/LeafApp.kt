package dev.mandel.layer.leaf

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
    var parked by mutableStateOf(false)
    var changed = false
    val drafts = mutableMapOf<String,String>()
}
data class Notice(val message: String, val undo: (() -> Unit)? = null)

class LeafController(val app: Application) {
    val db = LeafDb(app)
    val marginPreferences = lazy { app.getSharedPreferences("margin", 0) }
    internal val marginRequests = kotlinx.coroutines.sync.Mutex()
    private val publications = Books(app)
    val importer = Importer(app, db, publications)
    val readingPreferences = app.getSharedPreferences("reading", 0)
    private val volumeSetting by lazy { mutableStateOf(readingPreferences.getBoolean("volume", false)) }
    var volumeTurns: Boolean
        get() = volumeSetting.value
        set(value) {
            volumeSetting.value = value
            readingPreferences.edit().putBoolean("volume", value).apply()
        }

    val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val sync = dev.mandel.layer.leaf.sync.LeafSync(app, db, io)
    private val writes = Dispatchers.IO.limitedParallelism(1)
    private val covers = LruCache<String, Bitmap>(32)
    @Volatile internal var localWriter: String? = null
        private set
    internal val localReady = io.async(start = CoroutineStart.LAZY) { db.reconcileCopies() }
    val books = MutableStateFlow<List<Book>?>(null)
    val marks = MutableStateFlow<List<Mark>>(emptyList())
    val opened = MutableStateFlow<Open?>(null)
    val transfer = MutableStateFlow<Transfer?>(null)
    val notice = MutableStateFlow<Notice?>(null)
    val opening = MutableStateFlow<Book?>(null)
    private var job: Job? = null
    private var openingJob: Job? = null
    private var loading: Book? = null

    init {
        io.launch { readingPreferences.all }
        io.launch {
            var first = true
            db.libraryChanges.collect {
                // The first access to writer can synchronously commit a new device ID.
                val library = db.library()
                if (library.isNotEmpty()) localWriter = db.writer
                books.value = library
                if (first) {
                    first = false
                    localReady.await()
                }
            }
        }
        io.launch(writes) {
            opened.combine(db.markChanges) { current, _ -> current }.collect {
                val current = it ?: return@collect
                val saved = db.marks(current.item.id)
                if (opened.value === current) marks.value = saved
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

    // Prepare only the first Continue tile, and only after this device has read it.
    fun prepareRecent() {
        if (opened.value != null || opening.value != null) return
        val writer = localWriter ?: return
        val recent = books.value?.filter { it.status == "Reading" }
            ?.maxByOrNull { it.current!!.time } ?: return
        if (recent.local && recent.format == "EPUB" && recent.places.singleOrNull()?.writer == writer)
            open(recent, prepare = true)
    }

    fun open(book: Book, from: Branch? = book.current, prepare: Boolean = false) {
        if (opening.value != null) return
        val previous = opened.value
        if (previous != null) {
            if (!previous.parked) return
            if (book.id == previous.item.id && book.title == previous.item.title &&
                book.places.size <= 1 && from?.vector.orEmpty() == previous.clock) {
                previous.parked = false
                return
            }
            releaseParked()
        }
        // A tap during preparation takes over the same load.
        if (!prepare) opening.value = book
        if (loading == book && from == book.current && openingJob?.isActive == true) return
        openingJob?.cancel()
        loading = book
        openingJob = io.launch(Dispatchers.Main) {
            var handle: OpenBook? = null
            try {
                val current = withContext(Dispatchers.IO) {
                    val copy = publications.open(db.file(book.id))
                    handle = copy
                    val loc = from?.let { runCatching { Locator.fromJSON(JSONObject(it.value)) }.getOrNull() }
                    val reader = copy.reader(loc)
                    val result = Open(book, reader, from?.vector.orEmpty())
                    if (from != null && book.places.size > 1 && book.places.all { it.value == from.value }) {
                        result.clock = from.vector.advance(db.writer, book.places.map { it.vector })
                        db.savePlace(book.id, from.copy(writer = db.writer, vector = result.clock))
                        result.changed = true
                    }
                    result
                }
                current.parked = opening.value == null
                marks.value = emptyList()
                opened.value = current
                handle = null
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (opening.value != null) message("Can’t open this copy. Try importing the book again.")
            } finally {
                handle?.let { io.launch { it.close() } }
                if (coroutineContext.job === openingJob) {
                    loading = null
                    opening.value = null
                }
            }
        }
    }

    fun close(keepPage: Boolean = false) {
        openingJob?.cancel()
        opening.value = null
        flushPlace()
        val current = opened.value ?: return
        if (current.changed) {
            current.changed = false
            io.launch(writes) { db.libraryChanges.update { it + 1 } }
        }
        current.reader.userNavigation = false
        current.reader.chrome = false
        current.parked = true
        if (!keepPage) releaseParked()
    }

    fun releaseParked() {
        if (opening.value == null) openingJob?.cancel()
        val current = opened.value?.takeIf { it.parked } ?: return
        opened.value = null
        io.launch { delay(500); current.reader.book.close() }
    }

    // The UI owns the debounce timer. Once queued on the serial writer a save
    // cannot be cancelled by the next turn. Explicit conflict joins never wait.
    private var timer: Job? = null
    private var pending: (LeafDb.() -> Unit)? = null

    fun save(current: Open, loc: Locator, join: List<Branch> = emptyList()) {
        timer?.cancel()
        current.changed = true
        val time = System.currentTimeMillis()
        pending = {
            val clock = current.clock.advance(writer, join.map { it.vector })
            savePlace(current.item.id, Branch(writer, loc.toJSON().toString(), time,
                clock, loc.locations.totalProgression ?: 0.0))
            current.clock = clock
        }
        if (join.isNotEmpty()) flushPlace()
        else timer = io.launch(Dispatchers.Main) { delay(500); flushPlace() }
    }

    fun flushPlace(): Job? {
        timer?.cancel()
        timer = null
        val write = pending ?: return null
        pending = null
        return edit(write)
    }

    fun remove(key: Key) = edit {
        val old = get(key) ?: return@edit
        write(collection = key.collection) { change(key, remove = true, delay = 6000) }
        message("Removed") { edit { write(collection = key.collection) { change(key, old.fields) } } }
    }

    fun dropCopy(id: String): Job {
        if (opened.value?.item?.id == id) releaseParked()
        return edit { dropLocalCopy(id) }
    }

    private fun LeafDb.dropLocalCopy(id: String) {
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
            val removed = write(collection = MARK) {
                saved.mapNotNull { get(Key(MARK, it.id)) }.onEach { change(it.key, remove = true, delay = 6000) }
            }
            message("Bookmark removed") {
                edit { write(collection = MARK) { removed.forEach { change(it.key, it.fields) } } }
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
