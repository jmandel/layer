package dev.mandel.layer.helm

import android.os.ParcelFileDescriptor
import java.io.File
import java.io.InputStream
import java.util.UUID

/** Handles never carry a path. Each chat has a separate namespace, including after restart. */
internal class ScratchFiles(private val root: File) {
    private fun folder(chat: String) = File(root, UUID.nameUUIDFromBytes(chat.toByteArray()).toString())

    @Synchronized fun sweep(now: Long = System.currentTimeMillis()) {
        root.listFiles()?.forEach { dir ->
            dir.listFiles()?.filter { now - it.lastModified() > 86_400_000 }?.forEach { it.delete() }
            dir.delete()
        }
    }

    @Synchronized fun delete(chat: String) { folder(chat).deleteRecursively() }

    fun save(chat: String, input: InputStream, checkActive: () -> Unit): String {
        val dir = folder(chat)
        val handle = UUID.randomUUID().toString()
        dir.mkdirs()
        val temp = File(dir, ".$handle")
        try {
            temp.outputStream().use { out ->
                val buffer = ByteArray(65536)
                var size = 0L
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    size += count
                    require(size <= 64L shl 20) { "Scratch file exceeds 64 MiB" }
                    out.write(buffer, 0, count)
                }
            }
            synchronized(this) {
                checkActive()
                val files = dir.listFiles().orEmpty().filterNot { it.isHidden }
                require(files.size < 16 && files.sumOf { it.length() } + temp.length() <= 128L shl 20) {
                    "Chat binary scratch is full"
                }
                check(temp.renameTo(File(dir, handle)))
            }
            return handle
        } finally { temp.delete() }
    }

    @Synchronized fun open(chat: String, handle: String): ParcelFileDescriptor {
        require(UUID.fromString(handle).toString() == handle)
        val file = File(folder(chat), handle)
        check(file.isFile && System.currentTimeMillis() - file.lastModified() <= 86_400_000) { "Unknown or expired file" }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }
}
