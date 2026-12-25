package dev.mandel.layer.helm

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
 * it's done, so they read top to bottom. Either of [does] and [nap] can throw
 * [Halt], which ends the program there, whatever it catches.
 */
class JsSession(
    private val prelude: () -> String,
    private val nap: suspend (ms: Long) -> Unit = { delay(it) },
    private val does: suspend (what: String, args: JSONObject) -> String,
) {
    private val thread = Executors.newSingleThreadExecutor { Thread(null, it, "js", STACK) }.asCoroutineDispatcher()
    private var engine: QuickJs? = null
    private var out = StringBuilder()
    private var problem: String? = null

    /** Whether the last program was ended by [Halt]. */
    @Volatile var halted = false
        private set

    /** Separate engine errors from output that just happens to start with "error". */
    @Volatile var failed = false
        private set

    /** What the program printed, after "error: …" if it failed. */
    suspend fun run(code: String, timeoutMs: Long, onPrint: (String) -> Unit): String = withContext(thread) {
        halted = false
        // The program itself. Everything it calls belongs to this, so once it's cancelled no call gets through, and the engine stops at its next chance.
        lateinit var job: Job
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
                    } catch (e: Halt) {
                        halt(job)
                    } catch (e: Exception) {
                        "\u0000${e.message ?: e}"
                    }
                }
            } catch (e: CancellationException) {
                "\u0000stopped"
            }
        }
        js.function("_nap") { a ->
            runCatching { runBlocking(job) { try { nap((a[0] as Number).toLong().coerceIn(0, 60_000)) } catch (e: Halt) { halt(job) } } }
            null
        }
        js.function("_done") { a -> if (!halted) problem = a[0] as String; null }
        js.function("_print") { a ->
            if (halted) return@function null
            if (out.length < KEPT) out.append(a[0] as String).append('\n')
            val now = System.currentTimeMillis()
            if (now - shownAt > 80) { shownAt = now; onPrint(out.takeLast(2_000).toString()) }
            null
        }
        val ended = try {
            if (!started) {
                js.evaluate<Any?>(prelude())
                started = true
            }
            withTimeoutOrNull(timeoutMs) {
                job = currentCoroutineContext().job
                js.evaluate<Any?>("_run(${JSONObject.quote(code)})"); problem ?: "error: it ended early, waiting for something that never came"
            } ?: "error: still running after ${timeoutMs / 1000} s, so it was stopped"
        } catch (e: CancellationException) {
            if (!halted) throw e
            currentCoroutineContext().ensureActive()
            ""
        } catch (e: Exception) {
            if (halted) "" else "error: ${e.message}"
        }
        failed = ended.isNotEmpty() || halted
        listOf(if (halted) "" else ended, said()).filter { it.isNotEmpty() }.joinToString("\n")
    }

    private fun halt(job: Job): String {
        halted = true
        job.cancel()
        return "\u0000stopped"
    }

    /** What the last program printed, shortened if it's a lot. */
    fun said(): String {
        val text = out.toString().trim()
        return if (text.length <= SHOWN) text else
            text.take(SHOWN * 2 / 3) + "\n… ${text.length - SHOWN} characters left out …\n" + text.takeLast(SHOWN / 3)
    }

    /** All of that, if [said] has only the ends of it. */
    fun whole(): String? = out.toString().trim().takeIf { it.length > SHOWN }?.take(KEPT)

    private var started = false

    suspend fun close() {
        withContext(thread) { engine?.close(); engine = null }
        thread.close()
    }

    private companion object {
        const val SHOWN = 14_000
        const val KEPT = 1_000_000
        const val STACK = 8L * 1024 * 1024
        const val MEMORY = 512L * 1024 * 1024
    }
}
