package dev.mandel.layer.client.inference

import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject

const val TYPE_AUDIO_IN = 1
const val TYPE_AUDIO_IN_EOF = 2
const val TYPE_CONTROL = 3
const val TYPE_AUDIO_OUT = 10
const val TYPE_FLUSH = 11
const val TYPE_TURN_END = 12
const val TYPE_EVENT = 13
private const val MAX_PAYLOAD = 256 * 1024

class LiveVoicePacket(
    val type: Int,
    val epoch: Long = 0,
    val seq: Long = 0,
    val payload: ByteArray = byteArrayOf(),
) {
    init {
        require(type in 0..255 && payload.size <= MAX_PAYLOAD)
    }

    fun event(): LiveVoiceEvent {
        require(type == TYPE_EVENT)
        val o = JSONObject(payload.decodeToString())
        return requireNotNull(LiveVoiceWire.decodeEventPayload(o.getString("type"), o.getString("json")))
    }

    companion object {
        fun event(event: LiveVoiceEvent): LiveVoicePacket {
            val (type, json) = LiveVoiceWire.encodeEventPayload(event)
            val envelope = JSONObject().put("type", type).put("json", json)
            return LiveVoicePacket(TYPE_EVENT, payload = envelope.toString().encodeToByteArray())
        }
    }
}

/** One reader and one independent writer. Only EOF between packets is clean. */
class LiveVoiceChannel(input: InputStream, output: OutputStream) : Closeable {
    constructor(fd: ParcelFileDescriptor) : this(
        ParcelFileDescriptor.AutoCloseInputStream(fd), FileOutputStream(fd.fileDescriptor),
    )

    private val source = DataInputStream(input.buffered())
    private val target = DataOutputStream(output.buffered())

    fun read(): LiveVoicePacket? {
        val type = source.read()
        if (type < 0) return null
        val epoch = source.readLong()
        val seq = source.readLong()
        val length = source.readInt()
        require(length in 0..MAX_PAYLOAD)
        return LiveVoicePacket(type, epoch, seq, ByteArray(length).also { source.readFully(it) })
    }

    @Synchronized fun write(packet: LiveVoicePacket) {
        target.writeByte(packet.type)
        target.writeLong(packet.epoch)
        target.writeLong(packet.seq)
        target.writeInt(packet.payload.size)
        target.write(packet.payload)
        target.flush()
    }

    override fun close() {
        try {
            source.close()
        } finally {
            target.close()
        }
    }
}

/** Never evict commands or events. Only the socket writer can have a packet in flight. */
class LiveVoiceOutbox {
    private val pending = ArrayDeque<LiveVoicePacket>()
    private val available = Channel<Unit>(Channel.CONFLATED)
    private var inputFrames = 0

    @Synchronized fun enqueue(packet: LiveVoicePacket) {
        when (packet.type) {
            TYPE_AUDIO_IN -> {
                if (inputFrames == 50) pending.removeAt(pending.indexOfFirst { it.type == TYPE_AUDIO_IN })
                else inputFrames++
            }
            TYPE_FLUSH -> pending.removeAll { it.type == TYPE_AUDIO_OUT && it.epoch < packet.epoch }
        }
        pending.addLast(packet)
        available.trySend(Unit)
    }

    fun close() = available.close()

    suspend fun writeTo(channel: LiveVoiceChannel) {
        for (signal in available) {
            while (true) {
                val packet = synchronized(this) {
                    pending.removeFirstOrNull()?.also { if (it.type == TYPE_AUDIO_IN) inputFrames-- }
                } ?: break
                channel.write(packet)
            }
        }
    }
}
