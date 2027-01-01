package dev.mandel.layer.helm

import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerMotion
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.ScrollAwayScaffold
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.design.screenGutter
import dev.mandel.layer.helm.web.BrowserPane
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val TextStyle.tabular get() = copy(fontFeatureSettings = "tnum")

@Composable
internal fun StatusBadge(label: String) {
    Surface(shape = PillShape, color = MaterialTheme.colorScheme.secondaryContainer) {
        Text(label, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium.tabular)
    }
}

/** Standalone text action aligned with the surrounding copy. */
@Composable
internal fun InlineAction(label: String, modifier: Modifier = Modifier, destructive: Boolean = false, onClick: () -> Unit) {
    Box(modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = TouchMin),
        contentAlignment = Alignment.CenterStart) {
        Text(label, style = MaterialTheme.typography.labelLarge.tabular,
            color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
    }
}

/** What the activity can do that a composable can't. */
class Host(
    val startControl: () -> Unit,
    val allowModels: () -> Unit,
    val allowLinux: () -> Unit,
    val usePowerButton: () -> Unit,
    val openApp: (String) -> Unit,
    val dictate: ((String, Boolean) -> Unit) -> Unit,
    val copy: (String) -> Unit,
    val voice: Voice,
    /** Has the owner choose files, for the draft in this chat. */
    val pick: (String?, Pick) -> Unit,
)

enum class Pick { CAMERA, PHOTOS, FILES }

