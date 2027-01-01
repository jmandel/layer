package dev.mandel.layer

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.remote.DoorLabels
import dev.mandel.layer.ui.BusyLine
import dev.mandel.layer.ui.LayerTopBar
import dev.mandel.layer.ui.PillShape
import dev.mandel.layer.ui.SectionTitle
import dev.mandel.layer.ui.TileShape
import dev.mandel.layer.ui.TwoPaneMin
import dev.mandel.layer.ui.formatRelativeTime
import dev.mandel.layer.ui.screenGutter

/**
 * Stateless home screen for Layer (`dev.mandel.layer`).
 * Matches [dev.mandel.layer.remote.RemoteDoorScreen] and docs/VISUAL_LANGUAGE.md.
 */
@Composable
fun HomeScreen(
    state: HomeState,
    nowMs: Long,
    onSyncNow: () -> Unit,
    onBluetoothSync: () -> Unit,
    onOpenAccess: () -> Unit,
    onOpenAiModels: () -> Unit = {},
    onOpenFeedback: () -> Unit = {},
    onOpenRemoteDoor: () -> Unit,
    onOpenTrash: () -> Unit,
    onWaitingAction: (WaitingUi) -> Unit,
    onCreateDevice: (name: String) -> Unit,
    onSubmitJoinLink: (rawLink: String) -> Unit,
    onConfirmJoin: (JoinRequest) -> Unit,
    onDismissJoin: () -> Unit,
    onCopyText: (label: String, text: String) -> Unit,
    onWriteTestRecord: () -> Unit,
    onDismissNotice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
        ) {
            val gutter = screenGutter(maxWidth)
            val twoPane = maxWidth >= TwoPaneMin && state.phase is HomePhase.Ready
            val maxContentWidth = if (twoPane) 960.dp else 560.dp + gutter * 2

            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                LayerTopBar(
                    title = "Layer",
                    gutter = gutter,
                    leadingIcon = R.drawable.pl_layer_mark,
                    leadingDescription = null,
                    leadingTint = MaterialTheme.colorScheme.primary,
                    trailing = if (state.phase is HomePhase.Ready || state.phase is HomePhase.AwaitingApproval) {
                        {
                            IconButton(
                                onClick = onSyncNow,
                                enabled = !state.sync.syncing,
                                modifier = Modifier.size(48.dp),
                            ) {
                                Icon(
                                    painterResource(R.drawable.pl_sync),
                                    contentDescription = "Sync with woodear",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    } else null,
                )
                BusyLine(state.sync.syncing)

                HomeNoticeBanner(
                    notice = state.notice,
                    isError = state.noticeIsError,
                    gutter = gutter,
                    maxContentWidth = maxContentWidth,
                    onDismiss = onDismissNotice,
                )

                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    when (val phase = state.phase) {
                        HomePhase.Loading -> {
                            Spacer(Modifier.height(24.dp))
                        }
                        is HomePhase.NeedsDevice -> {
                            SingleColumnContainer(gutter) {
                                CreateDeviceCard(phase.defaultName, onCreateDevice)
                            }
                        }
                        is HomePhase.NeedsJoin -> {
                            SingleColumnContainer(gutter) {
                                JoinSetupCard(
                                    deviceId = phase.deviceId,
                                    addCommand = phase.addCommand,
                                    onCopyCommand = { onCopyText("layer add", phase.addCommand) },
                                    onSubmitJoinLink = onSubmitJoinLink,
                                )
                            }
                        }
                        is HomePhase.AwaitingApproval -> {
                            SingleColumnContainer(gutter) {
                                AwaitingApprovalCard(
                                    deviceId = phase.deviceId,
                                    addCommand = phase.addCommand,
                                    errorSummary = phase.errorSummary,
                                    syncing = state.sync.syncing,
                                    onCopyCommand = { onCopyText("layer add", phase.addCommand) },
                                    onCheckAgain = onSyncNow,
                                )
                            }
                        }
                        is HomePhase.Broken -> {
                            SingleColumnContainer(gutter) {
                                BrokenStateCard(phase.summary, phase.detail, onCopyText)
                            }
                        }
                        HomePhase.Ready -> {
                            val leftPane: @Composable () -> Unit = {
                                if (state.waiting.isNotEmpty()) {
                                    WaitingCard(state.waiting, onWaitingAction)
                                    Spacer(Modifier.height(16.dp))
                                }
                                SyncCard(state.sync, nowMs, onSyncNow, onBluetoothSync)
                                Spacer(Modifier.height(16.dp))
                                DevicesCard(state.devices, state.rosterVersion, state.deviceName)
                            }
                            val rightPane: @Composable () -> Unit = {
                                QuickAccessCard(
                                    state = state,
                                    nowMs = nowMs,
                                    onOpenAccess = onOpenAccess,
                                    onOpenAiModels = onOpenAiModels,
                                    onOpenFeedback = onOpenFeedback,
                                    onOpenRemoteDoor = onOpenRemoteDoor,
                                    onOpenTrash = onOpenTrash,
                                )
                                Spacer(Modifier.height(16.dp))
                                DiagnosticsCard(
                                    state = state,
                                    nowMs = nowMs,
                                    onWriteTestRecord = onWriteTestRecord,
                                    onCopyDetails = { onCopyText("Layer diagnostics", buildDiagnosticsText(state, nowMs)) },
                                )
                            }

                            if (twoPane) {
                                Row(
                                    Modifier
                                        .widthIn(max = 960.dp)
                                        .fillMaxWidth()
                                        .padding(horizontal = gutter, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    Column(Modifier.weight(1f)) { leftPane() }
                                    Column(Modifier.weight(1f)) { rightPane() }
                                }
                            } else {
                                SingleColumnContainer(gutter) {
                                    if (state.waiting.isNotEmpty()) {
                                        WaitingCard(state.waiting, onWaitingAction)
                                        Spacer(Modifier.height(16.dp))
                                    }
                                    SyncCard(state.sync, nowMs, onSyncNow, onBluetoothSync)
                                    Spacer(Modifier.height(16.dp))
                                    QuickAccessCard(
                                        state = state,
                                        nowMs = nowMs,
                                        onOpenAccess = onOpenAccess,
                                        onOpenAiModels = onOpenAiModels,
                                        onOpenFeedback = onOpenFeedback,
                                        onOpenRemoteDoor = onOpenRemoteDoor,
                                        onOpenTrash = onOpenTrash,
                                    )
                                    Spacer(Modifier.height(16.dp))
                                    DevicesCard(state.devices, state.rosterVersion, state.deviceName)
                                    Spacer(Modifier.height(16.dp))
                                    DiagnosticsCard(
                                        state = state,
                                        nowMs = nowMs,
                                        onWriteTestRecord = onWriteTestRecord,
                                        onCopyDetails = { onCopyText("Layer diagnostics", buildDiagnosticsText(state, nowMs)) },
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(24.dp))
                    Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
                }
            }
        }
    }

    state.pendingJoin?.let { req ->
        JoinConfirmDialog(
            request = req,
            onConfirm = { onConfirmJoin(req) },
            onDismiss = onDismissJoin,
        )
    }
}

@Composable
private fun SingleColumnContainer(gutter: Dp, content: @Composable () -> Unit) {
    Column(
        Modifier
            .widthIn(max = 560.dp + gutter * 2)
            .fillMaxWidth()
            .padding(horizontal = gutter, vertical = 8.dp),
    ) {
        content()
    }
}

@Composable
private fun HomeNoticeBanner(
    notice: String?,
    isError: Boolean,
    gutter: Dp,
    maxContentWidth: Dp,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val bg = if (isError) scheme.errorContainer else scheme.tertiaryContainer
    val fg = if (isError) scheme.onErrorContainer else scheme.onTertiaryContainer
    Column(
        Modifier
            .widthIn(max = maxContentWidth)
            .fillMaxWidth()
            .animateContentSize(tween(180)),
    ) {
        if (notice != null) {
            Row(
                Modifier
                    .padding(start = gutter, end = gutter, top = 8.dp, bottom = 4.dp)
                    .fillMaxWidth()
                    .clip(TileShape)
                    .background(bg)
                    .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isError) {
                    androidx.compose.foundation.Canvas(Modifier.size(14.dp)) {
                        val r = 4.5.dp.toPx()
                        val w = 1.75.dp.toPx()
                        drawLine(fg, androidx.compose.ui.geometry.Offset(center.x - r, center.y - r),
                            androidx.compose.ui.geometry.Offset(center.x + r, center.y + r), w, androidx.compose.ui.graphics.StrokeCap.Round)
                        drawLine(fg, androidx.compose.ui.geometry.Offset(center.x + r, center.y - r),
                            androidx.compose.ui.geometry.Offset(center.x - r, center.y + r), w, androidx.compose.ui.graphics.StrokeCap.Round)
                    }
                    Spacer(Modifier.width(10.dp))
                }
                Text(
                    notice,
                    style = MaterialTheme.typography.bodyMedium,
                    color = fg,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = fg),
                ) {
                    Text("Dismiss")
                }
            }
        }
    }
}

// ---- Waiting for you / Review ----

@Composable
private fun WaitingCard(items: List<WaitingUi>, onAction: (WaitingUi) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val anyActionable = items.any { it.actionLabel != null }
    Surface(
        color = if (anyActionable) scheme.secondaryContainer else scheme.surfaceContainerHigh,
        contentColor = if (anyActionable) scheme.onSecondaryContainer else scheme.onSurface,
        shape = TileShape,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (anyActionable) "Waiting for you" else "Waiting on another device",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                Box(
                    Modifier
                        .clip(PillShape)
                        .background(if (anyActionable) scheme.primary else scheme.secondaryContainer)
                        .padding(horizontal = 10.dp, vertical = 2.dp),
                ) {
                    Text(
                        items.size.toString(),
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = if (anyActionable) scheme.onPrimary else scheme.onSecondaryContainer,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            items.forEachIndexed { idx, item ->
                if (idx > 0) {
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 10.dp),
                        color = (if (anyActionable) scheme.onSecondaryContainer else scheme.outlineVariant).copy(alpha = 0.24f),
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(item.title, style = MaterialTheme.typography.bodyLarge)
                        item.detail?.let { detail ->
                            Spacer(Modifier.height(4.dp))
                            Text(
                                detail,
                                style = if (item.monoDetail) {
                                    MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace)
                                } else {
                                    MaterialTheme.typography.bodyMedium
                                },
                                color = (if (anyActionable) scheme.onSecondaryContainer else scheme.onSurfaceVariant).copy(alpha = 0.85f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    item.actionLabel?.let { label ->
                        Spacer(Modifier.width(12.dp))
                        Button(
                            onClick = { onAction(item) },
                            shape = PillShape,
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp),
                        ) {
                            Text(label)
                        }
                    }
                }
            }
        }
    }
}

// ---- Sync status ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SyncCard(
    sync: SyncUi,
    nowMs: Long,
    onSyncNow: () -> Unit,
    onBluetoothSync: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val hasError = sync.errorSummary != null
    Surface(
        color = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        shape = TileShape,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(44.dp)
                        .background(
                            if (hasError) scheme.errorContainer else scheme.secondaryContainer,
                            CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painterResource(R.drawable.pl_sync),
                        contentDescription = null,
                        tint = if (hasError) scheme.onErrorContainer else scheme.onSecondaryContainer,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        when {
                            sync.syncing -> "Syncing with woodear…"
                            hasError -> "Sync paused"
                            sync.lastOkAt > 0L -> "Synced ${formatRelativeTime(nowMs, sync.lastOkAt)}"
                            else -> "Ready to sync"
                        },
                        style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                        modifier = Modifier.semantics { heading() },
                    )
                    val subtitle = when {
                        sync.errorSummary != null -> sync.errorSummary
                        sync.pendingChanges > 0 ->
                            "${sync.pendingChanges} local ${if (sync.pendingChanges == 1) "change" else "changes"} waiting to upload"
                        sync.lastOkAt > 0L -> "Encrypted backup with woodear is up to date."
                        else -> "Syncs automatically with woodear when online."
                    }
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        color = if (hasError) scheme.error else scheme.onSurfaceVariant,
                    )
                }
            }

            if (sync.btSyncing || sync.lastBtAt > 0L) {
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painterResource(R.drawable.pl_bluetooth),
                        contentDescription = null,
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when {
                            sync.btSyncing -> "Listening for other phone over Bluetooth…"
                            sync.lastBtSummary != null ->
                                "Phone sync ${formatRelativeTime(nowMs, sync.lastBtAt)} · ${sync.lastBtSummary}"
                            else -> "Phone sync ${formatRelativeTime(nowMs, sync.lastBtAt)}"
                        },
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = scheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = onSyncNow,
                    enabled = !sync.syncing,
                    modifier = Modifier.heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                ) {
                    Icon(painterResource(R.drawable.pl_sync), contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (sync.syncing) "Syncing…" else "Sync now")
                }
                OutlinedButton(
                    onClick = onBluetoothSync,
                    enabled = !sync.btSyncing,
                    modifier = Modifier.heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                ) {
                    Icon(painterResource(R.drawable.pl_bluetooth), contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (sync.btSyncing) "Bluetooth active…" else "Other phone")
                }
            }
        }
    }
}

