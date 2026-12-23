package dev.mandel.layer.scroll.db

import dev.mandel.layer.scroll.model.Post

/** One transaction for the local state and its outbox entry. No provider calls under this lock. */
internal class ArchiveStore(
    private val db: ScrollStore,
    private val lock: Any,
    private val publish: (List<Bookmark>) -> Unit,
) {
    fun page(after: Bookmark?, query: String) = db.savedAfter(after, 60, query.trim())
    /** Never carry a SQLite cursor, transaction or unbounded payload list across provider calls. */
    fun pending(): Sequence<Bookmark> = sequence {
        var after = ""
        while (true) {
            val page = db.pending(after)
            if (page.isEmpty()) break
            yieldAll(page)
            after = page.last().key
        }
    }
    fun find(key: String) = db.bookmark(key)
    fun insights(posts: List<Post>) = posts.flatMap { it.media }.map { it.url }.distinct()
        .mapNotNull { db.loadInsight(it) }.associateBy { it.url }

    fun save(key: String, post: Post?, at: Long, expected: Long? = null): Bookmark? = synchronized(lock) {
        val old = db.bookmark(key)
        if (expected != null && old?.revision != expected) return null
        val row = Bookmark(key, post, at, (old?.revision ?: 0) + 1, pending = true)
        db.inTransaction { db.putBookmark(row) }
        publish(listOf(row))
        row
    }

    fun acknowledge(sent: Bookmark) = synchronized(lock) {
        val current = db.bookmark(sent.key)
        if (current?.pending == true && current.revision == sent.revision) {
            db.inTransaction { db.putBookmark(current.copy(pending = false)) }
        }
    }

    /** Additive page merge. A missing key is never deletion evidence. */
    fun merge(rows: List<Bookmark>, importing: Boolean) = synchronized(lock) {
        val changed = mutableListOf<Bookmark>()
        db.inTransaction {
            for (remote in rows) {
                val old = db.bookmark(remote.key)
                if (old != null && (old.pending || importing || (remote.legacyJson != null && old.legacyJson == null))) continue
                if (old != null && old.at == remote.at && old.post == remote.post &&
                    old.legacyJson == remote.legacyJson) continue
                val row = remote.copy(revision = (old?.revision ?: 0) + 1, pending = importing)
                db.putBookmark(row)
                changed += row
            }
        }
        if (changed.isNotEmpty()) publish(changed)
        changed.size
    }
}
