package dev.mandel.layer.inference.providers

import android.util.Base64
import dev.mandel.layer.client.inference.ChatMessage
import dev.mandel.layer.client.inference.Conversation
import dev.mandel.layer.client.inference.FinishReason
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.ToolUse
import org.json.JSONArray
import org.json.JSONObject

/** A [Conversation] with its images read, ready for a provider. */
class ResolvedConversation(val chat: Conversation, private val images: List<ResolvedInputPart>) {
    fun image(i: Int): ByteArray? = images.getOrNull(i)?.imageBytes

    fun dataUrl(i: Int): String? = images.getOrNull(i)?.takeIf { it.imageBytes != null }?.let {
        "data:${it.imageMime ?: "image/jpeg"};base64," + Base64.encodeToString(it.imageBytes, Base64.NO_WRAP)
    }

    companion object {
        fun from(parts: List<ResolvedInputPart>) = ResolvedConversation(Conversation.decode(parts.first().text.orEmpty()), parts.drop(1))
    }
}

/** Conversations in OpenAI's Responses API, for API keys and ChatGPT plans. */
object ResponsesChat {
    /** Plans accept functions only inside a namespace. */
    const val NAMESPACE = "app"

    fun payload(model: String, c: ResolvedConversation, plan: Boolean, maxOutputTokens: Int, reasons: Boolean): JSONObject {
        val input = JSONArray()
        for (m in c.chat.messages) when (m) {
            is ChatMessage.User -> {
                val content = JSONArray()
                if (m.text.isNotEmpty()) content.put(JSONObject().put("type", "input_text").put("text", m.text))
                for (i in m.images) c.dataUrl(i)?.let { content.put(JSONObject().put("type", "input_image").put("image_url", it)) }
                input.put(JSONObject().put("role", "user").put("content", content))
            }
            is ChatMessage.Assistant -> {
                if (m.text.isNotEmpty()) {
                    input.put(JSONObject().put("role", "assistant").put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", m.text))))
                }
                for (u in m.calls) input.put(
                    JSONObject().put("type", "function_call").put("call_id", u.id).put("name", u.name).put("arguments", u.arguments.ifBlank { "{}" })
                        .apply { if (plan) put("namespace", NAMESPACE) },
                )
            }
            is ChatMessage.ToolResult -> input.put(JSONObject().put("type", "function_call_output").put("call_id", m.callId).put("output", m.output))
        }
        val functions = JSONArray()
        for (t in c.chat.tools) functions.put(
            JSONObject()
                .put("type", "function")
                .put("name", t.name)
                .put("description", t.description)
                .put("parameters", JSONObject(t.parameters))
                .put("strict", false),
        )
        val o = JSONObject().put("model", model).put("stream", true).put("store", false).put("instructions", c.chat.system).put("input", input)
        if (functions.length() > 0) {
            o.put(
                "tools",
                if (plan) JSONArray().put(JSONObject().put("type", "namespace").put("name", NAMESPACE).put("description", "What you can do for the owner.").put("tools", functions))
                else functions,
            )
        }
        if (reasons) o.put("reasoning", JSONObject().put("summary", "auto"))
        if (!plan) o.put("max_output_tokens", maxOutputTokens)
        // Sends a chat's requests to the same cache.
        o.put("prompt_cache_key", "helm-" + Integer.toHexString((c.chat.system + c.chat.messages.firstOrNull()).hashCode()))
        return o
    }

    /** Turns stream events into ours. Not for text and endings, which the engine handles for every request. */
    class Reader {
        private class Building(val id: String, val name: String)
        private val open = HashMap<String, Building>()
        var calls = 0
            private set
        private var thought = false

        fun read(type: String, o: JSONObject): InferenceEvent? = when (type) {
            "response.reasoning_summary_text.delta" -> { thought = true; InferenceEvent.Thinking(o.optString("delta")) }
            "response.reasoning_summary_part.added" -> if (thought) InferenceEvent.Thinking("\n\n") else null
            "response.output_item.added" -> o.optJSONObject("item")?.takeIf { it.optString("type") == "function_call" }?.let {
                val b = Building(it.optString("call_id"), it.optString("name"))
                open[it.optString("id")] = b
                InferenceEvent.ToolDelta(b.id, b.name, "")
            }
            "response.function_call_arguments.delta" -> open[o.optString("item_id")]?.let { InferenceEvent.ToolDelta(it.id, it.name, o.optString("delta")) }
            "response.output_item.done" -> o.optJSONObject("item")?.takeIf { it.optString("type") == "function_call" }?.let {
                calls++
                InferenceEvent.ToolCall(ToolUse(it.optString("call_id"), it.optString("name"), it.optString("arguments")))
            }
            else -> null
        }
    }
}

/** Conversations in the chat completions format OpenRouter uses. */
object CompletionsChat {
    fun payload(model: String, c: ResolvedConversation, maxOutputTokens: Int): JSONObject {
        // Claude and Gemini cache only what's marked; others do it unasked and ignore this.
        val mark = JSONObject().put("type", "ephemeral")
        val messages = JSONArray().put(
            JSONObject().put("role", "system")
                .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", c.chat.system).put("cache_control", mark))),
        )
        for (m in c.chat.messages) when (m) {
            is ChatMessage.User -> {
                val content = JSONArray()
                if (m.text.isNotEmpty()) content.put(JSONObject().put("type", "text").put("text", m.text))
                for (i in m.images) c.dataUrl(i)?.let { content.put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", it))) }
                messages.put(JSONObject().put("role", "user").put("content", content))
            }
            is ChatMessage.Assistant -> messages.put(
                JSONObject().put("role", "assistant").put("content", m.text.ifEmpty { JSONObject.NULL }).apply {
                    if (m.calls.isNotEmpty()) put("tool_calls", JSONArray().apply {
                        for (u in m.calls) put(
                            JSONObject().put("id", u.id).put("type", "function")
                                .put("function", JSONObject().put("name", u.name).put("arguments", u.arguments.ifBlank { "{}" })),
                        )
                    })
                    m.carry?.let { put("reasoning_details", JSONArray(it)) }
                },
            )
            is ChatMessage.ToolResult -> messages.put(JSONObject().put("role", "tool").put("tool_call_id", m.callId).put("content", m.output))
        }
        // And everything so far, so the next step pays only for what it adds.
        messages.optJSONObject(messages.length() - 1)?.let { last ->
            when (val content = last.opt("content")) {
                is String -> if (last.optString("role") != "assistant") {
                    last.put("content", JSONArray().put(JSONObject().put("type", "text").put("text", content).put("cache_control", mark)))
                }
                is JSONArray -> content.optJSONObject(content.length() - 1)?.put("cache_control", mark)
            }
        }
        val o = JSONObject().put("model", model).put("stream", true).put("stream_options", JSONObject().put("include_usage", true))
            .put("max_tokens", maxOutputTokens).put("messages", messages)
        if (c.chat.tools.isNotEmpty()) o.put("tools", JSONArray().apply {
            for (t in c.chat.tools) put(
                JSONObject().put("type", "function")
                    .put("function", JSONObject().put("name", t.name).put("description", t.description).put("parameters", JSONObject(t.parameters))),
            )
        })
        return o
    }

    /** Collects tool calls and reasoning, which arrive in pieces keyed by index. */
    class Reader {
        private class Building(var id: String = "", var name: String = "", val args: StringBuilder = StringBuilder())
        private val open = sortedMapOf<Int, Building>()
        private val details = JSONArray()

        fun read(delta: JSONObject): List<InferenceEvent> = buildList {
            delta.optString("reasoning").takeIf { it.isNotEmpty() && !delta.isNull("reasoning") }?.let { add(InferenceEvent.Thinking(it)) }
            delta.optJSONArray("reasoning_details")?.let { a -> for (i in 0 until a.length()) details.put(a.get(i)) }
            val calls = delta.optJSONArray("tool_calls") ?: return@buildList
            for (i in 0 until calls.length()) {
                val c = calls.getJSONObject(i)
                val b = open.getOrPut(c.optInt("index", i)) { Building() }
                c.optString("id").takeIf { it.isNotEmpty() && !c.isNull("id") }?.let { b.id = it }
                val f = c.optJSONObject("function") ?: continue
                f.optString("name").takeIf { it.isNotEmpty() && !f.isNull("name") }?.let { b.name = it }
                val piece = if (f.isNull("arguments")) "" else f.optString("arguments")
                b.args.append(piece)
                if (b.id.isEmpty()) b.id = "call_${c.optInt("index", i)}_${System.nanoTime()}"
                add(InferenceEvent.ToolDelta(b.id, b.name, piece))
            }
        }

        fun finish(): List<InferenceEvent> =
            open.values.map { InferenceEvent.ToolCall(ToolUse(it.id, it.name, it.args.toString())) } +
                listOfNotNull(if (details.length() > 0) InferenceEvent.Carry(details.toString()) else null)

        val any get() = open.isNotEmpty()
    }
}

internal fun endOf(calls: Boolean, otherwise: FinishReason) = if (calls) FinishReason.TOOL_CALLS else otherwise
