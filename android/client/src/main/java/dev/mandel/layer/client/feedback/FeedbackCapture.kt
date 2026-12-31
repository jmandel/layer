package dev.mandel.layer.client.feedback

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.PixelCopy
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Wall 1 of 5-wall vault isolation: pure policy deciding which debug attachments may be captured.
 *
 * Uses a strict allowlist: vault apps (`Pass`, `Codes`) return
 * [WITHHELD_VAULT] for honest UI copy, and any other unlisted package is refused fail-closed
 * before capture ever touches client RAM. An allowlisted app with a visible `FLAG_SECURE` window
 * suppresses screenshots and logs while keeping safe structured app state.
 */
object CapturePolicy {
    const val WITHHELD_VAULT = "vault"
    const val WITHHELD_SECURE = "secure"

    /** Strict Wall 1 allowlist of packages permitted to capture debug attachments. */
    val ALLOWED_CAPTURE_PACKAGES: Set<String> = setOf(
        "dev.mandel.layer",
        "dev.mandel.layer.pods",
        "dev.mandel.layer.scroll",
        "dev.mandel.layer.helm",
        "dev.mandel.layer.leaf",
    )

    private val VAULT_PACKAGES = setOf(
        "dev.mandel.layer.pass",
        "dev.mandel.layer.totp",
    )

    data class Allowed(
        val shot: Boolean,
        val log: Boolean,
        val state: Boolean,
        val withheld: String?,
    )

    /** True for Pass, Codes, and any suffixed variant (e.g. `.debug`), so Pass & Codes keep their honest "withheld" UI. */
    fun isVault(pkg: String): Boolean =
        VAULT_PACKAGES.any { pkg == it || pkg.startsWith("$it.") }

    /** True only for packages on the strict allowlist. */
    fun isCaptureAllowed(pkg: String): Boolean =
        pkg in ALLOWED_CAPTURE_PACKAGES

    fun decide(pkg: String, anyWindowSecure: Boolean, includeLogs: Boolean = true): Allowed = when {
        isVault(pkg) -> Allowed(shot = false, log = false, state = false, withheld = WITHHELD_VAULT)
        !isCaptureAllowed(pkg) -> Allowed(shot = false, log = false, state = false, withheld = null)
        anyWindowSecure -> Allowed(shot = false, log = false, state = true, withheld = WITHHELD_SECURE)
        else -> Allowed(shot = true, log = includeLogs, state = true, withheld = null)
    }

    /**
     * Checks whether [activity]'s window OR any visible root view in this process carries
     * `FLAG_SECURE`. Fails closed (`true`) if window inspection throws.
     */
    fun isAnyWindowSecure(activity: Activity): Boolean {
        val actFlags = runCatching { activity.window?.attributes?.flags ?: 0 }.getOrElse { return true }
        if ((actFlags and WindowManager.LayoutParams.FLAG_SECURE) != 0) return true
        return runCatching {
            val roots = WindowInspector.getGlobalWindowViews()
            roots.any { root ->
                root.visibility == View.VISIBLE &&
                    ((root.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0) and
                    WindowManager.LayoutParams.FLAG_SECURE != 0
            }
        }.getOrElse { true }
    }

    /** Convenience check combining package policy and live window inspection. */
    fun decide(activity: Activity, includeLogs: Boolean = true): Allowed =
        decide(activity.applicationContext.packageName, isAnyWindowSecure(activity), includeLogs)
}

/**
 * In-memory capture pipeline for Shake-to-Feedback:
 * - Bounded `PixelCopy` screenshot (<= 1280 px long edge, WebP <= 100 KB, compositing up to 3 windows on API 34+)
 * - Bounded structured app state (<= 24 keys, key <= 32 chars, value <= 160 chars, <= 4 KB JSON)
 * - Redacted own-PID logcat tail (400 lines / 512 KB / 500 ms watchdog -> <= 100 lines & <= 12 KB)
 *
 * Uses its own dedicated 2-thread daemon pool (never reusing `ShakeFeedback.io`).
 */
object FeedbackCapture {
    const val MAX_SHOT_EDGE_PX = 1280
    const val MAX_SHOT_BYTES = 100 * 1024
    const val MAX_SHOT_WINDOWS = 3

