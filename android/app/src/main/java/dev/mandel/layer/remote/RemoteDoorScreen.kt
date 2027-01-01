package dev.mandel.layer.remote

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.R
import dev.mandel.layer.ui.BusyLine
import dev.mandel.layer.ui.LayerTopBar
import dev.mandel.layer.ui.PillShape
import dev.mandel.layer.ui.SectionTitle
import dev.mandel.layer.ui.TileShape
import dev.mandel.layer.ui.TwoPaneMin
import dev.mandel.layer.ui.screenGutter

/**
 * "Remote agent access": whether agents on woodear may use this phone, for how
 * long, and the helper that makes it possible. Stateless: everything drawn
 * comes from [state], [nowMs] and [refreshing]; every tap goes to a callback.
 */
@Composable
fun RemoteDoorScreen(
    state: DoorSnapshot,
    nowMs: Long,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onTurnOn: () -> Unit,
    onTurnOff: () -> Unit,
    onSelectDuration: (DoorDuration) -> Unit,
    onPair: () -> Unit,
    onEnterCode: () -> Unit,
    onStartHelper: () -> Unit,
    onStartHelperWithPort: () -> Unit = onStartHelper,
    onStopHelper: () -> Unit,
    onOpenWirelessDebugging: () -> Unit,
    onOpenLayer: () -> Unit,
    onRetryTunnel: () -> Unit = {},
    onOpenTailscale: () -> Unit = {},
    onRequestLocalNetwork: () -> Unit = {},
    onToggleAutoStart: (Boolean) -> Unit = {},
    onCopyDiagnostics: () -> Unit = {},
    onDismissNotice: () -> Unit,
    modifier: Modifier = Modifier,
    refreshing: Boolean = false,
) {
    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
        ) {
            val gutter = screenGutter(maxWidth)
            val twoPane = maxWidth >= TwoPaneMin
            val maxContentWidth = if (twoPane) 960.dp else 560.dp + gutter * 2
            val bannerMaxHeight = (maxHeight * 0.36f).coerceAtLeast(120.dp)

            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                LayerTopBar(
                    title = DoorLabels.TITLE,
                    gutter = gutter,
                    leadingIcon = R.drawable.pl_door_back,
                    leadingDescription = "Back",
                    onLeadingClick = onBack,
                    trailing = {
                        IconButton(onClick = onRefresh, enabled = !refreshing, modifier = Modifier.size(48.dp)) {
                            Icon(painterResource(R.drawable.pl_door_refresh), contentDescription = "Refresh helper status")
                        }
                    },
                )
                BusyLine(
                    refreshing || state.helperStatus is HelperStatus.Starting ||
                        state.helperStatus is HelperStatus.Checking ||
                        DoorStateMachine.isProgressNotice(state.statusNotice),
                )
                // Always pinned right below the TopAppBar so split-screen pairing feedback is never scrolled away.
                PinnedNoticeBanner(
                    state = state,
                    gutter = gutter,
                    maxContentWidth = maxContentWidth,
                    maxHeight = bannerMaxHeight,
                    onEnterCode = onEnterCode,
                    onStartHelperWithPort = onStartHelperWithPort,
                    onOpenWirelessDebugging = onOpenWirelessDebugging,
                    onRequestLocalNetwork = onRequestLocalNetwork,
                    onCopyDiagnostics = onCopyDiagnostics,
                    onDismiss = onDismissNotice,
                )
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val hero: @Composable () -> Unit = {
                        HeroCard(
                            state, nowMs, onTurnOn, onTurnOff, onSelectDuration,
                            onPair, onStartHelper, onOpenLayer, onRetryTunnel, onOpenTailscale,
                            onToggleAutoStart,
                        )
                    }
                    val details: @Composable () -> Unit = {
                        HelperCard(state, onPair, onEnterCode, onStartHelperWithPort, onStopHelper, onToggleAutoStart)
                        Spacer(Modifier.height(24.dp))
                        ActivitySection(state, nowMs)
                        Spacer(Modifier.height(24.dp))
                        SecuritySection()
                    }
                    if (twoPane) {
                        Row(
                            Modifier.widthIn(max = 960.dp).fillMaxWidth().padding(horizontal = gutter, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Column(Modifier.weight(1f)) { hero() }
                            Column(Modifier.weight(1f)) { details() }
                        }
                    } else {
                        Column(Modifier.widthIn(max = 560.dp + gutter * 2).fillMaxWidth().padding(horizontal = gutter, vertical = 8.dp)) {
                            hero()
                            Spacer(Modifier.height(16.dp))
                            details()
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
                }
            }
        }
    }
}

