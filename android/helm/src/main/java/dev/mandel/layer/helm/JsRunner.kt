package dev.mandel.layer.helm

import android.annotation.SuppressLint
import android.content.Context
import android.os.ParcelFileDescriptor
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import dev.mandel.layer.helm.server.IHelmServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Runs one JavaScript program for the agent, in a WebView that never shows and
 * loads nothing. The program reaches the phone only through [Bridge], whose
 * calls block until done, so scripts read top to bottom.
 */
class JsRunner(private val ctx: Context, private val server: IHelmServer, private val run: String) {
    private val out = StringBuilder()
    private var printed: (String) -> Unit = {}
    private var shownAt = 0L

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun run(code: String, timeoutMs: Long, onPrint: (String) -> Unit = {}): String = withContext(Dispatchers.Main) {
        printed = onPrint
        val done = CompletableDeferred<String>()
        val web = WebView(ctx)
        try {
            web.settings.javaScriptEnabled = true
            web.settings.blockNetworkLoads = true
            web.addJavascriptInterface(Bridge(), "_helm")
            web.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String?) = view.evaluateJavascript(wrap(code)) { done.complete(it) }
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    done.complete(JSONObject.quote("error: the program was stopped (out of memory or time)"))
                    return true
                }
            }
            web.loadDataWithBaseURL(null, "<html></html>", "text/html", "utf-8", null)
            val end = withTimeoutOrNull(timeoutMs) { done.await() }
            val problem = when (end) {
                null -> "error: still running after ${timeoutMs / 1000} s, so it was stopped"
                else -> runCatching { org.json.JSONArray("[$end]").optString(0) }.getOrDefault("")
            }
            val text = synchronized(out) { out.toString().trim() }
            val shown = if (text.length > SHOWN) text.take(SHOWN) + "\n… ${text.length - SHOWN} more characters" else text
            listOf(problem.takeIf { it != "null" }.orEmpty(), shown).filter { it.isNotEmpty() }.joinToString("\n").ifEmpty { "(printed nothing)" }
        } finally {
            withContext(NonCancellable) {
                if (!done.isCompleted) web.webViewRenderProcess?.terminate()
                web.destroy()
            }
        }
    }

    private fun wrap(code: String) = """
(function(){
  const str = v => typeof v === 'string' ? v : v instanceof Error ? String(v) : (JSON.stringify(v, null, 1) ?? String(v));
  const check = r => { if (r.startsWith('\u0000')) throw new Error(r.slice(1)); return r; };
  const sh = c => check(_helm.sh(String(c)));
  const read = p => check(_helm.read(String(p)));
  const write = (p, t) => { check(_helm.write(String(p), str(t))); };
  const http = u => check(_helm.http(String(u)));
  const print = (...a) => { _helm.print(a.map(str).join(' ')); };
  const console = { log: print, error: print, warn: print, info: print };
  try { (function(){ 'use strict';
$code
  })(); return ''; }
  catch (e) { return 'error: ' + e + (e.stack ? '\n' + String(e.stack).split('\n').slice(1, 3).join('\n') : ''); }
})()""".trimIndent()

    /** Failures come back as "\u0000<reason>" and are thrown inside the program. */
    private inner class Bridge {
        private fun safely(f: () -> String): String = try { f() } catch (e: Exception) { "\u0000${e.message ?: e}" }

        private fun output(cmd: String) = ParcelFileDescriptor.AutoCloseInputStream(server.shellStream(run, cmd, 120_000)).use { String(it.readAllBytes()) }

        @JavascriptInterface fun sh(cmd: String) = safely { output(cmd) }

        @JavascriptInterface fun read(path: String) = safely { output("cat '${path.replace("'", "'\\''")}'") }

        @JavascriptInterface fun write(path: String, text: String) = safely {
            val pipe = ParcelFileDescriptor.createPipe()
            thread { ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(text.toByteArray()) } }
            pipe[0].use { server.writeFile(path, it) }.let { if (it == "ok") "" else "\u0000$it" }
        }

        @JavascriptInterface fun http(url: String) = safely {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) Helm")
            try {
                val body = (if (c.responseCode < 400) c.inputStream else c.errorStream)?.use { String(it.readNBytes(HTTP_MAX)) }.orEmpty()
                if (c.responseCode >= 400) "\u0000HTTP ${c.responseCode} ${body.take(200)}" else body
            } finally {
                c.disconnect()
            }
        }

        @JavascriptInterface fun print(s: String) {
            val now = System.currentTimeMillis()
            val soFar = synchronized(out) {
                if (out.length < 1_000_000) out.append(s).append('\n')
                if (now - shownAt > 80) out.takeLast(2_000).toString() else null
            } ?: return
            shownAt = now
            printed(soFar)
        }
    }

    private companion object {
        const val SHOWN = 12_000
        const val HTTP_MAX = 5_000_000
    }
}
