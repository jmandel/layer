package dev.mandel.layer.helm

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.awaitCancellation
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
    internal var beforeOperation: () -> Unit = {}
    internal var triggerInput: String? = null
    internal var triage: ScriptEffects? = null
    private var engine: QuickJs? = null
    private var out = StringBuilder()
    private var problem: String? = null

    @Volatile private var doing: String? = null
    @Volatile internal var did: String? = null
        private set

    internal fun cutOff() = Told.cutOff(doing, did, said())

    internal suspend fun model(args: JSONObject, onPrint: (String) -> Unit): String {
        val seconds = ProgramBudget.modelSeconds(args)
        val result = run(args.optString("code"), seconds.coerceAtLeast(120) * 1000L, onPrint)
        return if (seconds >= 120) result else
            (result + "\nTime limit raised to 120 s within the job budget. Omit seconds for ordinary work.").trim()
    }

    /** Whether the last program was ended by [Halt]. */
    @Volatile var halted = false
        private set

    /** Separate engine errors from output that just happens to start with "error". */
    @Volatile var failed = false
        private set

    /** What the program printed, after "error: …" if it failed. */
    suspend fun run(code: String, timeoutMs: Long, onPrint: (String) -> Unit): String = withContext(thread) {
        halted = false
        doing = null
        did = null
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
        lateinit var budget: ProgramBudget
        js.function("_timeLeft") { budget.left().toDouble() }
        js.function("_call") { a ->
            try {
                runBlocking(job + budget) {
                    try {
                        beforeOperation()
                        if (budget.left() == 0L) awaitCancellation()
                        val what = a[0] as String
                        val args = JSONObject(a[1] as String)
                        doing = Told.step(what, args)
                        val result = does(what, args)
                        if (!result.startsWith("error: ")) doing?.let { did = it }
                        doing = null
                        if (result.startsWith("error: ")) "\u0000" + result.drop(7) else result
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Halt) {
                        halt(job)
                    } catch (e: Exception) {
                        doing = null
                        "\u0000${e.message ?: e}"
                    }
                }
            } catch (e: CancellationException) {
                "\u0000stopped"
            }
        }
        js.function("_nap") { a ->
            try {
                runBlocking(job + budget) {
                    val wanted = (a[0] as Number).toLong().coerceIn(0, 60_000)
                    val left = budget.left()
                    try {
                        beforeOperation()
                        nap(minOf(wanted, left))
                    } catch (e: Halt) {
                        halt(job)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        return@runBlocking "\u0000${e.message ?: e}"
                    }
                    if (wanted >= left) awaitCancellation()
                    ""
                }
            } catch (e: CancellationException) {
                "\u0000stopped"
            }
        }
        js.function("_done") { a -> if (!halted) {
                if (a.size != 1) {
                    require(a.size in 3..4)
                    val kind = a[1] as String
                    val options = if (a.size == 3) ResolutionOptions() else when (val raw = a[3]) {
                        is Boolean -> ResolutionOptions(raw)
                        is String -> ResolutionOptions.parse(org.json.JSONObject(raw).apply { only("done", "phase") }, kind == "Resolved")
                        else -> error("Invalid resolution options")
                    }
                    triage?.returned(kind, a[2] as String, options.done, options.phase)
                }
                problem = a[0] as String
            }
            null }
        js.function("_print") { a ->
            if (halted) return@function null
            if (out.length < KEPT) out.append(a[0] as String).append('\n')
            val now = System.currentTimeMillis()
            if (now - shownAt > 80) { shownAt = now; onPrint(out.takeLast(2_000).toString()) }
            null
        }
        val ended = try {
            if (!started) {
                js.function("_triggerInput") { triggerInput ?: "null" }
                js.evaluate<Any?>(prelude())
                started = true
            }
            val parent = currentCoroutineContext()[ProgramBudget]
            budget = ProgramBudget(minOf(timeoutMs, parent?.left() ?: timeoutMs))
            withTimeoutOrNull(budget.ms) {
                job = currentCoroutineContext().job
                js.evaluate<Any?>("_run(${JSONObject.quote(code)}, ${triage != null})"); problem ?: "error: it ended early, waiting for something that never came"
            } ?: "error: still running after ${budget.ms} ms, so it was stopped. Earlier changes may stand." +
                Told.progress(doing, did)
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
