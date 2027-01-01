@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.mandel.layer.leaf.api

import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.appapi.*
import dev.mandel.layer.leaf.LeafApp
import dev.mandel.layer.leaf.LeafController
import dev.mandel.layer.leaf.catalog.*
import dev.mandel.layer.leaf.core.Book
import dev.mandel.layer.leaf.core.Filter
import dev.mandel.layer.leaf.db.*
import dev.mandel.layer.leaf.reader.Books
import dev.mandel.layer.leaf.reader.OpenBook
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.services.content.Content
import org.readium.r2.shared.publication.services.content.content

class LeafAppApiService : BaseAppApiService() {
    override fun register(api: AppApiRegistry) {
        val controller = (application as LeafApp).controller
        LeafApi(controller).register(api)
    }
}

private fun JSONObject.limit() = optInt("limit", DEFAULT_LIST_LIMIT).coerceIn(1, MAX_LIST_LIMIT)
private fun JSONObject.offset() = optString("cursor", "0").toInt().also { require(it >= 0) }

private fun page(items: List<JSONObject>, args: JSONObject): JSONObject {
    val limit = args.limit()
    return JSONObject().put("items", JSONArray(items.take(limit))).apply {
        if (items.size > limit) put("nextCursor", (args.offset() + limit).toString())
    }
}

private fun Book.metadata() = JSONObject().put("id", id).put("title", title).put("author", author)
    .put("format", format).put("local", local).put("added", added).put("status", status)
    .put("percent", percent).put("finished", finished).put("labels", JSONArray(labels))

internal fun listBooks(books: List<Book>, args: JSONObject): JSONObject {
    val filter = Filter(args.optString("query"), args.optString("status").lowercase().replaceFirstChar { it.uppercase() },
        args.optString("label"), args.optString("format").uppercase())
    return page(filter.apply(books).drop(args.offset()).take(args.limit() + 1).map { it.metadata() }, args)
}

internal fun searchEnd(scope: String, units: Int, savedUnit: Int?): Int = when (scope) {
    "wholeBook" -> units
    "readSoFar" -> savedUnit?.takeIf { it in 0 until units } ?: 0
    else -> throw AppApiError("INVALID_SCOPE", "Use readSoFar or wholeBook")
}

internal class LeafApi(private val controller: LeafController) {
    private val db get() = controller.db
    private val catalog by lazy { Catalog(controller) }
    // The controller's Activity-independent DB is local. Never wait for a Layer exchange.
    private val ready get() = controller.localReady

