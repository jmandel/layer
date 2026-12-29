@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.mandel.layer.helm

import dev.mandel.layer.helm.call.CallState

import android.database.sqlite.SQLiteException
import android.text.format.DateFormat
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

@OptIn(kotlinx.coroutines.FlowPreview::class)
private fun <R> historyFlow(changes: Flow<Long>, hour: StateFlow<Long>, cached: R, read: (Long) -> R): Flow<R> = flow {
    var initial = true
    combine(changes, hour) { revision, bucket -> revision to bucket }
        .debounce { if (initial) 0L else 650L }
        .collect {
            val snapshot = try {
                read(System.currentTimeMillis())
            } catch (e: SQLiteException) {
                Log.w("Helm", "Could not refresh dashboard history", e)
                if (!initial) return@collect
                cached
            }
            initial = false
            emit(snapshot)
        }
}.flowOn(Dispatchers.IO)

private fun Agent.deckFlow(jobs: JobAlarms, hour: StateFlow<Long>): Flow<Deck> {
    val phone = combine(Phone.server.map { it != null }.distinctUntilChanged(), LayerShell.state,
        needsModelAccess, needsLayerUpdate) { connected, shell, model, update ->
        val issue = if (connected) null else when (shell) {
            LayerShell.State.HELPER_STOPPED -> "Restart the phone bridge in Layer"
            LayerShell.State.NOT_ALLOWED -> "Allow phone access in Layer"
            else -> null
        }
        Health(connected, phoneIssue = issue, needsModel = model,
            needsUpdate = update || (!connected && shell == LayerShell.State.OLD_LAYER))
    }
    val health = combine(phone, linux.vm, model.map { it.label }.distinctUntilChanged()) { h, vm, label ->
        h.copy(vm = vm, model = label)
    }
    val workers = combine(activeGroups, queuedAgents) { groups, queued ->
        groups.values.flatMap { group ->
            group.allocated.map { WorkerFact(it.rootId, it.chatId, it.name, it.state, it.chatId in queued) }
        }
    }.distinctUntilChanged()
    val inventory = list.map { heads ->
        heads?.map { Head(it.id, it.title, if (it.hasPendingQuestion) it.summary else "", 0, hasPendingQuestion = it.hasPendingQuestion) }
    }.distinctUntilChanged()
    val base = combine(inventory, jobs.list, jobs.access, health) { heads, list, access, h ->
        DeckInput(heads, list, access, health = h)
    }
    val live = runs.map { it.values.map(Run::runFact) }.distinctUntilChanged()
    val previews = linuxPreviews.active.map { ports -> ports.map(ExposedPort::previewFact) }.distinctUntilChanged()
    val watches = watchViews.map { views -> views.values.flatten().map(WatchView::watchFact) }.distinctUntilChanged()
    val activity = historyFlow(chats.db.traceRevision, hour, lastDeck.activity, chats.db::activitySnapshot)
    val revisions = jobs.list.filter { it.loaded }.map { it.activityRevision }.distinctUntilChanged()
    val routines = historyFlow(revisions, hour, lastDeck.routines, jobs::activitySnapshot)
    val inputWithHistory = combine(base, activity, routines, linuxTasks.all, calls.allCalls) { input, chat, routine, tasks, calls ->
        input.copy(activity = chat, routines = routine, tasks = tasks, calls = calls)
    }
    return combine(inputWithHistory, live, workers, previews, watches) { input, runs, agents, ports, views ->
        input.copy(runs = runs, workers = agents, previews = ports, watches = views, now = System.currentTimeMillis())
    }.map(::deck).distinctUntilChanged().flowOn(Dispatchers.Default)
}

@Composable
private fun rememberDeck(agent: Agent, jobs: JobAlarms): Pair<Deck, Long> {
    val owner = LocalLifecycleOwner.current
    val state by produceState(agent.lastDeck to System.currentTimeMillis(), agent, jobs, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch(Dispatchers.IO) {
                var previous: Set<String>? = null
                agent.runs.map { runs -> runs.values.mapTo(mutableSetOf()) { it.runToken } }
                    .distinctUntilChanged().collect { tokens ->
                        if (previous == null || previous.orEmpty().any { it !in tokens }) agent.linux.probe()
                        previous = tokens
                    }
            }
            val hour = MutableStateFlow(currentHour(System.currentTimeMillis()))
            agent.deckFlow(jobs, hour).collectLatest { deck ->
                if (deck.ready) agent.lastDeck = deck
                while (true) {
                    val now = System.currentTimeMillis()
                    hour.value = currentHour(now)
                    if (deck.ready) value = deck to now
                    val next = nextBoundaryMs(deck, now) ?: break
                    delay(next - now)
                }
            }
        }
    }
    return state
}

