@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.mandel.layer.helm

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.semantics.stateDescription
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
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.LayerTopBar
import dev.mandel.layer.design.ScrollAwayScaffold
import dev.mandel.layer.design.SectionTitle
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

@Composable
private fun RoutineCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = TileShape, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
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
    state: JobState? = null,
    boundChat: String? = null,
    sourceChat: String? = null,
    openChat: ((String) -> Unit)? = null,
) {
    var expanded by rememberSaveable(spec) { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val cadence = spec.cadenceSummary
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
        color = if (state == JobState.Paused) scheme.tertiary else scheme.primary,
    )
    next?.let {
        Text("Next · " + localTime(it), style = MaterialTheme.typography.titleMedium.tabular)
    }
    if (spec.waitHop > 0) Detail("Check-in ${spec.waitHop} of $MAX_WAIT_HOPS")
    val modelLabel = spec.model.label.ifBlank { spec.model.modelId ?: "Auto" }
    val modelLine = when {
        spec.triage -> "Script + $modelLabel"
        spec.code != null -> "Script · $modelLabel"
        else -> modelLabel
    }
    val tools = Tools.Group.entries.filter { it !in spec.off }.joinToString { it.label }
    val threadText = when {
        spec.threadMode == ConversationMode.THIS_CHAT -> if (preview) "This chat" else "Linked personal chat"
        spec.chatId != null -> "Linked chat"
        spec.threadMode == ConversationMode.SHARED -> "Shared routine chat"
        else -> "New chat per run"
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(modelLine, style = MaterialTheme.typography.bodyLarge)
        Detail(if (tools.isBlank()) "No optional tools" else "Tools · $tools")
        val jumpChat = boundChat ?: sourceChat?.takeIf { it.isNotBlank() }
        if (openChat != null && jumpChat != null) {
            Row(
                Modifier.fillMaxWidth().clickable { openChat(jumpChat) }.heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Detail(threadText + (spec.maxSteps?.let { " · $it turns" } ?: ""))
                Spacer(Modifier.weight(1f))
                Text(
                    if (boundChat != null) "Open chat" else "Source chat",
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.primary,
                )
            }
        } else {
            Detail(threadText + (spec.maxSteps?.let { " · $it turns" } ?: ""))
        }
    }
    spec.url?.let { Detail(it) }
    spec.until?.let { Detail("Expires " + localTime(it)) }
    val pins = LocalContext.current.jobs.bindings
    spec.bindings.forEach { binding ->
        Detail("Pinned ${binding.type} · ${binding.name} · ${binding.size} bytes")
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
    InlineAction(
        if (expanded) "Hide details" else if (spec.code != null) "Show full script" else "Show full task",
        Modifier.semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" },
    ) { expanded = !expanded }
    if (expanded) {
        spec.check?.let { CodeBox(it) }
        spec.code?.let { SelectionContainer { CodeBox(it) } }
        spec.prompt?.let { SelectionContainer { Text(it) } }
    }
}

@Composable
internal fun WaitCard(plan: Plan, openChat: ((String) -> Unit)? = null) {
    val jobs = LocalContext.current.jobs
    val access by jobs.access.collectAsState()
    RoutineCard(Modifier.padding(vertical = 8.dp)) {
        Text(waitLabel(plan), style = MaterialTheme.typography.titleMedium.tabular)
        if (openChat != null) ChatLink(plan, openChat)
        if (plan.requiresExactAlarm && !access) AlarmAccess()
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (plan.requiresExactAlarm && plan.active)
                FilledTonalButton({ jobs.change { jobs.approve(Proposal("", "runNow", plan)) } }) { Text("Run now") }
            OutlinedButton({ jobs.change { jobs.cancelWait(plan.source, plan.id) } }) { Text("Cancel") }
        }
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
            "add" -> if (p.revision == 0) "Schedule" else "Replace schedule"
            "watch",
            "waitForNotification" -> "Approve wait"
            "remove" -> "Delete"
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
    RoutineCard(Modifier.padding(vertical = 8.dp)) {
        Text("$label · ${p.spec.name}", style = MaterialTheme.typography.titleMedium)
        if (!request.expectedWait.isNullOrEmpty()) Detail("Replaces the current wait")
        Definition(p.spec, next, preview = true)
        if (openChat != null) ChatLink(p, openChat)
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
): String {
    if (last?.result?.kind == ResultKind.Running) return "Running"
    p.reason?.let { return it }
    issue?.let { return it.reason }
    if (p.state == JobState.Paused && p.failures >= 3) return "Paused after ${p.failures} failures"
    if (blocked && p.active && p.requiresExactAlarm) return "Grant alarm access"
    if (!p.active) return "${p.state.label} · ${p.spec.cadenceSummary}"
    val failureLabel = if (last == null || last.result.kind == ResultKind.Failed) "Last run failed" else "Previous run failed"
    if (p.notification != null) {
        val base = "${p.spec.cadenceSummary} · ${p.matches} matches"
        return if (p.failures > 0) "$failureLabel · $base" else base
    }
    val next = if (p.spec.time is Schedule.Interval) "Next ~${localTime(p.next)}" else "Next ${localTime(p.next)}"
    return if (p.failures > 0) "$failureLabel · $next" else "${p.spec.cadenceSummary} · $next"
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
    fun section(label: String, count: Int? = null) =
        item("section:$label") {
            Row(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                SectionTitle(label, Modifier.weight(1f))
                if (count != null)
                    Text(
                        count.toString(),
                        style = MaterialTheme.typography.labelLarge.tabular,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
            }
        }
    val issuesById = list.issues.associateBy { it.id }
    val attentionIds = data.attention.mapTo(mutableSetOf()) { it.id }
    fun plans(rows: List<Plan>) {
        items(rows, key = { "plan:${it.id}" }) { p ->
            val last = list.history.firstOrNull { it.job == p.id }
            val status = planStatus(p, last, issuesById[p.id], p.id in attentionIds)
            val linkedChat =
                if (p.reason == "Linked chat deleted") null
                else p.sharedChat ?: p.spec.chatId ?: p.source.takeIf { it.isNotBlank() && it in titles }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WorkRow(p.spec.name, status, Modifier.weight(1f)) { onOpen(p.id) }
                if (linkedChat != null || p.state == JobState.Paused) {
                    Column(horizontalAlignment = Alignment.End) {
                        if (linkedChat != null)
                            TextButton({ chat(linkedChat) }, Modifier.semantics { contentDescription = "Open chat for ${p.spec.name}" }) {
                                Text("Chat")
                            }
                        if (p.state == JobState.Paused)
                            TextButton({ onOpen(p.id) }, Modifier.semantics { contentDescription = "Review ${p.spec.name}" }) { Text("Review") }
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
        section("Needs attention", data.needsOwner.size + data.proposals.size + data.issues.size + data.handoffs.size + data.attention.size)
        items(data.needsOwner, key = { "trigger:${it.id}" }) { TriggerRow(it, onOpen) }
        items(data.proposals, key = { "proposal:${it.token}" }) { JobCard(it, chat) }
        items(data.handoffs, key = { "handoff:$it" }) { id ->
            WorkRow(titles[id] ?: "On your phone", "Return control or retry") { chat(id) }
        }
        items(data.issues, key = { "issue:${it.id}" }) { issue ->
            val jobs = LocalContext.current.jobs
            WorkRow(titles[issue.source] ?: "Delivery", issue.reason) {
                if (issue.source.isNotEmpty()) chat(issue.source) else jobs.change { jobs.acknowledge(issue.id) }
            }
        }
        plans(data.attention)
    }
    if (data.open.isNotEmpty()) {
        section("Open", data.open.size)
        items(data.open, key = { "trigger:${it.id}" }) { TriggerRow(it, onOpen) }
    }
    if (data.waits.isNotEmpty()) {
        section("Waiting chats")
        items(data.waits, key = { "wait:${it.id}" }) { p ->
            val jobs = LocalContext.current.jobs
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WorkRow(titles[p.source] ?: "Chat", waitLabel(p), Modifier.weight(1f)) { chat(p.source) }
                Column(horizontalAlignment = Alignment.End) {
                    if (p.spec.kind == JobKind.TIMER && p.active)
                        TextButton({ jobs.change { jobs.approve(Proposal("", "runNow", p)) } }) { Text("Run now") }
                    TextButton(
                        { jobs.change { jobs.cancelWait(p.source, p.id) } },
                        Modifier.semantics { contentDescription = "Cancel wait for ${titles[p.source]?:p.spec.name}" },
                    ) { Text("Cancel") }
                }
            }
        }
    }
    if (data.active.isNotEmpty()) {
        section("Active routines", data.active.size)
        plans(data.active)
    }
    if (data.paused.isNotEmpty()) {
        section("Paused", data.paused.size)
        plans(data.paused)
    }
    if (data.recent.isNotEmpty()) {
        section("Recent")
        items(data.recent, key = { "recent:${it.first().id}" }) { group ->
            val first = group.first()
            var expanded by rememberSaveable { mutableStateOf(false) }
            if (group.size > 1)
                WorkRow(first.name, "${group.size} quiet resolutions · " + localTime(first.updated)) { expanded = !expanded }
            if (group.size == 1 || expanded) group.forEach { TriggerRow(it, onOpen) }
        }
    }
    if (data.runs.isNotEmpty() || data.archive.isNotEmpty()) {
        section("Chats and execution logs")
        if (data.archive.isNotEmpty()) {
            item("archive") {
                val count = data.archive.size
                val label = if (count == 1) "chat" else "chats"
                WorkRow("Routine chats", "$count $label · " + if (archiveOpen) "Hide" else "Show", open = toggleArchive)
            }
            if (archiveOpen) items(data.archive, key = { "archive:${it.id}" }) { h -> WorkRow(h.title, h.summary) { chat(h.id) } }
        }
        if (data.runs.isNotEmpty()) {
            item("runsToggle") {
                val total = data.runs.sumOf { it.size }
                val label = if (total == 1) "run" else "runs"
                WorkRow("Execution logs", "$total $label · " + if (runsOpen) "Hide" else "Show", open = toggleRuns)
            }
            if (runsOpen) {
                item("retained") { Detail("Up to 30 completed runs per routine") }
                items(data.runs, key = { "record:${it.first().id}" }) { group ->
                    var expanded by rememberSaveable { mutableStateOf(false) }
                    if (group.size > 1) WorkRow("${group.size} quiet runs", if (expanded) "Collapse" else "Show runs") { expanded = !expanded }
                    if (group.size == 1 || expanded)
                        group.forEach { r ->
                            key(r.id) {
                                var show by rememberSaveable { mutableStateOf(false) }
                                WorkRow(r.name, r.result.kind.name + " · " + localTime(r.at)) { r.result.chat?.let(chat) ?: run { show = !show } }
                                if (show) {
                                    Detail(r.result.text.ifBlank { "No output" })
                                    if (list.plans.any { it.id == r.job }) InlineAction("View routine") { onOpen(r.job) }
                                }
                            }
                        }
                }
                if (more != null) item("more") { InlineAction("Older runs", onClick = more) }
            }
        }
    }
}

private fun waitLabel(p: Plan) =
    if (!p.active) "Waiting for this chat"
    else p.spec.cadenceSummary + " · " + (if (p.next > 0) localTime(p.next) else "Expires " + localTime(p.deadline))

@Composable
private fun AccessButton(p: Plan?, approve: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val jobs = ctx.jobs
    val pkg = p?.notification?.packageName
    if (pkg == null) {
        approve()
        return
    }
    val checked by jobs.checked.collectAsState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var settingUp by remember(pkg) { mutableStateOf(false) }
    val allowed by
        produceState<Boolean?>(null, pkg, checked) {
            val status = jobs.notifications.notificationStatus(pkg, Scope.MATCH)
            value = status.optString("grant") == "ALLOWED" && status.optString("system") == "ON"
        }
    when (allowed) {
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
                        jobs.notifications.requestNotificationAccess(
                            pkg, Scope.MATCH, "Send matching text to Helm for this approved task and its selected model")
                        runCatching { ctx.startActivity(LayerClient.accessIntent()) }
                            .onFailure { jobs.problem.value = "Install or update Layer, then retry" }
                        settingUp = false
                    }
                },
                enabled = !settingUp) {
                    Text(if (settingUp) "Opening…" else "Set up in Layer")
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
) {
    val ctx = LocalContext.current
    val jobs = ctx.jobs
    val list by jobs.list.collectAsState()
    if (selected.startsWith("trigger/")) {
        val id = selected.substringAfter('/').substringBefore('/')
        val back = { navigate(selected.substringAfter(id).removePrefix("/")) }
        key(id) { TriggerDetail(list, id, gutter, modifier, back, openChat) }
        return
    }
    val access by jobs.access.collectAsState()
    val records by
        produceState(emptyList<Record>(), selected, list) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { jobs.history(selected) }
        }
    val p = list.plans.find { it.id == selected }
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
                    val triggers = list.triggers.filter { it.job == p.id }
                    item("definition:${p.id}") {
                        RoutineCard {
                            Definition(
                                p.spec,
                                p.next.takeIf { p.active && it > 0 },
                                state = p.state,
                                boundChat = if (p.reason == "Linked chat deleted") null else p.sharedChat ?: p.spec.chatId,
                                sourceChat = if (p.reason == "Linked chat deleted") null else p.source,
                                openChat = openChat,
                            )
                            records.firstOrNull()?.let { Detail("Last · " + localTime(it.at)) }
                            p.reason?.let { Detail(it) }
                            if (p.notification != null) Detail("${p.matches} matches · ${p.suppressed} suppressed")
                            if (p.failures >= 3 && p.reason == null) Detail("Paused after ${p.failures} failed runs.")
                        }
                        Actions(p, records.any { it.result.kind == ResultKind.Running }, access, openChat)
                    }
                    if (triggers.isNotEmpty()) {
                        item { SectionTitle("Triggers", Modifier.padding(top = 24.dp)) }
                        items(triggers, key = { "trigger:${it.id}" }) { t ->
                            TriggerRow(t) { navigate("$it/${p.id}") }
                        }
                    }
                    item {
                        SectionTitle("Execution logs", Modifier.padding(top = 24.dp, bottom = 8.dp))
                        if (records.isEmpty()) Detail("No runs yet")
                    }
                    items(records, key = { it.id }) { r ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(r.result.kind.name + " · " + localTime(r.at), style = MaterialTheme.typography.titleSmall.tabular)
                            if (r.result.text.isNotBlank()) SelectionContainer { Text(r.result.text) }
                            r.result.chat?.let { id -> InlineAction("View chat") { openChat(id) } }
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
                    text = { Text("Start fresh thread") },
                    onClick = { menu = false; jobs.change { jobs.startFresh(plan.id) } },
                )
            }
            DropdownMenuItem(
                text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                onClick = { menu = false; deleting = true },
            )
        }
    }
    if (deleting)
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Delete this job?") },
            text = { Text("Stops the job and removes its schedule. Chats and retained runs stay.") },
            confirmButton = {
                TextButton({
                    deleting = false
                    jobs.change { jobs.approve(Proposal("", "remove", plan)) }
                    back()
                }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
        )
}

@Composable
private fun ChatLink(plan: Plan, openChat: (String) -> Unit) {
    if (plan.reason == "Linked chat deleted") return
    val bound = plan.sharedChat ?: plan.spec.chatId
    val chat = bound ?: plan.source.takeIf { it.isNotBlank() } ?: return
    TextButton({ openChat(chat) }) { Text(if (bound != null) "Open chat" else "Source chat") }
}

private val ActionShape = RoundedCornerShape(12.dp)

@Composable
private fun Actions(plan: Plan, running: Boolean, access: Boolean, openChat: (String) -> Unit) {
    val jobs = LocalContext.current.jobs
    if (plan.spec.waitHop > 0) {
        WaitCard(plan, openChat)
        return
    }
    fun change(action: String) = jobs.change { jobs.approve(Proposal("", action, plan)) }
    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (plan.requiresExactAlarm && !access && plan.state != JobState.Finished) AlarmAccess()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (running) {
                FilledTonalButton({ jobs.change { jobs.stopRoutine(plan.id) } }, Modifier.weight(1f), shape = ActionShape) { Text("Stop") }
            } else if (plan.state != JobState.Finished && plan.reason != "Review access" && plan.reason != "Linked chat deleted") {
                FilledTonalButton({ change("runNow") }, Modifier.weight(1f), shape = ActionShape) { Text("Run now") }
            }
            if (plan.active) {
                OutlinedButton({ change("pause") }, Modifier.weight(1f), shape = ActionShape) { Text("Pause") }
            }
            if (plan.state == JobState.Paused && plan.reason != "Linked chat deleted" && (access || !plan.requiresExactAlarm)) {
                Box(Modifier.weight(1f)) {
                    AccessButton(plan) {
                        OutlinedButton({ change("resume") }, Modifier.fillMaxWidth(), shape = ActionShape) {
                            Text(if (plan.reason == "Review access") "Approve & resume" else "Resume")
                        }
                    }
                }
            }
        }
    }
}

