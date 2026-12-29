package dev.mandel.layer.helm.call

import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.client.inference.LiveVoiceEvent
import dev.mandel.layer.client.inference.LiveVoiceWire
import dev.mandel.layer.helm.Chat
import dev.mandel.layer.helm.ChatDb
import dev.mandel.layer.helm.Entry
import dev.mandel.layer.helm.Sync
import dev.mandel.layer.helm.ToolRun
import dev.mandel.layer.helm.startSync
import java.io.File
import java.nio.file.Files
import kotlin.system.measureNanoTime
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class CallSyncSoakTest {
    private val dir = Files.createTempDirectory("call-sync").toFile()
    private val db = ChatDb(File(dir, "chats.db"), File(dir, "old"))

    @After fun close() {
        db.close()
        dir.deleteRecursively()
    }

    // A wake message was queued before the tool finished but appended after its reply.
    private fun Chat.wake(n: Int): Chat {
        val at = n * 100L
        val turn = listOf(
            Entry("tool$n", leaf, Entry.Kind.TOOL, tool = ToolRun("call", "js", "{}", "private", ToolRun.State.DONE), at = at + 30),
            Entry("say$n", "tool$n", Entry.Kind.SAY, "Finished", at = at + 40),
            Entry("wake$n", "say$n", Entry.Kind.MESSAGE, "Queued", at = at + 20),
        )
        return copy(entries = entries + turn, leaf = turn.last().id, updatedAt = at).numbered()
    }

    private suspend fun promptly(label: String, block: suspend () -> Unit) {
        val ns = measureNanoTime { withTimeout(500) { block() } }
        assertTrue("$label took ${ns / 1_000_000} ms", ns < 500_000_000)
    }

    private data class Pass(val updatedAt: Long, val writes: Int)

    @Test fun selfEchoSettlesAndCallsStayResponsive() = runBlocking {
        withTimeout(4_500) {
            var chat = Chat("calls", "Calls").wake(1)
            val history = List(405) { Entry("e$it", null, Entry.Kind.SAY, "History", at = it.toLong()) }
            val long = Chat("long", "History", history, "e404", updatedAt = 405).numbered()
            val chats = listOf(chat, Chat("zero", "Zero").wake(0), long)
            chats.forEach { db.write(null, it) }

            val ctx = RuntimeEnvironment.getApplication()
            val peers = listOf(VoicePeer(), VoicePeer())
            val connections = peers.iterator()
            val manager = CallManager(ctx, db, LayerInference(ctx),
                liveVoice = LiveVoiceTransport { connections.next().open(it) },
                cellularFactory = { error("Unexpected cellular route") }, synthFactory = { TestSynth() })
            val line = manager.exchange.allocate("Hold", VirtualPeerSpec.Timeline(
                listOf(VirtualPeerSpec.TimelineStep.Pause(10_000))))
            val spec = CallSpec(line.number, "Schedule", driver = DriverConfig.GptLive("", ""),
                control = AudioControl(monitor = false))

            val remote = chats.associate { it.id to JSONObject() }.toMutableMap()
            val passes = Channel<Pass>(Channel.UNLIMITED)
            lateinit var syncRequests: Channel<Unit>
            fun syncNow() = assertTrue(syncRequests.trySend(Unit).isSuccess)
            syncRequests = startSync(CompletableDeferred(Unit)) {
                val local = chats.map { requireNotNull(db.skeleton(it.id)) }
                var writes = 0
                for (c in local) {
                    Sync.syncChat(c, remote.getValue(c.id), push = { pushed ->
                        remote[c.id] = JSONObject(Sync.shared(pushed))
                        writes++
                        syncNow() // LayerProvider.notifyChange -> LayerSession, even for our own write.
                    }, edit = { fail("Unexpected self-edit for ${c.id}") })
                }
                passes.trySend(Pass(local.first().updatedAt, writes))
            }

            // Sample from the runBlocking event loop, independent of the IO pool.
            var sampling = true
            val canary = launch {
                while (sampling) {
                    promptly("Dispatchers.IO") { withContext(Dispatchers.IO) { Unit } }
                    delay(25)
                }
            }
            try {
                syncNow()
                assertEquals(chats.size, passes.receive().writes)
                assertEquals(0, passes.receive().writes) // Only the self-echo can schedule this pass.
                assertEquals(400, remote.getValue(long.id).getJSONArray("entries").length())

                val storm = launch(Dispatchers.Default) {
                    var n = 2
                    while (isActive) {
                        val next = chat.wake(n++)
                        db.write(chat, next)
                        chat = next
                        repeat(512) { syncNow() }
                        delay(5)
                    }
                }
                for ((index, peer) in peers.withIndex()) {
                    val id = manager.requestCall("calls", spec).id
                    manager.approveCall(id)
                    peer.send(LiveVoiceEvent.Ready("s", "", ""))
                    peer.send(LiveVoiceEvent.DelegationRequested("day", "ask_helm", "Which day?", "{}"))
                    manager.detail(id).first { it?.delegations?.isNotEmpty() == true }
                    manager.answerDelegation(id, "day", "Friday", Urgency.WHEN_IDLE)
                    assertEquals(LiveVoiceWire.encodeResolve("day", "ask_helm", "Friday", "WHEN_IDLE"), peer.control())
                    manager.whisper(id, "Check prep", Urgency.SILENT, fromOwner = false)
                    assertEquals(LiveVoiceWire.encodeNote("Check prep", "SILENT"), peer.control())

                    // Require fresh sync work during each call before timing teardown.
                    val before = db.skeleton("calls")!!.updatedAt
                    var pass: Pass
                    do { pass = passes.receive() } while (pass.updatedAt <= before)
                    assertTrue(pass.writes > 0)
                    assertEquals(CallState.ACTIVE, manager.detail(id).value!!.summary.state)
                    if (index == 0) promptly("hangup") { manager.hangup(id) }
                    else promptly("hangupAllForChat") { manager.hangupAllForChat("calls") }
                    assertEquals(CallState.ENDED, db.getCall(id)!!.state)
                    assertTrue(manager.allCalls.value.none { it.ongoing })
                }
                storm.cancelAndJoin()
                // Force a distinct final version even if the last storm pass was already consumed.
                val last = chat.copy(updatedAt = chat.updatedAt + 1)
                db.write(chat, last)
                syncNow()
                var finalPass: Pass
                do { finalPass = passes.receive() } while (finalPass.updatedAt != last.updatedAt)
                assertEquals(1, finalPass.writes)
                assertEquals(Pass(last.updatedAt, 0), passes.receive())
                sampling = false
                canary.join()
            } finally {
                syncRequests.cancel()
                canary.cancel()
                withContext(NonCancellable) {
                    manager.hangupAllForChat("calls")
                    peers.forEach { it.disconnect() }
                    manager.exchange.release(line.number)
                }
            }
        }
    }
}
