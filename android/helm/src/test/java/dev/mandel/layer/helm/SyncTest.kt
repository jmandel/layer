package dev.mandel.layer.helm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncTest {
    private fun roundTrip(c: Chat): Chat {
        val shared = Sync.shared(c)
        val record = JSONObject(shared)
        val other = Sync.remote(c.id, record)
        assertEquals(shared, Sync.shared(other))
        assertEquals(c, Sync.merge(c, record))
        Sync.syncChat(c, record, push = { error("Unexpected push") }, edit = { error("Unexpected edit") })
        return other
    }

    private fun queued(at: Long) = Chat(
        "chat", "Wake call", listOf(
            Entry("tool", null, Entry.Kind.TOOL, tool = ToolRun("call", "js", "{}", "private", ToolRun.State.DONE), at = 30),
            Entry("say", "tool", Entry.Kind.SAY, "Finished", at = 40),
            Entry("message", "say", Entry.Kind.MESSAGE, "Queued", at = 20, routineRunId = "run"),
        ), leaf = "message", updatedAt = at, originRoutineId = "routine", originRunId = "run",
    ).numbered()

    @Test fun storedOrderAndMetadataSurviveEvenAtTimeZero() {
        for (at in listOf(0L, 50L)) {
            val other = roundTrip(queued(at))
            assertEquals(listOf("tool", "say", "message"), other.entries.map { it.id })
            assertEquals("Wake call", other.title)
            assertEquals("message", other.leaf)
            assertEquals(at, other.updatedAt)
            assertEquals("routine", other.originRoutineId)
            assertEquals("run", other.originRunId)
        }
    }

    @Test fun differentRemoteOrderWithSameIdsNeedsOnePushAndNoEdits() {
        val local = queued(0)
        var record = JSONObject(Sync.shared(local.copy(entries = local.entries.sortedBy { it.at })))
        fun pass(): Int {
            var pushes = 0
            Sync.syncChat(local, record, push = {
                pushes++
                record = JSONObject(Sync.shared(it))
            }, edit = { error("Local order should be unchanged") })
            return pushes
        }
        assertEquals(1, pass())
        assertEquals(local, Sync.merge(local, record))
        assertEquals(Sync.shared(local), Sync.shared(Sync.remote(local.id, record)))
        assertEquals(0, pass())
    }

    @Test fun twoWayMergeSettlesAfterOnePass() {
        var local = queued(50)
        var record = JSONObject(Sync.shared(Chat("chat", "New title", listOf(
            Entry("other", null, Entry.Kind.OWNER, "New", at = 60),
        ), "other", updatedAt = 60)))
        fun pass(): Pair<Int, Int> {
            var edits = 0
            var pushes = 0
            Sync.syncChat(local, record, push = {
                pushes++
                record = JSONObject(Sync.shared(it))
            }) { update ->
                edits++
                local = update(local)
            }
            return edits to pushes
        }
        assertEquals(1 to 1, pass())
        assertEquals("New title", local.title)
        assertEquals("private", local.entry("tool")!!.tool!!.output)
        assertEquals(0 to 0, pass())
    }

    @Test fun onlyThoughtsWithSurvivingChildrenInTheLast400AreShared() {
        val entries = List(405) { i ->
            val parent = when (i) {
                0 -> "5" // The only child of 5 is outside the shared window.
                7 -> "6"
                8 -> "7"
                404 -> "403"
                else -> null
            }
            val kind = if (i in 5..7 || i >= 403) Entry.Kind.THINKING else Entry.Kind.SAY
            Entry("$i", parent, kind, "text", at = i.toLong())
        }
        val other = roundTrip(Chat("c", "", entries, "402").numbered())
        assertEquals((6..402).map { it.toString() }, other.entries.map { it.id })
        assertEquals("", other.entry("6")!!.text)
        assertEquals("", other.entry("7")!!.text)
    }

    @Test fun compactionIsBypassedAndToolStatesAreStable() {
        val tools = ToolRun.State.entries.map { state ->
            Entry(state.name, "compact", Entry.Kind.TOOL, tool = ToolRun(
                "call", "js", "{}", "private", state, listOf("pic"), "receipt",
            ))
        }
        val chat = Chat("c", "", listOf(
            Entry("start", null, Entry.Kind.OWNER),
            Entry("compact", "start", Entry.Kind.COMPACTION),
        ) + tools, "compact").numbered()
        val other = roundTrip(chat)
        assertEquals("start", other.leaf)
        assertFalse(other.entries.any { it.kind == Entry.Kind.COMPACTION })
        for (e in other.entries.drop(1)) {
            assertEquals("start", e.parent)
            val state = ToolRun.State.valueOf(e.id)
            val expected = when (state) {
                ToolRun.State.RUNNING, ToolRun.State.FORMING -> ToolRun.State.FAILED
                else -> state
            }
            assertEquals(ToolRun("call", "js", "{}", state = expected), e.tool)
        }
        val stopped = JSONObject(Sync.shared(chat)).getJSONArray("entries")
            .getJSONObject(1 + ToolRun.State.STOPPED.ordinal).getJSONObject("tool")
        assertEquals("DONE", stopped.getString("state"))
        assertTrue(stopped.getBoolean("stopped"))
    }

    @Test fun burstsBeforeReadyAndDuringSyncProduceTwoSerialPasses() {
        var passes = 0
        var active = false
        runBlocking {
            val ready = CompletableDeferred<Unit>()
            lateinit var requests: Channel<Unit>
            requests = startSync(ready) {
                assertFalse(active)
                active = true
                if (++passes == 1) {
                    repeat(1000) { assertTrue(requests.trySend(Unit).isSuccess) }
                    requests.close() // Drain any pending work before runBlocking returns.
                }
                active = false
            }
            repeat(1000) { assertTrue(requests.trySend(Unit).isSuccess) }
            ready.complete(Unit)
        }
        assertEquals(2, passes)
    }
}