@Composable
internal fun HelmUi(host: Host, drafts: BoardDrafts, posture: Posture?, navigation: OwnerNavigation) {
    val ctx = LocalContext.current
    val agent = ctx.agent
    val jobs = ctx.jobs
    val problem by jobs.problem.collectAsState()
    LaunchedEffect(problem) {
        problem?.let {
            android.widget.Toast.makeText(ctx, it, android.widget.Toast.LENGTH_LONG).show()
            jobs.problem.value = null
        }
    }
    val nav = navigation.nav
    val active = nav.open?.active
    val detail = active?.detail
    val list by agent.list.collectAsState()
    val runs by agent.runs.collectAsState()
    val focus = LocalFocusManager.current
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { focus.clearFocus() }
    val openChatId = (active as? ActiveDest.Chat)?.rootId
    // Sampled as it's opened, before it counts as seen. Its row stays where it was tapped until the owner goes elsewhere.
    val heldUnread = remember(openChatId) { openChatId?.takeIf { id -> list?.any { it.id == id && it.unread } == true } }
    var viewing by remember(nav.open) { mutableStateOf<Viewing?>(null) }
    var homeQuery by rememberSaveable { mutableStateOf("") }
    var rail by rememberSaveable { mutableStateOf(HomeRail()) }
    var fraction by rememberSaveable { mutableStateOf<Float?>(null) }
    val slots = rememberSaveableStateHolder()
    val motion = remember { PaneMotion(nav) }
    // Kept loaded and saved until it's out of sight. Whether it slides there is up to the layout.
    val outgoing = motion.leaving(nav)
    val retained = remember { mutableSetOf<String>() }
    val ids = remember(nav, outgoing) { nav.chatIds() + outgoing?.chatIds().orEmpty() }
    LaunchedEffect(agent, ids, list == null) { agent.pinVisible(ids) }
    DisposableEffect(agent) { onDispose { agent.pinVisible(emptySet()); agent.stage = null } }
    val keys = remember(nav, outgoing) {
        (nav.destinations + outgoing?.destinations.orEmpty()).flatMap { owner ->
            listOf(owner.entityKey) + owner.chain.map { it.entityKey(owner) }
        }.toSet()
    }
    SideEffect {
        (retained - keys).forEach(slots::removeState)
        retained.clear()
        retained.addAll(keys.filterNot { it.startsWith("chat/") })
    }
    var focusNewChat by remember { mutableIntStateOf(0) }
    // The composer asks for a routine until the owner goes anywhere else.
    var wantsRoutine by rememberSaveable { mutableStateOf(false) }
    fun go(next: Nav) = navigation.dispatch(next) { wantsRoutine = false; focus.clearFocus() }
    fun newRoutine() = navigation.dispatch(navigation.nav.copy(home = HomeTab.CHATS, open = null)) {
        focus.clearFocus()
        wantsRoutine = true
        focusNewChat++
    }
    /** What's open of it goes with it, its editor too. */
    fun delete(plan: Plan) {
        val current = navigation.nav
        val open = (current.open?.active as? ActiveDest.Routine)?.id == plan.id
        navigation.dispatch(if (open) current.leave() else current) { focus.clearFocus(); jobs.changeRoutine(plan, "remove") }
    }
    fun open(dest: ActiveDest) = go(navigation.nav.open(dest))
    fun follow(dest: ActiveDest) = go(navigation.nav.follow(dest))
    fun show(dest: DetailDest) = go(navigation.nav.showDetail(dest))
    fun close() = go(navigation.nav.closeDetail())
    /** It has been pushed out of sight already, so there's nothing left to slide. */
    fun closeDraggedDetail() = navigation.dispatch(navigation.nav.closeDetail()) { motion.skipTo(navigation.nav); focus.clearFocus() }
    fun back() { navigation.nav.back()?.let(::go) }
    fun chat(id: String): ActiveDest {
        val root = agent.rootFor(id)
        return ActiveDest.Chat(root, if (root == id) null else ChatDetail.Worker(id))
    }
    fun openChat(id: String) = open(chat(id))
    fun followRunChat(id: String, reply: String?) = follow(ActiveDest.Chat(id, replyToTriggerId = reply))
    fun openScreen(id: String) {
        runs[id]?.takeIf { it.screen != null }?.let { open(it.screenDestination()) }
    }
    // Registered before everything else, so it's the last to be asked. Only what's transient (an overlay, a dialog,
    // a local edit) registers for Back in a pane. Going up, closing and leaving are all decided here.
    BackHandler(active != null) { back() }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val screen = detail as? ChatDetail.Screen
        val live = screen?.let { runs[it.sourceChatId] }?.takeIf {
            it.screen != null && it.transfer == null && (screen.sessionId == null || it.displaySession == screen.sessionId)
        }
        var expanded by remember(screen, live?.displaySession) { mutableStateOf(false) }
        // Where the picture was when it was asked to fill the window. In another window or shape, it's nowhere.
        var grownFrom by remember(screen, live?.displaySession, live?.screen, live?.shape, constraints) { mutableStateOf(Rect.Zero) }
        val stage = workspaceLayout(posture, false, fraction)
        val rest = workspaceLayout(posture, active != null, rail.beside(active != null))
        val layout = if (detail != null) stage else rest
        val density = LocalDensity.current
        val covered = viewing != null || expanded
        val strip = if (active == null || covered) null else stripBetween(rest, stage)
        val other = motion.other(navigation, strip) { close() }
        val sliding = strip.takeIf { other != null }
        val bars = if (stage.tabletop) 0f else WindowInsets.navigationBars.getBottom(density) / density.density
        val bounds = stage.secondary ?: stage.primary
        val room = Shape.filling((bounds.width - 32 - 3).coerceAtLeast(1f),
            (bounds.height - bars - 56 - 16 - SCREEN_BAR.value - 3).coerceAtLeast(48f))
        SideEffect { agent.stage = room }
        var focused by remember { mutableStateOf(false) }
        val raised = layout.raiseEditor(WindowInsets.ime.getBottom(density) / density.density, focused)
        val width = maxWidth.value
        val gutter = if (layout.split) 16.dp else screenGutter(layout.primary.width.dp)
        val settleDivider: (Float?) -> Unit = if (detail != null) ({ fraction = it }) else ({ rail = rail.settled(it) })
        val divider = rememberDividerDrag(layout, home = detail == null, navigation, { closeDraggedDetail() }, settleDivider)
        // A detail pushed under its readable width goes out as wide as that, and Home comes in on its other side.
        val pushed = if (strip == null || detail == null) null else stripBetween(rest, workspaceLayout(posture, false, 0f))
        val coming = if (pushed != null && divider.under) nav.closeDetail() else null
        val reveals = remember(active?.entityKey) { mutableStateMapOf<String, String>() }
        // Where a hinge fixes the panes, there's nothing to hide.
        val home = if (active == null || detail != null || layout.fixed || layout.divider == null) null else {
            val attention = !layout.split && hiddenAttention(agent, list.orEmpty(), runs, openChatId)
            HomeToggle(layout.split, attention) { focus.clearFocus(); divider.cancel(); rail = rail.toggled() }
        }
        val projection = nav.project(layout.split)
        val arrange = {
            sliding?.at(motion.progress.value, density.density)
                ?: if (divider.active) divider.arrange(layout, projection, density.density, pushed)
                else layout.arrange(projection, density.density, raised)
        }
        // The status bar over Home is part of it.
        val quiet = MaterialTheme.colorScheme.surfaceContainerLow
        if (layout.split && !layout.tabletop) Box(Modifier.fillMaxSize().drawBehind {
            arrange().panes[Pane.Home]?.let { drawRect(quiet, size = Size(it.right.coerceAtLeast(0).toFloat(), size.height)) }
        })
        Box(Modifier.fillMaxSize().statusBarsPadding().then(if (viewing == null && !expanded) Modifier else Modifier.clearAndSetSemantics {})) {
            CompositionLocalProvider(LocalNavigation provides navigation, LocalHomeToggle provides home) {
                WorkspacePanes(paneSlots(nav, layout, raised, other ?: coming, if (detail != null) rest else stage), layout, slots, arrange,
                    divider.takeIf { active != null && layout.split && !layout.fixed && sliding == null }, settleDivider,
                    { focused = it }, { close() }) { slot ->
                    val fill = Modifier.fillMaxSize()
                    val pane = slot.pane
                    when (pane) {
                        Pane.Home -> Home(host, list, runs, nav.home, { go(navigation.nav.selectHome(it)) },
                            gutter, fill, split = layout.split, openChat = openChatId, held = heldUnread,
                            selected = active.takeIf { layout.split },
                            query = homeQuery, onQuery = { homeQuery = it }, onChat = { openChat(it) }, onOpen = { open(it) },
                            onDeleteRoutine = { delete(it) }, onNewRoutine = { newRoutine() }, wantsRoutine = wantsRoutine,
                            onNewChat = if (layout.split && active is ActiveDest.Chat) ({
                                go(navigation.nav.copy(open = null))
                                focusNewChat++
                            }) else null,
                            focusComposer = focusNewChat)
                        Pane.Dashboard -> HelmDeck(host, jobs, fill, { openChat(it) }, { openScreen(it) },
                            onOpenBoard = { open(ActiveDest.Chat(it, ChatDetail.Board)) },
                            onOpen = { open(it) }, onOpenTab = { homeQuery = ""; go(navigation.nav.selectHome(it)) },
                            onOpenSettings = { open(ActiveDest.Settings) })
                        // A detail on its way out is still the one its owner had.
                        Pane.Active, Pane.Detail -> when (val owner = slot.nav.open?.active) {
                            is ActiveDest.Chat -> ChatColumn(host, drafts, owner, pane == Pane.Detail,
                                gutter, slot.rect, width, reveals, { viewing = it }, expanded, { grownFrom = it; expanded = true })
                            is ActiveDest.Routine -> if (pane == Pane.Detail) {
                                RoutineInspector(owner.id, requireNotNull(owner.detail), gutter, fill, { back() }) { id, reply ->
                                    followRunChat(id, reply)
                                }
                            } else RoutinePane(owner.id, gutter, fill, { back() }, { show(it) },
                                { follow(ActiveDest.Chat(it)) }, { delete(it) }) { name, body ->
                                if (navigation.nav == nav) {
                                    val draft = newId()
                                    navigation.prefills[draft] = name to body
                                    follow(ActiveDest.NewSkill(draft))
                                }
                            }
                            is ActiveDest.Watch -> WatchPane(agent, owner, gutter, fill, { back() }) { follow(chat(it)) }
                            is ActiveDest.Result -> RunPane(owner.job, owner.id, gutter, fill, { back() },
                                { id, reply -> followRunChat(id, reply) }) {
                                follow(ActiveDest.Routine(owner.job))
                            }
                            is ActiveDest.Skill, is ActiveDest.NewSkill -> {
                                val prefill = (owner as? ActiveDest.NewSkill)?.let { navigation.prefills[it.draftId] }
                                SkillDetailScreen((owner as? ActiveDest.Skill)?.slug, gutter, fill,
                                    prefill?.first.orEmpty(), prefill?.second.orEmpty(), host.copy,
                                    onSaved = { go(navigation.nav.replace(ActiveDest.Skill(it))) },
                                    onBack = { back() })
                            }
                            ActiveDest.Settings -> SettingsScreen(host, gutter, fill) { back() }
                            null -> Unit
                        }
                    }
                }
            }
        }
        if (expanded && live != null) Expanded(live, grownFrom) { expanded = false }
        viewing?.let { v -> Viewer(v) { viewing = null } }
    }
    if (navigation.pending != null) androidx.compose.material3.AlertDialog(
        onDismissRequest = { navigation.confirm(false) },
        title = { Text("Discard changes?") },
        confirmButton = {
            TextButton({
                navigation.confirm(true)
                motion.skipTo(navigation.nav)
                // A cross-entity link can retain the editor in cameFrom. Discard its saved draft too.
                if (active != null && navigation.nav.open?.active != active) {
                    slots.removeState(detail?.entityKey(active) ?: active.entityKey)
                }
            }) { Text("Discard", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton({ navigation.confirm(false) }) { Text("Keep editing") } },
    )
}

@Composable
private fun ChatColumn(
    host: Host, drafts: BoardDrafts, owner: ActiveDest.Chat, inspector: Boolean, gutter: Dp,
    rect: PaneRect, width: Float, reveals: MutableMap<String, String>, view: (Viewing) -> Unit,
    expanded: Boolean, expand: (Rect) -> Unit,
) {
    val navigation = LocalNavigation.current
    val nav = navigation.nav
    val agent = LocalContext.current.agent
    val runs by agent.runs.collectAsState()
    val open by agent.open.collectAsState()
    val lost by agent.lost.collectAsState()
    val root = owner.rootId
    val detail = owner.detail.takeIf { inspector }
    val source = detail?.source(root) ?: root
    val chat = open[source]
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { agent.watches.ownerOpened(source) }
    val run = runs[source]
    val summary by boardState<GroupSummary?>(root, null, agent::observeSwarm)
    val group = summary ?: GroupSummary()
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    fun go(next: Nav) = navigation.dispatch(next) { focus.clearFocus() }
    fun back() { navigation.nav.back()?.let(::go) }
    fun show(next: ChatDetail?) = go(navigation.nav.showDetail(next))
    fun revealSource() = show(if (source == root) null else ChatDetail.Worker(source))
    fun artifact(target: ArtifactTarget) {
        if (target.chatId == source) show(ChatDetail.Artifact(target, detail as? ChatDetail.OpensArtifact))
    }
    fun side(anchor: SideAnchor?) {
        val worker = detail as? ChatDetail.Worker
        if (anchor == null) show(ChatDetail.SideChats(source, worker))
        else scope.launch {
            val manager = agent.sideChats(source)
            manager.threads.first { it != null }
            if (navigation.nav == nav) {
                val id = manager.quote(anchor)
                navigation.focusThread = id
                show(ChatDetail.SideThread(source, id, worker))
            }
        }
    }
    fun screen(target: Run) = show(ChatDetail.Screen(target.chatId, null, detail as? ChatDetail.OpensScreen))
    val fill = Modifier.fillMaxSize()
    val (left, right) = rect.screenEdges(width)
    CompositionLocalProvider(LocalSideChat provides { side(it) }, LocalOpenArtifact provides { artifact(it) }) {
        when {
            detail == ChatDetail.Board -> BoardPane(host, agent, drafts, root, group, { back() }, gutter, { screen(it) }) { id ->
                show(if (id == root) null else ChatDetail.Worker(id))
            }
            detail is ChatDetail.Screen -> if (!expanded) {
                ScreenPane(host, detail, chat, run, gutter, { back() }, expand) {
                    // Follow without clearing focus so typing in the adjacent chat composer isn't interrupted.
                    // A pane on its way out is still composed, and mustn't bring itself back.
                    val now = navigation.nav
                    if (now.open?.active == owner) navigation.dispatch(now.showDetail(detail.copy(sessionId = null)))
                }
            }
            detail is ChatDetail.Browser -> BrowserPane(agent, detail, gutter, width >= 600f) { back() }
            detail is ChatDetail.Call -> CallPane(agent, detail, gutter, left, right) { back() }
            detail is ChatDetail.Tasks -> TasksPane(agent, detail, gutter) { back() }
            detail is ChatDetail.Watches -> WatchesPane(agent, detail, gutter, fill) { back() }
            source != root && summary != null && group.members.none { it.chatId == source } ->
                Column { DetailBar("Agent", gutter, "No longer available", { back() }) }
            chat == null -> Unread(source in lost, gutter, fill) { back() }
            detail is ChatDetail.Artifact -> ArtifactDestination(agent, host, chat, detail.target, gutter, width >= 600f, fill, view) { back() }
            detail is ChatDetail.Files -> {
                val jobs by LocalContext.current.jobs.list.collectAsState()
                ChatFiles(agent, chat, group, jobs.plans, gutter, detail, { show(it) }, fill, view, { artifact(it) },
                    { go(navigation.nav.follow(ActiveDest.Routine(it))) }, host.copy) { back() }
            }
            detail is ChatDetail.Plan -> PlanPane(agent, chat, idle = run == null, gutter, fill) { back() }
            detail == ChatDetail.Info -> ChatDetails(host, agent, chat, gutter, fill) { back() }
            detail is ChatDetail.SideChats || detail is ChatDetail.SideThread -> {
                val thread = detail as? ChatDetail.SideThread
                val worker = if (source == root) null else ChatDetail.Worker(source)
                val list = ChatDetail.SideChats(source, worker)
                val manager = agent.sideChats(source)
                CompositionLocalProvider(LocalChatFileOpener provides { id ->
                    chat.path.visibleFile(chat.path.lastIndex, id)?.let { openChatFile(source, it, view, { target -> artifact(target) }) }
                }) {
                    SideChatDestination(host, drafts, chat, run?.routineModel, manager, thread?.threadId,
                        focus = if (thread != null && navigation.focusThread == thread.threadId) 1 else 0,
                        onSelect = { id, focusEditor ->
                            navigation.focusThread = id.takeIf { focusEditor }
                            show(if (id == null) list else ChatDetail.SideThread(source, id, if (thread == null) list else thread.up))
                        },
                        back = { back() }, onClose = { revealSource() },
                        onReveal = { reveals[source] = it; revealSource() },
                        onScreen = run?.takeIf { it.screen != null }?.let { { screen(it) } })
                }
            }
            else -> {
                if (chat.agent == null) MarkSeen(agent, chat)
                // Opened from Files or from the dock, it's the same thing beside the chat.
                val selected = owner.chain.lastOrNull { it !is ChatDetail.Files }
                val screens = runs.values.filter { it.rootId == root && it.screen != null }
                ChatPane(host, drafts, reveals[source], { reveals.remove(source) }, chat, run, group, selected,
                    screens, gutter, fill.then(onPaneTouch(owner.detail is ChatDetail.Screen) { agent.handBack() }),
                    (owner.detail as? ChatDetail.Screen)?.sourceChatId != source, left, right,
                    owner.replyToTriggerId.takeUnless { inspector }, { back() }, { go(navigation.nav.copy(open = null)) },
                    { show(ChatDetail.Board) }, { go(navigation.nav.follow(ActiveDest.Chat(it))) }, { show(it) }, view,
                    { run?.let(::screen) })
            }
        }
    }
}

/** Whether something in Home waits for the owner. Asked only while Home is hidden. */
@Composable
private fun hiddenAttention(agent: Agent, heads: List<Head>, runs: Map<String, Run>, open: String?): Boolean {
    val jobs by LocalContext.current.jobs.list.collectAsState()
    val states = rememberChatLiveStates(agent, jobs, heads, runs)
    return remember(heads, states, open) { othersNeedOwner(heads, states, open) }
}

/** While the owner can see the chat, so is every answer that comes. */
@Composable
private fun MarkSeen(agent: Agent, chat: Chat) {
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, chat.id, chat.answeredAt) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { agent.markSeen(chat.id) }
    }
}

