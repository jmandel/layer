package dev.mandel.layer.helm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTest {
    @Test fun coordinatorNoticePolicyMatchesBothPromptsAndCapabilities() {
        for (role in TurnAuthority.entries) for (privateData in listOf(true, false)) {
            val allowed = role == TurnAuthority.Interactive || role == TurnAuthority.Resumption
            val off = emptySet<Tools.Group>()
            assertEquals(allowed, Tools.canNotify(role, off, privateData))
            val caps = Tools.capabilities(off, false, Linux.State.NONE, authority = role, privateData = privateData)
            assertEquals(allowed, "notify" in caps.getJSONArray("tools").toString())
            for (tools in listOf(Tools.offered(off, role, privateData = privateData),
                Tools.localOffered(off, role, privateData = privateData)))
                assertEquals(allowed, "notify(title,body)" in tools.single().description)
        }
        assertFalse(Tools.canNotify(TurnAuthority.Interactive, setOf(Tools.Group.PHONE), false))
    }

    @Test fun watchAndScheduleDocumentationCoversAdvertisedMethods() {
        fun guide(name: String, limit: Int) = java.io.File("src/main/assets/skills/$name.md").also {
            assertTrue(name, it.length() in 1L..limit.toLong())
        }.readText()
        val watches = guide("watches", 8192)
        val jobs = guide("scheduled-jobs", 6144)
        val caps = Tools.capabilities(emptySet(), true, Linux.State.READY).getJSONArray("tools")
        val methods = (0 until caps.length()).map { caps.getString(it) }
            .filter { it.startsWith("schedule.") || it.startsWith("watch") }
        for (method in methods) {
            val doc = if (method.startsWith("watch")) watches else jobs
            assertTrue(method, Regex(Regex.escape(method) + """\([^)]*\)""").containsMatchIn(doc))
        }
        for (description in listOf(Tools.offered(emptySet()), Tools.localOffered(emptySet())).map { it.single().description }) {
            for (method in listOf("watch", "watch.list", "watch.stop", "schedule.add"))
                assertTrue(method, "$method(" in description)
            for (alias in listOf("live.watch", "live.status", "live.stop", "schedule.wait", "schedule.cancelWait", "schedule.watch", "schedule.waitForNotification"))
                assertFalse(alias in description || alias in jobs || alias in methods)
        }
        assertEquals(7, watches.split("print(watch(").size - 1)
    }

    @Test fun examplesPassWatchParserAndRunChecks() = kotlinx.coroutines.runBlocking {
        val specs = mutableListOf<WatchSpec>()
        val js = JsSession({ java.io.File("src/main/assets/prelude.js").readText() }) { op, args ->
            if (op == "web") when (args.getString("action")) {
                "tabs" -> """[{"tab":"t"}]"""
                "cdpEvents" -> """{"events":[],"next":7,"dropped":0}"""
                else -> "{}"
            } else {
                assertEquals("watch", op)
                specs += WatchSpec.parse(args)
                "{}"
            }
        }
        try {
            val guide = java.io.File("src/main/assets/skills/watches.md").readText()
            for (block in Regex("```js\\n([\\s\\S]*?)\\n```").findAll(guide)) {
                val output = js.run(block.groupValues[1], 3000) {}
                assertFalse(output, js.failed)
            }
            assertEquals(7, specs.size)
            val bounded = specs.single { it.from != null && it.until != null }
            assertTrue(bounded.repeat && bounded.on is WatchTrigger.Notification)
            val cdp = specs.single { it.on is WatchTrigger.Cdp }
            assertEquals(WatchTrigger.Cdp("t", listOf("Network.responseReceived"), """/\/exports\/.*ready/""", 7), cdp.on)
            assertEquals(600, cdp.timeoutSeconds)
            for (spec in specs.filter { it.check != null }) {
                val runtime = WatchRuntime(spec, { _, _ -> }, { _,_,_ -> JSONObject().put("exists", true) },
                    { JSONObject() }, { JSONObject().put("status", 200).put("body", "[1,2,3]") }, WatchProbe::evaluate)
                val result = runtime.check(JSONObject().put("kind", "start"),
                    if (spec.on is WatchTrigger.Screen) JSONObject("""{"lines":["Complete"]}""") else null)
                assertEquals(spec.repeat, result.observation == null)
            }
        } finally { js.close() }
    }

    @Test fun phasedGuideAndTrialExamplesUseActualBridge() = kotlinx.coroutines.runBlocking {
        val guide = java.io.File("src/main/assets/skills/scheduled-jobs.md").readText()
        val section = guide.substringAfter("## Named wakeup phases").substringBefore("## Management")
        val program = Regex("```js\\n([\\s\\S]*?)\\n```").findAll(section).joinToString("\n") { it.groupValues[1] }
        val calls = mutableListOf<JSONObject>()
        val js = JsSession({ java.io.File("src/main/assets/prelude.js").readText() }) { _, args ->
            calls += args
            """{"id":"job"}"""
        }
        try {
            val output = js.run(program, 3000) {}
            assertFalse(output, js.failed)
            val spec = calls.first().getJSONObject("spec")
            val phases = spec.getJSONObject("phases")
            for (name in phases.keys().asSequence().toList()) {
                phases.put(name, PhaseSpec.parse(phases.getJSONObject(name)) { it }.json())
            }
            val job = JobSpec.parse(spec, source = "chat")
            assertTrue(job.phased)
            assertTrue("phase" in Tools.triggerPrompt(job))
            assertFalse("phase" in Tools.triggerPrompt(dev.mandel.layer.helm.spec("""{"inSeconds":20}""")))
            val caps = Tools.capabilities(emptySet(), true, Linux.State.READY, job, phase = "checking")
            assertEquals("checking", caps.getString("phase"))
            assertEquals(2, caps.getJSONArray("phases").length())
            assertFalse("live.watch" in caps.toString())
            assertEquals("checking", calls[1].getString("phase"))
            assertEquals("waiting", calls.single { it.optString("action") == "reply" }.getString("phase"))
        } finally { js.close() }
    }

    @Test fun coordinatorSurfacesAgree() {
        for (role in listOf(TurnAuthority.Interactive, TurnAuthority.Resumption, TurnAuthority.Routine, TurnAuthority.Restricted)) {
            val caps = Tools.capabilities(emptySet(), true, Linux.State.READY, authority = role).getJSONArray("tools")
            val names = List(caps.length()) { caps.getString(it) }
            assertEquals(role == TurnAuthority.Interactive || role == TurnAuthority.Resumption, "watch" in names)
            if (role.coordinator) {
                for (n in listOf("notifications.recent", "notifications.reply", "notifications.act", "notifications.dismiss"))
                    assertTrue(n, n in names)
            }
            assertEquals(role.coordinator, "board.post" in names)
            assertEquals(role.coordinator, runCatching { AgentPolicy.requireAgentAccess(role) }.isSuccess)
            assertEquals(role.coordinator, runCatching { checkScheduling("get", role) }.isSuccess)
            assertEquals(role.manageAutomation, runCatching { checkScheduling("add", role) }.isSuccess)
            assertEquals(role.manageAutomation, "learn" in names)
            assertFalse("board.wait" in names)
            for (tools in listOf(Tools.offered(emptySet(), role), Tools.localOffered(emptySet(), role))) {
                val about = tools.single().description
                assertEquals(role.manageAutomation, "schedule.add(" in about)
                assertEquals("watch.stop" in names, "watch.stop(" in about)
                assertEquals(role.coordinator, "swarm." in about)
                assertEquals(role.coordinator, "agents." in about)
                assertEquals(role.coordinator, Regex("""\bboard\.""").containsMatchIn(about))
                assertEquals(role.manageAutomation, "learn(" in about)
                if (role == TurnAuthority.Routine) assertFalse("watchWake" in about)
            }
        }
    }

    @Test fun guideExampleUsesRealBridgeAndIsolatedSample() = kotlinx.coroutines.runBlocking {
        val guide = java.io.File("src/main/assets/skills/using-apps.md").readText()
        val examples = Regex("```js\\n([\\s\\S]*?)\\n```").findAll(guide.substringAfter("## Waiting for a screen")).take(2)
        val initial = JSONObject("""{"app":"task","text":"Waiting","lines":["Waiting"],"truncated":false}""")
        val updated = JSONObject("""{"app":"task","text":"Complete","lines":["Complete"],"truncated":false}""")
        val calls = mutableListOf<String>()
        val js = JsSession({ java.io.File("src/main/assets/prelude.js").readText() }) { op, args ->
            calls += op
            when (op) {
                "snapshot" -> initial.toString()
                "watch" -> {
                    val spec = WatchSpec.parse(args)
                    val rt = WatchRuntime(spec, { _, _ -> }, { _, _, _ -> error("file") }, { error("recent") }, evaluate = WatchProbe::evaluate)
                    val first = rt.check(JSONObject().put("kind", "start"), initial)
                    assertNull(first.observation)
                    rt.check(JSONObject().put("kind", "screen"), updated, first).observation!!
                }
                else -> "{}"
            }
        }
        try {
            val output = js.run(examples.joinToString("\n") { it.groupValues[1] } + "\nwatch.list();watch.stop('id')", 3000) {}
            assertFalse(output, js.failed)
            assertTrue(output, "Complete" in output)
            assertEquals(listOf("snapshot", "snapshot", "watch", "watchList", "watchStop"), calls)
        } finally { js.close() }
    }

    private fun e(id: String, parent: String?, kind: Entry.Kind, at: Long, text: String = id, turn: String = "") = Entry(id, parent, kind, text, turn = turn, at = at)
    private val chat = Chat(
        "c", "T", listOf(
            e("q1", null, Entry.Kind.OWNER, 1), e("a1", "q1", Entry.Kind.SAY, 2, turn = "t1"),
            e("q2", "a1", Entry.Kind.OWNER, 3), e("a2", "q2", Entry.Kind.SAY, 4, turn = "t2"),
            e("a1b", "q1", Entry.Kind.SAY, 5, turn = "t3"), // q1 answered again
            e("q1b", null, Entry.Kind.OWNER, 6), // q1 edited
        ), leaf = "a2", updatedAt = 6,
    ).numbered()

    @Test fun showsOneBranchAndCountsTheOthers() {
        assertEquals(listOf("q1", "a1", "q2", "a2"), chat.path.map { it.id })
        assertEquals(listOf("a1", "a1b"), chat.versions(chat.entry("a1")!!).map { it.id })
        assertEquals(listOf("q1", "q1b"), chat.versions(chat.entry("q1")!!).map { it.id })
        assertEquals("a2", chat.newestLeaf("a1"))
        assertEquals("q1", chat.question("a1b")!!.id)
    }

    @Test fun aBranchHoldsOnlyItsOwnPath() {
        val b = chat.branch("a1")
        assertEquals(listOf("q1", "a1"), b.path.map { it.id })
        assertEquals(2, b.entries.size)
    }

    @Test fun savesAndSyncsEveryBranch() {
        val t = chat.with(Entry("x", "a2", Entry.Kind.TOOL, tool = ToolRun("c1", "shell", "{\"command\":\"ls\"}", "secret output", ToolRun.State.DONE), at = 7))
        assertEquals(t, Chats.decode(Chats.encode(t)))
        val shared = Sync.shared(t)
        assertTrue("secret output" !in shared)
        val other = Sync.merge(Chat("c", ""), JSONObject(shared))
        assertEquals(t.path.map { it.id }, other.path.map { it.id })
        assertEquals(t, Sync.merge(t, JSONObject(shared))) // details here survive
    }

    @Test fun keepsPicturesAndReadsOldChatsWithOne() {
        fun c(pictures: List<String>) = chat.with(Entry("x", "a2", Entry.Kind.TOOL, tool = ToolRun("c1", "js", "{}", "", ToolRun.State.DONE, pictures), at = 7))
        assertEquals(c(listOf("x.0", "x.1")), Chats.decode(Chats.encode(c(listOf("x.0", "x.1")))))
        val old = Chats.encode(c(emptyList()))
        old.getJSONArray("entries").let { it.getJSONObject(it.length() - 1) }.getJSONObject("tool").apply { remove("pictures") }.put("picture", true)
        assertEquals(c(listOf("x")), Chats.decode(old))
    }

    @Test fun aStoppedCallReadsAsDoneInAnOlderHelm() {
        val c = chat.with(Entry("x", "a2", Entry.Kind.TOOL, tool = ToolRun("c1", "js", "{}", "Skipped: the owner sent a message.", ToolRun.State.STOPPED), at = 7))
        assertEquals(c, Chats.decode(Chats.encode(c)))
        fun JSONObject.tool() = getJSONArray("entries").let { a -> List(a.length()) { a.getJSONObject(it) } }.first { it.getString("id") == "x" }.getJSONObject("tool")
        for (o in listOf(Chats.encode(c), JSONObject(Sync.shared(c)))) {
            assertEquals("DONE", o.tool().getString("state"))
            assertEquals(true, o.tool().getBoolean("stopped"))
        }
        assertEquals(ToolRun.State.STOPPED, Sync.merge(Chat("c", ""), JSONObject(Sync.shared(c))).entry("x")!!.tool!!.state)
        // And one from an older Helm, which never says.
        val old = Chats.encode(c).apply { tool().remove("stopped") }
        assertEquals(ToolRun.State.DONE, Chats.decode(old).entry("x")!!.tool!!.state)
    }

    @Test fun toolsReadWellWhileStillBeingWritten() {
        fun t(name: String, args: String) = ToolRun("c", name, args)
        assertEquals("Working", Tools.title(t("js", "{\"ab")))
        assertEquals("Reading battery hist", Tools.title(t("js", "{\"about\":\"Reading battery hist")))
        assertEquals("ui.open(\"x\")\nui", Tools.body(t("js", "{\"about\":\"a\",\"code\":\"ui.open(\\\"x\\\")\\nui")))
    }

    @Test fun whatsOffIsNeitherOfferedNorMentioned() {
        val noPhone = setOf(Tools.Group.PHONE)
        assertTrue("ui.open" in Tools.offered(emptySet()).single().description)
        assertTrue("ui." !in Tools.offered(noPhone).single().description)
        assertTrue("sh(" !in Tools.offered(noPhone).single().description)
        assertTrue("http(" in Tools.offered(noPhone).single().description)
        val routes = Tools.system("- g: x", emptyList(), "Pixel", off = noPhone)
        assertTrue("web.*" in routes && "Canary" !in routes)
        // Looking things up in this chat is always there.
        val none = Tools.offered(Tools.Group.entries.toSet()).single().description
        assertTrue("db(" in none && "this chat:" in none && "ui." !in none && "learn(" !in none && "http(" !in none)
        assertTrue("earlier ones" in Tools.offered(noPhone).single().description)
        val c = chat.copy(off = noPhone)
        assertEquals(c, Chats.decode(Chats.encode(c)))
        // Legacy persisted group names map cleanly to PHONE.
        assertEquals(setOf(Tools.Group.PHONE, Tools.Group.MEMORY), Tools.Group.parse(listOf("COMMANDS", "SCREENS", "MEMORY")))
    }

    @Test fun guideReuseVerificationAndPreviewScopeAreExplicit() {
        val prompt = Tools.system("guide", emptyList(), "Pixel")
        for (part in listOf("guideInfo(name).revision", "{section}", "linked items", "empty match"))
            assertTrue(part, part in prompt)
        assertFalse("every time" in Tools.SMALL_MODEL)
        assertEquals(Tools.Group.PHONE, Tools.previewGroup("/sdcard/linux:picture"))
        assertEquals(Tools.Group.LINUX, Tools.previewGroup("linux:picture"))
        val linux = Tools.offered(setOf(Tools.Group.PHONE)).single().description
        assertTrue("look(\"linux:" in linux && "copy(" !in linux && "Nonzero exit throws" in linux)
        val both = Tools.offered(emptySet()).single().description
        assertTrue("MediaStore" in both && "\"none\"" in both)
    }

    @Test fun appsAreFoundByName() {
        val apps = listOf("Google Calendar" to "com.google.android.calendar", "Calculator" to "com.android.calc", "Signal" to "org.thoughtcrime.securesms")
        assertEquals("Google Calendar", Apps.rank(apps, "calendar").first().first)
        assertEquals(listOf("Signal"), Apps.rank(apps, "signal messenger").map { it.first })
        assertEquals(3, Apps.rank(apps, "").size)
    }

    @Test fun toolSchemasAreValid() {
        val s = JSONObject(Tools.offered(emptySet()).single().parameters)
        for (i in 0 until s.getJSONArray("required").length()) assertTrue(s.getJSONObject("properties").has(s.getJSONArray("required").getString(i)))
    }

    @Test fun whatsDescribedExists() {
        val prelude = java.io.File("src/main/assets/prelude.js").readText()
        val told = Regex("(?<![.\\w])(ui\\.)?([a-z][A-Za-z]+)\\(").findAll(Tools.offered(emptySet()).single().description).map { it.groupValues[1] + it.groupValues[2] }.toSet()
        for (f in told) assertTrue(f, if (f.startsWith("ui.")) Regex("\\b${f.drop(3)}\\b[:,]").containsMatchIn(prelude) else "const $f =" in prelude || Regex("\\n    $f\\(").containsMatchIn(prelude))
        val calls = Regex("_op\\('(\\w+)'").findAll(prelude).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("apps", "db", "sideChat", "sideChats", "guide", "guideInfo", "scratch", "show", "lookAt", "schedule", "testTriage", "trial", "routine", "notify", "ask", "capabilities", "llmAsk", "llmAskAll", "agentSpawn", "agentSend", "agentAwait", "agentList", "agentCapacity", "agentInspect", "agentStop", "agentStopAll",
            "swarmTitle", "swarmSpawn", "swarmSpawnMany", "swarmStatus", "swarmInspect", "swarmModel", "swarmKill", "swarmStopAll",
            "boardPost", "boardRead", "boardWait", "modelSearch", "modelAdd", "modelRemove", "watch", "watchList", "watchStop"), calls - Tools.Group.entries.flatMap { it.calls }.toSet())
    }

    @Test fun whatsDescribedTakesWhatItsSaidTo() {
        val prelude = java.io.File("src/main/assets/prelude.js").readText().substringAfter("const ui =")
        for (m in Regex("ui\\.(\\w+)\\(((?:\"[^\"]*\"|\\[[^]]*]|\\{(?:[^{}]|\\{[^}]*\\})*\\}|[^()\"\\[{])*)\\)").findAll(Tools.offered(emptySet()).single().description)) {
            val (f, given) = m.destructured
            val args = given.replace(Regex("\\[[^]]*]|\"[^\"]*\""), "_").replace(Regex("\\{.*\\}"), "{}").split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val takes = Regex("\\b$f(?::| =) (?:\\(([^)]*)\\)|(\\w+)) =>").find(prelude)!!.let { it.groupValues[1] + it.groupValues[2] }.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            assertTrue(m.value, args.size <= takes.size)
            for ((a, t) in args.zip(takes)) if (a == "{}") assertTrue(m.value, t.endsWith("= {}"))
        }
    }

    @Test fun theScreenIsShownOnceButNeverLeftOut() {
        val s = "[1] button Buy\nThis app is new\n"
        assertTrue(printed(("first\n" + s).trim(), s, s)) // short, and last
        assertTrue(!printed(s.trim(), null, s)) // something was done after
        assertTrue(!printed(s.trim(), s, s + "Loaded\n"))
        assertTrue(!printed("[1] button Buy\n… 90 characters left out …", s, s))
        assertTrue(!printed("done", s, s))
    }

    @Test fun fencedCodeKeepsRawContentAndOnlyTheLanguageLabel() {
        val raw = "\r\n  echo 'café'  \r\n\t# **literal** and `ticks`\n\n\tend\r\n"
        val blocks = parseMarkdown("Intro\n  ``` bash title=example\r\n$raw\r\n  ```  \r\nDone")
        assertEquals(listOf(Block.Paragraph("Intro"), Block.Code(raw, "bash"), Block.Paragraph("Done")), blocks)
    }

    @Test fun adjacentBlocksCanBeUnlabelledEmptyOrStillStreaming() {
        assertEquals(
            listOf(Block.Code(""), Block.Code("  abc  "), Block.Code("{\n", "json", closed = false)),
            parseMarkdown("```\n```\n```\n  abc  \n```\n```json\n{\n"),
        )
        assertEquals(listOf(Block.Code("", "sh", closed = false)), parseMarkdown("```sh"))
    }

    @Test fun aMarkdownExampleCanContainShorterFences() {
        val raw = "```bash\necho hi\n```"
        for (fence in listOf("````", "~~~")) {
            assertEquals(listOf(Block.Code(raw, "markdown")), parseMarkdown("${fence}markdown\n$raw\n$fence"))
        }
    }

    @Test fun markdown() {
        val b = parseMarkdown("# Hi\n\nOne\ntwo\n- a\n  more\n1. b\n\n| x | y |\n|---|---|\n| 1 | 2 |\n\n```sh\nls\nstill writing")
        assertEquals(
            listOf(
                Block.Heading(1, "Hi"), Block.Paragraph("One\ntwo"), Block.Item("•", 0, "a more"), Block.Item("1.", 0, "b"),
                Block.Table(listOf(listOf("x", "y"), listOf("1", "2"))), Block.Code("ls\nstill writing", "sh", closed = false),
            ),
            b,
        )
    }

    @Test fun resolveModelChoiceSupportsAccountQualifiedSelectorsAndBoundaries() {
        val choices = listOf(
            ModelChoice(),
            ModelChoice("GPT-5.4 · ChatGPT plan", "chatgpt", "gpt-5.4"),
            ModelChoice("GPT-5.4 · OpenAI API", "openai_api", "gpt-5.4"),
            ModelChoice("Claude Sonnet 5.6 · OpenRouter", "openrouter", "anthropic/claude-sonnet-5.6"),
            ModelChoice("DeepSeek Modal Fast · OpenRouter", "openrouter", "preset:deepseek-modal-fast"),
            ModelChoice("Gemma 4 E4B · On this phone", ModelChoice.ON_PHONE, "gemma-4-e4b"),
        )
        assertEquals("chatgpt", resolveModelChoice(choices, "chatgpt/gpt-5.4").accountId)
        assertEquals("openai_api", resolveModelChoice(choices, "openai_api/gpt-5.4").accountId)
        assertEquals("anthropic/claude-sonnet-5.6", resolveModelChoice(choices, "openrouter/anthropic/claude-sonnet-5.6").modelId)
        assertEquals("preset:deepseek-modal-fast", resolveModelChoice(choices, "openrouter/preset:deepseek-modal-fast").modelId)
        assertEquals("preset:deepseek-modal-fast", resolveModelChoice(choices, "preset:deepseek-modal-fast").modelId)
        assertEquals("gemma-4-e4b", resolveModelChoice(choices, "local").modelId)
        val amb = org.junit.Assert.assertThrows(IllegalStateException::class.java) { resolveModelChoice(choices, "gpt-5.4") }
        assertTrue(amb.message!!.contains("chatgpt/gpt-5.4") && amb.message!!.contains("openai_api/gpt-5.4"))
        // Missing preset selectors must fail closed rather than fuzzy-matching another model/preset.
        val missingPreset = org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            resolveModelChoice(choices, "openrouter/preset:deepseek")
        }
        assertTrue(missingPreset.message!!.contains("Unknown model preset"))
        val missingBarePreset = org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            resolveModelChoice(choices, "preset:deepseek")
        }
        assertTrue(missingBarePreset.message!!.contains("Unknown model preset"))

        // Context capability boundaries and output clamping.
        assertFalse(hasFullContext(31_999, onPhone = false))
        assertTrue(hasFullContext(32_000, onPhone = true))
        assertFalse(hasFullContext(null, onPhone = true))
        assertTrue(hasFullContext(null, onPhone = false))
        assertEquals(6_700, outputTokensFor(ModelChoice("Cloud", "chatgpt", "m"), 32_000, 22_000))
        assertEquals(2_048, outputTokensFor(ModelChoice("Local", ModelChoice.ON_PHONE, "g"), 32_000, 10_000))
    }

    @Test fun liveThoughtPreviewStaysSingleParagraphAndBoundedOnNoisyCoT() {
        val noisy = ("We\n need\n routine\n every\n 900 seconds\n with **bold** status.\n").repeat(200)
        assertTrue(noisy.length > 9_000)
        val preview = liveThoughtPreview(noisy)
        assertTrue(preview.startsWith("…"))
        assertFalse('\n' in preview)
        assertFalse("**" in preview)
        assertTrue(preview.length <= 121)
        assertEquals("Short thought", liveThoughtPreview("  Short\n\t**thought**  "))
    }

    @Test fun trialBridgeForwardsEncodedFixturesAndDirectives() = kotlinx.coroutines.runBlocking {
        val requests = mutableListOf<JSONObject>()
        val js = JsSession({ java.io.File("src/main/assets/prelude.js").readText() }) { _, args ->
            requests += args
            """{"id":"trial"}"""
        }
        try {
            val output = js.run("""
                const t = schedule.trial("job", {phase:"check",scratch:{n:null}});
                t.reply({decision:"Resolved",data:"text",phase:"waiting"});
                t.reply({decision:"Resolved",data:false,done:true});
                schedule.testTriage("job",{kind:"timeout"},{phase:"check",scratch:{n:2}});
            """, 3000) {}
            assertFalse(output, js.failed)
            assertEquals("check", requests.first().getString("phase"))
            assertEquals("""{"n":null}""", requests.first().getString("scratch"))
            assertEquals(JSONObject.quote("text"), requests[1].getString("dataJson"))
            assertEquals("waiting", requests[1].getString("phase"))
            assertTrue(requests[2].getBoolean("done"))
            assertEquals("""{"n":2}""", requests.last().getString("scratch"))
        } finally { js.close() }
    }

}
