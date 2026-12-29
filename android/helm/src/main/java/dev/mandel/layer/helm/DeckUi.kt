@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.mandel.layer.helm

import android.text.format.DateFormat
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
import androidx.compose.ui.geometry.Size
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

private fun Agent.deckFlow(jobs: JobAlarms): Flow<Deck> {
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
    return combine(base, live, workers, previews, watches) { input, runs, agents, ports, views ->
        input.copy(runs = runs, workers = agents, previews = ports, watches = views, now = System.currentTimeMillis())
    }.map(::deck).distinctUntilChanged().flowOn(Dispatchers.Default)
}

@Composable
private fun rememberDeck(agent: Agent, jobs: JobAlarms): Pair<Deck, Long> {
    val owner = LocalLifecycleOwner.current
    val state by produceState(Deck() to 0L, agent, jobs, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch(Dispatchers.IO) {
                var previous: Set<String>? = null
                agent.runs.map { runs -> runs.values.mapTo(mutableSetOf()) { it.runToken } }
                    .distinctUntilChanged().collect { tokens ->
                        if (previous == null || previous.orEmpty().any { it !in tokens }) agent.linux.probe()
                        previous = tokens
                    }
            }
            agent.deckFlow(jobs).collectLatest { deck ->
                while (true) {
                    val now = System.currentTimeMillis()
                    value = deck to now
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
    onOpenBoard: (String) -> Unit, onOpenJob: (String) -> Unit, onOpenTab: (HomeTab) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val agent = context.agent
    val (deck, now) = rememberDeck(agent, jobs)
    if (!deck.ready) return
    val clock = DateFormat.is24HourFormat(context)
    var runtime by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val routines = { onOpenTab(HomeTab.ROUTINES) }
    val stop = { agent.stopAllRunning(deck.running.map { it.id }) }
    BoxWithConstraints(modifier.navigationBarsPadding().imePadding()) {
        val tier = DeckWidthTier.at(maxWidth.value / LocalDensity.current.fontScale)
        val narrow = tier == DeckWidthTier.Narrow
        val gutter = if (narrow) 8.dp else 16.dp
        Column(Modifier.fillMaxSize()) {
            CutoutTopBar(deck.title, gutter, trailing = {
                if (deck.running.isNotEmpty()) {
                    if (narrow) LayerIconButton(R.drawable.ic_helm_stop, "Stop all", stop)
                    else TextButton(stop) { Text("Stop all") }
                }
            })
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = gutter)) {
                if (deck.needs.isNotEmpty()) {
                    item("attention") { SectionHeader("Needs you", deck.needs.size.toString()) }
                    items(if (expanded) deck.needs else deck.needs.take(3), key = { "need/${it.key}" }) { need ->
                        DeckLink(need.title, need.detail) {
                            when (need.target) {
                                NeedTarget.Chat -> onChat(need.id)
                                NeedTarget.Job -> onOpenJob(need.id)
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
                if (deck.units.isNotEmpty()) item("now") { SectionHeader("Now") }
                items(deck.units, key = { "unit/${it.id}" }) { unit ->
                    UnitRow(unit, tier, now, clock, onChat, openScreen, onOpenBoard, onOpenJob)
                }
                if (deck.firstRun) item("ready") {
                    SectionHeader("Ready")
                    Text("Ask Helm to use your phone, run Linux tools or watch for changes.",
                        style = MaterialTheme.typography.bodyMedium)
                    DeckLink("Set up a routine", open = routines)
                    DeckLink("Explore skills") { onOpenTab(HomeTab.SKILLS) }
                } else {
                    deck.wakes.firstOrNull { it.at > now }?.let { wake ->
                        item("next") {
                            SectionHeader("Next")
                            val time = formatClockTime(wake.at, is24Hour = clock)
                            val day = formatHumanTime(wake.at, now, is24Hour = clock).substringBeforeLast(" · ", "Today")
                            Column(Modifier.fillMaxWidth().clickable { onOpenJob(wake.job) }.heightIn(min = TouchMin)) {
                                Text(time, style = if (deck.running.isEmpty()) MaterialTheme.typography.displaySmall.tabular
                                    else MaterialTheme.typography.titleMedium.tabular)
                                Text("${wake.title} · $day ›", style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }
                    if (deck.running.isEmpty()) {
                        item("horizon") { Horizon(horizon(deck, now), narrow, routines) }
                        deck.recent?.let { result ->
                            item("recent") {
                                SectionHeader("Last result")
                                DeckLink(result.text, "${result.title} · ${formatHumanTime(result.at, now, is24Hour = clock)}") {
                                    result.job?.let(onOpenJob) ?: routines()
                                }
                            }
                        }
                        if (deck.listening > 0) item("listening") {
                            DeckLink("${pluralize(deck.listening, "routine")} listening for notifications", open = routines)
                        }
                    }
                }
            }
            HorizontalDivider()
            Box(Modifier.padding(horizontal = gutter)) {
                DeckLink("${deck.health.phoneLabel} · ${deck.health.linuxLabel}") { runtime = true }
            }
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

@Composable
private fun UnitRow(
    unit: WorkUnit, tier: DeckWidthTier, now: Long, clock: Boolean,
    onChat: (String) -> Unit, openScreen: (String) -> Unit, onOpenBoard: (String) -> Unit, onOpenJob: (String) -> Unit,
) {
    val context = LocalContext.current
    val agent = context.agent
    val narrow = tier == DeckWidthTier.Narrow
    val board = { onOpenBoard(unit.id) }
    val stop = { agent.stopAllRunning(listOf(unit.id)) }
    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clickable { unit.routineId?.let(onOpenJob) ?: onChat(unit.id) }
                .heightIn(min = TouchMin), verticalArrangement = Arrangement.Center) {
                Text(unit.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val status = unit.coordinator?.status?.takeUnless { it == unit.title }
                val elapsed = unit.startedAt?.let { compactElapsed(it, now) }
                val detail = listOfNotNull(status, elapsed).joinToString(" · ")
                if (detail.isNotEmpty()) DeckDetail(detail)
            }
            if (unit.running && !narrow) LayerIconButton(R.drawable.ic_helm_stop, "Stop ${unit.title}", stop)
            ActionMenu(
                actions = buildList {
                    if (unit.workers.isNotEmpty()) add("Open board" to board)
                    if (unit.running && narrow) add("Stop" to stop)
                },
                destructive = listOf("Stop agents & servers" to { agent.shutDownAllActive(listOf(unit.id)) }),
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
            if (tier != DeckWidthTier.Narrow) Canvas(Modifier.size(44.dp, 12.dp)) {
                val step = size.width / limit
                repeat(limit) { i ->
                    drawRect(if (i < unit.slots) scheme.primary else scheme.surfaceContainerHighest,
                        Offset(step * i, 0f), Size(step - 2.dp.toPx(), size.height))
                }
            }
            Text(if (tier == DeckWidthTier.Narrow) count else "$count running$queued",
                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium.tabular)
            Text("›")
        }
        if (tier == DeckWidthTier.Wide) for (worker in unit.workers.take(3)) {
            val status = if (worker.queued) "queued" else unit.runs.find { it.chatId == worker.chatId }?.status ?: worker.state.label
            DeckDetail("@${worker.name} · $status")
        }
    }
}

@Composable
private fun Horizon(ticks: List<HorizonTick>, narrow: Boolean, open: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().clickable(onClick = open).heightIn(min = TouchMin)
        .semantics { contentDescription = "24-hour routine horizon, ${ticks.count { it.failed }} failures. Open routines" },
        verticalArrangement = Arrangement.Center) {
        Canvas(Modifier.fillMaxWidth().height(32.dp)) {
            val mid = size.height / 2
            drawLine(scheme.outlineVariant, Offset(0f, mid), Offset(size.width, mid), 1.dp.toPx())
            for (tick in ticks) {
                val x = size.width * tick.fraction
                drawLine(if (tick.failed) scheme.error else scheme.primary, Offset(x, mid - 6.dp.toPx()),
                    Offset(x, mid + 6.dp.toPx()), 2.dp.toPx())
            }
            drawLine(scheme.onSurface, Offset(center.x, mid - 11.dp.toPx()), Offset(center.x, mid + 11.dp.toPx()), 3.dp.toPx())
        }
        if (!narrow) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            for (text in listOf("−12h", "now", "+12h")) Text(text, style = MaterialTheme.typography.labelSmall.tabular,
                color = scheme.onSurfaceVariant)
        }
    }
}

private val Health.phoneLabel get() = if (connected) "Phone connected" else "Phone disconnected"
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
                "${units.sumOf { it.previews.size }} previews · ${units.sumOf { it.watches.size }} watches")
            TextButton({ confirm = true }, enabled = units.isNotEmpty()) {
                Text("Shut everything down", color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text("Shut everything down?") },
        text = { Text("Stop runs, agents, watches, live previews and Linux workspace servers in all active threads. Scheduled routines stay configured.") },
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
    val previews by agent.linuxPreviews.active.collectAsState()
    val watches by agent.watchViews.collectAsState()
    return remember(heads, runs, groups, queued, previews, watches, jobs) {
        val runFacts = runs.values.map(Run::runFact)
        val workerFacts = groups.values.flatMap { group ->
            group.allocated.map { m -> WorkerFact(m.rootId, m.chatId, m.name, m.state, m.chatId in queued) }
        }
        val previewFacts = previews.map(ExposedPort::previewFact)
        val watchFacts = watches.values.flatten().map(WatchView::watchFact)
        chatLiveStates(heads, runFacts, workerFacts, previewFacts, watchFacts, jobs)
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
