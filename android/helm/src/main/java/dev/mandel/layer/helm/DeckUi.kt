@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.mandel.layer.helm

import dev.mandel.layer.helm.call.CallState

import android.database.sqlite.SQLiteException
import android.text.format.DateFormat
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.mandel.layer.design.LayerIconButton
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
        heads?.map { Head(it.id, it.title, if (it.hasPendingQuestion) it.summary else "", 0, hasPendingQuestion = it.hasPendingQuestion, archivedAt = it.archivedAt) }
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
    onOpenBoard: (String) -> Unit, onOpen: (ActiveDest) -> Unit, onOpenTab: (HomeTab) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val agent = context.agent
    val (deck, now) = rememberDeck(agent, jobs)
    if (!deck.ready) return
    val clock = DateFormat.is24HourFormat(context)
    var runtime by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val onOpenJob: (String) -> Unit = { onOpen(ActiveDest.Routine(it)) }
    val routines = { onOpenTab(HomeTab.ROUTINES) }
    val stop = {
        deck.running.filter { it.routineId != null }.forEach { jobs.stopUnit(it) }
        agent.stopAllRunning(deck.running.filter { it.routineId == null }.map { it.id })
    }
    fun open(need: Need) = if (need.dest != null) onOpen(need.dest) else when (need.target) {
        NeedTarget.Chat -> onChat(need.id)
        NeedTarget.Job -> onOpenJob(need.id)
        NeedTarget.Watch, NeedTarget.Routines -> routines()
        NeedTarget.Phone -> host.startControl()
        NeedTarget.Model -> host.allowModels()
        NeedTarget.Settings -> onOpenSettings()
    }
    BoxWithConstraints(modifier.navigationBarsPadding().imePadding()) {
        val tier = DeckWidthTier.at(maxWidth.value / LocalDensity.current.fontScale)
        val narrow = tier == DeckWidthTier.Narrow
        val gutter = if (narrow) 8.dp else 16.dp
        Column(Modifier.fillMaxSize()) {
            CutoutTopBar(deck.title, gutter, trailing = {
                ActionMenu(listOf("Runtime" to { runtime = true }),
                    if (deck.running.size > 1) listOf("Stop all runs" to stop) else emptyList())
            })
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = gutter, vertical = 8.dp)) {
                if (deck.needs.isNotEmpty()) {
                    val rest = deck.needs.drop(1)
                    item("attention") { SectionHeader("Needs you", deck.needs.size.toString()) }
                    item("need/first") { deck.needs.first().let { need -> HeroNeed(need) { open(need) } } }
                    items(if (expanded) rest else rest.take(2), key = { "need/${it.key}" }) { need ->
                        HelmRow(need.title, need.detail, need.presence, null, selected = false, { open(need) }, null, gutter = 0.dp)
                    }
                    if (rest.size > 2) item("disclosure") {
                        DisclosureRow(if (expanded) "Show less" else "${rest.size - 2} more", expanded,
                            { expanded = !expanded })
                    }
                }
                if (deck.running.isNotEmpty()) item("now") { SectionHeader("Running", deck.running.size.toString()) }
                items(deck.running, key = { "unit/${it.id}" }) { unit ->
                    Surface(shape = TileShape, color = MaterialTheme.colorScheme.surfaceContainer) {
                        UnitRow(unit, tier, now, clock, onChat, openScreen, onOpenBoard, onOpen)
                    }
                }
                if (deck.firstRun) item("ready") {
                    SectionHeader("Ready")
                    Text("Ask Helm to use your phone, run Linux tools or watch for changes.",
                        style = MaterialTheme.typography.bodyMedium)
                    DeckLink("Set up a routine", open = routines)
                    DeckLink("Explore skills") { onOpenTab(HomeTab.SKILLS) }
                } else {
                    if (deck.quiet) item("quiet") {
                        Text(quietLine(deck, now, is24Hour = clock), Modifier.padding(vertical = 8.dp),
                            style = MaterialTheme.typography.bodyLarge.tabular, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    val upcoming = deck.upcoming.filter { it.at > now }.take(3)
                    if (upcoming.isNotEmpty()) {
                        item("upcoming") { SectionHeader("Upcoming") }
                        items(upcoming, key = { "wake/${it.job}" }) { wake ->
                            HelmRow(wake.title, formatHumanTime(wake.at, now, is24Hour = clock), Presence.Armed, null,
                                selected = false, { onOpenJob(wake.job) }, null, gutter = 0.dp)
                        }
                    }
                    val resources = deck.units.filterNot { it.running }
                    if (resources.isNotEmpty()) item("resources") { SectionHeader("Also on") }
                    items(resources, key = { "unit/${it.id}" }) { unit ->
                        UnitRow(unit, tier, now, clock, onChat, openScreen, onOpenBoard, onOpen)
                    }
                    // How it's been going is for when nothing else is.
                    if (deck.quiet) {
                        item("activity") { SectionHeader("Lately", bottomPad = 8.dp); ActivityCard(deck.activity, clock) }
                        item("horizon") { RoutineCard(deck, now, onOpenJob, routines) }
                        item("tokens") { TokensCard(deck.activity) }
                    }
                }
            }
            if (deck.health.degraded) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Show runtime") { runtime = true }.heightIn(min = TouchMin).padding(horizontal = gutter),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(listOfNotNull(deck.health.phoneLabel, deck.health.linuxLabel, "Layer needs an update".takeIf { deck.health.needsUpdate },
                        "No model access".takeIf { deck.health.needsModel }).joinToString(" · "), Modifier.weight(1f),
                        style = MaterialTheme.typography.labelMedium.tabular, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Chevron()
                }
            }
        }
    }
    if (runtime) RuntimeSheet(deck, agent, { runtime = false }, onOpenSettings)
}

