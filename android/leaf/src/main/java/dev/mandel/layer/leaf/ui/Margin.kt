package dev.mandel.layer.leaf.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.mandel.layer.client.inference.*
import dev.mandel.layer.design.*
import dev.mandel.layer.leaf.*
import dev.mandel.layer.leaf.core.*
import dev.mandel.layer.leaf.margin.*
import dev.mandel.layer.leaf.reader.Target
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOn

@Composable
internal fun CloudPreference(route: ModelInfo?, confirm: Boolean, change: (Boolean) -> Unit) {
    if (route == null || route.provider.local) return
    val provider = route.provider.label
    Toggle("Ask before sending my question and excerpts to $provider", confirm, change)
    Text(if (confirm) "Tap Ask to review the full prompt before sending."
        else "Tap Ask to send the prompt to $provider outside Layer’s encrypted sync. Leaf skips review for all cloud models.",
        style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun MarginTasks(selected: Boolean, choose: (Starter) -> Unit) {
    val state = rememberLazyListState()
    val surface = MaterialTheme.colorScheme.surfaceContainerLow
    LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.drawWithContent {
            drawContent()
            val rtl = layoutDirection == LayoutDirection.Rtl
            val edge = 16.dp.toPx()
            val clear = surface.copy(alpha = 0f)
            if (if (rtl) state.canScrollForward else state.canScrollBackward)
                drawRect(Brush.horizontalGradient(listOf(surface, clear), endX = edge))
            if (if (rtl) state.canScrollBackward else state.canScrollForward)
                drawRect(Brush.horizontalGradient(listOf(clear, surface), startX = size.width - edge))
        }) {
        items(Starter.options(selected)) { task ->
            AssistChip({ choose(task) }, { Text(task.label, maxLines = 1) })
        }
    }
}

@Composable
internal fun ModelRow(caps: Capabilities?, route: ModelInfo?, choose: (ModelInfo) -> Unit,
                      access: () -> Unit, settings: () -> Unit) {
    val granted = route != null && caps?.granted(route) == true
    val choices = caps?.ready().orEmpty()
    val padding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
    fun label(model: ModelInfo) = (if (model.provider.local) "On device · " else "Cloud · ") + model.label
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (choices.isEmpty()) {
            Text("No model ready", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        } else Box(Modifier.weight(1f)) {
            var picking by remember { mutableStateOf(false) }
            TextButton({ picking = true }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                Text(route?.let(::label) ?: "Choose a model", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(picking, { picking = false }) {
                val preferred = caps?.preferred()
                choices.sortedBy { it != preferred }.forEach { choice ->
                    DropdownMenuItem(text = { Text(label(choice)) }, onClick = {
                        picking = false
                        choose(choice)
                    })
                }
                DropdownMenuItem(text = { Text("Layer models") }, onClick = { picking = false; settings() })
            }
        }
        if (choices.isEmpty() && caps?.cloudGranted == true) {
            FilledTonalButton(settings, contentPadding = padding) { Text("Layer models") }
        } else if (caps?.cloudGranted != true || route != null && !granted) {
            FilledTonalButton(access, contentPadding = padding) {
                Text(if (granted) "Allow cloud" else "Allow in Layer")
            }
            if (choices.isEmpty()) LayerIconButton(LayerIcons.Settings, "Layer models", settings)
        }
    }
}

@Composable
fun Margin(activity: MainActivity, c: LeafController, open: Open, cut: Boundary, anchor: Target,
           dismiss: () -> Unit) {
    val client = remember { LayerInference(activity) }
    val scope = rememberCoroutineScope()
    var foreground by remember { mutableStateOf(false) }
    var caps by remember { mutableStateOf<Capabilities?>(null) }
    var model by remember { mutableStateOf<ModelInfo?>(null) }
    var available by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(true) }
    var initialized by remember { mutableStateOf(false) }
    val prefs = c.marginPreferences
    fun confirmation(value: Boolean) {
        confirm = value
        prefs.value.edit().putBoolean("confirm", value).apply()
    }
    val session = remember(open, cut) {
        MarginSession(scope, c.marginRequests, open.item, cut,
            active = { foreground && c.opened.value === open && !open.parked },
            history = {
                withContext(Dispatchers.IO) {
                    val index = Index(c.db, open.item.id)
                    index.prepare(open.reader, cut.unit) {}
                    index.recap(cut)
                }
            },
            capabilities = { client.capabilities() },
            submit = { client.generate(it).flowOn(Dispatchers.IO) })
    }
    DisposableEffect(activity, session) {
        var loading: Job? = null
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    foreground = true
                    loading = scope.launch {
                        val store = withContext(Dispatchers.IO) { prefs.value.also { it.all } }
                        confirm = store.getBoolean("confirm", true)
                        available = withContext(Dispatchers.IO) { LayerInference.isAvailable(activity) }
                        val current = if (available) client.capabilities() else null
                        caps = current
                        model = current?.initialModel(store.getString("model", null), store.getString("account", null))
                        initialized = true
                    }
                }
                Lifecycle.Event.ON_PAUSE -> {
                    foreground = false
                    initialized = false
                    loading?.cancel()
                    session.clear()
                }
                else -> Unit
            }
        }
        activity.lifecycle.addObserver(observer)
        onDispose {
            activity.lifecycle.removeObserver(observer)
            loading?.cancel()
            session.clear()
        }
    }
    // Composition cancels loading and generation. Wait for callbackFlow to
    // finish its remote cancel before unbinding, entirely off the UI thread.
    DisposableEffect(scope) {
        onDispose {
            c.io.launch {
                scope.coroutineContext.job.join()
                client.unbind()
            }
        }
    }
    val route = model?.takeIf { initialized }
    MarginForm(session, route?.takeIf { caps?.granted(it) == true }, confirm,
        rememberApproval = { confirmation(false) },
        save = {
            val sent = session.sent ?: return@MarginForm
            c.mark(open, anchor.locator, anchor.passage, if (anchor.quote.isEmpty()) -1 else 0,
                "Model-generated · ${sent.model.label}\n${session.draft.question}\n\n${session.answer}")
            dismiss()
        }) {
        if (!initialized) Text("Checking models…")
        else if (!available) Text("Install Layer to ask a question.")
        else {
            ModelRow(caps, route, { choice ->
                session.clear()
                model = choice
                prefs.value.edit().putString("model", choice.id).putString("account", choice.accountId).apply()
            }, access = { runCatching { activity.startActivity(client.requestAccessIntent()) } },
                settings = { runCatching { activity.startActivity(client.settingsIntent()) } })
            CloudPreference(route, confirm) { confirmation(it) }
        }
    }
}

