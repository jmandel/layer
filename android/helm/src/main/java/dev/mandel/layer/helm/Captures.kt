package dev.mandel.layer.helm

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal const val CACHE = "helm-cache:"
private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
private const val SHELL = "com.android.shell"
private const val TTL = 1800000L
private const val AUTHORITY = "dev.mandel.layer.helm.files"

internal fun crop(at: JSONArray?, width: Int, height: Int): Rect {
    val bounds = Rect(0, 0, width, height)
    if (at == null) return bounds
    require(at.length() == 4)
    fun pixel(i: Int): Int {
        val n = at.get(i) as Number
        return n.toInt().also { require(it.toDouble() == n.toDouble()) { "Use integer screen pixels" } }
    }
    require(bounds.intersect(pixel(0), pixel(1), pixel(2), pixel(3)) && !bounds.isEmpty) { "Empty capture" }
    return bounds
}

internal suspend fun visiblePreview(status: () -> PreviewAvailability) {
    check(
        withTimeoutOrNull(1000) {
            while (true) {
                when (status()) {
                    PreviewAvailability.Visible -> return@withTimeoutOrNull true
                    PreviewAvailability.Unavailable -> return@withTimeoutOrNull false
                    PreviewAvailability.Unknown -> delay(40)
                }
            }
        } == true) {
            "Preview unavailable"
        }
}

private fun Bitmap.hasContent(): Boolean {
    val row = IntArray(width)
    for (y in 0 until height) {
        getPixels(row, 0, width, 0, y, width, 1)
        if (row.any { it ushr 24 != 0 && it and 0xffffff != 0 }) return true
    }
    return false
}