/** The chat's screen while it has one, and how it last looked in between. [follow] goes on to a newer session. */
@Composable
private fun ScreenPane(
    host: Host, detail: ChatDetail.Screen, chat: Chat?, run: Run?, gutter: Dp, back: () -> Unit, expand: (Rect) -> Unit,
    follow: () -> Unit,
) {
    val display = run?.screen
    val live = display != null && (detail.sessionId == null || detail.sessionId == run.displaySession)
    var at by remember(run?.displaySession, display, run?.shape, run?.preview) { mutableStateOf(Rect.Zero) }
    // Read while the screen is still live too, so it's there when the turn ends.
    val last = rememberLastScreen(chat)
    if (display != null && !live) LaunchedEffect(run.displaySession) { follow() }
    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        DetailBar(if (live) "Live screen" else if (run != null) "Screen" else "Last screen", gutter, null, back,
            actions = if (live && run.transfer == null) listOf("Full screen" to { expand(at) }) else emptyList())
        Box(Modifier.weight(1f).padding(horizontal = gutter, vertical = 8.dp)) {
            if (live) {
                val use = remember(display) { androidx.compose.runtime.mutableLongStateOf(0L) }
                if (run.transfer == null) PreviewLifetime(display, use)
                StageScreen(run, use) { at = it }
            } else LastScreen(host, chat, last, running = run != null)
        }
    }
}

