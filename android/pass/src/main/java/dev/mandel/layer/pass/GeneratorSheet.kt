package dev.mandel.layer.pass

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GeneratorSheet(choice: PasswordChoice, dismiss: () -> Unit, use: (String) -> Unit) {
    val opts = choice.options
    val pw = choice.password
    val scheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetMaxWidth = 480.dp, containerColor = scheme.surfaceContainerLow,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                Text("Generate password", style = MaterialTheme.typography.titleLarge)
                Text("TEST VAULT · sample data only", style = MaterialTheme.typography.bodySmall, color = scheme.tertiary)
                Spacer(Modifier.height(16.dp))
                Surface(color = scheme.surfaceContainerHighest, shape = TileShape, modifier = Modifier.fillMaxWidth()) {
                    Text(pw.ifEmpty { "Choose at least one character type." }, Modifier.padding(16.dp),
                        style = MaterialTheme.typography.titleMedium, fontFamily = if (pw.isEmpty()) null else FontFamily.Monospace)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Length ${opts.length}", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"))
                    TextButton({ choice.generate() }, enabled = pw.isNotEmpty()) { IconLabel(LayerIcons.Refresh, "Another") }
                }
                Slider(value = opts.length.toFloat(), onValueChange = {
                    if (it.toInt() != opts.length) choice.generate(opts.copy(length = it.toInt()))
                }, valueRange = 8f..64f, modifier = Modifier.semantics { contentDescription = "Length" })
                Choice("Lowercase a–z", opts.lower) { choice.generate(opts.copy(lower = it)) }
                Choice("Uppercase A–Z", opts.upper) { choice.generate(opts.copy(upper = it)) }
                Choice("Digits 0–9", opts.digits) { choice.generate(opts.copy(digits = it)) }
                Choice("Symbols !#%…", opts.symbols) { choice.generate(opts.copy(symbols = it)) }
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.End) {
                DialogButton("Cancel", onClick = dismiss)
                Spacer(Modifier.width(8.dp))
                Button({ use(pw) }, enabled = pw.isNotEmpty(), modifier = Modifier.heightIn(min = TouchMin)) { Text("Use password") }
            }
        }
    }
}

@Composable
private fun Choice(label: String, value: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(value, role = Role.Checkbox, onValueChange = onChange).heightIn(min = TouchMin),
    verticalAlignment = Alignment.CenterVertically,
) {
    Checkbox(value, onCheckedChange = null)
    Spacer(Modifier.width(12.dp))
    Text(label, style = MaterialTheme.typography.bodyLarge)
}
