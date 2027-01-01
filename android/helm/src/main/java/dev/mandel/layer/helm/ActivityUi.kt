package dev.mandel.layer.helm

import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerMotion
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.helm.call.APPROVAL_EXPIRED
import dev.mandel.layer.helm.call.CallState

internal val ActivityKind.icon get() = when (this) {
    ActivityKind.Call -> R.drawable.ic_helm_mic
    ActivityKind.Plan -> R.drawable.ic_helm_checklist
    ActivityKind.Alert, ActivityKind.Watch -> LayerIcons.Visibility
    ActivityKind.Board -> LayerIcons.Board
    ActivityKind.Tasks -> LayerIcons.Play
    ActivityKind.Screen -> LayerIcons.Devices
    ActivityKind.Browser -> LayerIcons.Link
}

/** The dot or wheel of what's going on. What's only there to look back at has its kind's icon instead. */
@Composable
private fun ActivityMark(item: ActivitySegment) {
    if (item.presence != Presence.Idle) PresenceMark(item.presence)
    else Icon(painterResource(item.kind.icon), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** All that's asked and going on in [chat], above its composer. A call's clock ticks in here, not in the thread. */
@Composable
internal fun ChatDock(
    agent: Agent, chat: Chat, idle: Boolean, summary: GroupSummary, selected: DetailDest?, screens: List<Run>, gutter: Dp,
    newest: () -> (() -> Unit)?, onDetail: (ChatDetail?) -> Unit, onAsk: (String) -> Unit,
) {
    var detail by remember { mutableStateOf<ActivityDetail?>(null) }
    val worker = chat.agent != null
    val notices by agent.watches.notices.collectAsState()
    val notice = notices[chat.id]
    val watches by agent.watchViews.collectAsState()
    val watch = watches[chat.id].orEmpty()
    val checklist by remember(agent, chat.id, chat.leaf) { agent.observeChecklist(chat) }.collectAsState(null)
    val previews by agent.linuxPreviews.active.collectAsState()
    val live = previews.filter { it.chatId == chat.id }
    val tasks by agent.linuxTasks.all.collectAsState()
    val mine = tasks.filter { it.chatId == chat.id }
    val calls by agent.calls.allCalls.collectAsState()
    val history = calls.filter { it.chatId == chat.id }
    val latest = history.firstOrNull { it.state != CallState.ENDED } ?: history.firstOrNull()
    val selectedCall = (selected as? ChatDetail.Call)?.callId
    val dockCall = history.dockCall(selectedCall)
    val pending = history.filter { it.state == CallState.AWAITING_OWNER }
    if (!worker && pending.isNotEmpty()) {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            for (row in pending) key(row.id) { CallConsentCard(agent, row, gutter) }
        }
    }
    else if (!worker && latest?.endReason == APPROVAL_EXPIRED && chat.updatedAt <= (latest.endedAt ?: 0)) ExpiredApproval(agent, latest, gutter)
    val queued by agent.queuedAgents.collectAsState()
    val runs by agent.runs.collectAsState()
    // What was live beside the chat stays named here until its pane closes, though it's over.
    var held by remember(selected) { mutableStateOf<ActivityKind?>(null) }
    val browserTabs by agent.browser.tabs.collectAsState()
    val tabs = browserTabs.filter { it.chatId == chat.id || agent.rootFor(it.chatId) == chat.id }
    val now by produceState(System.currentTimeMillis(), mine) {
        while (mine.any { it.active }) {
            value = System.currentTimeMillis()
            kotlinx.coroutines.delay(30_000)
        }
    }
    // A worker's own page has only what went wrong. The rest belongs to the chat it's in.
    val segments = if (worker) listOfNotNull(notice?.segment()) else activitySegments(
        watch, summary, now, DateFormat.is24HourFormat(LocalContext.current),
        boardSelected = selected == ChatDetail.Board, checklist = checklist, idle = idle,
        previewPorts = live.map { it.guestPort }, tasks = mine, tasksSelected = selected is ChatDetail.Tasks,
        screenLive = screens.isNotEmpty(), screenNeedsYou = screens.any { it.ownership.awaitsOwner }, screenSelected = selected is ChatDetail.Screen,
        browserTabs = tabs, browserSelected = selected is ChatDetail.Browser,
        call = dockCall?.let { callSegment(it, selectedCall == it.id) }, notice = notice,
        queued = queued, runs = runs, held = held,
    )
    segments.firstOrNull { it.selected && it.presence != Presence.Idle }?.let { SideEffect { held = it.kind } }
    /** Goes there, or back when it's already beside the chat. */
    fun open(item: ActivitySegment) {
        fun toggle(to: ChatDetail?) = onDetail(if (item.selected) null else to)
        when (item.kind) {
            ActivityKind.Alert -> detail = ActivityDetail.Notice
            ActivityKind.Plan -> detail = ActivityDetail.Plan
            ActivityKind.Watch -> detail = ActivityDetail.Watches
            ActivityKind.Call -> toggle(dockCall?.let { ChatDetail.Call(chat.id, it.id) })
            ActivityKind.Board -> toggle(ChatDetail.Board)
            ActivityKind.Tasks -> toggle(ChatDetail.Tasks(chat.id, (live.map { it.id } + mine.filter { it.active }.map { it.id }).singleOrNull()))
            ActivityKind.Browser -> toggle(ChatDetail.Browser(chat.id))
            ActivityKind.Screen -> toggle(screens.singleOrNull()?.let { ChatDetail.Screen(it.chatId) } ?: ChatDetail.Board)
        }
    }
    LiveDock(segments, ::open, newest, Modifier.padding(horizontal = gutter).reading())
    if (detail == ActivityDetail.Notice) NoticeSheet(notice, onRestart = {
        agent.watches.dismissNotice(chat.id)
        onAsk("The watch stopped: ${notice?.message.orEmpty()} Start it again.")
    }, onDismissNotice = { agent.watches.dismissNotice(chat.id) }) { detail = null }
    else ActivitySheets(detail, agent, watch, checklist, idle, { agent.clearPlan(chat.id) }) { detail = null }
}

/**
 * One bar for what's going on: the first of [segments] by name, and the rest in a tray that opens above it. The
 * transcript gives way to the tray, so nothing is drawn over it. [newest] sits beside the bar for the same reason, and
 * is asked for here, so that scrolling away from the end redraws the dock and not the chat.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LiveDock(
    segments: List<ActivitySegment>, onOpen: (ActivitySegment) -> Unit,
    newest: () -> (() -> Unit)?, modifier: Modifier = Modifier,
) {
    val toNewest = newest()
    var expanded by remember { mutableStateOf(false) }
    val open = expanded && segments.size > 1
    val focus = LocalFocusManager.current
    // Opening it sends the keyboard away. Only one that comes up after that closes it.
    val keyboard = WindowInsets.isImeVisible
    LaunchedEffect(keyboard, segments.size > 1) { if (keyboard || segments.size <= 1) expanded = false }
    AnimatedVisibility(
        visible = segments.isNotEmpty() || toNewest != null, modifier = modifier,
        enter = expandVertically(tween(LayerMotion.Standard)), exit = shrinkVertically(tween(LayerMotion.Standard)),
    ) {
        // What was last here stays drawn while it leaves, with nothing to press.
        var previous by remember { mutableStateOf(segments) }
        val leaving = segments.isEmpty() && toNewest == null
        if (!leaving) SideEffect { previous = segments }
        val items = if (leaving) previous else segments
        val choose = { item: ActivitySegment -> expanded = false; onOpen(item) }
        Column(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
            ActivityTray(items.drop(1), open, choose)
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                if (items.isEmpty()) Spacer(Modifier.weight(1f))
                else ActivityBar(items.first(), items.drop(1), open, !leaving, choose, Modifier.weight(1f)) {
                    if (!open) focus.clearFocus()
                    expanded = !open
                }
                if (toNewest != null) NewestButton(toNewest)
            }
        }
    }
    // Composed only while it's open, so it's the last to ask for Back and the first to get it.
    if (open) BackHandler { expanded = false }
}

@Composable
private fun NewestButton(onClick: () -> Unit) = Box(
    Modifier.size(TouchMin).clip(CircleShape).clickable(role = Role.Button, onClick = onClick), Alignment.Center,
) {
    val scheme = MaterialTheme.colorScheme
    Box(Modifier.size(40.dp).background(scheme.surfaceContainer, CircleShape).border(1.dp, scheme.outlineVariant, CircleShape), Alignment.Center) {
        Icon(painterResource(R.drawable.ic_helm_down), "Newest", Modifier.size(24.dp), tint = scheme.onSurface)
    }
}

/** 40 dp to look at inside a 48 dp touch target. The line goes over what's inside. */
private fun Modifier.capsule(fill: Color, line: Color) = heightIn(min = TouchMin).clip(PillShape).drawWithContent {
    val inset = 4.dp.toPx()
    val stroke = 1.dp.toPx()
    val box = Size(size.width, size.height - 2 * inset)
    val radius = CornerRadius(box.height / 2)
    drawRoundRect(fill, Offset(0f, inset), box, radius)
    drawContent()
    drawRoundRect(line, Offset(stroke / 2, inset + stroke / 2), Size(box.width - stroke, box.height - stroke), radius, style = Stroke(stroke))
}

/** Says what [item] is and how it stands. Only what's on the bar speaks up by itself, when it's [polite]. */
private fun Modifier.activityTarget(item: ActivitySegment, enabled: Boolean, polite: Boolean, onClick: () -> Unit) =
    clickable(enabled = enabled, role = Role.Button, onClick = onClick).clearAndSetSemantics {
        contentDescription = item.description
        role = Role.Button
        selected = item.selected
        if (item.presence != Presence.Idle) stateDescription = item.spoken
        if (polite) liveRegion = LiveRegionMode.Polite
        if (enabled) onClick { onClick(); true }
    }

@Composable
private fun RowScope.ActivityLabel(item: ActivitySegment, chevron: Boolean) {
    val scheme = MaterialTheme.colorScheme
    ActivityMark(item)
    Text(
        item.full, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge.tabular,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        color = when (item.presence) {
            Presence.NeedsYou, Presence.Failed -> item.presence.metaColor
            Presence.Idle -> scheme.onSurfaceVariant
            else -> scheme.onSurface
        },
    )
    if (chevron) Chevron(Modifier.size(18.dp))
}

/** [lead] by name and, when there's more, a toggle that never gives up its width to it. */
@Composable
private fun ActivityBar(
    lead: ActivitySegment, hidden: List<ActivitySegment>, open: Boolean, enabled: Boolean,
    onOpen: (ActivitySegment) -> Unit, modifier: Modifier, onToggle: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(modifier.capsule(scheme.surfaceContainer, scheme.outlineVariant), verticalAlignment = Alignment.CenterVertically) {
        val shape = if (hidden.isEmpty()) PillShape else RoundedCornerShape(topStartPercent = 50, bottomStartPercent = 50)
        Row(
            Modifier.weight(1f).heightIn(min = TouchMin).waitLine(lead.wait)
                .activityTarget(lead, enabled, polite = lead.urgent) { onOpen(lead) }
                .padding(vertical = 4.dp)
                .then(if (lead.selected) Modifier.background(scheme.surfaceContainerHigh, shape) else Modifier)
                .heightIn(min = 40.dp).padding(horizontal = 12.dp),
            Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
        ) { ActivityLabel(lead, chevron = hidden.isEmpty()) }
        if (hidden.isEmpty()) return@Row
        Box(Modifier.size(1.dp, 18.dp).background(scheme.outlineVariant))
        val urgent = hidden.firstOrNull { it.urgent }
        Row(
            Modifier.heightIn(min = TouchMin).widthIn(min = TouchMin)
                .clickable(enabled = enabled, role = Role.Button, onClick = onToggle)
                .clearAndSetSemantics {
                    contentDescription = trayDescription(hidden)
                    stateDescription = if (open) "Expanded" else "Collapsed"
                    role = Role.Button
                    if (urgent != null) liveRegion = LiveRegionMode.Polite
                    if (enabled) onClick(if (open) "Hide" else "Show all") { onToggle(); true }
                }
                .padding(start = 10.dp, end = 12.dp),
            Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally), Alignment.CenterVertically,
        ) {
            if (urgent != null) PresenceMark(urgent.presence)
            Text("+${hidden.size}", style = MaterialTheme.typography.labelLarge.tabular, color = scheme.onSurfaceVariant, maxLines = 1)
            Chevron(Modifier.size(18.dp).rotate(if (open) 90f else -90f))
        }
    }
}

