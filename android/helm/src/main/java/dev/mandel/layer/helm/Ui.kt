package dev.mandel.layer.helm

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerTopBar
import dev.mandel.layer.design.SearchShape
import dev.mandel.layer.design.SectionTitle
import dev.mandel.layer.design.TwoPaneMin
import dev.mandel.layer.design.screenGutter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the activity can do that a composable can't. */
class Host(
    val startControl: () -> Unit,
    val stopControl: () -> Unit,
    val allowModels: () -> Unit,
    val usePowerButton: () -> Unit,
    val openApp: (String) -> Unit,
    val dictate: ((String, Boolean) -> Unit) -> Unit,
    val voice: Voice,
)

private data class Grown(val chatId: String, val from: Rect)

@Composable
fun HelmUi(host: Host, chatId: String?, onChat: (String?) -> Unit, draft: String?, onDraftUsed: () -> Unit) {
    val agent = LocalContext.current.agent
    val runs by agent.runs.collectAsState()
    val list by agent.list.collectAsState()
    var grown by remember { mutableStateOf<Grown?>(null) }
    var knows by rememberSaveable { mutableStateOf(false) }
    val opened by Phone.openedByOwner.collectAsState()

    LaunchedEffect(opened, runs) {
        val run = runs.values.firstOrNull { it.screen != null && it.screen == opened } ?: return@LaunchedEffect
        Phone.openedByOwner.value = null
        onChat(run.chatId)
        grown = Grown(run.chatId, Rect.Zero)
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val gutter = screenGutter(maxWidth)
        val wide = maxWidth >= TwoPaneMin
        val chat = chatId?.let { id -> list?.firstOrNull { it.id == id } }
        if (knows && chat == null) {
            BackHandler { knows = false }
            Knows(gutter) { knows = false }
        } else if (chat == null) {
            Home(host, list, runs, gutter, onChat, { id, r -> grown = Grown(id, r) }, draft, onDraftUsed) { knows = true }
        } else {
            BackHandler { onChat(null) }
            val run = runs[chat.id]
            if (wide && run?.screen != null) {
                Row(Modifier.fillMaxSize()) {
                    ChatPane(host, chat, run, 16.dp, Modifier.weight(1f), showLive = false, { onChat(null) }) {}
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Column(
                        Modifier.weight(1f).fillMaxHeight().statusBarsPadding().navigationBarsPadding().padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            if (run.driving) "You have it. Helm waits until you let go." else "Live. Touch it to take over.",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 12.dp),
                        )
                        DrivenScreen(run.screen, Modifier.weight(1f).aspectRatio(SCREEN_RATIO, matchHeightConstraintsFirst = true).clip(RoundedCornerShape(16.dp)))
                    }
                }
            } else {
                ChatPane(host, chat, run, gutter, Modifier.fillMaxSize(), showLive = true, { onChat(null) }) { grown = Grown(chat.id, it) }
            }
            LaunchedEffect(wide) { if (wide) grown = null }
        }
        grown?.let { g ->
            val run = runs[g.chatId]
            if (run?.screen == null) LaunchedEffect(g) { grown = null }
            else Expanded(run, list?.firstOrNull { it.id == g.chatId }?.title.orEmpty(), g.from) { grown = null }
        }
    }
}

// ---- home ----