@Composable
internal fun SelectionQuote(quote: String) {
    if (quote.isNotEmpty()) {
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.padding(12.dp)) {
                Text("Selected text", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(quote, Modifier.heightIn(max = 112.dp).verticalScroll(rememberScrollState()))
            }
        }
    }
}

@Composable
internal fun MarginForm(session: MarginSession, model: ModelInfo?, confirm: Boolean,
                        rememberApproval: () -> Unit, save: () -> Unit, controls: @Composable () -> Unit) {
    val focus = LocalFocusManager.current
    val scroll = rememberScrollState()
    val quote = session.cut.selection
    val draft = session.draft
    val review = session.review
    val running = session.running
    val ready = model != null && draft.ready && !running && review == null
    fun ask() {
        if (!ready) return
        focus.clearFocus()
        session.ask(model, confirm)
    }
    LaunchedEffect(running, review) {
        if (running || review != null) scroll.scrollTo(0)
    }
    if (running) Row(verticalAlignment = Alignment.CenterVertically) {
        Text(session.status, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        TextButton(session::clear) { Text("Cancel") }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (review != null) {
            val provider = review.model.provider.label
            SectionTitle("Review prompt for $provider")
            Text("This prompt goes outside Layer’s encrypted sync.", style = MaterialTheme.typography.bodySmall)
            Text(review.prompt.body)
            Row {
                Button({ session.ask(review.model, confirm, review) }) { Text("Send to $provider") }
                TextButton(session::clear) { Text("Cancel") }
            }
            TextButton({
                rememberApproval()
                session.ask(review.model, false, review)
            }) { Text("Send and remember cloud approval for Leaf") }
            return@Column
        }
        SelectionQuote(quote)
        OutlinedTextField(draft.question, { session.edit(draft.edit(it)) }, Modifier.fillMaxWidth(),
            readOnly = running, minLines = 2, maxLines = 5,
            label = { Text(if (quote.isEmpty()) "Ask a question…" else "Ask about this passage…") },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { ask() }))
        if (session.error.isNotBlank()) Text(session.error, color = MaterialTheme.colorScheme.error)
        session.sent?.let { sent ->
            if (session.answer.isNotEmpty()) {
                SectionTitle("Model-generated · ${sent.model.label}")
                SelectionContainer { Text(session.answer) }
            }
            if (session.canSave) TextButton(save) { Text("Save as note") }
            var expanded by remember(sent) { mutableStateOf(false) }
            TextButton({ expanded = !expanded }) { Text(if (expanded) "Hide sent prompt" else "View sent prompt") }
            if (expanded) SentPrompt(sent.prompt.body)
        }
        if (!running) {
            MarginTasks(quote.isNotEmpty()) { session.edit(draft.choose(it)) }
            Toggle("Include book & chapter", draft.includeBook) { session.edit(draft.copy(includeBook = it)) }
            if (draft.recap) Text(
                if (draft.includeBook) "Recap includes samples from earlier pages."
                else "Turn on book context to recap earlier pages, or edit the question to ask without them.",
                style = MaterialTheme.typography.bodySmall)
            controls()
        }
        Button({ ask() }, Modifier.fillMaxWidth(), enabled = ready) { Text("Ask") }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable private fun SentPrompt(body: String) {
    val start = remember { BringIntoViewRequester() }
    val preview = with(LocalDensity.current) { 96.dp.toPx() }
    SelectionContainer {
        Text(body, Modifier.fillMaxWidth().bringIntoViewRequester(start))
    }
    // Long prompts can exceed the entire folded sheet. Reveal the beginning once.
    LaunchedEffect(start) { start.bringIntoView(Rect(0f, 0f, 1f, preview)) }
}
