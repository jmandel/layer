package voice.layer

import android.content.Context
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.LayerError
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.json.JSONObject
import voice.core.common.DispatcherProvider
import voice.core.data.Book
import voice.core.data.BookContent
import voice.core.data.Bookmark
import voice.core.data.ListeningEvent
import voice.core.data.repo.BookRepository
import voice.core.data.repo.BookmarkRepo
import voice.core.data.store.CurrentBookStore
import voice.core.data.syncKey
import voice.core.logging.api.Logger
import voice.core.playback.PlayerController
import voice.core.playback.playstate.PlayStateManager

/**
 * Keeps book places, speeds and bookmarks in the layer (see Plan.kt for the merge, Records.kt for
 * the records). A pass runs a few seconds after Voice saved a place or a bookmark, when the play
 * state changes, when the layer has changes from another device, and when Voice comes on screen.
 */
@SingleIn(AppScope::class)
@Inject
public class LayerSync
internal constructor(
  private val context: Context,
  private val bookRepository: BookRepository,
  private val bookmarkRepo: BookmarkRepo,
  private val playerController: PlayerController,
  private val playStateManager: PlayStateManager,
  private val currentBookStore: CurrentBookStore,
  dispatcherProvider: DispatcherProvider,
) {

  private val scope = CoroutineScope(SupervisorJob() + dispatcherProvider.io)
  private val lock = Mutex()
  private val layer by lazy { LayerClient(context) }
  private val baseFile by lazy { File(context.noBackupFilesDir, "layer-sync.json") }
  private var base: Base? = null
  private var started = false

  internal fun start() {
    if (started) return
    started = true
    scope.launch {
      combine(bookRepository.flow(), bookmarkRepo.flow(), playStateManager.playStateFlow) { _, _, _
          ->
        }
        .debounce(3.seconds)
        .collect { sync() }
    }
    scope.launch {
      layerCall {
        layer.describe(BOOKMARKS, APP_NAME, listOf("title", "bookName"), listOf("bookName"))
      }
    }
  }

  internal fun requestSync() {
    scope.launch { sync() }
  }

  internal suspend fun sync() {
    lock.withLock { layerCall { syncNow() } }
  }

  private suspend fun syncNow() {
    val books =
      bookRepository.all().mapNotNull { book -> book.chapters.syncKey()?.let { it to book } }
    if (books.isEmpty()) return
    val byKey = books.groupBy(keySelector = { it.first }, valueTransform = { it.second })
    val old = base ?: readBase()
    val positions = syncPositions(byKey, old.positions)
    val bookmarks = syncBookmarks(byKey, old.bookmarks)
    val new = Base(positions, bookmarks)
    if (new != old) writeBase(new)
  }

  private suspend fun syncPositions(
    byKey: Map<String, List<Book>>,
    base: Map<String, Position>,
  ): Map<String, Position> {
    val remote = layer.list(POSITIONS).toKotlin()
    val playState = playStateManager.playState
    val newBase = base.toMutableMap()
    for ((key, copies) in byKey) {
      val played = copies.played()
      val local =
        LocalBook(
          place = played.content.place(),
          speed = played.content.playbackSpeed,
          playing = copies.any { playState == PlayStateManager.PlayState.Playing(it.id) },
        )
      val plan = planPosition(local, remote[key]?.toPosition(), base[key])
      plan.push?.let { layer.set(POSITIONS, key, it.toFields(played.name).toOrgJson()) }
      plan.apply?.let { apply -> copies.forEach { takeOver(it, apply) } }
      if (plan.base != Position()) newBase[key] = plan.base
    }
    return newBase
  }

  private suspend fun takeOver(
    book: Book,
    remote: Position,
  ) {
    // guard: the plan never takes over a playing book; this re-checks right before the seek.
    if (playStateManager.playState == PlayStateManager.PlayState.Playing(book.id)) return
    val place = remote.place
    val chapter = place?.let { book.chapters.getOrNull(it.file) ?: return }
    val ms = if (place != null && chapter != null) place.ms.coerceIn(0, chapter.duration) else null
    val speed = remote.speed ?: book.content.playbackSpeed
    val loaded =
      currentBookStore.data.first() == book.id &&
        playerController.livePlaybackState(book.id) != null
    Logger.d("Taking over from the layer (place=${place != null}, loaded=$loaded)")
    if (loaded) {
      if (chapter != null && ms != null) {
        playerController.setPosition(
          time = ms,
          id = chapter.id,
          source = ListeningEvent.Source.OtherDevice,
        )
      }
      if (remote.speed != null) playerController.setSpeed(speed)
    }
    bookRepository.updateBook(book.id) {
      if (place != null && chapter != null && ms != null) {
        it.copy(
          currentChapter = chapter.id,
          positionInChapter = ms,
          lastPlayedAt = Instant.fromEpochMilliseconds(place.playedAt),
          playbackSpeed = speed,
        )
      } else {
        it.copy(playbackSpeed = speed)
      }
    }
  }

  private suspend fun syncBookmarks(
    byKey: Map<String, List<Book>>,
    base: Map<String, BookmarkRecord>,
  ): Map<String, BookmarkRecord> {
    val chapters =
      byKey
        .flatMap { (key, copies) ->
          copies.flatMap { copy -> copy.chapters.mapIndexed { file, c -> c.id to (key to file) } }
        }
        .toMap()
    val local =
      bookmarkRepo
        .flow()
        .first()
        .mapNotNull { bookmark ->
          val (key, file) = chapters[bookmark.chapterId] ?: return@mapNotNull null
          bookmark.id.value.toString() to
            BookmarkRecord(
              book = key,
              file = file,
              ms = bookmark.time,
              title = bookmark.title,
              kind = bookmark.kind.name,
              addedAt = bookmark.addedAt.toEpochMilliseconds(),
            )
        }
        .toMap()
    val remote =
      layer
        .list(BOOKMARKS)
        .toKotlin()
        .mapNotNull { (id, fields) ->
          fields.toBookmark()?.let { id to it }
        }
        .toMap()
    val plan =
      planBookmarks(local, remote, base) { record ->
        val book = byKey[record.book]?.played()
        book != null && record.file < book.chapters.size
      }
    plan.push.forEach { (id, record) ->
      layer.set(BOOKMARKS, id, record.toFields(byKey.nameOf(record.book)).toOrgJson())
    }
    plan.deleteRemote.forEach { layer.delete(BOOKMARKS, it) }
    val newBase = plan.base.toMutableMap()
    plan.apply.forEach { (id, record) ->
      val uuid = Uuid.parseOrNull(id)
      val book = byKey[record.book]?.played()
      val chapter = book?.chapters?.getOrNull(record.file)
      if (uuid == null || book == null || chapter == null) {
        newBase -= id
        return@forEach
      }
      bookmarkRepo.addBookmark(
        Bookmark(
          bookId = book.id,
          chapterId = chapter.id,
          title = record.title,
          time = record.ms.coerceIn(0, chapter.duration),
          addedAt = Instant.fromEpochMilliseconds(record.addedAt),
          id = Bookmark.Id(uuid),
          kind = Bookmark.Kind.entries.find { it.name == record.kind } ?: Bookmark.Kind.Note,
        ),
      )
    }
    plan.deleteLocal.forEach { id ->
      Uuid.parseOrNull(id)?.let { bookmarkRepo.deleteBookmark(Bookmark.Id(it)) }
    }
    return newBase
  }

  private fun readBase(): Base {
    val read =
      try {
        if (baseFile.exists()) json.decodeFromString<Base>(baseFile.readText()) else Base()
      } catch (e: Exception) {
        // guard: a damaged file only costs the base; the next pass rebuilds it from both sides.
        Logger.w(e, "Could not read the layer sync base")
        Base()
      }
    base = read
    return read
  }

  private fun writeBase(new: Base) {
    val tmp = File(baseFile.path + ".tmp")
    tmp.writeText(json.encodeToString(new))
    if (!tmp.renameTo(baseFile)) Logger.w("Could not save the layer sync base")
    base = new
  }

  // platform: the layer app may be missing, locked or starting; the next pass tries again.
  private inline fun layerCall(action: () -> Unit) {
    try {
      action()
    } catch (e: CancellationException) {
      throw e
    } catch (e: LayerError) {
      Logger.d("Layer not available: ${e.javaClass.simpleName}")
    } catch (e: Exception) {
      Logger.w(e, "Layer sync failed")
    }
  }

  internal companion object {
    const val APP_NAME = "Voice L"
    private val json = Json { ignoreUnknownKeys = true }
  }
}

private fun List<Book>.played(): Book = maxBy { it.content.lastPlayedAt }

private fun Map<String, List<Book>>.nameOf(key: String): String = get(key)?.played()?.name ?: ""

private fun BookContent.place(): Place? {
  if (lastPlayedAt == Instant.fromEpochMilliseconds(0) || currentChapterIndex < 0) return null
  return Place(
    file = currentChapterIndex,
    ms = positionInChapter,
    playedAt = lastPlayedAt.toEpochMilliseconds(),
  )
}

private fun JSONObject.toKotlin(): Map<String, JsonObject> =
  Json.parseToJsonElement(toString()).jsonObject.mapValues { (_, v) -> v.jsonObject }

private fun JsonObject.toOrgJson(): JSONObject = JSONObject(toString())
