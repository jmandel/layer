package dev.mandel.layer.helm

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.util.LruCache
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File

internal data class ChartStyle(val theme: String, val width: Int, val scale: Float, val dpr: Float) {
    fun payload(chart: ResolvedChartSpec) = JSONObject()
        .put("spec", chart.spec).put("datasets", JSONObject(chart.datasets))
        .put("theme", JSONObject(theme)).put("width", width).put("fontScale", scale).put("dpr", dpr).toString()
}

/** Only the bundled host gets a port. Never expose the channel to an HTML attachment. */
internal class ChartPage(context: Context, zoomable: Boolean = true, private val failed: (String) -> Unit) {
    private var port: WebMessagePort? = null
    private val ready = CompletableDeferred<WebMessagePort>()
    private var pending: Pair<String, CompletableDeferred<String>>? = null
    val view = sandboxWebView(context, CHART_ORIGIN, zoomable = zoomable, loaded = ::connect, gone = {
        val message = "Chart viewer stopped."
        ready.completeExceptionally(IllegalStateException(message))
        pending?.second?.completeExceptionally(IllegalStateException(message))
        failed(message)
    })

    private fun connect(web: WebView) {
        if (port != null) return
        val channel = web.createWebMessageChannel()
        port = channel[0]
        channel[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
            override fun onMessage(port: WebMessagePort, message: WebMessage) {
                val data = message.data ?: return
                when {
                    data == "ready" -> ready.complete(port)
                    data.startsWith("live:") -> failed(data.substringAfter(':'))
                    else -> pending?.let { (id, reply) ->
                        if (data.startsWith("$id:")) reply.complete(data.substringAfter(':'))
                    }
                }
            }
        })
        web.postWebMessage(WebMessage("helm", arrayOf(channel[1])), Uri.parse(CHART_ORIGIN))
    }

    suspend fun interactive(payload: String) {
        withTimeout(12000) { ready.await() }.postMessage(WebMessage("live:$payload"))
    }

    suspend fun snapshot(payload: String): String = withTimeout(15000) {
        val id = newId()
        val reply = CompletableDeferred<String>()
        pending = id to reply
        try {
            ready.await().postMessage(WebMessage("$id:$payload"))
            reply.await()
        } finally {
            pending = null
        }
    }

    fun destroy() {
        port?.close()
        view.destroy()
    }
}

internal class ChartRenderer(private val app: Context) {
    private val mutex = Mutex()
    private val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var idle: Job? = null
    private var page: ChartPage? = null

    private fun release() {
        page?.destroy()
        page = null
    }

    suspend fun render(chart: ResolvedChartSpec, style: ChartStyle): Bitmap = withContext(Dispatchers.IO) {
        val key = chartCacheKey(chart.contentHash, "${style.theme}|${style.dpr}", style.width, style.scale)
        cache.get(key)?.let { return@withContext it }
        mutex.withLock {
            cache.get(key)?.let { return@withLock it }
            val dir = File(app.cacheDir, "chart-cache")
            val file = File(dir, "$key.png")
            if (file.exists()) BitmapFactory.decodeFile(file.path)?.let {
                cache.put(key, it)
                return@withLock it
            }
            val payload = style.payload(chart)
            val data = withContext(Dispatchers.Main.immediate) {
                idle?.cancel()
                try {
                    val host = page ?: ChartPage(app, zoomable = false) { release() }.also { page = it }
                    host.snapshot(payload)
                } catch (e: Exception) {
                    release()
                    throw e
                } finally {
                    idle = scope.launch { delay(30000); release() }
                }
            }
            val prefix = "data:image/png;base64,"
            require(data.startsWith(prefix)) { data.take(240).ifBlank { "Couldn’t draw chart." } }
            val bytes = Base64.decode(data.substring(prefix.length), Base64.DEFAULT)
            val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            cache.put(key, bitmap)
            runCatching {
                dir.mkdirs()
                file.writeBytes(bytes)
                var size = 0L
                dir.listFiles()?.sortedByDescending { it.lastModified() }?.forEach {
                    size += it.length()
                    if (size > 64L * 1024 * 1024) it.delete()
                }
            }
            bitmap
        }
    }
}
