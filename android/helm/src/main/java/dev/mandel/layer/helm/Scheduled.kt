package dev.mandel.layer.helm

import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerTopBar
import dev.mandel.layer.design.ScrollAwayScaffold
import dev.mandel.layer.design.SectionTitle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.ZoneId

private fun JobAlarms.change(block: () -> Unit) {
    scope.launch { runCatching(block).onFailure(::failed) }
}

@Composable
private fun AlarmAccess() {
    val ctx = LocalContext.current
    FilledTonalButton(onClick = {
        runCatching { ctx.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + ctx.packageName))) }
            .onFailure { Toast.makeText(ctx, "Open Alarms & reminders in Settings", Toast.LENGTH_LONG).show() }
    }) { Text("Grant alarm access") }
}

@Composable
private fun Detail(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Definition(spec: JobSpec, next: Long?, preview: Boolean = false) {
    var expanded by remember(spec) { mutableStateOf(false) }
    Detail(spec.label + if (spec.requiresExactAlarm) " · up to ${spec.lateMs / 1000} s late" else " · flexible")
    next?.let { Text("Next · " + localTime(it)) }
    if (spec.waitHop > 0) Detail("Check-in ${spec.waitHop} of $MAX_WAIT_HOPS")
    val tools = Tools.Group.entries.filter { it !in spec.off }.joinToString { it.label }.ifBlank { "No optional tools" }
    Detail(tools)
    val model = if (spec.code != null) "Script · can ask " else "Ask "
    val target = spec.model.modelId ?: "Auto (cloud)"
    Detail(model + target + (spec.chatId?.let { " · chat $it" } ?: if (spec.threadMode == ConversationMode.SHARED) " · shared routine chat" else " · new chat") +
        (spec.maxSteps?.let { " · $it turns" } ?: ""))
    spec.check?.let { CodeBox(it) }
    spec.url?.let { Detail(it) }
    spec.until?.let { Detail("Expires " + localTime(it)) }
    val pins = LocalContext.current.jobs.bindings
    spec.bindings.forEach { binding ->
        Detail("Pinned ${binding.type} · ${binding.name} · ${binding.size} bytes")
        if (expanded && binding.type == "skill") {
            val body by produceState("", binding) {
                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { pins.file(binding).readText() }.getOrDefault("Missing or damaged binding")
                }
            }
            Text(body)
        }
    }
    (spec.trigger as? Trigger.Notification)?.let { Detail(it.filter.json().toString()) }
    if (preview) Detail("Runs on this phone even while locked. Review what it can do.")
    TextButton({ expanded = !expanded }) { Text(if (expanded) "Hide details" else if (spec.code != null) "Show full script" else "Show full prompt") }
    if (expanded) SelectionContainer {
        if (spec.code != null) CodeBox(spec.code) else Text(spec.prompt.orEmpty())
    }
}

@Composable
internal fun WaitCard(plan: Plan) {
    val jobs = LocalContext.current.jobs
    val access by jobs.access.collectAsState()
    Surface(Modifier.fillMaxWidth().padding(vertical = 8.dp), shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Detail(if (plan.active) "Waiting · next check " + localTime(plan.next) else "Waiting for this chat")
            if (plan.requiresExactAlarm && !access) AlarmAccess()
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (plan.requiresExactAlarm && plan.active) FilledTonalButton({ jobs.change { jobs.approve(Proposal("", "runNow", plan)) } }) { Text("Run now") }
                TextButton({ jobs.change { jobs.cancelWait(plan.source, plan.id) } }) { Text("Cancel") }
            }
        }
    }
}

