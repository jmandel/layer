package dev.mandel.layer.inference

import dev.mandel.layer.client.inference.ChatMessage
import dev.mandel.layer.client.inference.Conversation
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.ToolDef
import dev.mandel.layer.client.inference.ToolUse
import dev.mandel.layer.inference.providers.CompletionsChat
import dev.mandel.layer.inference.providers.OpenAiResponsesEngine
import dev.mandel.layer.inference.providers.ResolvedConversation
import dev.mandel.layer.inference.providers.ResponsesChat
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationsTest {
    private val chat = Conversation(
        "Be brief.",
        listOf(
            ChatMessage.User("battery?"),
            ChatMessage.Assistant("Checking.", listOf(ToolUse("c1", "shell", "{\"command\":\"dumpsys battery\"}")), "[{\"type\":\"reasoning.text\"}]"),
            ChatMessage.ToolResult("c1", "shell", "level: 15"),
        ),
        listOf(ToolDef("shell", "Runs a command", "{\"type\":\"object\",\"properties\":{\"command\":{\"type\":\"string\"}}}")),
    )
    private val resolved = ResolvedConversation(chat, emptyList())

    @Test fun survivesTheWire() = assertEquals(chat, Conversation.decode(chat.encode()))

    /** developers.openai.com/siwc: these fields make a plan request fail. */
    @Test fun planRequestsLeaveOutWhatPlansRefuse() {
        val o = ResponsesChat.payload("gpt-6.1-sol", resolved, plan = true, maxOutputTokens = 9, reasons = true)
        for (f in listOf("max_output_tokens", "temperature", "top_p", "user", "metadata", "truncation", "previous_response_id")) assertFalse(f, o.has(f))
        assertEquals(false, o.getBoolean("store"))
        assertFalse(o.has("instructions"))
        assertEquals("reasoning.encrypted_content", o.getJSONArray("include").getString(0))
        val group = o.getJSONArray("tools").getJSONObject(0)
        assertEquals("namespace", group.getString("type"))
        val fn = group.getJSONArray("tools").getJSONObject(0)
        assertEquals("shell", fn.getString("name"))
        assertEquals(false, fn.getBoolean("strict"))
        val input = o.getJSONArray("input")
        assertEquals(5, input.length())
        val first = input.getJSONObject(0)
        assertEquals("developer", first.getString("role"))
        val text = first.getJSONArray("content").getJSONObject(0)
        assertEquals("input_text", text.getString("type"))
        assertEquals(chat.system, text.getString("text"))
        assertEquals("user", input.getJSONObject(1).getString("role"))
        assertEquals(group.getString("name"), input.getJSONObject(3).getString("namespace"))
        assertEquals("c1", input.getJSONObject(4).getString("call_id"))
    }

    @Test fun apiKeysGetPlainFunctions() {
        val o = ResponsesChat.payload("gpt-6.1", resolved, plan = false, maxOutputTokens = 9, reasons = false)
        assertFalse(o.has("instructions"))
        assertFalse(o.has("include"))
        assertEquals("developer", o.getJSONArray("input").getJSONObject(0).getString("role"))
        val fn = o.getJSONArray("tools").getJSONObject(0)
        assertEquals("function", fn.getString("type"))
        assertEquals(false, fn.getBoolean("strict"))
        assertEquals(9, o.getInt("max_output_tokens"))
    }

    @Test fun responsesPreferTrimmedCacheScopeAndKeepLegacyFallback() {
        fun key(scope: String?) = ResponsesChat.payload("gpt-6.2", resolved, true, 9, true, cacheKey = scope)
            .getString("prompt_cache_key")
        assertEquals("session", key("  session  "))
        assertEquals("x".repeat(64), key(" " + "x".repeat(80)))
        assertTrue(key(null).startsWith("helm-"))
        assertEquals(key(null), key("   "))
    }

    @Test fun responsesMoveDeveloperPrefixToInstructionsOnlyOnceOnRelevant400() {
        for (error in listOf(
            """{"error":{"param":"instructions","message":"required"}}""",
            """{"error":{"param":"input[0].role","message":"Unsupported developer role"}}""",
            """{"detail":"Instructions are required"}""",
        )) {
            val o = ResponsesChat.payload("gpt-6.2", resolved, true, 9, true)
            assertFalse(OpenAiResponsesEngine.fallbackToInstructions("""{"error":{"param":"tools"}}""", o))
            assertTrue(OpenAiResponsesEngine.fallbackToInstructions(error, o))
            assertEquals(chat.system, o.getString("instructions"))
            assertEquals(4, o.getJSONArray("input").length())
            assertEquals("user", o.getJSONArray("input").getJSONObject(0).getString("role"))
            assertFalse(OpenAiResponsesEngine.fallbackToInstructions(error, o))
        }
    }

    @Test fun responsesReplayOnlyTaggedEncryptedReasoningBeforeAssistantAndCalls() {
        val reader = ResponsesChat.Reader()
        fun done(item: String) = reader.read("response.output_item.done", JSONObject().put("item", JSONObject(item)))
        done("""{"type":"reasoning","encrypted_content":null}""")
        done("""{"type":"reasoning","encrypted_content":""}""")
        assertTrue(reader.finish().isEmpty())
        done("""{"type":"reasoning","id":"r1","summary":[{"type":"summary_text","text":"ok"}],"encrypted_content":"a==","status":"completed"}""")
        done("""{"type":"reasoning","encrypted_content":"b=="}""")
        val carry = (reader.finish().single() as InferenceEvent.Carry).json
        val envelope = JSONObject(carry)
        assertEquals("openai-responses", envelope.getString("provider"))
        assertEquals(1, envelope.getInt("v"))
        val items = envelope.getJSONArray("items")
        assertEquals(2, items.length())
        assertFalse(items.getJSONObject(0).has("status"))

        fun input(raw: String): org.json.JSONArray {
            val assistant = (chat.messages[1] as ChatMessage.Assistant).copy(carry = raw)
            val c = chat.copy(system = "", messages = listOf(chat.messages.first(), assistant))
            return ResponsesChat.payload("gpt-6.2", ResolvedConversation(c, emptyList()), false, 9, true).getJSONArray("input")
        }
        val replay = input(carry)
        assertEquals("user", replay.getJSONObject(0).getString("role"))
        val first = replay.getJSONObject(1)
        assertEquals("reasoning", first.getString("type"))
        assertEquals("r1", first.getString("id"))
        assertEquals("ok", first.getJSONArray("summary").getJSONObject(0).getString("text"))
        assertEquals("a==", first.getString("encrypted_content"))
        assertEquals("b==", replay.getJSONObject(2).getString("encrypted_content"))
        assertEquals("assistant", replay.getJSONObject(3).getString("role"))
        assertEquals("function_call", replay.getJSONObject(4).getString("type"))
        for (invalid in listOf("bad", items.toString(), envelope.put("v", 2).toString(), carry.replace("openai-responses", "other"))) {
            assertEquals(3, input(invalid).length())
        }
    }

    @Test fun responsesStreamGivesToolCallsAsTheyForm() {
        val r = ResponsesChat.Reader()
        fun ev(t: String, j: String) = r.read(t, JSONObject(j))
        assertEquals(InferenceEvent.ToolDelta("c9", "shell", ""), ev("response.output_item.added", """{"item":{"id":"fc","type":"function_call","call_id":"c9","name":"shell"}}"""))
        assertEquals(InferenceEvent.ToolDelta("c9", "shell", "{\"co"), ev("response.function_call_arguments.delta", """{"item_id":"fc","delta":"{\"co"}"""))
        assertEquals(
            InferenceEvent.ToolCall(ToolUse("c9", "shell", "{\"command\":\"ls\"}")),
            ev("response.output_item.done", """{"item":{"id":"fc","type":"function_call","call_id":"c9","name":"shell","arguments":"{\"command\":\"ls\"}"}}"""),
        )
        assertEquals(1, r.calls)
        assertEquals(InferenceEvent.Thinking("Hm"), ev("response.reasoning_summary_text.delta", """{"delta":"Hm"}"""))
    }

    @Test fun completionsStreamJoinsPiecesByIndex() {
        val r = CompletionsChat.Reader()
        r.read(JSONObject("""{"tool_calls":[{"index":0,"id":"a","function":{"name":"shell","arguments":"{\"x\""}}]}"""))
        r.read(JSONObject("""{"tool_calls":[{"index":1,"id":"b","function":{"name":"see","arguments":""}}]}"""))
        r.read(JSONObject("""{"tool_calls":[{"index":0,"function":{"arguments":":1}"}}],"reasoning_details":[{"type":"reasoning.encrypted"}]}"""))
        val end = r.finish()
        assertEquals(InferenceEvent.ToolCall(ToolUse("a", "shell", "{\"x\":1}")), end[0])
        assertEquals(InferenceEvent.ToolCall(ToolUse("b", "see", "")), end[1])
        assertEquals(InferenceEvent.Carry("[{\"type\":\"reasoning.encrypted\"}]"), end[2])
        val m = CompletionsChat.payload("anthropic/x", resolved, 5).getJSONArray("messages")
        assertEquals("c1", m.getJSONObject(2).getJSONArray("tool_calls").getJSONObject(0).getString("id"))
        assertEquals("reasoning.text", m.getJSONObject(2).getJSONArray("reasoning_details").getJSONObject(0).getString("type"))
        assertEquals("tool", m.getJSONObject(3).getString("role"))
    }

    @Test fun dropsOnlyOptionsItCanDoWithout() {
        val o = ResponsesChat.payload("m", resolved, plan = true, maxOutputTokens = 9, reasons = true)
        fun refused(j: String, explicitEffort: Boolean = false) =
            OpenAiResponsesEngine.refusedOption(j, o, explicitEffort)
        assertEquals("reasoning", refused("""{"error":{"param":"reasoning.summary","message":"no"}}"""))
        assertEquals("include", refused("""{"error":{"param":"include[0]","message":"Unsupported reasoning.encrypted_content"}}"""))
        assertEquals("include", refused("""{"detail":"Unsupported parameter: include"}"""))
        assertEquals("reasoning", refused("""{"error":{"param":"reasoning.summary","message":"Cannot include summaries"}}"""))
        assertEquals("prompt_cache_key", refused("""{"error":{"message":"Unsupported parameter: prompt_cache_key"}}"""))
        assertEquals(null, refused("""{"error":{"param":"tools","message":"bad tools"}}"""))
        assertEquals(null, refused("""{"detail":"nope"}"""))

        // With an explicit reasoning.effort preset, only auto-added reasoning.summary may be dropped.
        o.getJSONObject("reasoning").put("effort", "high")
        o.put("service_tier", "priority")
        assertEquals("reasoning.summary", refused("""{"error":{"param":"reasoning.summary","message":"organization must be verified for summaries"}}""", explicitEffort = true))
        assertEquals(null, refused("""{"error":{"param":"reasoning.effort","message":"unsupported effort"}}""", explicitEffort = true))
        assertEquals(null, refused("""{"error":{"param":"service_tier","message":"unsupported service_tier"}}""", explicitEffort = true))
    }

    @Test fun completionsStreamMergesReasoningDetailsAndPreventsFragmentReplay() {
        val r = CompletionsChat.Reader()
        val ev1 = r.read(JSONObject("""{"reasoning":"The","reasoning_details":[{"type":"reasoning.text","text":"The","format":"unknown","index":0}]}"""))
        val ev2 = r.read(JSONObject("""{"reasoning":" owner asks","reasoning_details":[{"type":"reasoning.text","text":" owner asks","format":"unknown","index":0}]}"""))
        val ev3 = r.read(JSONObject("""{"reasoning":" about ride","reasoning_details":[{"type":"reasoning.text","text":" about ride","format":"unknown","index":0}]}"""))
        assertEquals(listOf(InferenceEvent.Thinking("The")), ev1)
        assertEquals(listOf(InferenceEvent.Thinking(" owner asks")), ev2)
        assertEquals(listOf(InferenceEvent.Thinking(" about ride")), ev3)

        val carry = r.finish().filterIsInstance<InferenceEvent.Carry>().single()
        val arr = org.json.JSONArray(carry.json)
        assertEquals(1, arr.length())
        val block = arr.getJSONObject(0)
        assertEquals("reasoning.text", block.getString("type"))
        assertEquals("The owner asks about ride", block.getString("text"))
        assertEquals("unknown", block.getString("format"))
        assertEquals(0, block.getInt("index"))
    }

    @Test fun completionsMergesSignedSummaryAndPreservesEncryptedBlocks() {
        val r = CompletionsChat.Reader()
        // Fallback thinking when delta.reasoning is absent (only reasoning_details or reasoning_content present).
        assertEquals(
            listOf(InferenceEvent.Thinking("Step 1")),
            r.read(JSONObject("""{"reasoning_details":[{"type":"reasoning.text","text":"Step 1","format":"anthropic-claude-v1","index":0}]}""")),
        )
        assertEquals(
            listOf(InferenceEvent.Thinking(" -> done")),
            r.read(JSONObject("""{"reasoning_content":" -> done","reasoning_details":[{"type":"reasoning.text","text":" -> done","format":"anthropic-claude-v1","index":0}]}""")),
        )
        // Closing signature attaches to index 0; subsequent text at index 0 opens a new block instead of mutating signed text.
        assertEquals(
            emptyList<InferenceEvent>(),
            r.read(JSONObject("""{"reasoning_details":[{"type":"reasoning.text","text":"","signature":"sig-1","format":"anthropic-claude-v1","index":0}]}""")),
        )
        r.read(JSONObject("""{"reasoning_details":[{"type":"reasoning.text","text":"Next block","format":"anthropic-claude-v1","index":0}]}"""))
        // Encrypted blocks remain separate; summaries merge cleanly.
        r.read(JSONObject("""{"reasoning_details":[{"type":"reasoning.encrypted","data":"encA","index":1}]}"""))
        r.read(JSONObject("""{"reasoning_details":[{"type":"reasoning.encrypted","data":"encB","index":2}]}"""))
        r.read(JSONObject("""{"reasoning_details":[{"type":"reasoning.summary","summary":"Short ","index":3}]}"""))
        r.read(JSONObject("""{"reasoning_details":[{"type":"reasoning.summary","summary":"summary","index":3}]}"""))

        val carry = r.finish().filterIsInstance<InferenceEvent.Carry>().single()
        val arr = org.json.JSONArray(carry.json)
        assertEquals(5, arr.length())
        assertEquals("Step 1 -> done", arr.getJSONObject(0).getString("text"))
        assertEquals("sig-1", arr.getJSONObject(0).getString("signature"))
        assertEquals("Next block", arr.getJSONObject(1).getString("text"))
        assertFalse(arr.getJSONObject(1).has("signature"))
        assertEquals("encA", arr.getJSONObject(2).getString("data"))
        assertEquals("encB", arr.getJSONObject(3).getString("data"))
        assertEquals("Short summary", arr.getJSONObject(4).getString("summary"))
    }

    @Test fun completionsPayloadHealsLegacyUnmergedCarryOnReplay() {
        val legacyCarry = """[
            {"type":"reasoning.text","text":"The","format":"unknown","index":0},
            {"type":"reasoning.text","text":" owner","format":"unknown","index":0},
            {"type":"reasoning.text","text":" asks.","format":"unknown","index":0}
        ]"""
        val legacyChat = Conversation(
            "Be brief.",
            listOf(
                ChatMessage.User("hi"),
                ChatMessage.Assistant("ok", emptyList(), legacyCarry),
                ChatMessage.User("next"),
            ),
        )
        val payload = CompletionsChat.payload("deepseek/deepseek-v4.1-flash-1214", ResolvedConversation(legacyChat, emptyList()), 512)
        val details = payload.getJSONArray("messages").getJSONObject(2).getJSONArray("reasoning_details")
        assertEquals(1, details.length())
        assertEquals("The owner asks.", details.getJSONObject(0).getString("text"))
    }

    @Test fun responsesReaderIgnoresJsonNullDeltas() {
        val r = ResponsesChat.Reader()
        assertEquals(null, r.read("response.reasoning_summary_text.delta", JSONObject("""{"delta":null}""")))
        assertEquals(null, r.read("response.reasoning_summary_part.added", JSONObject("{}")))
        assertEquals(InferenceEvent.Thinking("Hi"), r.read("response.reasoning_summary_text.delta", JSONObject("""{"delta":"Hi"}""")))
        assertEquals(InferenceEvent.Thinking("\n\n"), r.read("response.reasoning_summary_part.added", JSONObject("{}")))
    }
}
