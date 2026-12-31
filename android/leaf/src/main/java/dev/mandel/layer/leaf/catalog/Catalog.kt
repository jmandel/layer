package dev.mandel.layer.leaf.catalog

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.mandel.layer.leaf.LeafController
import dev.mandel.layer.leaf.core.digest
import dev.mandel.layer.leaf.db.*
import java.io.File
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.*
import okhttp3.*
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser

private object PrivateCache {
    private val key by lazy {
        val name = "leaf.catalog"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(name, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
        }.generateKey()
    }
    fun read(file: File) = runCatching {
        val bytes = file.readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(file.name.toByteArray())
        cipher.doFinal(bytes, 12, bytes.size - 12)
    }.getOrNull()
    fun write(file: File, value: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(file.name.toByteArray())
        val tmp = File.createTempFile("feed-", ".tmp", file.parentFile)
        try {
            tmp.writeBytes(cipher.iv + cipher.doFinal(value))
            check(tmp.renameTo(file))
        } finally { tmp.delete() }
    }
}

class SignIn : Exception()
class SlowDown : Exception()
internal fun request(url: String, connection: Connection, accept: String): Request {
    val link = secure(url)
    return Request.Builder().url(link).header("Accept", accept).apply {
        if (connection.user.isNotEmpty() && link.origin == connection.origin)
            header("Authorization", Credentials.basic(connection.user, connection.password))
    }.build()
}

private fun Response.readLimited(maxBytes: Int): ByteArray {
    val stream = requireNotNull(body).source()
    check(!stream.request(maxBytes.toLong() + 1))
    return stream.readByteArray()
}

class Catalog(private val c: LeafController) {
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
    private val waitUntil = ConcurrentHashMap<String, Long>()
    private fun file(id: String) = File(c.app.filesDir, "catalog-" + digest(id))
    fun connect(source: Source): Connection? {
        val data = PrivateCache.read(file(source.id))
        if (data != null) {
            val json = JSONObject(data.decodeToString())
            return Connection(json.getString("url"), json.getString("user"), json.getString("password"))
        }
        return source.endpoint.takeIf { it.isNotEmpty() }?.let { Connection(it) }
    }
    fun save(source: Source, connection: Connection, share: Boolean) {
        PrivateCache.write(file(source.id), JSONObject().put("url", connection.url).put("user", connection.user)
            .put("password", connection.password).toString().toByteArray())
        if (source.id !in defaults.map { it.id }) c.db.write(collection = CATALOG) {
            c.db.change(Key(CATALOG, source.id), mapOf("name" to source.name, "origin" to connection.origin,
                "endpoint" to if (share && publicUrl(connection.url)) connection.url else ""))
        }
    }
    fun sources() = defaults + c.db.rows(CATALOG).mapNotNull {
        val origin = it.fields["origin"] ?: return@mapNotNull null
        val url = it.fields["endpoint"].orEmpty()
        Source(it.key.id, it.fields["name"] ?: return@mapNotNull null, origin,
            if (publicUrl(url) && secure(url).origin == origin) url else "")
    }

    internal suspend fun get(url: String, connection: Connection, accept: String, etag: String? = null): Response {
        var target = url
        repeat(6) {
            currentCoroutineContext().ensureActive()
            val req = request(target, connection, accept).newBuilder().apply {
                if (etag != null && target == url) header("If-None-Match", etag)
            }.build()
            val response = client.newCall(req).execute()
            if (response.isSuccessful || response.code == 304) return response
            response.use {
                if (it.code == 401 || it.code == 403) throw SignIn()
                check(it.isRedirect)
                target = requireNotNull(req.url.resolve(requireNotNull(it.header("Location")))).toString()
            }
        }
        error("Too many redirects")
    }

    suspend fun page(url: String, conn: Connection, refresh: Boolean, allowCache: Boolean = true): CatalogPage {
        val id = digest(conn.url + "\n" + conn.user + "\n" + url)
        val cache = File(c.app.cacheDir, "feed-$id")
        val bytes = if (allowCache) PrivateCache.read(cache) else null
        val header = bytes?.indexOf(10.toByte()) ?: -1
        val meta = if (header > 0) JSONObject(bytes!!.decodeToString(0, header)) else null
        fun cached() = parsePage(bytes!!.copyOfRange(header + 1, bytes.size), meta!!.getString("base"))
        if (meta != null && !refresh) return cached().copy(cached = true)
        if ((waitUntil[conn.origin] ?: 0) > System.currentTimeMillis()) throw SlowDown()
        try {
            return get(url, conn, "application/opds+json, application/atom+xml, application/json, application/xml",
                meta?.optString("etag")?.takeIf { it.isNotBlank() }).use { response ->
                if (response.code == 304) return@use cached()
                require(response.body?.contentType()?.subtype != "html")
                val body = response.readLimited(4 * 1024 * 1024)
                val base = response.request.url.toString()
                val page = parsePage(body, base)
                val info = JSONObject().put("etag", response.header("ETag")).put("base", base)
                runCatching { PrivateCache.write(cache, (info.toString() + "\n").toByteArray() + body) }
                page
            }
        } catch (e: java.io.IOException) {
            waitUntil[conn.origin] = System.currentTimeMillis() + 3000
            throw e
        }
    }

    suspend fun search(base: String, search: String, conn: Connection, query: String): String {
        if ('{' in search) return searchUrl(base, search, query)
        return get(search, conn, "application/opensearchdescription+xml").use { response ->
            val doc = Jsoup.parse(response.readLimited(128 * 1024).decodeToString(), "", Parser.xmlParser())
            val template = doc.select("[template]").first {
                it.attr("type").contains("atom") || it.attr("type").contains("opds")
            }.attr("template")
            searchUrl(response.request.url.toString(), template, query)
        }
    }

    suspend fun cover(url: String, conn: Connection): Bitmap? = runCatching {
        get(url, conn, "image/*").use {
            val raw = it.readLimited(1024 * 1024)
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, options)
            options.inSampleSize = maxOf(1, maxOf(options.outHeight, options.outWidth) / 256)
            options.inJustDecodeBounds = false
            BitmapFactory.decodeByteArray(raw, 0, raw.size, options)
        }
    }.getOrNull()

    fun download(url: String, title: String, conn: Connection, source: String) = c.transfer {
        get(url, conn, "application/epub+zip, application/pdf, application/octet-stream").use { response ->
            val body = requireNotNull(response.body)
            require(body.contentType()?.subtype != "html")
            c.importer.import(body.byteStream(), title, body.contentLength(), source = source) { c.transfer.value = it }
            c.message("Added to your library")
        }
    }
}
