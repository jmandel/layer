package dev.mandel.layer.client.appapi

import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BaseAppApiServiceTest {
    @Test fun requiresOneSignedHelmInCurrentUser() {
        val helm = arrayOf(HELM_PACKAGE)
        assertTrue(trustedCaller(true, helm, true))
        assertFalse(trustedCaller(false, helm, true))
        assertFalse(trustedCaller(true, helm, false))
        assertFalse(trustedCaller(true, helm + "another", true))
        assertFalse(trustedCaller(true, arrayOf("other"), true))
        assertFalse(trustedCaller(true, null, true))
        assertTrue(excluded("dev.mandel.layer.pass.debug"))
        assertTrue(excluded("test.dev.mandel.layer.totpBeta"))
        assertTrue(excluded("dev.mandel.layer.vault"))
        assertFalse(excluded("dev.mandel.layer.leaf"))
    }

    @Test fun cancellationIsScopedToUidAndRequest() = runBlocking {
        val requests = Requests()
        val work = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
        requests.start(5, "a", work)
        requests.cancel(6, "a")
        requests.cancel(5, "b")
        assertTrue(work.isActive)
        requests.cancel(5, "a")
        assertTrue(work.isCancelled)
    }

    @Test fun sameRegistryForDescribeAndInvoke() = runBlocking {
        val api = AppApiRegistry()
        api.method("write", "Add file", true, true, "private", inputSchema("name" to "string"),
            acceptsInputFd = true) { a, _ -> AppApiResult(a) }
        val m = api.describe().getJSONArray("methods").getJSONObject(0)
        for (key in listOf("network", "mutating", "acceptsInputFd")) assertTrue(m.getBoolean(key))
        assertEquals("private", m.getString("sensitivity"))
        assertTrue(m.getJSONObject("inputSchema").getJSONObject("properties").has("name"))
        val args = JSONObject()
        assertSame(args, api[m.getString("name")].handler(args, null).data)
    }
}
