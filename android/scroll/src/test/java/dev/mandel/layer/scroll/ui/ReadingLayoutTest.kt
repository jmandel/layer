package dev.mandel.layer.scroll.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import dev.mandel.layer.scroll.model.ImageInsight
import dev.mandel.layer.scroll.model.MediaItem
import dev.mandel.layer.scroll.sampleBskyPost
import org.junit.Assert.*
import org.junit.Test

class ReadingLayoutTest {
    @Test fun coverAndBothFoldBreakpointsAreIndependent() {
        for (width in listOf(360f, 599f, 600f, 663f, 664f, 673f)) {
            assertEquals(width >= 600f, splitReader(width))
            assertEquals(width >= 664f, splitFeed(width))
        }
    }

    @Test fun mixedPostsOpenTheTappedStillAndNeverReadAVideoPoster() {
        val video = MediaItem("preview", isVideo = true)
        val grid = listOf(video, MediaItem("first"), video, MediaItem("last"))
        assertEquals(0, stillIndex(grid, 0))
        assertEquals(1, stillIndex(grid, 3))
        assertEquals(listOf("first", "last"), stillMedia(grid).map { it.url })
        assertTrue(stillMedia(listOf(video)).isEmpty())
    }

    @Test fun panStaysInsideFittedImageAndResetsAtRest() {
        val state = ZoomState()
        val size = IntSize(400, 800)
        val far = Offset(1000f, -1000f)
        val bounded = state.clampOffset(far, 2f, size, 400, 400)
        assertEquals(200f, bounded.x, 0.001f)
        assertEquals(0f, bounded.y, 0.001f)
        assertEquals(Offset.Zero, state.clampOffset(far, 1f, size, 400, 400))
        assertEquals(Offset.Zero, state.clampOffset(far, 5f, size, 0, 0))
    }

    @Test fun savedHintOnlyAppearsWhenTheMatchIsInsideAnImage() {
        val post = sampleBskyPost(1).copy(media = listOf(MediaItem("cover")))
        val insights = mapOf("cover" to ImageInsight("cover", "North shore", "Alice is sailing", 1))
        assertNull(extractImageOnlySnippet(post, "alice", insights))
        assertEquals("North shore", extractImageOnlySnippet(post, "Shore", insights))
        assertEquals("Alice is sailing", extractImageOnlySnippet(post, "sailing", insights))
        assertNull(extractImageOnlySnippet(post, "unknown", insights))
    }

    @Test fun missingOcrPreservesImageIndices() {
        assertEquals(listOf("One", null, "", "Two"), readerText(listOf("One", null, "", "Two")))
    }
}
