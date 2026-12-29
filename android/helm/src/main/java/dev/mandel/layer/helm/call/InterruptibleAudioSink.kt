package dev.mandel.layer.helm.call

import java.io.Closeable
import java.io.OutputStream
import kotlin.concurrent.thread
import kotlin.math.roundToLong
import kotlin.math.sqrt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal fun ByteArray.sample(index: Int): Int =
    (this[index * 2].toInt() and 255) or (this[index * 2 + 1].toInt() shl 8)

internal fun ByteArray.putSample(index: Int, sample: Int) {
    this[index * 2] = sample.toByte()
    this[index * 2 + 1] = (sample shr 8).toByte()
}

/** One writer owns the stream. No stream operation, copying or resampling holds the queue lock.
 * Receipts measure source time submitted to the transport, which has no hardware playback clock.
 * Offer transfers ownership of the byte array. */
class InterruptibleAudioSink(private val txOut: OutputStream) : Closeable {
    private val lock = Object()
    private val queue = ArrayDeque<AudioChunk>()
    private val receipts = linkedMapOf<Long, PlaybackReceipt>()
    private val meter = MutableStateFlow(0f)
    val level: StateFlow<Float> = meter
    @Volatile var generation = 0L
        private set
    private var closed = false
    private var pending = 0
    private var drain = CompletableDeferred<PlaybackReceipt>()
    private var fade: Int? = null
    private var last = 0
    private var item: String? = null
    private val offered = mutableMapOf<String, Double>()
    internal fun offeredMs(id: String): Double = synchronized(lock) { offered[id] ?: 0.0 }
    private val durations = mutableMapOf<String, Double>()
    private val writer = thread(name = "helm-call-tx", isDaemon = true) {
        try {
            pump()
        } catch (e: Exception) {
            synchronized(lock) {
                if (!closed) {
                    closed = true
                    queue.clear()
                    meter.value = 0f
                    drain.completeExceptionally(e)
                }
            }
        } finally {
            runCatching { txOut.close() }
        }
    }

    fun offer(chunk: AudioChunk): Long = synchronized(lock) {
        check(!closed)
        require(chunk.sampleRateHz > 0 && chunk.pcm16k.size % 2 == 0)
        if (chunk.generation == generation && chunk.pcm16k.isNotEmpty()) {
            if (pending++ == 0) {
                drain = CompletableDeferred()
                item = chunk.itemId
            }
            offered[chunk.itemId] = (offered[chunk.itemId] ?: 0.0) + chunk.pcm16k.size * 500.0 / chunk.sampleRateHz
            queue.addLast(chunk)
            lock.notifyAll()
        }
        generation
    }

    private fun receipt(reason: InterruptReason? = null) = PlaybackReceipt(
        generation, item ?: queue.firstOrNull()?.itemId,
        ((item?.let { durations[it] } ?: 0.0) + 1e-7).toLong(), reason != null, reason,
    )

    fun cut(reason: InterruptReason): PlaybackReceipt = synchronized(lock) {
        val result = receipt(reason)
        receipts[generation] = result
        generation++
        if (receipts.size > 128) receipts.remove(receipts.keys.first())
        queue.clear()
        pending = 0
        durations.clear()
        offered.clear()
        item = null
        fade = last
        last = 0
        meter.value = 0f
        drain.complete(result)
        lock.notifyAll()
        result
    }

    suspend fun awaitDrained(generation: Long): PlaybackReceipt {
        val deferred = synchronized(lock) {
            receipts[generation]?.let { return it }
            require(generation == this.generation)
            if (pending == 0) return receipt()
            drain
        }
        return deferred.await()
    }

    private fun pump() {
        while (true) {
            val tail: Int?
            val chunk: AudioChunk?
            synchronized(lock) {
                while (!closed && fade == null && queue.isEmpty()) lock.wait()
                if (closed) return
                tail = fade
                fade = null
                chunk = if (tail == null) queue.removeFirst() else null
                if (chunk != null) item = chunk.itemId
            }
            if (tail != null) {
                val frame = ByteArray(640)
                repeat(320) { frame.putSample(it, tail * (319 - it) / 320) }
                txOut.write(frame)
            }
            if (chunk != null) play(chunk)
        }
    }

    private fun play(chunk: AudioChunk) {
        val source = chunk.pcm16k
        val count = source.size / 2
        val duration = count * 1000.0 / chunk.sampleRateHz
        val previous = synchronized(lock) { durations[chunk.itemId] ?: 0.0 }
        // Round cumulative boundaries so fractional samples do not accumulate between chunks.
        val length = ((previous + duration) * 16).roundToLong() - (previous * 16).roundToLong()
        var pos = 0L
        while (pos < length && generation == chunk.generation) {
            val n = minOf(320L, length - pos).toInt()
            val frame = ByteArray(n * 2)
            var energy = 0.0
            repeat(n) { i ->
                val x = (pos + i) * count.toDouble() / length
                val j = x.toInt()
                val a = source.sample(j)
                val b = source.sample(minOf(j + 1, count - 1))
                val value = (a + (b - a) * (x - j)).toInt()
                frame.putSample(i, value)
                energy += value.toDouble() * value
            }
            if (generation != chunk.generation) return
            val deadline = System.nanoTime() + n * 62_500L
            txOut.write(frame)
            pos += n
            synchronized(lock) {
                if (generation != chunk.generation) return
                item = chunk.itemId
                durations[chunk.itemId] = previous + duration * pos / length
                last = frame.sample(n - 1)
                meter.value = (sqrt(energy / n) / 32768).toFloat()
                while (generation == chunk.generation) {
                    val left = deadline - System.nanoTime()
                    if (left <= 0) break
                    lock.wait(left / 1_000_000, (left % 1_000_000).toInt())
                }
            }
        }
        synchronized(lock) {
            if (generation != chunk.generation) return
            durations[chunk.itemId] = previous + duration
            if (--pending == 0) {
                meter.value = 0f
                drain.complete(receipt())
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            cut(InterruptReason.HANGUP)
        }
        writer.interrupt()
        txOut.close()
    }
}
