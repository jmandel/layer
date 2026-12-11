package voice.layer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class PlanTest {

  private fun local(
    place: Place?,
    speed: Float = 1F,
    playing: Boolean = false,
  ) = LocalBook(place, speed, playing)

  @Test
  fun `a first play here goes to an empty layer with its speed`() {
    val l = Place(2, 5_000, 1_000)
    val plan = planPosition(local(l, speed = 1.3F), remote = null, base = null)
    assertEquals(Position(l, 1.3F), plan.push)
    assertNull(plan.apply)
    assertEquals(Position(l, 1.3F), plan.base)
  }

  @Test
  fun `a book never played here and not in the layer writes nothing`() {
    val plan = planPosition(local(null), remote = null, base = null)
    assertNull(plan.push)
    assertNull(plan.apply)
  }

  @Test
  fun `a newer place from the other phone is taken over when not playing`() {
    val b = Place(0, 1_000, 100)
    val r = Place(3, 42_000, 900)
    val plan = planPosition(local(b), Position(r, 1F), Position(b, 1F))
    assertEquals(Position(r, null), plan.apply)
    assertNull(plan.push)
    assertEquals(r, plan.base.place)
  }

  @Test
  fun `a newer place from the other phone waits while the book plays here`() {
    val b = Place(0, 1_000, 100)
    val r = Place(3, 42_000, 900)
    val plan = planPosition(local(b, playing = true), Position(r, 1F), Position(b, 1F))
    assertNull(plan.apply)
    assertNull(plan.push)
    assertEquals(b, plan.base.place)
  }

  @Test
  fun `after the wait, the place played here is newer and goes to the layer`() {
    val b = Place(0, 1_000, 100)
    val r = Place(3, 42_000, 900)
    val l = Place(0, 61_000, 1_000)
    val plan = planPosition(local(l), Position(r, 1F), Position(b, 1F))
    assertEquals(l, plan.push?.place)
    assertNull(plan.apply)
  }

  @Test
  fun `taking over a place does not write it back`() {
    val r = Place(3, 42_000, 900)
    // Voice saved the seek a few ms off, with a new time.
    val l = Place(3, 42_004, 5_000)
    val plan = planPosition(local(l), Position(r, 1F), Position(r, 1F))
    assertNull(plan.push)
    assertNull(plan.apply)
  }

  @Test
  fun `an older place in the layer is overwritten`() {
    val l = Place(1, 10_000, 2_000)
    val r = Place(0, 0, 1_000)
    val plan = planPosition(local(l), Position(r, 1F), base = null)
    assertEquals(l, plan.push?.place)
    assertNull(plan.apply?.place)
  }

  @Test
  fun `a newer place in the layer wins on first contact`() {
    val l = Place(1, 10_000, 1_000)
    val r = Place(4, 0, 2_000)
    val plan = planPosition(local(l, speed = 1F), Position(r, 1.5F), base = null)
    assertEquals(Position(r, 1.5F), plan.apply)
    assertNull(plan.push)
    assertEquals(Position(r, 1.5F), plan.base)
  }

  @Test
  fun `while playing, saved places go out at most once a minute`() {
    val b = Place(1, 10_000, 100_000)
    val thirty = Place(1, 40_000, 130_000)
    assertNull(planPosition(local(thirty, playing = true), Position(b, 1F), Position(b, 1F)).push)
    val sixty = Place(1, 70_000, 160_000)
    assertEquals(
      sixty,
      planPosition(local(sixty, playing = true), Position(b, 1F), Position(b, 1F)).push?.place,
    )
  }

  @Test
  fun `while playing, a seek or a new chapter goes out at once`() {
    val b = Place(1, 10_000, 100_000)
    val seek = Place(1, 300_000, 105_000)
    assertEquals(
      seek,
      planPosition(local(seek, playing = true), Position(b, 1F), Position(b, 1F)).push?.place,
    )
    val chapter = Place(2, 0, 105_000)
    assertEquals(
      chapter,
      planPosition(local(chapter, playing = true), Position(b, 1F), Position(b, 1F)).push?.place,
    )
  }

  @Test
  fun `while playing faster, the expected place moves faster`() {
    val b = Place(1, 10_000, 100_000)
    val l = Place(1, 70_000, 130_000)
    assertNull(
      planPosition(local(l, speed = 2F, playing = true), Position(b, 2F), Position(b, 2F)).push,
    )
  }

  @Test
  fun `a pause goes out at once`() {
    val b = Place(1, 10_000, 100_000)
    val l = Place(1, 25_000, 115_000)
    assertEquals(
      l,
      planPosition(local(l, playing = false), Position(b, 1F), Position(b, 1F)).push?.place,
    )
  }

  @Test
  fun `a speed changed here goes out, one changed there comes in`() {
    val p = Place(0, 0, 1)
    assertEquals(
      Position(null, 1.5F),
      planPosition(local(p, speed = 1.5F), Position(p, 1F), Position(p, 1F)).push,
    )
    assertEquals(
      Position(null, 2F),
      planPosition(local(p, speed = 1F), Position(p, 2F), Position(p, 1F)).apply,
    )
  }

  @Test
  fun `a speed the player can't play is ignored`() {
    val p = Place(0, 0, 1)
    val plan = planPosition(local(p, speed = 1F), Position(p, 0F), Position(p, 1F))
    assertNull(plan.apply)
    assertNull(plan.push)
  }

  private fun bm(
    ms: Long = 1_000,
    title: String? = "t",
    book: String = "k",
  ) = BookmarkRecord(book = book, file = 0, ms = ms, title = title, kind = "Note", addedAt = 5)

  @Test
  fun `bookmarks added on either side reach the other`() {
    val plan =
      planBookmarks(mapOf("a" to bm()), mapOf("b" to bm(2_000)), base = emptyMap()) { true }
    assertEquals(mapOf("a" to bm()), plan.push)
    assertEquals(mapOf("b" to bm(2_000)), plan.apply)
    assertEquals(mapOf("a" to bm(), "b" to bm(2_000)), plan.base)
  }

  @Test
  fun `a bookmark deleted here is deleted in the layer, and the other way round`() {
    val base = mapOf("a" to bm(), "b" to bm())
    val plan = planBookmarks(mapOf("b" to bm()), mapOf("a" to bm()), base) { true }
    assertEquals(setOf("a"), plan.deleteRemote)
    assertEquals(setOf("b"), plan.deleteLocal)
    assertEquals(emptyMap(), plan.base)
  }

  @Test
  fun `a renamed bookmark goes the way it was changed`() {
    val base = mapOf("a" to bm(title = "old"), "b" to bm(title = "old"))
    val plan =
      planBookmarks(
        local = mapOf("a" to bm(title = "here"), "b" to bm(title = "old")),
        remote = mapOf("a" to bm(title = "old"), "b" to bm(title = "there")),
        base = base,
      ) {
        true
      }
    assertEquals(mapOf("a" to bm(title = "here")), plan.push)
    assertEquals(mapOf("b" to bm(title = "there")), plan.apply)
  }

  @Test
  fun `bookmarks of a book that is missing here stay as they are`() {
    val base = mapOf("a" to bm(book = "gone"))
    val plan =
      planBookmarks(emptyMap(), mapOf("a" to bm(book = "gone")), base) { it.book != "gone" }
    assertEquals(emptySet(), plan.deleteRemote)
    assertEquals(emptyMap(), plan.apply)
    assertEquals(base, plan.base)
  }

  @Test
  fun `records round-trip through the layer's json`() {
    val p = Position(Place(3, 1234, 99), 1.1F)
    val fields = Json.parseToJsonElement(p.toFields("Name").toString()).jsonObject
    assertEquals(p, fields.toPosition())
    val b = bm(title = null)
    assertEquals(b, Json.parseToJsonElement(b.toFields("Name").toString()).jsonObject.toBookmark())
  }
}