@Composable
private fun Home(
    host: Host, list: List<Chat>?, runs: Map<String, Run>, gutter: Dp,
    onChat: (String) -> Unit, onGrow: (String, Rect) -> Unit, draft: String?, onDraftUsed: () -> Unit, onKnows: () -> Unit,
) {
    val agent = LocalContext.current.agent
    val connected by Phone.server.collectAsState()
    val shell by LayerShell.state.collectAsState()
    val needsModel by agent.needsModelAccess.collectAsState()
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        LayerTopBar("Helm", gutter, trailing = { Menu(host, connected != null, onKnows) })
        val working = list.orEmpty().filter { it.id in runs }
        val done = list.orEmpty().filter { it.id !in runs }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = gutter)) {
            if (needsModel) item("model") { Notice("Helm needs a model to think with.", "Allow in Layer", host.allowModels) }
            if (connected == null && shell != LayerShell.State.UNKNOWN) item("control") {
                Notice(
                    when (shell) {
                        LayerShell.State.HELPER_STOPPED -> "Phone control stops when the phone restarts. Start it again in Layer."
                        LayerShell.State.OLD_LAYER -> "Update Layer to let Helm start phone control."
                        else -> "Helm can answer, but it can't use the phone yet."
                    },
                    if (shell == LayerShell.State.OLD_LAYER) null else "Start",
                    host.startControl,
                )
            }
            if (working.isNotEmpty()) {
                item("working") { SectionTitle("Working", Modifier.padding(top = 8.dp, bottom = 4.dp)) }
                items(working, key = { "w" + it.id }) { c -> WorkingRow(c, runs.getValue(c.id), { onChat(c.id) }) { onGrow(c.id, it) } }
            }
            if (done.isNotEmpty()) {
                item("done") { SectionTitle("Done", Modifier.padding(top = 16.dp, bottom = 4.dp)) }
                items(done, key = { it.id }) { c -> DoneRow(c) { onChat(c.id) } }
            }
        }
        Composer(
            host, "What do you want done?", Modifier.padding(horizontal = gutter, vertical = 12.dp),
            initial = draft, onInitialUsed = onDraftUsed,
        ) { onChat(agent.send(null, it)) }
    }
}

@Composable
private fun Menu(host: Host, control: Boolean, onKnows: () -> Unit) {
    val agent = LocalContext.current.agent
    var open by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    val model by agent.model.collectAsState()
    val models by agent.models.collectAsState()
    Box {
        LayerIconButton(LayerIcons.More, "More", onClick = { open = true })
        DropdownMenu(open, { open = false; picking = false }) {
            if (picking) {
                for (m in models) DropdownMenuItem(
                    text = { Text(m.label) },
                    onClick = { agent.choose(m); open = false; picking = false },
                    trailingIcon = if (m.profileId == model.profileId) {
                        { Icon(painterResource(LayerIcons.Check), "Selected", Modifier.size(20.dp)) }
                    } else null,
                )
            } else {
                DropdownMenuItem(text = { Text("Model: ${model.label}") }, onClick = { agent.refreshModels(); picking = true })
                DropdownMenuItem(text = { Text("What Helm knows") }, onClick = { open = false; onKnows() })
                DropdownMenuItem(text = { Text("Open with the power button") }, onClick = { open = false; host.usePowerButton() })
                if (control) DropdownMenuItem(text = { Text("Turn off phone control") }, onClick = { open = false; host.stopControl() })
            }
        }
    }
}

@Composable
private fun Notice(text: String, action: String?, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
) {
    Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (action != null) FilledTonalButton(onClick, Modifier.heightIn(min = 48.dp)) { Text(action) }
}

