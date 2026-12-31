package dev.mandel.layer.pass

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.ScrollAwayScaffold
import dev.mandel.layer.design.TouchMin

@Composable
internal fun EditScreen(act: PassHost, e: Entry?, back: () -> Unit, gutter: Dp, split: Boolean) {
    val memory = act.memory
    val body = e?.let { memory.revealed[it.id] }
    val title = if (e == null) "New entry" else "Edit ${e.name}"
    if (e != null && body == null) {
        LaunchedEffect(e.id) { act.reveal(e) }
        Column(Modifier.fillMaxSize().navigationBarsPadding()) {
            PaneHeader(title, gutter, split, back, "TEST VAULT")
            Notice(LayerIcons.Lock, "Locked", "Unlock to edit this entry.",
                Modifier.weight(1f).verticalScroll(rememberScrollState()), "Unlock" to { act.reveal(e) })
        }
        return
    }
    val draft = remember(e?.id, memory.generation) { memory.draft ?: EntryDraft(e, body) }
    SideEffect { memory.draft = draft }
    val scroll = rememberScrollState()
    val focus = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    val plain = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false)
    val enabled = !memory.saving
    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        ScrollAwayScaffold(scroll, Modifier.weight(1f), pinned = focused, header = {
            PaneHeader(title, gutter, split, back)
        }) { top ->
            // TextField keeps internal editing state. Only the in-memory draft owns restoration.
            CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                Column(
                    Modifier.fillMaxSize().verticalScroll(scroll).padding(start = gutter, end = gutter, top = top + 8.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val field = Modifier.fillMaxWidth().onFocusChanged { focused = it.hasFocus }
                    OutlinedTextField(draft.path, { draft.path = it }, field, enabled = enabled, label = { Text("Path") },
                        placeholder = { Text("folder/name") }, singleLine = true, keyboardOptions = plain)
                    OutlinedTextField(draft.url, { draft.url = it }, field, enabled = enabled, label = { Text("Website or app ID") },
                        singleLine = true, keyboardOptions = plain)
                    OutlinedTextField(draft.contents, { draft.contents = it }, field, enabled = enabled,
                        label = { Text("Entry contents") }, minLines = 5,
                        supportingText = { Text("First line is the password.") },
                        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace), keyboardOptions = plain)
                    TonalButton("Generate password", LayerIcons.Key) {
                        if (enabled) {
                            focus.clearFocus()
                            draft.generator = PasswordChoice()
                        }
                    }
                    if (e != null) Text("The previous version is kept (one level).", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 8.dp)) {
                draft.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("TEST VAULT · sample data only", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.tertiary)
                    Button(
                        onClick = { act.save(draft.entry, draft.path.text, draft.url.text, draft.contents.text) },
                        enabled = enabled && draft.valid, modifier = Modifier.heightIn(min = TouchMin),
                    ) { IconLabel(LayerIcons.Check, if (enabled) "Save" else "Saving…") }
                }
            }
        }
    }
    draft.generator?.let { GeneratorSheet(it, { draft.generator = null }, draft::usePassword) }
}