/** Everything the bar doesn't name, most urgent first. A row cut off at its foot says there's more. */
@Composable
private fun ActivityTray(items: List<ActivitySegment>, open: Boolean, onOpen: (ActivitySegment) -> Unit) = AnimatedVisibility(
    visible = open, enter = expandVertically(tween(LayerMotion.Standard)), exit = shrinkVertically(tween(LayerMotion.Standard)),
) {
    var previous by remember { mutableStateOf(items) }
    if (open) SideEffect { previous = items }
    val scheme = MaterialTheme.colorScheme
    val room = min(216.dp, (LocalConfiguration.current.screenHeightDp * .35f).dp)
    Column(Modifier.fillMaxWidth().padding(bottom = 4.dp).heightIn(max = room).clip(TileShape)
        .background(scheme.surfaceContainer).border(1.dp, scheme.outlineVariant, TileShape).verticalScroll(rememberScrollState())) {
        for (item in if (open) items else previous) key(item.kind) {
            Row(
                Modifier.fillMaxWidth().height(TouchMin)
                    .then(if (item.selected) Modifier.background(scheme.surfaceContainerHigh) else Modifier)
                    .activityTarget(item, enabled = open, polite = false) { onOpen(item) }
                    .padding(horizontal = 12.dp),
                Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
            ) { ActivityLabel(item, chevron = true) }
        }
    }
}

