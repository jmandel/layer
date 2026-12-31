package dev.mandel.layer.pass

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.ScrollAwayScaffold
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.pass.MainActivity.Screen
import java.text.DateFormat
import java.util.Date

@Composable
internal fun ViewScreen(act: PassHost, e: Entry, go: (Screen) -> Unit, gutter: Dp, split: Boolean, scroll: ScrollState) {
    val body = act.memory.revealed[e.id]
    var show by remember(e.id, act.memory.generation, body) { mutableStateOf(false) }
    LaunchedEffect(e.id, act.unlocked) {
        if (act.unlocked && body == null) act.reveal(e)
    }
    ScrollAwayScaffold(scroll, Modifier.fillMaxSize().navigationBarsPadding().imePadding(), header = {
        PaneHeader(e.name, gutter, split, { go(Screen.List) }, "TEST VAULT", close = split) {
            LayerIconButton(LayerIcons.Edit, "Edit entry", { go(Screen.Edit(e.id)) })
        }
    }) { top ->
        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(top = top, bottom = 24.dp)) {
            Field(gutter, "Password", actions = {
                if (body == null) {
                    TextButton({ act.reveal(e) }, Modifier.width(96.dp).heightIn(min = TouchMin)) { Text("Unlock") }
                } else {
                    LayerIconButton(if (show) LayerIcons.VisibilityOff else LayerIcons.Visibility,
                        if (show) "Hide password" else "Show password", { show = !show })
                    LayerIconButton(LayerIcons.Copy, "Copy password", { act.copy("password", body.password) })
                }
            }) {
                if (show && body != null) Secret(body.password)
                else Secret("••••••••••••", Modifier.clearAndSetSemantics { contentDescription = "Hidden" })
            }
            Column(Modifier.fillMaxWidth().animateContentSize(tween(180))) {
                if (body != null) {
                    if (body.username.isNotEmpty()) CopyField(act, gutter, "Username", body.username)
                    remember(body) { body.otpauth?.let(Totp::parse) }?.let { OtpField(gutter, act, it) }
                }
            }
            val url = e.url.ifEmpty { body?.url.orEmpty() }
            if (url.isNotEmpty()) CopyField(act, gutter, "Website or app", url)
            Field(gutter, "Path") { Text(e.path, style = MaterialTheme.typography.bodyLarge) }
            if (body != null && body.extra.isNotEmpty()) {
                Field(gutter, "Other lines") {
                    Text(body.extra, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                }
            }
            val changed = remember(e.changed) { DateFormat.getDateTimeInstance().format(Date(e.changed)) }
            Text("Changed $changed", Modifier.padding(horizontal = gutter, vertical = 16.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Box(Modifier.padding(horizontal = gutter - 12.dp)) {
                DangerButton("Delete entry", LayerIcons.Trash) { act.delete(e) }
            }
        }
    }
}

@Composable
private fun CopyField(act: PassHost, gutter: Dp, label: String, value: String) {
    Field(gutter, label, actions = {
        LayerIconButton(LayerIcons.Copy, "Copy $label", { act.copy(label, value) })
    }) { Text(value, style = MaterialTheme.typography.bodyLarge) }
}