@Composable
internal fun HelmDeck(
    host: Host, jobs: JobAlarms, modifier: Modifier, onChat: (String) -> Unit, openScreen: (String) -> Unit,
    onOpenBoard: (String) -> Unit, onRoutine: (ActiveDest.Routine) -> Unit, onOpenTab: (HomeTab) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val agent = context.agent
    val (deck, now) = rememberDeck(agent, jobs)
    if (!deck.ready) return
    val clock = DateFormat.is24HourFormat(context)
    var runtime by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val onOpenJob: (String) -> Unit = { onRoutine(ActiveDest.Routine(it)) }
    val routines = { onOpenTab(HomeTab.ROUTINES) }
    val stop = {
        deck.running.filter { it.routineId != null }.forEach { jobs.stopUnit(it) }
        agent.stopAllRunning(deck.running.filter { it.routineId == null }.map { it.id })
    }
    BoxWithConstraints(modifier.navigationBarsPadding().imePadding()) {
        val tier = DeckWidthTier.at(maxWidth.value / LocalDensity.current.fontScale)
        val narrow = tier == DeckWidthTier.Narrow
        val stack = maxWidth < 340.dp || LocalDensity.current.fontScale > 1.25f
        val gutter = if (narrow) 8.dp else 16.dp
        Column(Modifier.fillMaxSize()) {
            CutoutTopBar(deck.title, gutter, trailing = {
                if (!deck.busy) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val color = MaterialTheme.colorScheme.tertiary
                        Canvas(Modifier.size(8.dp)) { drawCircle(color) }
                        Text(if (deck.firstRun) "First run" else "All clear", style = MaterialTheme.typography.labelMedium)
                    }
                } else if (deck.running.isNotEmpty()) {
                    if (narrow) LayerIconButton(R.drawable.ic_helm_stop, "Stop all runs", stop)
                    else TextButton(stop) { Text("Stop all runs") }
                }
            })
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = gutter, vertical = 8.dp)) {
                if (deck.needs.isNotEmpty()) {
                    item("attention") { SectionHeader("NEEDS YOU", deck.needs.size.toString()) }
                    items(if (expanded) deck.needs else deck.needs.take(3), key = { "need/${it.key}" }) { need ->
                        DeckLink(need.title, need.detail) {
                            when (need.target) {
                                NeedTarget.Chat -> onChat(need.id)
                                NeedTarget.Job -> onRoutine(ActiveDest.Routine(need.id, need.trigger))
                                NeedTarget.Routines -> routines()
                                NeedTarget.Phone -> host.startControl()
                                NeedTarget.Model -> host.allowModels()
                                NeedTarget.Settings -> onOpenSettings()
                            }
                        }
                    }
                    if (deck.needs.size > 3) item("disclosure") {
                        DisclosureRow(if (expanded) "Show less" else "${deck.needs.size - 3} more", expanded,
                            { expanded = !expanded })
                    }
                }
                if (deck.running.isNotEmpty()) item("now") { SectionHeader("RUNNING") }
                items(deck.running, key = { "unit/${it.id}" }) { unit ->
                    Surface(shape = TileShape, color = MaterialTheme.colorScheme.surfaceContainer) {
                        UnitRow(unit, tier, now, clock, onChat, openScreen, onOpenBoard, onOpenJob)
                    }
                }
                if (deck.firstRun) item("ready") {
                    SectionHeader("Ready")
                    Text("Ask Helm to use your phone, run Linux tools or watch for changes.",
                        style = MaterialTheme.typography.bodyMedium)
                    DeckLink("Set up a routine", open = routines)
                    DeckLink("Explore skills") { onOpenTab(HomeTab.SKILLS) }
                } else {
                    if (deck.quiet) {
                        item("activity") { ActivityCard(deck.activity, clock, compact = false) }
                        item("next") {
                            if (stack) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                NextUp(deck, now, clock, onOpenJob, routines)
                                TokensCard(deck.activity)
                            } else Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                NextUp(deck, now, clock, onOpenJob, routines, Modifier.weight(1f).fillMaxHeight())
                                TokensCard(deck.activity, Modifier.weight(1f).fillMaxHeight())
                            }
                        }
                    }
                    item("horizon") { RoutineCard(deck, now, onOpenJob, routines) }
                    if (deck.busy) item("today") { ActivityCard(deck.activity, clock, compact = true) }
                    items(deck.units.filterNot { it.running }, key = { "unit/${it.id}" }) { unit ->
                        UnitRow(unit, tier, now, clock, onChat, openScreen, onOpenBoard, onOpenJob)
                    }
                }
            }
            HorizontalDivider()
            val watches = deck.units.sumOf { it.watches.size }
            val previews = deck.units.sumOf { it.previews.size }
            Text("${deck.health.phoneLabel} · ${deck.health.linuxLabel} · " +
                "${pluralize(watches, "watch", "watches")} · ${pluralize(previews, "preview")}",
                Modifier.fillMaxWidth().clickable { runtime = true }.heightIn(min = TouchMin)
                    .wrapContentHeight().padding(horizontal = gutter),
                style = MaterialTheme.typography.labelMedium.tabular, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (runtime) RuntimeSheet(deck, agent, { runtime = false }, onOpenSettings)
}