// ---- pinned notice ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PinnedNoticeBanner(
    state: DoorSnapshot,
    gutter: Dp,
    maxContentWidth: Dp,
    maxHeight: Dp,
    onEnterCode: () -> Unit,
    onStartHelperWithPort: () -> Unit,
    onOpenWirelessDebugging: () -> Unit,
    onRequestLocalNetwork: () -> Unit,
    onCopyDiagnostics: () -> Unit,
    onDismiss: () -> Unit,
) {
    val error = (state.helperStatus as? HelperStatus.Error)?.message
    val autoClosedNotice = if (state.autoClosed) DoorLabels.AUTO_CLOSED_BANNER else null
    val text = error ?: state.statusNotice ?: autoClosedNotice
    val scheme = MaterialTheme.colorScheme
    val isError = error != null || (state.statusNotice != null && looksLikeFailure(state.statusNotice))
    val inProgress = error == null && DoorStateMachine.isProgressNotice(text)
    val bgColor = if (isError) scheme.errorContainer else scheme.secondaryContainer
    val onColor = if (isError) scheme.onErrorContainer else scheme.onSecondaryContainer

    Column(
        Modifier
            .widthIn(max = maxContentWidth)
            .fillMaxWidth()
            .animateContentSize(tween(180)),
    ) {
        if (text != null) {
            Column(
                Modifier
                    .padding(start = gutter, end = gutter, top = 8.dp, bottom = 4.dp)
                    .fillMaxWidth()
                    .heightIn(max = maxHeight)
                    .clip(TileShape)
                    .background(bgColor)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = if (inProgress) 12.dp else 4.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            ) {
                Text(text, style = MaterialTheme.typography.bodyMedium, color = onColor)
                if (!inProgress) {
                    val colors = ButtonDefaults.textButtonColors(contentColor = onColor)
                    val pad = PaddingValues(horizontal = 12.dp)
                    FlowRow(
                        Modifier.align(Alignment.End),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (state.localNetworkPermissionMissing && isError) {
                            TextButton(onRequestLocalNetwork, Modifier.heightIn(min = 48.dp), colors = colors, contentPadding = pad) {
                                Text("Allow Local network")
                            }
                        }
                        if (error != null) {
                            TextButton(onStartHelperWithPort, Modifier.heightIn(min = 48.dp), colors = colors, contentPadding = pad) {
                                Text("Enter port")
                            }
                            TextButton(onOpenWirelessDebugging, Modifier.heightIn(min = 48.dp), colors = colors, contentPadding = pad) {
                                Text("Wireless debugging")
                            }
                            TextButton(onCopyDiagnostics, Modifier.heightIn(min = 48.dp), colors = colors, contentPadding = pad) {
                                Text("Copy diagnostics")
                            }
                            TextButton(onDismiss, Modifier.heightIn(min = 48.dp), colors = colors, contentPadding = pad) {
                                Text("Dismiss")
                            }
                        } else {
                            if (state.layerJoined && !state.paired) {
                                TextButton(onEnterCode, Modifier.heightIn(min = 48.dp), colors = colors, contentPadding = pad) {
                                    Text("Enter code & port")
                                }
                            }
                            TextButton(onDismiss, Modifier.heightIn(min = 48.dp), colors = colors, contentPadding = pad) {
                                Text("Dismiss")
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun looksLikeFailure(notice: String): Boolean {
    val lower = notice.lowercase()
    return lower.contains("failed") ||
        lower.contains("could not") ||
        lower.contains("wrong pairing") ||
        lower.contains("no pairing dialog") ||
        lower.contains("permission") ||
        lower.contains("error")
}

// ---- hero ----

@Composable
private fun HeroCard(
    state: DoorSnapshot,
    nowMs: Long,
    onTurnOn: () -> Unit,
    onTurnOff: () -> Unit,
    onSelectDuration: (DoorDuration) -> Unit,
    onPair: () -> Unit,
    onStartHelper: () -> Unit,
    onOpenLayer: () -> Unit,
    onRetryTunnel: () -> Unit,
    onOpenTailscale: () -> Unit,
    onToggleAutoStart: (Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val on = state.doorOpen
    Surface(
        color = if (on) scheme.primaryContainer else scheme.surfaceContainerHigh,
        contentColor = if (on) scheme.onPrimaryContainer else scheme.onSurface,
        shape = TileShape,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            if (on) OnStatus(state, nowMs, onRetryTunnel, onOpenTailscale) else OffStatus(state, nowMs)

            val canChooseTime = state.layerJoined && (on || state.helperReady || state.helperStatus is HelperStatus.Checking)
            if (canChooseTime) {
                Spacer(Modifier.height(20.dp))
                DurationPicker(state.duration, on, onSelectDuration)
            }
            Spacer(Modifier.height(16.dp))

            when {
                on -> HeroButton("Turn off access", R.drawable.pl_door_stop, onTurnOff)
                !state.layerJoined -> HeroButton("Set up Layer", null, onOpenLayer)
                else -> when (state.helperStatus) {
                    is HelperStatus.Running -> HeroButton("Turn on access", R.drawable.pl_door_shield, onTurnOn)
                    HelperStatus.Checking -> HeroButton("Turn on access", R.drawable.pl_door_shield, onTurnOn, enabled = false)
                    HelperStatus.Starting -> HeroButton("Starting helper…", null, onStartHelper, enabled = false)
                    HelperStatus.NotPaired -> HeroButton("Pair with Wireless debugging", R.drawable.pl_door_wireless, onPair)
                    HelperStatus.Stopped -> if (state.waitingForWifi) {
                        if (state.autoStartHelper) {
                            HeroButton("Waiting for Wi-Fi (auto-start on)", R.drawable.pl_door_wireless, onStartHelper, enabled = false)
                        } else {
                            HeroButton("Auto-start helper on Wi-Fi", R.drawable.pl_door_wireless, { onToggleAutoStart(true) })
                        }
                    } else {
                        HeroButton("Start helper", R.drawable.pl_door_terminal, onStartHelper)
                    }
                    is HelperStatus.Error -> HeroButton("Try starting helper again", R.drawable.pl_door_refresh, onStartHelper)
                }
            }
        }
    }
}

@Composable
private fun HeroHeader(
    @DrawableRes icon: Int,
    disc: Color,
    onDisc: Color,
    title: String,
    subtitle: String,
    subtitleColor: Color,
    liveSubtitle: Boolean = true,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(48.dp).background(disc, CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), contentDescription = null, tint = onDisc, modifier = Modifier.size(24.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = subtitleColor,
                modifier = if (liveSubtitle) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
            )
        }
    }
}

@Composable
private fun OffStatus(state: DoorSnapshot, nowMs: Long) {
    val scheme = MaterialTheme.colorScheme
    val (subtitle, body) = when {
        !state.layerJoined -> "Layer isn't set up" to
            "Remote access uses this phone's Layer key, so the phone has to join Layer first."
        else -> when (state.helperStatus) {
            is HelperStatus.Running -> "Ready to turn on" to
                "Agents can't reach this phone. No ports are open."
            HelperStatus.Checking -> "Checking the helper…" to
                "Agents can't reach this phone. No ports are open."
            HelperStatus.Starting -> "Starting the helper…" to
                "This takes a few seconds. Leave Wireless debugging on until it finishes."
            HelperStatus.NotPaired -> "One-time setup needed" to
                "Agents run commands through a small helper on this phone. Pair it once using Android's Wireless debugging."
            HelperStatus.Stopped -> when {
                state.waitingForWifi -> "Waiting for Wi-Fi" to (
                    "You're on mobile data. Android needs a brief Wi-Fi connection to start the shell helper, even when Wireless debugging is switched on." +
                        if (state.autoStartHelper) " Layer will start it automatically as soon as Wi-Fi connects." else ""
                    )
                state.autoClosed -> DoorLabels.turnedOffAgo(nowMs, state.lastClosedAtMs) to
                    "Connect to Wi-Fi and turn on Wireless debugging to start the helper again."
                else -> "The helper isn't running" to
                    "To start it, connect to Wi-Fi and turn on Wireless debugging. Layer starts it automatically on trusted Wi-Fi."
            }
            is HelperStatus.Error -> "The helper didn't start" to
                "Check that the phone is on Wi-Fi and Wireless debugging is on, then try again."
        }
    }
    HeroHeader(
        icon = R.drawable.pl_door_shield,
        disc = scheme.surfaceContainerHighest,
        onDisc = scheme.onSurfaceVariant,
        title = "Access is off",
        subtitle = subtitle,
        subtitleColor = scheme.onSurfaceVariant,
        liveSubtitle = !state.autoClosed,
    )
    Spacer(Modifier.height(12.dp))
    Text(body, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OnStatus(
    state: DoorSnapshot,
    nowMs: Long,
    onRetryTunnel: () -> Unit,
    onOpenTailscale: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    HeroHeader(
        R.drawable.pl_door_shield, scheme.primary, scheme.onPrimary,
        "Access is on", DoorLabels.connection(state.tunnelStatus), scheme.onPrimaryContainer,
    )
    val hint = DoorLabels.tunnelHint(state.tunnelStatus, state.vpnActive)
    if (hint != null) {
        Spacer(Modifier.height(12.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(TileShape)
                .background(scheme.surfaceContainerHigh)
                .padding(start = 12.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
        ) {
            Text(hint.message, style = MaterialTheme.typography.bodySmall, color = scheme.onSurface)
            val btnColors = ButtonDefaults.textButtonColors(contentColor = scheme.primary)
            val pad = PaddingValues(horizontal = 12.dp)
            FlowRow(
                Modifier.align(Alignment.End),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (hint.showOpenTailscale) {
                    TextButton(onOpenTailscale, Modifier.heightIn(min = 48.dp), colors = btnColors, contentPadding = pad) {
                        Text("Open Tailscale")
                    }
                }
                TextButton(onRetryTunnel, Modifier.heightIn(min = 48.dp), colors = btnColors, contentPadding = pad) {
                    Text("Retry now")
                }
            }
        }
    }
    Spacer(Modifier.height(16.dp))
    val remaining = state.remainingMs(nowMs)
    if (remaining == null) {
        Text("Until you turn it off", style = MaterialTheme.typography.headlineMedium)
    } else {
        val spoken = DoorStateMachine.formatRemaining(remaining)
        Row(Modifier.semantics(mergeDescendants = true) { contentDescription = spoken }) {
            Text(
                DoorStateMachine.formatTimerDigits(remaining),
                style = MaterialTheme.typography.displayMedium.copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.alignByBaseline(),
            )
            Spacer(Modifier.width(8.dp))
            Text("left", style = MaterialTheme.typography.titleMedium, modifier = Modifier.alignByBaseline())
        }
    }
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.pl_door_terminal), contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            when {
                state.activeCommands == 1 -> "1 command running"
                state.activeCommands > 1 -> "${state.activeCommands} commands running"
                else -> "No commands running"
            },
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            fontWeight = if (state.activeCommands > 0) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

@Composable
private fun HeroButton(label: String, @DrawableRes icon: Int?, onClick: () -> Unit, enabled: Boolean = true) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = PillShape,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
    ) {
        if (icon != null) {
            Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun DurationPicker(selected: DoorDuration, on: Boolean, onSelect: (DoorDuration) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.pl_door_clock), contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            when {
                selected == DoorDuration.MANUAL -> "Stays on until you turn it off"
                on -> "New time limit, starting now"
                else -> "Turns off by itself after"
            },
            style = MaterialTheme.typography.labelLarge,
        )
    }
    Spacer(Modifier.height(4.dp))
    // A 42 dp track drawn inside 48 dp targets.
    Box(Modifier.fillMaxWidth().height(48.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxWidth().height(42.dp).background(scheme.surface, PillShape))
        Row(Modifier.fillMaxSize().padding(horizontal = 3.dp).selectableGroup()) {
            for (d in DoorDuration.entries) {
                val sel = d == selected
                Box(
                    Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(PillShape)
                        .selectable(selected = sel, role = Role.RadioButton, onClick = { onSelect(d) })
                        .semantics { contentDescription = spokenDuration(d) },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(36.dp)
                            .background(if (sel) scheme.secondaryContainer else Color.Transparent, PillShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            d.label,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (sel) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

private fun spokenDuration(d: DoorDuration) = when (d) {
    DoorDuration.MIN_30 -> "30 minutes"
    DoorDuration.HOUR_1 -> "1 hour"
    DoorDuration.HOUR_4 -> "4 hours"
    DoorDuration.MANUAL -> "Manual, until you turn it off"
}

// ---- helper ----

@Composable
private fun HelperCard(
    state: DoorSnapshot,
    onPair: () -> Unit,
    onEnterCode: () -> Unit,
    onStartHelperWithPort: () -> Unit,
    onStopHelper: () -> Unit,
    onToggleAutoStart: (Boolean) -> Unit,
) {
    val h = state.helperStatus
    val running = h as? HelperStatus.Running
    val paired = state.paired || running != null
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = TileShape, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp)) {
            SectionTitle("Helper on this phone")
            Spacer(Modifier.height(12.dp))

            SetupStep(
                icon = R.drawable.pl_door_wireless,
                done = paired,
                title = if (paired) "Paired" else "Not paired",
                body = if (paired) "Done once. It lasts across restarts."
                else "Do this once. In Wireless debugging, tap Pair device with pairing code, then reply in Layer's notification or enter code & port here.",
            ) {
                if (!paired) {
                    FilledTonalButton(onPair, Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 16.dp)) {
                        Text("Pair with Wireless debugging")
                    }
                    TextButton(onEnterCode, Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
                        Text("Enter code here")
                    }
                } else if (h is HelperStatus.Stopped || h is HelperStatus.Error) {
                    // Android can forget a pairing, and a failed attempt can look like one.
                    TextButton(onPair, Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
                        Text("Pair again")
                    }
                    TextButton(onEnterCode, Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
                        Text("Enter code here")
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            SetupStep(
                icon = R.drawable.pl_door_terminal,
                done = running != null,
                title = when (h) {
                    is HelperStatus.Running -> "Running on 127.0.0.1:${h.port}"
                    HelperStatus.Starting -> "Starting…"
                    HelperStatus.Checking -> "Checking…"
                    HelperStatus.NotPaired -> "Not started"
                    HelperStatus.Stopped, is HelperStatus.Error -> "Stopped"
                },
                body = when (h) {
                    is HelperStatus.Running ->
                        "Keep USB debugging on in Developer options so the helper stays alive off Wi-Fi. Wireless debugging can be off."
                    HelperStatus.NotPaired -> "Pair first. Then it's one tap after each restart."
                    HelperStatus.Starting, HelperStatus.Checking -> null
                    HelperStatus.Stopped, is HelperStatus.Error -> if (state.autoClosed) {
                        "Use Start helper above, or enter the Wireless debugging port here."
                    } else {
                        "Keep USB debugging on in Developer options so the helper stays alive off Wi-Fi."
                    }
                },
            ) {
                when (h) {
                    is HelperStatus.Running ->
                        TextButton(onStopHelper, Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
                            Text("Stop helper")
                        }
                    HelperStatus.Stopped, is HelperStatus.Error -> {
                        TextButton(onStartHelperWithPort, Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
                            Text("Enter port")
                        }
                    }
                    else -> Unit
                }
            }
            if (paired) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Auto-start on Wi-Fi", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "Silently prepares the local helper when this phone joins trusted Wi-Fi (never opens remote access on its own).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = state.autoStartHelper,
                        onCheckedChange = onToggleAutoStart,
                    )
                }
            }
        }
    }
}

/** A setup step: its state, what it means, and the one or two things to do about it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SetupStep(
    @DrawableRes icon: Int,
    done: Boolean,
    title: String,
    body: String?,
    actions: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row {
        Icon(
            painterResource(if (done) R.drawable.pl_door_check else icon),
            contentDescription = null,
            tint = if (done) scheme.primary else scheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"))
            if (body != null) {
                Text(body, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            }
            FlowRow(
                Modifier.padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) { actions() }
        }
    }
}

// ---- activity and security ----

@Composable
private fun ActivitySection(state: DoorSnapshot, nowMs: Long) {
    Column(Modifier.padding(horizontal = 16.dp)) {
        SectionTitle("Last command")
        Spacer(Modifier.height(8.dp))
        val last = state.lastCommand
        InfoRow(
            R.drawable.pl_door_terminal,
            if (last == null) "No commands since Layer started." else "${last.summary} · ${DoorLabels.ago(nowMs, last.atMs)}",
        )
    }
}

@Composable
private fun SecuritySection() {
    Column(Modifier.padding(horizontal = 16.dp)) {
        SectionTitle("How it stays safe")
        Spacer(Modifier.height(8.dp))
        InfoRow(R.drawable.pl_door_shield, "No open ports. The phone connects out to woodear; nothing can connect in.")
        Spacer(Modifier.height(12.dp))
        InfoRow(R.drawable.pl_door_check, "Every connection is signed with this phone's Layer key.")
        Spacer(Modifier.height(12.dp))
        InfoRow(R.drawable.pl_door_clock, "Access closes when the timer ends. Choose Manual to keep it on until you turn it off.")
    }
}

@Composable
private fun InfoRow(@DrawableRes icon: Int, text: String) {
    Row {
        Icon(
            painterResource(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
    }
}

// ---- dialogs (shown by RemoteDoorActivity) ----

/**
 * Pairing dialog with 6-digit code and optional (or required, when Local network access is off) port.
 * Adapts to split-screen short heights (< 480 dp) by placing Code and Port side by side.
 */
@Composable
fun PairingCodeDialog(
    onPair: (code: String, portOverride: Int?) -> Unit,
    onOpenWirelessDebugging: () -> Unit,
    onDismiss: () -> Unit,
    portRequired: Boolean = false,
) {
    var code by rememberSaveable { mutableStateOf("") }
    var portInput by rememberSaveable { mutableStateOf("") }
    val focusManager = LocalFocusManager.current
    val compactHeight = LocalConfiguration.current.screenHeightDp < 480

    val parsedPort = runCatching { HelperBootstrap.parseOptionalPort(portInput) }
    val portError = portInput.isNotBlank() && parsedPort.isFailure
    val resolvedPort = parsedPort.getOrNull()
    val valid = code.length == 6 && !portError && (!portRequired || resolvedPort != null)

    fun submit() {
        if (valid) onPair(code, resolvedPort)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Enter pairing code") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    if (compactHeight) {
                        "Keep Android's pairing dialog open in the other pane."
                    } else {
                        "Keep Settings and Layer side by side in split screen so Android keeps the pairing dialog open. Enter the 6-digit code — and optionally the port after the colon to skip auto-discovery."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!compactHeight) {
                    TextButton(
                        onOpenWirelessDebugging,
                        Modifier.heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 0.dp),
                    ) { Text("Open Wireless debugging") }
                } else {
                    Spacer(Modifier.height(10.dp))
                }

                val codeField: @Composable (Modifier) -> Unit = { mod ->
                    OutlinedTextField(
                        value = code,
                        onValueChange = { v -> code = v.filter { it in '0'..'9' }.take(6) },
                        label = { Text("6-digit code") },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                        keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Next) }),
                        modifier = mod,
                    )
                }

                val portField: @Composable (Modifier) -> Unit = { mod ->
                    OutlinedTextField(
                        value = portInput,
                        onValueChange = { v ->
                            val clean = if (v.contains(':')) v.substringAfterLast(':') else v
                            portInput = clean.filter { it in '0'..'9' }.take(5)
                        },
                        label = {
                            Text(
                                text = when {
                                    compactHeight || portRequired -> "Port"
                                    else -> "Port (optional)"
                                },
                                maxLines = 1,
                                softWrap = false,
                            )
                        },
                        placeholder = { Text("e.g. 36949") },
                        supportingText = if (!compactHeight) {
                            {
                                Text(
                                    when {
                                        portError -> "Enter a port between 1 and 65535."
                                        portRequired -> "Required while Local network access is off. Shown after : in the pairing dialog."
                                        else -> "Shown after : in IP address & Port. Leave blank to auto-detect."
                                    },
                                )
                            }
                        } else null,
                        isError = portError,
                        singleLine = true,
                        textStyle = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        modifier = mod,
                    )
                }

                if (compactHeight) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        codeField(Modifier.weight(3f))
                        portField(Modifier.weight(2f))
                    }
                    if (portError) {
                        Spacer(Modifier.height(4.dp))
                        Text("Enter a port between 1 and 65535.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    } else {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (portRequired) "Port is the number after : in the pairing dialog."
                            else "Port is after : in IP address & Port (optional).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    codeField(Modifier.fillMaxWidth())
                    Spacer(Modifier.height(10.dp))
                    portField(Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {
            TextButton({ submit() }, Modifier.heightIn(min = 48.dp), enabled = valid) { Text("Pair") }
        },
        dismissButton = { TextButton(onDismiss, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}

/** Manual port entry for starting the helper when mDNS discovery is unavailable or Local network access is off. */
@Composable
fun HelperPortDialog(
    onStart: (port: Int) -> Unit,
    onOpenWirelessDebugging: () -> Unit,
    onDismiss: () -> Unit,
) {
    var portInput by rememberSaveable { mutableStateOf("") }
    val parsed = runCatching { HelperBootstrap.parseOptionalPort(portInput) }
    val port = parsed.getOrNull()
    val error = portInput.isNotBlank() && parsed.isFailure

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Start helper with port") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "Enter the port shown under IP address & Port on the main Wireless debugging screen (not the pairing dialog).",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onOpenWirelessDebugging,
                    Modifier.heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 0.dp),
                ) { Text("Open Wireless debugging") }
                OutlinedTextField(
                    value = portInput,
                    onValueChange = { v ->
                        val clean = if (v.contains(':')) v.substringAfterLast(':') else v
                        portInput = clean.filter { it in '0'..'9' }.take(5)
                    },
                    label = { Text("Wireless debugging port") },
                    placeholder = { Text("e.g. 41235") },
                    isError = error,
                    supportingText = if (error) {
                        { Text("Enter a port between 1 and 65535.") }
                    } else null,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (port != null) onStart(port) }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton({ if (port != null) onStart(port) }, Modifier.heightIn(min = 48.dp), enabled = port != null) {
                Text("Start helper")
            }
        },
        dismissButton = { TextButton(onDismiss, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}

/** Stopping can't be undone away from Wi-Fi, so it asks first. */
@Composable
fun StopHelperDialog(doorOpen: Boolean, onStop: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Stop helper?") },
        text = {
            Text(
                (if (doorOpen) "This also turns off remote access. " else "") +
                    "Starting the helper again needs Wi-Fi and Wireless debugging.",
            )
        },
        confirmButton = { TextButton(onStop, Modifier.heightIn(min = 48.dp)) { Text("Stop helper") } },
        dismissButton = { TextButton(onDismiss, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}
