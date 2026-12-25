package dev.mandel.layer.helm.server

import java.io.File
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes

/** Check on both sides of Binder. A relative name always goes into the dedicated downloads folder. */
internal object Publish {
    const val SHARED = "/sdcard/Download/"
    const val LOCAL = "/data/local/tmp/helm/downloads/"
    const val MAX = 64L * 1024 * 1024

    fun path(input: String): String {
        val root = if (input.startsWith(SHARED)) SHARED else LOCAL
        val name = input.removePrefix(root)
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._ -]{0,199}")) && name.last() !in " ." && !name.equals("bin", true)) {
            "Use a simple filename under $LOCAL or $SHARED"
        }
        return root + name
    }

    @JvmStatic @Synchronized fun save(input: String, data: InputStream, bytes: Long, overwrite: Boolean) {
        val file = File(path(input))
        // /sdcard itself is Android's alias. Never follow a link beneath it or /data/local/tmp.
        val parent = file.parentFile!!
        if (file.path.startsWith(LOCAL)) directory(parent.parentFile!!.toPath())
        directory(parent.toPath())
        stage(file.toPath(), data, bytes, overwrite)
    }

    private fun directory(dir: Path) {
        if (!Files.exists(dir, NOFOLLOW_LINKS)) Files.createDirectory(dir)
        require(Files.isDirectory(dir, NOFOLLOW_LINKS))
    }

    internal fun stage(target: Path, data: InputStream, bytes: Long, overwrite: Boolean) {
        require(bytes in 1..MAX && Files.isDirectory(target.parent, NOFOLLOW_LINKS))
        val temp = Files.createTempFile(target.parent, ".helm-", ".part")
        try {
            Files.newOutputStream(temp, NOFOLLOW_LINKS, java.nio.file.StandardOpenOption.WRITE).use { out ->
                val buffer = ByteArray(32 * 1024)
                var left = bytes
                while (left > 0) {
                    val n = data.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                    require(n > 0)
                    out.write(buffer, 0, n)
                    left -= n
                }
                require(data.read() == -1)
            }
            require(Files.isRegularFile(temp, NOFOLLOW_LINKS) && Files.size(temp) == bytes)
            if (overwrite) {
                require(!Files.exists(target, NOFOLLOW_LINKS) || Files.isRegularFile(target, NOFOLLOW_LINKS))
                Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
            } else {
                try {
                    Files.createLink(target, temp)
                } catch (e: FileAlreadyExistsException) {
                    throw e
                } catch (e: Exception) {
                    // Emulated shared storage doesn't support hard links. Reserve exclusively before rename.
                    Files.createFile(target)
                    fun info() = Files.readAttributes(target, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    val key = info().fileKey()
                    fun reserved() = info().let { it.isRegularFile && it.size() == 0L && it.fileKey() == key }
                    try {
                        check(reserved())
                        Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
                    } catch (failure: Exception) {
                        if (reserved()) Files.delete(target)
                        throw failure
                    }
                }
            }
        } finally { Files.deleteIfExists(temp) }
    }
}
