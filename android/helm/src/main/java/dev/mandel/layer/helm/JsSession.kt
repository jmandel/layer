package dev.mandel.layer.helm

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Runs a chat's JavaScript, in a WebView that never shows and loads nothing.
 * It stays for as long as the chat works, so a program finds what an earlier
 * one left. Programs reach the phone only through [does], and each call blocks
 * until it's done, so they read top to bottom.
 */
class JsSession(private val ctx: Context, private val does: suspend (what: String, args: JSONObject) -> String) {
    private val prelude by lazy { ctx.assets.open("prelude.js").bufferedReader().use { it.readText() } }
    private var web: WebView? = null
    private var running: Program? = null

    private class Program(val job: Job, val printed: (String) -> Unit) {
        val out = StringBuilder()
        val done = CompletableDeferred<String>()
        var shownAt = 0L
    }

    /** What the program printed, after "error: …" if it failed. */
    suspend fun run(code: String, timeoutMs: Long, onPrint: (String) -> Unit): String = withContext(Dispatchers.Main) {
        val p = Program(currentCoroutineContext().job, onPrint)
        running = p
        try {
            val page = web ?: open().also { web = it }
            page.evaluateJavascript("_run(${JSONObject.quote(code)})", null)
            val problem = withTimeoutOrNull(timeoutMs) { p.done.await() } ?: "error: still running after ${timeoutMs / 1000} s, so it was stopped; what was in keep is gone"
            val text = synchronized(p.out) { p.out.toString().trim() }
            val shown = if (text.length <= SHOWN) text else
                text.take(SHOWN * 2 / 3) + "\n… ${text.length - SHOWN} characters left out …\n" + text.takeLast(SHOWN / 3)
            listOf(problem, shown).filter { it.isNotEmpty() }.joinToString("\n")
        } finally {
            withContext(NonCancellable) { if (!p.done.isCompleted) close() }
            running = null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun open(): WebView {
        val loaded = CompletableDeferred<Unit>()
        val w = WebView(ctx)
        w.settings.javaScriptEnabled = true
        w.settings.blockNetworkLoads = true
        w.addJavascriptInterface(Bridge(), "_helm")
        w.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) = view.evaluateJavascript(prelude) { loaded.complete(Unit) }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                web = null
                view.destroy()
                loaded.complete(Unit)
                running?.done?.complete("error: the program ran out of memory; what was in keep is gone")
                return true
            }
        }
        w.loadDataWithBaseURL(null, "<html></html>", "text/html", "utf-8", null)
        loaded.await()
        return w
    }

    suspend fun close() = withContext(Dispatchers.Main) {
        val w = web ?: return@withContext
        web = null
        w.webViewRenderProcess?.terminate()
        w.destroy()
    }

    private inner class Bridge {
        /** Failures come back as "\u0000<reason>" and are thrown inside the program. */
        @JavascriptInterface fun call(what: String, args: String): String {
            val p = running ?: return "\u0000the program is over"
            return try {
                runBlocking(p.job) {
                    try {
                        does(what, JSONObject(args)).let { if (it.startsWith("error: ")) "\u0000" + it.drop(7) else it }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        "\u0000${e.message ?: e}"
                    }
                }
            } catch (e: CancellationException) {
                "\u0000stopped"
            }
        }

        @JavascriptInterface fun nap(ms: Int) = Thread.sleep(ms.toLong().coerceIn(0, 60_000))

        @JavascriptInterface fun done(problem: String) { running?.done?.complete(problem) }

        @JavascriptInterface fun print(s: String) {
            val p = running ?: return
            val now = System.currentTimeMillis()
            val soFar = synchronized(p.out) {
                if (p.out.length < 1_000_000) p.out.append(s).append('\n')
                if (now - p.shownAt > 80) p.out.takeLast(2_000).toString() else null
            } ?: return
            p.shownAt = now
            p.printed(soFar)
        }
    }

    private companion object {
        const val SHOWN = 14_000
    }
}
