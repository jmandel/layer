package dev.mandel.layer.helm.call

import java.io.Closeable
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay

internal fun ByteArray.sample(index: Int): Int =
    (this[index * 2].toInt() and 255) or (this[index * 2 + 1].toInt() shl 8)

internal fun ByteArray.putSample(index: Int, sample: Int) {
    this[index * 2] = sample.toByte()
    this[index * 2 + 1] = (sample shr 8).toByte()
}

internal const val FRAME = 320
private const val MAX_SAMPLES = 1_920_000 // 120 seconds at 16 kHz

internal fun ShortArray.rms(): Float {
    var energy = 0L
    for (s in this) energy += s.toLong() * s
    return (sqrt(energy.toDouble() / size) / 32768).toFloat()
}

internal fun ShortArray.encode(bytes: ByteArray) {
    for (i in indices) bytes.putSample(i, this[i].toInt())
}

// Integer phase and the preceding sample survive arbitrary callback boundaries.
internal class MonoResampler {
    private var rate = 0
    private var phase = 0L
    private var previous = 0

    fun convert(bytes: ByteArray, hz: Int): ByteArray {
        if (hz == 16000 || bytes.isEmpty()) return bytes
        if (hz != rate) {
            rate = hz
            phase = 0
            previous = bytes.sample(0)
        }
        val count = bytes.size / 2
        val out = ByteArray(((phase + count * 16000L) / hz).toInt() * 2)
        var pos = 0
        repeat(count) { i ->
            val sample = bytes.sample(i)
            phase += 16000
            while (phase >= hz) {
                phase -= hz
                out.putSample(pos++, sample - ((sample - previous) * phase / 16000).toInt())
            }
            previous = sample
        }
        return out
    }
}

data class PlayoutStats(
    val pulledFrames: Long, val underrunFrames: Long, val cutEvents: Long,
    val overflowSamples: Long, val bufferedSamples: Int,
)

/** A single consumer advances the sample clock. A drain marks the tail at the time of the request. */
class InterruptibleAudioSink(private val prebufferFrames: Int = 3) : Closeable {
    init { require(prebufferFrames >= 0) }

    private class Item(val id: String) {
        var offered = 0L
        var played = 0L
        val resampler = MonoResampler()
    }

    private class Span(val item: Item, var remaining: Int) {
        var next: Span? = null
        var end = false
        var drain: CompletableDeferred<PlaybackReceipt>? = null
    }

    private val lock = Any()
    private var pcm = ShortArray(64_000)
    private var read = 0
    private var buffered = 0
    private var head: Span? = null
    private var tail: Span? = null
    private var current: Item? = null
    private var items = mutableMapOf<String, Item>()
    private val cuts = linkedMapOf<Long, PlaybackReceipt>()
    private var cancellation = CompletableDeferred<PlaybackReceipt>()
    private var closed = false
    private var playing = false
    private var expecting = false
    private var waited = 0
    private var last = 0
    private var fade = 0
    private var pulled = 0L
    private var underruns = 0L
    private var overflow = 0L
    @Volatile var generation = 0L
        private set
    @Volatile var rmsLevel = 0f
        private set
    @Volatile internal var onFirstPcm: (() -> Unit)? = null
    internal var onCut: ((PlaybackReceipt) -> Unit)? = null
    val stats get() = synchronized(lock) { PlayoutStats(pulled, underruns, generation, overflow, buffered) }

    internal fun offeredMs(id: String) = synchronized(lock) { (items[id]?.offered ?: 0L) / 16.0 }

    private fun grow(required: Int) {
        var capacity = pcm.size
        while (capacity < required) capacity = minOf(capacity * 2, MAX_SAMPLES)
        val expanded = ShortArray(capacity)
        val first = minOf(buffered, pcm.size - read)
        pcm.copyInto(expanded, 0, read, read + first)
        pcm.copyInto(expanded, first, 0, buffered - first)
        pcm = expanded
        read = 0
    }

    fun availableSamples(): Int = synchronized(lock) { MAX_SAMPLES - buffered }

    internal suspend fun offerPcm(expected: Long, itemId: String, bytes: ByteArray) {
        while (generation == expected && availableSamples() < bytes.size / 2) delay(20L)
        if (offer(AudioChunk(expected, itemId, pcm16k = bytes)) != expected)
            throw CancellationException("Playback cut")
    }

