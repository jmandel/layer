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

    private const val PROVIDER = "openai-responses"

    private fun reasoningItem(item: JSONObject): JSONObject? {
        if (item.optString("type") != "reasoning") return null
        val encrypted = item.opt("encrypted_content") as? String ?: return null
        if (encrypted.isEmpty()) return null
        return JSONObject().put("type", "reasoning").apply {
            (item.opt("id") as? String)?.let { put("id", it) }
            item.optJSONArray("summary")?.let { put("summary", it) }
            put("encrypted_content", encrypted)
        }
    }

    private fun replay(carry: String, input: JSONArray) {
        val envelope = runCatching { JSONObject(carry) }.getOrNull() ?: return
        if (envelope.opt("provider") != PROVIDER || envelope.opt("v") != 1) return
        val items = envelope.optJSONArray("items") ?: return
        for (i in 0 until items.length()) {
            items.optJSONObject(i)?.let(::reasoningItem)?.let { input.put(it) }
        }
    }

    fun payload(
        model: String,
        c: ResolvedConversation,
        plan: Boolean,
        maxOutputTokens: Int,
        reasons: Boolean,
        cacheKey: String? = null,
    ): JSONObject {
        val input = JSONArray()
        // Keep the system prompt in the cacheable prefix even when instructions follow input.
        if (c.chat.system.isNotEmpty()) {
            val text = JSONObject().put("type", "input_text").put("text", c.chat.system)
            input.put(JSONObject().put("role", "developer").put("content", JSONArray().put(text)))
        }
        for (m in c.chat.messages) when (m) {
            is ChatMessage.User -> {
                val content = JSONArray()
                if (m.text.isNotEmpty()) content.put(JSONObject().put("type", "input_text").put("text", m.text))
                for (i in m.images) c.dataUrl(i)?.let { content.put(JSONObject().put("type", "input_image").put("image_url", it)) }
                input.put(JSONObject().put("role", "user").put("content", content))
            }
            is ChatMessage.Assistant -> {
                m.carry?.let { replay(it, input) }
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
        val o = JSONObject().put("model", model).put("stream", true).put("store", false).put("input", input)
        if (functions.length() > 0) {
            o.put(
                "tools",
                if (plan) JSONArray().put(JSONObject().put("type", "namespace").put("name", NAMESPACE).put("description", "What you can do for the owner.").put("tools", functions))
                else functions,
            )
        }
        if (reasons) {
            o.put("reasoning", JSONObject().put("summary", "auto"))
            o.put("include", JSONArray().put("reasoning.encrypted_content"))
        }
        if (!plan) o.put("max_output_tokens", maxOutputTokens)
        // Sends a chat's requests to the same cache.
        val key = cacheKey?.trim()?.takeIf { it.isNotEmpty() }?.take(64)
            ?: "helm-" + Integer.toHexString((c.chat.system + c.chat.messages.firstOrNull()).hashCode())
        o.put("prompt_cache_key", key)
        return o
    }

    /** Turns stream events into ours. Not for text and endings, which the engine handles for every request. */
    class Reader {
        private class Building(val id: String, val name: String)
        private val open = HashMap<String, Building>()
        var calls = 0
            private set
        private var thought = false
        private val reasoningItems = JSONArray()
        val carryCount: Int get() = reasoningItems.length()

        fun finish(): List<InferenceEvent> {
            if (carryCount == 0) return emptyList()
            val carry = JSONObject().put("provider", PROVIDER).put("v", 1).put("items", reasoningItems)
            return listOf(InferenceEvent.Carry(carry.toString()))
        }

        fun read(type: String, o: JSONObject): InferenceEvent? = when (type) {
            "response.reasoning_summary_text.delta" -> o.nonNullString("delta")?.takeIf { it.isNotEmpty() }?.let {
                thought = true
                InferenceEvent.Thinking(it)
            }
            "response.reasoning_summary_part.added" -> if (thought) InferenceEvent.Thinking("\n\n") else null
            "response.output_item.added" -> o.optJSONObject("item")?.takeIf { it.optString("type") == "function_call" }?.let {
                val b = Building(it.optString("call_id"), it.optString("name"))
                open[it.optString("id")] = b
                InferenceEvent.ToolDelta(b.id, b.name, "")
            }
            "response.function_call_arguments.delta" -> open[o.optString("item_id")]?.let { b ->
                val piece = o.nonNullString("delta").orEmpty()
                InferenceEvent.ToolDelta(b.id, b.name, piece)
            }
            "response.output_item.done" -> o.optJSONObject("item")?.let { item ->
                if (item.optString("type") == "function_call") {
                    calls++
                    open.remove(item.optString("id"))
                    InferenceEvent.ToolCall(ToolUse(item.optString("call_id"), item.optString("name"), item.nonNullString("arguments").orEmpty()))
                } else {
                    reasoningItem(item)?.let { reasoningItems.put(it) }
                    null
                }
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
                    m.carry?.let { raw ->
                        runCatching { JSONArray(raw) }.getOrNull()?.let { arr ->
                            val merged = mergeReasoningDetails(arr)
                            if (merged.length() > 0) put("reasoning_details", merged)
                        }
                    }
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

    /**
     * Merges streaming `reasoning_details` fragments into whole blocks keyed by `(type, index, format, id)`.
     *
     * OpenRouter streams `reasoning.text` and `reasoning.summary` token-by-token as repeated items with the
     * same `index`. Sending unmerged fragments back on the next turn causes OpenRouter to join them with `\n`,
     * corrupting multi-turn reasoning history. `reasoning.encrypted` and signed blocks are preserved intact.
     */
    internal fun mergeReasoningDetails(raw: JSONArray): JSONArray {
        val acc = ReasoningDetailsAccumulator()
        acc.addAll(raw)
        return acc.toJsonArray()
    }

    internal class ReasoningDetailsAccumulator {
        private val items = ArrayList<Any>()

        val isEmpty: Boolean get() = items.isEmpty()

        fun addAll(array: JSONArray) {
            for (i in 0 until array.length()) {
                add(array.get(i))
            }
        }

        fun add(raw: Any) {
            if (raw !is JSONObject) {
                items += raw
                return
            }
            val type = raw.nonNullString("type")
            if (type != "reasoning.text" && type != "reasoning.summary") {
                items += JSONObject(raw.toString())
                return
            }
            val incomingIndex = raw.optIntOrNull("index")
            val incomingFormat = raw.nonNullString("format")
            val incomingId = raw.nonNullString("id")
            val incomingText = if (type == "reasoning.text") raw.nonNullString("text") else raw.nonNullString("summary")
            val incomingSig = if (type == "reasoning.text") raw.nonNullString("signature") else null

            val target = findMergeTarget(
                type = type,
                index = incomingIndex,
                format = incomingFormat,
                id = incomingId,
                hasNewText = !incomingText.isNullOrEmpty(),
            )
            if (target == null) {
                items += JSONObject(raw.toString())
                return
            }

            // Copy any metadata fields missing on the target block.
            val keys = raw.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k == "text" || k == "summary" || k == "signature") continue
                val v = raw.opt(k)
                if (v != null && v !== JSONObject.NULL && (!target.has(k) || target.isNull(k))) {
                    target.put(k, v)
                }
            }
            if (type == "reasoning.text") {
                if (incomingText != null) {
                    val prevText = target.nonNullString("text").orEmpty()
                    target.put("text", prevText + incomingText)
                }
                if (!incomingSig.isNullOrEmpty()) {
                    target.put("signature", incomingSig)
                }
            } else {
                if (incomingText != null) {
                    val prevSummary = target.nonNullString("summary").orEmpty()
                    target.put("summary", prevSummary + incomingText)
                }
            }
        }

        private fun findMergeTarget(
            type: String,
            index: Int?,
            format: String?,
            id: String?,
            hasNewText: Boolean,
        ): JSONObject? {
            // Unindexed fragments only merge with the immediately preceding block.
            val candidates = if (index == null) {
                listOfNotNull(items.lastOrNull() as? JSONObject)
            } else {
                items.asReversed().filterIsInstance<JSONObject>()
            }
            for (prev in candidates) {
                if (prev.nonNullString("type") != type) continue
                if (prev.optIntOrNull("index") != index) continue
                val prevFormat = prev.nonNullString("format")
                if (prevFormat != null && format != null && prevFormat != format) continue
                val prevId = prev.nonNullString("id")
                if (prevId != null && id != null && prevId != id) continue
                // A non-empty signature closes a signed thinking block; never append new text into it.
                if (type == "reasoning.text" && hasNewText && !prev.nonNullString("signature").isNullOrEmpty()) continue
                return prev
            }
            return null
        }

        fun toJsonArray(): JSONArray = JSONArray().apply {
            for (item in items) {
                put(if (item is JSONObject) JSONObject(item.toString()) else item)
            }
        }
    }

    /** Collects tool calls and reasoning, which arrive in pieces keyed by index. */
    class Reader {
        private class Building(var id: String = "", var name: String = "", val args: StringBuilder = StringBuilder())
        private val open = sortedMapOf<Int, Building>()
        private val details = ReasoningDetailsAccumulator()

        fun read(delta: JSONObject): List<InferenceEvent> = buildList {
            val directReasoning = delta.nonNullString("reasoning")?.takeIf { it.isNotEmpty() }
                ?: delta.nonNullString("reasoning_content")?.takeIf { it.isNotEmpty() }
            if (directReasoning != null) {
                add(InferenceEvent.Thinking(directReasoning))
            }
            delta.optJSONArray("reasoning_details")?.let { a ->
                details.addAll(a)
                if (directReasoning == null) {
                    for (i in 0 until a.length()) {
                        val item = a.optJSONObject(i) ?: continue
                        val piece = when (item.nonNullString("type")) {
                            "reasoning.text" -> item.nonNullString("text")
                            "reasoning.summary" -> item.nonNullString("summary")
                            else -> null
                        }
                        if (!piece.isNullOrEmpty()) add(InferenceEvent.Thinking(piece))
                    }
                }
            }
            val calls = delta.optJSONArray("tool_calls") ?: return@buildList
            for (i in 0 until calls.length()) {
                val c = calls.getJSONObject(i)
                val b = open.getOrPut(c.optInt("index", i)) { Building() }
                c.nonNullString("id")?.takeIf { it.isNotEmpty() }?.let { b.id = it }
                val f = c.optJSONObject("function") ?: continue
                f.nonNullString("name")?.takeIf { it.isNotEmpty() }?.let { b.name = it }
                val piece = f.nonNullString("arguments").orEmpty()
                b.args.append(piece)
                if (b.id.isEmpty()) b.id = "call_${c.optInt("index", i)}_${System.nanoTime()}"
                add(InferenceEvent.ToolDelta(b.id, b.name, piece))
            }
        }

        fun finish(): List<InferenceEvent> =
            open.values.map { InferenceEvent.ToolCall(ToolUse(it.id, it.name, it.args.toString())) } +
                listOfNotNull(if (!details.isEmpty) InferenceEvent.Carry(details.toJsonArray().toString()) else null)

        val any get() = open.isNotEmpty()
    }
}

private fun JSONObject.nonNullString(key: String): String? =
    if (has(key) && !isNull(key)) optString(key) else null

private fun JSONObject.optIntOrNull(key: String): Int? =
    if (has(key) && !isNull(key)) (opt(key) as? Number)?.toInt() else null

internal fun endOf(calls: Boolean, otherwise: FinishReason) = if (calls) FinishReason.TOOL_CALLS else otherwise
