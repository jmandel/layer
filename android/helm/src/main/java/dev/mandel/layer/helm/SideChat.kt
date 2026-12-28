package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.ChatMessage
import dev.mandel.layer.client.inference.FinishReason
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.InferenceRequest
import dev.mandel.layer.client.inference.Part
import dev.mandel.layer.client.inference.Usage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull

internal const val STREAMING = "Streaming"
internal data class SideAnchor(val entryId: String, val turnId: String?, val selectedText: String) {
    val quote get() = selectedText.replace("\n", "\n> ").let { "> $it\n\n" }
}

internal data class SideMessage(
    val id: String = newId(), val owner: Boolean, val text: String, val at: Long = System.currentTimeMillis(),
    val anchor: SideAnchor? = null, val snapshotLeaf: String? = null, val status: String? = null,
)

internal data class SideUsage(
    val model: String = "", val input: Long = 0, val output: Long = 0, val cached: Long = 0,
    val cost: Long? = null, val context: Int = 0, val finish: String = "",
) {
    fun record(route: String, usage: Usage, estimate: Int, reason: String) = SideUsage(
        route, input + (usage.inputTokens ?: 0), output + (usage.outputTokens ?: 0),
        cached + (usage.cachedTokens ?: 0), usage.costMicrosUsd?.plus(cost ?: 0L) ?: cost,
        usage.inputTokens?.toInt() ?: estimate, reason,
    )
}

internal data class SideThread(
    val chatId: String, val sideId: String = newId(), val title: String = "", val archivedAt: Long? = null,
    val draft: String = "", val draftAnchor: SideAnchor? = null, val unread: Boolean = false,
    val generation: Long = 0, val createdAt: Long = System.currentTimeMillis(), val updatedAt: Long = createdAt,
    val handoff: String? = null, val usage: SideUsage = SideUsage(), val messages: List<SideMessage> = emptyList(),
    val busy: String? = null, val error: String? = null,
)

/** One parent. All mutations, including the ordering of disk checkpoints, are serialized here.
 * Neither the database nor inference ever runs under this monitor. */
