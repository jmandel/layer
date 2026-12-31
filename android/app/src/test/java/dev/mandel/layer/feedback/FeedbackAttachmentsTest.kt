package dev.mandel.layer.feedback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.nio.charset.StandardCharsets

class FeedbackAttachmentsTest {
    private fun fakeVp8xWebp(width: Int, height: Int, extraBytes: Int = 0): ByteArray {
        val out = ByteArray(30 + extraBytes)
        "RIFF".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 0)
        "WEBP".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 8)
        "VP8X".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 12)
        val wm1 = width - 1
        val hm1 = height - 1
        out[24] = (wm1 and 0xFF).toByte()
        out[25] = ((wm1 ushr 8) and 0xFF).toByte()
        out[26] = ((wm1 ushr 16) and 0xFF).toByte()
        out[27] = (hm1 and 0xFF).toByte()
        out[28] = ((hm1 ushr 8) and 0xFF).toByte()
        out[29] = ((hm1 ushr 16) and 0xFF).toByte()
        return out
    }

    @Test
    fun validateCaptureUrisRejectsVaultPackagesAndForgedAuthoritiesOrTokens() {
        val token = "11111111-2222-3333-4444-555555555555"
        val passUris = listOf("content://dev.mandel.layer.pass.layerfeedback/$token/shot")
        assertTrue(FeedbackAttachments.validateCaptureUriStrings("dev.mandel.layer.pass", token, passUris).isEmpty())

        val totpUris = listOf("content://dev.mandel.layer.totp.layerfeedback/$token/log")
        assertTrue(FeedbackAttachments.validateCaptureUriStrings("dev.mandel.layer.totp", token, totpUris).isEmpty())

        for (unlisted in listOf("dev.mandel.layer.passport", "dev.mandel.layer.newvault", "dev.mandel.layer.pods.debug", "com.example.other",
            "dev.mandel.layer.reed", "dev.mandel.layer.debug", "dev.mandel.layer.helm.debug", "dev.mandel.layer.leaf.debug", " dev.mandel.layer", "dev.mandel.layer.leaf ")) {
            val unlistedUris = listOf("content://${unlisted.trim()}.layerfeedback/$token/shot")
            assertTrue("Unlisted package $unlisted must be rejected", FeedbackAttachments.validateCaptureUriStrings(unlisted, token, unlistedUris).isEmpty())
        }

        for (pkg in listOf("dev.mandel.layer", "dev.mandel.layer.pods", "dev.mandel.layer.scroll", "dev.mandel.layer.helm", "dev.mandel.layer.leaf")) {
            val uri = "content://$pkg.layerfeedback/$token/shot"
            assertEquals(uri, FeedbackAttachments.validateCaptureUriStrings(pkg, token, listOf(uri))["shot"])
        }

        val validPods = listOf(
            "content://dev.mandel.layer.pods.layerfeedback/$token/shot",
            "content://dev.mandel.layer.pods.layerfeedback/$token/state",
            "content://dev.mandel.layer.pods.layerfeedback/$token/log",
            "content://dev.mandel.layer.evil.layerfeedback/$token/shot",
            "content://dev.mandel.layer.pods.layerfeedback/other-token/log",
            "content://dev.mandel.layer.pods.layerfeedback/$token/unknown",
        )
        val accepted = FeedbackAttachments.validateCaptureUriStrings("dev.mandel.layer.pods", token, validPods)
        assertEquals(setOf("shot", "state", "log"), accepted.keys)
        assertEquals("content://dev.mandel.layer.pods.layerfeedback/$token/shot", accepted["shot"])

        assertTrue(FeedbackAttachments.validateCaptureUriStrings("dev.mandel.layer.pods", "not-a-uuid", validPods).isEmpty())
    }

    @Test
    fun webpHeaderParsingAcceptsValidAndRejectsInvalidBytes() {
        val valid = fakeVp8xWebp(591, 1280, extraBytes = 64)
        assertTrue(FeedbackAttachments.isValidWebp(valid))
        assertEquals(591 to 1280, FeedbackAttachments.parseWebpDimensions(valid))

        assertFalse(FeedbackAttachments.isValidWebp("NOT_WEBP_BYTES_AT_ALL_0123456789".toByteArray()))
        assertNull(FeedbackAttachments.parseWebpDimensions(fakeVp8xWebp(5000, 100))) // > 4096 dim cap
    }

    @Test
    fun encodeBlobPayloadRoundTripsAndEnforces180KbCapEvenWithHeavyEscaping() {
        val shot = FeedbackScreenshot(fakeVp8xWebp(591, 1280, extraBytes = 4096), 591, 1280)
        val log = listOf(
            "12-21 14:04:58.201  1234  5678 W PodsPlaybackService: Player error: ERROR_CODE_IO_FILE_NOT_FOUND",
            "12-21 14:04:58.202  1234  5678 E PodsPlaybackService: Failed to load",
        ).joinToString("\n")
        val payload = FeedbackAttachmentPayload(
            screenshot = shot,
            state = mapOf("tab" to "Feeds", "playing" to "true"),
            log = log,
        )

        val encoded = FeedbackAttachments.encodeBlobPayload(payload)
        assertNotNull(encoded)
        val (json, summary) = encoded!!
        assertTrue(summary.hasScreenshot)
        assertTrue(summary.hasState)
        assertTrue(summary.hasLog)
        assertEquals(2, summary.logLines)
        assertEquals(2, summary.logErrCount)
        assertTrue(JSONObject().put("payload", json).toString().toByteArray(StandardCharsets.UTF_8).size <= FeedbackAttachments.MAX_BLOB_JSON_BYTES)

        val decoded = FeedbackAttachments.decodeBlobPayload(JSONObject(json.toString()))
        assertNotNull(decoded)
        assertEquals(shot, decoded!!.screenshot)
        assertEquals(payload.state, decoded.state)
        assertEquals(log, decoded.log)

        // Heavy escaping stress test (`"` and `\` and `<` repeated with large screenshot -> MUST stay <= 180 KB).
        val bigShot = FeedbackScreenshot(fakeVp8xWebp(1280, 720, extraBytes = 99 * 1024), 1280, 720)
        val escapedLines = (1..100).joinToString("\n") { i ->
            """12-21 14:04:58.201 1 2 W Tag: $i """ + """\"<""".repeat(120)
        }
        val tight = FeedbackAttachments.encodeBlobPayload(
            FeedbackAttachmentPayload(screenshot = bigShot, state = mapOf("k" to "v"), log = escapedLines),
            maxRecordBytes = 140 * 1024,
        )
        assertNotNull(tight)
        val tightBytes = JSONObject().put("payload", tight!!.first).toString().toByteArray(StandardCharsets.UTF_8).size
        assertTrue("Expected <= 140 KB, got $tightBytes", tightBytes <= 140 * 1024)
    }
}
