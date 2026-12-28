package dev.mandel.layer.helm

import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock

/** The chats, and the work going on in them. [db] has them on disk. */
class Store(private val db: ChatDb) {
    internal val swarm = SwarmStore(db, this)

    /** Every chat, for Home. Null until read from disk. */
    val list = MutableStateFlow<List<Head>?>(null)
    /** Those in use, whole. What's here is newer than on disk, or the same. */
    val open = MutableStateFlow<Map<String, Chat>>(emptyMap())
    val runs = MutableStateFlow<Map<String, Run>>(emptyMap())
    /** Why some change isn't on disk yet. It's tried again until it is. */
    val problem = MutableStateFlow<String?>(null)
    /** The chat on screen. It stays open, as do those being worked in. Of the rest, only the last few do. */
    @Volatile var shown: String? = null
    @Volatile internal var screenOwner: String? = null
    internal val admitting = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Told of a chat as it now is on disk. */
    var wrote: (Chat) -> Unit = {}

    /** Stable run snapshots only, excluding streamed edits. Null when the run ends. */
    internal var onRunCommit: (String, Chat?) -> Unit = { _, _ -> }

    // Only [db]'s thread uses these.
    /** The open ones as they are on disk, the last used at the end. */
    private val saved = LinkedHashMap<String, Chat>()
    private val failed = HashSet<String>()
    /** Deleted, but maybe still on disk. */
    private val gone = HashSet<String>()
    /** What's to be written of a chat, by its id, besides itself and along with it. */
    private val also = HashMap<String, List<SQLiteDatabase.(String) -> Unit>>()
    /** Local-only diagnostic traces queued for persistence. Never copied by [branch]. */
    private val pendingTraces = HashMap<String, MutableList<TurnTrace>>()

    init {
        db.replaced = {
            for (id in saved.keys.toList()) { saved[id] = LOST; save(id) }
            db.later { runCatching { db.heads() }.onSuccess { h -> val ids = h.map { it.id }.toSet(); list.update { l -> l?.filter { it.id in ids || it.id in open.value } }; found { h } } }
        }
    }

    /** A chat, read from disk if it isn't open yet, which is not for the main thread. */
    fun chat(id: String): Chat? = open.value[id] ?: db.on {
        open.value[id] ?: if (id in gone) null else db.read(id)?.also { c -> open.update { it + (id to c) }; keep(id, c) }
    }

    /** A failed read must not be interpreted as deletion by a scheduled run. */
    internal fun missing(id: String) = id !in db.lost.value && "$id.json" !in db.unread &&
        id !in open.value && !db.has(id)

    // Forked workers start at zero. Count each chat's own charges once, even after eviction.
    internal fun childUsageSummary(rootId: String): BoardUsage = db.db {
        val charges = all("select id,tokens_in,tokens_out,spent from chats where id=? or agent_root_id=?", rootId, rootId) {
            getString(0) to BoardUsage(getLong(1) + getLong(2), getLong(3))
        }.toMap().toMutableMap()
        for ((id, chat) in open.value) {
            if (id == rootId || chat.agent?.rootId == rootId) charges[id] = chat.boardUsage
        }
        charges.values.fold(BoardUsage()) { sum, usage -> sum + usage }
    }

    fun run(id: String): Run? = runs.value[id]

    /** A chat that's new here. It's on disk once it's saved. One that's there but can't be read stays as it is. */
    fun add(c: Chat) {
        if (c.id in db.lost.value) return
        val n = c.numbered()
        open.update { it + (c.id to n) }
        if (n.agent == null) list.update { l -> listOf(n.head) + l.orEmpty() }
    }

    /** Puts chats as they are on disk in the list. */
    fun found(from: () -> List<Head>) = db.on {
        val heads = from().filter { it.id !in gone && open.value[it.id]?.agent == null }
        val ids = heads.map { it.id }.toSet()
        // One that's open may be newer than on disk.
        list.update { mine -> (mine.orEmpty().filter { it.id !in ids } + heads.map { open.value[it.id]?.head ?: it }).sortedByDescending { it.updatedAt } }
    }

    /** Whether there's surely no such chat, by the database and not only the list. Not for the main thread, nor for one that has a lock it wants. */
    fun absent(id: String): Boolean = db.on { id !in open.value && (id in gone || runCatching { !db.has(id) }.getOrDefault(false)) }

