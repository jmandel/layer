package dev.mandel.layer.helm

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class PurgeTest {
    private fun containsBytes(file: File, needle: ByteArray): Boolean {
        if (!file.exists()) return false
        val hay = file.readBytes()
        if (needle.size > hay.size) return false
        outer@ for (i in 0..(hay.size - needle.size)) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }

    private fun dbFilesContain(base: File, sentinel: String): Boolean {
        val bytes = sentinel.toByteArray()
        return listOf(base, File(base.path + "-wal"), File(base.path + "-shm"), File(base.path + "-journal"))
            .any { containsBytes(it, bytes) }
    }

    @Test
    fun chatDbDeletePlusScrubRemovesAllSentinelBytesFromDbWalAndFts() {
        val dir = Files.createTempDirectory("helm-purge-chat").toFile()
        try {
            val dbFile = File(dir, "helm.db")
            val oldDir = File(dir, "chats2").apply { mkdirs() }
            val secret = "SECRET_CF_TOKEN_9f8e7d6c5b4a3210"
            val keep = "KEEP_THIS_OTHER_CHAT_MARKER_12345"

            val db = ChatDb(dbFile, oldDir)
            try {
                var sensitive = Chat("chat-secret", "Token chat $secret", updatedAt = 1000L)
                sensitive = sensitive.with(Entry("e1", null, Entry.Kind.OWNER, "Here is $secret", at = 1001L))
                sensitive = sensitive.with(
                    Entry(
                        "e2", "e1", Entry.Kind.TOOL, "",
                        tool = ToolRun("c1", "js", "{\"code\":\"print('$secret')\"}", "printed $secret", ToolRun.State.DONE),
                        turn = "t1", at = 1002L,
                    ),
                )
                var other = Chat("chat-keep", "Normal chat", updatedAt = 2000L)
                other = other.with(Entry("k1", null, Entry.Kind.OWNER, keep, at = 2001L))

                db.write(null, sensitive)
                db.write(null, other)
                assertTrue(dbFilesContain(dbFile, secret))
                assertEquals(listOf("chat-secret"), runBlocking { db.search(db.heads(), secret) }.map { it.id })

                db.delete("chat-secret")
                db.scrub()

                assertNull(db.read("chat-secret"))
                assertTrue(runBlocking { db.search(db.heads(), secret) }.isEmpty())
                assertFalse("Expected zero residual secret bytes in helm.db / WAL / FTS after scrub", dbFilesContain(dbFile, secret))
                assertEquals(listOf("chat-keep"), db.heads().map { it.id })
                assertEquals(listOf("chat-keep"), runBlocking { db.search(db.heads(), keep) }.map { it.id })
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun scratchStorePurgeRemovesAllSentinelBytesWhilePreservingOtherChats() {
        val dir = Files.createTempDirectory("helm-purge-scratch").toFile()
        try {
            val scratchFile = File(dir, "scratch.db")
            val secret = "SECRET_SCRATCH_VALUE_77889900aabb"
            val keep = "KEEP_SCRATCH_VALUE_445566"

            val store = ScratchStore(scratchFile)
            try {
                val c1 = Chat("s1", "S1").with(Entry("e1", null, Entry.Kind.TOOL, tool = ToolRun("c1", "js", "{}", "", ToolRun.State.DONE)))
                val c2 = Chat("s2", "S2").with(Entry("e2", null, Entry.Kind.TOOL, tool = ToolRun("c2", "js", "{}", "", ToolRun.State.DONE)))
                store.call(c1, "e1", JSONObject().put("action", "put").put("key", "tok").put("json", "\"$secret\""))
                store.call(c2, "e2", JSONObject().put("action", "put").put("key", "note").put("json", "\"$keep\""))
                assertTrue(dbFilesContain(scratchFile, secret))

                store.purge("s1")

                assertFalse("Expected zero residual secret bytes in scratch.db / WAL after purge", dbFilesContain(scratchFile, secret))
                assertEquals("\"$keep\"", store.call(c2, "e2", JSONObject().put("action", "get").put("key", "note")))
            } finally {
                store.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun jobStorePurgeChatRemovesLinkedRunsTriggersAndSentinelBytes() {
        val dir = Files.createTempDirectory("helm-purge-jobs").toFile()
        try {
            val jobFile = File(dir, "scheduled.db")
            val secret = "SECRET_TRIGGER_FINDING_33221100ff"
            val time = reading("2027-01-01T00:00:00Z")
            val jobs = JobStore(jobFile) { time.now }
            try {
                val spec = spec("""{"everySeconds":900}""", """"threadMode":"NEW_CHAT","ask":{"prompt":"Check alerts"}""")
                val plan = jobs.change(jobs.propose("origin-chat", "add", null, spec, time), time)!!
                val claim = jobs.claim(plan.id, plan.revision, plan.next, time, true)!!
                val run = Execution(plan.spec, claim.id, plan.id, plan.revision, input = claim.input, lease = claim.lease)
                jobs.transition(run, TriggerAction.Triage)
                jobs.transition(run, TriggerAction.Escalate)
                jobs.admit(run, "target-chat")
                jobs.transition(run, TriggerAction.Update, """{"finding":"$secret"}""")
                assertTrue(dbFilesContain(jobFile, secret))

                val (linked, _) = jobs.purgeChat("target-chat")

                assertEquals(setOf(claim.id), linked)
                assertNull(jobs.trigger(claim.id))
                assertTrue(jobs.timeline(claim.id).isEmpty())
                assertFalse("Expected zero residual secret bytes in scheduled.db / WAL after purgeChat", dbFilesContain(jobFile, secret))
            } finally {
                jobs.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
