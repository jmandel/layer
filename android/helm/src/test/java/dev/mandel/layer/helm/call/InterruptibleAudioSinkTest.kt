package dev.mandel.layer.helm.call

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class InterruptibleAudioSinkTest {
    @Test(timeout = 5000) fun offerAndCutDoNotWaitForPipe() {
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val out = object : OutputStream() {
            override fun write(b: Int) { blocked.countDown(); release.await() }
        }
        InterruptibleAudioSink(out).use { sink ->
            try {
                val chunk = AudioChunk(0, "a", pcm16k = ByteArray(640))
                sink.offer(chunk)
                assertTrue(blocked.await(2, TimeUnit.SECONDS))
                repeat(1000) { sink.offer(chunk) }
                assertEquals(0L, sink.cut(InterruptReason.BARGE_IN).playedMs)
                assertEquals(1L, sink.offer(chunk))
            } finally { release.countDown() }
        }
    }

    @Test fun sourceClockAndDrain() = runBlocking {
        val out = ByteArrayOutputStream()
        InterruptibleAudioSink(out).use { sink ->
            sink.offer(AudioChunk(0, "first", pcm16k = ByteArray(640)))
            repeat(3) { sink.offer(AudioChunk(0, "second", pcm16k = ByteArray(882), sampleRateHz = 44100)) }
            val receipt = withTimeout(3000) { sink.awaitDrained(0) }
            assertEquals(PlaybackReceipt(0, "second", 30, false), receipt)
            assertEquals(640 + 960, out.size())
            assertEquals(0f, sink.level.value, 0f)
        }
    }

    @Test fun interruptDiscardsBacklogAndFades() = runBlocking {
        val out = ByteArrayOutputStream()
        InterruptibleAudioSink(out).use { sink ->
            sink.offer(AudioChunk(0, "active", pcm16k = ByteArray(320000) { 40 }))
            sink.offer(AudioChunk(0, "next", pcm16k = ByteArray(32000)))
            withTimeout(3000) { sink.level.first { it > 0 } }
            val receipt = sink.cut(InterruptReason.BARGE_IN)
            assertTrue(receipt.truncated)
            assertEquals("active", receipt.itemId)
            assertTrue(receipt.playedMs in 20L..9980L)
            assertEquals(0L, receipt.playedMs % 20)
            assertEquals(receipt, sink.awaitDrained(0))
            sink.offer(AudioChunk(1, "fresh", pcm16k = ByteArray(640)))
            assertEquals(20L, withTimeout(3000) { sink.awaitDrained(1) }.playedMs)
            val bytes = out.toByteArray()
            assertEquals(0, bytes.sample(bytes.size / 2 - 321))
            assertTrue(bytes.size < 320000)
        }
    }
}