@Composable
internal fun JobCard(request: Proposal) {
    val ctx = LocalContext.current
    val jobs = ctx.jobs
    val access by jobs.access.collectAsState()
    val p = request.plan
    val schedule = request.action == "add" || request.action == "resume"
    val label = when (request.action) {
        "add" -> if (p.revision == 0) "Schedule" else "Replace schedule"
        "watch","waitForNotification" -> "Approve wait"
        "remove" -> "Delete"
        "runNow" -> "Run now"
        "resume" -> "Resume"
        else -> "Pause"
    }
    val now by produceState(System.currentTimeMillis(), request.token) {
        while (true) {
            delay(1000)
            value = System.currentTimeMillis()
        }
    }
    val next = if (schedule) p.spec.time?.next(ClockReading(now, ZoneId.systemDefault(),
        SystemClock.elapsedRealtime(), 0), p.consumed) else null
    Surface(Modifier.fillMaxWidth().padding(vertical = 8.dp), shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("$label · ${p.spec.name}", style = MaterialTheme.typography.titleMedium)
            if (!request.expectedWait.isNullOrEmpty()) Detail("Replaces wait ${request.expectedWait}")
            Definition(p.spec, next, preview = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (schedule && p.requiresExactAlarm && !access) AlarmAccess()
                else FilledTonalButton({
                    jobs.change {
                        jobs.approve(request)
                        if (schedule) android.os.Handler(ctx.mainLooper).post {
                            Toast.makeText(ctx.applicationContext, "Scheduled · ${p.spec.name}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }) { Text(label) }
                TextButton({ jobs.change { jobs.cancel(request.token) } }) { Text("Cancel") }
            }
        }
    }
}

internal fun androidx.compose.foundation.lazy.LazyListScope.scheduledListItems(
    notificationsOn: Boolean, access: Boolean, list: JobList, query: String, onOpen: (String) -> Unit,
) {
    if (!notificationsOn) item("sched-notify") {
        Detail("Notifications are off. Check results here.")
    }
    val term = query.trim()
    val matched = if (term.isEmpty()) list.plans else list.plans.filter { plan ->
        plan.spec.name.contains(term, true) || plan.spec.label.contains(term, true) ||
            plan.spec.prompt.orEmpty().contains(term, true) || plan.spec.code.orEmpty().contains(term, true)
    }
    if (list.plans.isEmpty()) {
        item("sched-empty") {
            Text(
                "Ask Helm in a chat to check back later or run something on a schedule.",
                Modifier.padding(vertical = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    if (matched.isEmpty()) {
        item("sched-no-match") {
            Text(
                "No scheduled jobs match",
                Modifier.fillMaxWidth().padding(vertical = 24.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    if (!access && matched.any { it.active && it.requiresExactAlarm }) item("sched-access") { AlarmAccess() }
    for (group in JobState.entries) {
        val plans = matched.filter { it.state == group }
        if (plans.isEmpty()) continue
        item("sched-sec-${group.name}") { SectionTitle(group.name, Modifier.padding(top = 12.dp)) }
        items(plans, key = { "job:${it.id}" }) { plan ->
            val last = list.history.firstOrNull { it.job == plan.id }
            Column(Modifier.fillMaxWidth().clickable { onOpen(plan.id) }.padding(vertical = 12.dp)) {
                Text(plan.spec.name, style = MaterialTheme.typography.titleMedium)
                Detail(if (!plan.active) plan.spec.label else if (plan.requiresExactAlarm && !access) "Needs alarm access"
                    else "Next · " + localTime(plan.next) + if (plan.requiresExactAlarm) "" else " (approx.)")
                if (last != null) Text(last.result.kind.name + " · " + last.result.text.ifBlank { localTime(last.at) },
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
internal fun Scheduled(
    selected: String, gutter: Dp, modifier: Modifier, navigate: (String?) -> Unit, openChat: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val jobs = ctx.jobs
    val list by jobs.list.collectAsState()
    val access by jobs.access.collectAsState()
    val notificationsOn = ctx.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
    val p = list.plans.find { it.id == selected }
    val home = rememberLazyListState()
    val state = if (p == null) home else key(p.id) { rememberLazyListState() }
    val back = { navigate(if (p != null) "" else null) }
    BackHandler(onBack = back)
    ScrollAwayScaffold(state, modifier.navigationBarsPadding(), header = {
        LayerTopBar(p?.spec?.name ?: "Scheduled", gutter, height = 56.dp, leadingIcon = LayerIcons.Back,
            leadingDescription = "Back", onLeadingClick = back)
    }) { top ->
        LazyColumn(Modifier.fillMaxWidth(), state, contentPadding = PaddingValues(gutter, top + 8.dp, gutter, 24.dp)) {
            if (p == null) {
                scheduledListItems(notificationsOn, access, list, "", navigate)
            } else {
                if (!notificationsOn) item("sched-notify") {
                    Detail("Notifications are off. Check results here.")
                }
                val records = list.history.filter { it.job == p.id }
                item {
                    Definition(p.spec, p.next.takeIf { p.active })
                    if (p.failures >= 3) Detail("Paused after ${p.failures} failed runs.")
                    Actions(p, records.any { it.result.kind == ResultKind.Running }, access, back)
                    SectionTitle("Runs", Modifier.padding(top = 12.dp))
                    if (records.isEmpty()) Detail("No runs yet")
                }
                items(records, key = { it.id }) { r ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(r.result.kind.name + " · " + localTime(r.at), style = MaterialTheme.typography.titleSmall)
                        if (r.result.text.isNotBlank()) SelectionContainer { Text(r.result.text) }
                        r.result.chat?.let { id -> TextButton({ openChat(id) }) { Text("View chat") } }
                    }
                }
            }
        }
    }
}

@Composable
private fun Actions(plan: Plan, running: Boolean, access: Boolean, back: () -> Unit) {
    val jobs = LocalContext.current.jobs
    if (plan.spec.waitHop > 0) {
        WaitCard(plan)
        return
    }
    var deleting by remember { mutableStateOf(false) }
    fun change(action: String) = jobs.change { jobs.approve(Proposal("", action, plan)) }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text("Delete this job?") },
        text = { Text("Stops the job and removes its schedule. Chats and retained runs stay.") },
        confirmButton = { TextButton({ deleting = false; change("remove"); back() }) { Text("Delete") } },
        dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
    )
    if (plan.requiresExactAlarm && !access && plan.state != JobState.Finished) AlarmAccess()
    Row {
        if (running) FilledTonalButton({ jobs.stop(plan.id) }) { Text("Stop") }
        else if (plan.state != JobState.Finished) FilledTonalButton({ change("runNow") }) { Text("Run now") }
        if (plan.active) TextButton({ change("pause") }) { Text("Pause") }
        if (plan.state == JobState.Paused && (access || !plan.requiresExactAlarm)) TextButton({ change("resume") }) { Text("Resume") }
        TextButton({ deleting = true }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
    }
}
