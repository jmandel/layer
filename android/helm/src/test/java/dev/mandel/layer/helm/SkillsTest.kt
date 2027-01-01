package dev.mandel.layer.helm

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class SkillsTest {
    private val dir = Files.createTempDirectory("skills").toFile()
    private val assets = mapOf("web" to "Original\nExample\n", "linux" to "Debian\n")
    private var time = 20L
    private fun open() = Skills(dir, { assets }) { time }
    private var skills = open()
    private fun create(name: String, text: String = "First") = skills.save(null, name, text, null)
    private fun edit(name: String, text: String) = skills.save(name, name, text, skills.detail(name)!!.revision)
    private fun remove(name: String, reset: Boolean = false) = skills.remove(name, skills.detail(name)!!.revision, reset)
    private fun rejected(block: () -> Unit) = assertTrue(runCatching(block).isFailure)

    @After fun done() { dir.deleteRecursively() }

    @Test fun callsOmitLimitsInExamplesAndDrillMatchesPublishedCopy() {
        val calls = File("src/main/assets/skills/calls.md").readText()
        val drill = File("src/main/assets/skills/voice-phishing-drill.md").readText()
        assertTrue("optional `maxDurationSec`" in calls)
        assertFalse(calls.lineSequence().any { "call.dial(" in it && "maxDurationSec:" in it })
        assertTrue("call.dial(" in drill && "maxDurationSec" !in drill)
        assertEquals(File("../../docs/skills/voice-phishing-drill.md").readText(), drill)
    }

    @Test fun watchGuideLoadsAlongsideSchedulingAndApps() {
        val guides = Skills(dir, {
            File("src/main/assets/skills").listFiles()!!.filter { it.extension == "md" }
                .associate { it.nameWithoutExtension to it.readText() }
        }) { time }
        for (name in listOf("watches", "scheduled-jobs", "using-apps")) {
            assertTrue(name in guides.index() && name in guides.names())
            assertTrue("watch(" in guides.guide(name, false, false))
        }
    }

    @Test fun guidesExplainStandingRolesTelemetryAndAlerts() {
        fun covers(name: String, vararg terms: String) {
            val text = File("src/main/assets/skills/$name.md").readText()
            for (term in terms) assertTrue("$name needs $term", term in text)
        }
        covers("subagents", "swarm.spawnMany", "idle: true", "queued", "working", "waiting", "killed", "spent", "tokensIn", "tokensOut")
        covers("watches", "checks", "droppedCount", "wakes", "mode", "lastChecked", "lastMatched", "llm.ask", "standing worker",
            "web.cdpEvents", "since:next", "missed:true", "watchWake.tab", "timeoutSeconds", "`timeout`", "`unavailable`", "schedule.add()")
        covers("notifications", "notify(title, body)", "notifications.recent")
        covers("chat-history", "turn_traces", "duration_ms", "agent_deliveries", "delivered_entry_id")
    }

    @Test fun builtInSkillsPassCouncilHealthGuardrails() {
        val stock = File("src/main/assets/skills").listFiles()!!.filter { it.extension == "md" }
            .associate { it.nameWithoutExtension to it.readText() }
        val guides = Skills(dir, { stock }) { time }
        val expectedNew = listOf(
            "memory", "connectivity", "app-permissions-and-health",
            "signing-in-and-codes", "time-zones", "location-and-maps", "shopping",
        )
        for (slug in expectedNew) assertTrue("Missing new built-in skill: $slug", slug in stock)
        assertTrue("Expected at least 30 built-in skills, found ${stock.size}", stock.size >= 30)

        val guideRef = Regex("""guide\(\s*["']([a-z0-9-]+)["']""")
        val banned = listOf("DialGrant", "resolveModel", "Commands and phone control", "Set up in Layer")

        val childAccess = AgentPolicy.ChildAccess(AgentKind.DIRECT, emptySet(), emptySet(), Linux.State.NONE)
        for ((slug, text) in stock) {
            val line1 = text.lineSequence().firstOrNull()?.trim().orEmpty()
            assertTrue("$slug Line 1 must be non-empty", line1.isNotEmpty())
            assertFalse("$slug Line 1 must be plain text (no # heading): $line1", line1.startsWith("#"))
            assertTrue("$slug Line 1 too long (${line1.length} > 125): $line1", line1.length <= 125)
            assertEquals("$slug Line 1 must not be clipped by Skills.first()", line1, Skills.first(text))

            for (bad in banned) assertFalse("$slug contains banned legacy/internal term '$bad'", bad in text)

            val headings = mutableSetOf<String>()
            for (line in text.lineSequence()) {
                if (line.startsWith("## ")) {
                    val title = line.removePrefix("## ").trim()
                    val norm = title.lowercase()
                    assertTrue("$slug has duplicate ## heading '$title'", headings.add(norm))
                    val section = if (slug == "subagent-worker") {
                        guides.childGuide(childAccess, slug, info = false, section = title)
                    } else {
                        guides.guide(slug, privateMemory = true, info = false, section = title)
                    }
                    assertTrue("$slug section '$title' failed to resolve: ${section.take(80)}", section.startsWith("## $title"))
                }
            }

            for (m in guideRef.findAll(text)) {
                val target = m.groupValues[1]
                assertTrue("$slug references unknown guide(\"$target\")", target in stock)
            }
        }

        // Coordinator cloud index includes built-in skills without artificially capping skill count/size.
        val index = guides.index(without = setOf("subagent-worker"), privateMemory = true)
        assertTrue("shopping missing from coordinator index", "shopping:" in index)

        // Capability-aware hiding removes unavailable tool groups.
        val noPhone = Skills.hiddenFor(setOf(Tools.Group.PHONE))
        assertTrue("battery" in noPhone && "connectivity" in noPhone && "location-and-maps" in noPhone && "using-apps" in noPhone)
        assertFalse("memory" in noPhone || "time-zones" in noPhone || "web" in noPhone ||
            "signing-in-and-codes" in noPhone || "documents-and-spreadsheets" in noPhone || "shopping" in noPhone)

        val noWeb = Skills.hiddenFor(setOf(Tools.Group.WEB))
        assertFalse("shopping" in noWeb)

        val noPhoneNoLinux = Skills.hiddenFor(setOf(Tools.Group.PHONE, Tools.Group.LINUX))
        assertTrue("documents-and-spreadsheets" in noPhoneNoLinux)

        val noPhoneNoWeb = Skills.hiddenFor(setOf(Tools.Group.PHONE, Tools.Group.WEB))
        assertTrue("web" in noPhoneNoWeb && "signing-in-and-codes" in noPhoneNoWeb && "shopping" in noPhoneNoWeb)

        val privateWake = Skills.hiddenFor(emptySet(), TurnAuthority.Resumption, privateData = true)
        assertTrue("web" in privateWake && "linux" in privateWake && "calls" in privateWake && "shopping" in privateWake &&
            "battery" in privateWake && "settings" in privateWake && "watches" in privateWake && "scheduled-jobs" in privateWake)
        assertFalse("using-apps" in privateWake)

        val noCalls = Skills.hiddenFor(setOf(Tools.Group.CALLS))
        val restricted = Skills.hiddenFor(emptySet(), TurnAuthority.Restricted)
        for (slug in listOf("calls", "voice-phishing-drill")) {
            assertTrue("$slug:" in index)
            assertFalse(slug in Skills.hiddenFor(emptySet()))
            assertTrue(slug in noCalls && slug in restricted && slug in privateWake)
        }
    }

    @Test fun scheduledGuidesAndCapabilitiesAgree() {
        for (name in listOf("scheduled-jobs", "subagents")) {
            val doc = File("src/main/assets/skills/$name.md").readText()
            assertTrue("Scheduled runs" in doc && "llm.askAll" in doc)
        }
        for (job in listOf(phasedSpec(), spec("""{"everySeconds":900}"""))) {
            val live = Tools.capabilities(emptySet(), false, Linux.State.NONE, job = job)
            val script = Tools.capabilities(emptySet(), false, Linux.State.NONE, job = job, script = true)
            val trial = Tools.capabilities(emptySet(), false, Linux.State.NONE, job = job, authority = TurnAuthority.Restricted)
            for (caps in listOf(live, script, trial)) {
                val tools = caps.getJSONArray("tools").toString()
                assertTrue("llm.askAll" in tools)
                for (prefix in listOf("agents.", "swarm.", "board.")) assertEquals(caps === live, prefix in tools)
            }
        }
    }

    @Test fun childGuidesAreStockOnlyAndFilterBeforeSectionOrMetadataLookup() {
        val stock = assets + mapOf("scheduled-jobs" to "Coordinator", "future" to "New built-in")
        skills = Skills(dir, { stock })
        val access = AgentPolicy.ChildAccess(AgentKind.DIRECT, emptySet(), emptySet(), Linux.State.NONE)
        val original = skills.childGuide(access, "web", true)
        edit("web", "Private customization\n## Secret\nPrivate body")
        skills.learn("private-guide", "Private instructions")
        val only = access.guideNames
        assertEquals("web", skills.names(privateMemory = true, only = only))
        assertEquals("- web: Original", skills.index(privateMemory = true, only = only))
        assertEquals("", skills.names(without = setOf("web"), privateMemory = true, only = only))
        assertEquals(stock["web"], skills.childGuide(access, " WEB! ", false))
        assertEquals(original, skills.childGuide(access, "Web", true))
        assertFalse(JSONObject(original).getBoolean("agentEditable"))
        assertEquals("error: no such section in web", skills.childGuide(access, "web", false, "Secret"))
        for (name in listOf("Scheduled Jobs", "SCHEDULED--jobs!", "private-guide", "Private Guide", "future", "Linux", "absent")) {
            assertEquals("error: there's no guide called $name", skills.childGuide(access, name, false, "Secret"))
            val missing = JSONObject(skills.childGuide(access, name, true, "Secret"))
            assertFalse(missing.getBoolean("exists"))
            assertEquals(Skills.clean(name), missing.getString("name"))
        }
        assertTrue("Private customization" in skills.index())
        assertTrue("private-guide" in skills.names())
        assertTrue("Private body" in skills.guide("web", false, false))
        assertNotEquals(original, skills.guide("web", false, true))
    }

    @Test fun childBriefingMatchesOperationsCapabilitiesAndShippedGuides() {
        val stock = File("src/main/assets/skills").listFiles()!!.filter { it.extension == "md" }
            .associate { it.nameWithoutExtension to it.readText() }
        skills = Skills(dir, { stock })
        assertFalse("subagent-worker" in skills.names())
        assertTrue("subagents" in skills.names())
        edit("models", "Private model preferences")
        skills.learn("private-guide", "Private instructions")
        val flags = listOf(false, true)
        for (kind in AgentKind.entries) for (web in flags) for (linux in flags)
            for (state in Linux.State.entries) for (local in flags) {
                val case = "$kind web=$web linux=$linux state=$state local=$local"
                val off = AgentPolicy.disabled(Chat("root", "Parent"), ChildTools(web, linux))
                val access = AgentPolicy.ChildAccess(kind, off, emptySet(), state)
                val ready = linux && state == Linux.State.READY
                val direct = kind == AgentKind.DIRECT
                val expected = buildMap {
                    for (name in listOf("print", "timeLeft", "capabilities", "scratch", "db", "guide", "guideInfo"))
                        put(name, name)
                    put("llmAsk", "llm.ask")
                    put("llmAskAll", "llm.askAll")
                    if (web) {
                        put("http", "http")
                        put("web", "web.open")
                    }
                    if (ready) {
                        put("linux", "linux")
                        put("linuxRead", "linux.read")
                        put("linuxWrite", "linux.write")
                        put("linuxEdit", "linux.edit")
                    }
                    if (direct) put("agentSend", "agents.send") else {
                        put("boardPost", "board.post")
                        put("boardRead", "board.read")
                        put("boardWait", "board.wait")
                    }
                }
                val operations = expected.keys + listOf("http", "web", "linux", "linuxRead", "linuxWrite", "linuxEdit", "agentSend", "boardPost", "boardRead",
                    "boardWait", "agentSpawn", "swarmSpawn", "swarmSpawnMany", "learn", "note", "sh", "sleep", "unknown")
                assertTrue(access.permits("js"))
                assertEquals(case, web, access.permits("webSearch"))
                for (op in operations) assertEquals("$case $op", op in expected, runCatching { access.checkChild(op) }.isSuccess)
                val caps = Tools.capabilities(off, true, state, child = access)
                assertEquals(case, if (linux) state.name else "DISABLED", caps.getString("linux"))
                val functions = caps.getJSONArray("tools")
                val methods = expected.values.toSet() + if (web) dev.mandel.layer.helm.web.WebTools.jsNames else emptyList()
                assertEquals(case, methods, List(functions.length()) { functions.getString(it) }.toSet())
                val tools = if (local) Tools.localOffered(off, child = access) else Tools.offered(off, child = access)
                assertEquals("js", tools.single().name)
                val doc = tools.single().description
                assertFalse("print(board.read({since:0}))" in doc)
                val guide = skills.childGuide(access, "subagent-worker", false)
                assertTrue(guide.length < 2000 && "## Coordinator" !in guide)
                assertFalse("swarm.spawn" in guide)
                if (!direct) assertTrue("only when expecting more work" in doc)
                for (js in methods) assertTrue("$case $js", (if (js == "scratch") "scratch." else "$js(") in doc)
                for (js in listOf("http", "linux", "agents.send", "board.post", "board.read", "board.wait",
                    "ui.open", "agents.spawn", "learn", "sleep")) assertEquals("$case $js", js in expected.values, "$js(" in doc)
                for (rule in listOf("QuickJS", "Bare expressions", "14,000", "keep", "Never evaluate", ".text"))
                    assertTrue("$case $rule", rule in doc)

                val guides = buildSet {
                    addAll(listOf("chat-history", "models", "subagent-worker"))
                    if (web) add("web")
                    if (ready) add("linux")
                }
                val system = Tools.childSystem("reader", access)
                assertTrue("at most ${AgentPolicy.MAX_TURNS} turns" in system.lowercase())
                assertFalse("Private model" in system || "private-guide" in system)
                val index = system.substringAfter("\nGuides:").trim()
                assertFalse("before guessing" in system)
                val names = index.split(", ")
                assertEquals(case, guides, names.toSet())
                for (name in stock.keys + guides + "private-guide") {
                    val body = skills.childGuide(access, name, false)
                    val info = skills.childGuide(access, name, true)
                    if (name in guides) {
                        assertEquals("$case $name", stock.getValue(name), body)
                        assertEquals("BUILT_IN", JSONObject(info).getString("source"))
                        assertFalse("Private model" in info)
                    } else {
                        assertEquals("error: there's no guide called $name", body)
                        val missing = JSONObject(info)
                        assertFalse(missing.getBoolean("exists"))
                        assertEquals(Skills.clean(name), missing.getString("name"))
                    }
                }
                val role = if (direct) "Private child" else "Swarm worker"
                assertTrue(skills.childGuide(access, "subagent-worker", false, role).startsWith("## $role"))
            }
    }

    @Test fun guideInfoAndSectionsRespectPrivateMemory() {
        fun info(privateMemory: Boolean) = org.json.JSONObject(skills.guide("web", privateMemory, true))
        val original = info(true).getString("revision")
        edit("web", "Personal\n## One\nFirst\n### Sub\nBody\n## Two\nLast")
        assertEquals("CUSTOMIZED", info(false).getString("source"))
        assertEquals("Personal", info(false).getString("about"))
        assertNotEquals(original, info(false).getString("revision"))
        assertEquals(original, info(true).getString("revision"))
        assertEquals("Original", info(true).getString("about"))
        assertEquals("## One\nFirst\n### Sub\nBody", skills.guide("web", false, false, "one"))
        assertTrue(skills.guide("web", true, false, "One").startsWith("error:"))
        create("mine", "Personal\nDocs\n- foo\n\nSheets\n- bar")
        assertEquals("Docs\n- foo", skills.guide("mine", false, false, "Docs"))
        assertFalse(JSONObject(skills.guide("mine", true, true)).getBoolean("exists"))
    }

    @Test fun canonicalNamesAndLimitsAreSharedAcrossMutations() {
        assertEquals("my-guide", create(" My  Guide! ", "  Purpose \nExample \n\n"))
        assertEquals("Purpose \nExample\n", skills.read("my-guide"))
        rejected { create("my guide") }
        rejected { create("Web!") }
        rejected { create("___") }
        rejected { create("a".repeat(49)) }
        rejected { create("x", "\t") }
        rejected { create("x", "a".repeat(12001)) }
        rejected { skills.learn("x", "😀".repeat(6001)) }
        rejected { skills.learn("x".repeat(49), "valid") }
        create("x".repeat(48), "😀".repeat(6000))
        assertEquals("a".repeat(199), Skills.first("a".repeat(199) + "😀"))
        assertEquals(200, Skills.first("a".repeat(198) + "😀").length)
    }

    @Test fun assetsStayReadableAndPrivateEvenWhenOverridden() {
        val old = skills.detail("web")!!
        assertEquals(SkillSource.BUILT_IN, old.source)
        rejected { skills.learn("web", "shadow") }
        rejected { skills.save("web", "new", "text", old.revision) }
        edit("web", "Personal")
        skills.learn("mine", "Secret")
        val item = skills.detail("web")!!
        assertEquals(SkillSource.CUSTOMIZED, item.source)
        assertEquals(old.text, item.original)
        assertEquals("Personal\n", item.text)
        assertEquals(1, skills.all().count { it.name == "web" })
        assertEquals("- web: Original", skills.index(setOf("linux"), privateMemory = true))
        assertEquals(old.text, skills.builtin("web"))
        assertNull(skills.builtin("mine"))
        assertTrue(skills.index().contains("Personal"))
        rejected { skills.remove("web", old.revision, true) }
        rejected { remove("web") }
        remove("web", true)
        assertEquals(old.text, open().read("web"))
        assertFalse(File(dir, "web.md").exists())
        rejected { remove("web", true) }
    }

    @Test fun agentMayReviseItsOwnWorkUntilOwnerEditsIt() {
        val before = skills.revision.value
        skills.learn("a", "one")
        assertTrue(skills.revision.value > before)
        val rev = skills.detail("a")!!.revision
        skills.learn("a", "two")
        rejected { skills.save("a", "a", "stale", rev) }
        rejected { skills.learn("A!", "collision") }
        edit("a", "mine")
        skills = open()
        rejected { skills.learn("a", "overwrite") }
        assertEquals("mine\n", skills.read("a"))
    }

    @Test fun renameAndBothPendingWritesSurviveInterruption() {
        create("old")
        create("taken")
        val rev = skills.detail("old")!!.revision
        rejected { skills.save("old", "taken", "changed", rev) }
        assertEquals("new", skills.save("old", "New", "changed", rev))
        File(dir, "old.md").writeText("interrupted")
        File(dir, "new.md").delete()
        skills = open()
        assertNull(skills.read("old"))
        assertEquals("changed\n", skills.read("new"))
        assertFalse(File(dir, "old.md").exists())
        assertEquals("changed\n", File(dir, "new.md").readText())
        val writes = skills.reconcile(emptyMap())
        assertNull(writes.getValue("old").text)
        assertEquals("changed\n", writes.getValue("new").text)
        rejected { skills.remove("old", rev, false) }
    }

    @Test fun recreateSupersedesPendingDeleteAndLegacyGoneAcrossRestart() {
        create("a")
        val old = skills.reconcile(emptyMap()).getValue("a")
        skills.sent("a", old)
        remove("a")
        time = 1
        create("a", "recreated")
        skills = open()
        skills.migrateDeletes(setOf("a", "b"))
        val writes = skills.reconcile(mapOf("a" to old))
        assertTrue(writes.getValue("a").at > old.at)
        assertEquals("recreated\n", writes.getValue("a").text)
        assertNull(writes.getValue("b").text)
        assertTrue(skills.conflicts().isEmpty())
    }

    @Test fun recreationBeatsTombstoneEvenWhenDeleteWasAlreadyInFlight() {
        create("a")
        remove("a")
        val deleting = skills.reconcile(emptyMap()).getValue("a")
        create("a", "again")
        assertFalse(skills.stillPending("a", deleting))
        skills.sent("a", deleting)
        val tomb = mapOf("a" to SkillVersion(null, 5000))
        val send = open().reconcile(tomb).getValue("a")
        assertEquals(5001, send.at)
        assertEquals("again\n", send.text)
        skills = open()
        skills.sent("a", send)
        assertTrue(skills.reconcile(mapOf("a" to send)).isEmpty())
    }

    @Test fun remoteDeletionThenOfflineRecreationUsesLogicalClock() {
        skills.reconcile(mapOf("a" to SkillVersion(null, 500)))
        skills = open()
        create("a", "recreated")
        assertEquals(501, skills.reconcile(emptyMap()).getValue("a").at)
    }

    @Test fun saveDuringNetworkWriteRemainsPending() {
        create("a")
        val first = skills.reconcile(emptyMap()).getValue("a")
        edit("a", "second")
        skills.sent("a", first)
        val retry = open().reconcile(mapOf("a" to first))
        assertEquals("second\n", retry.getValue("a").text)
    }

    @Test fun divergentEditRequiresAnExplicitChoiceAndRejectsStaleResolution() {
        val before = skills.revision.value
        skills.reconcile(mapOf("a" to SkillVersion("base\n", 10)))
        assertTrue(skills.revision.value > before)
        edit("a", "local")
        assertTrue(skills.reconcile(mapOf("a" to SkillVersion("other\n", 21))).isEmpty())
        skills = open()
        val stale = skills.conflicts().single()
        assertEquals("local\n", skills.read("a"))
        rejected { edit("a", "overwrite") }
        val newer = SkillVersion("newer\n", 22)
        assertTrue(skills.reconcile(mapOf("a" to newer)).isEmpty())
        rejected { skills.resolve(stale, true) }
        skills.resolve(skills.conflicts().single(), true)
        val send = skills.reconcile(mapOf("a" to newer)).getValue("a")
        assertTrue(send.at > newer.at)
        assertEquals("local\n", send.text)
        skills.sent("a", send)
        remove("a")
        skills.reconcile(mapOf("a" to SkillVersion("remote\n", 99)))
        skills.resolve(skills.conflicts().single(), false)
        assertEquals("remote\n", open().read("a"))
    }

    @Test fun recreatedLegacyFileWinsOverQueuedGoneAndRemoteTombstone() {
        File(dir, "old.md").apply { writeText("new content\n"); setLastModified(1000) }
        skills.migrateDeletes(setOf("old"))
        val writes = open().reconcile(mapOf("old" to SkillVersion(null, 2000)))
        assertEquals(SkillVersion("new content\n", 2001), writes.getValue("old"))
    }

    @Test fun legacyFileMustNotResurrectANewerRemoteDeletion() {
        File(dir, "old.md").apply { writeText("legacy\n"); setLastModified(1000) }
        val remote = mapOf("old" to SkillVersion(null, 2000))
        assertTrue(skills.reconcile(remote).isEmpty())
        assertNull(skills.read("old"))
        create("old", "restored")
        assertEquals(2001, skills.reconcile(remote).getValue("old").at)
    }

    @Test fun remoteOverrideAndResetInvalidateReaderButLeaveTheBundledIndexIntact() {
        val before = skills.revision.value
        skills.reconcile(mapOf("web" to SkillVersion("remote\n", 500)))
        val after = skills.revision.value
        assertTrue(after > before)
        assertEquals(SkillSource.CUSTOMIZED, skills.detail("web")!!.source)
        assertTrue(skills.index(privateMemory = true).contains("Original"))
        skills.reconcile(mapOf("web" to SkillVersion(null, 600)))
        assertTrue(skills.revision.value > after)
        assertEquals(SkillSource.BUILT_IN, open().detail("web")!!.source)
    }

    @Test fun syncReadsLegacyFilesChecksWireShapeAndRejectsUnsafeKeys() {
        File(dir, "old.md").writeText("legacy\n")
        val wire = skills.reconcile(emptyMap()).getValue("old").json()
        assertEquals(setOf("at", "text"), wire.keys().asSequence().toSet())
        skills.reconcile(mapOf("../x" to SkillVersion("bad", 40), "empty" to SkillVersion(" ", 40),
            "too-big" to SkillVersion("x".repeat(12001), 40)))
        assertNull(skills.read("x"))
        assertNull(skills.read("empty"))
        assertNull(skills.read("too-big"))
    }

    @Test fun ownerCanOptInToAllowHelmToUpdateLearnedSkill() {
        skills.save(null, "models", "Initial model guide", null, allowAgentUpdate = true)
        assertTrue(open().detail("models")!!.agentEditable)
        skills.learn("models", "Refreshed AA scores")
        assertEquals("Refreshed AA scores\n", open().read("models"))
        assertTrue(open().detail("models")!!.agentEditable)

        val rev = skills.detail("models")!!.revision
        skills.save("models", "models", "Locked again", rev, allowAgentUpdate = false)
        assertFalse(open().detail("models")!!.agentEditable)
        rejected { skills.learn("models", "cannot overwrite") }
        assertEquals("Locked again\n", open().read("models"))

        val builtRev = skills.detail("web")!!.revision
        skills.save("web", "web", "Custom built-in", builtRev, allowAgentUpdate = true)
        assertFalse(open().detail("web")!!.agentEditable)
        rejected { skills.learn("web", "cannot overwrite built-in") }
    }

    @Test fun editableBuiltInModelsGuideRequiresExpectedRevisionAndSyncsOwnerLock() {
        val dirA = Files.createTempDirectory("skills-a").toFile()
        val dirB = Files.createTempDirectory("skills-b").toFile()
        val bundled = mapOf("web" to "Web\n", "models" to "Choosing a model\n\nDefault advice.\n")
        var clockA = 100L
        var clockB = 200L
        val a = Skills(dirA, { bundled }) { ++clockA }
        val b = Skills(dirB, { bundled }) { ++clockB }
        try {
            // Fresh stock models built-in is agent-editable by default and toggleable.
            val stock = a.detail("models")!!
            assertEquals(SkillSource.BUILT_IN, stock.source)
            assertTrue(stock.agentEditable)
            assertTrue(stock.canToggleAgentEdit)
            assertFalse(a.detail("web")!!.canToggleAgentEdit)
            assertTrue(org.json.JSONObject(a.guide("models", privateMemory = false, info = true)).getBoolean("agentEditable"))

            // Agent learn() on editable built-in requires expectedRevision.
            rejected { a.learn("models", "Updated without revision") }
            rejected { a.learn("models", "Updated with stale revision", expectedRevision = "stale") }
            a.learn("models", "Updated by agent", expectedRevision = stock.revision)
            assertEquals(SkillSource.CUSTOMIZED, a.detail("models")!!.source)
            assertTrue(a.detail("models")!!.agentEditable)

            // Device B locks models WITHOUT changing text: stays BUILT_IN, agentEditable becomes false.
            val stockB = b.detail("models")!!
            b.save("models", "models", stockB.text, stockB.revision, allowAgentUpdate = false)
            val lockedB = b.detail("models")!!
            assertEquals(SkillSource.BUILT_IN, lockedB.source)
            assertFalse(lockedB.agentEditable)
            rejected { b.learn("models", "blocked", expectedRevision = lockedB.revision) }

            // Sync: device B publishes policy lock; device A reconciles policy BEFORE content.
            val pushedPolicies = b.reconcilePolicies(emptyMap())
            assertEquals(false, pushedPolicies["models"]?.allowAgentUpdate)
            b.sentPolicy("models", pushedPolicies.getValue("models"))

            a.reconcilePolicies(pushedPolicies)
            assertFalse(a.detail("models")!!.agentEditable)
            // Device A's offline agent edit must NOT be published over device B's lock!
            val pushedContentFromA = a.reconcile(emptyMap())
            assertFalse("models" in pushedContentFromA)
            assertTrue(a.conflicts().any { it.name == "models" })

            // Owner edits then resets on device B: reset restores stock text while PRESERVING the lock!
            val lockedRev = b.detail("models")!!.revision
            b.save("models", "models", "Owner custom text", lockedRev, allowAgentUpdate = false)
            assertEquals(SkillSource.CUSTOMIZED, b.detail("models")!!.source)
            b.remove("models", b.detail("models")!!.revision, reset = true)
            val afterReset = b.detail("models")!!
            assertEquals(SkillSource.BUILT_IN, afterReset.source)
            assertEquals("Choosing a model\n\nDefault advice.\n", afterReset.text)
            assertFalse(afterReset.agentEditable)
            rejected { b.learn("models", "still locked", expectedRevision = afterReset.revision) }
        } finally {
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }
}
