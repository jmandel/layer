package dev.mandel.layer.helm

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.layout.PaddingValues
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
    val allowLinux: () -> Unit,
    val startLinuxOver: () -> Unit,
    val usePowerButton: () -> Unit,
    val openApp: (String) -> Unit,
    val dictate: ((String, Boolean) -> Unit) -> Unit,
    val copy: (String) -> Unit,
    val voice: Voice,
    /** Has the owner choose files, for the draft in this chat. */
    val pick: (String?, Pick) -> Unit,
)

enum class Pick { CAMERA, PHOTOS, FILES }

private data class Grown(val chatId: String, val from: Rect)

/** How the window is folded: [tabletop] is half open with the crease across it, so the top half stands up like a screen. */
data class Posture(val tabletop: Boolean = false)

@Composable
fun HelmUi(host: Host, posture: Posture, chatId: String?, onChat: (String?) -> Unit) {
    val agent = LocalContext.current.agent
    val runs by agent.runs.collectAsState()
    val list by agent.list.collectAsState()
    var grown by remember { mutableStateOf<Grown?>(null) }
    var knows by rememberSaveable { mutableStateOf(false) }
    var viewing by remember(chatId) { mutableStateOf<Viewing?>(null) }
    val opened by Phone.openedByOwner.collectAsState()

    // Coming back shouldn't bring the keyboard, or a cursor nobody is typing at.
    val focus = LocalFocusManager.current
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { focus.clearFocus() }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= TwoPaneMin && maxHeight >= 480.dp
        val split = wide || posture.tabletop
        val window = maxWidth
        val gutter = if (wide) 24.dp else screenGutter(maxWidth)
        val chat = chatId?.let { id -> list?.firstOrNull { it.id == id } }

        LaunchedEffect(opened, runs) {
            val run = runs.values.firstOrNull { it.screen != null && it.screen == opened } ?: return@LaunchedEffect
            Phone.openedByOwner.value = null
            knows = false
            onChat(run.chatId)
            if (!split) grown = Grown(run.chatId, Rect.Zero)
        }
        LaunchedEffect(split) { if (split) grown = null }

        // The conversation keeps its place on the left (or below) whatever happens on the stage.
        val talk: @Composable (Modifier) -> Unit = { m ->
            when {
                chat != null -> {
                    BackHandler { onChat(null) }
                    ChatPane(host, chat, runs[chat.id], gutter, m, showLive = !split, { onChat(null) }, { onChat(it) }, { viewing = it }) { grown = Grown(chat.id, it) }
                }
                knows -> {
                    BackHandler { knows = false }
                    Knows(gutter, m) { knows = false }
                }
                else -> Home(host, list, runs, gutter, m, live = !split, onChat, { id, r -> grown = Grown(id, r) }) { knows = true }
            }
        }
        // Under a picture that fills the window, there's nothing for a screen reader.
        Box(Modifier.fillMaxSize().then(if (viewing == null) Modifier else Modifier.clearAndSetSemantics {})) {
            val side = (window * 0.42f).coerceIn(320.dp, 480.dp)
            if (posture.tabletop) Stage(chat, list, runs, host, onChat, Modifier.fillMaxWidth().fillMaxHeight(0.5f).statusBarsPadding())
            else if (wide) Row(Modifier.fillMaxSize().padding(start = side)) {
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Stage(chat, list, runs, host, onChat, Modifier.weight(1f).fillMaxHeight().statusBarsPadding().navigationBarsPadding().imePadding())
            }
            // One place for it whatever the fold does, or it would start afresh and drop the keyboard and the owner's place.
            talk(
                when {
                    posture.tabletop -> Modifier.align(Alignment.BottomStart).fillMaxWidth().fillMaxHeight(0.5f).handsBack(agent)
                    wide -> Modifier.width(side).fillMaxHeight().handsBack(agent)
                    else -> Modifier.fillMaxSize()
                },
            )
        }
        grown?.let { g ->
            val run = runs[g.chatId]
            if (run?.screen == null) LaunchedEffect(g) { grown = null }
            else Expanded(run, g.from) { grown = null }
        }
        viewing?.let { v -> Viewer(v) { viewing = null } }
    }
}

// ---- the other half of an open Fold ----

