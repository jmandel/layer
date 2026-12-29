package dev.mandel.layer.helm.call

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class InterruptibleAudioSinkTest {
    private val frame = ShortArray(FRAME)

    @Test fun jitterPreservesEverySampleAcrossRingWrap() = runBlocking {
        val sink = InterruptibleAudioSink()
        var offered = 0
        var expected = 0
        fun sample(i: Int) = (i % 30000) + 1
        fun burst(n: Int, end: Boolean = false) {
            val pcm = ByteArray(n * 2)
            repeat(n) { pcm.putSample(it, sample(offered++)) }
            sink.offer(AudioChunk(0, "a", pcm16k = pcm, endOfTurn = end))
        }
        burst(250)
        assertFalse(sink.pull(frame))
        burst(710)
        repeat(1000) { tick ->
            if (tick < 997) {
                when (tick % 4) {
                    0 -> burst(if (tick == 996) FRAME else 777, tick == 996)
                    2 -> burst(503)
                }
            }
            assertTrue(sink.pull(frame))
            for (s in frame) assertEquals(sample(expected++), s.toInt())
        }
        assertEquals(offered, expected)
        assertEquals(PlaybackReceipt(0, "a", 20000, false), sink.awaitDrained(0))
        assertEquals(PlayoutStats(1001, 0, 0, 0, 0), sink.stats)
    }

    @Test fun cutCancelsPendingDrainAndRejectsStaleAudio() = runBlocking {
        val sink = InterruptibleAudioSink()
        val old = AudioChunk(0, "old", pcm16k = ByteArray(6400) { 40 })
        sink.offer(old)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { sink.awaitDrainedOrCancelled(0) }
        assertTrue(sink.pull(frame))
        assertFalse(pending.isCompleted)
        val last = frame.last().toInt()
        val cut = sink.cut(InterruptReason.BARGE_IN)
        assertEquals(PlaybackReceipt(0, "old", 20, true, InterruptReason.BARGE_IN), cut)
        assertEquals(cut, pending.await())
        assertEquals(cut, sink.awaitDrained(0))
        assertEquals(1L, sink.offer(old))
        sink.offer(AudioChunk(1, "fresh", pcm16k = ByteArray(320) { 1 }, endOfTurn = true))
        assertTrue(sink.pull(frame))
        repeat(FRAME) { assertEquals(last * (319 - it) / 320, frame[it].toInt()) }
        assertTrue(sink.pull(frame))
        repeat(FRAME) { assertEquals(if (it < 160) 257 else 0, frame[it].toInt()) }
        assertEquals(10L, sink.awaitDrained(1).playedMs)
        assertEquals(1L, sink.stats.cutEvents)
        assertFalse(sink.pull(frame))
    }

    @Test fun markerAndItemBoundariesSurviveFractionalSourceClock() = runBlocking {
        val sink = InterruptibleAudioSink(0)
        sink.offer(AudioChunk(0, "a", pcm16k = ByteArray(320)))
        val marker = async(start = CoroutineStart.UNDISPATCHED) { sink.awaitDrained(0) }
        repeat(1323) { sink.offer(AudioChunk(0, "b", pcm16k = ByteArray(2) { 2 }, sampleRateHz = 44100)) }
        assertFalse(marker.isCompleted)
        assertTrue(sink.pull(frame))
        assertEquals(PlaybackReceipt(0, "a", 10, false), marker.await())
        assertEquals(320, sink.stats.bufferedSamples)
        assertTrue(sink.pull(frame))
        assertEquals(PlaybackReceipt(0, "b", 30, false), sink.awaitDrained(0))
    }

    @Test fun boundedPrebufferUnderrunAndOverflow() {
        val sink = InterruptibleAudioSink()
        sink.offer(AudioChunk(0, "a", pcm16k = ByteArray(640)))
        repeat(3) { assertFalse(sink.pull(frame)) }
        assertTrue(sink.pull(frame))
        assertFalse(sink.pull(frame))
        assertEquals(1L, sink.stats.underrunFrames)
        sink.offer(AudioChunk(0, "a", pcm16k = ByteArray(480640)))
        assertEquals(320L, sink.stats.overflowSamples)
        assertEquals(240000, sink.stats.bufferedSamples)
    }
}
