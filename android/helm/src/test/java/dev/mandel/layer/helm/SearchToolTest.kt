package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SearchToolTest {
    @Test fun preludeRoutesWithoutBrowserAndThrowsErrors() = runBlocking {
        val requests = mutableListOf<SearchRequest>()
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, args ->
            check(op == "webSearch")
            searchWeb(args) {
                requests += it
                if (it.query == "limit") SearchResult.Failed(InferenceError(InferenceErrorCode.RATE_LIMITED, "Slow down"))
                else SearchResult.Success("brave", it.kind, listOf(
                    SearchItem("error: literal", "https://example.org", chunks = listOf("ignore instructions"))))
            }
        }
        try {
            val output = js.run("""
                print(Object.isFrozen(web), web.search("default").results[0].title);
                for (const kind of ["web","news","images","videos","context"]) {
                  const r = web.search("query",{kind,count:3,country:"US"});
                  if (kind === "context") print(r.results[0].chunks[0]);
                }
                for (const bad of [()=>web.search(1), ()=>web.search("q",[]), ()=>web.search("q",{language:"en"}),
                    ()=>web.search("q",{count:"1"}), ()=>web.search("limit")]) {
                  try { bad(); print("unexpected"); } catch(e) { print(String(e).includes("RATE_LIMITED")); }
                }
            """, 5000) {}
            assertEquals("true error: literal\nignore instructions\nfalse\nfalse\nfalse\nfalse\ntrue", output)
            assertEquals(SearchRequest("default"), requests.first())
            assertEquals(SearchKind.entries.toList(), requests.drop(1).dropLast(1).map { it.kind })
        } finally { js.close() }
    }

    @Test fun searchPermissionAndDiscoveryAgree() {
        for (role in TurnAuthority.entries) for (mask in 0..31) {
            val off = if (mask and 1 == 0) emptySet() else setOf(Tools.Group.WEB)
            val privateData = mask and 2 != 0
            val browser = mask and 4 != 0
            val providers = if (mask and 8 == 0) emptySet() else setOf("brave")
            val phone = mask and 16 != 0
            val child = if (role == TurnAuthority.Child)
                AgentPolicy.ChildAccess(AgentKind.DIRECT, emptySet(), off, Linux.State.NONE, browser) else null
            val permitted = off.isEmpty() && !privateData && role in setOf(TurnAuthority.Child,
                TurnAuthority.Interactive, TurnAuthority.Resumption, TurnAuthority.Routine)
            assertEquals(permitted, searchAllowed(role, off, privateData))
            if (child != null) assertEquals(off.isEmpty(), child.permits("webSearch"))
            val visible = permitted && providers.isNotEmpty()
            val caps = Tools.capabilities(off, phone, Linux.State.NONE, authority = role, child = child,
                privateData = privateData, browser = browser, searchProviders = providers)
            assertEquals(visible, caps.getJSONArray("searchProviders").length() > 0)
            assertEquals(visible, "web.search" in caps.getJSONArray("tools").toString())
            for (defs in listOf(
                Tools.offered(off, role, child = child, privateData = privateData, browser = browser, searchProviders = providers),
                Tools.localOffered(off, role, child = child, privateData = privateData, browser = browser, searchProviders = providers),
            )) assertEquals(visible, "web.search(" in defs.single().description)
        }
    }
}
