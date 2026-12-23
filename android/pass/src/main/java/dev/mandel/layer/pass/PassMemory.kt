package dev.mandel.layer.pass

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.TextFieldValue

/** Main-thread only. Retained by the activity ViewModel, never a SavedStateHandle or Bundle. */
class PassMemory {
    var generation by mutableStateOf(0L)
        private set
    var revealed by mutableStateOf<Map<String, Body>>(emptyMap())
        private set
    var draft by mutableStateOf<EntryDraft?>(null)
    var saving by mutableStateOf(false)
    private val opening = mutableSetOf<String>()

    fun beginReveal(ticket: Long, id: String) = ticket == generation && opening.add(id)

    fun finishReveal(ticket: Long, id: String) = ticket == generation && opening.remove(id)

    fun clear() {
        generation++
        opening.clear()
        revealed = emptyMap()
        draft = null
        saving = false
    }

    fun publish(ticket: Long, unlocked: Boolean, id: String, body: Body): Boolean {
        if (ticket != generation || !unlocked) return false
        revealed = revealed + (id to body)
        return true
    }

    fun forget(id: String) {
        opening.remove(id)
        revealed = revealed - id
    }
}

class EntryDraft(val entry: Entry?, body: Body?) {
    private val initial = body?.text ?: "\nlogin: "
    var path by mutableStateOf(TextFieldValue(entry?.path.orEmpty()))
    var url by mutableStateOf(TextFieldValue(entry?.url.orEmpty()))
    var contents by mutableStateOf(TextFieldValue(initial))
    var generator by mutableStateOf<PasswordChoice?>(null)
    var error by mutableStateOf<String?>(null)

    val dirty get() = path.text != entry?.path.orEmpty() || url.text != entry?.url.orEmpty() || contents.text != initial
    val valid get() = path.text.trim().trim('/').isNotBlank() && dirty

    fun usePassword(password: String) {
        contents = TextFieldValue(password + contents.text.substringAfterFirstLine())
        generator = null
    }

    private fun String.substringAfterFirstLine() = indexOf('\n').let { if (it < 0) "" else substring(it) }
}

class PasswordChoice {
    var options by mutableStateOf(Generator.Options())
        private set
    var password by mutableStateOf(Generator.generate(options))
        private set

    fun generate(next: Generator.Options = options) {
        options = next
        password = if (next.classes.isEmpty()) "" else Generator.generate(next)
    }
}

internal fun Vault.Snapshot.withEntry(entry: Entry) =
    copy(entries = (entries.filterNot { it.id == entry.id } + entry).sortedBy { it.path.lowercase() })
