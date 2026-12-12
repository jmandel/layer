package dev.mandel.layer.vault

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
fun TopRow(title: String, onBack: (() -> Unit)?, actions: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "Back") } else Spacer(Modifier.width(12.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        actions()
    }
}

@Composable
private fun Label(s: String) = Text(
    s, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(top = 16.dp, bottom = 2.dp),
)

/**
 * What this phone can do with the vault, and the next step if it can't yet:
 * set up / create / waiting with its key code / no access / N devices asking.
 * Shows nothing when there's nothing to do.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AccessCard(v: VaultController, onCreate: () -> Unit) {
    val s = v.state
    val a = s.access ?: return
    val t = v.texts
    val pending = if (a.mine != null) a.pending else emptyList()
    val (title, body, buttons) = when {
        !s.hasIdentity -> Triple("Set up this phone", t.setUpBody, listOf<Pair<String, () -> Unit>>("Set up" to v::setUp))
        a.noVault -> Triple(t.noVaultTitle, t.noVaultBody, listOf(t.createLabel to onCreate))
        a.mine == null && a.myRequest != null -> Triple(
            "Waiting for access", t.waitingBody + "\n" + v.fingerprint(a.myRequest!!.recipient), emptyList(),
        )
        a.mine == null -> Triple(
            "No access",
            if (a.removed) t.removedBody else "This phone can't open the vault.",
            listOf("Ask for access" to v::requestAccess),
        )
        // Shown whenever someone is waiting, so a dismissed (Later) request isn't forgotten.
        pending.isNotEmpty() -> Triple(
            "${pending.size} device${if (pending.size > 1) "s" else ""} asking for access",
            pending.joinToString { it.name },
            listOf((if (s.unlocked) "Review" else "Unlock to review") to v::review),
        )
        else -> return
    }
    OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium)
            if (buttons.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, f) in buttons) FilledTonalButton(onClick = f, modifier = Modifier.padding(top = 8.dp)) { Text(label) }
            }
        }
    }
}

/** The permission prompt: another device asks to open the vault. */
@Composable
fun AllowDialog(v: VaultController, m: Member) {
    AlertDialog(
        onDismissRequest = { v.later(m) },
        title = { Text("Allow ${m.name} to open the vault?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("${m.name} (${m.kind}) ${v.texts.allowWhat}")
                Spacer(Modifier.height(8.dp))
                Text("Check it shows the same code:")
                Text(v.fingerprint(m.recipient), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(8.dp))
                Text(v.texts.denyHint, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { v.approve(m) }) { Text("Allow") } },
        dismissButton = {
            Row {
                TextButton(onClick = { v.later(m) }) { Text("Later") }
                TextButton(onClick = { v.deny(m) }) { Text("Deny") }
            }
        },
    )
}

/** Who can open the vault, who allowed whom, key codes; remove (and rotate), allow or deny requests. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DevicesScreen(v: VaultController, onBack: () -> Unit, onRevoke: (Wrap) -> Unit) {
    val a = v.state.access ?: return
    var revokingId by rememberSaveable { mutableStateOf<String?>(null) }
    val revoking = a.wraps.firstOrNull { it.id == revokingId }
    TopRow("Devices with access", onBack = onBack)
    LazyColumn(Modifier.fillMaxSize().navigationBarsPadding(), contentPadding = PaddingValues(bottom = 24.dp)) {
        val current = a.wraps.filter { it.vault == a.vault }
        item {
            Text(
                if (a.noVault) "No vault yet." else "Vault ${a.vault.take(8)} · ${current.size} with access. ${v.texts.devicesIntro}",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp),
            )
        }
        items(current, key = { "w" + it.id }) { w ->
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(w.name + if (w.member == a.me) " (this phone)" else "", style = MaterialTheme.typography.bodyLarge)
                val by = a.members.firstOrNull { it.id == w.by }?.name ?: if (w.by == w.member) "itself (created the vault)" else "another device"
                Text("${w.kind} · allowed by $by", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                a.members.firstOrNull { it.id == w.member }?.let { Text("Key ${v.fingerprint(it.recipient)}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
                if (w.member != a.me) TextButton(onClick = { revokingId = w.id }) { Text("Remove…", color = MaterialTheme.colorScheme.error) }
            }
            HorizontalDivider()
        }
        val pending = if (a.noVault) emptyList() else a.pending
        if (pending.isNotEmpty()) {
            item { Label("  Asking for access") }
            items(pending, key = { "p" + it.id }) { m ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(m.name, style = MaterialTheme.typography.bodyLarge)
                    Text("Key ${v.fingerprint(m.recipient)}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    FlowRow {
                        TextButton(onClick = { v.deny(m) }) { Text("Deny") }
                        TextButton(onClick = { v.approve(m) }, enabled = a.mine != null) { Text("Allow") }
                    }
                }
            }
        }
        val stale = a.wraps.filter { it.vault != a.vault }
        if (stale.isNotEmpty()) item {
            Text("${stale.size} wrap(s) for another vault key (two vaults were made while apart); they are removed at the next key rotation.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp))
        }
    }
    revoking?.let { w ->
        AlertDialog(
            onDismissRequest = { revokingId = null },
            title = { Text("Remove ${w.name}?") },
            text = { Text(v.texts.removeBody) },
            confirmButton = { TextButton(onClick = { revokingId = null; onRevoke(w) }) { Text("Remove and rotate", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { revokingId = null }) { Text("Cancel") } },
        )
    }
}
