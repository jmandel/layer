@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.mandel.layer.helm

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateFormat
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.notifications.LayerNotifications.Scope
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerTopBar
import dev.mandel.layer.design.ScrollAwayScaffold
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun JobAlarms.change(block: () -> Unit) {
    scope.launch { runCatching(block).onFailure(::failed) }
}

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

private val JobState.label: String
    get() = when (this) {
        JobState.Admitting -> "Starting"
        else -> name
    }

@Composable
private fun Definition(
    spec: JobSpec,
    next: Long?,
    preview: Boolean = false,
    inOriginChat: Boolean = false,
    state: JobState? = null,
    destination: ChatDestination? = null,
    openChat: ((String) -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val is24Hour = DateFormat.is24HourFormat(ctx)
    val now = System.currentTimeMillis()
    var expanded by rememberSaveable(spec) { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val cadence = formatCadence(spec, is24Hour = is24Hour)
    val timing = when {
        spec.requiresExactAlarm -> "Up to ${spec.lateMs / 1000} s late"
        spec.time != null -> "Flexible"
        else -> ""
    }
    val headerParts = buildList {
        if (state != null && state != JobState.Active) add(state.label)
        add(cadence)
        if (timing.isNotBlank()) add(timing)
    }
    Text(
        headerParts.joinToString(" · "),
        style = MaterialTheme.typography.labelLarge.tabular,
        color = if (state == JobState.Paused) scheme.onSurfaceVariant else scheme.primary,
    )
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
    next?.takeUnless { spec.phased }?.let {
        val prefix = if (spec.time is Schedule.Interval) "Next · ~" else "Next · "
        Text(prefix + formatHumanTime(it, now, is24Hour = is24Hour), style = MaterialTheme.typography.titleMedium.tabular)
    }
    if (spec.waitHop > 0) Detail("Check-in ${spec.waitHop} of $MAX_WAIT_HOPS")
    val modelLabel = spec.model.label.ifBlank { spec.model.modelId ?: "Auto" }
    val modelLine = when {
        spec.triage -> "Script + $modelLabel"
        spec.code != null -> "Script · $modelLabel"
        else -> modelLabel
    }
    val tools = Tools.Group.entries.filter { it !in spec.off }.joinToString { it.label }
    val threadText = routineThreadLabel(spec, inOriginChat) + (spec.maxSteps?.let { " · $it turns" } ?: "")
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(modelLine, style = MaterialTheme.typography.bodyLarge)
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
        } else {
            Detail(threadText)
        }
    }
    spec.url?.let { Detail(it) }
    spec.until?.let { Detail("Expires " + formatHumanTime(it, now, is24Hour = is24Hour)) }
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
        Detail(if (spec.waitHop > 0) "First matching notification" else "Matching notifications · grouped for 15 seconds")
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
        spec.check?.let { CodeBox(it) }
        spec.code?.let { SelectionContainer { CodeBox(it) } }
        spec.prompt?.let { SelectionContainer { Text(it) } }
    }
}

@Composable
private fun WaitControls(plan: Plan, access: Boolean) {
    val jobs = LocalContext.current.jobs
    if (plan.requiresExactAlarm && !access) AlarmAccess()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (plan.requiresExactAlarm && plan.active)
            FilledTonalButton({ jobs.change { jobs.approve(Proposal("", "runNow", plan)) } }) { Text("Run now") }
        OutlinedButton({ jobs.change { jobs.cancelWait(plan.source, plan.id) } }) { Text("Cancel wait") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WaitsSheet(waits: List<Plan>, dismiss: () -> Unit, onOpenJob: (String) -> Unit) {
    val ctx = LocalContext.current
    val access by ctx.jobs.access.collectAsState()
    val is24Hour = DateFormat.is24HourFormat(ctx)
    ModalBottomSheet(dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding(),
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Scheduled waits", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    Text(waits.size.toString(), style = MaterialTheme.typography.titleMedium.tabular)
                }
            }
            items(waits, key = { it.id }) { plan ->
                if (plan.id != waits.first().id) HorizontalDivider()
                WaitRow(plan, access, is24Hour) {
                    dismiss()
                    onOpenJob(plan.id)
                }
            }
        }
    }
}