// ---- Quick access (Apps with access, AI & Models, Remote agent access, Feedback, Trash) ----

@Composable
private fun QuickAccessCard(
    state: HomeState,
    nowMs: Long,
    onOpenAccess: () -> Unit,
    onOpenAiModels: () -> Unit,
    onOpenFeedback: () -> Unit,
    onOpenRemoteDoor: () -> Unit,
    onOpenTrash: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val doorOpen = state.door.doorOpen
    val cutOff = doorOpen && DoorLabels.isReconnecting(state.door.tunnelStatus)
    val doorSummary = DoorLabels.homeEntry(state.door, nowMs).removePrefix("${DoorLabels.TITLE} · ")
    val accessSubtitle = when {
        state.accessRequestCount > 0 ->
            "${state.accessRequestCount} ${if (state.accessRequestCount == 1) "request" else "requests"} waiting"
        state.accessAppCount != null ->
            "${state.accessAppCount} ${if (state.accessAppCount == 1) "app" else "apps"} configured"
        else -> "Permissions and local access log"
    }

    Surface(
        color = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        shape = TileShape,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            NavRow(
                icon = R.drawable.pl_lock,
                title = "Apps with access",
                subtitle = accessSubtitle,
                highlightSubtitle = state.accessRequestCount > 0,
                badge = if (state.accessRequestCount > 0) state.accessRequestCount.toString() else null,
                onClick = onOpenAccess,
            )
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = scheme.outlineVariant.copy(alpha = 0.5f),
            )
            NavRow(
                icon = R.drawable.pl_ai,
                title = "AI & Models",
                subtitle = "On-device and cloud models for your apps",
                onClick = onOpenAiModels,
            )
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = scheme.outlineVariant.copy(alpha = 0.5f),
            )
            NavRow(
                icon = R.drawable.pl_door_shield,
                title = DoorLabels.TITLE,
                subtitle = doorSummary,
                iconTint = if (cutOff) scheme.error else if (doorOpen) scheme.primary else scheme.onSurfaceVariant,
                highlightSubtitle = doorOpen,
                badge = if (doorOpen) "ON" else null,
                onClick = onOpenRemoteDoor,
            )
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = scheme.outlineVariant.copy(alpha = 0.5f),
            )
            NavRow(
                icon = R.drawable.pl_feedback,
                title = "Feedback",
                subtitle = "Shake any Layer app or write a note",
                onClick = onOpenFeedback,
            )
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = scheme.outlineVariant.copy(alpha = 0.5f),
            )
            NavRow(
                icon = R.drawable.pl_trash,
                title = "Trash",
                subtitle = "Deleted items kept for 30 days",
                onClick = onOpenTrash,
            )
        }
    }
}

