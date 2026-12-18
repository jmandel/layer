package dev.mandel.layer.pods.art

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PodsArtworkProviderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        PodsArtworkProvider.clearRegistryForTest()
    }

    @Test
    fun uriMappingProducesOpaqueSha256ContentUriWithZeroPii() {
        val url = "https://cdn.example.com/shows/secret-user-token/cover.jpg"
        val uriStr = PodsArtworkProvider.uriStringFor(url, ArtworkCache.TILE)
        assertNotNull(uriStr)

        // Must be content:// under Pods artwork authority and leak zero URL/host/path tokens
        assertTrue(uriStr!!.startsWith("content://${PodsArtworkProvider.AUTHORITY}/art/"))
        assertFalse(uriStr.contains("cdn.example.com"))
        assertFalse(uriStr.contains("secret-user-token"))
        assertFalse(uriStr.contains("cover.jpg"))

        val parsed = PodsArtworkProvider.parseUriString(uriStr)
        assertNotNull(parsed)
        assertEquals(64, parsed!!.sha256.length)
        assertEquals(ArtworkCache.TILE, parsed.size)
        assertEquals(url, PodsArtworkProvider.lookupRegisteredUrl(parsed.sha256))

        // Different URLs produce distinct SHA-256 keys
        val otherUri = PodsArtworkProvider.uriStringFor("https://cdn.example.com/other.png", ArtworkCache.LARGE)!!
        val otherParsed = PodsArtworkProvider.parseUriString(otherUri)!!
        assertNotEquals(parsed.sha256, otherParsed.sha256)
        assertEquals(ArtworkCache.LARGE, otherParsed.size)
    }

    @Test
    fun registerUrlRejectsNonHttpSchemesAndControlChars() {
        assertNull(PodsArtworkProvider.uriStringFor(null))
        assertNull(PodsArtworkProvider.uriStringFor(""))
        assertNull(PodsArtworkProvider.uriStringFor("   "))
        assertNull(PodsArtworkProvider.uriStringFor("file:///etc/passwd"))
        assertNull(PodsArtworkProvider.uriStringFor("content://dev.mandel.layer.pods.artwork/art/abc"))
        assertNull(PodsArtworkProvider.uriStringFor("javascript:alert(1)"))
        assertNull(PodsArtworkProvider.uriStringFor("https://example.com/a\nb.jpg"))
        assertNotNull(PodsArtworkProvider.uriStringFor("http://example.com/art.png"))
        assertNotNull(PodsArtworkProvider.uriStringFor("https://example.com/art.png"))
    }

    @Test
    fun parseUriStringRejectsPathTraversalArbitraryPathsAndInvalidSizes() {
        val validHash = PodsArtworkProvider.sha256Hex("https://example.com/cover.jpg")

        // Valid forms (explicit size and default size)
        assertEquals(
            PodsArtworkProvider.ArtworkRequest(validHash, ArtworkCache.TILE),
            PodsArtworkProvider.parseUriString("content://${PodsArtworkProvider.AUTHORITY}/art/$validHash"),
        )
        assertEquals(
            PodsArtworkProvider.ArtworkRequest(validHash, ArtworkCache.LARGE),
            PodsArtworkProvider.parseUriString("content://${PodsArtworkProvider.AUTHORITY}/art/$validHash?size=720"),
        )

        // Path traversal & encoded traversal attacks
        val badUris = listOf(
            "content://${PodsArtworkProvider.AUTHORITY}/art/../../etc/passwd",
            "content://${PodsArtworkProvider.AUTHORITY}/art/..%2f..%2fetc%2fpasswd",
            "content://${PodsArtworkProvider.AUTHORITY}/art/%2e%2e/$validHash",
            "content://${PodsArtworkProvider.AUTHORITY}/art/$validHash/../../secret",
            "content://${PodsArtworkProvider.AUTHORITY}/art/$validHash\\..\\secret",
            "content://${PodsArtworkProvider.AUTHORITY}/art/$validHash%00.png",
            "content://${PodsArtworkProvider.AUTHORITY}/art/$validHash#frag",
            "content://${PodsArtworkProvider.AUTHORITY}/other/$validHash",
            "content://${PodsArtworkProvider.AUTHORITY}/$validHash",
            "content://evil.authority/art/$validHash",
            "file://${PodsArtworkProvider.AUTHORITY}/art/$validHash",
            "content://${PodsArtworkProvider.AUTHORITY}/art/not-a-sha256",
            "content://${PodsArtworkProvider.AUTHORITY}/art/${validHash.uppercase()}", // strict lowercase hex
            "content://${PodsArtworkProvider.AUTHORITY}/art/$validHash?size=99999",
            "content://${PodsArtworkProvider.AUTHORITY}/art/$validHash?url=https://evil.com",
            "content://${PodsArtworkProvider.AUTHORITY}/art/$validHash?size=360&extra=1",
        )
        for (bad in badUris) {
            assertNull("Expected URI to be rejected: $bad", PodsArtworkProvider.parseUriString(bad))
        }
    }

    @Test
    fun isPathInsideCacheDirEnforcesCanonicalBoundary() {
        val cacheDir = tempFolder.newFolder("art")
        val inside = File(cacheDir, "abc123.webp")
        val sibling = File(tempFolder.root, "art-other/abc123.webp")
        val escaped = File(cacheDir, "../outside.txt")

        assertTrue(PodsArtworkProvider.isPathInsideCacheDir(cacheDir, inside))
        assertFalse(PodsArtworkProvider.isPathInsideCacheDir(cacheDir, sibling))
        assertFalse(PodsArtworkProvider.isPathInsideCacheDir(cacheDir, escaped))
    }

    @Test
    fun timeoutConstantEnforcesFiveSecondCeiling() {
        assertEquals(5_000L, PodsArtworkProvider.FETCH_TIMEOUT_MS)
        assertEquals(5_000L, ArtworkCache.PROVIDER_TIMEOUT_MS)
    }
}