@Composable
private fun WaitRow(plan: Plan, access: Boolean, is24Hour: Boolean, openJob: () -> Unit) {
    Column(Modifier.padding(vertical = 12.dp)) {
        Column(Modifier.fillMaxWidth().clickable(onClickLabel = "Open job", onClick = openJob).padding(vertical = 8.dp)) {
            Text(waitLabel(plan, is24Hour = is24Hour), style = MaterialTheme.typography.titleMedium.tabular)
            Detail("Check-in ${plan.spec.waitHop} of $MAX_WAIT_HOPS")
            if (plan.conditionalWait && plan.deadline != Long.MAX_VALUE)
                Detail("Expires at ${formatHumanTime(plan.deadline, is24Hour = is24Hour)}")
        }
        WaitControls(plan, access)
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
            "watch",
            "waitForNotification" -> "Start wait"
            "remove" -> "Delete routine"
            "runNow" -> "Run now"
            "resume" -> "Resume"
            else -> "Pause"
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
    HelmCard(Modifier.padding(vertical = 8.dp)) {
        Text(p.spec.name, style = MaterialTheme.typography.titleMedium)
        if (p.spec.phased) Detail("Phase · ${p.activePhase ?: p.spec.initialPhase}")
        if (!request.expectedWait.isNullOrEmpty()) Detail("Replaces the current wait")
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
            else if (p.spec.until?.let { it <= now } == true) Detail("Expired. Ask for a new wait.")
            else if (schedule && p.requiresExactAlarm && !access) AlarmAccess()
            else
                AccessButton(p.takeUnless { request.action in setOf("remove", "pause") }) {
                    val colors = if (request.action == "remove") {
                        ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    } else ButtonDefaults.filledTonalButtonColors()
                    FilledTonalButton({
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
            TextButton({ jobs.change { jobs.cancel(request.token) } }, enabled = !busy) { Text("Cancel") }
        }
    }
}

@Composable
private fun WorkRow(title: String, detail: String, modifier: Modifier = Modifier, open: () -> Unit) {
    Column(modifier.fillMaxWidth().clickable(onClick = open).heightIn(min = 48.dp).padding(vertical = 12.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge.tabular,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis)
        Text(
            detail,
            style = MaterialTheme.typography.bodyMedium.tabular,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis)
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
    if (last?.result?.kind == ResultKind.Running) return "Running"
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
    val next = if (p.spec.time is Schedule.Interval) "Next ~$formatted" else "Next $formatted"
    return if (p.failures > 0) "$failureLabel · $next" else "$cadence · $next"
}

internal fun androidx.compose.foundation.lazy.LazyListScope.routineItems(
    data: Dashboard?,
    list: JobList,
    query: String,
    archiveOpen: Boolean,
    toggleArchive: () -> Unit,
    runsOpen: Boolean,
    toggleRuns: () -> Unit,
    onOpen: (String) -> Unit,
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
            val status = planStatus(p, last, issuesById[p.id], p.id in attentionIds, is24Hour = is24Hour)
            val dest = p.chatDestination(knownChats)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WorkRow(p.spec.name, status, Modifier.weight(1f)) { onOpen(p.id) }
                if (dest != null) {
                    TextButton(
                        { chat(dest.id) },
                        Modifier.semantics { contentDescription = "${dest.actionLabel} for ${p.spec.name}" },
                    ) {
                        Text(dest.actionLabel)
                    }
                }
            }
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
    if (data.needsAttention) {
        val count = data.needsOwner.size + data.proposals.size + data.issues.size + data.handoffs.size + data.attention.size
        section("Needs attention", count.toString())
        items(data.needsOwner, key = { "trigger:${it.id}" }) { TriggerRow(it, showName = true, onOpen) }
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
        items(data.open, key = { "trigger:${it.id}" }) { TriggerRow(it, showName = true, onOpen) }
    }
    if (data.waits.isNotEmpty()) {
        section("Waiting chats", data.waits.size.toString())
        items(data.waits, key = { "wait:${it.id}" }) { p ->
            val ctx = LocalContext.current
            val jobs = ctx.jobs
            val is24Hour = DateFormat.is24HourFormat(ctx)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WorkRow(titles[p.source] ?: "Chat", scheduledWaitLabel(p, is24Hour = is24Hour), Modifier.weight(1f)) { chat(p.source) }
                Column(horizontalAlignment = Alignment.End) {
                    if (p.spec.kind == JobKind.TIMER && p.active)
                        TextButton({ jobs.change { jobs.approve(Proposal("", "runNow", p)) } }) { Text("Run now") }
                    TextButton(
                        { jobs.change { jobs.cancelWait(p.source, p.id) } },
                        Modifier.semantics { contentDescription = "Cancel wait for ${titles[p.source] ?: p.spec.name}" },
                    ) { Text("Cancel wait") }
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
                    summary = "${pluralize(group.size, "quiet resolution")} · ${formatHumanTime(first.updated, is24Hour = is24Hour)}",
                )
            }
            if (group.size == 1 || expanded) group.forEach { TriggerRow(it, showName = group.size == 1, onOpen) }
        }
    }
    if (data.runs.isNotEmpty() || data.archive.isNotEmpty()) {
        section("History")
        if (data.archive.isNotEmpty()) {
            item("archive") {
                DisclosureRow(
                    title = "Routine chats",
                    expanded = archiveOpen,
                    onToggle = toggleArchive,
                    summary = pluralize(data.archive.size, "chat"),
                )
            }
            if (archiveOpen) items(data.archive, key = { "archive:${it.id}" }) { h -> WorkRow(h.title, h.summary) { chat(h.id) } }
        }
        if (data.runs.isNotEmpty()) {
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
                                WorkRow(r.name, r.result.kind.name + " · " + formatHumanTime(r.at, is24Hour = is24Hour)) { show = !show }
                                if (show) {
                                    Detail(r.result.text.ifBlank { "No output" })
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        r.result.chat?.let { id -> InlineAction("Open chat") { chat(id) } }
                                        if (list.plans.any { it.id == r.job }) InlineAction("Open routine") { onOpen(r.job) }
                                    }
                                }
                            }
                        }
                }
                if (more != null) item("more") { InlineAction("Load older runs", onClick = more) }
            }
        }
    }
}

