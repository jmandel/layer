package dev.mandel.layer.helm

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class BridgeTest {
    @Test fun linuxFileHelpersPreserveTextAndArgumentsForBothRoles() = runBlocking {
        for (kind in listOf(null, AgentKind.DIRECT, AgentKind.SWARM)) {
            val role = if (kind == null) TurnAuthority.Interactive else TurnAuthority.Child
            val js = JsSession({ AgentPolicy.prelude(role, kind) + File("src/main/assets/prelude.js").readText() }) { op, a ->
                check(a.getString("path") == "app.js")
                when (op) {
                    "linuxWrite" -> {
                        check(a.getString("text") == "é")
                        """{"path":"app.js","bytes":2}"""
                    }
                    "linuxRead" -> {
                        check(a.getInt("maxBytes") == 42)
                        org.json.JSONObject.quote("error: literal")
                    }
                    "linuxEdit" -> {
                        check(a.getString("oldText") == "é" && a.getString("newText") == "")
                        """{"path":"app.js","bytes":0}"""
                    }
                    else -> error(op)
                }
            }
            try {
                assertEquals("2 error: literal 0", js.run("""
                    print(linux.write("app.js","é").bytes, linux.read("app.js",{maxBytes:42}), linux.edit("app.js","é","").bytes)
                """, 5000) {})
            } finally { js.close() }
        }
    }

    @Test fun livePreviewsUseTheSameBridgeThroughShowAndLinux() = runBlocking {
        val calls = mutableListOf<String>()
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, args ->
            calls += op
            when (op) {
                "exposePort" -> args.toString()
                "ports" -> """[{"id":"p1"}]"""
                "closePort" -> (args.getString("id") == "p1").toString()
                else -> error(op)
            }
        }
        try {
            val result = js.run("""
                print(show("linux:http://127.0.0.1:8080/", {title:"Demo"}).title)
                print(show({port:9000, expiresIn:120}).expiresIn)
                print(linux.exposePort(3000).port)
                print(linux.closePort(linux.ports()[0].id))
            """, 5000) {}
            assertEquals("Demo\n120\n3000\ntrue", result)
            assertEquals(listOf("exposePort", "exposePort", "exposePort", "ports", "closePort"), calls)
        } finally { js.close() }
    }

    @Test fun tabsAreShownWithANoteAndHandedOverWithAReason() = runBlocking {
        val seen = mutableListOf<Pair<String, org.json.JSONObject>>()
        val bridge: suspend (String, org.json.JSONObject) -> String = { op, args ->
            seen += op to args
            """{"tab":"t"}"""
        }
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }, does = bridge)
        try {
            assertEquals("t 3 Say what the owner should do", js.run("""
                const t = {tab:"t", url:"https://example.org/", title:"Form"}
                const shown = show(t, {note:"Check the dates"}); show(t, "Look"); show(t, {title:"Old habit"}); show(t)
                let refused = 0, why
                for (const reason of [undefined, "", "  "]) try { web.handoff(t, reason) } catch (e) { refused++; why = e.message }
                web.handoff(t, " Sign in ")
                print(shown.tab, refused, why)
            """, 5000) {})
        } finally { js.close() }
        assertEquals(listOf("show", "show", "show", "show", "web"), seen.map { it.first })
        assertEquals(listOf("Check the dates", "Look", "Old habit", ""), seen.take(4).map { it.second.getString("note") })
        assertTrue(seen.take(4).all { it.second.getString("tab") == "t" && !it.second.has("url") && !it.second.has("title") })
        assertEquals("Sign in", seen.last().second.getString("reason"))

        seen.clear()
        val trial = JsSession({ "const _trialProgram = true;\n" + File("src/main/assets/prelude.js").readText() }, does = bridge)
        try {
            assertEquals("Browser tabs can't be shown in a trial", trial.run("""
                try { show({tab:"t"}, "Look") } catch (e) { print(e.message) }
            """, 5000) {})
        } finally { trial.close() }
        assertTrue(seen.isEmpty())
    }

    @Test fun showForwardsOnlyTheSelectedSourceAndPrintsWarnings() = runBlocking {
        val seen = mutableListOf<org.json.JSONObject>()
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, args ->
            assertEquals("show", op)
            seen += args
            """{"link":"helm:file/test","warnings":["external resource"]}"""
        }
        try {
            val result = js.run("""
                print(show("linux:a.xlsx", {title:"Book"}).link)
                show("/sdcard/Download/a.pdf", {name:"b.pdf", mime:"application/pdf"})
                show({name:"a.html", html:"<p>café</p>"})
            """, 5000) {}
            assertEquals("external resource\nhelm:file/test\nexternal resource\nexternal resource", result)
            assertEquals("linux:a.xlsx", seen[0].getString("path"))
            assertEquals("Book", seen[0].getString("title"))
            assertEquals("b.pdf", seen[1].getString("name"))
            assertEquals("application/pdf", seen[1].getString("mime"))
            assertEquals("<p>café</p>", seen[2].getString("html"))
            assertFalse(seen[2].has("path"))
        } finally { js.close() }
    }

    @Test fun chatNoticeValidatesBothArgumentsAndCapsText() = runBlocking {
        val notices = mutableListOf<Pair<String, String>>()
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, args ->
            check(op == "notify")
            notices += args.chatNotice()
            ""
        }
        try {
            val result = js.run("""
                let rejected = 0
                for (const bad of [" ", "", 1, null, {}, false, undefined]) {
                    try { notify(bad, "body") } catch (_) { rejected++ }
                    try { notify("title", bad) } catch (_) { rejected++ }
                }
                notify("a".repeat(121), "b".repeat(2001))
                print(rejected)
            """, 5000) {}
            assertEquals("14", result)
            assertEquals(listOf("a".repeat(120) to "b".repeat(2000)), notices)
        } finally { js.close() }
    }

    @Test fun rejectsLossyValuesBeforeCallingTheBridge() = runBlocking {
        val values = mutableMapOf<String, String>()
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, a ->
            check(op == "scratch")
            val key = a.getString("key")
            if (a.getString("action") == "put") values[key] = a.getString("json")
            values[key].orEmpty()
        }
        try {
            val result = js.run("""
                let count = 0, cycle = {}, got = false;
                cycle.self = cycle;
                for (const value of [()=>1, cycle, [1,,3], NaN, -Infinity, 2n, new Date(), [undefined],
                        {x:undefined}, {get x() {got = true}}, {toJSON(){return 1}}]) {
                    try { scratch.put("bad", value); } catch (_) { count++ }
                }
                scratch.put("good", {a:[true,null,1,"🙂"]});
                scratch.put("nil", null);
                print(count, got, scratch.get("missing") === undefined, scratch.get("nil") === null, scratch.get("good").a[3]);
            """.trimIndent(), 5000) {}
            assertEquals("11 false true true 🙂", result)
            assertFalse("bad" in values)
        } finally { js.close() }
    }

    @Test fun theBridgePreservesTextAndParsesOnlySavedResponses() = runBlocking {
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, a ->
            when (op) {
                "setText" -> if (a.getInt("ref") == 3 && a.getString("mode") == "selection") a.getString("text") else "bad"
                "paste" -> a.getString("html")
                "report" -> a.getString("mode")
                "http" -> if (a.has("saveTo")) """{"bytes":4}""" else "body"
                else -> error(op)
            }
        }
        try {
            assertEquals("•–’🙂 <b>x</b> body 4", js.run("""
                ui.report("summary");
                print(ui.setText({ref:3,at:[0,1,2,3]}, "•–’🙂", {mode:"selection",verify:"exact"}),
                    ui.paste({text:"x",html:"<b>x</b>"}), http("url"), http("url",{saveTo:"x"}).bytes)
            """.trimIndent(), 3000) {})
        } finally { js.close() }
    }

    @Test fun uiTypePrefersEditableControlsForRegexAndSupportsFocusedNullTarget() = runBlocking {
        val calls = mutableListOf<String>()
        val nodes = """[
            {"ref":1,"in":0,"at":[0,0,200,80],"name":"Search","can":true},
            {"ref":2,"in":0,"at":[0,80,400,160],"name":"Search songs","edit":true,"can":true}
        ]"""
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, a ->
            when (op) {
                "nodes" -> nodes
                "act" -> {
                    calls += "act:${a.getInt("ref")}:${a.getString("action")}:${a.getString("arg")}"
                    "ok"
                }
                "type" -> {
                    calls += "type:${a.getString("text")}:${a.getBoolean("enter")}"
                    "ok"
                }
                "setText" -> {
                    calls += "setText:${a.getInt("ref")}:${a.getString("text")}"
                    "verified"
                }
                else -> error(op)
            }
        }
        try {
            val out = js.run("""
                ui.type(/Search/i, "Meadow", true);
                ui.setText(/Search/i, "Meadow");
                ui.type(null, "Focused", true);
                print("done");
            """.trimIndent(), 5000) {}
            assertEquals("done", out)
            assertEquals(
                listOf("act:2:enter:Meadow", "setText:2:Meadow", "type:Focused:true"),
                calls,
            )
        } finally { js.close() }
    }

    @Test fun linuxFailureStopsTheProgramBeforeCopy() = runBlocking {
        assertEquals("ok", linuxResult("ok\n\u001e0", 5))
        assertTrue(linuxResult("partial", 5).startsWith("error: stopped after 5"))
        val calls = mutableListOf<String>()
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, a ->
            calls += op
            when (op) {
                "lookAt" -> {
                    assertEquals("linux:report.pdf", a.getString("path"))
                    assertEquals(2, a.getInt("page"))
                    ""
                }
                "linux" -> linuxResult("started\nTraceback\n\u001e7", 5)
                else -> ""
            }
        }
        try {
            val result = js.run("""look("linux:report.pdf", 2); linux("python3 draw.py"); copy("linux:out.png","/sdcard/Download/out.png")""", 5000) {}
            assertTrue(result, "exit 7" in result && "started" in result && "Traceback" in result)
            assertEquals(listOf("lookAt", "linux"), calls)
        } finally { js.close() }
    }

    @Test fun navigationOnlyExpandsAutoEvenIfTheModeChangesLater() {
        val screen = "[1] button Top\n" + "detail\n".repeat(200)
        for ((op, key, action) in listOf(Triple("open", "", ""), Triple("back", "", ""),
            Triple("key", "enter", ""), Triple("key", "back", ""), Triple("act", "", "enter"))) {
            val report = ScreenReport()
            report.action(op, key, action)
            fun shown(before: String) = report.receipt("ok", before, screen, before == screen, "", false)
            assertNull(shown(screen))
            report.mode("summary")
            for (before in listOf("", "old")) {
                val receipt = shown(before)!!
                assertTrue("button Top" in receipt && receipt.length < 810)
            }
            report.mode("none")
            assertEquals("ok", shown(""))
            assertEquals("ok", shown(screen))
            report.full = true
            assertNull(shown("old"))
        }
    }

    @Test fun proseIsQuietButConfirmationsErrorsAndPopupsStillShow() {
        val report = ScreenReport()
        val prose = "Prices vary depending on your purchase selection.\n[1] field holds \"Confirm purchase\"\n" +
            "[2] button View terms. Purchase conditions apply.\n" + "details\n".repeat(150)
        for (mode in listOf("summary", "none")) {
            report.mode(mode)
            fun receipt(extra: String = "", popup: String = "", failed: Boolean = false) =
                report.receipt("ok", "", prose + extra, false, popup, failed)
            assertNotNull(receipt())
            if (mode == "none") assertEquals("ok", receipt())
            for (prompt in listOf("[3] button Pay $12", "[4] button Confirm purchase", "[5] button Allow",
                "Are you sure?", "Allow Photos to access this device?", "Dialog: Confirm order")) {
                assertNull(prompt, receipt(prompt))
            }
            assertNull(receipt(popup = "Saved"))
            assertNull(receipt(failed = true))
        }
    }

    @Test fun onlyAutomaticFieldsAreClippedIncludingOnFailure() {
        val report = ScreenReport()
        val value = "x".repeat(199) + "🙂 quoted \"words\" " + "y".repeat(5300)
        val field = "[3] field id:viewport_view holds \"$value\" (focused)"
        val raw = report.output(field, "", field, false, "")
        assertEquals("$field\n\nYour screen now:\n$field", raw)
        for (mode in listOf("auto", "full", "summary", "none")) {
            report.mode(mode)
            val receipt = report.receipt(field, "", field, false, "", mode == "none")!!
            assertTrue(receipt.startsWith(field))
            val suffix = receipt.removePrefix(field)
            assertTrue(suffix.length < 400 && "xxx… (" + value.length + " chars; use ui.see() to read full)\" (focused)" in suffix)
            val popup = report.receipt("", "old", "$field\n[4] button Pay", false, "\nToast", false)!!
            assertTrue("Toast" in popup && "[4] button Pay" in popup && value !in popup)
        }
        report.mode("auto")
        assertNull(report.receipt("", "", field.replace(value, "x".repeat(300)), false, "", false))
    }

    @Test fun onlyAutomaticScreenSuffixesAreShortened() {
        val r = ScreenReport()
        val text = "[1] List\n[2] Item"
        fun receipt(before: String = text, now: String = text, popup: String = "", error: Boolean = false, still: Boolean = before == now) =
            r.receipt("printed", before, now, still, popup, error)
        assertEquals("printed\n\nYour screen reads the same as before.", receipt())
        assertNull(receipt(still = false))
        assertNull(receipt(before = ""))
        assertNull(receipt(popup = "Hi"))
        assertNull(receipt(error = true))
        assertNull(receipt("Confirm", "Confirm"))
        assertNull(receipt(now = "different"))
        r.mode("full"); assertNull(receipt())
        r.mode("summary")
        assertTrue(receipt(now = text + "\n" + "changed\n".repeat(100))!!.contains("changed"))
        // Words like "confirm" or "purchase" inside a long document field must not defeat summary mode.
        val docBody = "[1] button Done\n[2] field id:viewport_view holds \"" + "Party plan notes. Confirm cake pickup and purchase plates. ".repeat(10) + "\""
        val docChanged = docBody + "\n[3] button Saving…"
        assertTrue(receipt(before = docBody, now = docChanged)!!.startsWith("printed\n\nScreen changed."))
        // A real sensitive control label still forces the full receipt.
        val sensitive = receipt(before = docBody, now = "$docBody\n[3] button Delete row")!!
        assertTrue("Your screen now:" in sensitive && "[3] button Delete row" in sensitive && "chars; use ui.see()" in sensitive)
        r.full = true
        assertNull(receipt())
        assertTrue(runCatching { r.mode("never") }.isFailure)
    }

    @Test fun oversizedControlCardsClipHeadAndTailUnlessSensitiveOrFull() {
        val r = ScreenReport()
        val bigCard = "[12] button Borosilicate Glass Baking Dish 9x13 · " +
            "Oven safe details and specs ".repeat(25) +
            " · $29.99 · Frequently returned item (selected)"
        // Ordinary automatic receipt clips mega-cards even when no field is present, preserving head + tail.
        val clipped = r.receipt("ok", "old", bigCard, false, "", false)!!
        assertTrue(clipped.contains("Your screen now:"))
        assertTrue(clipped.contains("[12] button Borosilicate Glass Baking Dish"))
        assertTrue(clipped.contains("chars omitted; use ui.see() to read full"))
        assertTrue(clipped.contains("Frequently returned item (selected)"))
        assertTrue(clipped.length < bigCard.length)

        // Heading uses original unclipped text when picture changed but words matched.
        val sameWords = r.receipt("ok", bigCard, bigCard, false, "", false)!!
        assertTrue(sameWords.contains("The words are the same as before, but the picture changed."))

        // Oversized card with a literal ` holds "` in its text still clips as a control, not a field.
        val cardWithHolds = "[4] button Glass jar holds \"32 oz\" " + "details ".repeat(80) + " · $14.99"
        val clippedHolds = r.receipt("ok", "old", cardWithHolds, false, "", false)!!
        assertTrue(clippedHolds.contains("chars omitted; use ui.see() to read full"))
        assertTrue(clippedHolds.contains("$14.99"))

        // Explicit full mode, failures, and long confirmation buttons are never clipped.
        r.mode("full")
        assertNull(r.receipt("ok", "old", bigCard, false, "", false))
        r.mode("auto")
        assertNull(r.receipt("ok", "old", bigCard, false, "", true))
        val confirmCard = "[9] button Order summary " + "item detail ".repeat(50) + " · Place order"
        assertNull(r.receipt("ok", "old", confirmCard, false, "", false))
        val confirmWithHolds = "[9] button Glass jar holds \"32 oz\" " + "item detail ".repeat(50) + " · Place order"
        assertNull(r.receipt("ok", "old", confirmWithHolds, false, "", false))
        // Long single-segment consent checkboxes and confirmation buttons must never be clipped.
        val longConsentCheck = "[3] off I confirm that my baggage contains none of the following: " +
            "spare lithium batteries, flammable liquids, aerosols, ".repeat(15)
        assertNull(r.receipt("ok", "old", longConsentCheck, false, "", false))
        val longConfirmButton = "[7] button Confirm purchase and accept terms: " +
            "recurring renewal details and cancellation policy ".repeat(15)
        assertNull(r.receipt("ok", "old", longConfirmButton, false, "", false))
    }

    @Test
    fun rawCallsRespectCoordinatorAuthority() = runBlocking {
        for (role in TurnAuthority.entries) {
            for (action in listOf("list", "get", "add", "workspace", "runNow", "pause", "remove", "resume")) {
                val allowed = role.manageAutomation || role.coordinator && action in setOf("list", "get")
                assertEquals(allowed, runCatching { checkScheduling(action, role) }.isSuccess)
            }
        }
        val role = TurnAuthority.Resumption
        val js = JsSession({ AgentPolicy.prelude(role, null) + File("src/main/assets/prelude.js").readText() }) { op, args ->
            if (op == "schedule") checkScheduling(args.getString("action"), role)
            "{}"
        }
        try {
            assertEquals("function function function undefined undefined undefined function",
                js.run("print(typeof swarm.spawn, typeof board.post, typeof board.read, typeof board.wait, typeof schedule.add, typeof schedule.workspace, typeof watch)", 3000) {})
            for (action in listOf("add","workspace","remove")) {
                js.run("""_op("schedule",{action:"$action"})""", 3000) {}
                assertTrue(js.failed)
            }
        } finally { js.close() }
    }

    @Test
    fun publicGetRejectsNonPublicAddressesAndDisabledWeb() {
        for (address in
            listOf("127.0.0.1", "192.168.1.1", "10.2.3.4", "169.254.169.254", "100.64.0.1", "::1", "fe80::1", "fc00::a")) assertFalse(
            WatchProbe.publicAddress(java.net.InetAddress.getByName(address)))
        for (lanOrTailscale in listOf("192.168.1.1", "10.2.3.4", "172.16.0.5", "100.64.0.1")) assertTrue(
            WatchProbe.allowedAddress(java.net.InetAddress.getByName(lanOrTailscale)))
        for (blocked in listOf("127.0.0.1", "169.254.169.254", "::1", "fe80::1")) assertFalse(
            WatchProbe.allowedAddress(java.net.InetAddress.getByName(blocked)))
        for (url in listOf("http://example.org", "https://user@example.org"))
            assertTrue(runCatching { WatchRuntime.publicHost(url) }.isFailure)
    }
}
