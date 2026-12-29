package dev.mandel.layer.helm

import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LinuxTasksTest {
    private val limits = Restrictions(setOf(Tools.Group.PHONE), false)
    private fun args() = JSONObject().put("title", "Transcode").put("command", "ffmpeg -version")
    private fun request(input: JSONObject = args()) = taskRequest("chat", input, limits, 100)

    @Test fun validateRequestsAndLimits() {
        val task = request()
        assertEquals(3600100L, task.deadline)
        assertEquals(".tasks/${task.id}.log", task.log)
        assertEquals(task.id, taskId(JSONObject().put("id", task.id)))
        assertEquals(21600100L, request(args().put("seconds", 21600)).deadline)
        for (bad in listOf(0, -1, 21601, 0.5, "9"))
            assertTrue(runCatching { request(args().put("seconds", bad)) }.isFailure)
        for (bad in listOf(" ", "../other", "workspace:chat", true))
            assertTrue(runCatching { taskId(JSONObject().put("id", bad)) }.isFailure)
        for (key in listOf("title", "command"))
            assertTrue(runCatching { request(args().put(key, " ")) }.isFailure)
        val mine = List(3) { request() }
        assertThrows(IllegalStateException::class.java) { checkTaskLimit(mine, "chat") }
        checkTaskLimit(mine.take(2) + task.copy(state = "done"), "chat")
        val all = List(8) { task.copy(chatId = "other$it") }
        checkTaskLimit(all.take(7), "chat")
        assertThrows(IllegalStateException::class.java) { checkTaskLimit(all, "chat") }
    }

    @Test fun tailFitsEvenWithJsonEscapesAndMultibyteCharacters() {
        val done = request().finished(JSONObject().put("state", "failed").put("exitCode", 7), 103, false)
        for (prefix in listOf("\"".repeat(2048), "😃".repeat(2048))) {
            val raw = done.observation(prefix + "\u001b[31mEND\u001b[0m\u0000\r")
            assertTrue(raw.toByteArray().size <= 4096)
            val value = JSONObject(raw)
            assertEquals("failed", value.getString("status"))
            assertEquals(7, value.getInt("exitCode"))
            assertEquals(3L, value.getLong("elapsedMs"))
            assertTrue(value.getString("tail").endsWith("END"))
            assertTrue(value.getString("tail").toByteArray().size <= 2048)
        }
    }

    @Test fun interactiveBridgeOnly() = runBlocking {
        for (role in TurnAuthority.entries) {
            val js = JsSession({ AgentPolicy.prelude(role, if (role == TurnAuthority.Child) AgentKind.DIRECT else null) +
                File("src/main/assets/prelude.js").readText() }) { op, input ->
                when (op) {
                    "linuxStart" -> request(input).json().toString()
                    "linuxTasks" -> { input.only(); """[{"id":"t-1"}]""" }
                    "linuxStop" -> (taskId(input) == "t-1").toString()
                    else -> error(op)
                }
            }
            try {
                if (role == TurnAuthority.Interactive) {
                    assertEquals("3600100 true", js.run("""
                        print(linux.start("true",{title:"Test"}).deadline,linux.stop(linux.tasks()[0].id))
                    """, 5000) {})
                } else assertEquals("undefined undefined undefined", js.run(
                    "print(typeof linux.start, typeof linux.tasks, typeof linux.stop)", 5000) {})
            } finally { js.close() }
        }
    }
}
