package dev.mandel.layer.helm

import android.content.Context
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Runs a chat's JavaScript, in an engine and on a thread of its own. It stays
 * for as long as the chat works, so a program finds what an earlier one left.
 * Programs reach the phone only through [does], and each call blocks until
 * it's done, so they read top to bottom.
 */
class JsSession(private val ctx: Context, private val does: suspend (what: String, args: JSONObject) -> String) {
    private val thread = Executors.newSingleThreadExecutor { Thread(null, it, "js", STACK) }.asCoroutineDispatcher()
    private var engine: QuickJs? = null
    private var out = StringBuilder()
    private var problem: String? = null

    /** What the program printed, after "error: …" if it failed. */
    suspend fun run(code: String, timeoutMs: Long, onPrint: (String) -> Unit): String = withContext(thread) {
        val job = currentCoroutineContext().job
        out = StringBuilder()
        problem = null
        var shownAt = 0L
        val js = engine ?: QuickJs.create(thread).also {
            engine = it
            it.memoryLimit = MEMORY
            it.maxStackSize = STACK / 2
        }
        // Set again each time, to belong to this program's job. A failure comes back as "\u0000<reason>" and is thrown inside the program.
        js.function("_call") { a ->
            try {
                runBlocking(job) {
                    try {
                        does(a[0] as String, JSONObject(a[1] as String)).let { if (it.startsWith("error: ")) "\u0000" + it.drop(7) else it }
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
        js.function("_nap") { a -> runCatching { runBlocking(job) { kotlinx.coroutines.delay((a[0] as Number).toLong().coerceIn(0, 60_000)) } }; null }
        js.function("_done") { a -> problem = a[0] as String; null }
        js.function("_print") { a ->
            if (out.length < 1_000_000) out.append(a[0] as String).append('\n')
            val now = System.currentTimeMillis()
            if (now - shownAt > 80) { shownAt = now; onPrint(out.takeLast(2_000).toString()) }
            null
        }
        val ended = try {
            if (!started) {
                js.evaluate<Any?>(ctx.assets.open("prelude.js").bufferedReader().use { it.readText() })
                started = true
            }
            withTimeoutOrNull(timeoutMs) { js.evaluate<Any?>("_run(${JSONObject.quote(code)})"); problem ?: "error: it ended early, waiting for something that never came" }
                ?: "error: still running after ${timeoutMs / 1000} s, so it was stopped"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "error: ${e.message}"
        }
        val text = out.toString().trim()
        val shown = if (text.length <= SHOWN) text else
            text.take(SHOWN * 2 / 3) + "\n… ${text.length - SHOWN} characters left out …\n" + text.takeLast(SHOWN / 3)
        listOf(ended, shown).filter { it.isNotEmpty() }.joinToString("\n")
    }

    private var started = false

    suspend fun close() {
        withContext(thread) { engine?.close(); engine = null }
        thread.close()
    }

    private companion object {
        const val SHOWN = 14_000
        const val STACK = 8L * 1024 * 1024
        const val MEMORY = 512L * 1024 * 1024
    }
}
