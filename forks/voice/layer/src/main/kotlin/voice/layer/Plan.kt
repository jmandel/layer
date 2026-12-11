package voice.layer

import kotlin.math.abs
import kotlinx.serialization.Serializable

/*
 * The merge between this device's Voice library and the layer, as pure functions so it can be
 * tested without Android. LayerSync feeds it what Voice and the layer hold and carries out the
 * result.
 *
 * Every decision is a three-way compare against the [Base]: what this device and the layer last
 * agreed on. A value that differs from the base changed on that side since. That keeps changes
 * this device applied from bouncing back to the layer, and tells a bookmark deleted here from one
 * added elsewhere.
 */

/** Where a book is: chapter file index in the book's file list, offset in it, when played. */
@Serializable
internal data class Place(
  val file: Int,
  val ms: Long,
  val playedAt: Long,
)

/** Seeking to a place moves the player by a few ms, which is not a new place. */
internal fun Place.sameSpot(other: Place?): Boolean =
  other != null && file == other.file && abs(ms - other.ms) <= SAME_SPOT_MS

/** voice.position/<book key> as the layer holds it, or as last agreed. */
@Serializable
internal data class Position(
  val place: Place? = null,
  val speed: Float? = null,
)

/** One book on this device (the copy played last, if there are several). */
internal data class LocalBook(
  /** Null if never played here. */
  val place: Place?,
  val speed: Float,
  val playing: Boolean,
)

internal data class PositionPlan(
  /** Fields to write to the layer. */
  val push: Position? = null,
  /** What to set in Voice. */
  val apply: Position? = null,
  /** The new base. */
  val base: Position,
)

internal fun planPosition(
  local: LocalBook,
  remote: Position?,
  base: Position?,
): PositionPlan {
  val l = local.place
  val r = remote?.place
  val b = base?.place
  var pushPlace: Place? = null
  var applyPlace: Place? = null
  var newBase = b
  val remoteNewer = r != null && (l == null || r.playedAt > l.playedAt)
  // The newest place wins. A book playing here keeps its place: within the next position
  // write it is newer than the other device's anyway.
  if (r != null && remoteNewer && !r.sameSpot(b)) {
    if (!local.playing) {
      if (!r.sameSpot(l)) applyPlace = r
      newBase = r
    }
  } else if (l != null && (!l.sameSpot(b) || !l.sameSpot(r))) {
    if (!local.playing || due(l, b, local.speed)) {
      pushPlace = l
      newBase = l
    }
  }

  val rs = remote?.speed?.takeIf { it > 0F }
  val bs = base?.speed
  var pushSpeed: Float? = null
  var applySpeed: Float? = null
  var newBaseSpeed = bs
  if (bs == null) {
    // First contact for this book: the side that played last has the speed.
    when {
      rs != null && rs == local.speed -> newBaseSpeed = rs
      rs != null && remoteNewer ->
        if (!local.playing) {
          applySpeed = rs
          newBaseSpeed = rs
        }
      l != null -> {
        pushSpeed = local.speed
        newBaseSpeed = local.speed
      }
    }
  } else if (local.speed != bs) {
    pushSpeed = local.speed
    newBaseSpeed = local.speed
  } else if (rs != null && rs != bs && !local.playing) {
    applySpeed = rs
    newBaseSpeed = rs
  }

  return PositionPlan(
    push = Position(pushPlace, pushSpeed).takeIf { pushPlace != null || pushSpeed != null },
    apply = Position(applyPlace, applySpeed).takeIf { applyPlace != null || applySpeed != null },
    base = Position(newBase, newBaseSpeed),
  )
}

/**
 * While a book plays, Voice saves its place every 30 s. Those go to the layer at most once a
 * minute; a chapter change or a seek goes at once.
 */
private fun due(
  l: Place,
  b: Place?,
  speed: Float,
): Boolean {
  if (b == null || l.file != b.file) return true
  val elapsed = l.playedAt - b.playedAt
  if (elapsed >= PLAYING_WRITE_EVERY_MS || elapsed < 0) return true
  val expected = b.ms + (elapsed * speed).toLong()
  return abs(l.ms - expected) > SEEK_MS
}

/** voice.bookmark/<bookmark uuid>. [book] is the book key, [file] the chapter file index. */
@Serializable
internal data class BookmarkRecord(
  val book: String,
  val file: Int,
  val ms: Long,
  val title: String? = null,
  val kind: String = "Note",
  val addedAt: Long,
)

internal data class BookmarkPlan(
  val push: Map<String, BookmarkRecord> = emptyMap(),
  val deleteRemote: Set<String> = emptySet(),
  val apply: Map<String, BookmarkRecord> = emptyMap(),
  val deleteLocal: Set<String> = emptySet(),
  val base: Map<String, BookmarkRecord>,
)

/**
 * [local]: this device's bookmarks of books with a key. [present]: whether a record's book (and
 * chapter) is on this device. Bookmarks of other books, like on an SD card that is out, are left as
 * they are, so a missing book doesn't read as deleted bookmarks.
 */
internal fun planBookmarks(
  local: Map<String, BookmarkRecord>,
  remote: Map<String, BookmarkRecord>,
  base: Map<String, BookmarkRecord>,
  present: (BookmarkRecord) -> Boolean,
): BookmarkPlan {
  val push = mutableMapOf<String, BookmarkRecord>()
  val deleteRemote = mutableSetOf<String>()
  val apply = mutableMapOf<String, BookmarkRecord>()
  val deleteLocal = mutableSetOf<String>()
  val newBase = base.toMutableMap()
  val ids = local.keys + remote.filterValues(present).keys + base.filterValues(present).keys
  for (id in ids) {
    val l = local[id]
    val r = remote[id]?.takeIf(present)
    val b = base[id]
    when {
      l != null && r != null ->
        when {
          l == r -> newBase[id] = l
          l != b -> {
            push[id] = l
            newBase[id] = l
          }
          else -> {
            apply[id] = r
            newBase[id] = r
          }
        }
      l != null ->
        if (b != null && remote[id] == null) {
          deleteLocal += id
          newBase -= id
        } else {
          push[id] = l
          newBase[id] = l
        }
      r != null ->
        if (b != null) {
          deleteRemote += id
          newBase -= id
        } else {
          apply[id] = r
          newBase[id] = r
        }
      else -> newBase -= id
    }
  }
  return BookmarkPlan(push, deleteRemote, apply, deleteLocal, newBase)
}

/** What this device and the layer last agreed on, kept in a file of its own. */
@Serializable
internal data class Base(
  val positions: Map<String, Position> = emptyMap(),
  val bookmarks: Map<String, BookmarkRecord> = emptyMap(),
)

internal const val SAME_SPOT_MS = 1500L
internal const val SEEK_MS = 10_000L
internal const val PLAYING_WRITE_EVERY_MS = 60_000L
