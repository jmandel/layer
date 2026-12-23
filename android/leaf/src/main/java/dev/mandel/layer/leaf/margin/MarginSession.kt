package dev.mandel.layer.leaf.margin

import androidx.compose.runtime.*
import dev.mandel.layer.client.inference.*
import dev.mandel.layer.leaf.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class MarginRequest(val model: ModelInfo, val prompt: Prompt)

// One sheet owns its draft and response. The controller's mutex also covers the
// old sheet's callbackFlow cleanup if the reader immediately opens another one.
internal class MarginSession(
    private val scope: CoroutineScope,
    private val requests: Mutex,
    private val book: Book,
    val cut: Boundary,
    private val active: () -> Boolean,
    private val history: suspend () -> List<Block>,
    private val capabilities: suspend () -> Capabilities?,
    private val submit: (InferenceRequest) -> Flow<InferenceEvent>,
) {
    var draft by mutableStateOf(MarginDraft())
        private set
    var review by mutableStateOf<MarginRequest?>(null)
        private set
    var sent by mutableStateOf<MarginRequest?>(null)
        private set
    var answer by mutableStateOf("")
        private set
    var status by mutableStateOf("")
        private set
    var error by mutableStateOf("")
        private set
    var canSave by mutableStateOf(false)
        private set
    private var job by mutableStateOf<Job?>(null)
    val running get() = job != null

    fun edit(next: MarginDraft) {
        if (running) return
        clear()
        draft = next
    }

    fun clear() {
        job?.cancel()
        status = if (running) "Cancelling…" else ""
        review = null
        sent = null
        answer = ""
        error = ""
        canSave = false
    }

    fun ask(model: ModelInfo, confirm: Boolean, approved: MarginRequest? = null) {
        if (running || !active() || !draft.ready || approved !== review ||
            approved != null && approved.model != model) return
        val input = draft
        clear()
        status = "Preparing question…"
        val next = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val packet = approved ?: run {
                    val recap = input.usesHistory(cut)
                    val blocks = if (recap) {
                        status = "Reading earlier passages…"
                        history()
                    } else emptyList()
                    ensureActive()
                    if (!active()) return@launch
                    val prompt = input.prompt(book, cut, model.contextTokens, model.maxOutputTokens, blocks)
                    if (prompt == null) {
                        error = if (recap) "No earlier passages fit. Try a question about this section."
                            else "This question and passage are too long for the model. Try a shorter selection or question."
                        return@launch
                    }
                    MarginRequest(model, prompt)
                }
                if (!model.provider.local && confirm && approved == null) {
                    review = packet
                    return@launch
                }
                status = "Checking access…"
                requests.withLock {
                    val fresh = capabilities()
                    ensureActive()
                    if (!active()) return@launch
                    if (fresh?.granted(model) != true) {
                        error = "Model or access changed. Reopen Margin to choose again."
                        return@launch
                    }
                    status = "Starting ${model.label}…"
                    val result = generate(packet.prompt, model, fresh, !confirm || approved === packet,
                        active, { status = it }, { answer = it }) { request ->
                        sent = packet
                        submit(request)
                    }
                    ensureActive()
                    if (!active()) return@launch
                    canSave = result == Answer.Complete || result == Answer.Truncated
                    error = when (result) {
                        Answer.Complete -> ""
                        Answer.Truncated -> "The model reached its answer limit."
                        Answer.TooLarge -> "The model ran out of space. Try a shorter passage or turn off book context."
                        Answer.Empty -> "The model returned an empty answer. Try rephrasing your question."
                        Answer.Cancelled -> "Request cancelled."
                        Answer.Unavailable -> "Couldn’t finish the answer. Check model access and try again."
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (isActive && active()) error = "Couldn’t finish the request. Please try again."
            }
        }
        job = next
        next.invokeOnCompletion {
            if (job === next) {
                status = ""
                job = null
            }
        }
        next.start()
    }
}
