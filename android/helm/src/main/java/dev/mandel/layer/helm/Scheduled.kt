@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.mandel.layer.helm

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateFormat
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.notifications.LayerNotifications.Scope
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LocalLayerSignals
import dev.mandel.layer.design.TouchMin
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun JobAlarms.change(block: () -> Unit) {
    scope.launch { runCatching(block).onFailure(::failed) }
}

internal fun JobAlarms.changeRoutine(plan: Plan, action: String) =
    change { approve(Proposal("", action, plan)) }

@Composable
private fun AlarmAccess() {
    val ctx = LocalContext.current
    FilledTonalButton(
        onClick = {
            runCatching { ctx.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + ctx.packageName))) }
                .onFailure { Toast.makeText(ctx, "Open Alarms & reminders in Settings", Toast.LENGTH_LONG).show() }
        }) {
            Text("Grant alarm access")
        }
}

@Composable
private fun Detail(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium.tabular, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Definition(
    spec: JobSpec,
    next: Long?,
    preview: Boolean = false,
    inOriginChat: Boolean = false,
    destination: ChatDestination? = null,
    openChat: ((String) -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val is24Hour = DateFormat.is24HourFormat(ctx)
    val now = System.currentTimeMillis()
    Text(spec.rhythm(is24Hour), style = MaterialTheme.typography.labelLarge.tabular, color = MaterialTheme.colorScheme.onSurfaceVariant)
    next?.takeUnless { spec.phased }?.let {
        Text("Next · " + formatHumanTime(it, now, is24Hour = is24Hour), style = MaterialTheme.typography.titleMedium.tabular)
    }
    SetupDetails(spec, preview, inOriginChat, destination, openChat)
}

/** How often, and how closely it keeps to that. */
private fun JobSpec.rhythm(is24Hour: Boolean): String = listOfNotNull(formatCadence(this, is24Hour = is24Hour), when {
    requiresExactAlarm -> "up to ${lateMs / 1000} s late"
    time != null -> "flexible"
    else -> null
}).joinToString(" · ")

private val JobSpec.modelName: String get() = model.label.ifBlank { model.modelId ?: "Auto" }

private val JobSpec.modelLine: String get() = if (triage) "Script + $modelName" else if (code != null) "Script · $modelName" else modelName

/** What it runs with. */
@Composable
private fun SetupDetails(
    spec: JobSpec, preview: Boolean = false, inOriginChat: Boolean = false,
    /** The chat it belongs to, where nothing else around this opens it. */
    destination: ChatDestination? = null, openChat: ((String) -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    var expanded by rememberSaveable(spec) { mutableStateOf(false) }
    if (spec.phased) {
        var showing by rememberSaveable(spec) { mutableStateOf(preview) }
        DisclosureRow("Phases", showing, { showing = !showing }, summary = "Starts in ${spec.initialPhase}")
        if (showing && spec.phases.values.any { (it.afterSeconds ?: 900) < 900 })
            Detail("Delays under 15 minutes share a limit of two timed checks per 15 minutes. The next check includes any delay.")
        if (showing) spec.phases.forEach { (name, phase) ->
            val sources = buildList {
                phase.notification?.let { add("Notification from ${it.packageName}") }
                phase.afterSeconds?.let { add("after $it s") }
            }
            Detail("$name · " + sources.joinToString(" or "))
            phase.notification?.let { CodeBox(it.json().toString(2)) }
        }
    }
    val tools = Tools.Group.entries.filter { it !in spec.off }.joinToString { it.label }
    val threadText = routineThreadLabel(spec, inOriginChat) + (spec.maxSteps?.let { " · $it turns" } ?: "")
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(spec.modelLine, style = MaterialTheme.typography.bodyLarge)
        Detail(if (tools.isBlank()) "No optional tools" else tools)
        if (openChat != null && destination != null) {
            Row(
                Modifier.fillMaxWidth().clickable { openChat(destination.id) }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Detail(threadText)
                Spacer(Modifier.weight(1f))
                Text(
                    destination.actionLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.primary,
                )
            }
        } else if (spec.chatId != null || spec.threadMode != null) {
            Detail(threadText)
        }
    }
    val pins = ctx.jobs.bindings
    spec.bindings.forEach { binding ->
        Detail("Pinned ${binding.type} · ${binding.name} · ${requestSize(binding.size.toInt())}")
        if (expanded && binding.type == "skill") {
            val body by
                produceState("", binding) {
                    value =
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            runCatching { pins.file(binding).readText() }.getOrDefault("Missing or damaged binding")
                        }
                }
            Text(body)
        }
    }
    (spec.trigger as? Trigger.Notification)?.filter?.let { filter ->
        Detail("Matching notifications · grouped for 15 seconds")
        Detail(
            buildList {
                    add("App ${filter.packageName}")
                    filter.channelId?.let { add("Channel $it") }
                    filter.category?.let { add("Category $it") }
                    filter.titleContains?.let { add("Title contains “$it”") }
                    filter.textContains?.let { add("Text contains “$it”") }
                    if (filter.exclude.isNotEmpty()) add("Exclude " + filter.exclude.joinToString())
                    add(if (filter.ignoreOngoing) "Skip ongoing notifications" else "Include ongoing notifications")
                    add(if (filter.ignoreGroupSummary) "Skip group summaries" else "Include group summaries")
                }
                .joinToString("\n"))
    }
    if (preview) Detail("Runs even while locked. The selected model can receive matching data, use enabled tools and incur charges.")
    DisclosureRow(
        title = if (spec.code != null) "Script" else "Instructions",
        expanded = expanded,
        onToggle = { expanded = !expanded },
    )
    if (expanded) {
        spec.code?.let { SelectionContainer { CodeBox(it) } }
        spec.prompt?.let { SelectionContainer { Text(it) } }
    }
}

@Composable
internal fun JobCard(request: Proposal, openChat: ((String) -> Unit)? = null) {
    val ctx = LocalContext.current
    val jobs = ctx.jobs
    val access by jobs.access.collectAsState()
    val p = request.plan
    var busy by remember(request.token) { mutableStateOf(false) }
    var error by remember(request.token) { mutableStateOf<String?>(null) }
    val reviewScope = androidx.compose.runtime.rememberCoroutineScope()
    val schedule = request.action == "add" || request.action == "resume"
    val label =
        when (request.action) {
            "add" -> if (p.revision == 0) "Create routine" else "Update routine"
            "remove" -> "Delete routine"
            "end" -> "End routine"
            "runNow" -> "Run now"
            "resume" -> "Resume"
            "pause" -> if (p.id in jobs.list.collectAsState().value.running) "Stop & pause" else "Pause"
            else -> error("Unknown routine action")
        }
    val now by
        produceState(System.currentTimeMillis(), request.token) {
            while (true) {
                delay(1000)
                value = System.currentTimeMillis()
            }
        }
    val next =
        if (schedule) p.spec.time?.next(ClockReading(now, ZoneId.systemDefault(), SystemClock.elapsedRealtime(), 0), p.consumed) else null
    HelmCard(Modifier.padding(vertical = 8.dp), asks = true) {
        Text(p.spec.name, style = MaterialTheme.typography.titleMedium)
        if (p.spec.phased) Detail("Phase · ${p.activePhase ?: p.spec.initialPhase}")
        Definition(
            p.spec,
            next,
            preview = true,
            inOriginChat = openChat == null,
            destination = p.chatDestination().takeIf { openChat != null },
            openChat = openChat,
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (busy) Detail("Applying…")
            else if (schedule && p.requiresExactAlarm && !access) AlarmAccess()
            else
                AccessButton(p.takeUnless { request.action in setOf("remove", "end", "pause") }) {
                    val colors = if (request.action == "remove") {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    } else ButtonDefaults.buttonColors()
                    Button({
                        busy = true
                        reviewScope.launch {
                            try {
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { jobs.approve(request) }
                            } catch (e: Exception) {
                                error = e.message ?: "Could not apply this request"
                            } finally {
                                busy = false
                            }
                        }
                    }, colors = colors) {
                        Text(if (error == null) label else "Retry")
                    }
                }
            TextButton({ jobs.change { jobs.cancel(request.token) } }, enabled = !busy) { Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

// ---- Home's Routines ----

/** The last few runs, oldest first. Only what went wrong stands out. */
@Composable
private fun RunTicks(runs: List<RoutineRun>) {
    val scheme = MaterialTheme.colorScheme
    val bad = runs.count { it.failed || it.missed }
    Canvas(Modifier.width((runs.size * 5).dp).height(14.dp).semantics {
        contentDescription = "Last ${pluralize(runs.size, "run")}" + if (bad > 0) ", $bad failed or missed" else ""
    }) {
        val step = size.width / runs.size
        runs.forEachIndexed { i, run ->
            val stands = run.failed || run.missed
            val x = step * (i + .5f)
            val top = if (stands) 0f else size.height * .3f
            drawLine(if (stands) scheme.error else scheme.outline, Offset(x, top), Offset(x, size.height - top), 2.dp.toPx(), StrokeCap.Round)
        }
    }
}

/** [selected] is what's open beside the list, when both can be seen. Tapping any row opens that one thing. */
internal fun LazyListScope.routineItems(
    data: Dashboard?,
    list: JobList,
    query: String,
    /** The run log is still being searched. */
    searching: Boolean,
    selected: ActiveDest?,
    now: Long,
    pausedOpen: Boolean,
    togglePaused: () -> Unit,
    endedOpen: Boolean,
    toggleEnded: () -> Unit,
    shownResults: Int,
    moreResults: (() -> Unit)?,
    open: (ActiveDest) -> Unit,
    chat: (String) -> Unit,
    newRoutine: () -> Unit,
    delete: (Plan) -> Unit,
) {
    if (data == null) {
        item("loading") {
            val show by
                produceState(false) {
                    delay(120)
                    value = true
                }
            if (show) Detail("Loading routines…")
        }
        return
    }
    val titles = data.titles
    fun section(label: String, count: Int? = null) =
        item("section:$label") { SectionHeader(label, count?.toString()) }
    fun plans(rows: List<Plan>, presence: (Plan, Boolean) -> Presence, line: (Plan, Boolean, Boolean) -> String) =
        items(rows, key = { "plan:${it.id}" }) { p ->
            val jobs = LocalContext.current.jobs
            val access by jobs.access.collectAsState()
            val is24Hour = DateFormat.is24HourFormat(LocalContext.current)
            PlanRow(p, list.running[p.id], line(p, access, is24Hour), presence(p, access), data.lately[p.id].orEmpty(),
                titles.keys, (selected as? ActiveDest.Routine)?.id == p.id, open, chat, delete)
        }
    fun watches(rows: List<WatchView>) = items(rows, key = { "watch:${it.id}" }) { watch ->
        WatchRow(watch, titles[watch.chatId], selected == ActiveDest.Watch(watch.chatId, watch.id), open, chat)
    }
    if (data.empty && !searching)
        item("empty") {
            Column(Modifier.padding(vertical = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (query.isBlank()) {
                    Detail("Try asking Helm to check the weather every morning.")
                    FilledTonalButton(newRoutine) { Text("New routine") }
                } else Detail("No matching routines, chats or runs")
            }
        }
    if (data.needsAttention) {
        val issues = list.issues.associateBy { it.id }
        val waiting = joinFailures(data.needsOwner, list.triggers)
        section("Needs you", waiting.size + data.proposals.size + data.issues.size + data.handoffs.size + data.attention.size + data.watchIssues.size)
        items(waiting, key = { "trigger:${it.latest.id}" }) { group ->
            NeedRow(group, list, selected is ActiveDest.Result && group.runs.any { it.id == selected.id }, open)
        }
        items(data.proposals, key = { "proposal:${it.token}" }) { JobCard(it, chat) }
        items(data.handoffs, key = { "handoff:$it" }) { id ->
            HelmRow(titles[id] ?: "On your phone", HANDOFF_DETAIL, Presence.NeedsYou, null,
                selected = (selected as? ActiveDest.Chat)?.rootId == id, { chat(id) }, null, gutter = 0.dp)
        }
        plans(data.attention, { p, access -> p.presence(false, issues[p.id], access) },
            { p, access, is24Hour -> planStatus(p, issues[p.id], access, is24Hour) })
        watches(data.watchIssues)
        items(data.issues, key = { "issue:${it.id}" }) { issue ->
            val reason = friendlyRoutineReason(issue.reason)
            if (issue.source.isNotEmpty()) HelmRow(titles[issue.source] ?: "Delivery", reason, Presence.Failed, null,
                selected = (selected as? ActiveDest.Chat)?.rootId == issue.source, { chat(issue.source) }, null, gutter = 0.dp)
            else {
                // There's nowhere to go for more, so all there is to do is here.
                val jobs = LocalContext.current.jobs
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    PresenceMark(Presence.Failed)
                    Column(Modifier.weight(1f)) {
                        Text("Delivery", style = HelmText.row, color = MaterialTheme.colorScheme.onSurface)
                        Text(reason, style = HelmText.rowMeta.tabular,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                            color = Presence.Failed.metaColor)
                    }
                    TextButton({ jobs.change { jobs.acknowledge(issue.id) } }, Modifier.heightIn(min = TouchMin)) { Text("Dismiss") }
                }
            }
        }
    }
    if (data.active.isNotEmpty()) {
        section("Active", data.active.size)
        fun runs(p: Plan) = p.id in list.running || p.state == JobState.Claimed
        plans(data.active, { p, _ -> if (runs(p)) Presence.Running else Presence.Idle }, { p, _, is24Hour ->
            if (runs(p)) "Running" else activeLine(p, data.lately[p.id]?.firstOrNull(), now, is24Hour = is24Hour)
        })
    }
    if (data.watching.isNotEmpty()) {
        section("Watching for chats", data.watching.size)
        watches(data.watching)
    }
    if (data.paused.isNotEmpty()) {
        item("paused") {
            DisclosureRow("Paused", pausedOpen, togglePaused, Modifier.padding(top = 8.dp), data.paused.size.toString())
        }
        if (pausedOpen) plans(data.paused, { _, _ -> Presence.Idle }, { p, access, is24Hour -> planStatus(p, null, access, is24Hour) })
    }
    if (data.ended.isNotEmpty()) {
        item("ended") {
            DisclosureRow("Ended", endedOpen, toggleEnded, Modifier.padding(top = 8.dp), data.ended.size.toString())
        }
        if (endedOpen) plans(data.ended, { _, _ -> Presence.Idle },
            { p, _, is24Hour -> endedLine(p, data.lately[p.id]?.firstOrNull(), now, is24Hour = is24Hour) })
    }
    if (data.results.isNotEmpty()) {
        section("Results")
        items(data.results.take(shownResults), key = { "result:${it.id}" }) { run ->
            val dest = ActiveDest.Result(run.job, run.id)
            val time = formatAgo(run.at, now, is24Hour = DateFormat.is24HourFormat(LocalContext.current))
            // A mark takes the place of the time.
            HelmRow(run.name, if (run.presence == Presence.Idle) run.line else "${run.line} · $time", run.presence, time,
                selected = selected == dest, { open(dest) }, null, gutter = 0.dp)
        }
        if (moreResults != null) item("more") { InlineAction("Show more results", onClick = moreResults) }
    }
}

/** A question or a failure, by itself. Failures in a row are one. */
@Composable
private fun NeedRow(group: Repeated<Occurrence>, list: JobList, selected: Boolean, open: (ActiveDest) -> Unit) {
    val ctx = LocalContext.current
    val jobs = ctx.jobs
    val t = group.latest
    val plan = list.plans.find { it.id == t.job }
    val retry = plan?.takeIf { t.state == TriggerState.Failed && it.wakeable && it.reason == null && it.id !in list.running }
    HelmRow(t.name, listOfNotNull(t.needDetail, pluralize(group.count, "run").takeIf { group.count > 1 },
        formatHumanTime(t.updated, is24Hour = DateFormat.is24HourFormat(ctx))).joinToString(" · "),
        t.need ?: Presence.NeedsYou, null, selected, { open(ActiveDest.Result(t.job, t.id)) }, null, gutter = 0.dp,
        extra = if (retry != null) ({
            TextButton({ jobs.changeRoutine(retry, "runNow") }, Modifier.heightIn(min = TouchMin)) { Text("Retry") }
        }) else null)
}

@Composable
private fun PlanRow(
    p: Plan, claim: String?, line: String, presence: Presence, lately: List<RoutineRun>, knownChats: Set<String>, selected: Boolean,
    open: (ActiveDest) -> Unit, chat: (String) -> Unit, delete: (Plan) -> Unit,
) {
    val jobs = LocalContext.current.jobs
    val dest = p.chatDestination(knownChats)
    var menu by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val actions = buildList<MenuAction> {
        if (dest != null) add(dest.actionLabel to { chat(dest.id) })
        if (claim == null && p.wakeable && p.reason == null) add("Run now" to { jobs.changeRoutine(p, "runNow") })
        if (p.canPause) add((if (claim != null) "Stop & pause" else "Pause") to { jobs.changeRoutine(p, "pause") })
        if (!p.state.terminal) add("End routine" to { jobs.changeRoutine(p, "end") })
    }
    Box {
        HelmRow(
            p.spec.name, line, presence, null, selected,
            { open(ActiveDest.Routine(p.id)) }, { menu = true }, gutter = 0.dp, longClickLabel = "Routine options",
            customActions = actions.map { (label, act) -> CustomAccessibilityAction(label) { act(); true } },
            extra = if (claim != null) ({
                LayerIconButton(R.drawable.ic_helm_stop, "Stop run for ${p.spec.name}", { jobs.stopCurrentRun(p.id, claim) })
            }) else if (lately.any { it.failed || it.missed }) ({ RunTicks(lately.reversed()) }) else null,
        )
        DropdownMenu(menu, { menu = false }) {
            actions.forEach { (label, act) -> DropdownMenuItem({ Text(label) }, { menu = false; act() }) }
            HorizontalDivider()
            DropdownMenuItem({ Text("Delete routine", color = MaterialTheme.colorScheme.error) }, { menu = false; deleting = true })
        }
    }
    if (deleting) ConfirmDeleteRoutine({ deleting = false }) { delete(p) }
}

@Composable
private fun WatchRow(watch: WatchView, title: String?, selected: Boolean, open: (ActiveDest) -> Unit, chat: (String) -> Unit) {
    val ctx = LocalContext.current
    val agent = ctx.agent
    val is24Hour = DateFormat.is24HourFormat(ctx)
    val now by produceState(System.currentTimeMillis(), watch) {
        while (true) {
            val at = System.currentTimeMillis()
            value = at
            // The row changes as its window opens, not up to a minute later.
            delay(watch.from?.minus(at)?.takeIf { it > 0 }?.coerceAtMost(60_000L) ?: 60_000L)
        }
    }
    var menu by remember { mutableStateOf(false) }
    val stop: MenuAction = watch.stopLabel to { agent.stopWatching(watch.chatId, watch.id); Unit }
    val actions = buildList<MenuAction> {
        add("Open chat" to { chat(watch.chatId) })
        if (watch.canCheckAt(now)) add("Check now" to { agent.watches.checkNow(watch.id); Unit })
        if (watch.renewable) add("Renew" to { agent.watches.renew(watch.id); Unit })
    }
    Box {
        // The chat's title goes last, since a long one may be cut off.
        HelmRow(
            watch.purpose, listOfNotNull(watch.watchStatusLine(now, is24Hour), title).joinToString(" · "),
            watch.watchSegment(now, is24Hour).presence, null, selected,
            { open(ActiveDest.Watch(watch.chatId, watch.id)) }, { menu = true }, gutter = 0.dp, longClickLabel = "Watch options",
            customActions = (actions + stop).map { (label, act) -> CustomAccessibilityAction(label) { act(); true } },
        )
        DropdownMenu(menu, { menu = false }) {
            actions.forEach { (label, act) -> DropdownMenuItem({ Text(label) }, { menu = false; act() }) }
            HorizontalDivider()
            DropdownMenuItem({ Text(stop.first, color = MaterialTheme.colorScheme.error) }, { menu = false; stop.second() })
        }
    }
}

@Composable
private fun AccessButton(p: Plan?, approve: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val jobs = ctx.jobs
    val packages = p?.packages.orEmpty()
    if (packages.isEmpty()) {
        approve()
        return
    }
    val checked by jobs.checked.collectAsState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var settingUp by remember(packages) { mutableStateOf(false) }
    val missing by produceState<List<String>?>(null, packages, checked) {
        value = packages.filter { pkg ->
            val status = jobs.notifications.notificationStatus(pkg, Scope.MATCH)
            status.optString("grant") != "ALLOWED" || status.optString("system") != "ON"
        }
    }
    when (missing?.isEmpty()) {
        true -> approve()
        null -> {
            val show by
                produceState(false) {
                    delay(120)
                    value = true
                }
            if (show) Detail("Checking Layer access…")
        }
        false ->
            FilledTonalButton(
                {
                    settingUp = true
                    scope.launch {
                        for (pkg in missing.orEmpty()) jobs.notifications.requestNotificationAccess(
                            pkg, Scope.MATCH, "Send matching text to Helm for this approved routine and its selected model")
                        runCatching { ctx.startActivity(LayerClient.accessIntent()) }
                            .onFailure { jobs.problem.value = "Install or update Layer, then retry" }
                        settingUp = false
                    }
                },
                enabled = !settingUp) {
                    Text(if (settingUp) "Opening…" else "Allow in Layer · ${missing.orEmpty().joinToString()}")
                }
    }
}

// ---- one routine ----

/** How many of a routine's runs show before the owner asks for the rest. */
private const val RUNS_SHOWN = 5

/** How it stands, what it did, and then what it's made of. One that's deleted still has the runs it left. */
@Composable
internal fun RoutinePane(
    selected: String,
    gutter: Dp,
    modifier: Modifier,
    back: () -> Unit,
    show: (RoutineDetail) -> Unit,
    openChat: (String) -> Unit,
    delete: (Plan) -> Unit,
    onPromoteSkill: (String, String) -> Unit = { _, _ -> },
) {
    val ctx = LocalContext.current
    val jobs = ctx.jobs
    val list by jobs.list.collectAsState()
    val wsRevision by jobs.workspaceRevision.collectAsState()
    val access by jobs.access.collectAsState()
    val heads by ctx.agent.list.collectAsState()
    val knownChats = remember(heads) { heads?.mapTo(mutableSetOf()) { it.id } }
    // Null until they've been read.
    val records by
        produceState<List<Record>?>(null, selected, list) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { jobs.history(selected) }
        }
    val snapshot by
        produceState<WorkspaceSnapshot?>(null, selected, wsRevision, list) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { jobs.workspace(selected) }
        }
    val workspace = snapshot ?: WorkspaceSnapshot(selected)
    val scratchEntries by
        produceState(emptyList<Pair<String, String>>(), selected, wsRevision, list) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { ctx.agent.routineScratchEntries(selected) }.getOrDefault(emptyList())
            }
        }
    val p = list.plans.find { it.id == selected }
    val claim = list.running[selected]
    val timeline = remember(list.triggers, records, selected) {
        routineTimeline(list.triggers.filter { it.job == selected }, records.orEmpty())
    }
    var allRuns by rememberSaveable(selected) { mutableStateOf(false) }
    var setupOpen by rememberSaveable(selected) { mutableStateOf(false) }
    var workspaceOpen by rememberSaveable(selected) { mutableStateOf(false) }
    var scratchOpen by rememberSaveable(selected) { mutableStateOf(false) }
    var pickingTriage by remember(selected) { mutableStateOf(false) }
    var clearingScratch by remember(selected) { mutableStateOf(false) }
    var resettingWorkspace by remember(selected) { mutableStateOf(false) }
    if (p != null && pickingTriage) {
        RoutineTriagePickerDialog(workspace, onDismiss = { pickingTriage = false }) { chosen ->
            pickingTriage = false
            jobs.change { jobs.setWorkspaceTriage(p.id, chosen, "Owner") }
        }
    }
    if (p != null && clearingScratch) {
        AlertDialog(
            onDismissRequest = { clearingScratch = false },
            title = { Text("Clear working data?") },
            text = { Text("Erase saved scratch keys for ${p.spec.name}. Playbook and files stay.") },
            confirmButton = {
                TextButton({
                    clearingScratch = false
                    jobs.change {
                        ctx.agent.clearRoutine(p.id)
                        jobs.workspaceRevision.value++
                    }
                }) { Text("Clear", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton({ clearingScratch = false }) { Text("Cancel") } },
        )
    }
    if (p != null && resettingWorkspace) {
        AlertDialog(
            onDismissRequest = { resettingWorkspace = false },
            title = { Text("Reset workspace?") },
            text = { Text("Delete the playbook, helper files, working data, automatic check, and Linux workspace for ${p.spec.name}.") },
            confirmButton = {
                TextButton({
                    resettingWorkspace = false
                    jobs.change { jobs.resetWorkspace(p.id) }
                }) { Text("Reset", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton({ resettingWorkspace = false }) { Text("Cancel") } },
        )
    }
    val state = rememberLazyListState()
    val is24Hour = DateFormat.is24HourFormat(ctx)
    var deleting by remember(selected) { mutableStateOf(false) }
    if (deleting && p != null) ConfirmDeleteRoutine({ deleting = false }) { delete(p) }
    fun LazyListScope.runs() {
        item("runs-header") {
            SectionHeader("Runs", runLogSummary(timeline.flatMap { it.runs }).takeIf { timeline.isNotEmpty() }, topPad = 24.dp)
        }
        if (timeline.isEmpty()) item("no-runs") {
            Detail(if (claim != null) "The first run is on now" else if (records == null) "Loading…" else "No runs yet")
        }
        items(if (allRuns) timeline else timeline.take(RUNS_SHOWN), key = { "run:${it.latest.id}" }) { group ->
            var open by rememberSaveable(group.latest.id) { mutableStateOf(false) }
            val run = group.latest
            OutcomeRow(run, group.count, formatHumanTime(run.at, is24Hour = is24Hour)) {
                if (group.count == 1) show(RoutineDetail.Trigger(run.id)) else open = !open
            }
            if (open && group.count > 1) for (each in group.runs) key(each.id) {
                OutcomeRow(each, 1, formatDiagnosticTime(each.at, is24Hour = is24Hour), Modifier.padding(start = 16.dp)) {
                    show(RoutineDetail.Trigger(each.id))
                }
            }
        }
        if (!allRuns && timeline.size > RUNS_SHOWN) item("all-runs") { InlineAction("Show all") { allRuns = true } }
    }
    Column(modifier.navigationBarsPadding()) {
        DetailBar(p?.spec?.name ?: timeline.firstOrNull()?.latest?.name ?: "Routine", gutter, null, back, scrolled = { state.canScrollBackward },
            actions = buildList {
                if (p != null) {
                    p.chatDestination(knownChats)?.let { add(it.actionLabel to { openChat(it.id) }) }
                    if (claim != null && p.canPause) add("Stop & pause" to { jobs.changeRoutine(p, "pause") })
                }
            },
            destructive = buildList {
                if (p != null) {
                    if (p.spec.recurring && scratchEntries.isNotEmpty()) add("Clear working data" to { clearingScratch = true })
                    if (p.spec.recurring && (!workspace.isEmpty || scratchEntries.isNotEmpty())) add("Reset workspace" to { resettingWorkspace = true })
                    if (p.canPause) add("End routine" to { jobs.changeRoutine(p, "end") })
                    if (p.state != JobState.Finished) add("Delete routine" to { deleting = true })
                }
            })
        LazyColumn(Modifier.fillMaxWidth(), state, contentPadding = PaddingValues(gutter, 8.dp, gutter, 24.dp)) {
            if (p == null) {
                if (!list.loaded) return@LazyColumn
                if (timeline.isNotEmpty()) {
                    item("deleted") { Detail("This routine was deleted. Its past runs are still here.") }
                    runs()
                } else if (records != null) item("gone") { Detail("Routine no longer available") }
            } else {
                val destination = p.chatDestination(knownChats)
                val stopped = p.active && claim == null &&
                    list.history.firstOrNull { it.job == p.id && it.revision == p.revision }?.result?.kind == ResultKind.Stopped
                item("definition:${p.id}") {
                    val now by produceState(System.currentTimeMillis(), p.next) {
                        while (true) { value = System.currentTimeMillis(); delay(15_000) }
                    }
                    val due = p.nextDue.takeIf { p.active && !p.spec.phased }
                    HelmCard {
                        Text(when {
                            claim != null -> p.activePhase?.let { "Running · $it" } ?: "Running"
                            p.spec.phased -> p.phaseStatus(now, is24Hour)
                            !p.active -> p.state.label
                            due != null -> nextRunIn(due, now)
                            p.notification != null -> "Listening for notifications"
                            else -> p.state.label
                        }, style = MaterialTheme.typography.headlineSmall.tabular)
                        Detail(listOfNotNull(p.spec.rhythm(is24Hour), due?.let { formatHumanTime(it, now, is24Hour = is24Hour) }).joinToString(" · "))
                        if (stopped) Detail("You stopped the last run")
                        p.reason?.let { Detail(friendlyRoutineReason(it)) }
                        if (p.notification != null) Detail("${pluralize(p.matches, "match", "matches")} · ${p.suppressed} suppressed")
                        if (p.failures >= 3 && p.reason == null) Detail("Paused after ${p.failures} failed runs.")
                        Actions(p, claim, access, p.spec.chatId != null && destination == null) { deleting = true }
                    }
                }
                runs()
                item("setup:${p.id}") {
                    DisclosureRow("Setup", setupOpen, { setupOpen = !setupOpen }, Modifier.padding(top = 12.dp), summary = p.spec.modelName)
                    if (setupOpen) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        // Its chat is in the bar above.
                        SetupDetails(p.spec)
                        if (p.spec.code == null && workspace.triage != null) Detail("Automatic check · ${workspace.triage}")
                        if (p.spec.phased) {
                            val recent = list.transitions.filter { it.job == p.id }.take(5)
                            if (recent.isNotEmpty()) Detail("Recent transitions")
                            recent.forEach { Detail(formatHumanTime(it.at, is24Hour = is24Hour) + " · " + it.description()) }
                        }
                    }
                }
                routineWorkspaceItems(
                    plan = p,
                    workspace = workspace,
                    scratchEntries = scratchEntries,
                    workspaceOpen = workspaceOpen,
                    onToggleWorkspace = { workspaceOpen = !workspaceOpen },
                    scratchOpen = scratchOpen,
                    onToggleScratch = { scratchOpen = !scratchOpen },
                    onEditPlaybook = { show(RoutineDetail.Playbook) },
                    onOpenFile = { path -> show(if (path == null) RoutineDetail.NewFile else RoutineDetail.File(path)) },
                    onSelectTriage = { pickingTriage = true },
                    onPromoteSkill = {
                        jobs.scope.launch {
                            val files = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { jobs.workspaceFiles(p.id) }
                            val body = buildPromotedSkillBody(p.spec.name, workspace.playbook, files)
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                onPromoteSkill(p.spec.name, body)
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun ConfirmDeleteRoutine(dismiss: () -> Unit, delete: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Delete routine?") },
        text = { Text("Stops this routine and removes its schedule. Its chats stay. Past results stay in search.") },
        confirmButton = {
            TextButton({ dismiss(); delete() }) {
                Text("Delete routine", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } },
    )
}

/** While it runs, stopping the run is the one thing to do here. Pausing too is in the bar's menu. */
@Composable
private fun Actions(plan: Plan, claim: String?, access: Boolean, missingChat: Boolean, delete: () -> Unit) {
    val jobs = LocalContext.current.jobs
    val paused = plan.state == JobState.Paused
    val ended = plan.state == JobState.Finished
    val restart = ended && plan.spec.recurring
    val blocked = plan.requiresExactAlarm && !access
    val linked = !missingChat && plan.reason != "Linked chat deleted"
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (blocked && (plan.state.canRun || restart)) AlarmAccess()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (claim != null) {
                Button({ jobs.stopCurrentRun(plan.id, claim) }, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Stop run") }
                return@Row
            }
            when {
                (paused || restart) && linked && !blocked -> Box(Modifier.weight(1f)) {
                    AccessButton(plan) {
                        Button({ jobs.changeRoutine(plan, if (restart) "add" else "resume") }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(when {
                                restart -> "Restart"
                                plan.reason == "Review access" -> "Approve & resume"
                                else -> "Resume"
                            })
                        }
                    }
                }
                plan.wakeable && linked && plan.reason != "Review access" ->
                    Button({ jobs.changeRoutine(plan, "runNow") }, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Run now") }
            }
            when {
                plan.canPause -> Button({ jobs.changeRoutine(plan, "pause") }, Modifier.weight(1f).heightIn(min = 48.dp), colors = neutralColors()) { Text("Pause") }
                paused -> Button({ jobs.changeRoutine(plan, "end") }, Modifier.weight(1f).heightIn(min = 48.dp), colors = neutralColors()) { Text("End routine") }
                ended -> Button(delete, Modifier.weight(1f).heightIn(min = 48.dp), colors = neutralColors()) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

/** A run where its routine is known: what came of it goes first. */
@Composable
private fun OutcomeRow(run: RoutineRun, count: Int, time: String, modifier: Modifier = Modifier, open: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth().clickable(onClick = open).heightIn(min = 48.dp).padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(run.outcome, style = MaterialTheme.typography.bodyMedium.tabular, maxLines = 3, overflow = TextOverflow.Ellipsis,
                color = if (run.muted) scheme.onSurfaceVariant else scheme.onSurface)
            val meta = listOfNotNull(run.state.takeIf(String::isNotBlank), pluralize(count, "run").takeIf { count > 1 },
                run.trigger?.phase, time).joinToString(" · ")
            Text(meta, style = MaterialTheme.typography.labelSmall.tabular,
                color = if (run.presence == Presence.Idle) LocalLayerSignals.current.ink3 else run.presence.metaColor)
        }
        if (run.presence != Presence.Idle) PresenceMark(run.presence)
    }
}

// ---- one run ----

/**
 * What came of a run, beside its routine or by itself. By itself it has [openRoutine]. A run that's only in the log, of
 * a deleted routine or from before triggers were kept, shows what the log has. [openChat] also gets the trigger that a
 * reply there goes on with, if there is one.
 */
@Composable
internal fun RunPane(
    job: String,
    id: String,
    gutter: Dp,
    modifier: Modifier,
    back: () -> Unit,
    openChat: (String, String?) -> Unit,
    openRoutine: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val jobs = ctx.jobs
    val list by jobs.list.collectAsState()
    val heads by ctx.agent.list.collectAsState()
    val is24Hour = DateFormat.is24HourFormat(ctx)
    val t = list.triggers.find { it.id == id }
    val state = rememberLazyListState()
    val events by
        produceState(emptyList<TriggerEvent>(), t?.version) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { jobs.timeline(id) }
        }
    // Null until the log has been read, and then what it has of this run, if anything.
    val logged by
        produceState<List<Record>?>(null, job, id, list) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { jobs.history(job).filter { it.id == id } }
        }
    val record = logged?.firstOrNull()
    val findings = remember(events) { extractTriggerFindings(events) }
    val fullSummary = remember(t, events) { t?.let { triggerFullSummary(it, events) }.orEmpty() }
    var technicalOpen by rememberSaveable(id) { mutableStateOf(false) }
    var closing by remember(t?.version) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var pendingLabel by remember { mutableStateOf("") }
    fun close(current: Occurrence, disposition: TriggerState) {
        pendingLabel = if (disposition == TriggerState.Resolved) "Resolving…" else "Dismissing…"
        closing =
            jobs.scope.launch {
                // Never re-open a committed disposition or prolong active execution authority.
                if (current.state.attention) delay(5000)
                runCatching { jobs.closeTrigger(current, disposition) }.onFailure(jobs::failed)
                closing = null
            }
    }
    var reply by rememberSaveable { mutableStateOf("") }
    var composing by rememberSaveable { mutableStateOf(false) }
    BackHandler(composing && t?.chat == null) { composing = false }
    val claim = list.running[job]
    val loading = !list.loaded || t == null && logged == null
    Column(modifier.navigationBarsPadding()) {
        DetailBar(t?.name ?: record?.name ?: "Result", gutter,
            t?.let { triggerStateLabel(it.state) } ?: record?.result?.kind?.label ?: "Loading…".takeIf { loading }, back,
            actions = if (openRoutine == null) emptyList() else listOf("Open routine" to openRoutine),
            scrolled = { state.canScrollBackward })
        LazyColumn(Modifier.fillMaxWidth(), state, contentPadding = PaddingValues(gutter, 8.dp, gutter, 24.dp)) {
            if (t == null) {
                if (record != null) item("record") {
                    HelmCard {
                        SelectionContainer { Text(record.result.text.ifBlank { "No output" }, style = MaterialTheme.typography.bodyLarge) }
                        Detail(formatHumanTime(record.at, is24Hour = is24Hour))
                    }
                    FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (record.result.kind == ResultKind.Running && claim != null)
                            FilledTonalButton({ jobs.stopCurrentRun(job, claim) }) { Text("Stop run") }
                        record.result.chat?.takeIf { chat -> heads?.any { it.id == chat } == true }?.let { chat ->
                            OutlinedButton({ openChat(chat, null) }) { Text("Open chat") }
                        }
                    }
                } else if (!loading) item("gone") { Detail("Result no longer available") }
                return@LazyColumn
            }
            val extraRecordText = record?.result?.text?.trim()
                ?.takeIf { it.isNotBlank() && it != fullSummary && it != t.summary }
            item("summary") {
                HelmCard {
                    t.phase?.let { Detail("Phase · $it") }
                    if (fullSummary.isNotBlank()) {
                        SelectionContainer { Text(fullSummary, style = MaterialTheme.typography.bodyLarge) }
                    }
                    if (extraRecordText != null) {
                        SelectionContainer { Detail(extraRecordText) }
                    }
                    Detail(formatHumanTime(t.updated, is24Hour = is24Hour))
                }
                FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val pending = closing
                    if (pending != null) {
                        Column(Modifier.heightIn(min = 48.dp), verticalArrangement = Arrangement.Center) { Detail(pendingLabel) }
                        if (t.state.attention)
                            TextButton({
                                pending.cancel()
                                closing = null
                            }) {
                                Text("Undo")
                            }
                    } else {
                        val working = t.state.executing
                        if (working && claim != null) {
                            FilledTonalButton({ jobs.stopCurrentRun(t.job, claim) }) { Text("Stop run") }
                        }
                        val canReply = claim == null && list.plans.any { it.canContinue(t) }
                        if (canReply && (!composing || t.chat != null))
                            FilledTonalButton({ t.chat?.let { openChat(it, t.id) } ?: run { composing = true } }) { Text("Reply in chat") }
                        else if (!canReply) t.chat?.let { OutlinedButton({ openChat(it, t.id) }) { Text("Open chat") } }
                        if (!working && !t.state.closed) {
                            OutlinedButton({ close(t, TriggerState.Resolved) }) { Text("Resolve") }
                            TextButton({ close(t, TriggerState.Dismissed) }) { Text("Dismiss") }
                        }
                    }
                }
                if (composing && closing == null && t.chat == null && t.state.attention) {
                    OutlinedTextField(reply, { reply = it }, Modifier.fillMaxWidth().padding(top = 8.dp), label = { Text("Your reply") })
                    FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            {
                                val text = reply
                                composing = false
                                reply = ""
                                jobs.change { jobs.continueTrigger(t, Ask(newId(), text, emptyList(), How.NEXT)) }
                            },
                            enabled = reply.isNotBlank(),
                        ) {
                            Text("Send")
                        }
                        TextButton({ composing = false; reply = "" }) { Text("Cancel") }
                    }
                }
            }
            val showFindings = findings.size > 1 || findings.any { it.fields.isNotEmpty() }
            if (showFindings) {
                item("findings-header") { SectionHeader("Findings", findings.size.toString(), topPad = 20.dp) }
                items(findings, key = { "finding:${it.seq}" }) { f ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                f.headline.ifBlank { triggerEventLabel(f.kind) },
                                Modifier.weight(1f).alignByBaseline(),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                formatHumanTime(f.at, is24Hour = is24Hour),
                                Modifier.alignByBaseline(),
                                style = MaterialTheme.typography.labelSmall.tabular,
                                color = LocalLayerSignals.current.ink3,
                            )
                        }
                        f.fields.forEach { (label, value) ->
                            SelectionContainer { Detail("$label · $value") }
                        }
                    }
                }
            }
            if (events.isNotEmpty()) {
                item("technical-toggle") {
                    DisclosureRow(
                        title = "Technical details",
                        expanded = technicalOpen,
                        onToggle = { technicalOpen = !technicalOpen },
                        modifier = Modifier.padding(top = 16.dp),
                        summary = pluralize(events.size, "event"),
                    )
                }
            }
            if (technicalOpen) {
                items(events, key = { "event:${it.seq}" }) { e ->
                    Column(Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            formatDiagnosticTime(e.at, is24Hour = is24Hour) + " · " + e.actor + " · " + triggerEventLabel(e.kind),
                            style = MaterialTheme.typography.bodyMedium.tabular,
                        )
                        e.data?.let { raw ->
                            SelectionContainer {
                                Text(raw, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun RoutineInspector(
    job: String, detail: RoutineDetail, gutter: Dp, modifier: Modifier, back: () -> Unit,
    openChat: (String, String?) -> Unit,
) {
    val jobs = LocalContext.current.jobs
    val list by jobs.list.collectAsState()
    if (detail is RoutineDetail.Trigger) {
        RunPane(job, detail.id, gutter, modifier, back, openChat)
        return
    }
    val path = (detail as? RoutineDetail.File)?.path
    val revision by jobs.workspaceRevision.collectAsState()
    val data by produceState<Pair<WorkspaceSnapshot, RoutineFile?>?>(null, revision, list) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            jobs.workspace(job) to path?.let { jobs.workspaceFile(job, it) }
        }
    }
    val snapshot = data
    when {
        snapshot == null -> Column(modifier) {
            DetailBar(path ?: if (detail == RoutineDetail.Playbook) "Playbook" else "New file", gutter, "Loading…", back)
        }
        detail == RoutineDetail.Playbook -> RoutinePlaybookEditor(job, snapshot.first, gutter, modifier, back)
        else -> RoutineFileEditor(job, path, snapshot.second, snapshot.first.triage, gutter, modifier, back)
    }
}
