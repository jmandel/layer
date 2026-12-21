package dev.mandel.layer.reed.ai

import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.InputModality
import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.reed.ReedController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageReaderPolicyTest {

    @Test
    fun sniffImageMimeDetectsMagicBytesOverExtensionlessOrMismatchedUrls() {
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00)
        assertEquals(
            "image/png",
            ImageReaderEngine.sniffImageMime(pngHeader, "https://cdn.bsky.app/img/feed_fullsize/plain/did:plc:abc/bafkrei@jpeg"),
        )

        val jpegHeader = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertEquals(
            "image/jpeg",
            ImageReaderEngine.sniffImageMime(jpegHeader, "https://pbs.twimg.com/media/Abc123?format=png&name=large"),
        )

        val webpHeader = "RIFF\u0024\u0000\u0000\u0000WEBP".toByteArray(Charsets.US_ASCII)
        assertEquals(
            "image/webp",
            ImageReaderEngine.sniffImageMime(webpHeader, "https://cdn.bsky.app/img/feed_fullsize/plain/extensionless"),
        )

        val gifHeader = "GIF89a\u0001\u0000".toByteArray(Charsets.US_ASCII)
        assertEquals(
            "image/gif",
            ImageReaderEngine.sniffImageMime(gifHeader, "https://example.com/media/12345"),
        )

        // Unknown/empty header falls back cleanly to URL hint or image/jpeg
        assertEquals("image/png", ImageReaderEngine.sniffImageMime(ByteArray(0), "https://example.com/chart.png"))
        assertEquals("image/jpeg", ImageReaderEngine.sniffImageMime(ByteArray(0), "https://example.com/unknown"))
    }

    @Test
    fun autoSelectionNeverStickySelectsCloudAcrossImages() {
        val localProfile = Profile(
            id = "gemma-4-e2b",
            label = "Gemma 4 E2B · On device",
            accountId = "local",
            modelId = "gemma-4-e2b",
            provider = Provider.GEMMA,
            local = true,
            inputs = setOf(InputModality.TEXT, InputModality.IMAGE),
            availability = Availability.READY,
        )
        val cloudProfile = Profile(
            id = "openrouter",
            label = "Claude Sonnet · OpenRouter",
            accountId = "openrouter",
            modelId = "anthropic/claude-sonnet-4.6",
            provider = Provider.OPENROUTER,
            local = false,
            inputs = setOf(InputModality.TEXT, InputModality.IMAGE),
            availability = Availability.READY,
        )
        val capsWithBoth = Capabilities(
            protocolVersion = 1,
            models = emptyList(),
            profiles = listOf(localProfile, cloudProfile),
            defaults = emptyMap(),
            localGranted = true,
            cloudGranted = true,
        )

        // Even if selectedLocalProfileId somehow held a cloud ID, auto-select (explicitProfileId == null) MUST stay local!
        val autoWithCloudPref = ReedController.resolveAiRoute(
            caps = capsWithBoth,
            selectedLocalProfileId = "openrouter",
            explicitProfileId = null,
        )
        assertEquals(localProfile, autoWithCloudPref.profile)
        assertFalse(autoWithCloudPref.allowCloud)

        // When only cloud is granted and no local Gemma is granted, auto-select falls back to Gemini Nano (null), never cloud!
        val capsCloudOnly = capsWithBoth.copy(profiles = listOf(cloudProfile), localGranted = false)
        val autoCloudOnly = ReedController.resolveAiRoute(
            caps = capsCloudOnly,
            selectedLocalProfileId = "openrouter",
            explicitProfileId = null,
        )
        assertNull(autoCloudOnly.profile)
        assertFalse(autoCloudOnly.allowCloud)

        // Explicit user tap on cloud profile IS allowed to use cloud.
        val explicitCloud = ReedController.resolveAiRoute(
            caps = capsWithBoth,
            selectedLocalProfileId = null,
            explicitProfileId = "openrouter",
        )
        assertEquals(cloudProfile, explicitCloud.profile)
        assertTrue(explicitCloud.allowCloud)

        // Explicit user tap on Gemini Nano selects standalone fallback without cloud.
        val explicitNano = ReedController.resolveAiRoute(
            caps = capsWithBoth,
            selectedLocalProfileId = "gemma-4-e2b",
            explicitProfileId = ReedController.GEMINI_NANO_PROFILE_ID,
        )
        assertNull(explicitNano.profile)
        assertFalse(explicitNano.allowCloud)
    }
}
