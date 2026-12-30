package dev.mandel.layer.helm.call

import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.inference.VoiceReference
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/** The session owns the unlinked file. Each Binder submission owns only its duplicate. */
internal class VoiceClip private constructor(private val file: RandomAccessFile) : Closeable {
    val id = UUID.randomUUID().toString()

    @Synchronized fun dup() = ParcelFileDescriptor.dup(file.fd)
    @Synchronized override fun close() = file.close()

    companion object {
        fun create(directory: File, pcm16k: ByteArray): VoiceClip {
            require(pcm16k.size in VoiceReference.MIN_BYTES..VoiceReference.MAX_BYTES && pcm16k.size % 2 == 0)
            val path = File.createTempFile("voice-", ".pcm", directory)
            val file = RandomAccessFile(path, "rw")
            try {
                check(path.delete()) { "Could not unlink voice recording." }
                file.write(pcm16k)
                return VoiceClip(file)
            } catch (t: Throwable) {
                file.close()
                throw t
            }
        }
    }
}