@Composable
private fun DeckLink(title: String, detail: String? = null, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = open).heightIn(min = TouchMin).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
            detail?.let { DeckDetail(it) }
        }
        Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun DeckDetail(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium.tabular, color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2, overflow = TextOverflow.Ellipsis)
}

private fun JobAlarms.stopUnit(unit: WorkUnit) {
    val id = unit.routineId ?: return
    if (unit.claimId != null) stopCurrentRun(id, unit.claimId) else stopRoutine(id)
}

@Composable
private fun UnitRow(
    unit: WorkUnit, tier: DeckWidthTier, now: Long, clock: Boolean,
    onChat: (String) -> Unit, openScreen: (String) -> Unit, onOpenBoard: (String) -> Unit, onOpenJob: (String) -> Unit,
) {
    val context = LocalContext.current
    val agent = context.agent
    val narrow = tier == DeckWidthTier.Narrow
    val board = { onOpenBoard(unit.id) }
    val jobs = context.jobs
    val routineId = unit.routineId
    val stop = {
        if (routineId != null) jobs.stopUnit(unit) else agent.stopAllRunning(listOf(unit.id))
    }
    Column(Modifier.fillMaxWidth().padding(if (unit.running) 12.dp else 0.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clickable { unit.routineId?.let(onOpenJob) ?: onChat(unit.id) }
                .heightIn(min = TouchMin), verticalArrangement = Arrangement.Center) {
                Text(unit.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val status = unit.coordinator?.status?.takeUnless { it == unit.title }
                val elapsed = unit.startedAt?.let { compactElapsed(it, now) ?: "<1m" }
                val detail = listOfNotNull(status, elapsed).joinToString(" · ")
                if (detail.isNotEmpty()) DeckDetail(detail)
            }
            ActionMenu(
                actions = buildList {
                    if (unit.workers.isNotEmpty()) add("Open board" to board)
                },
                destructive = if (routineId != null) emptyList() else listOf("Stop agents & servers" to { agent.shutDownAllActive(listOf(unit.id)) }),
            )
        }
        if (unit.running) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(stop) {
                    Icon(androidx.compose.ui.res.painterResource(R.drawable.ic_helm_stop), null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Stop run")
                }
                unit.routine?.takeIf { it.canPause }?.let { plan ->
                    TextButton({ jobs.changeRoutine(plan, "pause") }) { Text("Stop & pause") }
                }
                TextButton({ routineId?.let(onOpenJob) ?: onChat(unit.id) }) { Text("Open") }
            }
        }
        val screens = unit.runs.filter { it.screen != null }
        if (screens.isNotEmpty()) BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columns = if (narrow) 1 else (maxWidth / 152.dp).toInt().coerceIn(1, screens.size)
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                screens.chunked(columns).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        for (run in row) key(run.chatId) {
                            Box(Modifier.weight(1f)) { ScreenTile(run, columns == 1 && !narrow, openScreen) }
                        }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
        if (unit.workers.isNotEmpty()) SwarmRow(unit, tier, board)
        for (call in unit.calls) key(call.id) {
            val status = if (call.state == CallState.AWAITING_OWNER) "Awaiting approval" else call.state.name.lowercase()
            DeckDetail("Call · ${call.displayLabel} · $status")
        }
        for (task in unit.tasks) key(task.id) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    DeckDetail(task.title)
                    DeckDetail("Linux task · ${compactElapsed(task.started, now) ?: "<1m"}")
                }
                TextButton({ agent.stopTask(unit.id, task.id) }) { Text("Stop") }
            }
        }
        for (preview in unit.previews) key(preview.id) {
            val open = { context.openLivePreview(preview.id) }
            val close: () -> Unit = { agent.linuxPreviews.close(preview.id) }
            val expiry = if (preview.expiresAt > now) "Expires ${formatClockTime(preview.expiresAt, is24Hour = clock)}" else "Expired"
            val title = preview.title.ifBlank { "Live preview" }
            val meta = ":${preview.port} · $expiry"
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    if (tier == DeckWidthTier.Wide) DeckDetail("$title · $meta")
                    else {
                        Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        DeckDetail(meta)
                    }
                }
                if (narrow) ActionMenu(listOf("Open" to open), listOf("Stop" to close))
                else {
                    TextButton(open) { Text("Open") }
                    TextButton(close) { Text("Stop", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
        for ((watch) in unit.watches) key(watch.id) {
            val close: () -> Unit = { agent.stopWatching(watch.chatId, watch.id) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).clickable { onChat(watch.chatId) }.heightIn(min = TouchMin),
                    contentAlignment = Alignment.CenterStart) {
                    DeckDetail(watch.watchSegment(now, clock).full)
                }
                if (narrow) ActionMenu(emptyList(), listOf("Stop watching" to close))
                else TextButton(close) { Text("Stop") }
            }
        }
    }
}

