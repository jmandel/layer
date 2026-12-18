package dev.mandel.layer.remote

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Binary frame wire format shared byte-for-byte with Go's `core/agentdoor/wire.go`
 * and the uid 2000 helper (`AgentHelperMain.java`):
 *   [type:1][streamID:4 BE][length:4 BE][payload:length]
 */
data class DoorFrame(
    val type: Byte,
    val streamId: Int,
    val payload: ByteArray = ByteArray(0),
) {
    companion object {
        const val UPGRADE_PROTOCOL = "layer-agent-door/1"
        const val PROTOCOL_VERSION = 1
        const val MAX_PAYLOAD = 1 shl 20 // 1 MiB per frame

        const val TYPE_HELLO: Byte = 0x01
        const val TYPE_AUTH: Byte = 0x01 // Same opcode on local helper socket before REQ_OPEN
        const val TYPE_STATUS: Byte = 0x02
        const val TYPE_PING: Byte = 0x03
        const val TYPE_PONG: Byte = 0x04
        const val TYPE_REQ_OPEN: Byte = 0x10
        const val TYPE_STDIN: Byte = 0x11
        const val TYPE_STDIN_EOF: Byte = 0x12
        const val TYPE_STDOUT: Byte = 0x13
        const val TYPE_STDERR: Byte = 0x14
        const val TYPE_CLOSE: Byte = 0x15
        const val TYPE_CANCEL: Byte = 0x16

        @Throws(IOException::class)
        fun read(input: DataInputStream): DoorFrame {
            val type = input.readByte()
            val streamId = input.readInt()
            val len = input.readInt()
            if (len < 0 || len > MAX_PAYLOAD) {
                throw IOException("invalid frame length: $len")
            }
            val payload = ByteArray(len)
            if (len > 0) input.readFully(payload)
            return DoorFrame(type, streamId, payload)
        }

        @Throws(IOException::class)
        fun write(out: OutputStream, frame: DoorFrame) {
            val len = frame.payload.size
            if (len > MAX_PAYLOAD) throw IOException("frame payload $len exceeds max $MAX_PAYLOAD")
            val hdr = ByteArray(9)
            hdr[0] = frame.type
            hdr[1] = (frame.streamId ushr 24).toByte()
            hdr[2] = (frame.streamId ushr 16).toByte()
            hdr[3] = (frame.streamId ushr 8).toByte()
            hdr[4] = frame.streamId.toByte()
            hdr[5] = (len ushr 24).toByte()
            hdr[6] = (len ushr 16).toByte()
            hdr[7] = (len ushr 8).toByte()
            hdr[8] = len.toByte()
            out.write(hdr)
            if (len > 0) out.write(frame.payload)
            out.flush()
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DoorFrame) return false
        return type == other.type && streamId == other.streamId && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var r = type.toInt()
        r = 31 * r + streamId
        r = 31 * r + payload.contentHashCode()
        return r
    }
}