    const val MAX_STATE_KEYS = 24
    const val MAX_STATE_KEY_CHARS = 32
    const val MAX_STATE_VALUE_CHARS = 160
    const val MAX_STATE_BYTES = 4 * 1024

    const val LOGCAT_READ_LINES = 400
    const val MAX_RAW_LOGCAT_BYTES = 512 * 1024
    const val LOGCAT_TIMEOUT_MS = 500L
    const val MAX_LOG_LINES = 100
    const val MAX_LOG_BYTES = 12 * 1024
    const val LAST_EXIT_MAX_AGE_MS = 24L * 3600_000L

    private val STATE_KEY_REGEX = Regex("^[a-z0-9_.]{1,32}$")
    private val WEBP_QUALITIES = intArrayOf(75, 60, 45)

    private val threadSeq = AtomicInteger(1)
    private val capturePool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "layer-fb-capture-${threadSeq.getAndIncrement()}").apply { isDaemon = true }
    }
    private val watchdog: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "layer-fb-watchdog").apply { isDaemon = true }
    }
    private val copyHandler: Handler by lazy {
        val ht = HandlerThread("layer-fb-pixelcopy").apply {
            isDaemon = true
            start()
        }
        Handler(ht.looper)
    }

    /** Result of starting an asynchronous capture on shake (returned in <= 4 ms on the main thread). */
    data class StartedCapture(
        val token: String?,
        val allowed: CapturePolicy.Allowed,
        val parts: List<String>,
    )

    /**
     * Initiates allowed debug captures for [activity] and registers their futures in
     * [FeedbackCaptureProvider] under a fresh random UUID token. Must be called on the main thread.
     */
    fun startOnShake(
        activity: Activity,
        stateProvider: () -> Map<String, String>,
        includeLogs: Boolean = true,
    ): StartedCapture {
        val allowed = CapturePolicy.decide(activity, includeLogs)
        if (!allowed.shot && !allowed.state && !allowed.log) {
            FeedbackCaptureProvider.clear()
            return StartedCapture(token = null, allowed = allowed, parts = emptyList())
        }

        // Read state map synchronously on the main thread (touches Compose snapshot state);
        // bounding, redaction, and JSON encoding run off-main.
        val rawState: Map<String, String> = if (allowed.state) {
            runCatching { stateProvider() }.getOrDefault(emptyMap())
        } else {
            emptyMap()
        }

        val shotFuture: CompletableFuture<ByteArray?> = if (allowed.shot) {
            captureScreenshotAsync(activity)
        } else {
            CompletableFuture.completedFuture(null)
        }

        val stateFuture: CompletableFuture<ByteArray?> = if (allowed.state && rawState.isNotEmpty()) {
            CompletableFuture.supplyAsync({
                runCatching { encodeStateBytes(rawState) }.getOrNull()
            }, capturePool)
        } else {
            CompletableFuture.completedFuture(null)
        }

        val appContext = activity.applicationContext
        val logFuture: CompletableFuture<ByteArray?> = if (allowed.log) {
            CompletableFuture.supplyAsync({
                runCatching { captureLogcatBytes(appContext) }.getOrNull()
            }, capturePool)
        } else {
            CompletableFuture.completedFuture(null)
        }

        val parts = buildList {
            if (allowed.shot) add(FeedbackCaptureProvider.PART_SHOT)
            if (allowed.state && rawState.isNotEmpty()) add(FeedbackCaptureProvider.PART_STATE)
            if (allowed.log) add(FeedbackCaptureProvider.PART_LOG)
        }
        if (parts.isEmpty()) {
            FeedbackCaptureProvider.clear()
            return StartedCapture(token = null, allowed = allowed, parts = emptyList())
        }

        val token = UUID.randomUUID().toString()
        FeedbackCaptureProvider.put(
            token = token,
            shot = shotFuture,
            state = stateFuture,
            log = logFuture,
        )
        return StartedCapture(token = token, allowed = allowed, parts = parts)
    }

    // ---- App state encoding (pure, unit-tested) ----

    /**
     * Sanitizes, redacts (rules 1–8), bounds, and JSON-encodes [raw] into UTF-8 bytes
     * respecting all budgets (<= 24 keys, key <= 32 chars `[a-z0-9_.]`, value <= 160 chars, <= 4 KB).
     * Returns `null` if no valid entries remain.
     */
    fun encodeStateBytes(raw: Map<String, String>): ByteArray? {
        val json = encodeStateJson(raw) ?: return null
        return json.toString().toByteArray(StandardCharsets.UTF_8)
    }

    /** Same as [encodeStateBytes] returning the bounded [JSONObject]. */
    fun encodeStateJson(raw: Map<String, String>): JSONObject? {
        if (raw.isEmpty()) return null
        val entries = ArrayList<Pair<String, String>>(min(raw.size, MAX_STATE_KEYS))
        var dropped = 0

        for ((k, v) in raw) {
            val key = k.trim()
            if (key.length > MAX_STATE_KEY_CHARS || !STATE_KEY_REGEX.matches(key) || key == "_dropped") {
                dropped++
                continue
            }
            val cleaned = runCatching { FeedbackRedactor.redactStateValue(v.trim()) }.getOrElse {
                dropped++
                continue
            }
            if (cleaned.isEmpty()) continue
            val boundedVal = if (cleaned.length > MAX_STATE_VALUE_CHARS) {
                cleaned.substring(0, MAX_STATE_VALUE_CHARS)
            } else {
                cleaned
            }
            if (entries.size < MAX_STATE_KEYS) {
                entries.add(key to boundedVal)
            } else {
                dropped++
            }
        }

        if (entries.isEmpty()) return null

        fun buildObj(count: Int, droppedCount: Int): JSONObject = JSONObject().apply {
            for (i in 0 until count) {
                val (k, v) = entries[i]
                put(k, v)
            }
            if (droppedCount > 0) {
                put("_dropped", droppedCount)
            }
        }

        var keep = entries.size
        var extraDropped = dropped
        var obj = buildObj(keep, extraDropped)
        while (keep > 0 && obj.toString().toByteArray(StandardCharsets.UTF_8).size > MAX_STATE_BYTES) {
            keep--
            extraDropped++
            obj = buildObj(keep, extraDropped)
        }
        if (keep == 0) return null
        return obj
    }

    // ---- Screenshot capture (PixelCopy + WebP encode off-main) ----

    internal fun computeScaledSize(width: Int, height: Int, maxEdge: Int = MAX_SHOT_EDGE_PX): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 0 to 0
        val longest = max(width, height)
        if (longest <= maxEdge) return width to height
        val scale = maxEdge.toFloat() / longest.toFloat()
        return max(1, (width * scale).roundToInt()) to max(1, (height * scale).roundToInt())
    }

    private fun captureScreenshotAsync(activity: Activity): CompletableFuture<ByteArray?> {
        val future = CompletableFuture<ByteArray?>()
        val window = activity.window
        val decor = window?.decorView
        if (window == null || decor == null || decor.width <= 0 || decor.height <= 0 || !decor.isAttachedToWindow) {
            future.complete(null)
            return future
        }

        val baseW = decor.width
        val baseH = decor.height
        val (dstW, dstH) = computeScaledSize(baseW, baseH, MAX_SHOT_EDGE_PX)
        if (dstW <= 0 || dstH <= 0) {
            future.complete(null)
            return future
        }
        val scale = dstW.toFloat() / baseW.toFloat()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val started = captureMultiWindowApi34(decor, dstW, dstH, scale, future)
            if (started) return future
        }

        // Fallback (API 29–33 or if API 34+ multi-window request could not start): activity window only.
        val bmp = runCatching { Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888) }.getOrNull()
        if (bmp == null) {
            future.complete(null)
            return future
        }
        runCatching {
            PixelCopy.request(window, bmp, { result ->
                if (result == PixelCopy.SUCCESS) {
                    capturePool.execute {
                        future.complete(encodeWebpBoundedAndRecycle(bmp))
                    }
                } else {
                    bmp.recycle()
                    future.complete(null)
                }
            }, copyHandler)
        }.onFailure {
            bmp.recycle()
            future.complete(null)
        }
        return future
    }

    private data class WindowTarget(
        val view: View,
        val offsetX: Int,
        val offsetY: Int,
        val dstW: Int,
        val dstH: Int,
        val isBase: Boolean,
    )

    private fun captureMultiWindowApi34(
        decor: View,
        baseDstW: Int,
        baseDstH: Int,
        scale: Float,
        future: CompletableFuture<ByteArray?>,
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val baseLoc = IntArray(2)
        decor.getLocationOnScreen(baseLoc)

        val roots = runCatching { WindowInspector.getGlobalWindowViews() }.getOrElse { return false }
        val visibleRoots = roots.filter { v ->
            v.visibility == View.VISIBLE && v.width > 0 && v.height > 0 && v.isAttachedToWindow && v.windowToken != null
        }

        val orderedViews = ArrayList<View>(MAX_SHOT_WINDOWS)
        orderedViews.add(decor)
        for (v in visibleRoots) {
            if (v === decor) continue
            if (orderedViews.size >= MAX_SHOT_WINDOWS) break
            // Only composite windows positioned above/alongside the activity (e.g. ModalBottomSheet / dialogs).
            orderedViews.add(v)
        }

        val targets = orderedViews.mapIndexedNotNull { idx, view ->
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            val w = if (idx == 0) baseDstW else max(1, (view.width * scale).roundToInt())
            val h = if (idx == 0) baseDstH else max(1, (view.height * scale).roundToInt())
            if (w <= 0 || h <= 0) null
            else WindowTarget(
                view = view,
                offsetX = loc[0] - baseLoc[0],
                offsetY = loc[1] - baseLoc[1],
                dstW = w,
                dstH = h,
                isBase = idx == 0,
            )
        }
        if (targets.isEmpty()) return false

        val results = arrayOfNulls<Bitmap>(targets.size)
        val remaining = AtomicInteger(targets.size)

        fun onOneDone() {
            if (remaining.decrementAndGet() != 0) return
            capturePool.execute {
                val baseBmp = results[0]
                if (baseBmp == null) {
                    results.forEach { it?.recycle() }
                    future.complete(null)
                    return@execute
                }
                try {
                    if (targets.size > 1) {
                        val canvas = Canvas(baseBmp)
                        for (i in 1 until targets.size) {
                            val overlay = results[i] ?: continue
                            val t = targets[i]
                            canvas.drawBitmap(overlay, t.offsetX * scale, t.offsetY * scale, null)
                            overlay.recycle()
                            results[i] = null
                        }
                    }
                    future.complete(encodeWebpBoundedAndRecycle(baseBmp))
                } catch (_: Throwable) {
                    results.forEach { it?.recycle() }
                    future.complete(null)
                }
            }
        }

        for (i in targets.indices) {
            val t = targets[i]
            val bmp = runCatching { Bitmap.createBitmap(t.dstW, t.dstH, Bitmap.Config.ARGB_8888) }.getOrNull()
            if (bmp == null) {
                if (t.isBase) {
                    results.forEach { it?.recycle() }
                    return false
                }
                onOneDone()
                continue
            }
            val started = runCatching {
                val req = PixelCopy.Request.Builder.ofWindow(t.view)
                    .setDestinationBitmap(bmp)
                    .build()
                PixelCopy.request(req, capturePool) { res ->
                    if (res.status == PixelCopy.SUCCESS) {
                        results[i] = res.bitmap
                    } else {
                        bmp.recycle()
                    }
                    onOneDone()
                }
                true
            }.getOrElse {
                bmp.recycle()
                if (t.isBase) {
                    results.forEach { it?.recycle() }
                    return false
                }
                onOneDone()
                true
            }
            if (!started) return false
        }
        return true
    }

    private fun encodeWebpBoundedAndRecycle(initial: Bitmap): ByteArray? {
        var current: Bitmap = initial
        try {
            for (q in WEBP_QUALITIES) {
                val bytes = compressWebp(current, q)
                if (bytes != null && bytes.size <= MAX_SHOT_BYTES) return bytes
            }
            // One final attempt at 75% scale, quality 45.
            val smallW = max(1, (current.width * 0.75f).roundToInt())
            val smallH = max(1, (current.height * 0.75f).roundToInt())
            val scaled = Bitmap.createScaledBitmap(current, smallW, smallH, true)
            if (scaled !== current) {
                current.recycle()
                current = scaled
            }
            val bytes = compressWebp(current, 45)
            return bytes?.takeIf { it.size <= MAX_SHOT_BYTES }
        } catch (_: Throwable) {
            return null
        } finally {
            if (!current.isRecycled) current.recycle()
        }
    }

    private fun compressWebp(bmp: Bitmap, quality: Int): ByteArray? {
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        val out = ByteArrayOutputStream(32 * 1024)
        return if (bmp.compress(format, quality, out)) out.toByteArray() else null
    }

    // ---- Logcat capture (own-PID, bounded bytes & watchdog) ----

    private fun captureLogcatBytes(context: Context): ByteArray? {
        val header = readRecentExitHeader(context)
        val raw = runLogcatCommand(Process.myPid())
        val combined = buildString {
            if (header != null) {
                append(header)
                if (!raw.isNullOrBlank()) append('\n')
            }
            if (!raw.isNullOrBlank()) {
                append(raw)
            }
        }
        if (combined.isBlank()) return null
        val redacted = runCatching { FeedbackRedactor.redactLogs(combined) }.getOrNull() ?: return null
        val trimmed = FeedbackRedactor.trimLogTail(redacted, MAX_LOG_LINES, MAX_LOG_BYTES)
        if (trimmed.isBlank()) return null
        return trimmed.toByteArray(StandardCharsets.UTF_8)
    }

    private fun runLogcatCommand(pid: Int): String? {
        var proc: java.lang.Process? = null
        var killer: java.util.concurrent.ScheduledFuture<*>? = null
        return try {
            proc = ProcessBuilder(
                "logcat",
                "-t",
                LOGCAT_READ_LINES.toString(),
                "--pid=$pid",
                "-v",
                "threadtime",
                "*:I",
            ).redirectErrorStream(true).start()

            runCatching { proc.outputStream.close() }
            val activeProc = proc
            killer = watchdog.schedule({ runCatching { activeProc.destroyForcibly() } }, LOGCAT_TIMEOUT_MS, TimeUnit.MILLISECONDS)

            val out = ByteArrayOutputStream(16 * 1024)
            val buf = ByteArray(8192)
            proc.inputStream.use { input ->
                var total = 0
                while (total < MAX_RAW_LOGCAT_BYTES) {
                    val toRead = min(buf.size, MAX_RAW_LOGCAT_BYTES - total)
                    val n = input.read(buf, 0, toRead)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                }
            }
            out.toString(StandardCharsets.UTF_8.name())
        } catch (_: Throwable) {
            null
        } finally {
            killer?.cancel(false)
            runCatching { proc?.destroyForcibly() }
        }
    }

    private fun readRecentExitHeader(context: Context, nowMs: Long = System.currentTimeMillis()): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
            val info = am.getHistoricalProcessExitReasons(null, 0, 1).firstOrNull() ?: return null
            val ageMs = nowMs - info.timestamp
            if (ageMs !in 0 until LAST_EXIT_MAX_AGE_MS) return null
            val reason = formatExitReason(info.reason)
            val ageSec = (ageMs / 1000L).coerceAtLeast(0L)
            "# last_exit=$reason age=${ageSec}s"
        }.getOrNull()
    }

    internal fun formatExitReason(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        else -> "REASON_$reason"
    }
}