/** [image] is null when there's no picture for [at]. */
private class LastPicture(val at: String?, val image: ImageBitmap?)

/** Null until it's been looked for. An older picture stays until the newer one is read. */
@Composable
private fun rememberLastScreen(chat: Chat?): LastPicture? {
    val agent = LocalContext.current.agent
    val at = chat?.pictureAt
    val last by key(chat?.id) {
        produceState<LastPicture?>(null, at) {
            value = LastPicture(at, withContext(Dispatchers.IO) { at?.let { agent.chats.picture("left-$it", 960) } })
        }
    }
    return last
}

/** Laid out as [StageScreen] is, so the picture hardly moves when the screen comes back. */
@Composable
private fun LastScreen(host: Host, chat: Chat?, last: LastPicture?, running: Boolean) {
    val agent = LocalContext.current.agent
    val quiet = MaterialTheme.colorScheme.surfaceContainerLow
    val ink = HelmTheme.signals.ink3
    val spoken = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    val image = last?.image
    if (image == null) {
        Box(Modifier.fillMaxSize().clip(TileShape).background(quiet).padding(16.dp), Alignment.Center) {
            // Says nothing while a picture is still being read.
            if (running || last != null && last.at == chat?.pictureAt) {
                Text(if (running) "Waiting for screen…" else "No screen yet", spoken, style = HelmText.rowMeta, color = ink)
            }
        }
        return
    }
    Column(Modifier.fillMaxSize().clip(TileShape).background(quiet)) {
        Row(Modifier.fillMaxWidth().height(SCREEN_BAR).padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(if (running) "Waiting for screen…" else "Resumes on next step", spoken.weight(1f),
                style = HelmText.rowMeta, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (chat != null) chat.lastApp?.let { app ->
                TextButton({ agent.releaseParkedScreen(chat.id); host.openApp(app) }, Modifier.heightIn(min = TouchMin)) {
                    Text("Open app", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Image(image, "Last screen, as Helm left it", Modifier.weight(1f).fillMaxWidth())
    }
}

/** Room for who has the live screen, above it. */
private val SCREEN_BAR = 52.dp

/** Observe a deliberate touch without consuming the child's scroll, selection or click. */
@Composable
private fun onPaneTouch(protectSelection: Boolean = false, onTouch: () -> Unit): Modifier {
    val latest by rememberUpdatedState(onTouch)
    return Modifier.pointerInput(protectSelection) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.isConsumed) return@awaitEachGesture // The divider's.
            if (protectSelection) {
                // Header overflow and long-press selection can open an aside. Neither yields ownership.
                if (down.position.y <= 56.dp.toPx()) return@awaitEachGesture
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
                        ?: return@awaitEachGesture
                    if (change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis)
                        return@awaitEachGesture
                    if (!change.pressed || (change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                }
            }
            latest()
        }
    }
}

/** [onPlaced] hears where the picture itself is, without the bars around it. */
@Composable
private fun StageScreen(run: Run, use: androidx.compose.runtime.MutableLongState, onPlaced: (Rect) -> Unit) {
    val screen = run.screen ?: return
    val agent = LocalContext.current.agent
    val driver = when {
        run.ownership.awaitsOwner && run.transfer != null -> Driver.NeedsYou
        run.ownership == ScreenOwnership.OwnerPreview -> Driver.You
        else -> Driver.Helm
    }
    if (run.transfer != null) {
        Box(Modifier.fillMaxSize().ownershipFrame(driver, TileShape), Alignment.Center) {
            HelmCard(Modifier.padding(16.dp), asks = driver == Driver.NeedsYou) { OwnershipRow(run) }
        }
        return
    }
    val visible = run.preview == PreviewAvailability.Visible
    val context = LocalContext.current
    val app = remember(run.screenApp) {
        run.screenApp?.let { Apps.label(context, it) }
            ?: "Phone screen"
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val narrow = maxWidth < 480.dp
        Column(Modifier.fillMaxSize().ownershipFrame(driver, TileShape), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().height(SCREEN_BAR).background(MaterialTheme.colorScheme.surfaceContainerLow).padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Column(Modifier.weight(1f)) {
                    OwnershipLabel(driver, app)
                    if (driver == Driver.You) Text("Helm goes on when you stop", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                // In words when Helm is having trouble with the app, or the app can't be shown here.
                if (HandoffHint.shouldSuggest(run.preview, run.screenErrors)) MoveToPhone(run)
                else LayerIconButton(R.drawable.ic_helm_open_phone, "Move to phone", { agent.handoffToOwner(run.chatId) })
                if (visible || driver == Driver.You) OwnershipButton(driver, "Take over", short = narrow) {
                    if (driver == Driver.You) agent.handBack() else use.longValue = System.currentTimeMillis()
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                val fit = if (visible) Modifier.aspectRatio(run.shape.ratio, matchHeightConstraintsFirst = maxWidth / maxHeight > run.shape.ratio)
                    .onGloballyPositioned { onPlaced(it.boundsInRoot()) }
                else Modifier.fillMaxSize()
                DrivenScreen(screen, run.shape, fit, use, run.preview, manageLifetime = false)
            }
            if (visible) FieldBox(screen, use)
        }
    }
}

/** Under a miniature: opens the live screen as tapping it does, unless Helm needs the owner to finish on the phone itself. */
@Composable
internal fun MiniatureAction(chatId: String, suggestHandoff: Boolean, onOpen: () -> Unit) {
    if (suggestHandoff) MoveToPhone(chatId, true)
    else TextButton(onOpen, Modifier.heightIn(min = 48.dp)) { Text("Open screen") }
}

@Composable
internal fun MoveToPhone(run: Run) = MoveToPhone(run.chatId, HandoffHint.shouldSuggest(run.preview, run.screenErrors))

/** Pauses Helm and moves the app to the phone's own display. */
@Composable
internal fun MoveToPhone(chatId: String, suggest: Boolean) {
    val agent = LocalContext.current.agent
    val click = { agent.handoffToOwner(chatId) }
    val target = Modifier.heightIn(min = 48.dp)
    if (suggest) {
        FilledTonalButton(click, target) { Text("Move to phone") }
    } else TextButton(click, target) { Text("Move to phone") }
}

@Composable
internal fun OwnershipRow(run: Run, modifier: Modifier = Modifier) =
    OwnershipRow(run.chatId, run.ownerStatus, run.ownership, modifier)

@Composable
internal fun OwnershipRow(chatId: String, status: String, ownership: ScreenOwnership, modifier: Modifier = Modifier) {
    val agent = LocalContext.current.agent
    val target = Modifier.heightIn(min = 48.dp)
    Column(modifier.fillMaxWidth()) {
        Text(status, style = MaterialTheme.typography.bodyMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            when (val state = ownership) {
                is ScreenOwnership.OnPhone -> FilledTonalButton({ agent.reclaimFromOwner(chatId, state.token) }, target) {
                    Text("Return to Helm")
                }
                is ScreenOwnership.RecoveryRequired -> {
                    FilledTonalButton({ agent.recover(chatId, state) }, target) {
                        Text(if (state.reason == ScreenOwnership.Reason.Closed) "Reopen app" else "Retry")
                    }
                    TextButton({ agent.stop(chatId) }, target) { Text("Stop") }
                }
                else -> Unit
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
    HelmSectionTitle("Try", Modifier.padding(bottom = 4.dp))
    for (i in IDEAS) Box(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable { onPick(i) }, contentAlignment = Alignment.CenterStart) {
        Text(i, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyLarge)
    }
}

// ---- home ----

/** How many more runs a search of Routines shows at a time. */
private const val RESULTS_PAGE = 20

internal fun restoredTab(name:String)=if(name=="SCHEDULED")HomeTab.ROUTINES else HomeTab.entries.find{it.name==name}?:HomeTab.CHATS

@Composable
private fun Home(
    host: Host, inventory: List<Head>?, runs: Map<String, Run>, tab: HomeTab, onTab: (HomeTab) -> Unit,
    gutter: Dp, modifier: Modifier, split: Boolean, openChat: String?, held: String?,
    /** What's open beside the list. Null when only one of them can be seen. */
    selected: ActiveDest?,
    query: String, onQuery: (String) -> Unit, onChat: (String) -> Unit, onOpen: (ActiveDest) -> Unit,
    onDeleteRoutine: (Plan) -> Unit, onNewRoutine: () -> Unit, wantsRoutine: Boolean,
    onNewChat: (() -> Unit)? = null, focusComposer: Int = 0,
) {
    val ctx = LocalContext.current
    val agent = ctx.agent
    val jobs = ctx.jobs
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val connected by Phone.server.collectAsState()
    val shell by LayerShell.state.collectAsState()
    val needsModel by agent.needsModelAccess.collectAsState()
    val needsUpdate by agent.needsLayerUpdate.collectAsState()
    val trouble by agent.trouble.collectAsState(null)
    val list = inventory
    val jobList by jobs.list.collectAsState()
    val alarmAccess by jobs.access.collectAsState()
    val skillRev by agent.skills.revision.collectAsState()
    var skillReload by remember { mutableIntStateOf(0) }
    var skillError by remember { mutableStateOf<String?>(null) }
    var library by remember { mutableStateOf<SkillLibrary?>(null) }
    var forgetting by remember { mutableStateOf<String?>(null) }
    // Deleted for the owner, though perhaps not yet in what was last read.
    var gone by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(skillRev, skillReload) {
        runCatching {
            withContext(Dispatchers.IO) {
                SkillLibrary(agent.chats.notes(), agent.skills.all(), agent.skills.conflicts())
            }
        }.onSuccess { read -> library = read; gone = gone.filterTo(mutableSetOf()) { it in read.notes } }.onFailure { skillError = it.message }
    }
    fun mutateSkills(block: () -> Unit) {
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { block() } }
                .onSuccess { skillReload++ }
                .onFailure { skillError = it.message ?: "Couldn't update skills" }
        }
    }
    skillError?.let { msg ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { skillError = null },
            title = { Text("Skills") },
            text = { Text(msg) },
            confirmButton = { TextButton({ skillError = null }) { Text("OK") } },
        )
    }

    var searching by rememberSaveable { mutableStateOf(false) }
    var beginSearch by remember { mutableStateOf(false) }
    val searchOpen = searching || query.isNotEmpty()
    var chatFilter by rememberSaveable { mutableStateOf<ChatFilter?>(null) }
    val focus = LocalFocusManager.current
    fun closeSearch() {
        focus.clearFocus()
        searching = false
        chatFilter = null
        onQuery("")
    }
    fun select(next: HomeTab) {
        if (next == tab) return
        closeSearch()
        onTab(next)
    }
    // Beside something open, Back is that one's.
    BackHandler(LocalNavigation.current.nav.open == null && (searchOpen || tab != HomeTab.CHATS)) {
        if (searchOpen) closeSearch() else onTab(HomeTab.CHATS)
    }

    val chatsState = rememberLazyListState()
    val scheduledState = rememberLazyListState()
    val skillsState = rememberLazyListState()
    val term = query.trim()
    val (shownTerm, results) = if (tab != HomeTab.CHATS || term.isEmpty() || list == null) "" to list else {
        produceState("" to list, list, term) { value = term to agent.chats.db.search(list, term) }.value
    }
    val liveStates = if (tab == HomeTab.CHATS) rememberChatLiveStates(agent, jobList, results.orEmpty(), runs) else emptyMap()
    val filterCounts = remember(results, liveStates) { chatFilterCounts(results.orEmpty(), liveStates) }
    val narrowed = shownTerm.isNotEmpty() || chatFilter != null
    val state = when (tab) {
        HomeTab.CHATS -> if (!narrowed) chatsState else key(shownTerm, chatFilter) { rememberLazyListState() }
        HomeTab.ROUTINES -> scheduledState
        HomeTab.SKILLS -> skillsState
    }
    var archivedExpanded by rememberSaveable { mutableStateOf(false) }
    val now by produceState(System.currentTimeMillis(), tab) {
        while (true) {
            value = System.currentTimeMillis()
            kotlinx.coroutines.delay(60_000L)
        }
    }
    val is24Hour = DateFormat.is24HourFormat(ctx)
    val zone = ZoneId.systemDefault()
    val watching by agent.watchViews.collectAsState()
    val calls by agent.calls.allCalls.collectAsState()
    val statuses = remember(results, liveStates, runs, jobList, now, zone, is24Hour, watching, calls, openChat) {
        val callsByChat = calls.groupBy { it.chatId }
        results.orEmpty().associate {
            it.id to chatPresence(it, liveStates[it.id], runs[it.id], jobList, watching[it.id].orEmpty(),
                callsByChat[it.id].orEmpty(), now, open = it.id == openChat, zone, is24Hour)
        }
    }
    val today = LocalDate.now(zone)
    val byId = remember(results) { results.orEmpty().associateBy { it.id } }
    val groups = settled(state.isScrollInProgress, listOf(tab, shownTerm, chatFilter), remember(tab, results, statuses, liveStates, held, narrowed, shownTerm, chatFilter, today, zone) {
        val filter = chatFilter
        when {
            tab != HomeTab.CHATS -> emptyList()
            narrowed -> listOf(ChatGroup(if (shownTerm.isNotEmpty()) "Matches" else filter?.label.orEmpty(),
                results.orEmpty().filter { filter == null || filter.matches(it, liveStates[it.id]) }))
            else -> chatGroups(results.orEmpty(), { statuses.getValue(it.id).presence }, held, today, zone)
        }
    })
    // The composer takes the cursor once for each New chat, not again when it comes back after a search.
    var focusGiven by rememberSaveable { mutableIntStateOf(0) }
    var archivedNow by remember { mutableStateOf<Head?>(null) }
    var revealedChat by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.isScrollInProgress, tab, searchOpen) {
        if (state.isScrollInProgress || tab != HomeTab.CHATS) revealedChat = null
    }
    // An open tray is transient, so it goes first. One that's no longer listed can't be seen to close.
    BackHandler(revealedChat != null && groups.any { group -> group.chats.any { it.id == revealedChat } }) { revealedChat = null }
    val activeJobs = remember(jobList.plans) { jobList.plans.count { it.active } }
    val skillConflicts = library?.conflicts?.size ?: 0
    val undo by jobs.undo.collectAsState()
    // Only a search reads the run log, as far back as its results are shown.
    var limit by rememberSaveable(term) { mutableIntStateOf(RESULTS_PAGE) }
    val log by produceState<Pair<String, List<Record>>?>(null, tab, term, jobList, limit) {
        value = if (tab == HomeTab.ROUTINES && jobList.loaded && term.isNotEmpty())
            term to withContext(Dispatchers.IO) { jobs.feed(term, limit, null) } else null
    }
    val page = log?.takeIf { it.first == term }?.second
    val handoffs = routineHandoffs(runs)
    val projection = if (tab == HomeTab.ROUTINES && jobList.loaded && inventory != null) {
        remember(jobList, inventory, handoffs, alarmAccess, term, page, watching) {
            dashboard(jobList, inventory, handoffs, alarmAccess, term, System.currentTimeMillis(), page.orEmpty(), watching.values.flatten())
        }
    } else null
    // With nothing going on above them, the paused ones are what there is to see, as after Pause all.
    val lonely = projection != null && projection.active.isEmpty() && projection.watching.isEmpty()
    var pausedToggled by rememberSaveable(term, lonely) { mutableStateOf<Boolean?>(null) }
    var endedToggled by rememberSaveable(term) { mutableStateOf<Boolean?>(null) }
    val pausedOpen = pausedToggled ?: (lonely || term.isNotEmpty())
    val endedOpen = endedToggled ?: term.isNotEmpty()
    fun newRoutine() {
        closeSearch()
        onNewRoutine()
    }
    var pausingAll by remember { mutableStateOf(false) }
    if (pausingAll) AlertDialog(
        onDismissRequest = { pausingAll = false },
        title = { Text("Pause all routines?") },
        text = { Text("Pauses every active routine and stops the ones running now. Routine proposals you haven't answered and notifications waiting to be handled are discarded.") },
        confirmButton = {
            TextButton({
                pausingAll = false
                jobs.scope.launch { runCatching { jobs.pauseAll() }.onFailure(jobs::failed) }
            }) { Text("Pause all") }
        },
        dismissButton = { TextButton({ pausingAll = false }) { Text("Cancel") } },
    )

    Column(modifier.navigationBarsPadding().imePadding()) {
        ScrollAwayScaffold(state, Modifier.weight(1f), pinned = searchOpen, header = {
            if (searchOpen) {
                val (measure, cutout) = rememberBarCutout()
                Column(measure.fillMaxWidth().padding(top = cutoutTopPadding(cutout)).padding(horizontal = gutter, vertical = 6.dp)) {
                    DockSearch(query, onQuery, tab.searchHint, beginSearch, { beginSearch = false }) { closeSearch() }
                    if (tab == HomeTab.CHATS) ChatFilterBar(chatFilter, filterCounts, { chatFilter = it }, Modifier.padding(top = 4.dp))
                }
            } else {
                HomeHeader(tab, { select(it) }, mapOf(HomeTab.ROUTINES to activeJobs, HomeTab.SKILLS to skillConflicts), gutter,
                    onSearch = { searching = true; beginSearch = true }, onSettings = { onOpen(ActiveDest.Settings) })
            }
        }) { top ->
            Box(Modifier.fillMaxSize()) {
                // A chat's row reaches past the rail its words are on, so there each item keeps to it by itself.
                val rail = Modifier.padding(horizontal = gutter)
                val sides = if (tab == HomeTab.CHATS) 0.dp else gutter
                LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(start = sides, top = top, end = sides, bottom = 32.dp)) {
                    when (tab) {
                        HomeTab.CHATS -> {
                            if (!split) {
                                if (needsUpdate) item("update") { Notice("Helm needs the newer Layer app to work.", null, rail) {} }
                                else if (needsModel) item("model") { Notice("Helm needs a model to think with.", "Open Layer", rail, host.allowModels) }
                                if (connected == null && shell != LayerShell.State.UNKNOWN && shell != LayerShell.State.READY && !(needsUpdate && shell == LayerShell.State.OLD_LAYER)) item("control") {
                                    Notice(
                                        when (shell) {
                                            LayerShell.State.HELPER_STOPPED -> "Layer's phone bridge stops when the phone restarts. Start it again in Layer."
                                            LayerShell.State.OLD_LAYER -> "Update Layer so Helm can connect to the phone."
                                            else -> "Helm can answer, but Layer hasn't allowed phone access yet."
                                        },
                                        if (shell == LayerShell.State.OLD_LAYER) null else "Open Layer",
                                        rail, host.startControl,
                                    )
                                }
                            }
                            trouble?.let { t -> item("trouble") { Notice(t, "OK", rail, agent::understood) } }
                            fun rows(group: ChatGroup) = items(group.chats, key = { it.id }) { shown ->
                                // The order may be held for a moment. What a row says isn't.
                                val head = byId[shown.id] ?: shown
                                val status = statuses[shown.id] ?: ChatPresence(Presence.Idle, "")
                                val live = liveStates[shown.id]
                                val stopsWork = live?.running == true || live?.hasResources == true
                                ChatRow(
                                    agent, head,
                                    if (narrowed && head.archivedAt != null && status.presence >= Presence.Unread)
                                        status.copy(summary = "Archived · ${status.summary}".removeSuffix(" · ")) else status,
                                    compactTimestamp(head.updatedAt, now),
                                    selected = split && head.id == openChat, gutter = gutter,
                                    revealed = revealedChat == head.id,
                                    onRevealedChange = { open ->
                                        revealedChat = if (open) head.id else if (revealedChat == head.id) null else revealedChat
                                    },
                                    onClick = { revealedChat = null; onChat(head.id) },
                                    onArchive = if (head.archivedAt == null) ({
                                        if (!stopsWork) archivedNow = head
                                        scope.launch(Dispatchers.IO) { agent.setArchived(head.id, true) }
                                    }) else null,
                                    archiveStopsWork = stopsWork,
                                    timeDescription = compactTimestampSpoken(head.updatedAt, now),
                                )
                            }
                            for ((i, group) in groups.withIndex()) {
                                if (group.chats.isEmpty()) continue
                                if (group.title == ARCHIVED && !narrowed) {
                                    item("archived") {
                                        DisclosureRow(ARCHIVED, archivedExpanded, { archivedExpanded = !archivedExpanded },
                                            rail.padding(top = 8.dp), group.chats.size.toString())
                                    }
                                    if (archivedExpanded) rows(group)
                                } else {
                                    item("group-${group.title}") {
                                        SectionHeader(group.title, group.chats.size.toString(), topPad = if (i == 0) 8.dp else 16.dp, modifier = rail)
                                    }
                                    rows(group)
                                }
                            }
                            val none = narrowed && term == shownTerm && groups.all { it.chats.isEmpty() }
                            if (none) item("no matches") {
                                Column(rail.fillMaxWidth().padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(chatFilter?.emptyLabel ?: "No chats found", style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (chatFilter != null) TextButton({ chatFilter = null }) { Text("Show all") }
                                }
                            }
                            if (!split && !narrowed && list?.isEmpty() == true) item("ideas") { Ideas(rail.padding(top = 8.dp)) { onChat(agent.send(null, it)) } }
                        }
                        HomeTab.ROUTINES -> {
                            val more = (projection?.results?.size ?: 0) > limit || (page?.size ?: 0) >= limit
                            routineItems(projection, jobList, term, searching = term.isNotEmpty() && page == null, selected, now,
                                pausedOpen, { pausedToggled = !pausedOpen }, endedOpen, { endedToggled = !endedOpen },
                                shownResults = limit, moreResults = if (more) ({ limit += RESULTS_PAGE }) else null,
                                open = onOpen, chat = onChat, newRoutine = { newRoutine() }, delete = onDeleteRoutine)
                        }
                        HomeTab.SKILLS -> {
                            val data = library
                            if (data != null) {
                                skillsListItems(
                                    data.copy(notes = data.notes - gone), query, (selected as? ActiveDest.Skill)?.slug,
                                    onSelect = { onOpen(ActiveDest.Skill(it)) },
                                    onForgetNote = { note -> gone = gone + note; forgetting = note },
                                    onResolveConflict = { conflict, keep -> mutateSkills { agent.resolveSkill(conflict, keep) } },
                                )
                            }
                        }
                    }
                }
                // Rows fade out over the dock rather than being cut off by it.
                val surface = MaterialTheme.colorScheme.surface
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(24.dp)
                    .background(Brush.verticalGradient(listOf(surface.copy(alpha = 0f), surface))))
            }
        }
        undo?.let{item->
            androidx.compose.material3.Snackbar(action={TextButton({jobs.scope.launch{jobs.restore(item)}}){Text("Undo")}}){Text(item.label)}
        }
        forgetting?.let { note ->
            key(note) {
                val wait = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(5_000, containsText = true, containsControls = true) ?: 5_000
                val kept = remember { booleanArrayOf(false) }
                LaunchedEffect(Unit) { kotlinx.coroutines.delay(wait); forgetting = null }
                // A synced deletion can't be taken back, so nothing is deleted while it still can be undone.
                DisposableEffect(Unit) {
                    onDispose {
                        if (!kept[0]) jobs.scope.launch {
                            runCatching { withContext(Dispatchers.IO) { agent.forgetNote(note) } }
                                .onSuccess { skillReload++ }
                                .onFailure { gone = gone - note; skillError = it.message ?: "Couldn't delete the note" }
                        }
                    }
                }
                androidx.compose.material3.Snackbar(Modifier.padding(horizontal = gutter, vertical = 4.dp), action = {
                    TextButton({ kept[0] = true; gone = gone - note; forgetting = null }) {
                        Text("Undo", color = MaterialTheme.colorScheme.inversePrimary)
                    }
                }) { Text("Note deleted") }
            }
        }
        archivedNow?.let { head ->
            val wait = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(5_000, containsText = true, containsControls = true) ?: 5_000
            LaunchedEffect(head) { kotlinx.coroutines.delay(wait); archivedNow = null }
            androidx.compose.material3.Snackbar(Modifier.padding(horizontal = gutter, vertical = 4.dp), action = {
                TextButton({
                    archivedNow = null
                    scope.launch(Dispatchers.IO) {
                        if (head.pinnedAt != null) agent.setPinned(head.id, true) else agent.setArchived(head.id, false)
                    }
                }) { Text("Undo", color = MaterialTheme.colorScheme.inversePrimary) }
            }) { Text("Archived “${head.title}”", maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        if (!searchOpen) Column(Modifier.padding(horizontal = gutter).padding(top = 6.dp, bottom = 12.dp)) {
            when (tab) {
                HomeTab.CHATS -> if (onNewChat != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DockPill(LayerIcons.Add, "New chat", onNewChat)
                    }
                } else {
                    val model by agent.model.collectAsState()
                    val off by agent.off.collectAsState()
                    var picking by remember { mutableStateOf(false) }
                    if (picking) ModelSheet(model, "Model", { picking = false }) { picking = false; agent.choose(it, null) }
                    Composer(
                        host, null, if (wantsRoutine) "What should Helm do, and when?" else "What do you want done?", Modifier.fillMaxWidth(),
                        model = model.label, onModel = { picking = true }, off = off, onAllow = { g, on -> agent.allow(g, on, null) },
                        focus = if (focusComposer == focusGiven) 0 else focusComposer,
                    ) { d, _ -> onChat(agent.send(null, d.text.trim(), files = d.files)) }
                    LaunchedEffect(focusComposer) { focusGiven = focusComposer }
                }
                HomeTab.ROUTINES -> Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    DockPill(LayerIcons.Add, "New routine") { newRoutine() }
                    DockMenu("More routines options", listOf("Pause all routines" to { pausingAll = true }))
                }
                HomeTab.SKILLS -> Row(verticalAlignment = Alignment.CenterVertically) {
                    DockPill(LayerIcons.Add, "New skill") { onOpen(ActiveDest.NewSkill(newId())) }
                }
            }
        }
    }
}

/** [fresh], but not while the owner is scrolling, when a row mustn't move from under their thumb. Another [list] can't wait. */
@Composable
private fun <T> settled(scrolling: Boolean, list: Any, fresh: T): T {
    val last = remember(list) { arrayOf<Any?>(fresh) }
    if (!scrolling) last[0] = fresh
    @Suppress("UNCHECKED_CAST")
    return last[0] as T
}

/** A row of segments in one rounded track; the selected one fills with secondaryContainer (VISUAL_LANGUAGE.md §3). */
@Composable
internal fun <T> SegPill(
    options: List<T>, selected: T, onSelect: (T) -> Unit, label: (T) -> String,
    modifier: Modifier = Modifier, fill: Boolean = false,
    content: @Composable (T, Boolean) -> Unit,
) {
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
    Row(
        modifier.heightIn(min = 48.dp)
            .drawBehind {
                val trackH = 42.dp.toPx().coerceAtMost(size.height)
                drawRoundRect(
                    color = trackColor,
                    topLeft = Offset(0f, (size.height - trackH) / 2f),
                    size = Size(size.width, trackH),
                    cornerRadius = CornerRadius(trackH / 2f),
                )
            }
            .padding(horizontal = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (o in options) {
            val sel = o == selected
            val bg = animateColorAsState(if (sel) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent, tween(LayerMotion.Quick), label = "seg")
            Box(
                (if (fill) Modifier.weight(1f) else Modifier.widthIn(min = 48.dp))
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .selectable(selected = sel, role = Role.Tab, onClick = { onSelect(o) })
                    .semantics { contentDescription = label(o) },
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    (if (fill) Modifier.fillMaxWidth() else Modifier)
                        .heightIn(min = 36.dp)
                        .clip(CircleShape)
                        .drawBehind { drawRect(bg.value) }
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) { content(o, sel) }
            }
        }
    }
}

/** Dedicated Settings screen (VISUAL_LANGUAGE.md §4 Pattern C). */
@Composable
private fun SettingsScreen(host: Host, gutter: Dp, modifier: Modifier, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val agent = ctx.agent
    val model by agent.model.collectAsState()
    val assistModel by agent.assistModel.collectAsState()
    val off by agent.off.collectAsState()
    val linux by agent.linux.state.collectAsState()
    val connected by Phone.server.collectAsState()
    val shell by LayerShell.state.collectAsState()
    var pickingModel by remember { mutableStateOf(false) }
    var pickingAssistModel by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var confirmClear by remember { mutableStateOf(false) }
    var clearingBrowser by remember { mutableStateOf(false) }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear browser data?") },
            text = { Text("This closes browser tabs in all chats, removes their cards, clears site data, and signs you out of websites in Helm.") },
            dismissButton = { TextButton({ confirmClear = false }) { Text("Cancel") } },
            confirmButton = {
                TextButton({
                    confirmClear = false
                    clearingBrowser = true
                    scope.launch {
                        val result = runCatching { agent.browser.clearAllBrowserData() }
                        clearingBrowser = false
                        val message = if (result.isSuccess) "Browser data cleared" else "Couldn’t clear all browser data"
                        android.widget.Toast.makeText(ctx, message, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }) { Text("Clear", color = MaterialTheme.colorScheme.error) }
            },
        )
    }
    LaunchedEffect(Unit) {
        agent.linux.refresh()
        if (connected == null) Phone.connect(ctx)
    }
    if (pickingModel) {
        ModelSheet(model, "Default model", { pickingModel = false }) { pickingModel = false; agent.choose(it, null) }
    }
    if (pickingAssistModel) {
        ModelSheet(
            current = assistModel ?: ModelChoice("", "", ""),
            title = "Assistant / Power button model",
            onDismiss = { pickingAssistModel = false },
            followDefaultLabel = model.label,
            followingDefault = assistModel == null,
            onFollowDefault = { pickingAssistModel = false; agent.chooseAssistModel(null) },
        ) {
            pickingAssistModel = false
            agent.chooseAssistModel(it)
        }
    }
    val phoneUnavailable = connected == null && shell != LayerShell.State.UNKNOWN && shell != LayerShell.State.READY
    val state = rememberLazyListState()
    val fullScreen by agent.fullScreen.collectAsState()
    Column(modifier.navigationBarsPadding()) {
        DetailBar("Settings", gutter, null, onBack, scrolled = { state.canScrollBackward })
        LazyColumn(
            Modifier.fillMaxSize(), state,
            contentPadding = PaddingValues(start = gutter, end = gutter, bottom = 24.dp),
        ) {
            item("defaults") {
                HelmGroup("Defaults for new chats") {
                    Row(
                        Modifier.fillMaxWidth().clickable { pickingModel = true }.heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Model", style = MaterialTheme.typography.bodyLarge)
                            Text(model.label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Chevron()
                    }
                    Row(
                        Modifier.fillMaxWidth().clickable { pickingAssistModel = true }.heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Assistant / Power button", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                assistModel?.label ?: "Same as default (${model.label.substringBefore(" · ").substringAfter(": ")})",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Chevron()
                    }
                }
            }
            item("tools") {
                HelmGroup("Tools in new chats") {
                    for (g in Tools.Group.entries) if (g != Tools.Group.LINUX || linux != Linux.State.NONE) ToolGroupRow(
                        g = g,
                        enabled = g !in off,
                        linux = linux,
                        phoneUnavailable = phoneUnavailable,
                        shell = shell,
                        horizontalPadding = 16.dp,
                        showAccessAction = false,
                        onPhoneFix = host.startControl,
                        onLinux = host.allowLinux,
                        onAllow = { on -> agent.allow(g, on, null) },
                    )
                }
            }
            item("browser") {
                HelmGroup("Browser") {
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = !clearingBrowser) { confirmClear = true }
                            .heightIn(min = 60.dp)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(if (clearingBrowser) "Clearing browser data…" else "Clear browser data",
                                style = MaterialTheme.typography.bodyLarge)
                            Text("Clear cookies, storage, and signed-in sessions for Helm’s built-in browser",
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            item("shortcuts") {
                HelmGroup("Shortcuts") {
                    Row(
                        Modifier.fillMaxWidth().clickable { host.usePowerButton() }.heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Power button", style = MaterialTheme.typography.bodyLarge)
                            Text("Hold to open Helm", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .toggleable(fullScreen, role = Role.Switch) { agent.setFullScreen(it) }
                            .heightIn(min = 60.dp)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Full screen", style = MaterialTheme.typography.bodyLarge)
                            Text("Hide the Android status bar; swipe down from the top to peek",
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = fullScreen, onCheckedChange = null)
                    }
                }
            }
            item("layer") {
                HelmGroup("Layer") {
                    val problem = phoneUnavailable
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Phone bridge", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                when {
                                    connected != null -> "Connected automatically"
                                    shell == LayerShell.State.HELPER_STOPPED -> "Stopped after restart — start in Layer"
                                    shell == LayerShell.State.NOT_ALLOWED -> "Not allowed in Layer"
                                    shell == LayerShell.State.OLD_LAYER -> "Update Layer to connect"
                                    else -> "Connecting…"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (problem && shell != LayerShell.State.OLD_LAYER) {
                            FilledTonalButton(host.startControl, Modifier.heightIn(min = 48.dp)) { Text("Open Layer") }
                        }
                    }
                    val linuxProblem = linux == Linux.State.NOT_ALLOWED
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Linux container", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                when (linux) {
                                    Linux.State.READY -> "Ready"
                                    Linux.State.SETTING_UP -> "Setting up in Layer…"
                                    Linux.State.NOT_ALLOWED -> "Not allowed in Layer"
                                    Linux.State.NONE -> "Not installed in Layer"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (linuxProblem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (linuxProblem) {
                            FilledTonalButton(host.allowLinux, Modifier.heightIn(min = 48.dp)) { Text("Open Layer") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Notice(text: String, action: String?, modifier: Modifier = Modifier, onClick: () -> Unit) = Row(
    modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
) {
    Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (action != null) FilledTonalButton(onClick, Modifier.heightIn(min = 48.dp)) { Text(action) }
}

// ---- a chat ----

/** In place of a chat that isn't open. */
@Composable
private fun Unread(lost: Boolean, gutter: Dp, modifier: Modifier, onBack: () -> Unit) = Column(modifier) {
    DetailBar("Chat", gutter, if (lost) "No longer available" else "Loading…", onBack)
    if (!lost) return@Column
    Text("This chat can't be read. Its part of Helm's file may be damaged. Your other chats still work.", Modifier.padding(horizontal = gutter), style = MaterialTheme.typography.bodyLarge)
}