    fun sort() = list.update { l -> l?.sortedByDescending { it.updatedAt } }

    /** Changes a chat in memory; [save] when it has settled. */
    fun edit(id: String, save: Boolean = true, f: (Chat) -> Chat) {
        var done = false
        // It may be let go just as it's wanted.
        while (!done && chat(id) != null) open.update { m -> val c = m[id]; done = c != null; if (c == null) m else m + (id to f(c)) }
        if (done && save) save(id)
    }

    // Organization changes preserve the time of the last conversation activity.
    internal fun rename(id: String, title: String) {
        val clean = title.trim()
        require(clean.length in 1..120) { "Enter a title of 1 to 120 characters" }
        edit(id) { it.copy(title = clean) }
    }

    internal fun setPinned(id: String, pinned: Boolean) = edit(id) {
        it.copy(pinnedAt = if (pinned) System.currentTimeMillis() else null,
            archivedAt = if (pinned) null else it.archivedAt)
    }

    internal fun setArchived(id: String, archived: Boolean) = edit(id) {
        it.copy(archivedAt = if (archived) System.currentTimeMillis() else null,
            pinnedAt = if (archived) null else it.pinnedAt)
    }

    /** Has it written, by and by. */
    fun save(id: String) {
        if (run(id) != null) onRunCommit(id, open.value[id])
        open.value[id]?.takeIf { it.agent == null }?.head?.let { h -> list.update { l -> l?.map { if (it.id == id) h else it } } }
        db.later { attempt(id) }
    }

    /** Waits until all queued writes up to now have executed on the database thread. */
    fun flush() = db.on {}

    /** Keeps all that a program printed in [entry]. */
    fun printed(id: String, entry: String, text: String) = db.later { also(id, listOf { printed(it, entry, text) }) }

    /** Persists a local diagnostic trace on the database thread. Never fails the run and never copies across branches. */
    fun trace(t: TurnTrace) = db.later {
        if (t.chatId in gone) return@later
        if (t.chatId !in open.value && t.chatId !in saved && !runCatching { db.has(t.chatId) }.getOrDefault(false)) return@later
        pendingTraces.getOrPut(t.chatId) { ArrayList() }.add(t)
        flushTraces(t.chatId)
    }

    private fun flushTraces(id: String) {
        val batch = pendingTraces.remove(id) ?: return
        if (id in gone || batch.isEmpty()) return
        runCatching { db.recordTraces(batch) }
    }

    /** Adds [to], a branch of the chat [from], with all that was printed there. */
    fun branch(from: String, to: Chat) {
        add(to)
        db.later { also(to.id, listOf<SQLiteDatabase.(String) -> Unit> { branched(from, it) } + also[from].orEmpty()) }
    }

    private fun also(id: String, f: List<SQLiteDatabase.(String) -> Unit>) { also[id] = also[id].orEmpty() + f; attempt(id) }

    private fun attempt(id: String, again: Boolean = false) {
        try {
            write(id)
            failed -= id
            if (failed.isEmpty()) problem.value = null
        } catch (e: Throwable) {
            problem.value = "Helm can't save chats: ${e.message ?: e}"
            if (failed.add(id) || again) db.later(RETRY_MS) { if (id in failed) attempt(id, again = true) }
        }
    }

    /** What's written is the newest there is, and what it's compared with is what was written last. */
    private fun write(id: String) {
        if (id in gone) { also -= id; pendingTraces -= id; db.delete(id); gone -= id; return }
        val c = (if (id in also) chat(id) else open.value[id]) ?: run { also -= id; pendingTraces -= id; return }
        val traces = pendingTraces.remove(id).orEmpty()
        val extras = also[id].orEmpty().map { f -> { db: SQLiteDatabase -> db.f(id) } } +
            traces.map { t -> { db: SQLiteDatabase -> runCatching { db.recordTrace(t) }; Unit } }
        if (c !== saved[id] || extras.isNotEmpty()) db.write(saved[id], c, extras)
        also -= id
        keep(id, c)
        wrote(c)
    }

    /** [c] is on disk, so it can be let go when others were used since. */
    private fun keep(id: String, c: Chat) {
        saved.remove(id)
        saved[id] = c
        for ((k, old) in saved.entries.take(maxOf(0, saved.size - OPEN)).map { it.toPair() }) if (k != shown && k != screenOwner && k !in admitting && run(k) == null) {
            open.update { m -> if (m[k] === old) m - k else m }
            if (k !in open.value) saved.remove(k)
        }
    }

