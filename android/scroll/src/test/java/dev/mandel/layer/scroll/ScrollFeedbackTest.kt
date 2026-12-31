package dev.mandel.layer.scroll

import dev.mandel.layer.client.feedback.FeedbackCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ScrollFeedbackTest {
    @Test
    fun debugStateSurvivesCaptureEncoding() {
        val (controller) = buildController()
        val raw = scrollDebugState(controller, bridge = null)
        val encoded = requireNotNull(FeedbackCapture.encodeStateJson(raw))
        assertFalse(encoded.has("_dropped"))
        assertEquals(raw.keys, encoded.keys().asSequence().toSet())
    }
}
