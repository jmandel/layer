package dev.mandel.layer.inference.providers

import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.ToolProvider
import com.google.ai.edge.litertlm.tool
import dev.mandel.layer.client.inference.ChatMessage
import dev.mandel.layer.client.inference.ToolUse
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.UUID
import com.google.ai.edge.litertlm.ToolCall as GemmaCall

/** Conversations with tools for the on-device Gemma models. */
internal object GemmaChat {
    /** Closes a thought. The model sometimes writes it with none open, and then the library passes it on as text. */
    const val CHANNEL_END = "<channel|>"

    /** History in LiteRT-LM's form. The last message is the one to answer. */
    fun messages(c: ResolvedConversation): List<Message> {
        val out = ArrayList<Message>()
        val results = ArrayList<Content>()
        // Results of one turn's calls go back as one message.
        fun flush() {
            if (results.isNotEmpty()) out += Message.tool(Contents.of(results.toList()))
            results.clear()
        }
        for (m in c.chat.messages) {
            if (m is ChatMessage.ToolResult) {
                results += Content.ToolResponse(m.name, m.output)
                continue
            }
            flush()
            when (m) {
                is ChatMessage.User -> out += Message.user(
                    Contents.of(
                        buildList {
                            for (i in m.images) c.image(i)?.let { add(Content.ImageBytes(it)) }
                            add(Content.Text(m.text))
                        },
                    ),
                )
                is ChatMessage.Assistant -> out += Message.model(
                    Contents.of(if (m.text.isEmpty()) emptyList() else listOf(Content.Text(m.text))),
                    m.calls.map { GemmaCall(it.name, plain(JSONObject(it.arguments.ifBlank { "{}" })) as Map<String, Any?>) },
                    emptyMap(),
                )
                is ChatMessage.ToolResult -> {}
            }
        }
        flush()
        return out
    }

    fun tools(c: ResolvedConversation): List<ToolProvider> = c.chat.tools.map { t ->
        tool(object : OpenApiTool {
            override fun getToolDescriptionJsonString(): String =
                JSONObject().put("name", t.name).put("description", t.description).put("parameters", JSONObject(t.parameters)).toString()

            override fun execute(paramsJsonString: String): String = error("The app runs its own tools.")
        })
    }

    /** Gemma doesn't number its calls. */
    fun use(c: GemmaCall) = ToolUse("call_" + UUID.randomUUID().toString().take(8), c.name, json(c.arguments).toString())

    /** Whether [c] surely won't fit in [tokens], at about three characters a token. */
    fun tooLong(c: ResolvedConversation, tokens: Int): Boolean {
        val chars = c.chat.system.length + c.chat.tools.sumOf { it.description.length + it.parameters.length } + c.chat.messages.sumOf { m ->
            when (m) {
                is ChatMessage.User -> m.text.length
                is ChatMessage.Assistant -> m.text.length + m.calls.sumOf { it.arguments.length }
                is ChatMessage.ToolResult -> m.output.length
            }
        }
        return chars / 3 > tokens
    }

    internal fun plain(v: Any?): Any? = when (v) {
        is JSONObject -> v.keys().asSequence().toList().sorted().associateWith { plain(v.get(it)) }
        is JSONArray -> List(v.length()) { plain(v.get(it)) }
        JSONObject.NULL -> null
        else -> v
    }

    internal fun json(v: Any?): Any = when (v) {
        null -> JSONObject.NULL
        is Map<*, *> -> JSONObject().apply { for ((k, x) in v) put(k.toString(), json(x)) }
        is Iterable<*> -> if (v.javaClass.name.startsWith("com.google.gson")) JSONTokener(v.toString()).nextValue() else JSONArray().apply { for (x in v) put(json(x)) }
        is String, is Boolean -> v
        // The model's whole numbers arrive as doubles.
        is Number -> if (v.toDouble() == Math.rint(v.toDouble()) && Math.abs(v.toDouble()) < 1e15) v.toLong() else v
        else -> JSONTokener(v.toString()).nextValue()
    }
}
