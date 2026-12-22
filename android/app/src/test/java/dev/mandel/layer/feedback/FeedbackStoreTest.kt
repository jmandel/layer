package dev.mandel.layer.feedback

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackStoreTest {
    @Test
    fun roundTripOpenFeedbackOmitsNullReplyFields() {
        val original = FeedbackItem(
            id = "1734830000000-ab12cd34",
            appName = "Pods",
            appPackage = "dev.mandel.layer.pods",
            appVersion = "0.1",
            screen = "Player",
            folded = true,
            dark = true,
            text = "Mini player scrub bar feels a bit tight when folded.",
            status = FeedbackItem.STATUS_OPEN,
            createdAtMs = 1734830000000L,
            reply = null,
            resolvedAtMs = null,
        )

        val encoded = FeedbackStore.encodeJson(original)
        assertFalse(encoded.has("reply"))
        assertFalse(encoded.has("resolvedAtMs"))

        val decoded = FeedbackStore.decodeJson(original.id, JSONObject(encoded.toString()))
        assertEquals(original, decoded)
        assertFalse(decoded.isResolved)
        assertNull(decoded.reply)
        assertNull(decoded.resolvedAtMs)
    }

    @Test
    fun roundTripResolvedFeedbackPreservesStatusReplyAndResolvedAtMs() {
        val original = FeedbackItem(
            id = "1734831234567-ef567890",
            appName = "Reed",
            appPackage = "dev.mandel.layer.reed",
            appVersion = "0.1",
            screen = "Feed",
            folded = false,
            dark = false,
            text = "Add a stop button while AI explanation is streaming.",
            status = FeedbackItem.STATUS_RESOLVED,
            createdAtMs = 1734831234567L,
            reply = "Added a 48 dp Stop button inside ExplanationCard.",
            resolvedAtMs = 1734839999000L,
        )

        val encoded = FeedbackStore.encodeJson(original)
        assertEquals("resolved", encoded.getString("status"))
        assertEquals(original.reply, encoded.getString("reply"))
        assertEquals(original.resolvedAtMs, encoded.getLong("resolvedAtMs"))

        val decoded = FeedbackStore.decodeJson(original.id, JSONObject(encoded.toString()))
        assertEquals(original, decoded)
        assertTrue(decoded.isResolved)
    }

    @Test
    fun decodeHandlesJsonNullAndMissingOptionalFields() {
        val raw = JSONObject()
            .put("appName", "Codes")
            .put("appPackage", "dev.mandel.layer.totp")
            .put("appVersion", "0.1")
            .put("screen", "List")
            .put("folded", true)
            .put("dark", true)
            .put("text", "Unlock was fast!")
            .put("createdAtMs", 1734840000000L)
            .put("reply", JSONObject.NULL)
            .put("resolvedAtMs", JSONObject.NULL)

        val decoded = FeedbackStore.decodeJson("fb-1", raw)
        assertEquals(FeedbackItem.STATUS_OPEN, decoded.status)
        assertNull(decoded.reply)
        assertNull(decoded.resolvedAtMs)
    }

    @Test
    fun sortNewestFirstOrdersByCreatedAtDescending() {
        val older = FeedbackItem("id-1", "Layer", "dev.mandel.layer", "0.1", "Home", true, true, "first", createdAtMs = 1000L)
        val newer = FeedbackItem("id-2", "Pass", "dev.mandel.layer.pass", "0.1", "List", false, true, "second", createdAtMs = 2000L)
        val sameTs = FeedbackItem("id-3", "Pods", "dev.mandel.layer.pods", "0.1", "Feeds", true, false, "third", createdAtMs = 2000L)

        val sorted = FeedbackStore.sortNewestFirst(listOf(older, newer, sameTs))
        assertEquals(listOf("id-3", "id-2", "id-1"), sorted.map { it.id })
    }
}
