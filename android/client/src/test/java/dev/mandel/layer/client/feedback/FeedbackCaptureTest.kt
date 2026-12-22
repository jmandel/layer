package dev.mandel.layer.client.feedback

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture

class FeedbackCaptureTest {
    @Test
    fun encodeStateCapsKeysKeyFormatValueLengthAndTotalBytes() {
        val input = LinkedHashMap<String, String>()
        input["Bad-Key!"] = "should be dropped"
        input["k".repeat(40)] = "too long key"
        for (i in 1..30) {
            input["key_$i"] = "v".repeat(200)
        }
        val json = FeedbackCapture.encodeStateJson(input)
        assertNotNull(json)
        assertTrue(json!!.getInt("_dropped") >= 8)
        assertEquals(160, json.getString("key_1").length)
        assertTrue(json.toString().toByteArray(StandardCharsets.UTF_8).size <= FeedbackCapture.MAX_STATE_BYTES)
    }

    @Test
    fun computeScaledSizeRespectsMaxEdge() {
        assertEquals(640 to 1280, FeedbackCapture.computeScaledSize(1080, 2160, 1280))
        assertEquals(800 to 600, FeedbackCapture.computeScaledSize(800, 600, 1280))
        assertEquals(0 to 0, FeedbackCapture.computeScaledSize(0, 100, 1280))
    }

    @Test
    fun providerAwaitBytesValidatesTokenPartAndExpiry() {
        val token = "11111111-2222-3333-4444-555555555555"
        val payload = "hello".toByteArray(StandardCharsets.UTF_8)
        FeedbackCaptureProvider.put(
            token = token,
            shot = CompletableFuture.completedFuture(payload),
            state = CompletableFuture.completedFuture(null),
            log = CompletableFuture.completedFuture("log".toByteArray()),
            nowElapsedMs = 1_000L,
        )
        assertArrayEquals(payload, FeedbackCaptureProvider.awaitBytes(token, "shot", nowElapsedMs = 2_000L))
        assertNull(FeedbackCaptureProvider.awaitBytes(token, "state", nowElapsedMs = 2_000L))
        assertNull(FeedbackCaptureProvider.awaitBytes("wrong-token", "shot", nowElapsedMs = 2_000L))
        // After 10-minute TTL, token expires and returns null.
        assertNull(
            FeedbackCaptureProvider.awaitBytes(
                token,
                "shot",
                nowElapsedMs = 1_000L + FeedbackCaptureProvider.TTL_MS + 1L,
            ),
        )
        FeedbackCaptureProvider.clear()
    }
}
