package dev.mandel.layer.helm

import dev.mandel.layer.helm.web.WebTools
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WebContractTest {
    @Test fun javascriptBridge() = runBlocking {
        val calls = mutableListOf<JSONObject>()
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, args ->
            check(op == "web")
            calls += args
            when (args.getString("action")) {
                "open" -> if (args.has("urls")) """[{"tab":"a"},{"tab":"b"}]""" else """{"tab":"t"}"""
                "look" -> ""
                "see" -> JSONObject.quote("error: literal")
                "eval" -> if (args.getBoolean("isFunction")) "42" else "null"
                else -> "true"
            }
        }
        try {
            val printed = js.run("""
                const t = web.open("https://t.test", {ephemeral:true});
                const [a,b] = web.open(["https://a.test", "https://b.test"]);
                web.tabs(); web.goto(a, "back");
                print(Object.isFrozen(web), web.see(t, {around:/term/i, maxChars:500}));
                web.find(b.tab, /buy/i); web.wait(b, /price/);
                web.click(t, "@1"); web.type(t, "@2", 123, {enter:true});
                web.key(t, "Tab"); web.scroll(t, 50);
                print(web.eval(t.tab, "null") === null, web.eval(t, x => x.n + 1, {n:41}));
                web.click(t, /Specs/i); web.click(t, {name:/Specs/i});
                web.find(t, {name:/Price/i}); web.see(t, {within:/Specs/i, nested:[/A/]});
                web.cdp(t, "Network.enable", {maxTotalBufferSize: 1024});
                web.cdpEvents(t, {methods:["Network.responseReceived"], match:/api/i, seconds:2});
                web.look(b); web.handoff(t, "Sign in"); print(web.close(a.tab));
            """, 5000) {}
            assertEquals("true error: literal\ntrue 42\ntrue", printed)
            assertEquals(WebTools.jsNames, calls.map { "web." + it.getString("action") }.distinct())
            assertEquals("https://t.test", calls[0].getString("url"))
            assertTrue(calls[0].getBoolean("ephemeral"))
            assertEquals("https://b.test", calls[1].getJSONArray("urls").getString(1))
            assertEquals("back", calls[3].getString("url"))
            assertEquals("t", calls[4].getString("tab"))
            assertEquals("/term/i", calls[4].getString("around"))
            assertEquals(500, calls[4].getInt("maxChars"))
            assertEquals("b", calls[5].getString("tab"))
            assertEquals("/buy/i", calls[5].getString("query"))
            assertEquals("/price/", calls[6].getString("query"))
            assertEquals(10, calls[6].getInt("seconds"))
            assertEquals("123", calls[8].getString("text"))
            assertFalse(calls[11].getBoolean("isFunction"))
            assertEquals("null", calls[11].getString("expression"))
            assertTrue(calls[12].getBoolean("isFunction"))
            assertTrue("x.n" in calls[12].getString("expression"))
            assertEquals(41, calls[12].getJSONObject("arg").getInt("n"))
            assertEquals("/Specs/i", calls[13].getString("target"))
            assertEquals("/Specs/i", calls[14].getJSONObject("target").getString("name"))
            assertEquals("/Price/i", calls[15].getJSONObject("query").getString("name"))
            assertEquals("/Specs/i", calls[16].getString("within"))
            assertEquals("/A/", calls[16].getJSONArray("nested").getString(0))
            assertEquals("Network.enable", calls[17].getString("method"))
            assertEquals("/api/i", calls[18].getString("match"))
            assertEquals("Sign in", calls[20].getString("reason"))
            assertEquals("a", calls.last().getString("tab"))
        } finally { js.close() }
    }

    @Test fun routesAndMethodsRespectAuthorityAndAvailability() {
        assertFalse(Tools.Group.WEB.needsLayer)
        assertEquals(setOf("http", "web", "webSearch"), Tools.Group.WEB.calls)
        for (role in TurnAuthority.entries) for (mask in 0..7) {
            val off = if (mask and 1 == 0) emptySet() else setOf(Tools.Group.WEB)
            val privateData = mask and 2 != 0
            val supported = mask and 4 == 0
            val http = off.isEmpty() && !privateData
            val enabled = http && supported && (role.coordinator || role == TurnAuthority.Child)
            val child = if (role == TurnAuthority.Child)
                AgentPolicy.ChildAccess(AgentKind.DIRECT, off, emptySet(), Linux.State.NONE, supported) else null
            if (child != null) {
                assertEquals(supported && child.web, child.permits("web"))
                assertEquals(child.permits("web"), child.jsNames.containsAll(WebTools.jsNames))
            }
            val tools = Tools.capabilities(off, true, Linux.State.NONE, authority = role, child = child,
                privateData = privateData, browser = supported).getJSONArray("tools")
            val names = List(tools.length()) { tools.getString(it) }
            assertEquals(http, "http" in names)
            assertEquals(if (enabled) WebTools.jsNames else emptyList<String>(), names.filter { it.startsWith("web.") })
            for (defs in listOf(
                Tools.offered(off, role, child = child, privateData = privateData, browser = supported),
                Tools.localOffered(off, role, child = child, privateData = privateData, browser = supported)
            )) {
                val doc = defs.single().description
                assertEquals(http, "http(" in doc)
                for (method in WebTools.jsNames) assertEquals("$role $mask $method", enabled, "$method(" in doc)
                val persistent = role == TurnAuthority.Interactive || role == TurnAuthority.Resumption
                assertEquals(enabled && !persistent, "Isolated signed-out browser (no owner sessions)." in doc)
                assertEquals(enabled && persistent, "Persistent signed-in browser" in doc)
                if (enabled && "ui.open" in doc) assertTrue(doc.indexOf("web.open") < doc.indexOf("ui.open"))
            }
            val missing = if (child != null) setOf(Tools.Group.PHONE, Tools.Group.LINUX) else emptySet()
            for (system in listOf(
                Tools.system("", emptyList(), "", off = off, missing = missing, privateData = privateData, browser = enabled),
                Tools.localSystem("", emptyList(), "", off = off, missing = missing, privateData = privateData, browser = enabled)
            )) {
                assertEquals(enabled, "web.*" in system)
                assertEquals(http, "Use http" in system)
                assertEquals(child == null && !privateData, "Canary" in system)
                assertEquals(child == null && !privateData, "Use linux" in system)
            }
        }
    }

    @Test fun guideCoversEveryMethod() {
        val guide = File("src/main/assets/skills/web.md")
        assertTrue(guide.length() > 0L)
        val text = guide.readText()
        for (name in WebTools.jsNames) assertTrue(name, "$name(" in text)
    }

    @Test fun detectChallengesWithoutCorruptingApiResponses() {
        val json = """{"vendor":"Cloudflare"}"""
        val html = "<html>Verify you are human"
        for (code in listOf(200, 202)) {
            assertEquals(json, httpResult(code, "application/json", json, true))
            assertEquals(html, httpResult(code, "text/html", html, true))
        }
        for (code in listOf(403, 503)) {
            assertTrue(httpResult(code, null, "", true).contains("try web.open(url)"))
            assertFalse(httpResult(code, null, "", false).contains("Hint"))
        }
    }
}