internal class SideChatManager(
    private val chatId: String, private val db: ChatDb, private val scope: CoroutineScope,
    private val snapshot: () -> Chat?, private val turn: () -> String?,
    private val limit: (ModelChoice) -> Int?, private val part: (ByteArray) -> Part,
    private val generate: (InferenceRequest) -> Flow<InferenceEvent>,
    private val trouble: (String) -> Unit = {},
) {
    private val state = MutableStateFlow<List<SideThread>?>(null)
    val threads = state.asStateFlow()
    private val jobs = mutableMapOf<String, Job>()
    private val prefixes = mutableMapOf<String, SideContext>()
    // Coalesce rapid edits behind the single database writer. Never queue a delayed write after delete.
    private val pending = mutableMapOf<String, SideThread>()
    private val saved = mutableMapOf<String, SideThread>() // accessed only on the database thread
    private var disposed = false

    init {
        db.later {
            val loaded = runCatching { db.sideThreads(chatId) }.getOrElse {
                trouble("Couldn't load side chats.")
                emptyList()
            }
            synchronized(this) {
                if (!disposed) {
                    loaded.associateByTo(saved) { it.sideId }
                    state.value = loaded
                }
            }
        }
    }

    private fun find(id: String) = state.value?.find { it.sideId == id }

    private fun put(next: SideThread, save: Boolean = true, touch: Boolean = true) {
        if (disposed) return
        val id = next.sideId
        val newest = state.value?.firstOrNull()?.updatedAt ?: 0L
        val thread = if (touch) next.copy(updatedAt = maxOf(System.currentTimeMillis(), newest + 1)) else next
        if (save && pending.put(id, thread) == null) db.later {
            val checkpoint = synchronized(this) { pending.remove(id) } ?: return@later
            runCatching {
                db.saveSide(checkpoint, saved[id])
                saved[id] = checkpoint
            }.onFailure { trouble("Couldn't save side chat.") }
        }
        state.value = (listOf(thread) + state.value.orEmpty().filterNot { it.sideId == id })
            .sortedByDescending { it.updatedAt }
    }

    @Synchronized fun create(anchor: SideAnchor? = null): String {
        val thread = SideThread(chatId, draft = anchor?.quote.orEmpty(), draftAnchor = anchor)
        put(thread)
        return thread.sideId
    }

    @Synchronized fun quote(anchor: SideAnchor): String {
        val thread = state.value?.firstOrNull { it.archivedAt == null } ?: return create(anchor)
        put(thread.copy(draft = anchor.quote + thread.draft, draftAnchor = anchor))
        return thread.sideId
    }

    @Synchronized fun freshFrom(id: String): String {
        val t = find(id)?.takeIf { it.archivedAt == null } ?: return create()
        val anchor = t.draftAnchor?.takeIf { t.draft.startsWith(it.quote) } ?: return create()
        put(t.copy(draft = t.draft.removePrefix(anchor.quote), draftAnchor = null))
        return create(anchor)
    }

    @Synchronized fun edit(id: String, text: String) {
        val t = find(id) ?: return
        put(t.copy(draft = text, draftAnchor = t.draftAnchor?.takeIf { text.startsWith(it.quote.trimEnd('\n')) }))
    }

    @Synchronized fun handoff(id: String, text: String?) {
        find(id)?.let { put(it.copy(handoff = text)) }
    }

    @Synchronized fun read(id: String) {
        find(id)?.takeIf { it.unread }?.let { put(it.copy(unread = false), touch = false) }
    }

    private fun invalidate(t: SideThread): SideThread {
        val next = t.copy(generation = t.generation + 1, busy = null, messages = t.messages.map {
            if (it.status == STREAMING) it.copy(status = "Stopped") else it
        })
        jobs.remove(t.sideId)?.cancel()
        prefixes.remove(t.sideId)
        return next
    }

    @Synchronized fun stop(id: String) {
        find(id)?.let { put(invalidate(it)) }
    }

    @Synchronized fun archive(id: String) {
        val t = find(id) ?: return
        put(if (t.archivedAt == null) invalidate(t).copy(archivedAt = System.currentTimeMillis())
            else t.copy(archivedAt = null))
    }

    @Synchronized fun delete(id: String) {
        val removed = invalidate(find(id) ?: return)
        pending.remove(id)
        db.later {
            saved.remove(id)
            runCatching { db.deleteSide(removed.chatId, id) }.onFailure { trouble("Couldn't delete side chat.") }
        }
        state.value = state.value.orEmpty().filterNot { it.sideId == id }
    }

    @Synchronized fun dispose() {
        disposed = true
        pending.clear()
        jobs.values.toList().forEach { it.cancel() }
        jobs.clear()
        prefixes.clear()
        state.value = emptyList()
    }

    @Synchronized fun send(id: String, retry: String? = null, summarize: Boolean = false) {
        val t = find(id) ?: return
        if (t.busy != null || t.archivedAt != null || disposed || summarize && t.handoff != null) return
        val chat = snapshot() ?: return
        val live = turn()
        val messages = t.messages.toMutableList()
        val index = if (retry == null) messages.size else messages.indexOfFirst { it.id == retry && !it.owner } - 1
        if (index < 0) return
        val question = when {
            summarize -> SUMMARIZE
            retry != null -> messages[index].text
            else -> t.draft
        }
        if (question.isBlank()) return
        val history = messages.take(index)
        val fresh = !summarize && retry == null
        if (!summarize) {
            val reply = SideMessage(owner = false, text = "", snapshotLeaf = chat.leaf, status = STREAMING)
            if (fresh) {
                messages += SideMessage(owner = true, text = question, anchor = t.draftAnchor, snapshotLeaf = chat.leaf)
                messages += reply
            } else {
                messages[index] = messages[index].copy(snapshotLeaf = chat.leaf)
                messages[index + 1] = reply
            }
        }
        val generation = t.generation + 1
        val title = if (fresh && t.title.isBlank()) question.lineSequence()
            .firstOrNull { it.isNotBlank() && !it.startsWith("> ") }?.take(64)
            ?: question.removePrefix("> ").trim().take(64) else t.title
        put(t.copy(messages = messages, title = title, generation = generation, error = null,
            draft = if (fresh) "" else t.draft, draftAnchor = if (fresh) null else t.draftAnchor,
            busy = when {
                chat.model.onPhone -> "Waiting for on-device model…"
                summarize -> "Summarizing…"
                else -> "Answering…"
            }))
        val prefix = if (summarize) prefixes[id] else prefixes.remove(id)?.takeIf { retry == null }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val model = chat.model
            val answer = StringBuilder()
            var route = model.label
            var usage = Usage()
            var reason = "error"
            var context: SideContext? = null
            fun publish(done: Boolean, error: String? = null, checkpoint: Boolean = true) = synchronized(this@SideChatManager) {
                val current = find(id)?.takeIf { it.generation == generation && it.busy != null } ?: return@synchronized
                val updated = if (summarize) current.messages else current.messages.toMutableList().apply {
                    this[index + 1] = this[index + 1].copy(text = answer.toString(), status = if (done) error else STREAMING)
                }
                val prompt = context
                if (done) {
                    jobs.remove(id)
                    if (error == null && !summarize && index + 2 == updated.size && prompt != null) {
                        val c = prompt.conversation
                        prefixes[id] = prompt.copy(conversation = c.copy(messages = c.messages + ChatMessage.Assistant(answer.toString())))
                    }
                }
                put(current.copy(messages = updated, unread = done || current.unread,
                    busy = if (done) null else if (summarize) "Summarizing…" else "Answering…",
                    error = if (summarize) error else null,
                    handoff = if (done && summarize && error == null) answer.toString() else current.handoff,
                    usage = if (done) current.usage.record(route, usage, prompt?.estimate ?: 0, reason) else current.usage,
                ), save = checkpoint)
            }
            try {
                val prompt = sideContext(chat, live, history, question, limit(model), prefix)
                context = prompt
                ensureActive()
                val request = InferenceRequest(target = targetFor(model), privacy = privacyFor(model),
                    parts = listOf(part(prompt.conversation.encode().toByteArray())), conversation = true,
                    maxOutputTokens = prompt.outputTokens, cacheScope = if (model.onPhone) id else null)
                var painted = 0L
                var lastCheckpoint = 0L
                val terminal = generate(request).firstOrNull { event ->
                    when (event) {
                        is InferenceEvent.Started -> {
                            route = "${event.route.provider.wire} / ${event.route.modelId}"
                            publish(false, checkpoint = false)
                        }
                        is InferenceEvent.Delta -> {
                            answer.append(event.text)
                            val now = System.nanoTime()
                            if (!summarize && now - painted >= 40_000_000) {
                                val save = now - lastCheckpoint >= 1_000_000_000
                                publish(false, checkpoint = save)
                                painted = now
                                if (save) lastCheckpoint = now
                            }
                        }
                        is InferenceEvent.ToolDelta, is InferenceEvent.ToolCall -> error("Side chat cannot use tools.")
                        is InferenceEvent.Failed, is InferenceEvent.Completed, InferenceEvent.Cancelled -> return@firstOrNull true
                        is InferenceEvent.Thinking, is InferenceEvent.Carry, is InferenceEvent.Queued, is InferenceEvent.Progress -> Unit
                    }
                    false
                }
                when (terminal) {
                    is InferenceEvent.Completed -> {
                        usage = terminal.usage
                        reason = terminal.finishReason.wire
                        check(terminal.finishReason in listOf(FinishReason.STOP, FinishReason.LENGTH) && answer.isNotBlank()) {
                            "No answer ($reason)"
                        }
                        publish(true)
                    }
                    is InferenceEvent.Failed -> {
                        usage = terminal.usage ?: Usage()
                        publish(true, terminal.error.message)
                    }
                    InferenceEvent.Cancelled -> publish(true, "Stopped")
                    else -> publish(true, "Interrupted")
                }
            } catch (e: CancellationException) {
                publish(true, "Stopped")
                throw e
            } catch (e: Exception) {
                publish(true, e.message ?: "Couldn't answer")
            }
        }
        jobs[id] = job
        job.start()
    }
}