@Composable
private fun ScreenTile(run: RunFact, beside: Boolean, open: (String) -> Unit) {
    val screen = run.screen ?: return
    if (run.ownership is ScreenOwnership.Transfer) {
        OwnershipRow(run.chatId, run.status, run.ownership)
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = minOf(if (beside) maxWidth * 0.46f else maxWidth, 220.dp * screen.shape.ratio)
        val tile = @Composable {
            Miniature(screen.display, screen.shape, Modifier.width(width).clip(TileShape), screen.preview) { open(screen.chatId) }
        }
        if (beside) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            tile()
            Column {
                DeckDetail(screen.app)
                OpenOnPhone(screen.chatId, screen.suggestHandoff)
            }
        } else Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            tile()
            OpenOnPhone(screen.chatId, screen.suggestHandoff)
        }
    }
}

@Composable
private fun SwarmRow(unit: WorkUnit, tier: DeckWidthTier, open: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val limit = AgentPolicy.MAX_RUNNING
    val count = "${unit.slots}/$limit"
    val queued = if (unit.queued > 0) " · ${unit.queued} queued" else ""
    Column(Modifier.fillMaxWidth().clickable(onClickLabel = "Open board", onClick = open)) {
        Row(Modifier.heightIn(min = TouchMin), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Canvas(Modifier.size(44.dp, 12.dp).semantics { contentDescription = "$count agent slots occupied" }) {
                val step = size.width / limit
                repeat(limit) { i ->
                    val at = Offset(step * (i + .5f), center.y)
                    drawCircle(if (i < unit.slots) scheme.primary else scheme.outline, 4.dp.toPx(), at)
                    if (i >= unit.slots) drawCircle(scheme.surfaceContainer, 3.dp.toPx(), at)
                }
            }
            Text("$count running$queued",
                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium.tabular)
            Text("›")
        }
        if (tier == DeckWidthTier.Wide) for (worker in unit.workers.take(3)) {
            val status = if (worker.queued) "queued" else unit.runs.find { it.chatId == worker.chatId }?.status ?: worker.state.label
            DeckDetail("@${worker.name} · $status")
        }
    }
}

private val Health.phoneLabel get() = if (connected) "Phone on" else "Phone off"
private val Health.linuxLabel get() = "Linux ${vm.name.lowercase()}"

