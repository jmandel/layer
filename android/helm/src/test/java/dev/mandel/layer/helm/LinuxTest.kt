package dev.mandel.layer.helm

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.linux.ILayerLinux
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

@RunWith(RobolectricTestRunner::class)
class LinuxTest {
    @Test fun filePathsAndExactEdits() {
        assertEquals("src/app.js", linuxPath("./src//old/../app.js"))
        for (bad in listOf("", ".", "/etc/passwd", "../x", "a/../../x", "a/..", "a/"))
            assertThrows(IllegalArgumentException::class.java) { linuxPath(bad) }
        assertEquals("aβc", linuxEdit("abc", "b", "β"))
        assertEquals("xaxax", linuxEdit("babab", "b", "x", replaceAll = true))
        for (old in listOf("", "missing", "aa"))
            assertThrows(IllegalArgumentException::class.java) { linuxEdit("aaa", old, "") }
    }

    private class Fixture {
        val app = RuntimeEnvironment.getApplication()
        val result = File(app.cacheDir, "linux-result").apply { writeText("\u001e0") }
        val writes = mutableListOf<Pair<String, Long>>()
        val commands = mutableListOf<String>()
        val runs = mutableListOf<Pair<String, String>>()
        fun output() = ParcelFileDescriptor.open(result, ParcelFileDescriptor.MODE_READ_ONLY)
        val tasks = JSONObject()
        var stateCode = ILayerLinux.READY
        var guestStatus = """{"running":false}"""
        val service = object : ILayerLinux.Stub() {
            override fun state() = stateCode
            override fun status() = guestStatus
            override fun run(folder: String, run: String, script: String, seconds: Int): ParcelFileDescriptor {
                commands.add(script)
                runs.add(folder to run)
                return output()
            }
            override fun stop(run: String) {}
            override fun put(path: String, data: ParcelFileDescriptor, size: Long): String {
                writes += path to size
                return ""
            }
            override fun get(path: String): ParcelFileDescriptor {
                assertTrue(path in listOf("/work/read/guide.txt", "/work/read/route.png", "/tmp/report.pdf"))
                return output()
            }
            override fun connect(port: Int): ParcelFileDescriptor? = null
            override fun reset() = ""
            override fun startTask(folder: String, taskId: String, script: String, seconds: Int): String {
                tasks.put(taskId, JSONObject().put("folder", folder).put("seconds", seconds).put("state", "running"))
                return """{"started":100}"""
            }
            override fun listTasks() = tasks.toString()
            override fun stopTask(taskId: String) { tasks.getJSONObject(taskId).put("state", "stopped") }
            override fun ackTask(taskId: String) { tasks.remove(taskId) }
        }
        val ctx = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
                connection.onServiceConnected(intent.component!!, service)
                return true
            }
        }
        val linux = Linux(ctx)
    }

    private fun withLinux(test: suspend Fixture.() -> Unit) = runBlocking { Fixture().test() }

    @Test fun taskOperationsDoNotUseForegroundRuns() = withLinux {
        val task = LinuxTask("t-1", "chat", "Build", 100, 6100)
        linux.startTask(task, "make")
        assertTrue(linux.used("chat"))
        val info = linux.taskResults().getJSONObject(task.id)
        assertEquals("chat", info.getString("folder"))
        assertEquals(6, info.getInt("seconds"))
        linux.stopTask(task.id)
        assertEquals("stopped", linux.taskResults().getJSONObject(task.id).getString("state"))
        linux.ackTask(task.id)
        assertEquals(0, linux.taskResults().length())
        assertTrue(runs.isEmpty())
    }

    @Test fun workspaceUseIncludesTransfersAndSurvivesReopening() = withLinux {
        linux.refresh()
        assertTrue(linux.ready)
        assertFalse(linux.used("first"))
        linux.run("run-id", "true", 10, folder = "first").close()
        assertEquals("first" to "run-id", runs.single())
        linux.get("read", "guide.txt").close()
        val cache = File(app.cacheDir, "previews").apply { mkdirs() }
        assertEquals("\u001e0", linux.preview("read", "route.png", cache) { it.readText() })
        assertTrue(cache.list()!!.isEmpty())
        val failure = runCatching { linux.preview("read", "/tmp/report.pdf", cache) { error("bad PDF") } }
        assertEquals("bad PDF", failure.exceptionOrNull()?.message)
        assertTrue(cache.list()!!.isEmpty())
        linux.put("write", result, "result")
        val reopened = Linux(ctx)
        for (id in listOf("first", "read", "write")) assertTrue(reopened.used(id))
        reopened.copy("write", "branch")
        assertTrue(linux.used("branch"))
        reopened.drop("branch")
        assertFalse(linux.used("branch"))
        assertTrue(linux.used("write"))
        assertEquals(listOf("true", "cp -a /work/'write'/. .", "rm -rf /work/'branch'"), commands)
    }

    @Test fun textHelpersUseRootFolderAndChildRunId() = withLinux {
        val args = JSONObject().put("path", "./guide.txt")
        suspend fun file(op: String) = linux.textFile("child", "read", op, args)
        assertEquals(JSONObject.quote(result.readText()), file("linuxRead"))
        for (max in listOf(0, 1, 1.5, 524289)) {
            args.put("maxBytes", max)
            assertTrue(runCatching { file("linuxRead") }.isFailure)
        }
        result.writeText("x".repeat(256 * 1024 + 1))
        args.remove("maxBytes")
        assertTrue(runCatching { file("linuxRead") }.isFailure)
        args.put("maxBytes", 512 * 1024)
        assertEquals(JSONObject.quote(result.readText()), file("linuxRead"))
        result.writeText("\u001e0")
        args.put("text", "é")
        val write = JSONObject(file("linuxWrite"))
        assertEquals(2, write.getInt("bytes"))
        assertEquals("guide.txt", write.getString("path"))
        assertTrue(writes.last().first.startsWith("/work/read/.helm-"))
        assertEquals("read" to "child", runs.last())
        assertTrue(commands.last().startsWith("mv -fT -- "))
        args.put("oldText", "0").put("newText", "é")
        assertEquals(3, JSONObject(file("linuxEdit")).getInt("bytes"))
        args.put("text", "é".repeat(1024 * 1024 + 1))
        assertTrue(runCatching { file("linuxWrite") }.isFailure)
        assertFalse(linux.used("child"))
    }

    @Test fun checkingPreviewsNeverStartsTheGuest() = withLinux {
        guestStatus = """{"running":true,"bootId":"first"}"""
        linux.previews.expose("root", 8080, guestBootId = "first")
        try {
            stateCode = ILayerLinux.HELPER_STOPPED
            linux.refresh()
            assertEquals(Linux.State.NONE, linux.state.value)
            assertTrue(linux.previews.hasRegistrations())
            stateCode = ILayerLinux.READY
            linux.refresh()
            assertTrue(linux.previews.hasRegistrations())
            guestStatus = """{"running":false}"""
            linux.refresh()
            assertFalse(linux.previews.hasRegistrations())
            linux.previews.expose("root", 8080, guestBootId = "second")
            stateCode = ILayerLinux.NOT_ALLOWED
            linux.refresh()
            assertFalse(linux.previews.hasRegistrations())
            assertTrue(runs.isEmpty())
        } finally { linux.previews.closeAll() }
    }
}
