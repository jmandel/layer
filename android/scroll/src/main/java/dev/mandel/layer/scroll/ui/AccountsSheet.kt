package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.model.XBridgeState
import dev.mandel.layer.scroll.net.SessionStore
import dev.mandel.layer.scroll.sync.LayerSyncMode

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AccountsSheet(
    bskyHandle: String?,
    bskyPds: String?,
    xState: XBridgeState,
    importStatus: dev.mandel.layer.scroll.sync.ImportStatus,
    onImport: () -> Unit,
    onRetry: () -> Unit,
    layerMode: LayerSyncMode,
    onDismiss: () -> Unit,
    onLoginBluesky: (String, String, String, (Result<*>) -> Unit) -> Unit,
    onLogoutBluesky: () -> Unit,
    onOpenXSignIn: () -> Unit,
    onBrowseX: () -> Unit,
    onSignOutX: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scheme = MaterialTheme.colorScheme
    var identifier by rememberSaveable { mutableStateOf("") }
    var appPassword by remember { mutableStateOf("") }
    var pds by rememberSaveable { mutableStateOf(SessionStore.DEFAULT_PDS) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.xl)
                .padding(bottom = Space.xxl),
            verticalArrangement = Arrangement.spacedBy(Space.lg),
        ) {
            Text("Accounts", style = MaterialTheme.typography.titleLarge)

            // Bluesky card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(TileShape)
                    .background(scheme.surfaceContainerLow)
                    .border(1.dp, scheme.outlineVariant, TileShape)
                    .padding(Space.lg),
                verticalArrangement = Arrangement.spacedBy(Space.sm),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ScrollIcon(ScrollIcons.Bluesky, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(Space.sm))
                    Text("Bluesky", style = MaterialTheme.typography.titleMedium)
                }
                if (bskyHandle != null) {
                    Text(
                        text = "Signed in as @$bskyHandle",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurface,
                    )
                    if (!bskyPds.isNullOrBlank()) {
                        Text(
                            text = bskyPds,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = onLogoutBluesky,
                        modifier = Modifier.heightIn(min = TouchMin),
                    ) {
                        Text("Sign out of Bluesky")
                    }
                } else {
                    Text(
                        text = "Use a Bluesky app password. Scroll keeps your encrypted session on this device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = identifier,
                        onValueChange = { identifier = it; errorMsg = null },
                        label = { Text("Handle or email") },
                        placeholder = { Text("alice.bsky.social") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = appPassword,
                        onValueChange = { appPassword = it; errorMsg = null },
                        label = { Text("App Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (showAdvanced) {
                        OutlinedTextField(
                            value = pds,
                            onValueChange = { pds = it },
                            label = { Text("PDS URL") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        TextButton(onClick = { showAdvanced = true }) {
                            Text("Custom PDS")
                        }
                    }
                    if (errorMsg != null) {
                        Text(
                            text = errorMsg.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.error,
                        )
                    }
                    Button(
                        onClick = {
                            if (identifier.isBlank() || appPassword.isBlank()) {
                                errorMsg = "Enter your handle and App Password"
                                return@Button
                            }
                            submitting = true
                            errorMsg = null
                            onLoginBluesky(identifier, appPassword, pds) { res ->
                                submitting = false
                                res.onFailure { errorMsg = "Sign-in failed. Check your account, app password and server." }
                                res.onSuccess {
                                    appPassword = ""
                                }
                            }
                        },
                        enabled = !submitting,
                        modifier = Modifier.heightIn(min = TouchMin),
                    ) {
                        Text(if (submitting) "Signing in…" else "Sign in to Bluesky")
                    }
                }
            }

            // X card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(TileShape)
                    .background(scheme.surfaceContainerLow)
                    .border(1.dp, scheme.outlineVariant, TileShape)
                    .padding(Space.lg),
                verticalArrangement = Arrangement.spacedBy(Space.sm),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ScrollIcon(ScrollIcons.X, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(Space.sm))
                    Text("X", style = MaterialTheme.typography.titleMedium)
                }
                val xConnected = xState == XBridgeState.READY || xState == XBridgeState.SYNCING
                Text(
                    text = if (xConnected) {
                        "Signed in via your visible X session. Scroll reads posts X renders while you browse or refresh."
                    } else {
                        "Sign in directly on x.com inside Scroll. Your session cookies never leave this device."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                    if (xConnected) {
                        FilledTonalButton(onClick = onBrowseX, modifier = Modifier.heightIn(min = TouchMin)) {
                            Text("Open X")
                        }
                        OutlinedButton(onClick = onSignOutX, modifier = Modifier.heightIn(min = TouchMin)) {
                            Text("Sign out")
                        }
                    } else {
                        Button(onClick = onOpenXSignIn, modifier = Modifier.heightIn(min = TouchMin)) {
                            Text("Sign in to X")
                        }
                    }
                }
            }

            // Honest Layer companion state (§11)
            Text(
                text = when (layerMode) {
                    LayerSyncMode.CONNECTED -> "Layer sync connected for Saved posts and Caught-up position."
                    LayerSyncMode.AVAILABLE -> "Layer sync is unavailable. Check setup and access in Layer. Your changes stay on this device."
                    LayerSyncMode.STANDALONE -> "Running standalone locally (Layer sync optional)."
                },
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )

            if (importStatus.needsAccess.isNotEmpty()) {
                Text("Reed import needs read access in Layer. Your original data stays in Reed.")
                OutlinedButton(onClick = onImport) { Text("Import from Reed") }
            }
            if (importStatus.unresolved > 0) {
                Text("Sync issues to retry: ${importStatus.unresolved}")
                OutlinedButton(onClick = onRetry) { Text("Retry sync") }
            }
        }
    }
}
