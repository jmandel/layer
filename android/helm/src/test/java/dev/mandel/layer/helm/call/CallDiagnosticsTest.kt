package dev.mandel.layer.helm.call

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class CallDiagnosticsTest {
    private val dir = Files.createTempDirectory("call-recordings").toFile()
    private val rx = ShortArray(FRAME) { (-it - 1).toShort() }
    private val tx = ShortArray(FRAME) { (it + 1).toShort() }

    @After fun cleanup() { dir.deleteRecursively() }

    @Test fun stereoAndTimeline() {
        repeat(10) { CallDiagnosticsRecorder(dir, "previous-$it").close() }
        CallDiagnosticsRecorder(dir, "test").use { recorder ->
            recorder.event("state") { put("state", "ACTIVE") }
            recorder.event("driver") { put("state", "READY") }
            recorder.event("transcript") { put("rev", 1) }
            recorder.event("cut") { put("reason", "BARGE_IN") }
            repeat(50) { seq ->
                recorder.frame(seq.toLong(), rx, tx, .1f, .2f,
                    if (seq == 49) PlayoutStats(50, 2, 1, 32, 640) else null)
            }
            rx.fill(0)
            tx.fill(0)
        }
        assertEquals(20, dir.listFiles()!!.size)
        val bytes = dir.resolve("test.wav").readBytes()
        val wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(bytes, 0, 4))
        assertEquals(bytes.size - 8, wav.getInt(4))
        assertEquals("WAVEfmt ", String(bytes, 8, 8))
        assertEquals(1, wav.getShort(20).toInt())
        assertEquals(2, wav.getShort(22).toInt())
        assertEquals(16000, wav.getInt(24))
        assertEquals(16, wav.getShort(34).toInt())
        assertEquals("data", String(bytes, 36, 4))
        assertEquals(64000, wav.getInt(40))
        assertEquals(64044, bytes.size)
        wav.position(44)
        repeat(50) {
            repeat(FRAME) { i ->
                assertEquals(-i - 1, wav.short.toInt())
                assertEquals(i + 1, wav.short.toInt())
            }
        }
        val events = dir.resolve("test.jsonl").readLines().map { JSONObject(it) }
        assertEquals(listOf("state", "driver", "transcript", "cut", "stats"), events.map { it.getString("type") })
        assertTrue(events.all { it.getLong("tMs") >= 0 })
        with(events.last()) {
            assertEquals(49L, getLong("seq"))
            assertEquals(2, getInt("underruns"))
            assertEquals(32, getInt("overflows"))
            assertEquals(40, getInt("bufferedMs"))
            assertEquals(.1, getDouble("rxRms"), .001)
            assertEquals(.2, getDouble("txRms"), .001)
            assertEquals(50, getInt("overlapFrames"))
            assertTrue(getLong("maxTickMs") >= 0)
        }
    }

    @Test(timeout = 5000) fun stalledWriterDropsOldestAndNeverWaitsOnProducer() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        CallDiagnosticsRecorder(dir, "stall").use { recorder ->
            recorder.event("state") {
                entered.countDown()
                release.await()
            }
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                repeat(1000) { i ->
                    rx[0] = i.toShort()
                    recorder.frame(i.toLong(), rx, tx, 0f, 0f, null)
                }
            } finally {
                release.countDown()
            }
        }
        val wav = ByteBuffer.wrap(dir.resolve("stall.wav").readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(128 * FRAME * 4, wav.getInt(40))
        assertEquals(872, wav.getShort(44).toInt())
        assertEquals(999, wav.getShort(44 + 127 * FRAME * 4).toInt())
        val lost = JSONObject(dir.resolve("stall.jsonl").readLines().last())
        assertEquals("recorder", lost.getString("type"))
        assertEquals(872, lost.getInt("lostRecords"))
    }

    @Test fun audioLimitKeepsTheTimeline() {
        CallDiagnosticsRecorder(dir, "long", maxAudioFrames = 2).use { recorder ->
            repeat(5) { recorder.frame(it.toLong(), rx, tx, 0f, 0f, null) }
            recorder.event("end")
        }
        assertEquals(44 + 2L * FRAME * 4, dir.resolve("long.wav").length())
        val events = dir.resolve("long.jsonl").readLines().map { JSONObject(it) }
        assertEquals(listOf("end", "recorder"), events.map { it.getString("type") })
        assertTrue(events.last().getBoolean("audioTruncated"))
    }
}
