package dev.mandel.layer.helm.server

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ScreenSignalTest {
    @Test fun debounceResetsAfterDeliveryAndNeverStarves() {
        val d = ScreenSignal()
        assertEquals(400L, d.dirty(0))
        assertEquals(700L, d.dirty(300))
        for (time in 400..1500 step 100) assertEquals(minOf(time + 400L, 1500L), d.dirty(time.toLong()))
        d.delivered()
        assertEquals(1901L, d.dirty(1501))
    }

    @Test fun excludesOtherDisplaysPackagesHelmAndPasswords() {
        assertTrue(ScreenSignal.window(7, 7, "a", "a", "helm"))
        assertFalse(ScreenSignal.window(7, 8, "a", "a", "helm"))
        assertFalse(ScreenSignal.window(7, 7, "a", "b", "helm"))
        assertFalse(ScreenSignal.window(7, 7, "helm", "helm", "helm"))
        assertFalse(ScreenSignal.readable(true, "a", "helm"))
        assertFalse(ScreenSignal.readable(false, "helm", "helm"))
    }

    @Test fun normalizesWithoutRemovingNonconsecutiveMatches() {
        val t = ScreenSignal.Text()
        listOf("  A\n B ", "A B", "", "C", "A B").forEach(t::add)
        val result = JSONObject(t.encode("task"))
        assertEquals("A B\nC\nA B", result.getString("text"))
        assertEquals(3, result.getJSONArray("lines").length())
        assertFalse(result.getBoolean("truncated"))
    }

    @Test fun traversalAndEscapedWireBytesAreBounded() {
        val t = ScreenSignal.Text()
        repeat(2000) { assertTrue(t.visit()) }
        assertFalse(t.visit())
        val large = ScreenSignal.Text()
        repeat(200) { large.add("line$it" + "\u0001".repeat(480) + "end") }
        val json = large.encode("task")
        assertTrue(json.toByteArray().size <= 65536)
        assertTrue(JSONObject(json).getBoolean("truncated"))
        val line = ScreenSignal.Text()
        line.add("x".repeat(600))
        assertEquals(512, JSONObject(line.encode("task")).getString("text").length)
    }

    @Test fun longLineClipsWithoutDroppingSubsequentNodes() {
        val text = ScreenSignal.Text()
        text.startNode()
        text.add("Header")
        text.startNode()
        text.add("A".repeat(650))
        text.startNode()
        text.add("Agent said: $7.39 credit applied")
        val encoded = JSONObject(text.encode("com.shop"))
        assertTrue(encoded.getBoolean("truncated"))
        val lines = encoded.getJSONArray("lines")
        assertEquals(3, lines.length())
        assertEquals("Header", lines.getString(0))
        assertEquals(512, lines.getString(1).length)
        assertEquals("Agent said: $7.39 credit applied", lines.getString(2))
    }

    @Test fun repeatedConsecutiveLinesAcrossNodesArePreservedWhileSameNodeDuplicatesCollapse() {
        val text = ScreenSignal.Text()
        text.startNode()
        text.add("Ok")
        text.add("Ok")
        text.startNode()
        text.add("Ok")
        val encoded = JSONObject(text.encode("com.shop"))
        assertFalse(encoded.getBoolean("truncated"))
        val lines = encoded.getJSONArray("lines")
        assertEquals(2, lines.length())
        assertEquals("Ok", lines.getString(0))
        assertEquals("Ok", lines.getString(1))
    }
}
