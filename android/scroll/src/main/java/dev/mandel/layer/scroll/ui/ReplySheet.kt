package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.model.Post
import java.text.BreakIterator

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReplySheet(
    parent: Post,
    onDismiss: () -> Unit,
    onSend: (String, (Result<Unit>) -> Unit) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var text by rememberSaveable(parent.postKey) { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val graphemes = remember(text) { countGraphemes(text) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.xl)
                .padding(bottom = Space.xxl),
            verticalArrangement = Arrangement.spacedBy(Space.md),
        ) {
            Text(
                text = "Reply to @${parent.author.handle.removePrefix("@")}",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = parent.text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            OutlinedTextField(
                value = text,
                onValueChange = { text = it; error = null },
                placeholder = { Text("Write your reply") },
                minLines = 3,
                maxLines = 6,
                modifier = Modifier.fillMaxWidth(),
            )
            if (error != null) {
                Text(error.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${300 - graphemes}",
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = if (graphemes > 300) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = {
                        sending = true
                        onSend(text) { res ->
                            sending = false
                            res.onSuccess { onDismiss() }
                            res.onFailure { error = "Couldn’t send. Your draft is still here." }
                        }
                    },
                    enabled = !sending && text.isNotBlank() && graphemes <= 300,
                    modifier = Modifier.heightIn(min = TouchMin),
                ) {
                    Text(if (sending) "Sending…" else "Reply")
                }
            }
        }
    }
}

internal fun countGraphemes(text: String): Int {
    if (text.isEmpty()) return 0
    val it = BreakIterator.getCharacterInstance()
    it.setText(text)
    var count = 0
    while (it.next() != BreakIterator.DONE) count++
    return count
}
