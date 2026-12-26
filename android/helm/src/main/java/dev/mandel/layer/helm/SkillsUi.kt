package dev.mandel.layer.helm

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerTopBar
import dev.mandel.layer.design.PillSearch
import dev.mandel.layer.design.ScrollAwayScaffold
import dev.mandel.layer.design.SectionTitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SkillLibrary(
    val notes: List<String>, val skills: List<Skills.Skill>, val conflicts: List<SkillConflict>, val detail: SkillDetail? = null,
)

private fun skillTitle(name: String) = name.replace('-', ' ').replaceFirstChar { it.uppercase() }

internal fun androidx.compose.foundation.lazy.LazyListScope.skillsListItems(
    data: SkillLibrary, query: String, onSelect: (String) -> Unit,
    onForgetNote: (String) -> Unit, onResolveConflict: (SkillConflict, Boolean) -> Unit,
) {
    val term = query.trim()
    val rows = data.skills.filter {
        term.isEmpty() || it.name.contains(term, true) || it.name.replace('-', ' ').contains(term, true) || it.about.contains(term, true)
    }
    items(data.conflicts, key = { "conflict:" + it.name }) { conflict ->
        ConflictRow(conflict) { keep -> onResolveConflict(conflict, keep) }
    }
    if (term.isEmpty() && data.notes.isNotEmpty()) {
        item("skills-about") { SectionTitle("About you", Modifier.padding(top = 12.dp)) }
        items(data.notes, key = { "note:$it" }) { note ->
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(note, Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodyLarge)
                LayerIconButton(LayerIcons.Trash, "Forget", onClick = { onForgetNote(note) })
            }
        }
    }
    if (rows.isEmpty()) {
        item("skills-empty") {
            Text(
                if (term.isEmpty()) "No skills yet" else "No matching skills",
                Modifier.fillMaxWidth().padding(vertical = 24.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    for (learned in listOf(true, false)) {
        val group = rows.filter { (it.source == SkillSource.LEARNED) == learned }
        if (group.isEmpty()) continue
        item("skills-sec-$learned") { SectionTitle(if (learned) "Learned" else "Built in", Modifier.padding(top = 16.dp)) }
        items(group, key = { "skill:${it.name}" }) { skill ->
            Column(Modifier.fillMaxWidth().clickable { onSelect(skill.name) }.padding(vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(skillTitle(skill.name), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    if (skill.source == SkillSource.CUSTOMIZED) Badge(skill.source)
                }
                Text(skill.about, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Focused reader/editor screen for one skill, or for creating a new one ([initial] == ""). */
@Composable
internal fun SkillDetailScreen(initial: String, gutter: Dp, modifier: Modifier, onBack: () -> Unit) {
    val agent = LocalContext.current.agent
    val revision by agent.skills.revision.collectAsState()
    val scope = rememberCoroutineScope()
    var selected by rememberSaveable(initial) { mutableStateOf(initial.ifEmpty { null }) }
    var editing by rememberSaveable(initial) { mutableStateOf(initial.isEmpty()) }
    var library by remember { mutableStateOf<SkillLibrary?>(null) }
    var reload by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val name = selected
    LaunchedEffect(name, revision, reload) {
        runCatching {
            withContext(Dispatchers.IO) {
                SkillLibrary(emptyList(), agent.skills.all(), emptyList(), name?.let(agent.skills::detail))
            }
        }.onSuccess { library = it }.onFailure { error = it.message }
    }
    fun change(block: () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                runCatching { withContext(Dispatchers.IO) { block() } }
                    .onSuccess { next ->
                        if (next == null) onBack() else { selected = next; editing = false; reload++ }
                    }
                    .onFailure { error = it.message ?: "Couldn't save changes" }
            } finally { busy = false }
        }
    }
    error?.let { message ->
        AlertDialog(onDismissRequest = { error = null }, title = { Text("Skills") },
            text = { Text(message) }, confirmButton = { TextButton({ error = null }) { Text("OK") } })
    }
    val pane = modifier.navigationBarsPadding().imePadding()
    val data = library ?: return
    val detail = data.detail?.takeIf { it.name == name }
    if (editing) {
        SkillEditor(detail, data.skills.map { it.name }, gutter, pane, busy, { if (name == null) onBack() else editing = false }) { from, title, text, rev, allowAgent ->
            change { agent.saveSkill(from, title, text, rev, allowAgent) }
        }
        return
    }
    BackHandler { onBack() }
    key(name) {
        SkillReader(detail, gutter, pane, onBack, { editing = true }) { item ->
            change {
                if (item.source == SkillSource.CUSTOMIZED) {
                    agent.resetSkill(item.name, item.revision)
                    item.name
                } else {
                    agent.forgetSkill(item.name, item.revision)
                    null
                }
            }
        }
    }
}

@Composable
internal fun Knows(gutter: Dp, modifier: Modifier, onBack: () -> Unit) {
    val agent = LocalContext.current.agent
    val revision by agent.skills.revision.collectAsState()
    val scope = rememberCoroutineScope()
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var filter by rememberSaveable { mutableStateOf("") }
    var library by remember { mutableStateOf<SkillLibrary?>(null) }
    var reload by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val state = rememberLazyListState()
    val name = selected
    LaunchedEffect(name, revision, reload) {
        runCatching {
            withContext(Dispatchers.IO) {
                SkillLibrary(agent.chats.notes(), agent.skills.all(), agent.skills.conflicts(), name?.let(agent.skills::detail))
            }
        }.onSuccess { library = it }.onFailure { error = it.message }
    }

    fun change(block: () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                runCatching { withContext(Dispatchers.IO) { block() } }
                    .onSuccess { selected = it; editing = false; reload++ }
                    .onFailure { error = it.message ?: "Couldn't save changes" }
            } finally { busy = false }
        }
    }

    error?.let { message ->
        AlertDialog(onDismissRequest = { error = null }, title = { Text("What Helm knows") },
            text = { Text(message) }, confirmButton = { TextButton({ error = null }) { Text("OK") } })
    }
    val pane = modifier.navigationBarsPadding().imePadding()
    val back = { if (name == null) onBack() else selected = null }
    BackHandler(enabled = !editing) { back() }
    val data = library ?: return
    val detail = data.detail?.takeIf { it.name == name }
    if (editing) {
        SkillEditor(detail, data.skills.map { it.name }, gutter, pane, busy, { editing = false }) { from, title, text, rev, allowAgent ->
            change { agent.saveSkill(from, title, text, rev, allowAgent) }
        }
        return
    }
    if (name != null) {
        key(name) {
            SkillReader(detail, gutter, pane, back, { editing = true }) { item ->
                change {
                    if (item.source == SkillSource.CUSTOMIZED) {
                        agent.resetSkill(item.name, item.revision)
                        item.name
                    } else {
                        agent.forgetSkill(item.name, item.revision)
                        null
                    }
                }
            }
        }
        return
    }

    val term = filter.trim()
    var focused by remember { mutableStateOf(false) }
    ScrollAwayScaffold(state, pane, pinned = focused || term.isNotEmpty(), header = {
        LayerTopBar("What Helm knows", gutter, height = 56.dp, leadingIcon = LayerIcons.Back,
            leadingDescription = "Back", onLeadingClick = back, trailing = {
                LayerIconButton(LayerIcons.Add, "New skill", onClick = { editing = true })
            })
    }) { top ->
        LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(gutter, top + 8.dp, gutter, 24.dp)) {
            item { PillSearch(filter, { filter = it }, "Filter skills", Modifier.onFocusChanged { focused = it.hasFocus }) }
            skillsListItems(
                data, filter,
                onSelect = { selected = it },
                onForgetNote = { note -> change { agent.forgetNote(note); null } },
                onResolveConflict = { conflict, keep -> change { agent.resolveSkill(conflict, keep); null } },
            )
        }
    }
}

@Composable
private fun Badge(source: SkillSource) {
    StatusBadge(when (source) {
        SkillSource.BUILT_IN -> "Built in"
        SkillSource.CUSTOMIZED -> "Customized"
        SkillSource.LEARNED -> "Learned"
    })
}

@Composable
private fun ConflictRow(conflict: SkillConflict, resolve: (Boolean) -> Unit) {
    var review by remember(conflict) { mutableStateOf(false) }
    InlineAction("Review sync conflict · " + skillTitle(conflict.name)) { review = true }
    if (review) AlertDialog(onDismissRequest = { review = false }, title = { Text("Choose a version") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("The selected version will replace the other on your devices.")
                for ((label, value) in listOf("This device" to conflict.local, "Synced" to conflict.remote)) {
                    SectionTitle(label, Modifier.padding(top = 12.dp))
                    SelectionContainer { Text(value.text ?: "Deleted") }
                }
            }
        },
        confirmButton = { TextButton({ resolve(true) }) { Text("Keep this device") } },
        dismissButton = { TextButton({ resolve(false) }) { Text("Use synced") } })
}

@Composable
private fun SkillReader(
    skill: SkillDetail?, gutter: Dp, modifier: Modifier, back: () -> Unit, edit: () -> Unit, remove: (SkillDetail) -> Unit,
) {
    val state = rememberLazyListState()
    var original by rememberSaveable { mutableStateOf(false) }
    var confirm by rememberSaveable { mutableStateOf<String?>(null) }
    ScrollAwayScaffold(state, modifier, header = {
        LayerTopBar(skill?.name?.let(::skillTitle) ?: "Skill", gutter, height = 56.dp, leadingIcon = LayerIcons.Back,
            leadingDescription = "Back", onLeadingClick = back, trailing = {
                if (skill != null && !original) TextButton(edit) { Text("Edit") }
            })
    }) { top ->
        LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(gutter, top + 8.dp, gutter, 24.dp)) {
            if (skill == null) {
                item { Text("Skill unavailable") }
                return@LazyColumn
            }
            val custom = skill.source == SkillSource.CUSTOMIZED
            val action = if (custom) "Reset to built-in" else "Delete"
            item {
                Badge(if (original) SkillSource.BUILT_IN else skill.source)
                if (skill.agentEditable) {
                    Text(
                        "Helm and routines can update this guide",
                        Modifier.padding(top = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (custom) InlineAction(if (original) "View customized" else "View original") { original = !original }
                SelectionContainer {
                    Text(if (original) skill.original.orEmpty() else skill.text, Modifier.padding(vertical = 16.dp),
                        style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                }
                if (skill.source == SkillSource.LEARNED) InlineAction("Rename", onClick = edit)
                if (skill.source != SkillSource.BUILT_IN) InlineAction(action, destructive = true) {
                    confirm = skill.revision
                }
                if (confirm == skill.revision) AlertDialog(
                    onDismissRequest = { confirm = null }, title = { Text("$action?") },
                    text = { Text(if (custom) "Removes your changes on synced devices and restores the original guide."
                        else "Removes ${skillTitle(skill.name)} from your synced devices.") },
                    confirmButton = { TextButton({ confirm = null; remove(skill) }) { Text(action, color = MaterialTheme.colorScheme.error) } },
                    dismissButton = { TextButton({ confirm = null }) { Text("Cancel") } },
                )
            }
        }
    }
}

@Composable
private fun SkillEditor(
    item: SkillDetail?, names: List<String>, gutter: Dp, modifier: Modifier, busy: Boolean,
    back: () -> Unit, save: (String?, String, String, String?, Boolean) -> Unit,
) {
    // Freeze the base independently of sync updates, including across Activity recreation.
    val base by rememberSaveable { mutableStateOf(item?.name) }
    val revision by rememberSaveable { mutableStateOf(item?.revision) }
    val original by rememberSaveable { mutableStateOf(item?.text?.removeSuffix("\n").orEmpty()) }
    val locked by rememberSaveable { mutableStateOf(item?.original != null) }
    val initialEditable by rememberSaveable { mutableStateOf(item?.agentEditable ?: false) }
    var fork by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf(base.orEmpty()) }
    var body by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(original)) }
    var allowAgent by rememberSaveable { mutableStateOf(initialEditable) }
    var discard by rememberSaveable { mutableStateOf(false) }
    val from = base.takeUnless { fork }
    val stale = from != null && revision != item?.revision
    val canAgentUpdate = !(locked && !fork)
    val dirty = body.text != original || name != base.orEmpty() || (canAgentUpdate && allowAgent != initialEditable)
    val problem = Skills.problem(name, body.text, from, names)
    fun leave() { if (!busy) { if (dirty) discard = true else back() } }
    BackHandler { leave() }
    if (discard) AlertDialog(onDismissRequest = { discard = false }, title = { Text("Discard changes?") },
        confirmButton = { TextButton(back) { Text("Discard", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton({ discard = false }) { Text("Keep editing") } })
    Column(modifier) {
        LayerTopBar(if (from == null) "New skill" else "Edit skill", gutter, height = 56.dp,
            leadingIcon = LayerIcons.Back, leadingDescription = "Back", onLeadingClick = ::leave, trailing = {
                FilledTonalButton({ save(from, name, body.text, revision.takeUnless { fork }, canAgentUpdate && allowAgent) },
                    enabled = dirty && problem == null && !busy && !stale) { Text("Save") }
            })
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = gutter, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (stale) Text("This skill changed. Go back to reload or save as new.", color = MaterialTheme.colorScheme.error)
            if (locked && !fork) Text("Your changes replace the built-in guide until you reset it.")
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") },
                readOnly = locked && !fork, singleLine = true, enabled = !busy,
                supportingText = { Text(Skills.clean(name).ifEmpty { "Use a short, descriptive name" }) })
            if (from != null) InlineAction("Save as new") { fork = true; name = "" }
            if (problem != null && (dirty || from != null)) Text(problem, color = MaterialTheme.colorScheme.error)
            if (canAgentUpdate) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(allowAgent, enabled = !busy, role = Role.Switch) { allowAgent = it },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Allow Helm to update", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "Helm and routines can edit this guide",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = allowAgent, onCheckedChange = null, enabled = !busy)
                }
            }
            OutlinedTextField(body, { body = it }, Modifier.fillMaxWidth(), label = { Text("Guide") }, minLines = 8,
                enabled = !busy, textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                supportingText = { Text("${body.text.length} / ${Skills.MAX}", style = MaterialTheme.typography.bodySmall.tabular) })
            Text(Skills.first(body.text).ifEmpty { "The first line tells Helm when to use this guide." },
                style = MaterialTheme.typography.bodyMedium)
        }
    }
}
