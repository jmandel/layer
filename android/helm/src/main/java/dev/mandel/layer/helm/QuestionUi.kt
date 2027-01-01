package dev.mandel.layer.helm

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerIconButton
import kotlinx.coroutines.delay

/** The card may leave composition while the actions stay on screen. */
internal class QuestionForm(val chat: String, entry: Entry, private val store: QuestionDrafts) {
    val id = entry.id
    val questions = checkNotNull(entry.tool?.questions)
    val items = questions.items
    var draft: QuestionDraft
        get() = store.get(chat, id, items.size)
        set(value) = store.put(chat, id, value)
    var editing by mutableStateOf(false)
    var undo by mutableStateOf(false)
    var focusHeading by mutableStateOf(false)
    var sending by mutableStateOf(false)

    fun go(page: Int) {
        editing = false
        focusHeading = true
        draft = draft.copy(page = page, dismissed = false)
    }
}

@Composable
internal fun QuestionCard(form: QuestionForm, dismiss: () -> Unit) {
    val draft = form.draft
    val page = draft.page
    val q = form.items.getOrNull(page)
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    HelmCard(asks = true) {
        val heading = remember { FocusRequester() }
            val position = "${page + 1} of ${form.items.size}"
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).focusRequester(heading).focusable().semantics(mergeDescendants = true) { heading() }) {
                    if (q != null && form.items.size > 1) Text(position, Modifier.semantics { contentDescription = "Question $position" }, style = type.labelMedium.tabular, color = scheme.onSurfaceVariant)
                    Text(q?.question ?: "Review answers", style = type.titleMedium)
                }
                LayerIconButton(LayerIcons.Close, "Dismiss", onClick = dismiss)
            }
            LaunchedEffect(page, form.focusHeading) {
                if (form.focusHeading) {
                    heading.requestFocus()
                    form.focusHeading = false
                }
            }
            if (q == null) {
                form.items.forEachIndexed { i, item ->
                    Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(TileShape)
                        .clickable(onClickLabel = "Edit answer") { form.go(i) }.padding(vertical = 8.dp)) {
                        Text(item.question, style = type.titleSmall)
                        Text(item.answer(draft.answers[i]) ?: "Choose an answer", style = type.bodyMedium, color = scheme.onSurfaceVariant)
                    }
                }
                if (draft.answers.all { it.skipped }) Text("Choose at least one answer, dismiss or reply below.", style = type.bodyMedium)
            } else key(page) {
                val answer = draft.answers[page]
                val other = q.options.size
                var focusOther by remember { mutableStateOf(false) }
                if (q.multiSelect) Text("Choose all that apply", style = type.bodyMedium, color = scheme.onSurfaceVariant)
                Column(if (q.multiSelect) Modifier else Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    (q.options + Option("Other…")).forEachIndexed { i, option ->
                        val selected = i in answer.selected
                        OptionRow(option, q.multiSelect, selected) {
                            val choices = when {
                                !q.multiSelect -> setOf(i)
                                selected -> answer.selected - i
                                else -> answer.selected + i
                            }
                            focusOther = i == other && other in choices
                            form.draft = draft.change(answer.copy(selected = choices, skipped = false))
                        }
                    }
                }
                if (other in answer.selected) OtherField(form, answer, focusOther) { focusOther = false }
            }
    }
}