@Composable
private fun RuntimeSheet(deck: Deck, agent: Agent, dismiss: () -> Unit, settings: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    val units = deck.units
    ModalBottomSheet(dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Runtime", style = MaterialTheme.typography.titleLarge)
            Text(deck.health.phoneLabel)
            Text(deck.health.linuxLabel)
            DeckLink("Default model · ${deck.health.model}") { dismiss(); settings() }
            for (unit in units) for (run in unit.runs) {
                val model = run.model ?: continue
                if (model != deck.health.model) {
                    val name = unit.workers.find { it.chatId == run.chatId }?.let { "@${it.name}" } ?: unit.title
                    DeckDetail("$name · $model")
                }
            }
            HorizontalDivider()
            Text("${units.sumOf { it.runs.size }} runs · ${units.sumOf { it.workers.size }} agents")
            Text("${units.sumOf { it.runs.count { run -> run.screen != null } }} screens · " +
                "${units.sumOf { it.calls.size }} calls · ${units.sumOf { it.tasks.size }} tasks · ${units.sumOf { it.previews.size }} previews · ${units.sumOf { it.watches.size }} watches")
            TextButton({ confirm = true }, enabled = units.isNotEmpty()) {
                Text("Shut everything down", color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text("Shut everything down?") },
        text = { Text("Stop runs, agents, calls, tasks, watches, live previews and Linux workspace servers in all active threads. Scheduled routines stay configured.") },
        confirmButton = {
            TextButton({ agent.shutDownAllActive(units.map { it.id }); dismiss() }) {
                Text("Shut everything down", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } })
}

@Composable
internal fun rememberChatLiveStates(
    agent: Agent,
    jobs: JobList,
    heads: List<Head>,
    runs: Map<String, Run>,
): Map<String, ChatLiveState> {
    val groups by agent.activeGroups.collectAsState()
    val queued by agent.queuedAgents.collectAsState()
    val calls by agent.calls.allCalls.collectAsState()
    val tasks by agent.linuxTasks.all.collectAsState()
    val previews by agent.linuxPreviews.active.collectAsState()
    val watches by agent.watchViews.collectAsState()
    return remember(heads, runs, groups, queued, previews, watches, jobs, tasks, calls) {
        val runFacts = runs.values.map(Run::runFact)
        val workerFacts = groups.values.flatMap { group ->
            group.allocated.map { m -> WorkerFact(m.rootId, m.chatId, m.name, m.state, m.chatId in queued) }
        }
        val previewFacts = previews.map(ExposedPort::previewFact)
        val watchFacts = watches.values.flatten().map(WatchView::watchFact)
        chatLiveStates(heads, runFacts, workerFacts, previewFacts, watchFacts, jobs, tasks, calls)
    }
}

@Composable
internal fun ChatFilterBar(
    selected: ChatFilter,
    counts: Map<ChatFilter, Int>,
    onSelect: (ChatFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (filter in ChatFilter.entries) {
            val count = counts[filter] ?: 0
            val active = filter == selected
            val label = if (filter != ChatFilter.All && count > 0) "${filter.label} $count" else filter.label
            Surface(
                shape = PillShape,
                color = if (active) scheme.secondaryContainer else scheme.surfaceContainerHigh,
                modifier = Modifier.heightIn(min = 36.dp)
                    .clickable(role = Role.Tab) { onSelect(if (active && filter != ChatFilter.All) ChatFilter.All else filter) },
            ) {
                Box(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelMedium.tabular,
                        color = if (active) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ChatIndicatorsRow(indicators: List<ChatIndicator>, modifier: Modifier = Modifier) {
    if (indicators.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (item in indicators) {
            val (bg, fg) = when (item.tone) {
                IndicatorTone.Primary -> scheme.primaryContainer to scheme.onPrimaryContainer
                IndicatorTone.Attention -> scheme.errorContainer to scheme.onErrorContainer
                IndicatorTone.Neutral -> scheme.surfaceContainerHigh to scheme.onSurfaceVariant
            }
            Surface(shape = PillShape, color = bg) {
                Text(
                    item.label,
                    Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall.tabular,
                    fontWeight = if (item.tone != IndicatorTone.Neutral) FontWeight.Medium else FontWeight.Normal,
                    color = fg,
                    maxLines = 1,
                )
            }
        }
    }
}
