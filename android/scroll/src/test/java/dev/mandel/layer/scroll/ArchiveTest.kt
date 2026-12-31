package dev.mandel.layer.scroll

import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.db.searchText
import dev.mandel.layer.scroll.model.MediaItem
import org.junit.Assert.*
import org.junit.Test

class ArchiveTest {
    private val disk = InMemoryScrollStore()
    private fun open() = ScrollRepository(disk).apply { hydrate() }

    @Test fun timelineUsesAStableTieBreakerAndDoesNotDropOldRows() {
        val rows = (1..1307).map { sampleBskyPost(it, 1234) }
        disk.upsertPosts(rows, 1)
        val repo = open()
        assertEquals(100, repo.posts.value.size)
        repeat(13) { repo.loadOlder() }
        assertFalse(repo.more.value)
        assertEquals(rows.sortedByDescending { it.postKey }, repo.posts.value)
    }

    @Test fun savedPagesSurviveReopeningAndExhaustExactlyOnce() {
        val before = open()
        for (i in 1..121) {
            val post = sampleBskyPost(i)
            before.archive.save(post.postKey, post, i.toLong())
        }
        val archive = open().archive
        val first = archive.page(null, "")
        val second = archive.page(first.last(), "")
        val third = archive.page(second.last(), "")
        assertEquals(listOf(60, 60, 1), listOf(first.size, second.size, third.size))
        assertEquals((121L downTo 1L).toList(), (first + second + third).map { it.at })
    }

    @Test fun coldSearchIncludesPersistedOcrAndModelTextOutsideTimeline() {
        val before = open()
        val post = sampleBskyPost(1234).copy(media = listOf(MediaItem("poster", alt = "A harbor")))
        before.archive.save(post.postKey, post, 7)
        before.saveImageInsight("poster", ocrText = "100%_INK")
        open().saveImageInsight("poster", aiDescription = "A sliver of ochre")
        val after = open()
        assertTrue(after.imageInsights.value.isEmpty())
        assertTrue(after.posts.value.isEmpty())
        for (term in listOf("%_ink", "HARBOR", "ochre", "Alice")) {
            assertEquals(post, after.archive.page(null, term).single().post)
        }
        assertTrue(post.searchText().contains("a harbor"))
        assertTrue(after.archive.page(null, "100__").isEmpty())
        val loaded = after.archive.insights(listOf(post)).getValue("poster")
        assertEquals("100%_INK", loaded.ocrText)
        assertEquals("A sliver of ochre", loaded.aiDescription)
    }

    @Test fun delayedUndoCannotReplaceANewerSave() {
        val archive = open().archive
        val post = sampleBskyPost(10)
        val old = archive.save(post.postKey, post, 1)!!
        val removed = archive.save(post.postKey, null, 2)!!
        assertTrue(open().archive.page(null, "").isEmpty())
        archive.save(post.postKey, post, 3)
        assertNull(archive.save(post.postKey, post, old.at, removed.revision))
        assertEquals(3L, open().archive.pending().single().at)
    }
}
