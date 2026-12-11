package voice.layer

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/*
 * The layer's record fields. Each field merges on its own (last writer wins), so fields that only
 * make sense together are always written together: file, ms and playedAt of a place; every field of
 * a bookmark.
 *
 *   voice.position/<book key>  {file, ms, playedAt, book}  and  {speed}
 *   voice.bookmark/<uuid>      {book, file, ms, title, kind, addedAt, bookName}
 *
 * `book` in a position and `bookName` in a bookmark are the book's name, for people reading the
 * layer (and the layer app's Trash); Voice doesn't read them back.
 */

internal const val POSITIONS = "voice.position"
internal const val BOOKMARKS = "voice.bookmark"

internal fun Position.toFields(bookName: String): JsonObject = buildJsonObject {
  place?.let {
    put("file", it.file)
    put("ms", it.ms)
    put("playedAt", it.playedAt)
    put("book", bookName)
  }
  speed?.let { put("speed", it) }
}

internal fun JsonObject.toPosition(): Position {
  val file = int("file")
  val ms = long("ms")
  val playedAt = long("playedAt")
  val place =
    if (file != null && ms != null && playedAt != null && file >= 0) {
      Place(file, ms.coerceAtLeast(0), playedAt)
    } else {
      null
    }
  return Position(place, float("speed"))
}

internal fun BookmarkRecord.toFields(bookName: String): JsonObject = buildJsonObject {
  put("book", book)
  put("file", file)
  put("ms", ms)
  put("title", title)
  put("kind", kind)
  put("addedAt", addedAt)
  put("bookName", bookName)
}

internal fun JsonObject.toBookmark(): BookmarkRecord? {
  return BookmarkRecord(
    book = string("book") ?: return null,
    file = int("file")?.takeIf { it >= 0 } ?: return null,
    ms = long("ms") ?: return null,
    title = string("title"),
    kind = string("kind") ?: "Note",
    addedAt = long("addedAt") ?: 0,
  )
}

private fun JsonObject.primitive(name: String): JsonPrimitive? =
  (get(name) as? JsonPrimitive)?.takeUnless { it is JsonNull }

private fun JsonObject.int(name: String) = primitive(name)?.intOrNull

private fun JsonObject.long(name: String) = primitive(name)?.longOrNull

private fun JsonObject.float(name: String) = primitive(name)?.floatOrNull

private fun JsonObject.string(name: String) = primitive(name)?.takeIf { it.isString }?.content