private fun scheduledWaitLabel(p: Plan, now: Long = System.currentTimeMillis(), is24Hour: Boolean = false) =
    if (!p.active) "Waiting for chat"
    else formatCadence(p.spec, is24Hour = is24Hour) + " · " + (
        if (p.next > 0) formatHumanTime(p.next, now, is24Hour = is24Hour)
        else "Expires " + formatHumanTime(p.deadline, now, is24Hour = is24Hour)
    )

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
                            pkg, Scope.MATCH, "Send matching text to Helm for this approved routine or wait and its selected model")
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
internal fun Scheduled(
    selected: String,
    gutter: Dp,
    modifier: Modifier,
    navigate: (String?) -> Unit,
    openChat: (String) -> Unit,
    onPromoteSkill: (String, String) -> Unit = { _, _ -> },
) {
    val ctx = LocalContext.current
    val jobs = ctx.jobs
    val list by jobs.list.collectAsState()
    val wsRevision by jobs.workspaceRevision.collectAsState()
    if (selected.startsWith("trigger/")) {
        val id = selected.substringAfter('/').substringBefore('/')
        val backTarget = selected.substringAfter(id).removePrefix("/")
        val back = { navigate(backTarget) }
        key(id) {
            TriggerDetail(
                list = list,
                id = id,
                gutter = gutter,
                modifier = modifier,
                back = back,
                openChat = openChat,
                openRoutine = if (backTarget.isEmpty()) { jobId -> navigate(jobId) } else null,
                openTrigger = { tid ->
                    navigate(if (backTarget.isNotEmpty()) "trigger/$tid/$backTarget" else "trigger/$tid")
                },
            )
        }
        return
    }
    val access by jobs.access.collectAsState()
    val records by
        produceState(emptyList<Record>(), selected, list) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { jobs.history(selected) }
        }
    val workspace by
        produceState(WorkspaceSnapshot(selected), selected, wsRevision, list) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { jobs.workspace(selected) }
        }
    val scratchEntries by
        produceState(emptyList<Pair<String, String>>(), selected, wsRevision, list) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { ctx.agent.routineScratchEntries(selected) }.getOrDefault(emptyList())
            }
        }
    val p = list.plans.find { it.id == selected }
    val triggers = remember(list.triggers, p?.id) { if (p == null) emptyList() else list.triggers.filter { it.job == p.id } }
    var runLogOpen by rememberSaveable(p?.id) { mutableStateOf(false) }
    var runLogAutoOpened by rememberSaveable(p?.id) { mutableStateOf(false) }
    var workspaceOpen by rememberSaveable(p?.id) { mutableStateOf(false) }
    var scratchOpen by rememberSaveable(p?.id) { mutableStateOf(false) }
    var editingPlaybook by rememberSaveable(p?.id) { mutableStateOf(false) }
    var editingFilePath by rememberSaveable(p?.id) { mutableStateOf<String?>(null) }
    var creatingFile by rememberSaveable(p?.id) { mutableStateOf(false) }
    var pickingTriage by remember(p?.id) { mutableStateOf(false) }
    var clearingScratch by remember(p?.id) { mutableStateOf(false) }
    var resettingWorkspace by remember(p?.id) { mutableStateOf(false) }
    LaunchedEffect(p?.id, triggers.isEmpty(), records) {
        if (!runLogAutoOpened && triggers.isEmpty() && records.any { it.result.kind == ResultKind.Failed }) {
            runLogOpen = true
            runLogAutoOpened = true
        }
    }
    if (p != null && editingPlaybook) {
        RoutinePlaybookEditor(p.id, workspace, gutter, modifier) { editingPlaybook = false }
        return
    }
    if (p != null && (creatingFile || editingFilePath != null)) {
        val loadedFile by produceState<RoutineFile?>(null, p.id, editingFilePath, wsRevision) {
            value = editingFilePath?.let { path ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { jobs.workspaceFile(p.id, path) }
            }
        }
        if (creatingFile || loadedFile != null) {
            RoutineFileEditor(p.id, loadedFile, workspace.triage, gutter, modifier) {
                creatingFile = false
                editingFilePath = null
            }
            return
        }
    }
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
    val home = rememberLazyListState()
    val state = if (p == null) home else key(p.id) { rememberLazyListState() }
    val back = { navigate(if (p != null) "" else null) }
    BackHandler(onBack = back)
    ScrollAwayScaffold(
        state,
        modifier.navigationBarsPadding(),
        header = {
            LayerTopBar(
                p?.spec?.name ?: "Routines",
                gutter,
                height = 56.dp,
                leadingIcon = LayerIcons.Back,
                leadingDescription = "Back",
                onLeadingClick = back,
                trailing = {
                    if (p != null && p.spec.waitHop == 0) {
                        RoutineMenu(p, records.any { it.result.kind == ResultKind.Running }, back)
                    }
                })
        }) { top ->
            LazyColumn(Modifier.fillMaxWidth(), state, contentPadding = PaddingValues(gutter, top + 8.dp, gutter, 24.dp)) {
                if (p == null) {
                    if (list.loaded) item { Detail("Routine no longer available") }
                } else {
                    val destination = p.chatDestination()
                    val is24Hour = DateFormat.is24HourFormat(ctx)
                    item("definition:${p.id}") {
                        HelmCard {
                            Definition(
                                p.spec,
                                p.next.takeIf { p.active && it > 0 },
                                state = p.state,
                                destination = destination,
                                openChat = openChat,
                            )
                            if (p.spec.phased) {
                                Text(p.phaseStatus(System.currentTimeMillis(), is24Hour), style = MaterialTheme.typography.titleMedium)
                                val recent = list.transitions.filter { it.job == p.id }.take(5)
                                if (recent.isNotEmpty()) Detail("Recent transitions")
                                recent.forEach {
                                    Detail(formatHumanTime(it.at, is24Hour = is24Hour) + " · " + it.description())
                                }
                            }
                            if (triggers.isEmpty() && records.isEmpty()) {
                                Detail("No runs yet")
                            }
                            if (p.spec.code == null && workspace.triage != null) {
                                Detail("Automatic check · ${workspace.triage}")
                            }
                            p.reason?.let { Detail(friendlyRoutineReason(it)) }
                            if (p.notification != null) Detail("${pluralize(p.matches, "match", "matches")} · ${p.suppressed} suppressed")
                            if (p.failures >= 3 && p.reason == null) Detail("Paused after ${p.failures} failed runs.")
                        }
                        Actions(p, records.any { it.result.kind == ResultKind.Running }, access)
                    }
                    routineWorkspaceItems(
                        plan = p,
                        workspace = workspace,
                        scratchEntries = scratchEntries,
                        workspaceOpen = workspaceOpen,
                        onToggleWorkspace = { workspaceOpen = !workspaceOpen },
                        scratchOpen = scratchOpen,
                        onToggleScratch = { scratchOpen = !scratchOpen },
                        onEditPlaybook = { editingPlaybook = true },
                        onOpenFile = { path ->
                            if (path == null) {
                                creatingFile = true
                                editingFilePath = null
                            } else {
                                creatingFile = false
                                editingFilePath = path
                            }
                        },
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
                        onClearScratch = { clearingScratch = true },
                        onResetWorkspace = { resettingWorkspace = true },
                    )
                    if (triggers.isNotEmpty()) {
                        item("triggers-header") { SectionHeader("Results", triggers.size.toString(), topPad = 24.dp) }
                        items(triggers, key = { "trigger:${it.id}" }) { t ->
                            TriggerRow(t, showName = false) { navigate("$it/${p.id}") }
                        }
                    }
                    if (records.isNotEmpty()) {
                        item("runlog-toggle") {
                            DisclosureRow(
                                title = "Run log",
                                expanded = runLogOpen,
                                onToggle = { runLogOpen = !runLogOpen },
                                modifier = Modifier.padding(top = 16.dp),
                                summary = runLogSummary(records),
                            )
                        }
                        if (runLogOpen) {
                            items(records, key = { it.id }) { r ->
                                val scheme = MaterialTheme.colorScheme
                                val kindColor = when (r.result.kind) {
                                    ResultKind.Failed -> scheme.error
                                    ResultKind.Running -> scheme.primary
                                    else -> scheme.onSurface
                                }
                                Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Text(r.result.kind.name, Modifier.weight(1f).alignByBaseline(), style = MaterialTheme.typography.titleSmall, color = kindColor)
                                        Text(
                                            formatDiagnosticTime(r.at, is24Hour = is24Hour),
                                            Modifier.alignByBaseline(),
                                            style = MaterialTheme.typography.labelSmall.tabular,
                                            color = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                                        )
                                    }
                                    if (r.result.text.isNotBlank()) SelectionContainer { Text(r.result.text, style = MaterialTheme.typography.bodyMedium) }
                                    distinctRecordChat(r.result.chat, destination)?.let { id ->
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
private fun RoutineMenu(plan: Plan, running: Boolean, back: () -> Unit) {
    val jobs = LocalContext.current.jobs
    var menu by remember(plan.id) { mutableStateOf(false) }
    var deleting by remember(plan.id) { mutableStateOf(false) }
    Box {
        LayerIconButton(LayerIcons.More, "More routine options", onClick = { menu = true })
        DropdownMenu(menu, { menu = false }) {
            if (plan.spec.threadMode == ConversationMode.SHARED && plan.sharedChat != null && !running) {
                DropdownMenuItem(
                    text = { Text("Use a new chat for future runs") },
                    onClick = { menu = false; jobs.change { jobs.startFresh(plan.id) } },
                )
            }
            DropdownMenuItem(
                text = { Text("Delete routine", color = MaterialTheme.colorScheme.error) },
                onClick = { menu = false; deleting = true },
            )
        }
    }
    if (deleting)
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Delete routine?") },
            text = { Text("Stops this routine and removes its schedule. Chats and run history stay.") },
            confirmButton = {
                TextButton({
                    deleting = false
                    jobs.change { jobs.approve(Proposal("", "remove", plan)) }
                    back()
                }) {
                    Text("Delete routine", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
        )
}

@Composable
private fun ChatLink(plan: Plan, openChat: (String) -> Unit) {
    val dest = plan.chatDestination() ?: return
    TextButton({ openChat(dest.id) }) { Text(dest.actionLabel) }
}

@Composable
private fun Actions(plan: Plan, running: Boolean, access: Boolean) {
    val jobs = LocalContext.current.jobs
    if (plan.spec.waitHop > 0) {
        Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            WaitControls(plan, access)
        }
        return
    }
    fun change(action: String) = jobs.change { jobs.approve(Proposal("", action, plan)) }
    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (plan.requiresExactAlarm && !access && plan.state != JobState.Finished) AlarmAccess()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (running) {
                FilledTonalButton({ jobs.change { jobs.stopRoutine(plan.id) } }, Modifier.weight(1f)) { Text("Stop") }
            } else if ((!plan.spec.phased || plan.wakeable) && plan.state != JobState.Finished && plan.reason != "Review access" && plan.reason != "Linked chat deleted") {
                FilledTonalButton({ change("runNow") }, Modifier.weight(1f)) { Text("Run now") }
            }
            if (plan.active) {
                OutlinedButton({ change("pause") }, Modifier.weight(1f)) { Text("Pause") }
            }
            if (plan.state == JobState.Paused && plan.reason != "Linked chat deleted" && (access || !plan.requiresExactAlarm)) {
                Box(Modifier.weight(1f)) {
                    AccessButton(plan) {
                        FilledTonalButton({ change("resume") }, Modifier.fillMaxWidth()) {
                            Text(if (plan.reason == "Review access") "Approve & resume" else "Resume")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TriggerRow(t: Occurrence, showName: Boolean, open: (String) -> Unit) {
    val ctx = LocalContext.current
    val is24Hour = DateFormat.is24HourFormat(ctx)
    val scheme = MaterialTheme.colorScheme
    val stateText = triggerStateLabel(t.state)
    val timeText = formatHumanTime(t.updated, is24Hour = is24Hour)
    val stateColor = when (t.state) {
        TriggerState.Failed -> scheme.error
        TriggerState.NeedsOwner, TriggerState.Unresolved -> scheme.primary
        TriggerState.Working, TriggerState.Triaging -> scheme.tertiary
        else -> scheme.onSurfaceVariant
    }
    if (!showName) {
        val primary = t.summary.ifBlank { stateText }
        val muted = t.state == TriggerState.Resolved && t.quiet
        val meta = buildList {
            if (t.state != TriggerState.Resolved) add(stateText)
            t.phase?.let { add(it) }
        }.joinToString(" · ")
        Column(
            Modifier.fillMaxWidth().clickable { open("trigger/${t.id}") }.heightIn(min = 48.dp).padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    primary,
                    Modifier.weight(1f).alignByBaseline(),
                    style = MaterialTheme.typography.bodyMedium.tabular,
                    color = if (muted) scheme.onSurfaceVariant else scheme.onSurface,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    timeText,
                    Modifier.alignByBaseline(),
                    style = MaterialTheme.typography.labelSmall.tabular,
                    color = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                    maxLines = 1,
                )
            }
            if (meta.isNotBlank()) {
                Text(
                    meta,
                    style = MaterialTheme.typography.labelSmall.tabular,
                    color = stateColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        return
    }
    Column(
        Modifier.fillMaxWidth().clickable { open("trigger/${t.id}") }.heightIn(min = 56.dp).padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                t.name,
                Modifier.weight(1f).alignByBaseline(),
                style = MaterialTheme.typography.bodyLarge.tabular,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                timeText,
                Modifier.alignByBaseline(),
                style = MaterialTheme.typography.labelSmall.tabular,
                color = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                maxLines = 1,
            )
        }
        val body = listOf(if (t.state == TriggerState.Resolved) "" else stateText, t.summary).filter(String::isNotBlank).joinToString(" · ")
        if (body.isNotBlank()) {
            Text(
                body,
                style = MaterialTheme.typography.bodyMedium.tabular,
                color = scheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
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
    openRoutine: ((String) -> Unit)? = null,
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
    androidx.compose.runtime.LaunchedEffect(t?.chat) {
        if (composing && t?.chat != null) {
            composing = false
            openChat(t.chat)
        }
    }
    BackHandler(onBack = back)
    ScrollAwayScaffold(
        state,
        modifier.navigationBarsPadding(),
        header = {
            LayerTopBar(
                t?.name ?: "Result",
                gutter,
                height = 56.dp,
                leadingIcon = LayerIcons.Back,
                leadingDescription = "Back",
                onLeadingClick = back)
        }) { top ->
            LazyColumn(Modifier.fillMaxWidth(), state, contentPadding = PaddingValues(gutter, top + 8.dp, gutter, 24.dp)) {
                if (t == null) {
                    if (list.loaded) item { Detail("Result no longer available") }
                    return@LazyColumn
                }
                val hasPlan = list.plans.any { it.id == t.job }
                val extraRecordText = runRecord?.result?.text?.trim()
                    ?.takeIf { it.isNotBlank() && it != fullSummary && it != t.summary }
                item("summary") {
                    HelmCard {
                        StatusBadge(triggerStateLabel(t.state))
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
                            val canReply = list.plans.any { it.canContinue(t) }
                            if (canReply && !composing) FilledTonalButton({ t.chat?.let(openChat) ?: run { composing = true } }) { Text("Reply in chat") }
                            else if (!canReply) t.chat?.let { OutlinedButton({ openChat(it) }) { Text("Open chat") } }
                            if (openRoutine != null && hasPlan) {
                                OutlinedButton({ openRoutine(t.job) }) { Text("Open routine") }
                            }
                            if (!t.state.closed) {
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
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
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
                        TriggerRow(other, showName = false) { openTrigger(other.id) }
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