/** What Helm is doing, large and live: this chat's screen, or every running job's when no chat is open. */
@Composable
private fun Stage(chat: Chat?, list: List<Chat>?, runs: Map<String, Run>, host: Host, onChat: (String) -> Unit, modifier: Modifier) {
    val agent = LocalContext.current.agent
    BoxWithConstraints(modifier.padding(8.dp), contentAlignment = Alignment.Center) {
        val room = Shape.filling(maxWidth.value, (maxHeight - CAPTION).value)
        DisposableEffect(room) { agent.stage = room; onDispose { agent.stage = null } }
        val live = if (chat != null) listOfNotNull(runs[chat.id]?.takeIf { it.screen != null })
        else runs.values.filter { it.screen != null }.sortedBy { it.startedAt }
        when {
            live.isNotEmpty() -> Wall(live, list.orEmpty(), alone = chat != null, onChat)
            chat != null && chat.pictureAt != null && chat.pictureAt == chat.leaf && chat.id !in runs -> {
                val picture = rememberPicture(chat)
                picture?.let {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Caption(if (chat.lastApp != null) "How Helm left it. Tap to open the app." else "How Helm left it.")
                        Image(
                            it, "The app as Helm left it",
                            Modifier.weight(1f, fill = false).aspectRatio(it.width.toFloat() / it.height).clip(RoundedCornerShape(16.dp))
                                .then(chat.lastApp?.let { app -> Modifier.clickable { host.openApp(app) } } ?: Modifier),
                        )
                    }
                }
            }
            chat != null -> Caption(if (chat.id in runs) "No app needed so far." else "")
            else -> Ideas(Modifier.padding(horizontal = 16.dp).widthIn(max = 420.dp)) { onChat(agent.send(null, it)) }
        }
    }
}

/** Room for the line above a live screen. */
private val CAPTION = 28.dp

/** Touching this pane gives the live screen back to Helm at once. The touch still does what it does. */
private fun Modifier.handsBack(agent: Agent) = pointerInput(agent) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        agent.handBack()
    }
}

@Composable
private fun Caption(text: String) = Text(
    text, Modifier.height(CAPTION), style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
)

@Composable
private fun Wall(live: List<Run>, list: List<Chat>, alone: Boolean, onChat: (String) -> Unit) = BoxWithConstraints(Modifier.fillMaxSize()) {
    // As many columns as show the screens largest.
    val n = live.size
    val columns = (1..n).maxByOrNull { c ->
        val rows = (n + c - 1) / c
        minOf(maxWidth / c, (maxHeight / rows - CAPTION) * live[0].shape.ratio)
    } ?: 1
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        for (row in live.chunked(columns)) Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally)) {
            for (r in row) Column(Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                val title = list.firstOrNull { it.id == r.chatId }?.title.orEmpty()
                Text(
                    when {
                        r.driving -> "You have it. Helm waits until you let go."
                        alone -> "Live. Touch it to take over."
                        else -> title
                    },
                    Modifier.then(if (alone) Modifier else Modifier.clickable { onChat(r.chatId) }).height(CAPTION),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val use = remember(r.screen) { androidx.compose.runtime.mutableLongStateOf(0L) }
                Box(Modifier.weight(1f), contentAlignment = Alignment.TopCenter) {
                    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        DrivenScreen(r.screen!!, r.shape, Modifier.aspectRatio(r.shape.ratio, matchHeightConstraintsFirst = maxWidth / maxHeight > r.shape.ratio).clip(RoundedCornerShape(16.dp)), use)
                    }
                }
                FieldBox(r.screen!!, use, Modifier.padding(top = 8.dp))
            }
        }
    }
}

private val IDEAS = listOf(
    "Why did my battery drop last night? Fix it.",
    "What's filling up my storage?",
    "Sum up my notifications",
    "What's on this week, and what clashes?",
    "Which apps haven't I opened in months?",
)

@Composable
private fun Ideas(modifier: Modifier = Modifier, onPick: (String) -> Unit) = Column(modifier) {
    SectionTitle("Try", Modifier.padding(bottom = 4.dp))
    for (i in IDEAS) Box(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable { onPick(i) }, contentAlignment = Alignment.CenterStart) {
        Text(i, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun rememberPicture(chat: Chat): ImageBitmap? {
    val agent = LocalContext.current.agent
    return produceState<ImageBitmap?>(null, chat.pictureAt) {
        value = withContext(Dispatchers.IO) { agent.chats.picture("left-${chat.pictureAt}")?.asImageBitmap() }
    }.value
}

// ---- home ----

@Composable
private fun Home(
    host: Host, list: List<Chat>?, runs: Map<String, Run>, gutter: Dp, modifier: Modifier, live: Boolean,
    onChat: (String) -> Unit, onGrow: (String, Rect) -> Unit, onKnows: () -> Unit,
) {
    val agent = LocalContext.current.agent
    val connected by Phone.server.collectAsState()
    val shell by LayerShell.state.collectAsState()
    val needsModel by agent.needsModelAccess.collectAsState()
    val needsUpdate by agent.needsLayerUpdate.collectAsState()
    Column(modifier.statusBarsPadding().navigationBarsPadding().imePadding()) {
        LayerTopBar("Helm", gutter, trailing = { Menu(host, connected != null, onKnows) })
        val working = list.orEmpty().filter { it.id in runs }
        val done = list.orEmpty().filter { it.id !in runs }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = gutter)) {
            if (needsUpdate) item("update") { Notice("Helm needs the newer Layer app to work.", null) {} }
            else if (needsModel) item("model") { Notice("Helm needs a model to think with.", "Allow in Layer", host.allowModels) }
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
                items(working, key = { "w" + it.id }) { c -> WorkingRow(c, runs.getValue(c.id), live, { onChat(c.id) }) { onGrow(c.id, it) } }
            }
            if (live && list?.isEmpty() == true) item("ideas") { Ideas(Modifier.padding(top = 8.dp)) { onChat(agent.send(null, it)) } }
            if (done.isNotEmpty()) {
                item("done") { SectionTitle("Done", Modifier.padding(top = 16.dp, bottom = 4.dp)) }
                items(done, key = { it.id }) { c -> DoneRow(c) { onChat(c.id) } }
            }
        }
        val model by agent.model.collectAsState()
        val off by agent.off.collectAsState()
        var picking by remember { mutableStateOf(false) }
        if (picking) ModelSheet(model, "Model", { picking = false }) { picking = false; agent.choose(it, null) }
        Composer(
            host, null, "What do you want done?", Modifier.padding(horizontal = gutter).padding(bottom = 12.dp),
            model = model.label, onModel = { picking = true }, off = off, onAllow = { g, on -> agent.allow(g, on, null) },
        ) { text, files -> onChat(agent.send(null, text, files = files)) }
    }
}

