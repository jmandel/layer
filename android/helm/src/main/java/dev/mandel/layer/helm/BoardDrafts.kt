package dev.mandel.layer.helm

import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One editor per destination, independent of the currently visible pane. */
internal class BoardDraft(initial: TextFieldValue = TextFieldValue()) {
    var value by mutableStateOf(initial)
        private set
    var sending by mutableStateOf(false)
        private set
    private var revision = 0L

    fun edit(next: TextFieldValue) {
        if (next.text != value.text) revision++
        value = next
    }

    suspend fun submit(send: suspend (String) -> Unit) {
        if (sending || value.text.isBlank()) return
        val submitted = revision
        sending = true
        try {
            send(value.text.trim())
            if (revision == submitted) edit(TextFieldValue())
        } finally {
            sending = false
        }
    }
}

internal class BoardDrafts(private val saved: SavedStateHandle) : ViewModel() {
    private val editors = mutableMapOf<String, BoardDraft>()

    fun editor(key: String) = editors.getOrPut(key) {
        val initial = saved.get<Bundle>(key)
        val draft = BoardDraft(if (initial == null) TextFieldValue() else TextFieldValue(
            initial.getString("text").orEmpty(), TextRange(initial.getInt("start"), initial.getInt("end")),
        ))
        saved.setSavedStateProvider(key) {
            Bundle().apply {
                putString("text", draft.value.text)
                putInt("start", draft.value.selection.start)
                putInt("end", draft.value.selection.end)
            }
        }
        draft
    }

    fun submit(draft: BoardDraft, send: (String) -> Unit, failed: (String) -> Unit) {
        viewModelScope.launch {
            try {
                draft.submit { text -> withContext(Dispatchers.IO) { send(text) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(e.message ?: "Couldn’t send")
            }
        }
    }
}