@Composable
private fun NavRow(
    @DrawableRes icon: Int,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    highlightSubtitle: Boolean = false,
    badge: String? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(24.dp),
        )
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = if (highlightSubtitle) scheme.primary else scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (badge != null) {
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    .clip(PillShape)
                    .background(scheme.primaryContainer)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    badge,
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = scheme.onPrimaryContainer,
                )
            }
        }
        Spacer(Modifier.width(4.dp))
        Icon(
            painterResource(R.drawable.pl_chevron_right),
            contentDescription = null,
            tint = scheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

// ---- Your devices ----

@Composable
private fun DevicesCard(devices: List<DeviceUi>, rosterVersion: Int, deviceName: String) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        color = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        shape = TileShape,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("Your devices", Modifier.weight(1f))
                if (rosterVersion > 0) {
                    Text(
                        "Roster v$rosterVersion",
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            if (devices.isEmpty()) {
                Text(
                    if (deviceName.isNotBlank()) deviceName else "No device roster loaded yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
            } else {
                devices.forEachIndexed { idx, d ->
                    if (idx > 0) Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Icon(
                            painterResource(R.drawable.pl_devices),
                            contentDescription = null,
                            tint = if (d.isMe) scheme.primary else scheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            d.name,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (d.isMe) FontWeight.Medium else FontWeight.Normal,
                            modifier = Modifier.weight(1f),
                        )
                        if (d.isMe) {
                            Box(
                                Modifier
                                    .clip(PillShape)
                                    .background(scheme.secondaryContainer)
                                    .padding(horizontal = 10.dp, vertical = 3.dp),
                            ) {
                                Text(
                                    "This phone",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSecondaryContainer,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---- Diagnostics / Test records ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiagnosticsCard(
    state: HomeState,
    nowMs: Long,
    onWriteTestRecord: () -> Unit,
    onCopyDetails: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    Surface(
        color = scheme.surfaceContainerLow,
        contentColor = scheme.onSurface,
        shape = TileShape,
        modifier = Modifier.fillMaxWidth().animateContentSize(tween(180)),
    ) {
        Column {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Diagnostics & test records", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        if (state.deviceId.isNotBlank()) "Device ${state.deviceId.take(12)}…" else "Device details and ping records",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    if (expanded) "Hide" else "Show",
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.primary,
                )
            }
            if (expanded) {
                HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))
                Column(Modifier.padding(16.dp)) {
                    if (state.deviceId.isNotBlank()) {
                        Text("Device ID", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                        SelectionContainer {
                            Text(state.deviceId, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                    if (state.sync.rejectedSegments > 0) {
                        Text(
                            "Rejected segments: ${state.sync.rejectedSegments}",
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = scheme.error,
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    if (state.sync.lastSyncRaw.isNotBlank()) {
                        Text("Last sync output", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                        Text(
                            state.sync.lastSyncRaw.take(180),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = scheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(10.dp))
                    }

                    Text("Test records (test.ping)", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    if (state.testRecords.isEmpty()) {
                        Text("None yet.", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    } else {
                        for (rec in state.testRecords) {
                            Text(
                                "${rec.id}  ·  ${formatRelativeTime(nowMs, rec.atMs)}  ·  ${rec.model}",
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = onWriteTestRecord, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("Write test record")
                        }
                        OutlinedButton(onClick = onCopyDetails, modifier = Modifier.heightIn(min = 48.dp)) {
                            Icon(painterResource(R.drawable.pl_copy), contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Copy details")
                        }
                    }
                }
            }
        }
    }
}

private fun buildDiagnosticsText(state: HomeState, nowMs: Long): String = buildString {
    appendLine("Device: ${state.deviceName} (${state.deviceId})")
    appendLine("Roster: v${state.rosterVersion} (${state.devices.size} devices)")
    appendLine("Pending changes: ${state.sync.pendingChanges}, rejected: ${state.sync.rejectedSegments}")
    appendLine("Last sync ok: ${formatRelativeTime(nowMs, state.sync.lastOkAt)}")
    if (state.sync.lastSyncRaw.isNotBlank()) appendLine("Last sync raw: ${state.sync.lastSyncRaw}")
}

// ---- Setup states & Join confirmation ----

@Composable
private fun CreateDeviceCard(defaultName: String, onCreateDevice: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf(defaultName) }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = TileShape, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.pl_key), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
                Text("Create device key", style = MaterialTheme.typography.titleLarge)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "This phone's key is generated here and never leaves the phone. The Android Keystore protects it at rest.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Device name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = { onCreateDevice(name.trim().ifEmpty { defaultName }) },
                shape = PillShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) {
                Text("Create device key")
            }
        }
    }
}

@Composable
private fun JoinSetupCard(
    deviceId: String,
    addCommand: String,
    onCopyCommand: () -> Unit,
    onSubmitJoinLink: (String) -> Unit,
) {
    var link by rememberSaveable { mutableStateOf("") }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = TileShape, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            SectionTitle("Step 1 · Add this phone on woodear")
            Spacer(Modifier.height(8.dp))
            Text(
                "Device $deviceId. Run this on woodear so it recognizes this phone:",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                shape = TileShape,
                modifier = Modifier.fillMaxWidth(),
            ) {
                SelectionContainer {
                    Text(
                        addCommand,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            FilledTonalButton(onClick = onCopyCommand, modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(painterResource(R.drawable.pl_copy), contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Copy command")
            }

            Spacer(Modifier.height(20.dp))
            SectionTitle("Step 2 · Join with invite link")
            Spacer(Modifier.height(8.dp))
            Text(
                "Open the link from `layer invite` on woodear, or paste it below:",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = link,
                onValueChange = { link = it },
                label = { Text("Join link") },
                placeholder = { Text("layer://join?pinned=…&peers=…") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (link.isNotBlank()) onSubmitJoinLink(link) }),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { onSubmitJoinLink(link) },
                enabled = link.isNotBlank(),
                shape = PillShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) {
                Text("Join")
            }
        }
    }
}

@Composable
private fun AwaitingApprovalCard(
    deviceId: String,
    addCommand: String,
    errorSummary: String?,
    syncing: Boolean,
    onCopyCommand: () -> Unit,
    onCheckAgain: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = TileShape, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("Waiting for woodear to add this phone", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(8.dp))
            Text(
                errorSummary ?: "Run the command below on woodear (device $deviceId), then tap Check again.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = TileShape, modifier = Modifier.fillMaxWidth()) {
                SelectionContainer {
                    Text(
                        addCommand,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = onCopyCommand, modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(painterResource(R.drawable.pl_copy), contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Copy command")
                }
                Button(onClick = onCheckAgain, enabled = !syncing, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (syncing) "Checking…" else "Check again")
                }
            }
        }
    }
}

@Composable
private fun BrokenStateCard(summary: String, detail: String?, onCopyText: (String, String) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = TileShape, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("Layer couldn't start", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onErrorContainer)
            Spacer(Modifier.height(8.dp))
            Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
            if (detail != null) {
                Spacer(Modifier.height(12.dp))
                TextButton(
                    onClick = { onCopyText("Layer error", detail) },
                    modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer),
                ) {
                    Text("Copy error details")
                }
            }
        }
    }
}

@Composable
private fun JoinConfirmDialog(
    request: JoinRequest,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (request.replacingExisting) "Replace this phone's Layer connection?" else "Join Layer?")
        },
        text = {
            Column {
                Text(
                    if (request.replacingExisting) {
                        "This phone is already connected to Layer. Joining this link will switch its peer and pinned key."
                    } else {
                        "Connect this phone to the Layer peer below:"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    "Peer: ${request.peerHosts.joinToString(", ")}",
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                )
                Text(
                    "Pinned key: ${request.pinned.take(16)}…",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = scheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.heightIn(min = 48.dp),
                colors = if (request.replacingExisting) {
                    ButtonDefaults.textButtonColors(contentColor = scheme.error)
                } else {
                    ButtonDefaults.textButtonColors()
                },
            ) {
                Text(if (request.replacingExisting) "Replace" else "Join")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Cancel")
            }
        },
    )
}
