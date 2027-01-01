package dev.mandel.layer.helm

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.TileShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SkillLibrary(
    val notes: List<String>, val skills: List<Skills.Skill>, val conflicts: List<SkillConflict>,
)

private fun skillTitle(name: String) = name.replace('-', ' ').replaceFirstChar { it.uppercase() }

internal fun androidx.compose.foundation.lazy.LazyListScope.skillsListItems(
    data: SkillLibrary, query: String, selected: String?, onSelect: (String) -> Unit,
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
        item("skills-about") { SectionHeader("About you", data.notes.size.toString(), topPad = 12.dp) }
        items(data.notes, key = { "note:$it" }) { note ->
            NoteRow(note) { onForgetNote(note) }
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
        item("skills-sec-$learned") { SectionHeader(if (learned) "Learned" else "Built in", group.size.toString()) }
        items(group, key = { "skill:${it.name}" }) { skill ->
            HelmRow(skillTitle(skill.name), listOfNotNull(provenance(skill.source).takeIf { skill.source == SkillSource.CUSTOMIZED },
                skill.about.lineSequence().firstOrNull(String::isNotBlank)?.trim()).joinToString(" · "),
                Presence.Idle, null, selected = skill.name == selected, { onSelect(skill.name) }, null, gutter = 0.dp)
        }
    }
}

