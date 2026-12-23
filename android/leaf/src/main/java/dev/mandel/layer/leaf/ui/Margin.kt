package dev.mandel.layer.leaf.ui

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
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
fun CloudPreference(c: LeafController) {
    val prefs by produceState<android.content.SharedPreferences?>(null) {
        value = withContext(Dispatchers.IO) { c.app.getSharedPreferences("margin", Context.MODE_PRIVATE).also { it.all } }
    }
    prefs?.let { store ->
        var confirm by remember { mutableStateOf(store.getBoolean("confirm", true)) }
        Toggle("Confirm before each cloud request", confirm) {
            confirm = it
            store.edit().putBoolean("confirm", it).apply()
        }
        Text(if (confirm) "Review the excerpts before sending." else
            "Remember cloud approval for Leaf. Tapping Explain sends excerpts to the selected cloud provider outside Layer’s encrypted sync.",
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun MarginTasks(question: Question, choose: (Question) -> Unit) {
    val state = rememberLazyListState()
    LaunchedEffect(question) {
        val layout = state.layoutInfo
        val chip = layout.visibleItemsInfo.find { it.index == question.ordinal }
        if (chip == null || chip.offset < 0 || chip.offset + chip.size > layout.viewportEndOffset)
            state.animateScrollToItem(question.ordinal)
    }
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
        items(Question.entries) { task ->
            FilterChip(question == task, { choose(task) }, { Text(task.label, maxLines = 1) })
        }
    }
}

@Composable
internal fun ModelRow(caps: Capabilities?, route: ModelInfo?, choose: (ModelInfo) -> Unit,
                      access: () -> Unit, settings: () -> Unit) {
    val granted = route != null && caps?.granted(route) == true
    val padding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
    fun label(model: ModelInfo) = (if (model.provider.local) "On device · " else "Cloud · ") + model.label
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (route == null) {
            Text("No model ready", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        } else Box(Modifier.weight(1f)) {
            var picking by remember { mutableStateOf(false) }
            TextButton({ picking = true }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                Text(label(route), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(picking, { picking = false }) {
                caps?.ready()?.forEach { choice ->
                    DropdownMenuItem(text = { Text(label(choice)) }, onClick = {
                        picking = false
                        choose(choice)
                    })
                }
                DropdownMenuItem(text = { Text("Layer models") }, onClick = { picking = false; settings() })
            }
        }
        if (route == null && caps?.cloudGranted == true) {
            FilledTonalButton(settings, contentPadding = padding) { Text("Layer models") }
        } else if (!granted || !caps.cloudGranted) {
            FilledTonalButton(access, contentPadding = padding) {
                Text(if (granted) "Allow cloud" else "Allow in Layer")
            }
            if (route == null) LayerIconButton(LayerIcons.Settings, "Layer models", settings)
        }
    }
}

@Composable
fun Margin(activity: MainActivity, c: LeafController, open: Open, cut: Boundary, anchor: Target,
           dismiss: () -> Unit) {
    val client = remember { LayerInference(activity) }
    val scope = rememberCoroutineScope()
    val index = remember { Index(c.db, open.item.id) }
    var generation by remember { mutableIntStateOf(0) }
    var foreground by remember { mutableStateOf(false) }
    var caps by remember { mutableStateOf<Capabilities?>(null) }
    var model by remember { mutableStateOf<ModelInfo?>(null) }
    var available by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(true) }
    var initialized by remember { mutableStateOf(false) }
    var question by remember { mutableStateOf(when {
        cut.selection.isEmpty() -> Question.Recap
        cut.selection.length < 40 -> Question.Who
        else -> Question.Explain
    }) }
    var language by remember { mutableStateOf("English") }
    var completed by remember { mutableIntStateOf(0) }
    var indexed by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var answer by remember { mutableStateOf("") }
    var sent by remember { mutableStateOf(listOf<Prompt>()) }
    var review by remember { mutableStateOf<Prompt?>(null) }
    var expanded by remember { mutableStateOf(false) }
    val prefs = c.marginPreferences
    fun invalidate() {
        generation++
        job?.cancel()
        job = null
        busy = ""
        error = ""
        answer = ""
        sent = emptyList()
        review = null
        expanded = false
    }
    DisposableEffect(activity, cut) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> foreground = true
                Lifecycle.Event.ON_PAUSE -> { foreground = false; initialized = false; invalidate() }
                else -> Unit
            }
        }
        activity.lifecycle.addObserver(observer)
        onDispose {
            activity.lifecycle.removeObserver(observer)
            invalidate()
            client.unbind()
        }
    }
    LaunchedEffect(foreground) {
        if (!foreground) return@LaunchedEffect
        val store = withContext(Dispatchers.IO) { prefs.value.also { it.all } }
        confirm = store.getBoolean("confirm", true)
        available = withContext(Dispatchers.IO) { LayerInference.isAvailable(activity) }
        val current = if (available) client.capabilities() else null
        caps = current
        val preferred = current?.preferred()
        val remembered = current?.ready()?.firstOrNull {
            it.id == store.getString("model", "") && it.accountId == store.getString("account", "")
        }
        model = if (preferred?.provider?.local == true && current.localGranted) preferred else remembered ?: preferred
        initialized = true
    }
    LaunchedEffect(cut) {
        try {
            withContext(Dispatchers.IO) { index.prepare(open.reader, cut.unit) { completed = it } }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
        indexed = true
    }
    val evidence by produceState<Prefix.Evidence?>(null, indexed, question) {
        value = null
        if (indexed) value = withContext(Dispatchers.IO) { index.evidence(cut, question) }
    }
    val route = model
    val quotes = evidence
    val cloud = route != null && !route.provider.local
    val granted = route != null && caps?.granted(route) == true
    fun request(send: Prompt? = null) {
        if (route == null || quotes == null || !granted || !foreground || job != null) return
        val token = generation
        val task = question
        fun active() = token == generation && foreground && model == route && task == question && c.opened.value === open
        fun build(smaller: Boolean) = quotes.prompt(task, language.trim(), !cloud, route.contextTokens, route.maxOutputTokens, smaller)
        var prompt = send ?: build(false)
        if (prompt == null) {
            error = "No suitable excerpts fit. Try a shorter selection or another model."
            return
        }
        if (cloud && confirm && send == null) { review = prompt; return }
        review = null
        answer = ""
        error = ""
        busy = "Checking access…"
        job = scope.launch {
            try {
                while (active()) {
                    val packet = requireNotNull(prompt)
                    val fresh = client.capabilities()
                    if (!active()) break
                    if (fresh?.granted(route) != true) {
                        error = "Model or access changed. Reopen Margin to choose again."
                        break
                    }
                    val result = generate(packet, route, fresh, !confirm || send === packet, ::active, { busy = it }) {
                        sent = sent + packet
                        client.generate(it).flowOn(Dispatchers.IO)
                    }
                    if (!active()) break
                    when (result) {
                        is Answer.Cited -> answer = result.text
                        Answer.Rejected -> error = "No complete answer with valid source numbers. Read the excerpts below."
                        Answer.Unavailable -> error = "Couldn’t reach this model. Check Layer access and your connection."
                        Answer.Shorten -> {
                            val short = build(true)
                            if (sent.size == 1 && short != null && short != packet) {
                                if (cloud) { review = short; error = "Context full. Review a smaller request." }
                                else { prompt = short; continue }
                            } else error = "Context full. Try a shorter passage."
                        }
                    }
                    break
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (active()) error = "Generation interrupted. Please try again." }
            finally { if (token == generation) { job = null; busy = "" } }
        }
    }

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val unit = if (open.reader.pdf == null) "section" else "page"
        val through = cut.earlier.replace(Regex("\\s+"), " ").trimEnd()
        Text(if (cut.selection.isNotBlank()) "Through here · …${cut.selection.takeLast(80)}"
            else if (through.isNotBlank()) "Through …${through.takeLast(80)}"
            else if (cut.unit == 0) "Beginning of book" else "Through $unit ${cut.unit}",
            style = MaterialTheme.typography.bodySmall)
        if (cut.selection.isNotBlank()) {
            Text("Ask about this passage", style = MaterialTheme.typography.labelLarge)
            MarginTasks(question) { invalidate(); question = it }
        } else Text("Recap so far", style = MaterialTheme.typography.titleMedium)
        if (question == Question.Translate) OutlinedTextField(language, { invalidate(); language = it },
            label = { Text("Translate into") }, singleLine = true)
        if (!indexed) {
            Text("Preparing earlier text · $completed of ${cut.unit}")
            LinearProgressIndicator({ completed.toFloat() / maxOf(cut.unit, 1) }, Modifier.fillMaxWidth())
        }
        if (failed) Text("Some earlier text couldn’t be read. Coverage is partial.")
        if (initialized && available) {
            ModelRow(caps, route, { choice ->
                invalidate()
                model = choice
                prefs.value.edit().putString("model", choice.id).putString("account", choice.accountId).apply()
            }, access = { runCatching { activity.startActivity(client.requestAccessIntent()) } },
                settings = { runCatching { activity.startActivity(client.settingsIntent()) } })
            if (cloud) {
                Text("Excerpts leave Layer’s encrypted sync and go to ${route.provider.label}.",
                    style = MaterialTheme.typography.bodySmall)
                Toggle("Confirm before each cloud request", confirm) {
                    invalidate()
                    confirm = it
                    prefs.value.edit().putBoolean("confirm", it).apply()
                }
                if (!confirm) Text("Remember cloud approval for Leaf", style = MaterialTheme.typography.labelMedium)
            }
            if (granted && job == null && review == null) {
                Button({ invalidate(); request() }, enabled = quotes != null &&
                    (quotes.previous.isNotEmpty() || cut.selection.isNotBlank() && question != Question.Who)) {
                    Text("Explain with citations · model-generated")
                }
                Text("Models can speculate or know the ending.", style = MaterialTheme.typography.bodySmall)
            }
        } else if (initialized) Text("Install Layer for model-generated explanations.")
        if (busy.isNotEmpty()) {
            Text(busy)
            TextButton(::invalidate) { Text("Cancel") }
        }
        if (error.isNotEmpty()) Text(error)
        review?.let { packet ->
            SectionTitle("Review cloud request")
            Text(packet.body)
            Row {
                Button({ request(packet) }) { Text("Send to cloud") }
                TextButton(::invalidate) { Text("Cancel") }
            }
            TextButton({
                confirm = false
                prefs.value.edit().putBoolean("confirm", false).apply()
                request(packet)
            }) { Text("Send and remember cloud approval for Leaf") }
        }
        if (answer.isNotEmpty()) {
            SectionTitle("Model-generated · ${route?.label}")
            Text(answer)
            TextButton({
                c.mark(open, anchor.locator, anchor.passage, if (anchor.quote.isEmpty()) -1 else 0,
                    "Model-generated · ${route?.label}\n$answer")
                dismiss()
            }) { Text("Save as note") }
        }
        if (sent.isNotEmpty()) {
            TextButton({ expanded = !expanded }) { Text("View sent excerpts") }
            if (expanded) sent.forEach { packet -> packet.excerpts.forEachIndexed { i, text -> Text("[${i + 1}] $text") } }
        }
        if (quotes != null) {
            SectionTitle(if (question == Question.Who) "Earlier mentions · verified quotes" else "Verified earlier quotes")
            if (quotes.previous.isEmpty()) Text("No earlier matches. Select a shorter name or read further.")
            quotes.previous.inReadingOrder().forEach { quote ->
                Text("${unit.replaceFirstChar { it.uppercase() }} ${quote.unit + 1}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(quote.text.replace(Regex("\\s+"), " "))
                HorizontalDivider()
            }
        }
    }
}