@Composable
private fun Menu(host: Host, control: Boolean, onKnows: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf(false) }
    val linux by LocalContext.current.agent.linux.state.collectAsState()
    if (asking) androidx.compose.material3.AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Start Linux over?") },
        text = { Text("Removes what Helm has installed in Linux and stops what's running there. Your chats' files stay.") },
        confirmButton = { TextButton({ asking = false; host.startLinuxOver() }) { Text("Start over") } },
        dismissButton = { TextButton({ asking = false }) { Text("Cancel") } },
    )
    Box {
        LayerIconButton(LayerIcons.More, "More", onClick = { open = true })
        DropdownMenu(open, { open = false }) {
                DropdownMenuItem(text = { Text("What Helm knows") }, onClick = { open = false; onKnows() })
                DropdownMenuItem(text = { Text("Open with the power button") }, onClick = { open = false; host.usePowerButton() })
                if (linux == Linux.State.READY) DropdownMenuItem(text = { Text("Start Linux over") }, onClick = { open = false; asking = true })
                if (control) DropdownMenuItem(text = { Text("Turn off phone control") }, onClick = { open = false; host.stopControl() })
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
private fun WorkingRow(c: Chat, run: Run, live: Boolean, onClick: () -> Unit, onGrow: (Rect) -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
) {
    if (live && run.screen != null) Miniature(run.screen, run.shape, Modifier.width(72.dp), onGrow)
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
private fun Knows(gutter: Dp, modifier: Modifier, onBack: () -> Unit) {
    val agent = LocalContext.current.agent
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var notes by remember { mutableStateOf<List<String>>(emptyList()) }
    var skills by remember { mutableStateOf<List<Skills.Skill>>(emptyList()) }
    suspend fun load() = withContext(Dispatchers.IO) { notes = agent.chats.notes(); skills = agent.skills.all() }
    LaunchedEffect(Unit) { load() }
    fun change(f: () -> Unit) { scope.launch { withContext(Dispatchers.IO) { f() }; load() } }
    Column(modifier.statusBarsPadding().navigationBarsPadding()) {
        LayerTopBar("What Helm knows", gutter, leadingIcon = LayerIcons.Back, leadingDescription = "Back", onLeadingClick = onBack)
        LazyColumn(Modifier.weight(1f), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = gutter)) {
            if (notes.isNotEmpty()) item { SectionTitle("About you", Modifier.padding(top = 8.dp)) }
            items(notes) { n -> KnownRow(n, null) { change { agent.forgetNote(n) } } }
            val own = skills.filter { it.own }
            if (own.isNotEmpty()) item { SectionTitle("Learned", Modifier.padding(top = 16.dp)) }
            items(own, key = { "o" + it.name }) { s -> KnownRow(s.name.replace('-', ' '), s.about) { change { agent.forgetSkill(s.name) } } }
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
    onBack: () -> Unit, onOpenChat: (String) -> Unit, onView: (Viewing) -> Unit, onGrow: (Rect) -> Unit,
) {
    val agent = LocalContext.current.agent
    val state = rememberLazyListState()
    var menu by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf<Picking?>(null) }
    var rewriting by rememberSaveable(chat.id) { mutableStateOf<String?>(null) }
    val path = chat.path
    val idle = run == null
    // Of steps asked for together, the one being done now. Only it moves.
    val current = if (idle) null else (path.lastOrNull { it.tool?.state == ToolRun.State.RUNNING } ?: path.lastOrNull { it.tool?.state == ToolRun.State.FORMING })?.id
    val lastQuestion = path.indexOfLast { it.kind == Entry.Kind.OWNER }

    // Stay with the newest line while it grows, unless the owner has scrolled up to read.
    var follow by remember(chat.id) { mutableStateOf(true) }
    LaunchedEffect(state) {
        snapshotFlow { state.isScrollInProgress to state.canScrollForward }.collect { (moving, more) ->
            if (!more) follow = true else if (moving) follow = false
        }
    }
    val end = path.size + 1
    val grown = path.lastOrNull()?.let { it.text.length + (it.tool?.let { t -> t.args.length + t.output.length } ?: 0) } ?: 0
    LaunchedEffect(chat.id, chat.leaf, grown, run?.screen, run?.queued) { if (follow) state.scrollToItem(end, Int.MAX_VALUE / 2) }

    Column(modifier.statusBarsPadding().navigationBarsPadding().imePadding()) {
        LayerTopBar(
            chat.title, gutter, leadingIcon = LayerIcons.Back, leadingDescription = "Back", onLeadingClick = onBack,
            trailing = {
                Box {
                    LayerIconButton(LayerIcons.More, "More", onClick = { menu = true })
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem(text = { Text("Copy chat") }, onClick = { menu = false; host.copy(asText(agent, chat)) })
                        DropdownMenuItem(text = { Text("Delete chat") }, onClick = { menu = false; onBack(); agent.delete(chat.id) })
                    }
                }
            },
        )
        Box(Modifier.weight(1f)) {
            LazyColumn(
                Modifier.fillMaxSize(), state,
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = gutter, vertical = 8.dp),
            ) {
                itemsIndexed(path, key = { _, e -> e.id }) { i, e ->
                    val next = path.getOrNull(i + 1)
                    val versions = chat.versions(e)
                    Column(Modifier.fillMaxWidth()) {
                        when (e.kind) {
                            Entry.Kind.OWNER -> if (rewriting == e.id) {
                                Rewrite(e.text, onCancel = { rewriting = null }) { rewriting = null; follow = true; agent.rewrite(chat.id, e.id, it) }
                            } else Asked(e, idle, onView, onCopy = { host.copy(e.text) }) { rewriting = e.id }
                            Entry.Kind.THINKING -> Thought(e.text, live = run != null && next == null)
                            Entry.Kind.SAY -> SelectionContainer { Markdown(e.text, Modifier.padding(vertical = 8.dp).widthIn(max = 600.dp)) }
                            Entry.Kind.TOOL -> ToolRow(agent, e, e.id == current, onView)
                            Entry.Kind.PROBLEM -> Text(e.text, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                        }
                        // Alternatives sit where the branches part: on the owner's message, or at the end of the answer they belong to.
                        if (versions.size > 1 && e.kind == Entry.Kind.OWNER) Versions(versions, e, idle, Modifier.align(Alignment.End)) { agent.show(chat.id, it) }
                        val ends = next == null || next.kind == Entry.Kind.OWNER
                        if (ends && e.kind != Entry.Kind.OWNER && (idle || i < lastQuestion)) {
                            val question = chat.question(e.id)
                            val first = path.getOrNull(path.indexOf(question) + 1) ?: e
                            AnswerActions(
                                e, chat.versions(first), first, idle,
                                onCopy = { host.copy(path.subList(path.indexOf(first), i + 1).filter { it.kind == Entry.Kind.SAY }.joinToString("\n\n") { it.text }) },
                                onRerun = { follow = true; agent.rerun(chat.id, e.id) },
                                onRerunWith = { picking = Picking(e.id) },
                                onBranch = { agent.branch(chat.id, e.id)?.let(onOpenChat) },
                                onShow = { agent.show(chat.id, it) },
                            )
                        }
                    }
                }
                item("now") {
                    if (run != null) Column(Modifier.padding(vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
                        val last = path.lastOrNull()
                        // Say what's going on only when nothing above is visibly moving.
                        val moving = last?.tool?.state == ToolRun.State.FORMING || last?.tool?.state == ToolRun.State.RUNNING ||
                            (last?.kind == Entry.Kind.SAY && run.status == "Answering") || (last?.kind == Entry.Kind.THINKING)
                        if (!moving) StepLine(R.drawable.ic_helm_now, run.status, Tone.NOW)
                        if (showLive && run.screen != null) Miniature(run.screen, run.shape, Modifier.padding(top = 12.dp).width(168.dp), onGrow)
                        for (q in run.queued) Asked(Entry(parent = null, kind = Entry.Kind.OWNER, text = q.text, files = q.files), false, onView, waiting = true, onCopy = {}) {}
                    } else if (showLive) LeftBehind(host, chat)
                }
            }
            if (!follow && state.canScrollForward) {
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                Surface(
                    onClick = { follow = true; scope.launch { state.animateScrollToItem(end, Int.MAX_VALUE / 2) } },
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp).size(48.dp), shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer,
                ) { Box(contentAlignment = Alignment.Center) { Icon(painterResource(R.drawable.ic_helm_down), "Newest", Modifier.size(24.dp)) } }
            }
        }
        Composer(
            host, chat.id, if (run != null) "Add something" else "Ask for more", Modifier.padding(horizontal = gutter).padding(bottom = 12.dp),
            onStop = if (run != null) ({ agent.stop(chat.id) }) else null,
            model = chat.model.label, onModel = { picking = Picking(null) },
            off = chat.off, onAllow = { g, on -> agent.allow(g, on, chat.id) },
        ) { text, files -> follow = true; agent.send(chat.id, text, files = files) }
    }
    picking?.let { p ->
        ModelSheet(chat.model, if (p.rerun == null) "Model" else "Answer again with", { picking = null }) { m ->
            picking = null
            if (p.rerun == null) agent.choose(m, chat.id) else { follow = true; agent.rerun(chat.id, p.rerun, m) }
        }
    }
}

/** Choosing a model: for the chat, or to answer [rerun] again with. */
private data class Picking(val rerun: String?)

private fun asText(agent: Agent, chat: Chat) = chat.path.mapNotNull { e ->
    when (e.kind) {
        Entry.Kind.OWNER -> "You: ${e.text}"
        Entry.Kind.SAY -> e.text
        Entry.Kind.TOOL -> "[${Tools.title(e.tool!!)}]"
        else -> null
    }
}.joinToString("\n\n")

@Composable
private fun Asked(e: Entry, canEdit: Boolean, onView: (Viewing) -> Unit, waiting: Boolean = false, onCopy: () -> Unit, onEdit: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(start = 48.dp, top = 12.dp, bottom = 4.dp), Arrangement.spacedBy(6.dp), Alignment.End) {
        if (e.files.isNotEmpty()) FileRow(e.files, null, onView, Alignment.End)
        if (e.text.isNotBlank()) Surface(
            onClick = { menu = true }, enabled = !waiting, shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = if (waiting) 0.5f else 1f),
        ) { Text(e.text, Modifier.padding(horizontal = 16.dp, vertical = 10.dp), style = MaterialTheme.typography.bodyLarge) }
        DropdownMenu(menu, { menu = false }) {
            if (canEdit) DropdownMenuItem(text = { Text("Edit and ask again") }, onClick = { menu = false; onEdit() })
            DropdownMenuItem(text = { Text("Copy") }, onClick = { menu = false; onCopy() })
        }
    }
}

