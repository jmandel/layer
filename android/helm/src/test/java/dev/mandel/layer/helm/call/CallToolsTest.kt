package dev.mandel.layer.helm.call

import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.client.inference.LiveAsrEvent
import dev.mandel.layer.helm.*
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class CallToolsTest {
    private val dir = Files.createTempDirectory("call-tools").toFile()
    private val db = ChatDb(File(dir, "chats.db"), File(dir, "old"))
    private val context = RuntimeEnvironment.getApplication()
    private val speech = Channel<LiveAsrEvent>(Channel.UNLIMITED)
    private val wakes = Channel<Pair<String, String>>(Channel.UNLIMITED)
    private val manager = CallManager(context, db, LayerInference(context),
        onWakeCoordinator = { chat, message -> wakes.trySend(chat to message) },
        speech = LiveSpeechSource { speech.receiveAsFlow() }, synthFactory = { TestSynth() })

    @After fun close() {
        runBlocking { manager.hangupAllForChat("chat") }
        db.close()
        dir.deleteRecursively()
    }

    private suspend fun runJs(code: String, role: TurnAuthority = TurnAuthority.Interactive): String {
        val js = JsSession({ AgentPolicy.prelude(role, null) + File("src/main/assets/prelude.js").readText() }) { op, args ->
            manager.dispatchCall("chat", role, emptySet(), op, args)
        }
        return try { js.run(code, 5000) {} } finally { js.close() }
    }

    @Test fun onlyLocalDriversAcceptAgentSelectableVoices() = runBlocking {
        suspend fun dial(kind: String, voice: Any): String = manager.dispatchCall("chat", TurnAuthority.Interactive,
            emptySet(), "callDial", JSONObject().put("number", "+9995550100").put("goal", "test")
                .put("driver", JSONObject().put("kind", kind).put("tts", voice)))
        for (kind in listOf("direct", "fast-voice")) {
            for (voice in listOf("default", "zonos", "supertonic", "saved-clone")) {
                val id = JSONObject(dial(kind, voice)).getString("id")
                assertEquals(voice, db.getCall(id)!!.driver.tts!!.wire)
                assertEquals(voice, runJs("""print(call.status("$id").driver.tts)"""))
            }
            for (bad in listOf("unknown", "recorded-clone", 1, JSONObject.NULL))
                assertTrue(runCatching { dial(kind, bad) }.isFailure)
        }
        for (live in listOf("gpt-live", "gemini-live"))
            assertTrue(runCatching { dial(live, "default") }.isFailure)
        assertEquals(TtsVoice.DEFAULT, decodeDriver("script", """{"tts":"future"}""").tts)
        assertEquals(TtsVoice.DEFAULT, decodeDriver("script", "{}").tts)
    }

    @Test fun successfulStatusBeforeSayEndsOnlyTheSameCallBlock() = runBlocking {
        suspend fun ended(id: String, status: String, interrupted: Boolean = false): Boolean {
            val turn = CallTurn(emptyMap())
            turn.record("js", "callStatus", JSONObject().put("id", id)) { status }
            turn.record("js", "callSay", JSONObject().put("id", "A")) { """{"ok":true,"interrupted":$interrupted}""" }
            val entry = Entry("js", null, Entry.Kind.TOOL, tool = ToolRun("js", "js", "{}", state = ToolRun.State.DONE))
            return turn.ended(listOf(entry)) { true }
        }
        val ok = """{"id":"A","state":"ACTIVE"}"""
        assertTrue(ended("A", ok))
        assertFalse(ended("B", """{"id":"B","state":"ACTIVE"}"""))
        assertFalse(ended("A", """{"ok":false}"""))
        assertFalse(ended("A", ok, true))
    }

    @Test fun interruptedSpeechOnlyBlocksItsOwnCall() = runBlocking {
        val turn = CallTurn(emptyMap())
        val a = JSONObject().put("id", "A")
        val b = JSONObject().put("id", "B")
        val ok = """{"ok":true}"""
        turn.record("1", "callSay", a) { """{"ok":true,"interrupted":true}""" }
        for (op in listOf("callSay", "callDtmf", "callHangup")) {
            assertEquals(ok, turn.record("2", op, b) { ok })
            assertTrue(JSONObject(turn.record("3", op, a) { error("blocked") }).getBoolean("interrupted"))
        }
    }

    @Test fun listeningClearsOnlyThatCallEvenOnTimeout() = runBlocking {
        val turn = CallTurn(emptyMap())
        val a = JSONObject().put("id", "A")
        for (result in listOf(JSONObject.quote("hello"), "null")) {
            turn.record("1", "callSay", a) { """{"ok":false}""" }
            turn.record("2", "callListen", JSONObject().put("id", "B")) { result }
            turn.record("3", "callSay", a) { error("still blocked") }
            turn.record("4", "callListen", a) { result }
            val ok = """{"ok":true}"""
            assertEquals(ok, turn.record("5", "callSay", a) { ok })
        }
    }

    @Test fun directoryAndApprovalThroughPrelude() = runBlocking {
        assertEquals("object true true", runJs("print(typeof call, Object.isFrozen(call), call.start === call.dial)"))
        assertEquals("+9995550100,+9995550101,+9995550102,+9995550103",
            runJs("print(call.testDirectory().map(x => x.number).join(','))"))
        assertEquals("true 5 true 4", runJs("""
            const line = call.allocateTestLine({label:"Desk", greeting:"Hello"});
            print(line.number.startsWith("+999"), call.testDirectory().length,
                call.releaseTestLine(line.number), call.testDirectory().length);
        """))
        val result = JSONObject(runJs("""print(call.dial({number:"+999-555-0100", goal:"Test"}))"""))
        val row = manager.allCalls.value.single()
        assertEquals(row.id, result.getString("id"))
        assertEquals("AWAITING_OWNER", result.getString("state"))
        assertEquals(CallState.AWAITING_OWNER, db.getCall(row.id)!!.state)
        assertTrue(row.driver is DriverConfig.Cascade)
        assertNull(manager.peekDetail(row.id)!!.value!!.grant)
        assertTrue(runCatching {
            manager.dispatchCall("other", TurnAuthority.Interactive, emptySet(), "callHangup", JSONObject().put("id", row.id))
        }.isFailure)
    }

    @Test fun liveInstructionsSurviveDialAndStorage() = runBlocking {
        for (kind in listOf("gpt-live", "gemini-live")) {
            for ((prompt, expected) in listOf("Ask for prep" to "Ask for prep", " " to "Fallback")) {
                val id = runJs("""print(call.dial({number:"+9995550100", goal:"Test",
                    driver:{kind:"$kind", systemPrompt:"$prompt", instructions:"Fallback"}}).id)""")
                val driver = manager.detail(id).value!!.summary.driver
                assertEquals(expected, driver.systemPrompt)
                assertEquals(driver, db.getCall(id)!!.driver)
            }
        }
    }

    @Test fun liveDriverJsonAcceptsLegacyRows() {
        for (kind in listOf("gpt_live", "gemini_live", "openai_realtime")) {
            val legacy = """{"model":"m","voice":"v","options":"{}"}"""
            assertEquals("", decodeDriver(kind, legacy).systemPrompt)
            val driver = decodeDriver(kind, JSONObject(legacy).put("systemPrompt", "Check prep").toString())
            assertEquals("Check prep", driver.systemPrompt)
            assertEquals(driver, decodeDriver(kind, driver.json()))
        }
    }

    @Test fun driverAliasesReportCanonicalNames() = runBlocking {
        val kinds = mapOf(
            "direct" to listOf("direct", "this-chat", "this_chat", "script"),
            "fast-voice" to listOf("fast-voice", "fast_voice", "cascade"),
            "gpt-live" to listOf("gpt-live", "gpt_live"),
            "gemini-live" to listOf("gemini-live", "gemini_live"),
        )
        for ((canonical, aliases) in kinds) {
            val actual = runJs("""
                const names = ${org.json.JSONArray(aliases)};
                print(names.map(kind => {
                    const row = call.dial({number:"+9995550100", goal:"Test", driver:{kind}});
                    return call.status(row.id).driver.kind;
                }).join(","));
            """)
            assertEquals(aliases.joinToString(",") { canonical }, actual)
        }
    }

    @Test fun callsRequireAnEnabledCoordinator() = runBlocking {
        assertEquals(Tools.Group.CALLS, Tools.Group.fromName("CALLS"))
        assertEquals(17, Tools.Group.CALLS.calls.size)
        assertEquals("undefined", runJs("print(typeof call)", TurnAuthority.Guest))
        for (role in TurnAuthority.entries) for (off in listOf(emptySet(), setOf(Tools.Group.CALLS))) {
            val enabled = role.coordinator && Tools.Group.CALLS !in off
            val tools = Tools.capabilities(off, false, Linux.State.NONE, authority = role).getJSONArray("tools")
            assertEquals(enabled, "call.dial" in tools.toString())
            assertEquals(enabled, "guide(\"calls\")" in Tools.offered(off, role).single().description)
            assertEquals(enabled, runCatching {
                manager.dispatchCall("chat", role, off, "callTestDirectory", JSONObject())
            }.isSuccess)
        }
    }

    @Test fun directNoteAppearsOnceWithoutAnOwnerWake() = runBlocking {
        val id = manager.requestCall("chat", CallSpec("+9995550100", "Test", driver = DriverConfig.Script(),
            control = AudioControl(monitor = false))).id
        manager.approveCall(id)
        runJs("""call.note("$id", "Check prep")""")
        speech.send(LiveAsrEvent.Final(1, 1, "Hello", 0, 250, 10))
        assertTrue(withTimeout(5000) { wakes.receive() }.second.contains("Hello"))
        assertEquals("SYSTEM Supervisor note (when_idle): Check prep", runJs("""
            const notes = call.transcript("$id").filter(e => e.speaker !== "REMOTE");
            print(notes.map(e => e.speaker + " " + e.text).join(","));
        """))
    }

    @Test fun scriptIvrFinalGoesToExactlyOneConsumer() = runBlocking {
        val spec = CallSpec("+9995550100", "Test", driver = DriverConfig.Script(), phase = CallPhase.IVR, control = AudioControl(monitor = false))
        val id = manager.requestCall("chat", spec).id
        manager.approveCall(id)
        withTimeout(5000) {
            speech.send(LiveAsrEvent.Final(1, 1, "Hello", 0, 250, 10))
            val (chat, message) = wakes.receive()
            assertEquals("chat", chat)
            assertTrue(message.contains(id) && message.contains("Hello"))
            val listener = async(start = CoroutineStart.UNDISPATCHED) { manager.scriptListen(id, 2000) }
            speech.send(LiveAsrEvent.Final(2, 1, "Next", 250, 500, 10))
            assertEquals("Next", listener.await())
            speech.send(LiveAsrEvent.Final(3, 1, "Last", 500, 750, 10))
            assertTrue(wakes.receive().second.contains("Last"))
            assertEquals(3, manager.detail(id).value!!.entries.size)
        }
    }

    @Test fun scriptOptOutBuffersUntilListen() = runBlocking {
        val id = manager.requestCall("chat", CallSpec("+9995550100", "Test", driver = DriverConfig.Script(),
            wakeOnRemoteFinal = false, control = AudioControl(monitor = false))).id
        manager.approveCall(id)
        speech.send(LiveAsrEvent.Final(1, 1, "Buffered", 0, 250, 10))
        withTimeout(5000) { manager.detail(id).first { it?.entries?.isNotEmpty() == true } }
        assertEquals("Buffered", manager.scriptListen(id, 1000))
        assertTrue(wakes.tryReceive().isFailure)
    }

    @Test fun attachAndDetachWorkThroughPreludeAndCallTurn() = runBlocking {
        val listen = JSONObject(runJs("""print(call.attach({goal:"Take notes on this call"}))"""))
        assertEquals("AWAITING_OWNER", listen.getString("state"))
        val listenStatus = JSONObject(runJs("""print(call.status("${listen.getString("id")}"))"""))
        assertTrue(listenStatus.getBoolean("attached"))
        assertEquals("listen", listenStatus.getString("mode"))
        assertEquals("Current call", listenStatus.getString("displayLabel"))
        assertTrue(listenStatus.getJSONObject("control").getBoolean("localMic"))
        assertFalse(listenStatus.getJSONObject("control").getBoolean("agentOutput"))
        assertTrue(listenStatus.getJSONObject("control").getBoolean("agentListen"))
        assertTrue(JSONObject(runJs("""print(call.detach("${listen.getString("id")}"))""")).getBoolean("ok"))

        val speak = JSONObject(runJs("""print(call.attach({goal:"Finish scheduling", mode:"speak", displayLabel:"Dental office"}))"""))
        val speakStatus = JSONObject(runJs("""print(call.status("${speak.getString("id")}"))"""))
        assertTrue(speakStatus.getBoolean("attached"))
        assertEquals("speak", speakStatus.getString("mode"))
        assertEquals("Dental office", speakStatus.getString("displayLabel"))
        assertEquals("fast-voice", speakStatus.getJSONObject("driver").getString("kind"))

        assertTrue(runCatching {
            manager.dispatchCall("chat", TurnAuthority.Interactive, emptySet(), "callAttach",
                JSONObject().put("goal", "Bad").put("mode", "bogus"))
        }.isFailure)
        assertTrue(runCatching {
            manager.dispatchCall("chat", TurnAuthority.Interactive, emptySet(), "callAttach",
                JSONObject().put("goal", "Bad").put("mode", "listen").put("driver", JSONObject().put("kind", "fast-voice")))
        }.isFailure)

        // Detach is never blocked by an interrupted callSay on the same call.
        val turn = CallTurn(emptyMap())
        val a = JSONObject().put("id", "A")
        turn.record("1", "callSay", a) { """{"ok":true,"interrupted":true}""" }
        assertEquals("""{"ok":true}""", turn.record("2", "callDetach", a) { """{"ok":true}""" })
    }
}
