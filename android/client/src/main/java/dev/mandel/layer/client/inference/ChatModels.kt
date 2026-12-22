package dev.mandel.layer.client.inference

import org.json.JSONArray
import org.json.JSONObject

/** Something the model may call. [parameters] is a JSON schema object. */
data class ToolDef(val name: String, val description: String, val parameters: String)

data class ToolUse(val id: String, val name: String, val arguments: String)

/** One message of a conversation. Images are indexes into the request's image parts. */
sealed interface ChatMessage {
    data class User(val text: String, val images: List<Int> = emptyList()) : ChatMessage

    /**
     * What the model said and called in one turn. [carry] is what the provider
     * asked to have sent back unchanged ([InferenceEvent.Carry]); it means
     * something only to the model that made it.
     */
    data class Assistant(val text: String, val calls: List<ToolUse> = emptyList(), val carry: String? = null) : ChatMessage

    data class ToolResult(val callId: String, val name: String, val output: String) : ChatMessage
}

/**
 * A conversation with tools (protocol 3). It travels as the first part of an
 * ordinary [InferenceRequest], as a file, since it can outgrow Binder's limit.
 */
data class Conversation(val system: String, val messages: List<ChatMessage>, val tools: List<ToolDef> = emptyList()) {
    fun encode(): String = JSONObject()
        .put("system", system)
        .put("tools", JSONArray().apply {
            for (t in tools) put(JSONObject().put("name", t.name).put("description", t.description).put("parameters", JSONObject(t.parameters)))
        })
        .put("messages", JSONArray().apply {
            for (m in messages) put(
                when (m) {
                    is ChatMessage.User -> JSONObject().put("r", "user").put("text", m.text).put("images", JSONArray(m.images))
                    is ChatMessage.Assistant -> JSONObject().put("r", "assistant").put("text", m.text).put("carry", m.carry ?: JSONObject.NULL)
                        .put("calls", JSONArray().apply { for (c in m.calls) put(JSONObject().put("id", c.id).put("name", c.name).put("args", c.arguments)) })
                    is ChatMessage.ToolResult -> JSONObject().put("r", "tool").put("id", m.callId).put("name", m.name).put("text", m.output)
                },
            )
        })
        .toString()

    companion object {
        fun decode(json: String): Conversation {
            val o = JSONObject(json)
            val tools = o.optJSONArray("tools") ?: JSONArray()
            val messages = o.getJSONArray("messages")
            return Conversation(
                system = o.optString("system"),
                tools = List(tools.length()) { i ->
                    val t = tools.getJSONObject(i)
                    ToolDef(t.getString("name"), t.optString("description"), t.getJSONObject("parameters").toString())
                },
                messages = List(messages.length()) { i ->
                    val m = messages.getJSONObject(i)
                    when (m.getString("r")) {
                        "assistant" -> {
                            val calls = m.optJSONArray("calls") ?: JSONArray()
                            ChatMessage.Assistant(
                                m.optString("text"),
                                List(calls.length()) { k -> calls.getJSONObject(k).let { ToolUse(it.getString("id"), it.getString("name"), it.optString("args")) } },
                                if (m.isNull("carry")) null else m.optString("carry"),
                            )
                        }
                        "tool" -> ChatMessage.ToolResult(m.getString("id"), m.optString("name"), m.optString("text"))
                        else -> {
                            val im = m.optJSONArray("images") ?: JSONArray()
                            ChatMessage.User(m.optString("text"), List(im.length()) { im.getInt(it) })
                        }
                    }
                },
            )
        }
    }
}
