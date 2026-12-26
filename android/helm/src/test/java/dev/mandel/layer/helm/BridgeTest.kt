package dev.mandel.layer.helm

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class BridgeTest {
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
        assertNull(receipt(before = docBody, now = "$docBody\n[3] button Delete row"))
        r.full = true
        assertNull(receipt())
        assertTrue(runCatching { r.mode("never") }.isFailure)
    }

    @Test
    fun probeHasNoDispatcherAndFifthHopCanOnlyReadOrCancel() {
        for (action in listOf("wait", "watch", "waitForNotification", "list", "get", "cancelWait")) {
            assertTrue(runCatching { checkScheduling(action, null, false, probe = true) }.isFailure)
            assertTrue(runCatching { checkScheduling(action, null, true) }.isFailure)
            assertEquals(
                action in listOf("list", "get", "cancelWait"), runCatching { checkScheduling(action, waitSpec("a", 5), false) }.isSuccess)
        }
    }

    @Test
    fun waitCallsForwardTheSelectorAndCheckOnly() = runBlocking {
        val actions = mutableListOf<String>()
        val js =
            JsSession({ File("src/main/assets/prelude.js").readText() }) { op, args ->
                assertEquals("schedule", op)
                actions += args.getString("action")
                "{}"
            }
        try {
            js.run("""schedule.watch({check:"return false"});schedule.waitForNotification({app:"com.shop"})""", 2000) {}
            assertEquals(listOf("watch", "waitForNotification"), actions)
        } finally {
            js.close()
        }
    }

    @Test
    fun publicGetRejectsNonPublicAddressesAndDisabledWeb() {
        for (address in
            listOf("127.0.0.1", "192.168.1.1", "10.2.3.4", "169.254.169.254", "100.64.0.1", "::1", "fe80::1", "fc00::a")) assertFalse(
            WatchProbe.publicAddress(java.net.InetAddress.getByName(address)))
        val args =
            org.json.JSONObject("""{"url":"https://example.org","everySeconds":60,"until":80000,"prompt":"go","check":"return false"}""")
        assertTrue(runCatching { JobSpec.wait("chat", args, ModelChoice(), setOf(Tools.Group.WEB), 1, 100, null, "watch") }.isFailure)
        for (url in listOf("http://example.org", "https://user@example.org", "https://example.org/#x")) assertTrue(
            runCatching { JobSpec.wait("chat", args.put("url", url), ModelChoice(), emptySet(), 1, 100, null, "watch") }.isFailure)
    }
}
