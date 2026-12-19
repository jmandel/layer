package dev.mandel.layer.pods.art

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.LruCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Show and episode artwork, normalised once to a [SIZE]×[SIZE] square and kept
 * on disk (`cacheDir/art/<sha1>.webp`) and in a byte-bounded memory LRU.
 *
 * One cache serves Compose (`asImageBitmap()`) and home-screen widgets
 * (software bitmaps parcel straight into `RemoteViews`), so a widget never
 * decodes a 3000 px PNG and the list never refetches art it has drawn before.
 *
 *  - [peek]: memory only, never blocks (first frame of a row draws without flashing).
 *  - [load]: memory → disk → network, coalescing concurrent requests per URL.
 *  - [loadBlocking]: for widget / shortcut threads.
 *  - [prefetch]: disk-only warming after a refresh, so scrolling never waits.
 *
 * The originals are streamed to a temp file and decoded with `inSampleSize`,
 * so artwork of any size is handled without holding it in memory.
 */
class ArtworkCache private constructor(context: Context) {
    private val dir = File(context.applicationContext.cacheDir, "art").apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** LIFO concurrency gate for on-screen loads so rows visible after a fast fling load first (M13). */
    private val loadGate = LifoGate(permits = 4)
    private val inFlightLock = Any()
    private val inFlight = ConcurrentHashMap<String, LoadEntry>()
    /** Background disk warming ([prefetch]): its own narrow lane, so on-screen loads never wait behind it. */
    private val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelismCompat(PREFETCH_PARALLELISM))
    private val prefetching: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** URL → time of the last failure; retried after [RETRY_AFTER_MS]. */
    private val failed = ConcurrentHashMap<String, Long>()

    private class LoadEntry(
        val deferred: Deferred<Bitmap?>,
        val waiters: AtomicInteger,
        val activeCall: AtomicReference<Call?>,
    )

    private class LifoGate(permits: Int) {
        private val lock = Any()
        private var available = permits
        private val waiters = ArrayDeque<CompletableDeferred<Unit>>()

        suspend fun <T> withPermit(block: suspend () -> T): T {
            val waiter: CompletableDeferred<Unit>? = synchronized(lock) {
                if (available > 0) {
                    available--
                    null
                } else {
                    CompletableDeferred<Unit>().also { waiters.addLast(it) }
                }
            }
            if (waiter != null) {
                try {
                    waiter.await()
                } catch (e: CancellationException) {
                    waiter.cancel()
                    val removed = synchronized(lock) { waiters.remove(waiter) }
                    if (!removed && waiter.isCompleted && !waiter.isCancelled) {
                        release()
                    }
                    throw e
                }
            }
            return try {
                block()
            } finally {
                release()
            }
        }

        private fun release() {
            while (true) {
                val next = synchronized(lock) {
                    val w = waiters.removeLastOrNull()
                    if (w == null) {
                        available++
                        return
                    }
                    w
                }
                if (next.complete(Unit)) return
            }
        }
    }

    private val memory = object : LruCache<String, Bitmap>(memoryBudgetBytes()) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** Memory hit only; safe on the main thread. */
    fun peek(url: String?, size: Int = SIZE): Bitmap? = if (url.isNullOrBlank()) null else memory.get(key(url, size))

    /**
     * Memory → disk → network. Null when there is no art or it can't be fetched.
     * [size] is [SIZE] for rows, widgets and shortcuts; the full player asks for [LARGE].
     *
     * Cancellable and LIFO-prioritized: scrolling past a row cancels its unawaited load
     * (and active OkHttp call) so rows currently on screen load immediately (M13).
     */
    suspend fun load(url: String?, size: Int = SIZE): Bitmap? {
        if (url.isNullOrBlank()) return null
        val k = key(url, size)
        memory.get(k)?.let { return it }
        failed[url]?.let { if (System.currentTimeMillis() - it < RETRY_AFTER_MS) return null }
        val entry = synchronized(inFlightLock) {
            val existing = inFlight[k]
            if (existing != null && !existing.deferred.isCancelled) {
                existing.waiters.incrementAndGet()
                existing
            } else {
                val callRef = AtomicReference<Call?>(null)
                val waiters = AtomicInteger(1)
                lateinit var created: LoadEntry
                val deferred = scope.async {
                    try {
                        loadGate.withPermit {
                            currentCoroutineContext().ensureActive()
                            fetch(url, size, callRef)
                        }
                    } finally {
                        callRef.set(null)
                        synchronized(inFlightLock) {
                            if (inFlight[k] === created) inFlight.remove(k)
                        }
                    }
                }
                created = LoadEntry(deferred, waiters, callRef)
                inFlight[k] = created
                created
            }
        }
        var cancelled = false
        return try {
            entry.deferred.await()
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } finally {
            if (entry.waiters.decrementAndGet() <= 0 && cancelled) {
                synchronized(inFlightLock) {
                    if (inFlight[k] === entry && entry.waiters.get() <= 0) {
                        inFlight.remove(k)
                        entry.activeCall.getAndSet(null)?.cancel()
                        entry.deferred.cancel()
                    }
                }
            }
        }
    }

    /** For AppWidgetProvider / shortcut code running off the main thread. */
    fun loadBlocking(url: String?, timeoutMs: Long = 8_000): Bitmap? =
        if (url.isNullOrBlank()) null else peek(url) ?: runBlocking { withTimeoutOrNull(timeoutMs) { load(url) } }

    /** Disk directory backing cached WebP artwork files. */
    internal val cacheDirFile: File get() = dir

    /** Returns the cached disk file for [url] at [size] if already present, without I/O decode or network. */
    fun peekFile(url: String?, size: Int = TILE): File? {
        if (url.isNullOrBlank()) return null
        return fileFor(url, size).takeIf { it.exists() && it.length() > 0L }
    }

    /**
     * Returns a local WebP file for [url] at [size], fetching on demand with a strict [timeoutMs]
     * ceiling (cancelling the in-flight HTTP call on timeout) so slow CDNs never stall Android Auto.
     */
    fun getCachedFileBlocking(
        url: String?,
        size: Int = TILE,
        timeoutMs: Long = PROVIDER_TIMEOUT_MS,
    ): File? {
        if (url.isNullOrBlank()) return null
        peekFile(url, size)?.let { return it }
        val bmp = runBlocking {
            withTimeoutOrNull(timeoutMs) { load(url, size) }
        }
        peekFile(url, size)?.let { return it }
        if (bmp != null) {
            val file = fileFor(url, size)
            runCatching {
                val tmp = File(dir, file.name + ".part")
                tmp.outputStream().use { bmp.compress(WEBP, 88, it) }
                tmp.renameTo(file)
            }
            return file.takeIf { it.exists() && it.length() > 0L }
        }
        return null
    }

    private fun key(url: String, size: Int) = if (size == SIZE) url else "$size:$url"

    private fun fetch(url: String, size: Int, callRef: AtomicReference<Call?>): Bitmap? {
        val k = key(url, size)
        val file = fileFor(url, size)
        if (file.exists()) {
            BitmapFactory.decodeFile(file.path)?.let { memory.put(k, it); return it }
            file.delete() // unreadable: refetch
        }
        var wasCancelled = false
        val bmp = try {
            download(url, size, callRef)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            wasCancelled = callRef.get()?.isCanceled() == true
            null
        }
        if (bmp == null) {
            if (!wasCancelled) failed[url] = System.currentTimeMillis()
            return null
        }
        failed.remove(url)
        memory.put(k, bmp)
        runCatching {
            val tmp = File(dir, file.name + ".part")
            tmp.outputStream().use { bmp.compress(WEBP, 88, it) }
            tmp.renameTo(file)
        }
        return bmp
    }

    private fun download(url: String, size: Int, callRef: AtomicReference<Call?>): Bitmap? {
        val call = http.newCall(Request.Builder().url(url).build())
        dir.mkdirs()
        val tmp = File.createTempFile("art", ".src", dir)
        callRef.set(call)
        try {
            call.execute().use { r ->
                if (!r.isSuccessful) return null
                val body = r.body ?: return null
                body.byteStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
            }
            return decodeSquare(tmp, size)
        } finally {
            callRef.compareAndSet(call, null)
            tmp.delete()
        }
    }

    private fun fileFor(url: String, size: Int) = File(dir, sha1(url) + (if (size == SIZE) "" else "-$size") + ".webp")

    /** True once [url] at [size] is on disk (no decode, no network). */
    fun isOnDisk(url: String?, size: Int = SIZE): Boolean = !url.isNullOrBlank() && fileFor(url, size).exists()

    /**
     * Warm the disk ahead of scrolling: every URL missing at any of [sizes] is
     * downloaded once, decoded once per size, and written as WebP. Runs on its
     * own [PREFETCH_PARALLELISM]-wide lane so on-screen [load]s never queue
     * behind it, and never touches the memory LRU (so it can't evict what's
     * drawn). URLs already on disk, being loaded, already queued, or recently
     * failed are skipped, so calling it after every refresh is cheap.
     */
    fun prefetch(urls: Collection<String>, sizes: List<Int> = listOf(SIZE)): Job {
        val todo = urls.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .filter { url -> sizes.any { !fileFor(url, it).exists() } }
            .filter { url -> sizes.none { inFlight.containsKey(key(url, it)) } }
            .filter { url -> failed[url]?.let { System.currentTimeMillis() - it >= RETRY_AFTER_MS } ?: true }
            .filter { prefetching.add(it) }
            .toList()
        return prefetchScope.launch {
            for (url in todo) launch {
                try {
                    prefetchOne(url, sizes.filter { !fileFor(url, it).exists() })
                } finally {
                    prefetching.remove(url)
                }
            }
        }
    }

    private fun prefetchOne(url: String, sizes: List<Int>) {
        if (sizes.isEmpty()) return
        val tmp = try {
            dir.mkdirs()
            File.createTempFile("pre", ".src", dir)
        } catch (_: java.io.IOException) {
            // Cache storage may disappear or fill up between mkdirs and creation.
            return
        }
        try {
            val ok = runCatching {
                http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    val body = r.body
                    if (!r.isSuccessful || body == null) return@use false
                    body.byteStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    true
                }
            }.getOrDefault(false)
            if (!ok) { failed[url] = System.currentTimeMillis(); return }
            for (size in sizes) {
                val bmp = runCatching { decodeSquare(tmp, size) }.getOrNull() ?: run { failed[url] = System.currentTimeMillis(); return }
                runCatching {
                    val file = fileFor(url, size)
                    val part = File(dir, file.name + ".part")
                    part.outputStream().use { bmp.compress(WEBP, 88, it) }
                    part.renameTo(file)
                }
                bmp.recycle()
            }
            failed.remove(url)
        } finally {
            tmp.delete()
        }
    }

    /** Drop everything on disk (Settings → clear cache). */
    fun clear() {
        memory.evictAll()
        dir.listFiles()?.forEach { it.delete() }
    }

    companion object {
        /** Pixels per side: 64 dp at xxxhdpi is 256, widgets/rows draw ≤ 56 dp; 192 is crisp at both. */
        const val SIZE = 192
        /** Home tiles: ~120 dp squares (3 across a phone, 5 across an unfolded Fold) at up to xxhdpi. */
        const val TILE = 360
        /** The full player's art (about 66% of a phone's width). */
        const val LARGE = 720
        /** Strict on-demand fetch ceiling for ContentProvider / Android Auto artwork requests. */
        const val PROVIDER_TIMEOUT_MS = 5_000L
        private const val RETRY_AFTER_MS = 10 * 60_000L
        private const val PREFETCH_PARALLELISM = 3

        @Suppress("DEPRECATION")
        private val WEBP = if (android.os.Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP

        @Volatile private var instance: ArtworkCache? = null

        fun get(context: Context): ArtworkCache =
            instance ?: synchronized(this) { instance ?: ArtworkCache(context).also { instance = it } }

        private fun memoryBudgetBytes(): Int {
            // A 192² ARGB bitmap is 144 KiB; 24 MiB holds ~170 shows' art.
            val max = Runtime.getRuntime().maxMemory() / 12
            return minOf(max, 24L * 1024 * 1024).toInt()
        }

        private fun sha1(s: String): String =
            MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

        /** Decode with subsampling (never more than ~2× the target), then center-crop to [size]². */
        internal fun decodeSquare(file: File, size: Int = SIZE): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(minOf(w, h), size)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val src = BitmapFactory.decodeFile(file.path, opts) ?: return null
            // Never upscale: small originals stay their own size.
            return centerCrop(src, minOf(size, minOf(src.width, src.height))).also { if (it !== src) src.recycle() }
        }

        /** Largest power of two that keeps the short side ≥ [target]. */
        internal fun sampleSize(shortSide: Int, target: Int): Int {
            var s = 1
            while (shortSide / (s * 2) >= target) s *= 2
            return s
        }

        fun centerCrop(src: Bitmap, size: Int): Bitmap {
            if (src.width == size && src.height == size) return src
            val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val scale = size.toFloat() / minOf(src.width, src.height)
            val m = Matrix().apply {
                setScale(scale, scale)
                postTranslate((size - src.width * scale) / 2f, (size - src.height * scale) / 2f)
            }
            Canvas(out).drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            return out
        }

        /**
         * A copy with rounded corners ([fraction] of the side, 0.25 = the app's
         * rounded-25% squares), for RemoteViews, which can't clip.
         */
        fun rounded(src: Bitmap, fraction: Float = 0.25f): Bitmap {
            val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            }
            // Same geometry as Compose's RoundedCornerShape(25): corner radius = 25% of the side.
            val r = src.width * fraction
            Canvas(out).drawRoundRect(RectF(0f, 0f, src.width.toFloat(), src.height.toFloat()), r, r, paint)
            return out
        }

        /**
         * Adaptive launcher-icon bitmap: art fills the visible 72/108 region,
         * the bleed is the art's average edge colour.
         */
        fun adaptiveIcon(src: Bitmap): Bitmap {
            val side = (src.width * 1.5f).toInt()
            val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            c.drawColor(edgeColor(src))
            val off = (side - src.width) / 2f
            c.drawBitmap(src, off, off, Paint(Paint.FILTER_BITMAP_FLAG))
            return out
        }

        /** Average colour of the outermost pixel ring. */
        fun edgeColor(b: Bitmap): Int {
            var r = 0L; var g = 0L; var bl = 0L; var n = 0
            val w = b.width; val h = b.height
            fun add(p: Int) { r += Color.red(p); g += Color.green(p); bl += Color.blue(p); n++ }
            for (x in 0 until w step 4) { add(b.getPixel(x, 0)); add(b.getPixel(x, h - 1)) }
            for (y in 0 until h step 4) { add(b.getPixel(0, y)); add(b.getPixel(w - 1, y)) }
            return if (n == 0) Color.DKGRAY else Color.rgb((r / n).toInt(), (g / n).toInt(), (bl / n).toInt())
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun kotlinx.coroutines.CoroutineDispatcher.limitedParallelismCompat(n: Int) = limitedParallelism(n)