private val TriggerState.label
    get() =
        when (this) {
            TriggerState.NeedsOwner -> "Needs you"
            TriggerState.Triaging -> "Checking"
            else -> name
        }

@Composable
private fun TriggerRow(t: Occurrence, open: (String) -> Unit) {
    WorkRow(t.name, listOf(t.state.label, t.summary, localTime(t.updated)).filter(String::isNotBlank).joinToString(" · ")) {
        open("trigger/${t.id}")
    }
}

@Composable
private fun TriggerDetail(list: JobList, id: String, gutter: Dp, modifier: Modifier, back: () -> Unit, openChat: (String) -> Unit) {
    val jobs = LocalContext.current.jobs
    val t = list.triggers.find { it.id == id }
    val state = rememberLazyListState()
    val events by
        produceState(emptyList<TriggerEvent>(), t?.version) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { jobs.timeline(id) }
        }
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
                t?.name ?: "Trigger",
                gutter,
                height = 56.dp,
                leadingIcon = LayerIcons.Back,
                leadingDescription = "Back",
                onLeadingClick = back)
        }) { top ->
            LazyColumn(Modifier.fillMaxWidth(), state, contentPadding = PaddingValues(gutter, top + 8.dp, gutter, 24.dp)) {
                if (t == null) {
                    if (list.loaded) item { Detail("Trigger no longer available") }
                    return@LazyColumn
                }
                item {
                    RoutineCard {
                        StatusBadge(t.state.label)
                        if (t.summary.isNotBlank()) Text(t.summary, style = MaterialTheme.typography.bodyLarge)
                        Detail(localTime(t.updated))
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
                            val canReply = t.state.attention && list.plans.any { it.id == t.job && it.revision == t.revision }
                            if (canReply) FilledTonalButton({ t.chat?.let(openChat) ?: run { composing = true } }) { Text("Reply in chat") }
                            else t.chat?.let { OutlinedButton({ openChat(it) }) { Text("View chat") } }
                            if (!t.state.closed) {
                                OutlinedButton({ close(t, TriggerState.Resolved) }) { Text("Resolve") }
                                TextButton({ close(t, TriggerState.Dismissed) }) { Text("Dismiss") }
                            }
                        }
                    }
                    if (composing && closing == null && t.chat == null && t.state.attention) {
                        OutlinedTextField(reply, { reply = it }, Modifier.fillMaxWidth(), label = { Text("Start a linked chat") })
                        FilledTonalButton(
                            { jobs.change { jobs.continueTrigger(t, Ask(newId(), reply, emptyList(), How.NEXT)) } },
                            enabled = reply.isNotBlank()) {
                                Text("Send")
                            }
                    }
                    if (events.isNotEmpty()) SectionTitle("Timeline", Modifier.padding(top = 24.dp))
                }
                items(events, key = { it.seq }) { e ->
                    Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            localTime(e.at) +
                                " · " +
                                e.actor +
                                " · " +
                                when (e.kind) {
                                    "NeedsOwner" -> "Needs you"
                                    "Escalated" -> "Handed to agent"
                                    else -> e.kind
                                },
                            style = MaterialTheme.typography.bodyMedium.tabular)
                        e.summary.takeIf { it.isNotEmpty() }?.let { Detail(it) }
                    }
                }
                item { TriggerData("Trigger data", events.take(1)) }
                item { TriggerData("Findings", events.drop(1)) }
            }
        }
}

@Composable
private fun TriggerData(title: String, events: List<TriggerEvent>) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    if (events.none { it.data != null }) return
    InlineAction(if (expanded) "Hide $title" else title) { expanded = !expanded }
    if (expanded)
        events.forEach { event ->
            event.data?.let {
                Detail(event.kind)
                SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
}
