package dev.mandel.layer.vault

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerTopBar
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin

/** A screen's title row: Back (when [onBack] is given), the title, then [actions]. */
@Composable
fun TopRow(
    title: String,
    onBack: (() -> Unit)?,
    gutter: Dp = 16.dp,
    actions: (@Composable () -> Unit)? = null,
) = LayerTopBar(
    title = title,
    gutter = gutter,
    leadingIcon = if (onBack != null) LayerIcons.Back else null,
    leadingDescription = "Back",
    onLeadingClick = onBack,
    titleMaxLines = 2,
    trailing = actions,
)

/** A device's key code, set apart so it's easy to compare with the other screen. */
@Composable
private fun KeyCode(code: String, modifier: Modifier = Modifier) = Surface(
    color = MaterialTheme.colorScheme.surfaceContainerHighest,
    contentColor = MaterialTheme.colorScheme.onSurface,
    shape = TileShape,
    modifier = modifier.fillMaxWidth(),
) {
    Text(
        code,
        style = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace),
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

/** What the access card says. [asking]: other devices wait on this one. */
private class AccessInfo(
    val title: String,
    val body: String,
    @param:DrawableRes val icon: Int,
    val code: String? = null,
    val asking: Boolean = false,
    val action: Pair<String, () -> Unit>? = null,
)

private fun accessInfo(v: VaultController, a: Access, onCreate: () -> Unit): AccessInfo? {
    val s = v.state
    val t = v.texts
    val request = a.myRequest
    val pending = if (a.mine != null) a.pending else emptyList()
    return when {
        !s.hasIdentity -> AccessInfo("Set up this phone", t.setUpBody, LayerIcons.Key, action = "Set up" to v::setUp)
        a.noVault -> AccessInfo(t.noVaultTitle, t.noVaultBody, LayerIcons.Shield, action = t.createLabel to onCreate)
        a.mine == null && request != null ->
            AccessInfo("Waiting for access", t.waitingBody, LayerIcons.Devices, code = v.fingerprint(request.recipient))
        a.mine == null -> AccessInfo(
            "No access",
            if (a.removed) t.removedBody else "This phone can't open the vault.",
            LayerIcons.Lock,
            action = "Ask for access" to { v.requestAccess() },
        )
        // Shown whenever someone is waiting, so a dismissed (Later) request isn't forgotten.
        pending.isNotEmpty() -> AccessInfo(
            "${pending.size} device${if (pending.size > 1) "s" else ""} asking for access",
            pending.joinToString { it.name },
            LayerIcons.Devices,
            asking = true,
            action = (if (s.unlocked) "Review" else "Unlock to review") to { v.review() },
        )
        else -> null
    }
}

/**
 * What this phone can do with the vault, and the next step if it can't yet:
 * set up / create / waiting with its key code / no access / N devices asking.
 * Shows nothing when there's nothing to do.
 */
@Composable
fun AccessCard(v: VaultController, onCreate: () -> Unit, modifier: Modifier = Modifier, gutter: Dp = 16.dp) {
    val a = v.state.access ?: return
    val info = accessInfo(v, a, onCreate) ?: return
    val scheme = MaterialTheme.colorScheme
    Surface(
        color = if (info.asking) scheme.secondaryContainer else scheme.surfaceContainerHigh,
        contentColor = if (info.asking) scheme.onSecondaryContainer else scheme.onSurface,
        shape = TileShape,
        modifier = modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 8.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painterResource(info.icon), contentDescription = null, modifier = Modifier.size(24.dp),
                    tint = if (info.asking) scheme.onSecondaryContainer else scheme.primary,
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    info.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                info.body, style = MaterialTheme.typography.bodyMedium,
                color = if (info.asking) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
            )
            info.code?.let {
                Spacer(Modifier.height(12.dp))
                KeyCode(it)
            }
            info.action?.let { (label, onClick) ->
                Spacer(Modifier.height(12.dp))
                val size = Modifier.heightIn(min = TouchMin)
                // Someone is waiting on an answer: the stronger button.
                if (info.asking) Button(onClick, size, shape = PillShape) { Text(label) }
                else FilledTonalButton(onClick, size, shape = PillShape) { Text(label) }
            }
        }
    }
}

/** The permission prompt: another device asks to open the vault. */
@Composable
fun AllowDialog(v: VaultController, m: Member) {
    AlertDialog(
        onDismissRequest = { v.later(m) },
        icon = { Icon(painterResource(LayerIcons.Devices), contentDescription = null, modifier = Modifier.size(24.dp)) },
        title = { Text("Allow ${m.name} to open the vault?", textAlign = TextAlign.Center) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("${m.name} (${m.kind}) ${v.texts.allowWhat}")
                Spacer(Modifier.height(16.dp))
                Text("Check it shows the same code:")
                Spacer(Modifier.height(8.dp))
                KeyCode(v.fingerprint(m.recipient))
                Spacer(Modifier.height(16.dp))
                Text(v.texts.denyHint, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button(onClick = { v.approve(m) }, shape = PillShape, modifier = Modifier.heightIn(min = TouchMin)) { Text("Allow") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { v.later(m) }, modifier = Modifier.heightIn(min = TouchMin)) { Text("Later") }
                DangerButton("Deny") { v.deny(m) }
            }
        },
    )
}

@Composable
internal fun DangerButton(label: String, onClick: () -> Unit) = TextButton(
    onClick = onClick,
    modifier = Modifier.heightIn(min = TouchMin),
    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
) { Text(label) }