    /** Commit before publishing. The worker serializes changes to the active branch. */
    internal fun appendMessages(id: String, entries: List<Entry>, acknowledgements: List<SQLiteDatabase.() -> Unit>) = db.on {
        val before = checkNotNull(chat(id))
        fun Chat.append() = entries.fold(this) { c, e -> c.with(e.copy(parent = c.leaf)) }
        val next = before.append()
        db.write(saved[id], next, acknowledgements)
        edit(id, save = false) { if (it === before) next else it.append() }
        keep(id, next)
        save(id)
    }

    internal fun children(id: String) = db.children(id).toSet() +
        open.value.values.filter { it.agent?.rootId == id }.map { it.id }

    /** Deletes a chat, and gives the names of the files it used, as [Chat.uses] has them. */
    fun delete(id: String): Set<String> {
        val ids = children(id) + id
        val files = ids.flatMap { chat(it)?.uses.orEmpty() }.toSet()
        fun forget() { open.update { it - ids }; list.update { l -> l?.filter { it.id !in ids } } }
        forget()
        db.later {
            forget()
            for (key in ids) {
                saved.remove(key)
                pendingTraces.remove(key)
                also.remove(key)
                failed.remove(key)
            }
            gone += id
            attempt(id)
            swarm.forget(id)
        }
        return files
    }

    /** Those of [files] that surely no chat uses, on disk or not. */
    fun unused(files: Set<String>): Set<String> = db.unused(files) - open.value.values.flatMap { it.uses }.toSet()

    fun begin(r: Run) {
        runs.update { it + (r.chatId to r) }
        onRunCommit(r.chatId, open.value[r.chatId])
    }
    fun end(id: String) {
        runs.update { it - id }
        onRunCommit(id, null)
    }
    fun change(id: String, f: (Run) -> Run) = runs.update { m -> m[id]?.let { m + (id to f(it)) } ?: m }

    /** Atomically reserve a transition before queuing any Binder work. */
    fun transition(id: String, next: (Run) -> ScreenOwnership?): Run? {
        while (true) {
            val before = runs.value
            val run = before[id] ?: return null
            val state = next(run) ?: return null
            if (state == run.ownership) return null
            val updated = run.copy(ownership = state, screenErrors = 0)
            if (runs.compareAndSet(before, before + (id to updated))) return updated
        }
    }

    suspend fun awaitHelm(id: String): Run {
        val run = runs.first { it[id]?.ownership.let { state ->
            state == null || state == ScreenOwnership.Helm || state == ScreenOwnership.Stopped || state == ScreenOwnership.Finished
        } }[id]
        if (run == null || run.ownership != ScreenOwnership.Helm) throw kotlinx.coroutines.CancellationException("Stopped")
        return run
    }

    /** Close admission atomically with normal completion. */
    suspend fun finishWork(id: String) {
        while (true) {
            awaitHelm(id)
            if (transition(id) { if (it.ownership == ScreenOwnership.Helm) ScreenOwnership.Finished else null } != null) return
        }
    }

    /** Recheck inside the lock. A transfer reserves the gate immediately, then drains the current call. */
    suspend fun <T> withHelm(id: String, work: suspend () -> T): T {
        while (true) {
            val run = awaitHelm(id)
            run.operations.withLock {
                val current = this.run(id)
                if (current?.runToken != run.runToken || current.operations !== run.operations) throw kotlinx.coroutines.CancellationException("Run changed")
                if (current.ownership == ScreenOwnership.Helm) return work()
            }
        }
    }

    /** Updates [Run.status] and resets [Run.statusAt] only when the phase text actually changed. */
    fun phase(id: String, status: String, at: Long = android.os.SystemClock.elapsedRealtime(), attempt: Int? = null) = change(id) { r ->
        if (r.status == status && r.attempt == attempt) r else r.copy(status = status, statusAt = at, attempt = attempt)
    }

    fun tool(id: String, entry: String, save: Boolean = false, f: (ToolRun) -> ToolRun) =
        edit(id, save) { c -> c.update(entry) { e -> e.copy(tool = e.tool?.let(f)) } }

    private companion object {
        const val RETRY_MS = 10_000L
        const val OPEN = 8
        /** For a chat as it is on disk, when that isn't known. */
        val LOST = Chat("", "")
    }
}