@Composable
private fun OptionRow(option: Option, multi: Boolean, selected: Boolean, toggle: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val input = if (multi) Modifier.toggleable(selected, role = Role.Checkbox) { toggle() }
        else Modifier.selectable(selected, role = Role.RadioButton, onClick = toggle)
    Surface(shape = TileShape,
        color = if (selected) scheme.surfaceContainerHigh else scheme.surface,
        contentColor = if (selected) scheme.onSecondaryContainer else scheme.onSurface) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).then(input).padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (multi) Checkbox(selected, onCheckedChange = null)
            else RadioButton(selected, onClick = null)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(option.label, style = type.bodyLarge)
                if (option.recommended) Text("Recommended", style = type.labelMedium)
                option.description?.let {
                    Text(it, style = type.bodyMedium, color = if (selected) scheme.onSecondaryContainer else scheme.onSurfaceVariant)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OtherField(form: QuestionForm, answer: Selection, focus: Boolean, focused: () -> Unit) {
    val manager = LocalFocusManager.current
    val cursor = remember { FocusRequester() }
    val bring = remember { BringIntoViewRequester() }
    val limit = Questions.OTHER_LIMIT
    TextField(answer.other, { text ->
        val clipped = if (text.codePointCount(0, text.length) > limit) text.substring(0, text.offsetByCodePoints(0, limit)) else text
        form.draft = form.draft.change(answer.copy(other = clipped))
    },
        Modifier.fillMaxWidth().focusRequester(cursor).bringIntoViewRequester(bring)
            .onFocusChanged { form.editing = it.isFocused },
        label = { Text("Your answer") }, maxLines = 4,
        supportingText = {
            val feedback = when {
                answer.other.codePointCount(0, answer.other.length) == limit -> "2,000 character limit reached"
                answer.other.isBlank() -> "Enter an answer"
                else -> ""
            }
            if (feedback.isNotEmpty()) Text(feedback, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { manager.clearFocus() }))
    LaunchedEffect(focus) { if (focus) { cursor.requestFocus(); focused() } }
    LaunchedEffect(form.editing, LocalConfiguration.current.screenHeightDp) {
        if (form.editing) bring.bringIntoView()
    }
    DisposableEffect(form) { onDispose { form.editing = false } }
    BackHandler(form.editing) { manager.clearFocus() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun QuestionActions(form: QuestionForm, visible: Boolean, gutter: Dp, returnToCard: () -> Unit, send: () -> Unit) {
    val draft = form.draft
    val page = draft.page
    val count = form.items.size
    val target = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
    LaunchedEffect(form.undo) { if (form.undo) { delay(5000); form.undo = false } }
    FlowRow(Modifier.fillMaxWidth().padding(start = gutter - 12.dp, end = gutter), horizontalArrangement = Arrangement.SpaceBetween) {
        when {
            draft.dismissed -> {
                fun reopen() { form.undo = false; form.go(page); returnToCard() }
                TextButton({ reopen() }, target) {
                    Text(
                        when {
                            form.undo -> "Undo"
                            count == 1 -> "Answer question"
                            else -> "Answer questions"
                        }
                    )
                }
            }
            !visible -> TextButton(returnToCard, target) {
                Text(if (count == 1) "Return to question" else "Return to questions")
            }
            form.sending -> {
                var slow by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) { delay(150); slow = true }
                Box(target, contentAlignment = Alignment.Center) { if (slow) Text("Sending…") }
            }
            else -> {
                if (page > 0) TextButton({ form.go(page - 1) }, target) { Text("Back", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (count > 1 && page < count) {
                    TextButton({
                        form.draft = draft.change(Selection(other = draft.answers[page].other, skipped = true))
                        form.go(page + 1)
                    }, target) { Text("Skip", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    Button({ form.go(page + 1) }, target, enabled = form.items[page].answer(draft.answers[page]) != null) {
                        Text(if (page + 1 == count) "Review" else "Next")
                    }
                } else {
                    if (count == 1) Spacer(Modifier.weight(1f))
                    Button(send, target, enabled = form.questions.reply(draft.answers) != null) {
                        Text(if (count == 1) "Send answer" else "Send answers")
                    }
                }
            }
        }
    }
}

@Composable
internal fun QuestionRow(e: Entry) {
    val t = e.tool ?: return
    val scheme = MaterialTheme.colorScheme
    val title = Tools.title(t)
    val body = Tools.body(t).let { raw ->
        if (raw.startsWith(title)) raw.removePrefix(title).trimStart('\n', ' ') else raw
    }
    var expanded by rememberSaveable(e.id) { mutableStateOf(false) }
    val action = if (body.isEmpty()) Modifier else Modifier.clickable(
        onClickLabel = if (expanded) "Hide choices" else "Show choices"
    ) { expanded = !expanded }
    Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).then(action).padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = scheme.onSurfaceVariant)
        if (expanded) Text(body, style = MaterialTheme.typography.bodyMedium)
        if (t.state == ToolRun.State.FAILED || t.state == ToolRun.State.STOPPED)
            Text(t.output.removePrefix("error: ").ifBlank { "Interrupted" }, style = MaterialTheme.typography.bodyMedium)
    }
}
