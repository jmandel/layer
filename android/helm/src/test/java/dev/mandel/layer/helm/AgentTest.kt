package dev.mandel.layer.helm

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentTest {
    @Test fun onlyInteractiveAndResumingChatsAdvertiseTheChecklist() {
        for (authority in TurnAuthority.entries) {
            val expected = authority == TurnAuthority.Interactive || authority == TurnAuthority.Resumption
            val cloud = Tools.offered(emptySet(), authority).single().description
            val local = Tools.localOffered(emptySet(), authority).single().description
            assertEquals(authority.name, expected, """scratch.put("plan", [{text, done?}])""" in cloud)
            assertEquals(authority.name, expected, """scratch.put("plan",[{text,done?}])""" in local)
            assertEquals(expected, """scratch.remove("plan")""" in cloud)
        }
    }

    @Test fun onlyDefaultHttpLinksUseTheBrowsableCanaryRoute() {
        val url = "https://example.org/path?q=one&v=2"
        val browser = listOf("-p", "com.chrome.canary", "-c", "android.intent.category.BROWSABLE")
        assertEquals(browser, defaultBrowserArgs(url, null, ""))
        assertEquals(browser, defaultBrowserArgs("http://example.org", null, ""))
        assertEquals(emptyList<String>(), defaultBrowserArgs(url, "app/Activity", ""))
        assertEquals(emptyList<String>(), defaultBrowserArgs(url, null, "android.intent.action.SEND"))
        assertEquals(emptyList<String>(), defaultBrowserArgs("geo:0,0", null, ""))
    }

    @Test fun defaultMapAndNavigationLinksRouteToMapsUnlessOverridden() {
        val maps = listOf("-p", "com.google.android.apps.maps")
        assertEquals(maps, defaultMapsArgs("geo:0,0?q=Metcalfe%27s", null, ""))
        assertEquals(maps, defaultMapsArgs("google.navigation:q=726+N+Midvale+Blvd", null, ""))
        assertEquals(emptyList<String>(), defaultMapsArgs("geo:0,0?q=test", "com.uber/.Main", ""))
        assertEquals(emptyList<String>(), defaultMapsArgs("geo:0,0?q=test", null, "android.intent.action.SEND"))
        assertEquals(emptyList<String>(), defaultMapsArgs("https://maps.google.com/", null, ""))
    }

    @Test fun questionsDependOnWindowIndependentOfAccount() {
        for (account in listOf(ModelChoice.ON_PHONE, "cloud", null)) {
            val model = ModelChoice("model", account, if (account == null) null else "test")
            for (size in listOf(null, -1, 0, 4096, 16384, 31999, 32000, 128000)) {
                val limits = if (size == null) emptyMap() else mapOf((model.accountId to model.modelId) to size)
                val expected = if (size != null && size > 0) size >= 32000 else !model.onPhone
                assertEquals("$account $size", expected, hasContextForQuestions(model, limits))
            }
        }
    }

    @Test fun localPromptStaysCompactAndEnforcesSingleJsTool() {
        val sys = Tools.localSystem(
            guideNames = "alarms-and-timers, battery, calendar-and-people, chat-history, files-and-photos, notifications, scheduled-jobs, settings, using-apps, watches, web",
            notes = emptyList(),
            device = "Pixel 11 Pro Fold, Android 16",
        )
        val tools = Tools.localOffered(emptySet())
        assertEquals(1, tools.size)
        assertEquals("js", tools.single().name)
        assert(sys.contains("ONLY tool is js"))
        assert(sys.contains("never call them as top-level tools"))
        for (toolsForModel in listOf(tools, Tools.offered(emptySet()))) {
            val guide = toolsForModel.single().description
            assert("board.post(text, {to})" in guide && "never scanned for mentions" in guide)
            assert("Live agents coordinate workers" in guide)
            assert("notify(title,body)" in guide)
            assert("THIS_CHAT" in guide && "NEW_CHAT" in guide && "llm.askAll" in guide)
        }
        val totalChars = sys.length + tools.single().description.length + tools.single().parameters.length
        assert(totalChars < 3400) { "Local static prompt too large: $totalChars chars" }

        val noPhoneSys = Tools.localSystem("web", emptyList(), "Pixel", off = setOf(Tools.Group.PHONE))
        val noPhoneTool = Tools.localOffered(setOf(Tools.Group.PHONE), authority = TurnAuthority.Guest).single()
        assert(!noPhoneSys.contains("sh, ui"))
        assert(!noPhoneTool.description.contains("ui.open"))
    }

    @Test fun launcherSeenFilteringOnlyStripsHomeScreenForLocalModels() {
        val launcher = "App: com.google.android.apps.nexuslauncher\n[1] list id:workspace\n[2] button Gmail"
        val clock = "App: com.google.android.deskclock\nTimers\n28:37"
        assertEquals("", History.modelSeen(launcher, local = true, ownerText = "How much time is left on my timer"))
        assertEquals(launcher, History.modelSeen(launcher, local = false, ownerText = "How much time is left on my timer"))
        assertEquals(launcher, History.modelSeen(launcher, local = true, ownerText = "What widgets are on my home screen?"))
        assertEquals(clock, History.modelSeen(clock, local = true, ownerText = "How much time is left on my timer"))
    }

    @Test fun screenReportSurfacesScrollEndEvenWhenTimerTicks() {
        val report = ScreenReport()
        report.scrolled("down", "end")
        val before = "Timers\n2h Timer\n28:37"
        val after = "Timers\n2h Timer\n28:17"
        val out = report.output("", before, after, still = false, popped = "")
        assert(out.startsWith("Scroll down reached the end. Nothing moved.")) { out }
        assert(out.contains("28:17"))

        report.mode("none")
        val noneReceipt = report.receipt("", before, after, still = false, popped = "", failed = false)
        assertEquals("Scroll down reached the end. Nothing moved.", noneReceipt)

        report.action("open", "", "")
        assertEquals("", report.scrollStatus())
    }
}