    fun register(api: AppApiRegistry) = with(api) {
        val id = "id" to "string"
        val query = "query" to "string"
        val limit = "limit" to "integer"
        val cursor = "cursor" to "string"
        val labels = "labels" to "array"
        fun byId(vararg fields: Pair<String, String>) = inputSchema(id, *fields, required = listOf("id"))
        method("books", "List library metadata, availability and progress",
            inputSchema = inputSchema(query, "format" to "string", "status" to "string", "label" to "string", limit, cursor)) { a, _ ->
            ready.await()
            AppApiResult(listBooks(db.library(), a))
        }
        method("book", "Book details, saved place, highlights and bookmarks", sensitivity = "private",
            inputSchema = byId("markLimit" to "integer", "markCursor" to "string")) { a, _ ->
            val book = find(a)
            val marks = db.marks(book.id)
            val markOffset = a.optString("markCursor", "0").toInt().also { require(it >= 0) }
            val markLimit = a.optInt("markLimit", MAX_LIST_LIMIT).coerceIn(1, MAX_LIST_LIMIT)
            val slice = marks.drop(markOffset).take(markLimit + 1)
            AppApiResult(book.metadata().put("source", book.source)
                .put("language", db.get(Key(BOOK, book.id))?.fields?.get("language"))
                .put("locator", book.current?.let { JSONObject(it.value) })
                .put("marks", JSONArray(slice.take(markLimit).map {
                    JSONObject().put("id", it.id).put("unit", it.unit).put("locator", JSONObject(it.locator))
                        .put("label", it.label).put("quote", it.quote.take(4096)).put("bookmark", it.ink == -1)
                        .put("notes", JSONArray(it.notes.map { note -> note.value.take(4096) }))
                })).put("markCount", marks.size).apply {
                    if (slice.size > markLimit) put("nextMarkCursor", (markOffset + markLimit).toString())
                })
        }
        method("toc", "Local table of contents", inputSchema = byId()) { a, _ ->
            local(a) { _, copy ->
                val pub = copy.publication
                val entries = JSONArray()
                fun visit(links: List<Link>, depth: Int) {
                    for (link in links) {
                        if (entries.length() >= MAX_LIST_LIMIT || depth > 16) return
                        val locator = pub.locatorFromLink(link)
                        entries.put(JSONObject().put("title", link.title ?: locator?.title.orEmpty())
                            .put("depth", depth).put("locator", locator?.toJSON()))
                        visit(link.children, depth + 1)
                    }
                }
                visit(pub.tableOfContents.ifEmpty { pub.readingOrder }, 0)
                JSONObject().put("items", entries)
            }
        }
        method("search", "Search indexed text. Default wholeBook searches all indexed units; pass scope='readSoFar' to stay before your saved place.",
            sensitivity = "private", inputSchema = inputSchema(id, query, "scope" to "string", limit, cursor,
                required = listOf("id", "query"))) { a, _ ->
            local(a) { book, copy ->
                val scope = a.optString("scope", "wholeBook")
                val end = searchEnd(scope, copy.units, if (scope == "readSoFar") copy.savedUnit(book) else null)
                search(book.id, a, end)
            }
        }
        method("excerpt", "Excerpt from a zero-based unit or locator (default saved place). Pass cursor (char offset) to continue.", sensitivity = "private",
            inputSchema = byId("locator" to "object", "unit" to "integer", "maxChars" to "integer", cursor)) { a, _ ->
            local(a) { book, copy -> copy.excerpt(book, a) }
        }
        method("catalog", "Search a configured OPDS catalog", network = true,
            inputSchema = inputSchema(query, "catalogId" to "string", limit, required = listOf("query"))) { a, _ ->
            ready.await()
            val sources = catalog.sources()
            val source = sources.firstOrNull { it.id == a.optString("catalogId", sources.first().id) }
                ?: throw AppApiError("UNKNOWN_CATALOG", "Choose a configured catalog")
            val conn = catalog.connect(source) ?: throw AppApiError("SIGN_IN", "Connect catalog in Leaf")
            val feed = catalog.page(conn.url, conn, false)
            val template = feed.search ?: throw AppApiError("NO_SEARCH", "Catalog has no search link")
            val url = catalog.search(conn.url, template, conn, a.getString("query"))
            val entries = catalog.page(url, conn, true).entries.take(a.limit())
            AppApiResult(JSONObject().put("catalogId", source.id).put("catalogs", JSONArray(sources.map { it.id }))
                .put("items", JSONArray(entries.map { entry ->
                    JSONObject().put("title", entry.title).put("author", entry.author)
                        .put("files", JSONArray(entry.files.map { (format, link) ->
                            JSONObject().put("format", format).put("url", link)
                        }))
                })))
        }
        method("add", "Import an EPUB or PDF from an HTTPS URL or file descriptor", mutating = true,
            network = true, acceptsInputFd = true, inputSchema = inputSchema("name" to "string", labels,
                "url" to "string", "expectedSha256" to "string")) { a, fd ->
            ready.await()
            val requestedLabels = a.labels()
            val hash = try { add(a, fd) } catch (_: EditionMismatch) {
                throw AppApiError("HASH_MISMATCH", "The file does not match expectedSha256")
            }
            val book = book(hash)
            if (requestedLabels != null) db.metadata(book, book.title, book.author, book.labels + requestedLabels, book.finished)
            controller.sync.resume()
            AppApiResult(book(hash).metadata())
        }
        method("importFile", "Import a local EPUB or PDF from a file descriptor (offline-safe, no network)", mutating = true,
            network = false, acceptsInputFd = true, inputSchema = inputSchema("name" to "string", labels,
                "expectedSha256" to "string")) { a, fd ->
            ready.await()
            require(fd != null) { "Input file descriptor required" }
            val requestedLabels = a.labels()
            val hash = try { add(a, fd) } catch (_: EditionMismatch) {
                throw AppApiError("HASH_MISMATCH", "The file does not match expectedSha256")
            }
            val book = book(hash)
            if (requestedLabels != null) db.metadata(book, book.title, book.author, book.labels + requestedLabels, book.finished)
            controller.sync.resume()
            AppApiResult(book(hash).metadata())
        }
        method("update", "Replace labels or set finished", mutating = true,
            inputSchema = byId(labels, "finished" to "boolean")) { a, _ ->
            val book = find(a)
            require(a.has("labels") || a.has("finished"))
            db.metadata(book, book.title, book.author, a.labels() ?: book.labels,
                if (a.has("finished")) a.get("finished") as Boolean else book.finished)
            controller.sync.resume()
            AppApiResult(book(book.id).metadata())
        }
    }

    private fun JSONObject.labels(): Set<String>? {
        if (!has("labels")) return null
        val array = getJSONArray("labels")
        require(array.length() <= MAX_LIST_LIMIT)
        return (0 until array.length()).map { (array.get(it) as String).trim().also { s -> require(s.length in 1..100) } }.toSet()
    }

    private suspend fun add(a: JSONObject, fd: ParcelFileDescriptor?): String {
        require((fd != null) xor a.has("url"))
        val name = a.optString("name", "Book")
        val expected = a.optString("expectedSha256").lowercase().ifEmpty { null }
        if (fd != null) {
            val size = fd.statSize
            return ParcelFileDescriptor.AutoCloseInputStream(fd).use { controller.importer.import(it, name, size, expected) }
        }
        val url = secure(a.getString("url")).toString()
        return catalog.get(url, Connection(url), "application/epub+zip, application/pdf, application/octet-stream").use {
            val body = requireNotNull(it.body)
            controller.importer.import(body.byteStream(), name, body.contentLength(), expected)
        }
    }