    fun offer(chunk: AudioChunk): Long = synchronized(lock) {
        if (closed || chunk.generation != generation) return generation
        require(chunk.sampleRateHz > 0 && chunk.pcm16k.size % 2 == 0)
        val item = items.getOrPut(chunk.itemId) { Item(chunk.itemId) }
        val bytes = item.resampler.convert(chunk.pcm16k, chunk.sampleRateHz)
        val count = bytes.size / 2
        val n = minOf(count, MAX_SAMPLES - buffered)
        item.offered += n
        if (buffered + n > pcm.size) grow(buffered + n)
        if (n < count) {
            if (overflow == 0L) java.util.logging.Logger.getLogger("HelmCall")
                .warning("Playout exceeded 120 seconds, dropping ${count - n} samples")
            overflow += count - n
        }
        if (n > 0) {
            onFirstPcm?.let { onFirstPcm = null; it() }
            var write = (read + buffered) % pcm.size
            repeat(n) {
                pcm[write++] = bytes.sample(it).toShort()
                if (write == pcm.size) write = 0
            }
            buffered += n
            val lastSpan = tail
            if (lastSpan != null && lastSpan.item === item && !lastSpan.end && lastSpan.drain == null) {
                lastSpan.remaining += n
            } else {
                val span = Span(item, n)
                if (lastSpan == null) {
                    head = span
                    current = item
                } else lastSpan.next = span
                tail = span
            }
        }
        if (chunk.endOfTurn && (tail == null || tail?.item === item)) {
            tail?.end = true
            if (tail == null) {
                expecting = false
                playing = false
            }
        }
        generation
    }

    private fun receipt(reason: InterruptReason? = null): PlaybackReceipt {
        val item = current
        return PlaybackReceipt(generation, item?.id, (item?.played ?: 0L) / 16, reason != null, reason)
    }

    fun pull(dst: ShortArray): Boolean = synchronized(lock) {
        pulled++
        var pos = 0
        if (fade != 0) {
            pos = minOf(dst.size, FRAME)
            repeat(pos) { dst[it] = (fade * (FRAME - 1 - it) / FRAME).toShort() }
            fade = 0
        } else {
            if (buffered > 0 && !playing &&
                (buffered >= prebufferFrames * FRAME || tail?.end == true || waited++ >= prebufferFrames)) {
                playing = true
                waited = 0
            }
            while (playing && pos < dst.size && buffered > 0) {
                val span = head!!
                val n = minOf(span.remaining, dst.size - pos, pcm.size - read)
                pcm.copyInto(dst, pos, read, read + n)
                read = (read + n) % pcm.size
                pos += n
                buffered -= n
                span.remaining -= n
                current = span.item
                span.item.played += n
                expecting = !span.end || span.remaining > 0
                if (span.remaining == 0) {
                    head = span.next
                    if (head == null) tail = null
                    span.drain?.complete(receipt())
                }
            }
            if (pos < dst.size && expecting) underruns++
            if (pos < dst.size || buffered == 0 && !expecting) playing = false
        }
        dst.fill(0, pos)
        last = dst.last().toInt()
        rmsLevel = dst.rms()
        pos > 0
    }

    fun cut(reason: InterruptReason): PlaybackReceipt = synchronized(lock) {
        val result = receipt(reason)
        cuts[generation++] = result
        if (cuts.size > 128) cuts.remove(cuts.keys.first())
        head = null
        tail = null
        current = null
        items = mutableMapOf()
        buffered = 0
        playing = false
        expecting = false
        waited = 0
        fade = last
        rmsLevel = 0f
        val old = cancellation
        cancellation = CompletableDeferred()
        old.complete(result)
        onCut?.invoke(result)
        result
    }

    suspend fun awaitDrained(generation: Long) = awaitDrainedOrCancelled(generation)

    suspend fun awaitDrainedOrCancelled(generation: Long): PlaybackReceipt {
        val marker: CompletableDeferred<PlaybackReceipt>
        val cancelled: CompletableDeferred<PlaybackReceipt>
        synchronized(lock) {
            cuts[generation]?.let { return it }
            require(generation == this.generation)
            val span = tail ?: return receipt()
            marker = span.drain ?: CompletableDeferred<PlaybackReceipt>().also { span.drain = it }
            cancelled = cancellation
        }
        return kotlinx.coroutines.selects.select {
            marker.onAwait { it }
            cancelled.onAwait { it }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            cut(InterruptReason.HANGUP)
        }
    }
}
