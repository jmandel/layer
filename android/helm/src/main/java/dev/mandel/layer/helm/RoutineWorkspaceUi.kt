package dev.mandel.layer.helm

import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
internal fun LazyListScope.routineWorkspaceItems(
    plan: Plan,
    workspace: WorkspaceSnapshot,
    scratchEntries: List<Pair<String, String>>,
    workspaceOpen: Boolean,
    onToggleWorkspace: () -> Unit,
    scratchOpen: Boolean,
    onToggleScratch: () -> Unit,
    onEditPlaybook: () -> Unit,
    onOpenFile: (String?) -> Unit,
    onSelectTriage: () -> Unit,
    onPromoteSkill: () -> Unit,
    onClearScratch: () -> Unit,
    onResetWorkspace: () -> Unit,
) {
    if (!plan.spec.recurring) return
    item("workspace-toggle:${plan.id}") {
        DisclosureRow(
            title = "Workspace",
            expanded = workspaceOpen,
            onToggle = onToggleWorkspace,
            modifier = Modifier.padding(top = 12.dp),
            summary = workspace.summaryLabel(),
        )
    }
    if (!workspaceOpen) return
    item("workspace-playbook:${plan.id}") {
        val ctx = LocalContext.current
        val is24Hour = DateFormat.is24HourFormat(ctx)
        val scheme = MaterialTheme.colorScheme
        HelmCard(Modifier.padding(top = 4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Playbook", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (workspace.updatedAt > 0L && workspace.playbook.isNotBlank()) {
                    val who = workspace.updatedBy?.takeIf { it.isNotBlank() }?.let { "$it · " }.orEmpty()
                    Text(
                        who + formatHumanTime(workspace.updatedAt, is24Hour = is24Hour),
                        style = MaterialTheme.typography.labelSmall.tabular,
                        color = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                    )
                }
            }
            if (workspace.playbook.isBlank()) {
                Text(
                    "No playbook yet. Recurring runs can record learned steps and reusable helpers here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
            } else {
                Text(
                    workspace.playbook,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 6,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onEditPlaybook, Modifier.heightIn(min = 48.dp)) {
                    Text(if (workspace.playbook.isBlank()) "Add playbook" else "Edit")
                }
                if (workspace.playbook.isNotBlank()) {
                    TextButton(onPromoteSkill, Modifier.heightIn(min = 48.dp)) {
                        Text("Promote to skill")
                    }
                }
            }
        }
    }
    if (plan.spec.code == null) {
        item("workspace-triage:${plan.id}") {
            val scheme = MaterialTheme.colorScheme
            val jsFiles = workspace.files.filter { it.path.endsWith(".js") }
            Row(
                Modifier
                    .fillMaxWidth()
                    .then(if (jsFiles.isNotEmpty() || workspace.triage != null) Modifier.clickable(onClick = onSelectTriage) else Modifier)
                    .heightIn(min = 56.dp)
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Automatic check", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        when {
                            workspace.triage != null -> "${workspace.triage} · Runs before the model"
                            !workspace.triageNote.isNullOrBlank() -> workspace.triageNote
                            jsFiles.isEmpty() -> "Save a .js helper to enable zero-LLM checks"
                            else -> "Off · Agent runs every time"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (workspace.triage == null && !workspace.triageNote.isNullOrBlank()) scheme.error else scheme.onSurfaceVariant,
                    )
                }
                if (jsFiles.isNotEmpty() || workspace.triage != null) {
                    Text(
                        if (workspace.triage != null) "Change" else "Choose",
                        style = MaterialTheme.typography.labelLarge,
                        color = scheme.primary,
                    )
                }
            }
        }
    }
    item("workspace-files-header:${plan.id}") {
        SectionHeader("Files", workspace.files.size.toString(), topPad = 12.dp)
    }
    items(workspace.files, key = { "ws-file:${plan.id}:${it.path}" }) { file ->
        val scheme = MaterialTheme.colorScheme
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { onOpenFile(file.path) }
                .heightIn(min = 48.dp)
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                file.path,
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                requestSize(file.bytes),
                style = MaterialTheme.typography.labelSmall.tabular,
                color = scheme.onSurfaceVariant.copy(alpha = 0.72f),
            )
        }
    }
    item("workspace-add-file:${plan.id}") {
        InlineAction("Add file") { onOpenFile(null) }
    }
    if (scratchEntries.isNotEmpty()) {
        item("workspace-scratch-toggle:${plan.id}") {
            DisclosureRow(
                title = "Working data",
                expanded = scratchOpen,
                onToggle = onToggleScratch,
                summary = pluralize(scratchEntries.size, "key"),
            )
        }
        if (scratchOpen) {
            items(scratchEntries, key = { "ws-scratch:${plan.id}:${it.first}" }) { (k, v) ->
                Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(k, style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace))
                    SelectionContainer {
                        Text(
                            v.take(300),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            item("workspace-scratch-clear:${plan.id}") {
                InlineAction("Clear working data", destructive = true, onClick = onClearScratch)
            }
        }
    }
    if (!workspace.isEmpty || scratchEntries.isNotEmpty()) {
        item("workspace-reset:${plan.id}") {
            InlineAction("Reset workspace", destructive = true, onClick = onResetWorkspace)
        }
    }
}

@Composable
internal fun RoutineTriagePickerDialog(
    workspace: WorkspaceSnapshot,
    onDismiss: () -> Unit,
    onChoose: (String?) -> Unit,
) {
    val jsFiles = workspace.files.filter { it.path.endsWith(".js") }
    var picked by remember(workspace) { mutableStateOf(workspace.triage) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Automatic check") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "Choose a workspace .js file exporting (triggerData) => Resolved(data) or Agent(data) to run before invoking the model.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    Modifier.fillMaxWidth().clickable { picked = null }.heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RadioButton(selected = picked == null, onClick = { picked = null })
                    Text("Off (always run agent)", style = MaterialTheme.typography.bodyLarge)
                }
                for (f in jsFiles) {
                    Row(
                        Modifier.fillMaxWidth().clickable { picked = f.path }.heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RadioButton(selected = picked == f.path, onClick = { picked = f.path })
                        Text(f.path, style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace))
                    }
                }
            }
        },
        confirmButton = { TextButton({ onChoose(picked) }) { Text("Save") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun RoutinePlaybookEditor(
    jobId: String,
    initial: WorkspaceSnapshot,
    gutter: Dp,
    modifier: Modifier,
    onBack: () -> Unit,
) {
    val jobs = LocalContext.current.jobs
    val scope = rememberCoroutineScope()
    val original by rememberSaveable(jobId, initial.revision) { mutableStateOf(initial.playbook) }
    val baseRevision by rememberSaveable(jobId, initial.revision) { mutableStateOf(initial.revision) }
    var body by rememberSaveable(jobId, initial.revision, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initial.playbook))
    }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var discard by remember { mutableStateOf(false) }
    val bytes = body.text.trimEnd().toByteArray(Charsets.UTF_8).size
    val dirty = body.text != original
    val valid = bytes <= RoutineWorkspace.MAX_PLAYBOOK_BYTES && '\u0000' !in body.text
    fun leave() { if (!busy) { if (dirty) discard = true else onBack() } }
    BackHandler { leave() }
    if (discard) {
        AlertDialog(
            onDismissRequest = { discard = false },
            title = { Text("Discard changes?") },
            confirmButton = { TextButton(onBack) { Text("Discard", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ discard = false }) { Text("Keep editing") } },
        )
    }
    error?.let { msg ->
        AlertDialog(
            onDismissRequest = { error = null },
            title = { Text("Playbook") },
            text = { Text(msg) },
            confirmButton = { TextButton({ error = null }) { Text("OK") } },
        )
    }
    Column(modifier.navigationBarsPadding().imePadding()) {
        LayerTopBar(
            "Playbook",
            gutter,
            height = 56.dp,
            leadingIcon = LayerIcons.Back,
            leadingDescription = "Back",
            onLeadingClick = ::leave,
            trailing = {
                FilledTonalButton(
                    onClick = {
                        busy = true
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) {
                                    jobs.setWorkspacePlaybook(jobId, body.text, "Owner", expectedRevision = baseRevision)
                                }
                            }.onSuccess { onBack() }
                                .onFailure { error = it.message ?: "Could not save playbook" }
                            busy = false
                        }
                    },
                    enabled = dirty && valid && !busy,
                ) { Text("Save") }
            },
        )
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = gutter, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = body,
                onValueChange = { body = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Instructions & learned notes") },
                minLines = 10,
                enabled = !busy,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                supportingText = {
                    Text(
                        "${requestSize(bytes)} / ${requestSize(RoutineWorkspace.MAX_PLAYBOOK_BYTES)}",
                        style = MaterialTheme.typography.bodySmall.tabular,
                        color = if (bytes > RoutineWorkspace.MAX_PLAYBOOK_BYTES) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
            )
            Text(
                "Injected into every run of this routine across all thread modes.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun RoutineFileEditor(
    jobId: String,
    existing: RoutineFile?,
    activeTriage: String?,
    gutter: Dp,
    modifier: Modifier,
    onBack: () -> Unit,
) {
    val jobs = LocalContext.current.jobs
    val scope = rememberCoroutineScope()
    val creating = existing == null
    var path by rememberSaveable(jobId, existing?.path) { mutableStateOf(existing?.path.orEmpty()) }
    val original by rememberSaveable(jobId, existing?.path, existing?.revision) { mutableStateOf(existing?.body.orEmpty()) }
    var body by rememberSaveable(jobId, existing?.path, existing?.revision, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(existing?.body.orEmpty()))
    }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var discard by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val pathProblem = remember(path) { runCatching { RoutineWorkspace.normalizePath(path); null }.getOrElse { it.message } }
    val bytes = body.text.toByteArray(Charsets.UTF_8).size
    val dirty = body.text != original || (creating && path.isNotBlank())
    val canSave = pathProblem == null && bytes <= RoutineWorkspace.MAX_FILE_BYTES && '\u0000' !in body.text && (creating || body.text != original)
    fun leave() { if (!busy) { if (dirty) discard = true else onBack() } }
    BackHandler { leave() }
    if (discard) {
        AlertDialog(
            onDismissRequest = { discard = false },
            title = { Text("Discard changes?") },
            confirmButton = { TextButton(onBack) { Text("Discard", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ discard = false }) { Text("Keep editing") } },
        )
    }
    if (deleting && existing != null) {
        val disablesTriage = activeTriage == existing.path
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Delete ${existing.path}?") },
            text = {
                Text(
                    if (disablesTriage) "This file is the active automatic check. Deleting it disables automatic checks until another .js file is selected."
                    else "Remove ${existing.path} from this routine's workspace.",
                )
            },
            confirmButton = {
                TextButton({
                    deleting = false
                    busy = true
                    scope.launch {
                        runCatching { withContext(Dispatchers.IO) { jobs.removeWorkspaceFile(jobId, existing.path, "Owner") } }
                            .onSuccess { onBack() }
                            .onFailure { error = it.message ?: "Could not delete file" }
                        busy = false
                    }
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
        )
    }
    error?.let { msg ->
        AlertDialog(
            onDismissRequest = { error = null },
            title = { Text("Workspace file") },
            text = { Text(msg) },
            confirmButton = { TextButton({ error = null }) { Text("OK") } },
        )
    }
    Column(modifier.navigationBarsPadding().imePadding()) {
        LayerTopBar(
            if (creating) "New file" else existing!!.path,
            gutter,
            height = 56.dp,
            leadingIcon = LayerIcons.Back,
            leadingDescription = "Back",
            onLeadingClick = ::leave,
            trailing = {
                FilledTonalButton(
                    onClick = {
                        busy = true
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) {
                                    jobs.writeWorkspaceFile(
                                        jobId,
                                        path,
                                        body.text,
                                        "Owner",
                                        expectedRevision = existing?.revision,
                                    )
                                }
                            }.onSuccess { onBack() }
                                .onFailure { error = it.message ?: "Could not save file" }
                            busy = false
                        }
                    },
                    enabled = canSave && !busy,
                ) { Text("Save") }
            },
        )
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = gutter, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (creating) {
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("File path") },
                    placeholder = { Text("check.js") },
                    singleLine = true,
                    enabled = !busy,
                    supportingText = {
                        if (path.isNotBlank() && pathProblem != null) {
                            Text(pathProblem, color = MaterialTheme.colorScheme.error)
                        }
                    },
                )
            }
            OutlinedTextField(
                value = body,
                onValueChange = { body = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Contents") },
                minLines = 12,
                enabled = !busy,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                supportingText = {
                    Text(
                        "${requestSize(bytes)} / ${requestSize(RoutineWorkspace.MAX_FILE_BYTES)}",
                        style = MaterialTheme.typography.bodySmall.tabular,
                        color = if (bytes > RoutineWorkspace.MAX_FILE_BYTES) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
            )
            if (!creating) {
                InlineAction("Delete file", destructive = true) { deleting = true }
            }
        }
    }
}

internal fun buildPromotedSkillBody(routineName: String, playbook: String, files: List<RoutineFile>): String =
    buildString {
        append(playbook.trim())
        val small = files.filter { it.bytes in 1..4096 }.take(3)
        for (f in small) {
            val lang = when (f.path.substringAfterLast('.', "").lowercase()) {
                "js" -> "js"
                "py" -> "python"
                "sh" -> "bash"
                "json" -> "json"
                else -> ""
            }
            val block = "\n\n## ${f.path}\n```$lang\n${f.body.trimEnd()}\n```"
            if (length + block.length <= Skills.MAX) append(block)
        }
    }.ifBlank { "Guide promoted from $routineName." }.take(Skills.MAX)
