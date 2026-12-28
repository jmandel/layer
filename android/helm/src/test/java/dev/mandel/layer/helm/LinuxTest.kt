package dev.mandel.layer.helm

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.linux.ILayerLinux
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

@RunWith(RobolectricTestRunner::class)
class LinuxTest {
    @Test fun workspaceUseIncludesTransfersAndSurvivesReopening() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val result = File(app.cacheDir, "linux-result").apply { writeText("\u001e0") }
        val commands = mutableListOf<String>()
        val runs = mutableListOf<Pair<String, String>>()
        fun output() = ParcelFileDescriptor.open(result, ParcelFileDescriptor.MODE_READ_ONLY)
        val service = object : ILayerLinux.Stub() {
            override fun state() = ILayerLinux.READY
            override fun status() = "{}"
            override fun run(folder: String, run: String, script: String, seconds: Int): ParcelFileDescriptor {
                commands.add(script)
                runs.add(folder to run)
                return output()
            }
            override fun stop(run: String) {}
            override fun put(path: String, data: ParcelFileDescriptor, size: Long) = ""
            override fun get(path: String): ParcelFileDescriptor {
                assertTrue(path in listOf("/work/read/guide.txt", "/work/read/route.png", "/tmp/report.pdf"))
                return output()
            }
            override fun connect(port: Int): ParcelFileDescriptor? = null
            override fun reset() = ""
        }
        val ctx = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
                connection.onServiceConnected(intent.component!!, service)
                return true
            }
        }
        val linux = Linux(ctx)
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
}
