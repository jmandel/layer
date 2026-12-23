package dev.mandel.layer.pass

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons

@Composable
internal fun Overflow(act: PassHost, showLock: Boolean, go: (MainActivity.Screen) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    var confirmWipe by rememberSaveable { mutableStateOf(false) }
    Box {
        LayerIconButton(LayerIcons.More, "More", onClick = { open = true })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            MenuItem(LayerIcons.Add, "Add sample entries") { open = false; act.addSamples() }
            MenuItem(LayerIcons.Devices, "Devices with access") { open = false; go(MainActivity.Screen.Devices) }
            MenuItem(LayerIcons.Archive, "Trash") { open = false; act.openTrash() }
            if (act.unlocked && !showLock) MenuItem(LayerIcons.Lock, "Lock now") { open = false; act.lock() }
            HorizontalDivider()
            MenuItem(LayerIcons.Trash, "Wipe test vault", MaterialTheme.colorScheme.error) { open = false; confirmWipe = true }
        }
    }
    if (confirmWipe) AlertDialog(
        onDismissRequest = { confirmWipe = false },
        title = { Text("Wipe the test vault?") },
        text = { Text("Deletes every test entry, every device's access and this phone's Pass key, on all devices. Entries stay in the layer's Trash for 30 days, still encrypted.") },
        confirmButton = { DangerButton("Wipe") { confirmWipe = false; act.wipe() } },
        dismissButton = { DialogButton("Cancel") { confirmWipe = false } },
    )
}

@Composable
private fun MenuItem(@DrawableRes icon: Int, label: String, color: Color? = null, onClick: () -> Unit) = DropdownMenuItem(
    text = { Text(label, color = color ?: MaterialTheme.colorScheme.onSurface) },
    leadingIcon = { Icon(painterResource(icon), null, Modifier.size(24.dp), tint = color ?: MaterialTheme.colorScheme.onSurfaceVariant) },
    onClick = onClick,
)