/** A thin line at the foot of the pill that runs out as the next check comes. Only drawing reads the time. */
@Composable
private fun Modifier.waitLine(wait: Wait?): Modifier {
    if (wait == null) return this
    val now = remember { mutableLongStateOf(System.currentTimeMillis()) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, wait) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val step = if (wait.until - wait.from <= 60_000) 100L else 1_000L
            do {
                now.longValue = System.currentTimeMillis()
                kotlinx.coroutines.delay(step)
            } while (now.longValue < wait.until)
        }
    }
    val color = HelmTheme.signals.running
    return drawBehind {
        val ends = 20.dp.toPx()
        val y = size.height - 5.dp.toPx()
        val room = (size.width - 2 * ends).coerceAtLeast(0f)
        val length = room * wait.left(now.longValue)
        if (length > 0f) drawLine(color, Offset(ends, y), Offset(ends + length, y), 1.5.dp.toPx(), StrokeCap.Round)
    }
}

/** Why a watch stopped, and what can be done about it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NoticeSheet(notice: WatchNotice?, onRestart: () -> Unit, onDismissNotice: () -> Unit, dismiss: () -> Unit) {
    if (notice == null) return LaunchedEffect(Unit) { dismiss() }
    val scheme = MaterialTheme.colorScheme
    ModalBottomSheet(dismiss, containerColor = scheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
            Text(notice.kind.label, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            Text(notice.message, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), Arrangement.End) {
                TextButton({ dismiss(); onDismissNotice() }, Modifier.heightIn(min = TouchMin)) { Text("Dismiss", color = scheme.onSurfaceVariant) }
                if (notice.kind == WatchNotice.Kind.Ended) TextButton({ dismiss(); onRestart() }, Modifier.heightIn(min = TouchMin)) { Text("Restart") }
            }
        }
    }
}

@Composable
internal fun ActivitySheets(
    detail: ActivityDetail?, agent: Agent, watches: List<WatchView>, checklist: Checklist?,
    idle: Boolean, onClear: () -> Unit, dismiss: () -> Unit,
) {
    when (detail) {
        ActivityDetail.Watches -> if (watches.isEmpty()) LaunchedEffect(detail) { dismiss() }
            else WatchSheet(agent, watches, dismiss)
        ActivityDetail.Plan -> if (checklist == null) LaunchedEffect(detail) { dismiss() }
            else ChecklistSheet(checklist, idle, onClear, dismiss)
        ActivityDetail.Notice, null -> Unit
    }
}

/** The chat's plan, step by step. It can be cleared only while [idle], since a running Helm is still working from it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChecklistSheet(checklist: Checklist, idle: Boolean, onClear: () -> Unit, dismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, bottom = 12.dp)) {
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), Arrangement.spacedBy(8.dp)) {
                    Text("Plan", Modifier.alignByBaseline().semantics { heading() },
                        style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
                    Text("${checklist.completed} of ${checklist.steps.size} complete",
                        Modifier.weight(1f).alignByBaseline().semantics { liveRegion = LiveRegionMode.Polite },
                        style = HelmText.rowMeta.tabular, color = HelmTheme.signals.ink3)
                }
                // Moved over by its own padding, so the word ends on the rail.
                if (idle) TextButton(onClear, Modifier.offset(x = 12.dp).heightIn(min = TouchMin)) {
                    Text("Clear", color = colors.onSurfaceVariant)
                }
            }
            Column(Modifier.fillMaxWidth().semantics { collectionInfo = CollectionInfo(checklist.steps.size, 1) }) {
                checklist.steps.forEachIndexed { index, step ->
                    ChecklistRow(index, step, current = index == checklist.currentIndex, idle = idle)
                }
            }
        }
    }
}

@Composable
private fun ChecklistRow(index: Int, step: Checklist.Step, current: Boolean, idle: Boolean) {
    val colors = MaterialTheme.colorScheme
    val ink3 = HelmTheme.signals.ink3
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
        stateDescription = when {
            step.done -> "Done"
            !current -> "Pending"
            idle -> "Next"
            else -> "In progress"
        }
        collectionItemInfo = CollectionItemInfo(index, 1, 0, 1)
    }.padding(vertical = 8.dp), Arrangement.spacedBy(12.dp)) {
        // As tall as the first line of the step, at any font size.
        val line = with(LocalDensity.current) { 20.sp.toDp() }
        Box(Modifier.size(20.dp, line).clearAndSetSemantics {}, Alignment.Center) {
            when {
                step.done -> Icon(painterResource(LayerIcons.Check), null, Modifier.size(18.dp), tint = ink3)
                current && !idle -> PresenceMark(Presence.Running)
                // Two large digits can be wider than the slot. They spill over evenly instead of wrapping.
                else -> Text("${index + 1}", Modifier.wrapContentWidth(unbounded = true),
                    style = MaterialTheme.typography.labelMedium.tabular, color = if (current) colors.onSurface else ink3)
            }
        }
        Text(step.text, Modifier.weight(1f), style = HelmText.trace,
            fontWeight = if (current) FontWeight.Medium else FontWeight.Normal,
            color = when {
                step.done -> ink3
                current -> colors.onSurface
                else -> colors.onSurfaceVariant
            })
    }
}
