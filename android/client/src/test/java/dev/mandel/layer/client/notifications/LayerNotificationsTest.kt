package dev.mandel.layer.client.notifications

import org.junit.Assert.*
import org.junit.Test

class LayerNotificationsTest {
    @Test
    fun wholeUtf8ResponsesOnly() {
        val json = """{"ok":true,"items":["🙂"]}"""
        assertEquals("🙂", LayerNotifications.decode(json).getJSONArray("items").getString(0))
        assertEquals("TOO_LARGE", LayerNotifications.decode("🙂".repeat(16385)).getString("error"))
        assertFalse(LayerNotifications.disconnected().getBoolean("ok"))
        assertTrue(runCatching { LayerNotifications.decode("{") }.isFailure)
    }
}
