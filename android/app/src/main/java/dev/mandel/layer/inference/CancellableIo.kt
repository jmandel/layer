package dev.mandel.layer.inference

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resumeWithException

/**
 * Executes an OkHttp [Call] asynchronously via [Call.enqueue] and cancels it immediately when the
 * calling coroutine is cancelled.
 *
 * Avoids the blocking `call.execute()` + 1-arg `Job.invokeOnCompletion` (`onCancelling = false`)
 * trap where cancelling a coroutine never interrupts OkHttp until the socket read timeout fires.
 */
suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation {
        cancel()
    }
    enqueue(
        object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isCancelled) return
                cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isCancelled) {
                    runCatching { response.close() }
                    return
                }
                cont.resume(response) { _, value, _ ->
                    runCatching { value.close() }
                }
            }
        },
    )
}

/**
 * Runs [block] while guaranteeing [onCancel] fires immediately when the calling coroutine
 * transitions to Cancelling — even if [block] is blocked inside synchronous Java I/O such as
 * `BufferedReader.readLine()`, `InputStream.read()`, or `ServerSocket.accept()`.
 *
 * Unlike 1-arg `Job.invokeOnCompletion` (`onCancelling = false`), cancelling the outer coroutine
 * immediately cancels the child watcher suspended in [awaitCancellation], which invokes [onCancel]
 * on [Dispatchers.IO] without waiting for [block] to unwind or time out.
 */
suspend fun <T> withImmediateCancelHook(
    onCancel: () -> Unit,
    block: suspend () -> T,
): T = coroutineScope {
    val completed = AtomicBoolean(false)
    val fired = AtomicBoolean(false)
    val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (!completed.get() && fired.compareAndSet(false, true)) {
                runCatching(onCancel)
            }
        }
    }
    try {
        block().also {
            completed.set(true)
        }
    } catch (ce: CancellationException) {
        if (!completed.get() && fired.compareAndSet(false, true)) {
            runCatching(onCancel)
        }
        throw ce
    } finally {
        completed.set(true)
        watcher.cancel()
    }
}
