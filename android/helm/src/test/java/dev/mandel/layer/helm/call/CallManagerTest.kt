package dev.mandel.layer.helm.call

import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.client.inference.LiveAsrEvent
import dev.mandel.layer.helm.ChatDb
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class CallManagerTest {
    private val dir = Files.createTempDirectory("calls").toFile()
    private fun openDb() = ChatDb(File(dir, "chats.db"), File(dir, "old"))
    private var db = openDb()
    private val wake = ConcurrentLinkedQueue<String>()
    private val spec = CallSpec("+9995550100", "test", driver = DriverConfig.Script, control = AudioControl(monitor = false))

    private fun newManager(llm: CallLlmClient = CallLlmClient { emptyFlow() }): CallManager {
        val ctx = RuntimeEnvironment.getApplication()
        return CallManager(ctx, db, LayerInference(ctx),
            modelCallFactory = { llm },
            onWakeCoordinator = { _, message -> wake.add(message) }, cellularFactory = { error("Unexpected cellular route") },
            speech = LiveSpeechSource { flow { emit(LiveAsrEvent.Ready("test", "test")); awaitCancellation() } },
            synthFactory = { TestSynth() })
    }

    @After fun close() {
        db.close()
        dir.deleteRecursively()
    }

    @Test fun approvalAndGrantAreSingleUseAndHangupIsScoped() = runBlocking {
        val manager = newManager()
        val first = manager.requestCall("chat", spec)
        val other = manager.requestCall("other", spec)
        val pending = manager.requestCall("chat", spec)
        val detail = manager.detail(first.id)
        val grant = detail.value!!.grant!!
        assertEquals(DialPolicy.TTL_MS, grant.expiresAtMs - grant.issuedAtMs)
        assertEquals(CallState.AWAITING_OWNER, db.getCall(first.id)!!.state)
        assertFalse(grant.consumed)
        try {
            manager.approveCall(first.id)
            assertEquals(CallState.ACTIVE, detail.value!!.summary.state)
            assertTrue(detail.value!!.grant!!.consumed)
            assertThrows(IllegalArgumentException::class.java) { DialPolicy.consume(grant) }
            assertTrue(runCatching { manager.approveCall(first.id) }.isFailure)
            manager.scriptSay(first.id, "Testing.")
            withTimeout(5000) {
                detail.first { it?.entries?.singleOrNull()?.status == TranscriptStatus.FINAL }
            }
            assertEquals(1, db.listCallEntries(first.id).single().rev)
            manager.hangupAllForChat("chat")
            for (id in listOf(first.id, pending.id)) assertEquals(CallState.ENDED, db.getCall(id)!!.state)
            assertEquals(CallState.AWAITING_OWNER, db.getCall(other.id)!!.state)
            assertEquals(2, wake.size)
        } finally {
            manager.hangupAllForChat("chat")
            manager.hangupAllForChat("other")
        }
    }

    @Test fun nonfatalCascadeErrorIsVisibleAndPersistedWhileCallStaysActive() = runBlocking {
        val manager = newManager(CallLlmClient { flow { error("Voice inference failed: unavailable") } })
        val id = manager.requestCall("chat", spec.copy(driver = DriverConfig.Cascade("fast"))).id
        try {
            manager.approveCall(id)
            manager.whisper(id, "Ask about scheduling", Urgency.WHEN_IDLE)
            val detail = withTimeout(5000) {
                manager.detail(id).filterNotNull().first { state ->
                    state.entries.any { it.speaker == TranscriptSpeaker.SYSTEM }
                }
            }
            val entry = detail.entries.single { it.speaker == TranscriptSpeaker.SYSTEM }
            assertEquals("Error: Voice inference failed: unavailable", entry.text)
            assertEquals(TranscriptStatus.FINAL, entry.status)
            assertTrue(entry in db.listCallEntries(id))
            assertEquals(CallState.ACTIVE, detail.summary.state)
            assertTrue(wake.isEmpty())
        } finally { manager.hangup(id) }
    }

    @Test fun watchdogEndsUnattendedCall() = runBlocking {
        val manager = newManager()
        val id = manager.requestCall("chat", spec.copy(maxDurationSec = 1)).id
        try {
            manager.approveCall(id)
            withTimeout(5000) { manager.detail(id).first { it?.summary?.state == CallState.ENDED } }
            assertEquals("Maximum duration reached", db.getCall(id)!!.endReason)
        } finally { manager.hangup(id) }
    }

    @Test fun denialAndUnsupportedProviderNeverDial() = runBlocking {
        val manager = newManager()
        val denied = manager.requestCall("chat", spec)
        manager.denyCall(denied.id)
        assertEquals(CallState.ENDED, manager.detail(denied.id).value!!.summary.state)
        assertTrue(runCatching { manager.approveCall(denied.id) }.isFailure)
        val unsupported = manager.requestCall("chat", spec)
        manager.approveCall(unsupported.id, DriverConfig.GptLive("test", "test"))
        val failed = db.getCall(unsupported.id)!!
        assertEquals(DriverState.FAILED, failed.driverState)
        assertEquals("Provider driver not yet configured", failed.endReason)
        assertEquals(2, wake.size)
    }

    @Test fun upgradeReloadAndDeleteRevisions() = runBlocking {
        db.db {
            execSQL("drop table voice_call_entries")
            execSQL("drop table voice_calls")
            version = 14
        }
        db.close()
        db = openDb()
        assertEquals(15, db.db { version })
        val manager = newManager()
        val call = manager.requestCall("chat", spec.copy(driver = DriverConfig.Cascade("fast")))
        val partial = TranscriptEntry("turn", 1, TranscriptSpeaker.REMOTE, "te", TranscriptStatus.PARTIAL, 1)
        val final = partial.copy(rev = 2, status = TranscriptStatus.FINAL, text = "test")
        for (entry in listOf(partial, final, partial)) db.upsertCallEntry(call.id, entry)
        manager.denyCall(call.id)
        db.close()
        db = openDb()
        val loaded = newManager().detail(call.id).value!!
        assertEquals(listOf(final), loaded.entries)
        assertEquals(call.driver, loaded.summary.driver)
        assertEquals(listOf(final), db.listCallEntries(call.id, 1))
        assertTrue(db.listCallEntries(call.id, 2).isEmpty())
        db.delete("chat")
        assertTrue(db.listCalls("chat").isEmpty())
        assertTrue(db.listCallEntries(call.id).isEmpty())
    }
}
