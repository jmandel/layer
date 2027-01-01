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

private val JobSpec.modelLine: String get() {
    val name = model.label.ifBlank { model.modelId ?: "Auto" }
    return if (triage) "Script + $name" else if (code != null) "Script · $name" else name
}

/** What it runs with. */
@Composable
private fun SetupDetails(
    spec: JobSpec, preview: Boolean = false, inOriginChat: Boolean = false,
    destination: ChatDestination? = null, openChat: ((String) -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    var expanded by rememberSaveable(spec) { mutableStateOf(false) }
    if (spec.phased) {
        var showing by rememberSaveable(spec) { mutableStateOf(preview) }
        DisclosureRow(title = "Phases · starts in ${spec.initialPhase}", expanded = showing, onToggle = { showing = !showing })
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

@Composable
private fun WorkRow(title: String, detail: String, open: () -> Unit) =
    HelmRow(title, detail, Presence.Idle, null, selected = false, open, null, gutter = 0.dp)

/** The last few runs, oldest first. Only what went wrong stands out. */
@Composable
private fun RunTicks(runs: List<Record>) {
    val scheme = MaterialTheme.colorScheme
    val failed = runs.count { it.result.kind == ResultKind.Failed || it.result.kind == ResultKind.Missed }
    Canvas(Modifier.width((runs.size * 5).dp).height(14.dp).semantics {
        contentDescription = "Last ${pluralize(runs.size, "run")}" + if (failed > 0) ", $failed failed" else ""
    }) {
        val step = size.width / runs.size
        runs.forEachIndexed { i, run ->
            val bad = run.result.kind == ResultKind.Failed || run.result.kind == ResultKind.Missed
            val x = step * (i + .5f)
            val top = if (bad) 0f else size.height * .3f
            drawLine(if (bad) scheme.error else scheme.outline, Offset(x, top), Offset(x, size.height - top), 2.dp.toPx(), StrokeCap.Round)
        }
    }
}

internal fun planStatus(
    p: Plan,
    last: Record?,
    issue: Attention?,
    blocked: Boolean,
    now: Long = System.currentTimeMillis(),
    is24Hour: Boolean = false,
): String {
    if (p.spec.phased) {
        val reason = p.reason ?: issue?.reason ?: "Grant alarm access".takeIf { blocked && p.active && p.requiresExactAlarm }
        return if (reason != null) "[${p.activePhase}] ${friendlyRoutineReason(reason)}" else p.phaseStatus(now, is24Hour)
    }
    if (p.state == JobState.Claimed) return "Running"
    if (p.state == JobState.Failed) return listOfNotNull("Failed", p.reason).joinToString(" · ")
    if (p.outcome == "Cancelled") return "Stopped by owner"
    p.reason?.let { return friendlyRoutineReason(it) }
    issue?.let { return friendlyRoutineReason(it.reason) }
    if (p.state == JobState.Paused && p.failures >= 3) return "Paused after ${p.failures} failures"
    if (blocked && p.active && p.requiresExactAlarm) return "Grant alarm access"
    val cadence = formatCadence(p.spec, is24Hour = is24Hour)
    if (!p.active) return "${p.state.label} · $cadence"
    val failureLabel = if (last == null || last.result.kind == ResultKind.Failed) "Last run failed" else "Previous run failed"
    if (p.notification != null) {
        val base = "$cadence · ${pluralize(p.matches, "match", "matches")}"
        return if (p.failures > 0) "$failureLabel · $base" else base
    }
    val formatted = formatHumanTime(p.next, now, is24Hour = is24Hour)
    val next = "next $formatted"
    return if (p.failures > 0) "$failureLabel · $next" else "$cadence · $next"
}

internal fun androidx.compose.foundation.lazy.LazyListScope.routineItems(
    data: Dashboard?,
    list: JobList,
    query: String,
    runsOpen: Boolean,
    toggleRuns: () -> Unit,
    endedOpen: Boolean,
    toggleEnded: () -> Unit,
    onOpen: (ActiveDest.Routine) -> Unit,
    onOpenWatch: (WatchView) -> Unit,
    chat: (String) -> Unit,
    newChat: () -> Unit,
    more: (() -> Unit)?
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
    val knownChats = titles.keys
    fun section(label: String, summary: String? = null) =
        item("section:$label") { SectionHeader(label, summary) }
    val issuesById = list.issues.associateBy { it.id }
    val attentionIds = data.attention.mapTo(mutableSetOf()) { it.id }
    fun plans(rows: List<Plan>) {
        items(rows, key = { "plan:${it.id}" }) { p ->
            val ctx = LocalContext.current
            val is24Hour = DateFormat.is24HourFormat(ctx)
            val last = list.history.firstOrNull { it.job == p.id }
            val claim = list.running[p.id]
            val status = if (claim != null) "Running" else planStatus(p, last, issuesById[p.id], p.id in attentionIds, is24Hour = is24Hour)
            val dest = p.chatDestination(knownChats)
            val jobs = ctx.jobs
            val access by jobs.access.collectAsState()
            var menu by remember { mutableStateOf(false) }
            var deleting by remember { mutableStateOf(false) }
            val actions = buildList<MenuAction> {
                if (dest != null) add(dest.actionLabel to { chat(dest.id) })
                if (claim == null && p.wakeable && p.reason == null) add("Run now" to { jobs.changeRoutine(p, "runNow"); Unit })
                if (p.canPause) add((if (claim != null) "Stop & pause" else "Pause") to { jobs.changeRoutine(p, "pause"); Unit })
                if (!p.state.terminal) add("End routine" to { jobs.changeRoutine(p, "end"); Unit })
            }
            val recent = remember(list.history, p.id) { list.history.filter { it.job == p.id && it.result.kind != ResultKind.Running }.take(8).reversed() }
            Box {
                HelmRow(
                    p.spec.name, status, p.presence(claim != null, issuesById[p.id], access), null, selected = false,
                    { onOpen(ActiveDest.Routine(p.id)) }, { menu = true }, gutter = 0.dp, longClickLabel = "Routine options",
                    customActions = actions.map { (label, act) -> CustomAccessibilityAction(label) { act(); true } },
                    extra = if (claim != null) ({
                        LayerIconButton(R.drawable.ic_helm_stop, "Stop run for ${p.spec.name}", { jobs.stopCurrentRun(p.id, claim) })
                    }) else if (recent.isNotEmpty()) ({ RunTicks(recent) }) else null,
                )
                DropdownMenu(menu, { menu = false }) {
                    actions.forEach { (label, act) -> DropdownMenuItem({ Text(label) }, { menu = false; act() }) }
                    HorizontalDivider()
                    DropdownMenuItem({ Text("Delete routine", color = MaterialTheme.colorScheme.error) }, { menu = false; deleting = true })
                }
            }
            if (deleting) ConfirmDeleteRoutine(p, { deleting = false }) {}
        }
    }
    if (data.empty)
        item("empty") {
            Column(Modifier.padding(vertical = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (query.isBlank()) {
                    Detail("Try asking Helm to check the weather every morning.")
                    FilledTonalButton(newChat) { Text("New chat") }
                } else Detail("No matching routines, chats or runs")
            }
        }
    if (data.running.isNotEmpty()) {
        section("Running", data.running.size.toString())
        plans(data.running)
    }
    if (data.needsAttention) {
        val waiting = joinFailures(data.needsOwner, list.triggers)
        val count = waiting.size + data.proposals.size + data.issues.size + data.handoffs.size + data.attention.size
        section("Needs attention", count.toString())
        items(waiting, key = { "trigger:${it.latest.id}" }) { group ->
            val ctx = LocalContext.current
            val t = group.latest
            val open = { onOpen(ActiveDest.Routine(t.job, RoutineDetail.Trigger(t.id))) }
            HelmRow(t.name, listOfNotNull(t.needDetail, pluralize(group.count, "run").takeIf { group.count > 1 },
                formatHumanTime(t.updated, is24Hour = DateFormat.is24HourFormat(ctx))).joinToString(" · "),
                t.need ?: Presence.NeedsYou, null, selected = false, open, null, gutter = 0.dp)
            if (t.state == TriggerState.Failed) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val plan = list.plans.find { it.id == t.job }
                if (plan != null && plan.wakeable && plan.reason == null && plan.id !in list.running)
                    InlineAction("Retry") { ctx.jobs.changeRoutine(plan, "runNow") }
                InlineAction("Review", onClick = open)
            }
        }
        items(data.proposals, key = { "proposal:${it.token}" }) { JobCard(it, chat) }
        items(data.handoffs, key = { "handoff:$it" }) { id ->
            WorkRow(titles[id] ?: "On your phone", "Return control or retry") { chat(id) }
        }
        items(data.issues, key = { "issue:${it.id}" }) { issue ->
            val jobs = LocalContext.current.jobs
            WorkRow(titles[issue.source] ?: "Delivery", friendlyRoutineReason(issue.reason)) {
                if (issue.source.isNotEmpty()) chat(issue.source) else jobs.change { jobs.acknowledge(issue.id) }
            }
        }
        plans(data.attention)
    }
    if (data.open.isNotEmpty()) {
        section("Open", data.open.size.toString())
        items(data.open, key = { "trigger:${it.id}" }) { TriggerRow(it, onOpen) }
    }
    if (data.watching.isNotEmpty()) {
        section("Watching", data.watching.size.toString())
        items(data.watching, key = { "watch:${it.id}" }) { watch ->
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
                if (watch.canCheckAt(now)) add("Check now" to { agent.watches.checkNow(watch.id) })
                if (watch.renewable) add("Renew" to { agent.watches.renew(watch.id) })
            }
            Box {
                // The chat's title goes last, since a long one may be cut off.
                HelmRow(
                    watch.purpose, listOfNotNull(watch.watchStatusLine(now, is24Hour), titles[watch.chatId]).joinToString(" · "),
                    watch.watchSegment(now, is24Hour).presence, null, selected = false,
                    { onOpenWatch(watch) }, { menu = true }, gutter = 0.dp, longClickLabel = "Watch options",
                    customActions = (actions + stop).map { (label, act) -> CustomAccessibilityAction(label) { act(); true } },
                )
                DropdownMenu(menu, { menu = false }) {
                    actions.forEach { (label, act) -> DropdownMenuItem({ Text(label) }, { menu = false; act() }) }
                    HorizontalDivider()
                    DropdownMenuItem({ Text(stop.first, color = MaterialTheme.colorScheme.error) }, { menu = false; stop.second() })
                }
            }
        }
    }
    if (data.active.isNotEmpty()) {
        section("Active routines", data.active.size.toString())
        plans(data.active)
    }
    if (data.paused.isNotEmpty()) {
        section("Paused", data.paused.size.toString())
        plans(data.paused)
    }
    if (data.recent.isNotEmpty()) {
        section("Recent", data.recent.sumOf { it.size }.toString())
        items(data.recent, key = { "recent:${it.first().id}" }) { group ->
            val first = group.first()
            val ctx = LocalContext.current
            val is24Hour = DateFormat.is24HourFormat(ctx)
            var expanded by rememberSaveable(first.id) { mutableStateOf(false) }
            if (group.size > 1) {
                DisclosureRow(
                    title = first.name,
                    expanded = expanded,
                    onToggle = { expanded = !expanded },
                    summary = "${pluralize(group.size, "quiet resolution")} · ${formatAgo(first.updated, is24Hour = is24Hour)}",
                )
            }
            if (group.size == 1 || expanded) group.forEach { TriggerRow(it, onOpen) }
        }
    }
    if (data.runs.isNotEmpty()) {
        section("History")
        val allRuns = data.runs.flatten()
        item("runsToggle") {
            DisclosureRow(
                title = "Run log",
                expanded = runsOpen,
                onToggle = toggleRuns,
                summary = runLogSummary(allRuns),
            )
        }
        if (runsOpen) {
            item("retained") { Detail("Up to 30 completed runs per routine") }
            items(data.runs, key = { "record:${it.first().id}" }) { group ->
                var expanded by rememberSaveable(group.first().id) { mutableStateOf(false) }
                if (group.size > 1) {
                    DisclosureRow(
                        title = pluralize(group.size, "quiet run"),
                        expanded = expanded,
                        onToggle = { expanded = !expanded },
                    )
                }
                if (group.size == 1 || expanded)
                    group.forEach { r ->
                        key(r.id) {
                            val ctx = LocalContext.current
                            val is24Hour = DateFormat.is24HourFormat(ctx)
                            var show by rememberSaveable(r.id) { mutableStateOf(false) }
                            WorkRow(r.name, r.result.kind.label + " · " + formatAgo(r.at, is24Hour = is24Hour)) { show = !show }
                            if (show) {
                                Detail(r.result.text.ifBlank { "No output" })
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    r.result.chat?.takeIf { it in knownChats }?.let { id -> InlineAction("Open chat") { chat(id) } }
                                    if (list.plans.any { it.id == r.job }) InlineAction("Open routine") { onOpen(ActiveDest.Routine(r.job)) }
                                }
                            }
                        }
                    }
            }
            if (more != null) item("more") { InlineAction("Load older runs", onClick = more) }
        }
    }
    if (data.ended.isNotEmpty()) {
        item("endedToggle") {
            DisclosureRow("Ended", endedOpen, toggleEnded, summary = data.ended.size.toString())
        }
        if (endedOpen) plans(data.ended)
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

@Composable
internal fun RoutinePane(
    selected: String,
    gutter: Dp,
    modifier: Modifier,
    back: () -> Unit,
    show: (RoutineDetail) -> Unit,
    openChat: (String) -> Unit,
    onPromoteSkill: (String, String) -> Unit = { _, _ -> },
) {
    val ctx = LocalContext.current
    val jobs = ctx.jobs
    val list by jobs.list.collectAsState()
    val wsRevision by jobs.workspaceRevision.collectAsState()
    val access by jobs.access.collectAsState()
    val heads by ctx.agent.list.collectAsState()
    val knownChats = remember(heads) { heads?.mapTo(mutableSetOf()) { it.id } }
    val records by
        produceState(emptyList<Record>(), selected, list) {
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
    val triggers = remember(list.triggers, p?.id) { if (p == null) emptyList() else list.triggers.filter { it.job == p.id } }
    val timeline = remember(triggers, records) { routineTimeline(triggers, records) }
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
    var deleting by remember(selected) { mutableStateOf(false) }
    if (deleting && p != null) ConfirmDeleteRoutine(p, { deleting = false }, back)
    Column(modifier.navigationBarsPadding()) {
        DetailBar(p?.spec?.name ?: "Routine", gutter, null, back, scrolled = { state.canScrollBackward },
            actions = p?.chatDestination(knownChats)?.let { listOf(it.actionLabel to { openChat(it.id) }) }.orEmpty(),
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
                if (list.loaded) item { Detail("Routine no longer available") }
            } else {
                val destination = p.chatDestination(knownChats)
                val is24Hour = DateFormat.is24HourFormat(ctx)
                val stopped = p.active && claim == null &&
                    list.history.firstOrNull { it.job == p.id && it.revision == p.revision }?.result?.kind == ResultKind.Stopped
                item("definition:${p.id}") {
                    val now by produceState(System.currentTimeMillis(), p.next) {
                        while (true) { value = System.currentTimeMillis(); delay(15_000) }
                    }
                    val due = p.next.takeIf { p.active && !p.spec.phased && p.notification == null && it > 0 }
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
                item("setup:${p.id}") {
                    val tools = Tools.Group.entries.count { it !in p.spec.off }
                    DisclosureRow("Setup", setupOpen, { setupOpen = !setupOpen }, Modifier.padding(top = 12.dp), summary = listOfNotNull(
                        p.spec.modelLine, if (tools == 0) "no optional tools" else pluralize(tools, "tool"),
                        routineThreadLabel(p.spec).takeIf(String::isNotBlank)?.replaceFirstChar(Char::lowercase)).joinToString(" · "))
                    if (setupOpen) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SetupDetails(p.spec, destination = destination, openChat = openChat)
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
                item("runs-header") { SectionHeader("Runs", runLogSummary(records).takeIf { records.isNotEmpty() }, topPad = 24.dp) }
                if (timeline.isEmpty()) item("no-runs") { Detail(if (claim != null) "The first run is on now" else "No runs yet") }
                items(timeline, key = { "run:${it.latest.id}" }) { group ->
                    var open by rememberSaveable(group.latest.id) { mutableStateOf(false) }
                    val run = group.latest
                    OutcomeRow(run, group.count, formatHumanTime(run.at, is24Hour = is24Hour)) {
                        run.trigger?.takeIf { group.count == 1 }?.let { show(RoutineDetail.Trigger(it.id)) } ?: run { open = !open }
                    }
                    if (open) for (each in group.runs) key(each.id) {
                        if (group.count > 1 && each.trigger != null) OutcomeRow(each, 1, formatDiagnosticTime(each.at, is24Hour = is24Hour), Modifier.padding(start = 16.dp)) {
                            show(RoutineDetail.Trigger(each.id))
                        } else each.record?.let { r ->
                            Column(Modifier.fillMaxWidth().padding(start = 16.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Detail(r.result.kind.label + " · " + formatDiagnosticTime(r.at, is24Hour = is24Hour))
                                SelectionContainer { Text(r.result.text.ifBlank { "No output" }, style = MaterialTheme.typography.bodyMedium) }
                                distinctRecordChat(r.result.chat, destination)?.takeIf { knownChats == null || it in knownChats }?.let { id ->
                                    InlineAction("Open chat") { openChat(id) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConfirmDeleteRoutine(plan: Plan, dismiss: () -> Unit, back: () -> Unit) {
    val jobs = LocalContext.current.jobs
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Delete routine?") },
        text = { Text("Stops this routine and removes its schedule. Chats and run history stay.") },
        confirmButton = {
            TextButton({
                dismiss()
                jobs.changeRoutine(plan, "remove")
                back()
            }) {
                Text("Delete routine", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } },
    )
}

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
            when {
                claim != null -> Button({ jobs.stopCurrentRun(plan.id, claim) }, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Stop run") }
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
                plan.canPause -> Button({ jobs.changeRoutine(plan, "pause") }, Modifier.weight(1f).heightIn(min = 48.dp), colors = neutralColors()) {
                    Text(if (claim != null) "Stop & pause" else "Pause")
                }
                paused -> Button({ jobs.changeRoutine(plan, "end") }, Modifier.weight(1f).heightIn(min = 48.dp), colors = neutralColors()) { Text("End routine") }
                ended -> Button(delete, Modifier.weight(1f).heightIn(min = 48.dp), colors = neutralColors()) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

/** One thing that happened to a routine that has to be named, in a list of many. */
@Composable
private fun TriggerRow(t: Occurrence, open: (ActiveDest.Routine) -> Unit) {
    val meta = listOf(if (t.state == TriggerState.Resolved) "" else triggerStateLabel(t.state), t.summary).filter(String::isNotBlank).joinToString(" · ")
    HelmRow(t.name, meta, t.need ?: if (t.state.executing) Presence.Running else Presence.Idle,
        formatAgo(t.updated, is24Hour = DateFormat.is24HourFormat(LocalContext.current)), selected = false,
        { open(ActiveDest.Routine(t.job, RoutineDetail.Trigger(t.id))) }, null, gutter = 0.dp)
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

@Composable
private fun TriggerDetail(
    list: JobList,
    id: String,
    gutter: Dp,
    modifier: Modifier,
    back: () -> Unit,
    openChat: (String) -> Unit,
    openTrigger: (String) -> Unit = {},
) {
    val ctx = LocalContext.current
    val jobs = ctx.jobs
    val is24Hour = DateFormat.is24HourFormat(ctx)
    val t = list.triggers.find { it.id == id }
    val state = rememberLazyListState()
    val events by
        produceState(emptyList<TriggerEvent>(), t?.version) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { jobs.timeline(id) }
        }
    val runRecord by
        produceState<Record?>(null, t?.id, t?.job, t?.version) {
            value = t?.let { occ ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    jobs.history(occ.job).firstOrNull { it.id == occ.id }
                }
            }
        }
    val findings = remember(events) { extractTriggerFindings(events) }
    val fullSummary = remember(t, events) { t?.let { triggerFullSummary(it, events) }.orEmpty() }
    val siblingResults = remember(list.triggers, t?.job, t?.id) {
        if (t == null) emptyList() else list.triggers.filter { it.job == t.job && it.id != t.id }.take(10)
    }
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
    Column(modifier.navigationBarsPadding()) {
        DetailBar(t?.name ?: "Result", gutter, t?.let { triggerStateLabel(it.state) }, back, scrolled = { state.canScrollBackward })
        LazyColumn(Modifier.fillMaxWidth(), state, contentPadding = PaddingValues(gutter, 8.dp, gutter, 24.dp)) {
            if (t == null) {
                if (list.loaded) item { Detail("Result no longer available") }
                return@LazyColumn
            }
            val extraRecordText = runRecord?.result?.text?.trim()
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
                        val claim = list.running[t.job]
                        if (working && claim != null) {
                            FilledTonalButton({ jobs.stopCurrentRun(t.job, claim) }) { Text("Stop run") }
                        }
                        val canReply = claim == null && list.plans.any { it.canContinue(t) }
                        if (canReply && (!composing || t.chat != null)) FilledTonalButton({ t.chat?.let(openChat) ?: run { composing = true } }) { Text("Reply in chat") }
                        else if (!canReply) t.chat?.let { OutlinedButton({ openChat(it) }) { Text("Open chat") } }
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
                            { jobs.change { jobs.continueTrigger(t, Ask(newId(), reply, emptyList(), How.NEXT)) } },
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
            if (siblingResults.isNotEmpty()) {
                item("other-results-header") { SectionHeader("Recent results", siblingResults.size.toString(), topPad = 20.dp) }
                items(siblingResults, key = { "sibling:${it.id}" }) { other ->
                    OutcomeRow(routineTimeline(listOf(other), emptyList()).single().latest, 1,
                        formatHumanTime(other.updated, is24Hour = is24Hour)) { openTrigger(other.id) }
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
    openChat: (String) -> Unit, show: (RoutineDetail) -> Unit,
) {
    val jobs = LocalContext.current.jobs
    val list by jobs.list.collectAsState()
    if (detail is RoutineDetail.Trigger) {
        TriggerDetail(list, detail.id, gutter, modifier, back, openChat) { show(RoutineDetail.Trigger(it)) }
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
