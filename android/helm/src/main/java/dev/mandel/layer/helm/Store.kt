package dev.mandel.layer.helm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** The chats, and the work going on in them. [save] puts one on disk. */
class Store(private val save: (Chat) -> Unit) {
    /** Null until read from disk. */
    val list = MutableStateFlow<List<Chat>?>(null)
    val runs = MutableStateFlow<Map<String, Run>>(emptyMap())
    private val saving = Any()

    fun chat(id: String): Chat? = list.value?.firstOrNull { it.id == id }
    fun run(id: String): Run? = runs.value[id]

    /** Changes a chat in memory; [save] when it has settled. */
    fun edit(id: String, save: Boolean = true, f: (Chat) -> Chat) {
        list.update { l -> l?.map { if (it.id == id) f(it) else it } }
        if (save) save(id)
    }

    /** Reads it again under the lock, so that an older one is never written over a newer. */
    fun save(id: String) = synchronized(saving) { chat(id)?.let(save); Unit }

    fun begin(r: Run) = runs.update { it + (r.chatId to r) }
    fun end(id: String) = runs.update { it - id }
    fun change(id: String, f: (Run) -> Run) = runs.update { m -> m[id]?.let { m + (id to f(it)) } ?: m }

    fun tool(id: String, entry: String, save: Boolean = false, f: (ToolRun) -> ToolRun) =
        edit(id, save) { c -> c.update(entry) { e -> e.copy(tool = e.tool?.let(f)) } }
}
