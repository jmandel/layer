package dev.mandel.layer.helm

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ToolLogPresentationTest {
    private fun run(
        about: String,
        code: String,
        output: String = "",
        state: ToolRun.State = ToolRun.State.DONE,
        pictures: List<String> = emptyList(),
    ) = ToolRun(
        callId = "c1",
        name = "js",
        args = JSONObject().put("about", about).put("code", code).toString(),
        output = output,
        state = state,
        pictures = pictures,
    )

    @Test fun classifiesAllPrimaryToolIconsWithBookkeepingPrecedence() {
        assertEquals(ToolIcon.CALL, ToolLogPresentation.classify("scratch.put('plan',[]); call.dial({displayLabel:'Mom'})"))
        assertEquals(ToolIcon.MAP, ToolLogPresentation.classify("ui.open('google.navigation:q=Hilldale')"))
        assertEquals(ToolIcon.MAP, ToolLogPresentation.classify("sh('dumpsys location | grep last')"))
        assertEquals(ToolIcon.WATCH, ToolLogPresentation.classify("watch({purpose:'Order', on:{notification:{app:'com.instacart.client'}}})"))
        assertEquals(ToolIcon.SCHEDULE, ToolLogPresentation.classify("schedule.add({name:'Daily check'})"))
        assertEquals(ToolIcon.AGENTS, ToolLogPresentation.classify("agents.spawn({name:'fox', task:'check'})"))
        assertEquals(ToolIcon.NOTIFY, ToolLogPresentation.classify("sh('date'); notifications.recent('com.instacart.client', 5)"))
        assertEquals(ToolIcon.SEARCH, ToolLogPresentation.classify("web.search('Metcalfe origin bread')"))
        assertEquals(ToolIcon.WEB, ToolLogPresentation.classify("web.open('https://example.org/menu')"))
        assertEquals(ToolIcon.WEB, ToolLogPresentation.classify("http('https://example.org/data.json')"))
        assertEquals(ToolIcon.LOOK, ToolLogPresentation.classify("ui.look()"))
        assertEquals(ToolIcon.APP, ToolLogPresentation.classify("ui.open('Spotify')"))
        assertEquals(ToolIcon.LINUX, ToolLogPresentation.classify("linux('pdftotext menu.pdf -')"))
        assertEquals(ToolIcon.DATA, ToolLogPresentation.classify("db('select * from chats')"))
        assertEquals(ToolIcon.DATA, ToolLogPresentation.classify("sh('content query --uri content://sms')"))
        assertEquals(ToolIcon.GUIDE, ToolLogPresentation.classify("guide('location-and-maps')"))
        assertEquals(ToolIcon.FILE, ToolLogPresentation.classify("read('/sdcard/Download/notes.txt')"))
        assertEquals(ToolIcon.PLAN, ToolLogPresentation.classify("scratch.put('plan', [{text:'Step 1'}])"))
        assertEquals(ToolIcon.SHELL, ToolLogPresentation.classify("sh('date')"))
        // keep.* helper calls classify by output shape instead of mistaking keep for Google Keep.
        assertEquals(ToolIcon.APP, ToolLogPresentation.classify("keep.search('strawberries')", "Your screen now:\n[1] button Add"))
        assertEquals(ToolIcon.WEB, ToolLogPresentation.classify("keep.fetch()", "https://example.org/page"))
    }

    @Test fun extractsConcreteActionAndOutcomeAndDeduplicatesAgainstAbout() {
        // Search query + result count (redundant host hilldale.com dropped because title/query already name Hilldale)
        val search = ToolLogPresentation.present(run(
            about = "Looking for Sweetgreen on Hilldale site",
            code = """web.search("site:hilldale.com sweetgreen", {count: 5})""",
            output = """[{"url":"https://hilldale.com/tenants/sweetgreen/"},{"url":"https://hilldale.com/dining/"}]""",
        ))
        assertEquals(ToolIcon.SEARCH, search.icon)
        assertEquals("""Search "site:hilldale.com sweetgreen" · 2 results""", search.note)

        // Redundant "Open Spotify" suppressed when about already says "Opening Spotify"
        val openRedundant = ToolLogPresentation.present(run(
            about = "Opening Spotify",
            code = """ui.open("Spotify")""",
            output = "[1] button Home\n[2] button Search",
        ))
        assertEquals(ToolIcon.APP, openRedundant.icon)
        assertNull(openRedundant.note)

        // Soft caught error inside DONE notifications check
        val softErr = ToolLogPresentation.present(run(
            about = "Check for shopper questions",
            code = """notifications.recent('com.instacart.client', 5); try{ui.open('Instacart')}catch(e){print(e)}""",
            output = """1 [["5 of 15 items shopped"]] Error: the owner is using that app right now""",
        ))
        assertEquals(ToolIcon.NOTIFY, softErr.icon)
        assertEquals("Instacart alerts · App in use by you", softErr.note)

        // Wrong store URL + empty result surfaced clearly
        val wrongStore = ToolLogPresentation.present(run(
            about = "Reading Hilldale search results",
            code = """web.eval(t, "location.href + document.body.innerText")""",
            output = "https://www.shopmetcalfes.com/online/metcalfeswauwatosa/search?q=Origin\nSorry, we couldn't find any products",
        ))
        assertEquals(ToolIcon.WEB, wrongStore.icon)
        assertEquals("shopmetcalfes.com/online/metcalfeswauwatosa · No results", wrongStore.note)

        // Numeric tap suppressed unless outcome is meaningful (popup!)
        val bareNumericTap = ToolLogPresentation.present(run(
            about = "Add five-pound bag of flour",
            code = "ui.tap(46)",
            output = "Your screen now:\n[1] list\n[2] button Cart",
        ))
        assertNull(bareNumericTap.note)

        val popupNumericTap = ToolLogPresentation.present(run(
            about = "Cancel existing UberXL",
            code = "ui.tap(8)",
            output = "A message popped up: Your trip has been cancelled\nYour screen now:\n[1] button Home",
        ))
        assertEquals("\"Your trip has been cancelled\"", popupNumericTap.note)

        // Internal regex keep.* helper never leaks regex syntax
        val keepRegex = ToolLogPresentation.present(run(
            about = "Verify two salads before adding",
            code = """keep.lines("ADD TO ORDER|Quantity")""",
            output = "[1] button Add",
        ))
        assertNull(keepRegex.note)

        // Human verb keep.* helper with plain string surfaces cleanly
        val keepSearch = ToolLogPresentation.present(run(
            about = "Check organic strawberries price",
            code = """keep.search("organic strawberries")""",
            output = """[1] list Results for "organic strawberries"""",
        ))
        assertNull(keepSearch.note) // Both tokens already covered by about -> clean dedupe!

        // Negated outcome ("No results") is NEVER deduplicated even when topic words match about
        val keepNoResults = ToolLogPresentation.present(run(
            about = "Check organic strawberries price",
            code = """keep.search("organic strawberries")""",
            output = """No results for "organic strawberries"""",
        ))
        assertEquals("""No results for "organic strawberries"""", keepNoResults.note)

        // Outcome subsuming action drops the duplicated action (no repeated song name)
        val playingSubsumesType = ToolLogPresentation.present(run(
            about = "Searching for a children's song in Spotify",
            code = """ui.type("Search", "Over in the Meadow")""",
            output = "Your screen now:\nPlaying · Over in the Meadow — Raffi",
        ))
        assertEquals("Playing: Over in the Meadow — Raffi", playingSubsumesType.note)

        // Generic action ("Call status") yields to concrete outcome
        val callEnded = ToolLogPresentation.present(run(
            about = "Checking how the diner call went",
            code = """call.status("call_4")""",
            output = """{"state":"ENDED","duration":48,"end":"remote hung up"}""",
        ))
        assertEquals("Ended · 48s · remote hung up", callEnded.note)

        // Android content query counts rows rather than leaking raw SMS body text
        val smsQuery = ToolLogPresentation.present(run(
            about = "Searching recent texts for delivery link",
            code = """sh("content query --uri content://sms/inbox --projection body")""",
            output = "Row: 0 body=Your order is on the way",
        ))
        assertEquals(ToolIcon.DATA, smsQuery.icon)
        assertEquals("Query SMS · 1 row", smsQuery.note)

        // Never scrape CDN/asset URLs from raw HTML/JSON bodies when web.open/http already named URLs
        val cdnLeakGuard = ToolLogPresentation.present(run(
            about = "Verifying Origin Breads at Metcalfe's",
            code = """var t=web.open("https://www.originbreads.com/"); var h=http("https://www.shopmetcalfes.com/online/metcalfeswesttowne"); print(JSON.stringify({shop: h}));""",
            output = """{"shop":"<img src=\"https://d13jicmd7uan86.cloudfront.net/logo.png\" />"}""",
        ))
        assertEquals(ToolIcon.WEB, cdnLeakGuard.icon)
        assertEquals("Open originbreads.com (+1)", cdnLeakGuard.note)

        // Space-insensitive host dedupe drops redundant bare host ("originbreads.com" vs "Origin Breads")
        val hostSpaceDedupe = ToolLogPresentation.present(run(
            about = "Checking Origin Breads stockist list for Metcalfe's",
            code = """var tabs=web.tabs(); print(JSON.stringify(tabs));""",
            output = """[{"tab":"t1","url":"https://www.originbreads.com/","title":"ORiGIN Breads"}]""",
        ))
        assertEquals(ToolIcon.WEB, hostSpaceDedupe.icon)
        assertNull(hostSpaceDedupe.note)

        // Non-matching domain acronym is still kept ("New York Times" != "nytimes")
        assertFalse(ToolLogPresentation.isHostRedundant("Opening New York Times", "nytimes.com"))
        assertTrue(ToolLogPresentation.isHostRedundant("Reading Origin Breads' store finder", "originbreads.com"))

        // Mixed layer.search + web.search parses web.search's results array instead of counting old-chat URLs
        val mixedSearch = ToolLogPresentation.present(run(
            about = "Searching for Metcalf and origin bread",
            code = """layer.search("Metcalf"); web.search("Metcalf origin bread", {count: 8});""",
            output = """{"ok":true,"items":[{"url":"https://oldchat.example/1"},{"url":"https://oldchat.example/2"}]}

{"provider":"brave","kind":"web","results":[{"url":"https://www.originbreads.com/"},{"url":"https://www.shopmetcalfes.com/"}]}""",
        ))
        assertEquals(ToolIcon.SEARCH, mixedSearch.icon)
        assertEquals("2 results · originbreads.com", mixedSearch.note)

        // When host is already in title, per-part dedupe keeps result count ("2 results")
        val hostPartDedupe = ToolLogPresentation.present(run(
            about = "Searching Origin Breads store list",
            code = """web.search("Origin Breads stores")""",
            output = """{"provider":"brave","kind":"web","results":[{"url":"https://www.originbreads.com/a"},{"url":"https://www.originbreads.com/b"}]}""",
        ))
        assertEquals("""Search "Origin Breads stores" · 2 results""", hostPartDedupe.note)
    }

    @Test fun cleansFailuresAndRedactsSecretsAndPii() {
        val fail = ToolLogPresentation.present(run(
            about = "Typing song search in Spotify",
            code = """ui.type(/field/, "Over in the Meadow")""",
            output = "error: Error: not on the screen after 6 s: /field/\nat <anonymous> (main.js:843:118)",
            state = ToolRun.State.FAILED,
        ))
        assertEquals("not on the screen after 6 s: /field/", fail.note)

        val linuxFail = ToolLogPresentation.present(run(
            about = "Convert PDF",
            code = "linux('pdftotext missing.pdf -')",
            output = "error: Linux command failed (exit 1)\nI/O Error: Couldn't open file 'missing.pdf'\nat anonymous (<input>:1:1)",
            state = ToolRun.State.FAILED,
        ))
        assertEquals("I/O Error: Couldn't open file 'missing.pdf'", linuxFail.note)

        // Never leak passwords (even opaque ones typed into a Password field), tokens, raw coordinates, or phone numbers
        val secretType = ToolLogPresentation.present(run(
            about = "Enter credentials",
            code = """ui.type("Password", "Tr0ub4dor&3")""",
            output = "ok",
        ))
        assertNull(secretType.note)

        val emailSanitized = ToolLogPresentation.sanitize("Sent to alice@example.com at 608-555-1234", 80)
        assertEquals("Sent to •••@••• at •••-••••", emailSanitized)

        val coordsSuppressed = ToolLogPresentation.sanitize("Fix at 43.0731, -89.4012", 80)
        assertNull(coordsSuppressed)
    }
}
