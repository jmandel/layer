package dev.mandel.layer.helm

import org.junit.Assert.*
import org.junit.Test

class ArtifactSecurityTest {
    @Test fun isolatedOrigins() {
        val origin = artifactOrigin("a-123")
        assertEquals("https://a-123.helm.invalid", origin)
        assertNotEquals(origin, artifactOrigin("b"))
        for (bad in listOf("charts", "a.b", "a@b", "../b", "")) assertTrue(runCatching { artifactOrigin(bad) }.isFailure)
        for (lib in listOf("vega", "vega-lite", "vega-interpreter", "vega-tooltip")) {
            val url = "$origin/_lib/$lib.min.js"
            assertEquals("$lib.min.js", libraryAt(origin, url))
            assertNull(libraryAt(CHART_ORIGIN, url))
            assertNull(libraryAt(origin, "$url?data"))
        }
        assertNull(libraryAt(origin, "$origin/_lib/other.js"))
        assertTrue(HTML_CSP.contains("connect-src 'none'"))
        assertTrue(CHART_CSP.contains("connect-src 'self'"))
        for (policy in listOf(HTML_CSP, CHART_CSP)) {
            assertFalse(policy.contains("unsafe-eval"))
            for (rule in listOf("default-src", "base-uri", "form-action", "frame-src", "object-src"))
                assertTrue(policy.contains("$rule 'none'"))
        }
    }

    @Test fun onlyRealExternalLinksWithGestureCanPrompt() {
        for (url in listOf("http://example.org", "https://example.org/path?q=42")) {
            assertEquals("example.org", externalHost(url, true))
            assertNull(externalHost(url, false))
        }
        for (url in listOf("data:text/html,abc", "javascript:x", "intent://x", "content://x", "file:///x",
            "https://a.helm.invalid/", "https://CHARTS.HELM.INVALID./", "https://a@b", "//a", "https:bad"))
            assertNull(externalHost(url, true))
    }
}
