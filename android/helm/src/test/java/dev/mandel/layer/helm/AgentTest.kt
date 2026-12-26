package dev.mandel.layer.helm

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentTest {
    @Test fun onlyDefaultHttpLinksUseTheBrowsableCanaryRoute() {
        val url = "https://example.org/path?q=one&v=2"
        val browser = listOf("-p", "com.chrome.canary", "-c", "android.intent.category.BROWSABLE")
        assertEquals(browser, defaultBrowserArgs(url, null, ""))
        assertEquals(browser, defaultBrowserArgs("http://example.org", null, ""))
        assertEquals(emptyList<String>(), defaultBrowserArgs(url, "app/Activity", ""))
        assertEquals(emptyList<String>(), defaultBrowserArgs(url, null, "android.intent.action.SEND"))
        assertEquals(emptyList<String>(), defaultBrowserArgs("geo:0,0", null, ""))
    }

    @Test fun questionsDependOnWindowIndependentOfAccount() {
        for (account in listOf(ModelChoice.ON_PHONE, "cloud", null)) {
            val model = ModelChoice("model", account, if (account == null) null else "test")
            for (size in listOf(null, -1, 0, 4096, 15999, 16000, 32768)) {
                val limits = if (size == null) emptyMap() else mapOf((model.accountId to model.modelId) to size)
                assertEquals("$account $size", size == null || size <= 0 || size >= 16000, hasContextForQuestions(model, limits))
            }
        }
    }
}