/** What waits first, with what to do about it. Only what waits on the owner has the amber edge. */
@Composable
private fun HeroNeed(need: Need, open: () -> Unit) = HelmCard(asks = need.presence == Presence.NeedsYou) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(need.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
        PresenceMark(need.presence)
    }
    Text(need.detail, style = MaterialTheme.typography.bodyMedium.tabular, color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 3, overflow = TextOverflow.Ellipsis)
    Button(open, Modifier.heightIn(min = TouchMin)) { Text(need.action) }
}

@Composable
private fun DeckLink(title: String, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = open).heightIn(min = TouchMin).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Chevron()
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
    onChat: (String) -> Unit, openScreen: (String) -> Unit, onOpenBoard: (String) -> Unit, onOpen: (ActiveDest) -> Unit,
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
            Column(Modifier.weight(1f).clickable { if (routineId != null) onOpen(ActiveDest.Routine(routineId)) else onChat(unit.id) }
                .heightIn(min = TouchMin), verticalArrangement = Arrangement.Center) {
                Text(unit.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val status = unit.coordinator?.status?.takeUnless { it == unit.title }
                val elapsed = unit.startedAt?.let { compactElapsed(it, now) ?: "<1m" }
                val detail = listOfNotNull(status, elapsed).joinToString(" · ")
                if (detail.isNotEmpty()) DeckDetail(detail)
            }
            if (unit.running) LayerIconButton(R.drawable.ic_helm_stop, "Stop ${unit.title}", stop)
            ActionMenu(
                actions = buildList {
                    unit.routine?.takeIf { unit.running && it.canPause }?.let { plan ->
                        add("Stop & pause" to { jobs.changeRoutine(plan, "pause"); Unit })
                    }
                    if (unit.workers.isNotEmpty()) add("Open board" to board)
                },
                destructive = if (routineId != null) emptyList() else listOf("Stop agents & servers" to { agent.shutDownAllActive(listOf(unit.id)) }),
            )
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
            val status = if (call.state == CallState.AWAITING_OWNER) "waiting for approval" else call.state.name.lowercase()
            DeckDetail("Call · ${call.displayLabel} · $status")
        }
        for (task in unit.tasks) key(task.id) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    DeckDetail(task.title)
                    DeckDetail("Linux task · ${compactElapsed(task.started, now) ?: "<1m"}")
                }
                ActionMenu(emptyList(), listOf("Stop task" to { agent.stopTask(unit.id, task.id) }))
            }
        }
        for (preview in unit.previews) key(preview.id) {
            val open = { context.openLivePreview(preview.id) }
            val close: () -> Unit = { agent.linuxPreviews.close(preview.id) }
            val expiry = if (preview.expiresAt > now) "Expires ${formatClockTime(preview.expiresAt, is24Hour = clock)}" else "Expired"
            val title = preview.title.ifBlank { "Live preview" }
            val meta = ":${preview.port} · $expiry"
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable(onClickLabel = "Open preview", onClick = { open() }).heightIn(min = TouchMin), verticalArrangement = Arrangement.Center) {
                    if (tier == DeckWidthTier.Wide) DeckDetail("$title · $meta")
                    else {
                        Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        DeckDetail(meta)
                    }
                }
                ActionMenu(listOf("Open" to open), listOf("Stop preview" to close))
            }
        }
        for ((watch) in unit.watches) key(watch.id) {
            val close: () -> Unit = { agent.stopWatching(watch.chatId, watch.id) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).clickable { onOpen(ActiveDest.Watch(watch.chatId, watch.id)) }.heightIn(min = TouchMin),
                    contentAlignment = Alignment.CenterStart) {
                    DeckDetail(watch.watchSegment(now, clock).full)
                }
                ActionMenu(emptyList(), listOf("Stop watching" to close))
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
                MiniatureAction(screen.chatId, screen.suggestHandoff) { open(screen.chatId) }
            }
        } else Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            tile()
            MiniatureAction(screen.chatId, screen.suggestHandoff) { open(screen.chatId) }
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
            Chevron()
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
