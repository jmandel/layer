package dev.mandel.layer.leaf.db

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Size
import dev.mandel.layer.leaf.core.hex
import dev.mandel.layer.leaf.reader.Books
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.readium.r2.shared.publication.services.coverFitting

data class Transfer(val name: String, val bytes: Long = 0, val total: Long = -1)

class Importer(private val app: Context, private val db: LeafDb, private val books: Books = Books(app)) {

    suspend fun fromUri(uri: Uri, expected: String?, progress: (Transfer) -> Unit): String {
        require(uri.scheme == "content")
        val resolver = app.contentResolver
        val info = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null)?.use {
            if (it.moveToFirst()) (it.getString(0) ?: "Book") to it.getLong(1) else null
        } ?: ("Book" to -1L)
        return requireNotNull(resolver.openInputStream(uri)).use {
            import(it, info.first, info.second, expected, "", progress)
        }
    }

    suspend fun import(input: InputStream, name: String, size: Long, expected: String? = null,
                       source: String = "", progress: (Transfer) -> Unit = {}): String {
        db.dir.mkdirs()
        val staged = File.createTempFile("import-", ".part", db.dir)
        val art = File(staged.path + ".jpg")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            var bytes = 0L
            progress(Transfer(name, bytes, size))
            staged.outputStream().use { output ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buf)
                    if (count < 0) break
                    bytes += count
                    require(bytes <= 2L * 1024 * 1024 * 1024)
                    digest.update(buf, 0, count)
                    output.write(buf, 0, count)
                    progress(Transfer(name, bytes, size))
                }
            }
            val id = digest.digest().hex()
            if (expected != null && expected != id) throw EditionMismatch()
            if (db.file(id).isFile && db.library().any { it.id == id && it.local }) return id
            val magic = staged.inputStream().use { it.read(buf, 0, 5); String(buf, 0, 5) }
            if (magic.startsWith("PK")) checkArchive(staged) else require(magic == "%PDF-")
            val metadata = books.open(staged).use { book ->
                val meta = book.publication.metadata
                runCatching {
                    book.publication.coverFitting(Size(480, 720))?.let { image ->
                        art.outputStream().use { image.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                    }
                }
                mapOf("title" to (meta.title?.takeIf { it.isNotBlank() } ?: name.substringBeforeLast('.')).take(512),
                    "author" to meta.authors.joinToString { it.name }.take(512),
                    "format" to if (book.pdf == null) "EPUB" else "PDF",
                    "language" to meta.languages.firstOrNull().orEmpty(),
                    "added" to System.currentTimeMillis().toString(), "source" to source)
            }
            currentCoroutineContext().ensureActive()
            db.write {
                val key = Key(BOOK, id)
                val previous = db.get(key)
                if (!db.file(id).exists()) check(staged.renameTo(db.file(id)))
                if (art.length() > 0) art.renameTo(db.cover(id))
                execSQL("INSERT OR REPLACE INTO copy VALUES(?,?)", arrayOf<Any?>(id, bytes))
                if (previous == null || previous.removed) db.change(key, previous?.fields ?: metadata)
            }
            return id
        } finally {
            staged.delete()
            art.delete()
        }
    }

    private fun checkArchive(file: File) = ZipFile(file).use { zip ->
        require(zip.size() <= 50000 && zip.getEntry("META-INF/container.xml") != null)
        var total = 0L
        for (entry in zip.entries()) {
            require(!entry.name.startsWith('/') && ".." !in entry.name.split('/', '\\'))
            require(entry.size in 0..128L * 1024 * 1024)
            total += entry.size
            require(total <= 2L * 1024 * 1024 * 1024)
        }
    }
}

class EditionMismatch : Exception()