internal class Captures(
    private val app: Context,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis
) {
    private val directory = File(app.cacheDir, "captures/${UUID.randomUUID()}")

    private data class Shot(val file: File, val mime: String, val expires: Long, var granted: Uri? = null)

    private val shots = mutableMapOf<String, Shot>()
    var onChanged: () -> Unit = {}

    @Synchronized
    fun available(): List<File> = if (closed) emptyList() else shots.values.filter { it.expires > now() }.map { it.file }
    private var bytes = 0L
    private var count = 0
    private var closed = false

    @Synchronized
    fun save(frame: Bitmap, at: JSONArray?, options: JSONObject, valid: () -> Boolean): String {
        check(!closed && count < 16) { "Capture limit reached" }
        options.only("format", "quality")
        val format = if (options.has("format")) options.text("format") else "png"
        require(format in setOf("png", "jpeg"))
        val jpeg = format == "jpeg"
        val quality =
            if (options.has("quality")) {
                val n = options.get("quality") as Number
                require(jpeg && n.toInt() in 1..100 && n.toDouble() == n.toInt().toDouble())
                n.toInt()
            } else 92
        val r = crop(at, frame.width, frame.height)
        val image = Bitmap.createBitmap(frame, r.left, r.top, r.width(), r.height())
        check(image.hasContent()) { "Preview unavailable" }
        check(directory.mkdirs() || directory.isDirectory)
        check(directory.canonicalFile == directory.absoluteFile)
        val id = UUID.randomUUID().toString()
        val file = File(directory, id + if (jpeg) ".jpg" else ".png")
        val path = CACHE + id
        val partial = File(directory, "$id.tmp")
        try {
            partial.outputStream().use {
                check(image.compress(if (jpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG, quality, it))
            }
            val length = partial.length()
            check(length > 0 && bytes + length <= 32L * 1024 * 1024) { "Capture storage limit reached" }
            val shot = Shot(file, "image/$format", now() + TTL)
            check(valid()) { "Screen changed" }
            check(partial.renameTo(file))
            shots[path] = shot
            onChanged()
            bytes += length
            count++
            scope.launch {
                delay(TTL)
                remove(path)
            }
            return JSONObject()
                .put("path", path)
                .put("mime", shot.mime)
                .put("bytes", length)
                .put("expiresAt", shot.expires)
                .put("width", r.width())
                .put("height", r.height())
                .put("rect", JSONArray(listOf(r.left, r.top, r.right, r.bottom)))
                .toString()
        } finally {
            partial.delete()
        }
    }

    @Synchronized
    fun resolve(path: String): File {
        val shot = shots[path] ?: error("Unknown capture in this run")
        if (now() >= shot.expires) {
            remove(path)
            error("Capture expired")
        }
        check(!closed && shot.file.isFile && shot.file.canonicalFile == shot.file.absoluteFile) { "Capture unavailable" }
        return shot.file
    }

    @Synchronized
    fun share(path: String, args: JSONObject, launch: (Array<String>, String) -> String): String {
        args.only("target", "app", "action")
        val file = resolve(path)
        val shot = shots.getValue(path)
        val action = if (args.has("action")) args.text("action") else Intent.ACTION_VIEW
        require(action == Intent.ACTION_VIEW || action == Intent.ACTION_SEND)
        val name = args.text("app")
        val pkg =
            Apps.find(app, "")
                .filter { it.substringAfterLast(" = ") == name || it.substringBeforeLast(" = ").equals(name, true) }
                .map { it.substringAfterLast(" = ") }
                .distinct()
                .singleOrNull() ?: error("Specify one exact destination package")
        val uri = FileProvider.getUriForFile(app, AUTHORITY, file)
        val intent = Intent(action).setPackage(pkg)
        if (action == Intent.ACTION_VIEW) intent.setDataAndType(uri, shot.mime)
        else intent.setType(shot.mime).putExtra(Intent.EXTRA_STREAM, uri)
        val pm = app.packageManager
        val component =
            pm.queryIntentActivities(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                .map { it.activityInfo }
                .filter { it.exported && it.packageName == pkg }
                .map { ComponentName(pkg, it.name) }
                .distinct()
                .singleOrNull() ?: error("Choose an app with one matching destination")
        val shellUid = pm.getPackageUid(SHELL, 0)
        check(shellUid == 2000 && pkg != SHELL && pkg != app.packageName)
        val destinationUid = pm.getPackageUid(pkg, 0)
        val flags =
            listOf("-n", component.flattenToString(), "-a", action, "-t", shot.mime, "--grant-read-uri-permission") +
                if (action == Intent.ACTION_VIEW) listOf("-d", uri.toString()) else listOf("--eu", Intent.EXTRA_STREAM, uri.toString())
        shot.granted = uri
        try {
            app.grantUriPermission(pkg, uri, READ)
            app.grantUriPermission(SHELL, uri, READ)
            try {
                for (uid in listOf(shellUid, destinationUid)) {
                    check(app.checkUriPermission(uri, -1, uid, READ) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                }
                check(now() < shot.expires && launch(flags.toTypedArray(), pkg) == "opened")
            } finally {
                app.revokeUriPermission(SHELL, uri, READ)
            }
            return ""
        } catch (e: Exception) {
            remove(path)
            error("Could not share this capture")
        }
    }

    @Synchronized
    private fun remove(path: String) {
        val shot = shots.remove(path) ?: return
        onChanged()
        shot.granted?.let { runCatching { app.revokeUriPermission(it, READ) } }
        shot.file.delete()
        if (shots.isEmpty()) directory.delete()
    }

    @Synchronized
    fun close() {
        closed = true
        onChanged()
        for ((path, shot) in shots.toMap()) {
            if (shot.granted == null) remove(path)
            else
                scope.launch {
                    delay((shot.expires - now()).coerceIn(0, 60000))
                    remove(path)
                }
        }
    }

    companion object {
        fun sweep(app: Context) {
            val root = File(app.cacheDir, "captures")
            if (!root.isDirectory || Files.isSymbolicLink(root.toPath())) return
            Files.walk(root.toPath()).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { path ->
                    val file = path.toFile()
                    if (file.isFile && !Files.isSymbolicLink(path))
                        runCatching { app.revokeUriPermission(FileProvider.getUriForFile(app, AUTHORITY, file), READ) }
                    file.delete()
                }
            }
        }
    }
}