    private fun book(id: String) = db.library().firstOrNull { it.id == id }
        ?: throw AppApiError("NOT_FOUND", "Unknown book")
    private suspend fun find(a: JSONObject): Book {
        ready.await()
        return book(a.getString("id"))
    }
    private suspend fun local(a: JSONObject, block: suspend (Book, OpenBook) -> JSONObject): AppApiResult {
        val book = find(a)
        val file = db.file(book.id)
        if (!book.local || !file.isFile) throw AppApiError("NO_LOCAL_COPY", "Import the original file on this phone")
        return Books(controller.app).open(file).use { AppApiResult(block(book, it)) }
    }

    private val OpenBook.units get() = pdf?.pageCount ?: publication.readingOrder.size
    private fun OpenBook.savedUnit(book: Book) = book.current?.let { unit(JSONObject(it.value)) }
    private fun OpenBook.unit(json: JSONObject): Int {
        val loc = Locator.fromJSON(json) ?: throw AppApiError("INVALID_LOCATOR", "Unknown place")
        val index = if (pdf != null) loc.locations.position?.minus(1) else
            publication.readingOrder.withIndex().singleOrNull { it.value.url().removeFragment() == loc.href.removeFragment() }?.index
        return index?.takeIf { it in 0 until units } ?: throw AppApiError("INVALID_LOCATOR", "Ambiguous or unknown place")
    }

    private suspend fun OpenBook.excerpt(book: Book, args: JSONObject): JSONObject {
        val max = args.optInt("maxChars", 2000).coerceIn(1, 12000)
        val offset = args.offset()
        val need = offset + max + 1
        val locator = args.optJSONObject("locator") ?: book.current?.let { JSONObject(it.value) }
        val index = if (args.has("unit")) args.getInt("unit") else locator?.let { unit(it) } ?: 0
        require(index in 0 until units)
        val full = pdf?.text(index) ?: buildString {
            val start = if (!args.has("unit") && locator != null) requireNotNull(Locator.fromJSON(locator))
                else requireNotNull(publication.locatorFromLink(publication.readingOrder[index]))
            val content = publication.content(start)?.iterator() ?: return@buildString
            while (length < need) {
                currentCoroutineContext().ensureActive()
                val item = content.nextOrNull() ?: break
                if (item.locator.href.removeFragment() != start.href.removeFragment()) break
                if (item is Content.TextElement) appendLine(item.text)
            }
        }
        if (full.isBlank()) noText()
        if (offset >= full.length) {
            return JSONObject().put("unit", index).put("totalUnits", units).put("text", "").put("truncated", false)
        }
        val slice = full.substring(offset)
        val truncated = slice.length > max
        val endIdx = when {
            !truncated -> slice.length
            slice[max - 1].isHighSurrogate() -> if (max == 1 && slice.length >= 2) 2 else max - 1
            else -> max
        }
        val more = endIdx < slice.length
        return JSONObject().put("unit", index).put("totalUnits", units)
            .put("text", slice.substring(0, endIdx))
            .put("truncated", more).apply {
                if (more) put("nextCursor", (offset + endIdx).toString())
            }
    }

    private fun noText(): Nothing = throw AppApiError("NO_EXTRACTABLE_TEXT", "No extractable text in this range")

    internal fun search(id: String, args: JSONObject, end: Int): JSONObject {
        val terms = Regex("[\\p{L}\\p{N}]+").findAll(args.getString("query")).map { it.value }.toList()
        require(terms.size in 1..32)
        if (end == 0) return page(emptyList(), args)
        val sql = db.readableDatabase
        val range = arrayOf(id, end.toString())
        var indexed = 0
        sql.rawQuery("SELECT count(DISTINCT unit),max(length(trim(body))) FROM block WHERE book=? AND unit<?", range).use {
            it.moveToFirst()
            indexed = it.getInt(0)
            if (indexed == 0) throw AppApiError("INDEX_INCOMPLETE", "Leaf has not indexed this range")
            if (it.getInt(1) == 0) noText()
        }
        val query = terms.joinToString(" ") { "\"$it\"" }
        val hits = mutableListOf<JSONObject>()
        sql.rawQuery("""SELECT b.unit,b.ordinal,snippet(terms,'','','…',0,24)
            FROM terms JOIN block b ON terms.docid=b.id WHERE b.book=? AND b.unit<? AND terms MATCH ?
            ORDER BY b.unit,b.ordinal LIMIT ? OFFSET ?""",
            range + arrayOf(query, (args.limit() + 1).toString(), args.offset().toString())).use {
            while (it.moveToNext()) hits += JSONObject().put("unit", it.getInt(0)).put("ordinal", it.getInt(1))
                .put("snippet", it.getString(2).take(380))
        }
        return page(hits, args).apply {
            if (indexed < end) {
                put("partial", true)
                put("indexedUnits", indexed)
                put("totalUnits", end)
            }
        }
    }
}
