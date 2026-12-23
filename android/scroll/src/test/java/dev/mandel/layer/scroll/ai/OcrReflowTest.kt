package dev.mandel.layer.scroll.ai

import dev.mandel.layer.scroll.model.Author
import dev.mandel.layer.scroll.model.ImageInsight
import dev.mandel.layer.scroll.model.MediaItem
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrReflowTest {

    @Test
    fun reflowsWrappedProseAndDehyphenates() {
        val block = OcrBlock(
            left = 40,
            top = 100,
            right = 640,
            bottom = 260,
            lines = listOf(
                OcrLine("The quick brown fox jumps over the lazy", 40, 100, 635, 128),
                OcrLine("dog and demonstrates clean wrap-", 40, 136, 620, 164),
                OcrLine("ping across soft line breaks.", 40, 172, 410, 200),
                OcrLine("A second paragraph begins here.", 40, 232, 460, 260),
            ),
        )
        val actual = OcrReflow.reflow(listOf(block))
        assertEquals(
            "The quick brown fox jumps over the lazy dog and demonstrates clean wrapping across soft line breaks.\n\nA second paragraph begins here.",
            actual,
        )
    }

    @Test
    fun preservesBulletListsAndHeadings() {
        val block = OcrBlock(
            left = 40,
            top = 50,
            right = 700,
            bottom = 260,
            lines = listOf(
                OcrLine("Key Findings", 40, 50, 260, 82),
                OcrLine("• First bullet point wraps cleanly onto", 40, 100, 695, 128),
                OcrLine("the next line without breaking.", 60, 134, 480, 162),
                OcrLine("• Second bullet point stays separate.", 40, 170, 560, 198),
                OcrLine("1. Numbered item also stays on its own line.", 40, 206, 640, 234),
            ),
        )
        val actual = OcrReflow.reflow(listOf(block))
        assertEquals(
            "Key Findings\n• First bullet point wraps cleanly onto the next line without breaking.\n• Second bullet point stays separate.\n1. Numbered item also stays on its own line.",
            actual,
        )
    }

    @Test
    fun savedSearchMatchesOcrAndGeminiNanoDescription() {
        val post = Post(
            postKey = "x:1",
            network = Network.X,
            nativeId = "1",
            url = "https://x.com/u/status/1",
            author = Author(Network.X, "u", "alice", "Alice"),
            text = "Interesting chart from today's paper",
            createdAtMs = 1L,
            sortAtMs = 1L,
            media = listOf(MediaItem(url = "https://pbs.twimg.com/media/abc.jpg")),
        )
        val insights = mapOf(
            "https://pbs.twimg.com/media/abc.jpg" to ImageInsight(
                url = "https://pbs.twimg.com/media/abc.jpg",
                ocrText = "Figure 4: Latency drops by 42% with local inference.",
                aiDescription = "A line graph comparing cloud and on-device latency across batch sizes.",
            ),
        )
        assertTrue(OcrReflow.matchesSavedQuery(post, "42%", insights))
        assertTrue(OcrReflow.matchesSavedQuery(post, "line graph", insights))
        assertTrue(OcrReflow.matchesSavedQuery(post, "alice", insights))
        assertFalse(OcrReflow.matchesSavedQuery(post, "unrelated term", insights))
    }

    @Test
    fun dedupesOverlappingScrollingScreenshots() {
        val page1 = "First paragraph.\nShared overlap line one.\nShared overlap line two."
        val page2 = "Shared overlap line one.\nShared overlap line two.\nContinuation paragraph."
        assertEquals("Continuation paragraph.", OcrReflow.dedupePageOverlap(page1, page2))
    }
}
