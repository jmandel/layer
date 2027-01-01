package dev.mandel.layer.helm

import dev.mandel.layer.client.appapi.AppApiAccess.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AppApiPolicyTest {
    private val normal = AppApiPolicy(TurnAuthority.Interactive, false, false, false, false)

    @Test fun authoritiesAndGrants() {
        for (role in listOf(TurnAuthority.Guest, TurnAuthority.Probe)) {
            assertFalse(normal.copy(authority = role).available)
        }
        assertTrue(normal.copy(authority = TurnAuthority.Child).available)
        assertThrows(IllegalStateException::class.java) { normal.checkMethod(OFF, false, false) }
        assertThrows(IllegalStateException::class.java) { normal.checkMethod(VIEW, true, false) }
        normal.checkMethod(VIEW, false, true)
        normal.checkMethod(CHANGE, true, false)
        normal.copy(authority = TurnAuthority.Routine, routine = true).checkMethod(CHANGE, true, true)
    }

    @Test fun dryRunBlocksMutationsWhileWakesAllowGrantedChanges() {
        val dry = normal.copy(dryRun = true)
        dry.checkMethod(VIEW, false, false)
        assertThrows(IllegalStateException::class.java) { dry.checkMethod(CHANGE, true, false) }
        assertThrows(IllegalStateException::class.java) { dry.checkMethod(CHANGE, false, true) }
        for (policy in listOf(normal.copy(privateData = true), normal.copy(wake = true),
            normal.copy(authority = TurnAuthority.Resumption))) {
            policy.checkMethod(VIEW, false, false)
            policy.checkMethod(CHANGE, true, false)
            policy.checkMethod(CHANGE, false, true)
        }
    }

    @Test fun cachedProxyDispatchesAgainAndOffStubExplainsAccess() = runBlocking {
        var allowed = true
        val js = JsSession({ "const _installedApps = ['future'];\n" + File("src/main/assets/prelude.js").readText() }) { op, a ->
            check(op == "appApiCall" && a.getString("id") == "future" && a.getString("method") == "items")
            if (allowed) "[1]" else "error: Access is off"
        }
        try {
            assertEquals("[1]", js.run("keep.read=future.items; print(keep.read())", 5000) {})
            allowed = false
            assertTrue(js.run("keep.read()", 5000) {}.contains("Access is off"))
        } finally { js.close() }
    }

    @Test fun scratchRejectsPathsOtherChatsAndExpiredHandles() {
        val root = java.nio.file.Files.createTempDirectory("scratch").toFile()
        try {
            val files = ScratchFiles(root)
            val handle = files.save("one", byteArrayOf(1, 2).inputStream()) {}
            assertThrows(IllegalArgumentException::class.java) { files.open("one", "../other") }
            assertThrows(IllegalStateException::class.java) { files.open("two", handle) }
            files.sweep(System.currentTimeMillis() + 90_000_000)
            assertTrue(root.listFiles()!!.isEmpty())
        } finally { root.deleteRecursively() }
    }
}
