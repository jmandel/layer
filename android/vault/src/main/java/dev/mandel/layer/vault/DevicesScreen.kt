package dev.mandel.layer.vault

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.ArtShape
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerTopBar
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.ScrollAwayScaffold
import dev.mandel.layer.design.SectionTitle
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.design.screenGutter

/** One device on the Devices screen: what it is, its key code, and what can be done about it. */
@Composable
private fun DeviceRow(
    name: String,
    detail: String,
    code: String?,
    modifier: Modifier = Modifier,
    actions: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(48.dp).clip(ArtShape).background(scheme.secondaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(LayerIcons.Devices), contentDescription = null, tint = scheme.onSecondaryContainer, modifier = Modifier.size(24.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.bodyLarge)
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                if (code != null) Text(
                    "Key $code", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        actions?.invoke(this)
    }
}

/**
 * Who can open the vault, who allowed whom, key codes; remove (and rotate),
 * allow or deny requests. Fills the space it's given; the caller has already
 * applied the top and side insets.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DevicesScreen(v: VaultController, onBack: () -> Unit, onRevoke: (Wrap) -> Unit) {
    val a = v.state.access ?: return
    var revokingId by rememberSaveable { mutableStateOf<String?>(null) }
    val revoking = a.wraps.firstOrNull { it.id == revokingId }
    val current = a.wraps.filter { it.vault == a.vault }
    val pending = if (a.noVault) emptyList() else a.pending
    val stale = a.wraps.count { it.vault != a.vault }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val gutter = screenGutter(maxWidth)
        val state = rememberLazyListState()
        Box(Modifier.fillMaxSize().navigationBarsPadding(), contentAlignment = Alignment.TopCenter) {
            ScrollAwayScaffold(
                state, Modifier.widthIn(max = 640.dp + gutter * 2).fillMaxSize(),
                header = {
                    LayerTopBar("Devices with access", gutter, leadingIcon = LayerIcons.Back,
                        leadingDescription = "Back", onLeadingClick = onBack)
                },
            ) { top ->
                LazyColumn(
                    Modifier.fillMaxSize(), state,
                    contentPadding = PaddingValues(start = gutter, end = gutter, top = top + 8.dp, bottom = 24.dp),
                ) {
                    item(key = "intro") {
                        Text(
                            if (a.noVault) "No vault yet." else "${current.size} with access. ${v.texts.devicesIntro}",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                    if (pending.isNotEmpty()) {
                        item(key = "asking") { SectionTitle("Asking for access", Modifier.padding(top = 16.dp)) }
                        items(pending, key = { "p" + it.id }) { m ->
                            DeviceRow(name = m.name, detail = m.kind, code = v.fingerprint(m.recipient)) {
                                FlowRow(Modifier.align(Alignment.End).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    DangerButton("Deny") { v.deny(m) }
                                    FilledTonalButton(
                                        onClick = { v.approve(m) }, enabled = a.mine != null, shape = PillShape,
                                        modifier = Modifier.heightIn(min = TouchMin),
                                    ) { Text("Allow") }
                                }
                            }
                        }
                    }
                    if (current.isNotEmpty()) item("current") {
                        SectionTitle("Approved devices", Modifier.padding(top = 16.dp))
                    }
                    items(current, key = { "w" + it.id }) { w ->
                        val by = a.members.firstOrNull { it.id == w.by }?.name ?: if (w.by == w.member) "itself (created the vault)" else "another device"
                        DeviceRow(
                            name = w.name + if (w.member == a.me) " (this phone)" else "",
                            detail = "${w.kind} · allowed by $by",
                            code = a.members.firstOrNull { it.id == w.member }?.let { v.fingerprint(it.recipient) },
                            actions = if (w.member == a.me) null else {
                                { Box(Modifier.align(Alignment.End)) { DangerButton("Remove…") { revokingId = w.id } } }
                            },
                        )
                    }
                    if (stale > 0) item(key = "stale") {
                        Text(
                            "Some devices use an older vault key. Their old access will be removed when the key changes.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }
    revoking?.let { w ->
        AlertDialog(
            onDismissRequest = { revokingId = null },
            title = { Text("Remove ${w.name}?") },
            text = { Text(v.texts.removeBody, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { DangerButton("Remove and rotate") { revokingId = null; onRevoke(w) } },
            dismissButton = {
                TextButton(onClick = { revokingId = null }, modifier = Modifier.heightIn(min = TouchMin)) { Text("Cancel") }
            },
        )
    }
}
