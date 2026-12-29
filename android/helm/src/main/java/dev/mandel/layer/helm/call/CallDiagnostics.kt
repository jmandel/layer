package dev.mandel.layer.helm.call

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

internal fun <T> dropOldest(capacity: Int) = Channel<T>(capacity, BufferOverflow.DROP_OLDEST)

internal class StereoWavRecorder(file: File) : AutoCloseable {
    private val out = RandomAccessFile(file, "rw")
    private val bytes = ByteArray(FRAME * 4)

    init {
        out.setLength(0)
        out.write(ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(0).put("WAVEfmt ".toByteArray()).putInt(16)
            putShort(1).putShort(2).putInt(16000).putInt(64000).putShort(4).putShort(16)
            put("data".toByteArray()).putInt(0)
        }.array())
    }

    fun write(rx: ShortArray, tx: ShortArray) {
        for (i in rx.indices) {
            bytes.putSample(i * 2, rx[i].toInt())
            bytes.putSample(i * 2 + 1, tx[i].toInt())
        }
        out.write(bytes)
    }

    override fun close() {
        out.use {
            val length = it.length().toInt()
            it.seek(4)
            it.writeInt(Integer.reverseBytes(length - 8))
            it.seek(40)
            it.writeInt(Integer.reverseBytes(length - 44))
        }
    }
}

internal class CallDiagnosticsRecorder(dir: File, id: String) : AutoCloseable {
    private sealed interface Record
    private class Audio(val rx: ShortArray, val tx: ShortArray) : Record
    private class Event(val seq: Long, val ms: Long, val type: String, val fields: JSONObject.() -> Unit) : Record
    private val queue = dropOldest<Record>(128)
    private val start = System.nanoTime()
    @Volatile private var sequence = 0L
    private var overlap = 0L

    init { require(id.matches(Regex("[a-zA-Z0-9_-]+"))) }

    private val writer = thread(isDaemon = true, name = "helm-call-record") {
        try {
            dir.mkdirs()
            StereoWavRecorder(File(dir, "$id.wav")).use { wav ->
                File(dir, "$id.jsonl").bufferedWriter().use { log ->
                    dir.listFiles().orEmpty().filter { it.extension == "wav" && it.nameWithoutExtension != id }
                        .sortedByDescending { it.lastModified() }.drop(9).forEach {
                            it.delete()
                            File(dir, "${it.nameWithoutExtension}.jsonl").delete()
                        }
                    runBlocking {
                        for (record in queue) when (record) {
                            is Audio -> wav.write(record.rx, record.tx)
                            is Event -> {
                                log.write(JSONObject().put("seq", record.seq).put("tMs", record.ms)
                                    .put("type", record.type).apply(record.fields).toString())
                                log.newLine()
                                if (record.type == "stats") log.flush()
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Storage is optional. A write failure must never end the call.
            queue.cancel()
        }
    }

    fun event(type: String, fields: JSONObject.() -> Unit) {
        queue.trySend(Event(sequence, (System.nanoTime() - start) / 1_000_000, type, fields))
    }

    fun frame(seq: Long, rx: ShortArray, tx: ShortArray, rxRms: Float, txRms: Float, stats: PlayoutStats?) {
        sequence = seq
        queue.trySend(Audio(rx.copyOf(), tx.copyOf()))
        if (rxRms > .012f && txRms > .012f) overlap++
        if (stats != null) {
            val both = overlap
            event("stats") {
                put("underruns", stats.underrunFrames).put("overflows", stats.overflowSamples)
                put("bufferedMs", stats.bufferedSamples / 16).put("rxRms", rxRms.toDouble())
                put("txRms", txRms.toDouble()).put("overlapFrames", both)
            }
        }
    }

    override fun close() {
        queue.close()
        writer.join()
    }
}