/** Something Helm remembers about the owner. Holding it offers to forget it, and Home then offers to undo that. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun NoteRow(note: String, forget: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var whole by rememberSaveable(note) { mutableStateOf(false) }
    val feel = LocalHapticFeedback.current
    Box {
        Text(note, Modifier.bleed(8.dp).fillMaxWidth().clip(TileShape)
            .semantics { customActions = listOf(CustomAccessibilityAction("Delete note") { forget(); true }) }
            .combinedClickable(onLongClickLabel = "Note options", onLongClick = {
                feel.performHapticFeedback(HapticFeedbackType.LongPress)
                menu = true
            }) { whole = !whole }
            .heightIn(min = 48.dp).wrapContentHeight().padding(8.dp),
            style = MaterialTheme.typography.bodyMedium, maxLines = if (whole) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis)
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ Text("Delete note", color = MaterialTheme.colorScheme.error) }, { menu = false; forget() })
        }
    }
}

/** Focused reader/editor screen for one skill, or for creating a new one ([initial] == ""). */
@Composable
internal fun SkillDetailScreen(
    initial: String?,
    gutter: Dp,
    modifier: Modifier,
    prefillName: String = "",
    prefillBody: String = "",
    copy: (String) -> Unit,
    onSaved: (String) -> Unit,
    onBack: () -> Unit,
) {
    val agent = LocalContext.current.agent
    val revision by agent.skills.revision.collectAsState()
    val scope = rememberCoroutineScope()
    val name = initial
    var editing by rememberSaveable { mutableStateOf(name == null) }
    var detail by remember { mutableStateOf<SkillDetail?>(null) }
    var names by remember { mutableStateOf<List<String>?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var loadFailed by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(name, revision, reload, editing) {
        loadFailed = false
        runCatching {
            withContext(Dispatchers.IO) {
                name?.let(agent.skills::detail) to if (editing) agent.skills.all().map { it.name } else null
            }
        }.onSuccess {
            detail = it.first
            names = it.second
            loaded = true
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            loadFailed = true
        }
    }
    val navigation = LocalNavigation.current
    fun change(block: () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                runCatching { withContext(Dispatchers.IO) { block() } }
                    .onSuccess { next ->
                        navigation.dirty = false
                        when (next) {
                            null -> onBack()
                            name -> { editing = false; reload++ }
                            else -> onSaved(next)
                        }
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
    val item = detail
    val loading = !loaded || (editing && names == null)
    if (loading || (!editing && item == null) || (loadFailed && !editing)) {
        Column(pane) {
            DetailBar(name?.let(::skillTitle) ?: "New skill", gutter, when {
                loadFailed -> "Couldn’t load skill"
                loading -> "Loading…"
                else -> "Skill unavailable"
            }, onBack)
            if (loadFailed) TextButton({ reload++ }) { Text("Retry") }
        }
        return
    }
    if (editing) {
        SkillEditor(
            name, item,
            names.orEmpty(),
            gutter,
            pane,
            busy,
            prefillName = if (detail == null) prefillName else "",
            prefillBody = if (detail == null) prefillBody else "",
            back = { if (name == null) onBack() else editing = false },
        ) { from, title, text, rev, allowAgent ->
            change { agent.saveSkill(from, title, text, rev, allowAgent) }
        }
        return
    }
    SkillReader(requireNotNull(item), gutter, pane, onBack, copy, { editing = true }) {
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

private fun provenance(source: SkillSource) = when (source) {
    SkillSource.BUILT_IN -> "Built in"
    SkillSource.CUSTOMIZED -> "Customized"
    SkillSource.LEARNED -> "Learned"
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
                    HelmSectionTitle(label, Modifier.padding(top = 12.dp))
                    SelectionContainer { Text(value.text ?: "Deleted") }
                }
            }
        },
        confirmButton = { TextButton({ resolve(true) }) { Text("Keep local version") } },
        dismissButton = { TextButton({ resolve(false) }) { Text("Keep synced version") } })
}

@Composable
private fun SkillReader(
    skill: SkillDetail, gutter: Dp, modifier: Modifier, back: () -> Unit, copy: (String) -> Unit,
    edit: () -> Unit, remove: () -> Unit,
) {
    val custom = skill.source == SkillSource.CUSTOMIZED
    var showOriginal by rememberSaveable(skill.revision) { mutableStateOf(false) }
    val original = custom && showOriginal
    val text = if (original) skill.original.orEmpty() else skill.text
    val action = if (custom) "Reset to original" else "Delete skill"
    var confirm by rememberSaveable { mutableStateOf<String?>(null) }
    val subtitle = provenance(if (original) SkillSource.BUILT_IN else skill.source) +
        if (skill.agentEditable) " · Editable by Helm" else ""
    Column(modifier) {
        DetailBar(skillTitle(skill.name), gutter, subtitle, back,
            actions = buildList {
                add("Copy" to { copy(text) })
                if (custom) add((if (original) "Show customized" else "Show original") to { showOriginal = !original })
            },
            destructive = if (skill.source == SkillSource.BUILT_IN) emptyList()
                else listOf(action to { confirm = skill.revision }),
        ) {
            if (!original) TextButton(edit) { Text("Edit") }
        }
        SelectionContainer {
            Markdown(text, copy, Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(gutter, 16.dp), measure = ReadingMeasure)
        }
    }
    if (confirm == skill.revision) AlertDialog(
        onDismissRequest = { confirm = null }, title = { Text("$action?") },
        text = { Text(if (custom) "Removes your changes on synced devices and restores the original skill."
            else "Removes ${skillTitle(skill.name)} from your synced devices.") },
        confirmButton = { TextButton({ confirm = null; remove() }) { Text(action, color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton({ confirm = null }) { Text("Cancel") } },
    )
}

@Composable
private fun SkillEditor(
    slug: String?, item: SkillDetail?, names: List<String>, gutter: Dp, modifier: Modifier, busy: Boolean,
    prefillName: String = "", prefillBody: String = "",
    back: () -> Unit, save: (String?, String, String, String?, Boolean) -> Unit,
) {
    // Freeze the base independently of sync updates, including across Activity recreation.
    val base by rememberSaveable { mutableStateOf(slug) }
    val revision by rememberSaveable { mutableStateOf(item?.revision) }
    val original by rememberSaveable { mutableStateOf(item?.text?.removeSuffix("\n").orEmpty()) }
    val locked by rememberSaveable { mutableStateOf(item?.original != null) }
    val initialEditable by rememberSaveable { mutableStateOf(item?.agentEditable ?: false) }
    val toggleAllowed by rememberSaveable { mutableStateOf(item?.canToggleAgentEdit ?: true) }
    var fork by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf(base ?: prefillName) }
    var body by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(if (item != null) original else prefillBody)) }
    var allowAgent by rememberSaveable { mutableStateOf(initialEditable) }
    val from = base.takeUnless { fork }
    val stale = from != null && (item == null || revision != item.revision)
    val canAgentUpdate = fork || toggleAllowed
    val dirty = body.text != original || name != base.orEmpty() || (canAgentUpdate && allowAgent != initialEditable)
    val problem = Skills.problem(name, body.text, from, names)
    val navigation = trackEditor(dirty)
    fun leave() { if (!busy) navigation.guard { back() } }
    BackHandler { leave() }
    Column(modifier) {
        DetailBar(if (from == null) "New skill" else "Edit skill", gutter, from?.let(::skillTitle), { leave() },
            actions = if (from == null || busy) emptyList() else listOf("Save as new" to { fork = true; name = "" }),
        ) {
            FilledTonalButton({ save(from, name, body.text, revision.takeUnless { fork }, canAgentUpdate && allowAgent) },
                enabled = dirty && problem == null && !busy && !stale) { Text("Save") }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = gutter, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (stale) Text("This skill changed. Go back to reload or save as new.", color = MaterialTheme.colorScheme.error)
            if (locked && !fork) Text("Your changes replace the built-in skill until you reset it.")
            val cleaned = Skills.clean(name)
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") },
                readOnly = locked && !fork, singleLine = true, enabled = !busy,
                supportingText = {
                    val hint = when {
                        name.isBlank() -> "Use a short, descriptive name"
                        cleaned.isNotEmpty() && cleaned != name.trim() -> "Saved as $cleaned"
                        else -> ""
                    }
                    if (hint.isNotEmpty()) Text(hint)
                })
            if (problem != null && (dirty || from != null)) Text(problem, color = MaterialTheme.colorScheme.error)
            if (canAgentUpdate) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(allowAgent, enabled = !busy, role = Role.Switch) { allowAgent = it },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Allow Helm and routines to update", style = MaterialTheme.typography.bodyLarge)
                    }
                    Switch(checked = allowAgent, onCheckedChange = null, enabled = !busy)
                }
            }
            OutlinedTextField(body, { body = it }, Modifier.fillMaxWidth(), label = { Text("Instructions") }, minLines = 8,
                enabled = !busy, textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                supportingText = { Text("${body.text.length} / ${Skills.MAX}", style = MaterialTheme.typography.bodySmall.tabular) })
            if (body.text.isBlank()) {
                Text("The first line tells Helm when to use this skill.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
