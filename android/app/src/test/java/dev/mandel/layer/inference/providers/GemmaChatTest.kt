package dev.mandel.layer.inference.providers

import dev.mandel.layer.client.inference.ChatMessage
import dev.mandel.layer.client.inference.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject

/** The mapping to the library's own classes needs a newer Java than these tests run on, so it isn't covered here. */
class GemmaChatTest {
    private fun chat(vararg m: ChatMessage) = ResolvedConversation(Conversation("sys", m.toList()), emptyList())

    @Test
    fun argumentsBecomeJson() {
        val o = GemmaChat.json(mapOf("item" to 3.0, "long" to true, "with" to listOf(mapOf("a" to "b")))) as JSONObject
        assertEquals("3", o.get("item").toString())
        assertTrue(o.getBoolean("long"))
        assertEquals("b", o.getJSONArray("with").getJSONObject(0).getString("a"))
    }

    @Test
    fun longChatsAreNoticed() {
        assertFalse(GemmaChat.tooLong(chat(ChatMessage.User("x".repeat(300))), 1_000))
        assertTrue(GemmaChat.tooLong(chat(ChatMessage.User("x".repeat(30_000))), 1_000))
    }
}