@Composable
private fun Rewrite(text: String, onCancel: () -> Unit, onSend: (String) -> Unit) {
    var t by rememberSaveable { mutableStateOf(text) }
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.End) {
        TextField(
            t, { t = it }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = scheme.secondaryContainer, unfocusedContainerColor = scheme.secondaryContainer,
                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
            ),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            TextButton(onCancel, Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
            FilledTonalButton({ if (t.isNotBlank()) onSend(t.trim()) }, Modifier.heightIn(min = 48.dp)) { Text("Ask") }
        }
    }
}

/** ‹ 2 of 3 › */
@Composable
private fun Versions(all: List<Entry>, shown: Entry, enabled: Boolean, modifier: Modifier = Modifier, onShow: (String) -> Unit) {
    val i = all.indexOfFirst { it.id == shown.id }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        SmallAction(R.drawable.ic_helm_prev, "Earlier version", enabled && i > 0) { onShow(all[i - 1].id) }
        Text("${i + 1} of ${all.size}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SmallAction(R.drawable.ic_helm_next, "Later version", enabled && i < all.lastIndex) { onShow(all[i + 1].id) }
    }
}

@Composable
private fun SmallAction(icon: Int, description: String, enabled: Boolean = true, onClick: () -> Unit) = IconButton(onClick, Modifier.size(44.dp), enabled) {
    Icon(painterResource(icon), description, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.3f))
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AnswerActions(
    e: Entry, versions: List<Entry>, first: Entry, idle: Boolean,
    onCopy: () -> Unit, onRerun: () -> Unit, onRerunWith: () -> Unit, onBranch: () -> Unit, onShow: (String) -> Unit,
) = androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().offset(x = (-12).dp)) {
    if (versions.size > 1) Versions(versions, first, idle, onShow = onShow)
    SmallAction(LayerIcons.Copy, "Copy answer", onClick = onCopy)
    SmallAction(LayerIcons.Refresh, "Answer again", idle, onRerun)
    SmallAction(R.drawable.ic_helm_branch, "Branch into a new chat", onClick = onBranch)
    val name = e.model.ifEmpty { first.model }
    TextButton(onRerunWith, Modifier.heightIn(min = 44.dp), enabled = idle) {
        Text(name.ifEmpty { "Another model" }, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        Icon(painterResource(R.drawable.ic_helm_down), "Answer again with another model", Modifier.padding(start = 2.dp).size(16.dp))
    }
}

/** The model's thinking: the latest of it while it's going, then folded away. */
@Composable
private fun Thought(text: String, live: Boolean) {
    if (text.isBlank()) return
    var open by rememberSaveable { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().clickable { open = !open }) {
        StepLine(R.drawable.ic_helm_now, if (live) "Thinking" else "Thought about it", if (live) Tone.NOW else Tone.PAST)
        if (open || live) {
            val shown = if (open) text else text.trimEnd().takeLast(240).let { if (it.length < text.trimEnd().length) "…" + it.substringAfter(' ') else it }
            Text(shown.replace("**", ""), Modifier.padding(start = 30.dp, bottom = 8.dp), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        }
    }
}

/** One tool call: what it's for, the code as it's written, its output as it comes, and all of it on a tap. */
@Composable
private fun ToolRow(agent: Agent, e: Entry, current: Boolean, onView: (Viewing) -> Unit) {
    val t = e.tool ?: return
    var open by rememberSaveable(e.id) { mutableStateOf(false) }
    val body = remember(t.args) { Tools.body(t) }
    val busy = t.state == ToolRun.State.FORMING || t.state == ToolRun.State.RUNNING
    val scheme = MaterialTheme.colorScheme
    val icon = if ("ui." in body) R.drawable.ic_helm_app else if ("guide(" in body || "learn(" in body || "note(" in body) R.drawable.ic_helm_guide else R.drawable.ic_helm_shell
    Column(Modifier.fillMaxWidth().clickable { open = !open }) {
        StepLine(
            icon, remember(t.args) { Tools.title(t) },
            when { t.state == ToolRun.State.FAILED -> Tone.FAILED; current || t.state == ToolRun.State.RUNNING -> Tone.NOW; else -> Tone.PAST },
            note = when {
                t.state == ToolRun.State.FAILED -> t.output.removePrefix("error: ").lineSequence().firstOrNull()?.take(120) ?: "Didn't finish"
                busy || open -> null
                else -> t.output.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.takeIf { !it.startsWith("Your screen") && !it.startsWith("(") }?.take(120)
            },
        )
        val pad = Modifier.padding(start = 30.dp, bottom = 8.dp)
        if (open) {
            SelectionContainer {
                Column(pad, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (body.isNotEmpty()) CodeBox(body)
                    if (t.output.isNotEmpty()) CodeBox(t.output.take(6_000))
                }
            }
        } else if (busy) {
            val tail = (if (t.output.isNotEmpty()) t.output else body).trimEnd().lines().takeLast(5).joinToString("\n")
            if (tail.isNotBlank()) CodeBox(tail, pad, maxLines = 5)
        }
        if (t.pictures.isNotEmpty()) Row(pad.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            val shown = remember { mutableStateMapOf<String, ImageBitmap>() }
            val spots = remember { mutableMapOf<String, Rect>() }
            fun about(i: Int) = "What Helm saw" + if (t.pictures.size > 1) ", ${i + 1} of ${t.pictures.size}" else ""
            t.pictures.forEachIndexed { i, id ->
                LaunchedEffect(id) { withContext(Dispatchers.IO) { agent.chats.picture(id)?.asImageBitmap() }?.let { shown[id] = it } }
                shown[id]?.let { b ->
                    Image(
                        b, about(i),
                        Modifier.width(if (open) 260.dp else 96.dp).onGloballyPositioned { spots[id] = it.spot() }.clip(RoundedCornerShape(8.dp)).clickable(onClickLabel = "Look closer") {
                            onView(Viewing(t.pictures.mapIndexed { n, p -> Shot(about(n), agent.chats.sharpest(p), preview = shown[p]) { spots[p] ?: Rect.Zero } }, i))
                        },
                    )
                }
            }
        }
        if (current) Hairline(pad)
    }
}

/** Where it is in the window, even where that's scrolled out of sight. */
private fun LayoutCoordinates.spot() = Rect(positionInRoot(), size.toSize())

@Composable
private fun Hairline(modifier: Modifier) = androidx.compose.material3.LinearProgressIndicator(
    modifier.fillMaxWidth().height(2.dp), color = MaterialTheme.colorScheme.primary, trackColor = Color.Transparent,
)

private enum class Tone { NOW, PAST, FAILED }

@Composable
private fun StepLine(icon: Int, text: String, tone: Tone, note: String? = null) = Row(
    Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
) {
    val scheme = MaterialTheme.colorScheme
    Icon(
        painterResource(icon), null, Modifier.padding(top = 1.dp).size(18.dp),
        tint = when (tone) { Tone.NOW -> scheme.primary; Tone.PAST -> scheme.onSurfaceVariant; Tone.FAILED -> scheme.error },
    )
    Column(Modifier.weight(1f)) {
        Text(
            text, style = MaterialTheme.typography.bodyMedium, fontWeight = if (tone == Tone.NOW) FontWeight.Medium else null,
            color = if (tone == Tone.NOW) scheme.onSurface else scheme.onSurfaceVariant,
        )
        if (note != null) Text(
            note, style = MaterialTheme.typography.bodySmall, fontFamily = if (tone == Tone.FAILED) null else FontFamily.Monospace,
            color = if (tone == Tone.FAILED) scheme.error else scheme.onSurfaceVariant, maxLines = if (tone == Tone.FAILED) 3 else 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

// ---- models ----

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun ModelSheet(current: ModelChoice, title: String, onDismiss: () -> Unit, onPick: (ModelChoice) -> Unit) {
    val agent = LocalContext.current.agent
    val models by agent.models.collectAsState()
    LaunchedEffect(Unit) { agent.refreshModels() }
    androidx.compose.material3.ModalBottomSheet(onDismiss) {
        Text(title, Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
        LazyColumn(Modifier.navigationBarsPadding()) {
            items(models.ifEmpty { listOf(current) }) { m ->
                val (name, from) = m.label.substringBefore(" · ").substringAfter(": ") to m.label.substringAfter(" · ", "")
                Row(
                    Modifier.fillMaxWidth().clickable { onPick(m) }.heightIn(min = 56.dp).padding(horizontal = 24.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(name, style = MaterialTheme.typography.bodyLarge)
                        Text(from.ifEmpty { "The default set in Layer" }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (m.modelId == current.modelId && m.accountId == current.accountId) Icon(painterResource(LayerIcons.Check), "In use", Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

/** How the app looked when Helm was done with it. It's among the owner's recent apps now; a tap goes there. */
@Composable
private fun ColumnScope.LeftBehindPicture(b: ImageBitmap, onClick: (() -> Unit)?) = Image(
    b, "The app as Helm left it",
    Modifier.width(168.dp).aspectRatio(b.width.toFloat() / b.height).clip(RoundedCornerShape(12.dp)).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
)

@Composable
private fun LeftBehind(host: Host, chat: Chat) {
    if (chat.pictureAt == null || chat.pictureAt != chat.leaf) return
    val picture = rememberPicture(chat)
    Column(Modifier.padding(vertical = 8.dp)) {
        picture?.let { LeftBehindPicture(it, chat.lastApp?.let { app -> { host.openApp(app) } }) } ?: Spacer(Modifier.height(364.dp))
    }
}

// ---- the box ----

/**
 * What to do next, all within reach of a thumb: the message on top, and under
 * it what goes with it (files, tools, the model) and ways to send it. What's in
 * it is the draft of [chat], or Home's.
 */
@Composable
fun Composer(
    host: Host, chat: String?, hint: String, modifier: Modifier = Modifier,
    listenAtOnce: Boolean = false, onStop: (() -> Unit)? = null, model: String? = null, onModel: () -> Unit = {},
    off: Set<Tools.Group> = emptySet(), onAllow: ((Tools.Group, Boolean) -> Unit)? = null, onSend: (String, List<Attached>) -> Unit,
) {
    val drafts = LocalContext.current.agent.drafts
    val draft = drafts[chat]
    var adding by remember { mutableStateOf(false) }
    var allowing by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    fun send() {
        host.voice.stop()
        if (drafts[chat].let { it.text.isBlank() && it.files.isEmpty() }) return
        val d = drafts.take(chat)
        onSend(d.text.trim(), d.files)
    }
    fun listen() {
        val before = drafts[chat].text.trimEnd()
        host.dictate { t, last -> drafts.write(chat, if (before.isEmpty()) t else "$before $t"); if (last && listenAtOnce) send() }
    }
    LaunchedEffect(Unit) { if (listenAtOnce) listen() }
    Surface(modifier.fillMaxWidth(), shape = SearchShape, color = scheme.surfaceContainerHigh) {
        Column {
            if (draft.files.isNotEmpty()) FileRow(draft.files, { drafts.remove(chat, it) }, {}, Alignment.Start, Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp))
            TextField(
                value = draft.text,
                onValueChange = { host.voice.stop(); drafts.write(chat, it) },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(if (host.voice.listening) "Listening" else hint) },
                maxLines = 6,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                ),
            )
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                LayerIconButton(LayerIcons.Add, "Add photos or files", onClick = { adding = true })
                // Coloured while something is off, so a chat that can't do everything says so.
                if (onAllow != null) LayerIconButton(
                    R.drawable.ic_helm_tools, if (off.isEmpty()) "Tools" else "Tools, ${off.size} off", onClick = { allowing = true },
                    tint = if (off.isEmpty()) scheme.onSurfaceVariant else scheme.primary,
                )
                Box(Modifier.weight(1f)) {
                    if (model != null) TextButton(onModel, Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 8.dp)) {
                        Text(model.substringBefore(" · ").substringAfter(": "), Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Icon(painterResource(R.drawable.ic_helm_down), "Change model", Modifier.padding(start = 4.dp).size(18.dp))
                    }
                }
                LayerIconButton(
                    R.drawable.ic_helm_mic, "Speak", onClick = { if (host.voice.listening) host.voice.stop() else listen() },
                    tint = if (host.voice.listening) scheme.primary else scheme.onSurfaceVariant,
                )
                val solid = IconButtonDefaults.iconButtonColors(containerColor = scheme.primary, contentColor = scheme.onPrimary)
                val ready = draft.text.isNotBlank() || draft.files.isNotEmpty()
                if (ready) IconButton(::send, Modifier.size(48.dp).padding(4.dp), colors = solid) {
                    Icon(painterResource(R.drawable.ic_helm_send), "Send", Modifier.size(24.dp))
                } else if (onStop != null) IconButton(onStop, Modifier.size(48.dp).padding(4.dp), colors = solid) {
                    Icon(painterResource(R.drawable.ic_helm_stop), "Stop", Modifier.size(24.dp))
                }
            }
        }
    }
    if (allowing && onAllow != null) ToolSheet(off, { allowing = false }, { allowing = false; host.allowLinux() }, onAllow)
    if (adding) AddSheet({ adding = false }) { adding = false; host.pick(chat, it) }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun AddSheet(onDismiss: () -> Unit, onPick: (Pick) -> Unit) = androidx.compose.material3.ModalBottomSheet(onDismiss) {
    Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 16.dp, end = 16.dp, bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        for ((what, icon, name) in listOf(
            Triple(Pick.CAMERA, R.drawable.ic_helm_camera, "Camera"), Triple(Pick.PHOTOS, LayerIcons.Image, "Photos"), Triple(Pick.FILES, R.drawable.ic_helm_file, "Files"),
        )) Surface({ onPick(what) }, Modifier.weight(1f), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
            Column(Modifier.padding(vertical = 20.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
                Icon(painterResource(icon), null, Modifier.size(24.dp))
                Text(name, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
        }
    }
}

/** What Helm may use in this chat. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun ToolSheet(off: Set<Tools.Group>, onDismiss: () -> Unit, onLinux: () -> Unit, onAllow: (Tools.Group, Boolean) -> Unit) = androidx.compose.material3.ModalBottomSheet(onDismiss) {
    Column(Modifier.navigationBarsPadding().padding(bottom = 8.dp)) {
        val agent = LocalContext.current.agent
        val linux by agent.linux.state.collectAsState()
        LaunchedEffect(Unit) { agent.linux.refresh() }
        for (g in Tools.Group.entries) if (g != Tools.Group.LINUX || linux != Linux.State.NONE) Row(
            Modifier.fillMaxWidth()
                .then(
                    if (g == Tools.Group.LINUX && linux != Linux.State.READY) Modifier
                    else Modifier.toggleable(g !in off, role = Role.Switch) { onAllow(g, it) },
                ).heightIn(min = 64.dp).padding(horizontal = 24.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(g.label, style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (g == Tools.Group.LINUX && linux == Linux.State.SETTING_UP) "Being set up. This takes some minutes, once." else g.about,
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (g == Tools.Group.LINUX && linux == Linux.State.NOT_ALLOWED) FilledTonalButton(onLinux, Modifier.heightIn(min = 48.dp)) { Text("Allow") }
            else if (g != Tools.Group.LINUX || linux == Linux.State.READY) androidx.compose.material3.Switch(g !in off, null)
        }
    }
}

/** Files with a message: pictures as themselves, the rest by name. Once sent, there's nothing to remove and the pictures open. */
@Composable
private fun FileRow(files: List<Attached>, onRemove: ((Attached) -> Unit)?, onView: (Viewing) -> Unit, align: Alignment.Horizontal, modifier: Modifier = Modifier) {
    val agent = LocalContext.current.agent
    val shown = remember { mutableStateMapOf<String, ImageBitmap>() }
    val spots = remember { mutableMapOf<String, Rect>() }
    fun view(a: Attached) {
        val shots = files.filter { it.pictures > 0 && agent.chats.attachment(it.id).exists() }.flatMap { f ->
            val at = { spots[f.id] ?: Rect.Zero }
            val original = agent.chats.attachment(f.id)
            if (f.pages == 0) listOf(f to Shot(f.name, original, preview = shown[f.id], at = at))
            else List(f.pages) { p -> f to Shot("${f.name}, page ${p + 1}", original, p, shown[f.id].takeIf { p == 0 }, at) }
        }
        val first = shots.indexOfFirst { it.first == a }
        if (first >= 0) onView(Viewing(shots.map { it.second }, first))
    }
    LazyRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, align)) {
        items(files, key = { it.id }) { a ->
            LaunchedEffect(a.id) {
                if (a.pictures > 0) withContext(Dispatchers.IO) { agent.chats.picture(a.picture(0))?.asImageBitmap() }?.let { shown[a.id] = it }
            }
            val picture = shown[a.id]
            Box {
                Surface(Modifier.height(72.dp), shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                    if (picture != null) Image(
                        picture, a.name,
                        Modifier.size(72.dp).onGloballyPositioned { spots[a.id] = it.spot() }.then(if (onRemove == null) Modifier.clickable(onClickLabel = "Look closer") { view(a) } else Modifier),
                        contentScale = ContentScale.Crop,
                    )
                    else Row(Modifier.widthIn(max = 200.dp).padding(start = 12.dp, end = if (onRemove != null) 36.dp else 12.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                        Icon(painterResource(R.drawable.ic_helm_file), null, Modifier.size(24.dp))
                        Text(a.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                // The mark is small but its corner of the tile is a full touch target.
                if (onRemove != null) Box(Modifier.align(Alignment.TopEnd).size(48.dp).clickable { onRemove(a) }.padding(4.dp), Alignment.TopEnd) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.inverseSurface) {
                        Icon(painterResource(LayerIcons.Close), "Remove ${a.name}", Modifier.padding(4.dp).size(14.dp), tint = MaterialTheme.colorScheme.inverseOnSurface)
                    }
                }
            }
        }
    }
}