@Composable
private fun WorkingRow(c: Chat, run: Run, onClick: () -> Unit, onGrow: (Rect) -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
) {
    if (run.screen != null) Miniature(run.screen, Modifier.width(72.dp), onGrow)
    Column(Modifier.weight(1f)) {
        Text(c.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(run.status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun DoneRow(c: Chat, onClick: () -> Unit) = Column(
    Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(onClick = onClick).padding(vertical = 10.dp),
    verticalArrangement = Arrangement.Center,
) {
    Text(c.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    Text(c.summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** Notes and skills the agent has kept, each of which the owner can remove. */
@Composable
private fun Knows(gutter: Dp, onBack: () -> Unit) {
    val agent = LocalContext.current.agent
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var notes by remember { mutableStateOf<List<String>>(emptyList()) }
    var skills by remember { mutableStateOf<List<Skills.Skill>>(emptyList()) }
    suspend fun load() = withContext(Dispatchers.IO) { notes = agent.chats.notes(); skills = agent.skills.all() }
    LaunchedEffect(Unit) { load() }
    fun change(f: () -> Unit) { scope.launch { withContext(Dispatchers.IO) { f() }; load() } }
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        LayerTopBar("What Helm knows", gutter, leadingIcon = LayerIcons.Back, leadingDescription = "Back", onLeadingClick = onBack)
        LazyColumn(Modifier.weight(1f), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = gutter)) {
            if (notes.isNotEmpty()) item { SectionTitle("About you", Modifier.padding(top = 8.dp)) }
            items(notes) { n -> KnownRow(n, null) { change { agent.chats.setNotes(agent.chats.notes() - n) } } }
            val own = skills.filter { it.own }
            if (own.isNotEmpty()) item { SectionTitle("Learned", Modifier.padding(top = 16.dp)) }
            items(own, key = { "o" + it.name }) { s -> KnownRow(s.name.replace('-', ' '), s.about) { change { agent.skills.delete(s.name) } } }
            item { SectionTitle("Built in", Modifier.padding(top = 16.dp)) }
            items(skills.filter { !it.own }, key = { it.name }) { s -> KnownRow(s.name.replace('-', ' '), s.about, null) }
        }
    }
}

@Composable
private fun KnownRow(title: String, about: String?, onDelete: (() -> Unit)?) = Row(
    Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Text(title.replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodyLarge)
        if (about != null) Text(about, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (onDelete != null) LayerIconButton(LayerIcons.Trash, "Forget", onClick = onDelete)
}

// ---- a chat ----

@Composable
private fun ChatPane(
    host: Host, chat: Chat, run: Run?, gutter: Dp, modifier: Modifier, showLive: Boolean,
    onBack: () -> Unit, onGrow: (Rect) -> Unit,
) {
    val agent = LocalContext.current.agent
    val state = rememberLazyListState()
    var menu by remember { mutableStateOf(false) }
    val rows = chat.entries.size + 2
    // Follow new lines, unless the owner has scrolled up to read.
    val atEnd = !state.canScrollForward
    LaunchedEffect(chat.id) { state.scrollToItem(rows) }
    LaunchedEffect(rows, run?.status, run?.screen) { if (atEnd) state.animateScrollToItem(rows) }

    Column(modifier.statusBarsPadding().navigationBarsPadding().imePadding()) {
        LayerTopBar(
            chat.title, gutter, leadingIcon = LayerIcons.Back, leadingDescription = "Back", onLeadingClick = onBack,
            trailing = {
                Box {
                    LayerIconButton(LayerIcons.More, "More", onClick = { menu = true })
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem(text = { Text("Delete chat") }, onClick = { menu = false; onBack(); agent.delete(chat.id) })
                    }
                }
            },
        )
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(), state,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = gutter, vertical = 8.dp),
        ) {
            itemsIndexed(chat.entries, key = { i, _ -> i }) { _, e -> EntryRow(e) }
            item("now") {
                if (run != null) Column(Modifier.padding(vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
                    StepLine(R.drawable.ic_helm_now, run.status, now = true)
                    if (showLive && run.screen != null) Miniature(run.screen, Modifier.padding(top = 12.dp).width(168.dp), onGrow)
                }
            }
            item("left") { if (run == null) LeftBehind(host, chat) }
        }
        Composer(
            host, if (run != null) "Add something" else "Ask for more", Modifier.padding(horizontal = gutter, vertical = 12.dp),
            onStop = if (run != null) ({ agent.stop(chat.id) }) else null,
        ) { agent.send(chat.id, it) }
    }
}

@Composable
private fun EntryRow(e: Entry) {
    when (e.kind) {
        Entry.Kind.OWNER -> Box(Modifier.fillMaxWidth().padding(start = 48.dp, top = 12.dp, bottom = 12.dp), contentAlignment = Alignment.CenterEnd) {
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                SelectionContainer { Text(e.text, Modifier.padding(horizontal = 16.dp, vertical = 10.dp), style = MaterialTheme.typography.bodyLarge) }
            }
        }
        Entry.Kind.REPLY -> SelectionContainer {
            Text(e.text, Modifier.padding(vertical = 12.dp).widthIn(max = 560.dp), style = MaterialTheme.typography.bodyLarge)
        }
        Entry.Kind.PROBLEM -> Text(e.text, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        Entry.Kind.STEP -> {
            var open by rememberSaveable(e.at) { mutableStateOf(false) }
            Column(Modifier.fillMaxWidth().clickable { open = !open }) {
                StepLine(LayerIcons.Check, e.text, now = false)
                if (open) SelectionContainer {
                    Text(
                        e.detail + "\n\n" + e.result.take(3_000), Modifier.padding(start = 30.dp, bottom = 12.dp),
                        style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun StepLine(icon: Int, text: String, now: Boolean) = Row(
    Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
) {
    val scheme = MaterialTheme.colorScheme
    Icon(painterResource(icon), null, Modifier.padding(top = 1.dp).size(18.dp), tint = if (now) scheme.primary else scheme.onSurfaceVariant)
    Text(
        text, style = MaterialTheme.typography.bodyMedium, fontWeight = if (now) FontWeight.Medium else null,
        color = if (now) scheme.onSurface else scheme.onSurfaceVariant,
    )
}

/** How the app looked when Helm was done with it. It's among the owner's recent apps now; a tap goes there. */
@Composable
private fun ColumnScope.LeftBehindPicture(b: ImageBitmap, onClick: (() -> Unit)?) = Image(
    b, "The app as Helm left it",
    Modifier.width(168.dp).aspectRatio(SCREEN_RATIO).clip(RoundedCornerShape(12.dp)).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
)

@Composable
private fun LeftBehind(host: Host, chat: Chat) {
    if (!chat.hasPicture) return
    val agent = LocalContext.current.agent
    val picture by produceState<ImageBitmap?>(null, chat.id, chat.updatedAt) {
        value = withContext(Dispatchers.IO) { agent.chats.picture(chat.id)?.asImageBitmap() }
    }
    Column(Modifier.padding(vertical = 8.dp)) {
        picture?.let { LeftBehindPicture(it, chat.lastApp?.let { app -> { host.openApp(app) } }) } ?: Spacer(Modifier.height(364.dp))
    }
}

// ---- the box ----

@Composable
fun Composer(
    host: Host, hint: String, modifier: Modifier = Modifier, initial: String? = null, onInitialUsed: () -> Unit = {},
    listenAtOnce: Boolean = false, onStop: (() -> Unit)? = null, onSend: (String) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(initial) { if (!initial.isNullOrEmpty()) { text = initial; onInitialUsed() } }
    val scheme = MaterialTheme.colorScheme
    fun send(t: String) {
        host.voice.stop()
        if (t.isBlank()) return
        text = ""
        onSend(t.trim())
    }
    fun listen() = host.dictate { t, last -> text = t; if (last && listenAtOnce) send(t) }
    LaunchedEffect(Unit) { if (listenAtOnce) listen() }
    TextField(
        value = text,
        onValueChange = { host.voice.stop(); text = it },
        modifier = modifier.fillMaxWidth().heightIn(min = 56.dp),
        placeholder = { Text(if (host.voice.listening) "Listening" else hint) },
        maxLines = 6,
        shape = SearchShape,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        trailingIcon = {
            val solid = IconButtonDefaults.iconButtonColors(containerColor = scheme.primary, contentColor = scheme.onPrimary)
            Box(Modifier.padding(end = 4.dp)) {
                when {
                    text.isNotBlank() -> IconButton({ send(text) }, Modifier.size(48.dp).padding(4.dp), colors = solid) {
                        Icon(painterResource(R.drawable.ic_helm_send), "Send", Modifier.size(24.dp))
                    }
                    onStop != null -> IconButton(onStop, Modifier.size(48.dp).padding(4.dp), colors = solid) {
                        Icon(painterResource(R.drawable.ic_helm_stop), "Stop", Modifier.size(24.dp))
                    }
                    else -> IconButton({ if (host.voice.listening) host.voice.stop() else listen() }, Modifier.size(48.dp)) {
                        Icon(painterResource(R.drawable.ic_helm_mic), "Speak", Modifier.size(24.dp), tint = if (host.voice.listening) scheme.primary else scheme.onSurfaceVariant)
                    }
                }
            }
        },
        colors = TextFieldDefaults.colors(
            focusedContainerColor = scheme.surfaceContainerHigh, unfocusedContainerColor = scheme.surfaceContainerHigh,
            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
        ),
    )
}
