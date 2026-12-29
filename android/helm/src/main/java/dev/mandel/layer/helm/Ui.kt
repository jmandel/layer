package dev.mandel.layer.helm

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import java.util.Locale
import kotlin.math.roundToInt
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.requiredWidthIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.selection.toggleable
import android.text.format.DateFormat
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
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
import dev.mandel.layer.design.PillSearch
import dev.mandel.layer.design.ScrollAwayScaffold
import dev.mandel.layer.design.SearchShape
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.design.SectionTitle
import dev.mandel.layer.design.screenGutter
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

private data class Grown(val chatId: String, val from: Rect)

@Composable
internal fun HelmUi(
    host: Host, drafts: BoardDrafts, posture: Posture?, workspace: Workspace?, navigate: (Workspace?) -> Unit,
    scheduled: String?, onScheduled: (String?) -> Unit,
) {
    val chatId = workspace?.chatId
    val onChat: (String?) -> Unit = { navigate(it?.let { id -> Workspace(id) }) }
    val agent = LocalContext.current.agent
    val runs by agent.runs.collectAsState()
    val list by agent.list.collectAsState()
    val open by agent.open.collectAsState()
    val lost by agent.lost.collectAsState()
    var grown by remember(chatId) { mutableStateOf<Grown?>(null) }
    val jobs = LocalContext.current.jobs
    val problem by jobs.problem.collectAsState()
    val ctx = LocalContext.current
    LaunchedEffect(problem) {
        problem?.let { android.widget.Toast.makeText(ctx, it, android.widget.Toast.LENGTH_LONG).show(); jobs.problem.value = null }
    }
    var tab by rememberSaveable(stateSaver=androidx.compose.runtime.saveable.Saver<HomeTab,Any>(
        save={it.name},restore={saved->restoredTab(saved.toString())})){mutableStateOf(HomeTab.CHATS)}
    var homeQuery by rememberSaveable { mutableStateOf("") }
    var skillScreen by rememberSaveable { mutableStateOf<String?>(null) }
    var skillPrefillName by rememberSaveable { mutableStateOf("") }
    var skillPrefillBody by rememberSaveable { mutableStateOf("") }
    var returnToChat by rememberSaveable { mutableStateOf<Workspace?>(null) }
    var review by rememberSaveable(chatId) { mutableStateOf<ChatReview?>(null) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var viewing by remember(chatId) { mutableStateOf<Viewing?>(null) }
    val opened by Phone.openedByOwner.collectAsState()

    // Deep link to Scheduled list switches directly to the Scheduled tab.
    LaunchedEffect(scheduled) {
        if (scheduled == "") {
            tab = HomeTab.ROUTINES
            onScheduled(null)
        }
    }

    // Coming back shouldn't bring the keyboard, or a cursor nobody is typing at.
    val focus = LocalFocusManager.current
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { focus.clearFocus() }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val slots = rememberSaveableStateHolder()
        fun selectSkill(next: String?) {
            skillScreen?.let { slots.removeState("skill/${it.ifEmpty { "new" }}") }
            skillScreen = next
            skillPrefillName = ""
            skillPrefillBody = ""
        }
        val chat = chatId?.let { open[it] }
        // A notification can enter a worker directly, before its agent link is loaded.
        val rootId = chat?.agent?.rootId ?: workspace?.rootId
        val current = if (workspace != null && rootId != null) workspace.copy(rootId = rootId) else null
        val summary = rootId?.let { boardState<GroupSummary?>(it, null, agent::observeSwarm).value }
        val group = summary ?: GroupSummary()
        val live = runs[chatId]?.screen != null
        var boardWasVisible by rememberSaveable(rootId) { mutableStateOf(false) }
        // A review temporarily occupies the companion lane, preserving the underlying destination.
        val reviewing = review != null && chat != null
        val pane = current?.resolveCompanion(group.active, live, boardWasVisible)
            ?.takeIf { !reviewing || it is CompanionPane.Artifact }
        val lanes = when {
            current == null -> Lanes.Home
            pane == null && !reviewing -> Lanes.Threads
            else -> Lanes.Companion
        }
        val threads = rememberSplitPosition(Lanes.Threads)
        val companion = rememberSplitPosition(Lanes.Companion)
        val aside = rememberSplitPosition(Lanes.Companion)
        val wall = rememberSplitPosition(Lanes.Home)
        val overlay = reviewing || pane is CompanionPane.SideChat || pane is CompanionPane.Artifact
        val position = when (lanes) {
            Lanes.Threads -> threads
            Lanes.Companion -> if (overlay) aside else companion
            Lanes.Home -> wall
        }
        val sideMounted = !reviewing && current?.sideOpen == true
        val layout = workspaceLayout(posture, lanes, position, overlay)
        val sideManager = if (sideMounted && chat != null) agent.sideChats(chat.id) else null
        val sideScope = key(chatId) { rememberCoroutineScope() }
        var focusSide by rememberSaveable(chatId) { mutableIntStateOf(0) }
        var reveal by remember(chatId) { mutableStateOf<String?>(null) }
        val latest by rememberUpdatedState(current)
        val openSide: (SideAnchor?) -> Unit = { anchor ->
            if (chat != null) sideScope.launch {
                val manager = agent.sideChats(chat.id)
                if (anchor == null) focusSide = 0
                val id = anchor?.let {
                    manager.threads.first { threads -> threads != null }
                    focusSide++
                    manager.quote(it)
                }
                focus.clearFocus()
                review = null
                navigate(latest?.openSide(id))
            }
        }
        val split = layout.split
        val density = LocalDensity.current
        var primaryFocused by remember(chatId) { mutableStateOf(false) }
        val raised = !overlay && layout.tabletop && layout.raiseEditor(WindowInsets.ime.getBottom(density) / density.density, primaryFocused)
        val compact = if (split || reviewing) null else current?.compactDestination(live)
        val boardVisible = if (split) !raised && pane == CompanionPane.Board else compact == Foreground.Board
        val stageVisible = split && !raised && pane is CompanionPane.Screen
        val screen = runs[chatId]?.screen
        val screenUse = remember(screen) { androidx.compose.runtime.mutableLongStateOf(0L) }
        if ((stageVisible || overlay && screenUse.longValue != 0L) && screen != null && runs[chatId]?.transfer == null)
            PreviewLifetime(screen, screenUse)
        val gutter = if (split) 16.dp else screenGutter(layout.primary.width.dp)
        val (spineLeft, spineRight) = layout.primaryScreenEdges(maxWidth.value)
        val back = { navigate(current?.navigateBack(split, live)) }
        BackHandler(current != null, onBack = back)
        fun closeCompanion(collapse: Boolean = false) {
            if (overlay) {
                if (aside.target == 0f) aside.target = BALANCED
                if (reviewing && pane !is CompanionPane.Artifact) review = null
                else navigate(current?.closeCompanion())
                return
            }
            agent.handBack()
            if (collapse) {
                threads.animate = false
                threads.target = 0f
            } else if (threads.target == 0f) {
                threads.animate = false
                threads.target = SIDEBAR
            }
            if (companion.target == 0f) companion.target = BALANCED
            navigate(current?.closeCompanion())
        }
        fun openBoard() {
            focus.clearFocus()
            agent.handBack()
            review = null
            navigate(current?.openBoard(replacingScreen = stageVisible))
        }
        fun toggleBoard() {
            if (split && boardVisible) closeCompanion() else openBoard()
        }
        fun openScreen(id: String) {
            review = null
            navigate(if (current != null && (current.chatId == id || current.rootId == id))
                current.openStage(fromBoard = boardVisible, id = id) else Workspace(id).openStage())
        }

        // Reserve the virtual display before launch, including while Board or Threads is visible.
        val nav = WindowInsets.navigationBars.getBottom(density) / density.density
        val stage = if (lanes == Lanes.Threads || overlay) workspaceLayout(posture, Lanes.Companion, companion).secondary
            else layout.secondary
        val room = stage?.let {
            val bars = if (layout.tabletop) 0f else nav
            val header = if (current == null) 0f else 56f
            Shape.filling((it.width - 32).coerceAtLeast(1f),
                (it.height - bars - header - 16 - CAPTION.value - 48).coerceAtLeast(48f))
        }
        DisposableEffect(agent) { onDispose { agent.stage = null } }
        SideEffect {
            if (!overlay) boardWasVisible = split && pane == CompanionPane.Board
            agent.stage = room
        }

        // Do not dismiss a screen intent before the first run projection has arrived.
        var hadScreen by remember(chatId) { mutableStateOf(false) }
        LaunchedEffect(current, summary, live) {
            if (current == null) return@LaunchedEffect
            val next = if (hadScreen && !live) current.screenEnded() else current
            hadScreen = live
            val resolved = next.reconcile(summary)
            if (resolved != workspace) navigate(resolved)
        }
        LaunchedEffect(chatId, list == null) { agent.load(chatId) }
        LaunchedEffect(chatId) { chatId?.let(agent.watches::ownerOpened) }

        LaunchedEffect(opened, runs) {
            val run = runs.values.firstOrNull { it.screen != null && it.screen == opened } ?: return@LaunchedEffect
            Phone.openedByOwner.value = null
            selectSkill(null)
            settingsOpen = false
            openScreen(run.chatId)
        }
        LaunchedEffect(split, chatId) {
            val preview = grown
            if (split && preview != null && current == null) openScreen(preview.chatId)
            if (split) grown = null
        }

        val deckVisible = lanes == Lanes.Home && split && !raised && (layout.secondary?.width ?: 0f) > 0f
        fun leaveHomeDetail() {
            focus.clearFocus()
            selectSkill(null)
            settingsOpen = false
            returnToChat = null
            onScheduled(null)
        }

        val talk: @Composable (Modifier) -> Unit = { m ->
            val transient = runs[chatId]?.takeIf { chat == null && it.screen != null && it.transfer != null && list?.none { c -> c.id == chatId } == true }
            when {
                transient != null -> OwnershipRow(transient, m.padding(horizontal = gutter))
                chat != null -> slots.SaveableStateProvider("chat/${chat.id}") {
                    ChatPane(host, drafts, reveal, { reveal = null }, chat, runs[chat.id], group, boardVisible, gutter, m, !stageVisible,
                        spineLeft, spineRight,
                        scheduled?.takeIf { it.startsWith("trigger/") }?.substringAfter('/')?.substringBefore('/'),
                        back, { review = null; navigate(null) }, { toggleBoard() }, { onChat(it) },
                        { next ->
                            focus.clearFocus()
                            review = if (review == next) null else next
                        },
                        { viewing = it }) {
                        if (!split) grown = Grown(chat.id, it)
                        openScreen(chat.id)
                    }
                }
                chatId != null -> Unread(chatId in lost, gutter, m, back)
                skillScreen != null -> {
                    val slug = requireNotNull(skillScreen)
                    slots.SaveableStateProvider("skill/${slug.ifEmpty { "new" }}") {
                        // The valid slug "new" can share the creation route's saveable key.
                        key(slug) {
                            SkillDetailScreen(slug, gutter, m, skillPrefillName, skillPrefillBody,
                                copy = host.copy, onSaved = ::selectSkill, onBack = { selectSkill(null) })
                        }
                    }
                }
                !scheduled.isNullOrEmpty() -> slots.SaveableStateProvider("scheduled/$scheduled") {
                    Scheduled(
                        scheduled, gutter, m,
                        navigate = { next ->
                            if (next.isNullOrEmpty()) {
                                slots.removeState("scheduled/$scheduled")
                                val backTo = returnToChat
                                returnToChat = null
                                onScheduled(null)
                                if (backTo != null) navigate(backTo) else tab = HomeTab.ROUTINES
                            } else {
                                if (!next.startsWith("trigger/") || !next.endsWith("/$scheduled")) slots.removeState("scheduled/$scheduled")
                                onScheduled(next)
                            }
                        },
                        openChat = { id -> slots.removeState("scheduled/$scheduled"); returnToChat = null; onChat(id) },
                        onPromoteSkill = { name, body ->
                            skillPrefillName = name
                            skillPrefillBody = body
                            skillScreen = ""
                        },
                    )
                }
                settingsOpen -> slots.SaveableStateProvider("settings") {
                    BackHandler { settingsOpen = false }
                    SettingsScreen(host, gutter, m) { settingsOpen = false }
                }
                else -> slots.SaveableStateProvider("home") {
                    Home(
                        host, list, runs, tab, { tab = it }, gutter, m, live = !deckVisible,
                        query = homeQuery, onQuery = { homeQuery = it },
                        onChat = onChat,
                        onGrow = { id, r -> grown = Grown(id, r) },
                        onOpenJob = { onScheduled(it) },
                        onOpenSkill = { skillScreen = it },
                        onOpenSettings = { settingsOpen = true },
                    )
                }
            }
        }
        // Each destination has a single call site through every posture and lane change.
        Box(Modifier.fillMaxSize().statusBarsPadding().then(if (viewing == null) Modifier else Modifier.clearAndSetSemantics {})) {
            val side = layout.secondary
            // Clip the last few dp of a collapsing lane instead of reflowing fields into zero width.
            val secondary = side?.let {
                val bottom = (layout.primary.y + layout.primary.height - it.height).coerceAtLeast(0f)
                it.modifier().requiredWidthIn(min = 168.dp).consumeWindowInsets(PaddingValues(bottom = bottom.dp))
            }
            if (compact != Foreground.Board) {
                val touch = onPaneTouch(protectSelection = stageVisible) {
                    if (split && !overlay) agent.handBack()
                    if (!overlay && current != null && current.foreground != Foreground.Conversation)
                        navigate(current.copy(foreground = Foreground.Conversation))
                }
                val bounds = if (raised) requireNotNull(secondary) else layout.primary.modifier()
                CompositionLocalProvider(LocalSideChat provides openSide, LocalOpenArtifact provides { target ->
                    focus.clearFocus()
                    navigate(latest?.openArtifact(target))
                }) {
                    talk(bounds.then(touch).onFocusChanged { primaryFocused = it.hasFocus }.focusGroup())
                }
            }
            if (boardVisible && current != null) {
                val root = current.rootId
                val screenId = when {
                    live -> current.chatId
                    runs[root]?.screen != null -> root
                    else -> null
                }
                val mode = if (split) BoardMode.Companion(current.chatId, { closeCompanion() })
                else BoardMode.Standalone(back)
                val touch = onPaneTouch {
                    agent.handBack()
                    if (current.foreground != Foreground.Board) navigate(current.openBoard())
                }
                Box((secondary ?: layout.primary.modifier()).then(touch)) {
                    slots.SaveableStateProvider("board/$root") {
                        BoardPane(host, agent, drafts, root, group, mode, gutter,
                            screen = screenId?.let { id -> { openScreen(id) } },
                            coordinatorScreen = screenId == root && current.chatId != root,
                        ) { id ->
                            navigate(current.selectMember(id))
                        }
                    }
                }
            }
            if (!raised && side != null && secondary != null && side.width > 0f) {
                when (lanes) {
                    Lanes.Threads -> Box(secondary) {
                        slots.SaveableStateProvider("threads") {
                            ThreadList(list.orEmpty(), requireNotNull(chatId), onChat)
                        }
                    }
                    Lanes.Home -> if (deckVisible) HelmDeck(
                        host, jobs, secondary, onChat = { onChat(it) }, openScreen = ::openScreen,
                        onOpenBoard = { navigate(Workspace(it).openBoard()) },
                        onOpenJob = { leaveHomeDetail(); onScheduled(it) },
                        onOpenTab = { leaveHomeDetail(); homeQuery = ""; tab = it },
                        onOpenSettings = { leaveHomeDetail(); settingsOpen = true },
                    )
                    Lanes.Companion -> if (pane is CompanionPane.Screen) {
                        val touch = onPaneTouch {
                            if (current.foreground != Foreground.Screen) navigate(current.copy(foreground = Foreground.Screen))
                        }
                        Column(secondary.then(touch).navigationBarsPadding().imePadding()) {
                            CutoutTopBar("Live screen", gutter, height = 56.dp, trailing = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (group.members.isNotEmpty()) TextButton({ openBoard() }) { Text("Agents") }
                                    LayerIconButton(LayerIcons.Close, "Close screen", { closeCompanion() })
                                }
                            })
                            Box(Modifier.weight(1f).padding(horizontal = gutter, vertical = 8.dp)) {
                                runs[pane.chatId]?.let { StageScreen(it, screenUse) }
                            }
                        }
                    }
                }
            }
            val artifactCovered = viewing != null || pane is CompanionPane.Artifact
            val reviewCompanion = split && pane !is CompanionPane.Artifact
            val reviewBounds = when {
                !split -> Modifier.fillMaxSize()
                reviewCompanion -> requireNotNull(secondary)
                else -> layout.primary.modifier()
            }
            if (review == ChatReview.Workspace && chat != null) {
                val jobList by jobs.list.collectAsState()
                ChatWorkspaceOverlay(
                    agent = agent,
                    chat = chat,
                    plans = jobList.plans,
                    gutter = gutter,
                    covered = artifactCovered,
                    asCompanion = reviewCompanion,
                    modifier = reviewBounds,
                    onView = { viewing = it },
                    onOpenArtifact = { target -> focus.clearFocus(); navigate(latest?.openArtifact(target)) },
                    onOpenJob = { jobId -> returnToChat = current; navigate(null); onScheduled(jobId) },
                    dismiss = { review = null },
                )
            }
            if (review == ChatReview.Details && chat != null) {
                ChatDetails(host, agent, chat, gutter, reviewBounds, reviewCompanion, artifactCovered) { review = null }
            }
            if (sideMounted && sideManager != null && chat != null) {
                SideChatDestination(host, drafts, slots, chat, runs[chat.id]?.routineModel, sideManager, current.sideId, secondary, focusSide,
                    covered = artifactCovered,
                    onSelect = { id, focusEditor ->
                        if (focusEditor) focusSide++ else focusSide = 0
                        navigate(current.openSide(id))
                    },
                    onClose = { focusSide = 0; closeCompanion() },
                    onReveal = { reveal = it; closeCompanion() },
                    onScreen = if (live) ({ openScreen(chat.id) }) else null)
            }
            if (pane is CompanionPane.Artifact) {
                val asCompanion = split && secondary != null
                ArtifactDestination(agent, host, chat, pane.target, gutter,
                    onView = { closeCompanion(); viewing = it },
                    modifier = if (asCompanion) requireNotNull(secondary) else Modifier.fillMaxSize(),
                    onClose = { closeCompanion() })
            }
            if (!raised) WorkspaceDivider(layout, lanes, position) {
                if (lanes == Lanes.Companion) closeCompanion(collapse = true)
            }
        }
        val preview = if (current == null) grown else if (compact == Foreground.Screen)
            Grown(current.chatId, grown?.from ?: Rect.Zero) else null
        if (!split && preview != null) {
            val run = runs[preview.chatId]
            if (run?.screen == null || run.transfer != null) LaunchedEffect(preview) { grown = null }
            else Expanded(run, preview.from) {
                grown = null
                if (current != null) back()
            }
        }
        viewing?.let { v -> Viewer(v) { viewing = null } }
    }
}

// ---- the other half of an open Fold ----

/** Room for the line above a live screen. */
private val CAPTION = 48.dp

/** Observe a deliberate touch without consuming the child's scroll, selection or click. */
@Composable
private fun onPaneTouch(protectSelection: Boolean = false, onTouch: () -> Unit): Modifier {
    val latest by rememberUpdatedState(onTouch)
    return Modifier.pointerInput(protectSelection) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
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

@Composable
private fun Caption(text: String) = Box(Modifier.heightIn(min = CAPTION), contentAlignment = Alignment.Center) {
    Text(text, style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun StageScreen(run: Run, use: androidx.compose.runtime.MutableLongState) = Box(Modifier.fillMaxSize()) {
    val screen = run.screen ?: return@Box
    if (run.transfer != null) {
        OwnershipRow(run, Modifier.align(Alignment.Center))
    } else {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (run.preview == PreviewAvailability.Visible) {
                Caption(if (run.ownership == ScreenOwnership.OwnerPreview) run.ownerStatus else "Live. Touch it to take over.")
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                val fit = if (run.preview == PreviewAvailability.Visible)
                    Modifier.aspectRatio(run.shape.ratio, matchHeightConstraintsFirst = maxWidth / maxHeight > run.shape.ratio)
                else Modifier.fillMaxSize()
                DrivenScreen(screen, run.shape, fit.clip(TileShape), use, run.preview, manageLifetime = false)
            }
            OpenOnPhone(run)
            if (run.preview == PreviewAvailability.Visible) FieldBox(screen, use)
        }
    }
}

@Composable
internal fun OpenOnPhone(run: Run) = OpenOnPhone(run.chatId, HandoffHint.shouldSuggest(run.preview, run.screenErrors))

@Composable
internal fun OpenOnPhone(chatId: String, suggest: Boolean) {
    val agent = LocalContext.current.agent
    val click = { agent.handoffToOwner(chatId) }
    val target = Modifier.heightIn(min = 48.dp)
    if (suggest) {
        FilledTonalButton(click, target) { Text("Open on phone") }
    } else TextButton(click, target) { Text("Open on phone") }
}

@Composable
private fun OwnershipRow(run: Run, modifier: Modifier = Modifier) =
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
    SectionTitle("Try", Modifier.padding(bottom = 4.dp))
    for (i in IDEAS) Box(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable { onPick(i) }, contentAlignment = Alignment.CenterStart) {
        Text(i, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun rememberPicture(chat: Chat): ImageBitmap? {
    val agent = LocalContext.current.agent
    return produceState<ImageBitmap?>(null, chat.pictureAt) {
        value = withContext(Dispatchers.IO) { agent.chats.picture("left-${chat.pictureAt}", 960) }
    }.value
}

// ---- home ----

internal enum class HomeTab(val title: String, val searchHint: String) {
    CHATS("Chats", "Search chats"),
    ROUTINES("Routines", "Search routines"),
    SKILLS("Skills", "Search skills"),
}

internal fun restoredTab(name:String)=if(name=="SCHEDULED")HomeTab.ROUTINES else HomeTab.entries.find{it.name==name}?:HomeTab.CHATS

internal val CHAT_BUCKETS = listOf("Today", "Yesterday", "This week", "Earlier")

internal fun chatBucket(updatedAt: Long, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    val date = Instant.ofEpochMilli(updatedAt).atZone(zone).toLocalDate()
    return when {
        !date.isBefore(today) -> "Today"
        date == today.minusDays(1) -> "Yesterday"
        !date.isBefore(today.minusDays(6)) -> "This week"
        else -> "Earlier"
    }
}

@Composable
private fun Home(
    host: Host, inventory: List<Head>?, runs: Map<String, Run>, tab: HomeTab, onTab: (HomeTab) -> Unit,
    gutter: Dp, modifier: Modifier, live: Boolean, query: String, onQuery: (String) -> Unit,
    onChat: (String) -> Unit, onGrow: (String, Rect) -> Unit, onOpenJob: (String) -> Unit,
    onOpenSkill: (String) -> Unit, onOpenSettings: () -> Unit,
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
    LaunchedEffect(skillRev, skillReload) {
        runCatching {
            withContext(Dispatchers.IO) {
                SkillLibrary(agent.chats.notes(), agent.skills.all(), agent.skills.conflicts())
            }
        }.onSuccess { library = it }.onFailure { skillError = it.message }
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

    var focused by remember { mutableStateOf(false) }
    var chatFilter by rememberSaveable { mutableStateOf(ChatFilter.All) }
    val focus = LocalFocusManager.current
    BackHandler(focused || query.isNotEmpty() || chatFilter != ChatFilter.All || tab != HomeTab.CHATS) {
        if (focused || query.isNotEmpty()) {
            focus.clearFocus()
            onQuery("")
        } else if (chatFilter != ChatFilter.All) {
            chatFilter = ChatFilter.All
        } else {
            onTab(HomeTab.CHATS)
        }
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
    val filteredResults = remember(results, chatFilter, liveStates) {
        if (chatFilter == ChatFilter.All) results
        else results?.filter { liveStates[it.id]?.matches(chatFilter) == true }
    }
    val state = when (tab) {
        HomeTab.CHATS -> if (shownTerm.isEmpty() && chatFilter == ChatFilter.All) chatsState else key(shownTerm, chatFilter) { rememberLazyListState() }
        HomeTab.ROUTINES -> scheduledState
        HomeTab.SKILLS -> skillsState
    }
    var archivedExpanded by rememberSaveable { mutableStateOf(false) }
    val sections = remember(filteredResults, shownTerm, chatFilter) {
        chatSections(filteredResults.orEmpty(), shownTerm.isNotEmpty() || chatFilter != ChatFilter.All)
    }
    val (working, done) = remember(sections, runs.keys, liveStates) {
        sections.recent.partition { it.id in runs || liveStates[it.id]?.running == true }
    }
    val now by produceState(System.currentTimeMillis(), tab) {
        while (true) {
            value = System.currentTimeMillis()
            kotlinx.coroutines.delay(60_000L)
        }
    }
    val is24Hour = DateFormat.is24HourFormat(ctx)
    val zone = ZoneId.systemDefault()
    val watching by agent.watchViews.collectAsState()
    val cues = remember(results, jobList, now, zone, is24Hour, watching) {
        results.orEmpty().associate { it.id to chatStatusCue(it, jobList, now, zone, is24Hour, watching[it.id].orEmpty()) }
    }
    val activeJobs = remember(jobList.plans) { jobList.plans.count { it.active } }
    val skillConflicts = library?.conflicts?.size ?: 0
    val undo by jobs.undo.collectAsState()
    var limit by rememberSaveable(term){ mutableIntStateOf(60) }
    var runsOpen by rememberSaveable(term){mutableStateOf(term.isNotEmpty())}
    val page = remember(term, jobList) { mutableStateOf(emptyList<Record>()) }
    val ownership = runs.mapValues { it.value.ownership }
    val projection by produceState<Dashboard?>(null,tab,jobList,inventory,ownership,alarmAccess,term,limit,watching){
        if(tab==HomeTab.ROUTINES && jobList.loaded && inventory!=null){
            val prior = page.value
            val feed = if (prior.size >= limit) prior else withContext(Dispatchers.IO) {
                prior + jobs.feed(term, limit - prior.size, prior.lastOrNull())
            }
            page.value = feed
                val now = System.currentTimeMillis()
                val result = withContext(Dispatchers.Default) { dashboard(jobList, inventory, ownership, alarmAccess, term, now, feed, watching.values.flatten()) }
                if(scheduledState.isScrollInProgress)androidx.compose.runtime.snapshotFlow{scheduledState.isScrollInProgress}.first{!it}
                value=result
        }
    }

    Column(modifier.navigationBarsPadding().imePadding()) {
        ScrollAwayScaffold(state, Modifier.weight(1f), pinned = focused || query.isNotEmpty(), header = {
            Column(Modifier.fillMaxWidth()) {
                val (measure, cutout) = rememberBarCutout()
                val center = cutout as? CutoutLayout.Center
                val cursor = remember { FocusRequester() }
                var requesting by remember { mutableStateOf(false) }
                Row(
                    measure.fillMaxWidth().heightIn(min = when (cutout) {
                        is CutoutLayout.Center -> maxOf(56.dp, cutout.heightDp.dp)
                        is CutoutLayout.Leading -> cutout.heightDp.dp
                        is CutoutLayout.Trailing -> cutout.heightDp.dp
                        CutoutLayout.None -> 0.dp
                    }).padding(
                        start = gutter + ((cutout as? CutoutLayout.Leading)?.insetDp ?: 0f).dp,
                        end = gutter - 12.dp + ((cutout as? CutoutLayout.Trailing)?.insetDp ?: 0f).dp,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (center == null) {
                        PillSearch(query, onQuery, placeholder = tab.searchHint,
                            modifier = Modifier.weight(1f)
                                .padding(top = if (cutout == CutoutLayout.None) 8.dp else 0.dp, bottom = 8.dp)
                                .onFocusChanged { focused = it.hasFocus })
                    } else {
                        Surface(
                            onClick = { requesting = true },
                            modifier = Modifier.width((center.leftWidthDp.dp - gutter - 4.dp).coerceAtLeast(0.dp)).heightIn(min = 48.dp),
                            shape = PillShape, color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Row(Modifier.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Icon(painterResource(LayerIcons.Search), "Search", Modifier.size(20.dp))
                                Text(query.ifEmpty { tab.searchHint }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Spacer(Modifier.weight(1f))
                    }
                    if(tab==HomeTab.ROUTINES)Box{
                        var menu by remember{mutableStateOf(false)}
                        LayerIconButton(LayerIcons.More,"More routines options",onClick={menu=true})
                        DropdownMenu(menu,{menu=false}){
                            DropdownMenuItem(text={Text("Pause all routines")},onClick={
                                menu=false
                                jobs.scope.launch{runCatching{jobs.pauseAll()}.onFailure(jobs::failed)}
                            })
                        }
                    }
                    if (tab == HomeTab.SKILLS) {
                        LayerIconButton(LayerIcons.Add, "New skill", onClick = { onOpenSkill("") })
                    }
                    LayerIconButton(LayerIcons.Settings, "Settings", onClick = onOpenSettings)
                }
                if (center != null && (requesting || focused || query.isNotEmpty())) {
                    PillSearch(query, onQuery, placeholder = tab.searchHint,
                        modifier = Modifier.padding(horizontal = gutter, vertical = 4.dp)
                            .focusRequester(cursor).onFocusChanged { focused = it.hasFocus })
                    LaunchedEffect(requesting) {
                        if (requesting) {
                            cursor.requestFocus()
                            requesting = false
                        }
                    }
                }
                SegPill(
                    options = HomeTab.entries,
                    selected = tab,
                    onSelect = { next ->
                        if (next != tab) {
                            onQuery("")
                            chatFilter = ChatFilter.All
                            focus.clearFocus()
                            onTab(next)
                        }
                    },
                    label = { t ->
                        when (t) {
                            HomeTab.CHATS -> t.title
                            HomeTab.ROUTINES -> if (activeJobs > 0) "${t.title} ($activeJobs active)" else t.title
                            HomeTab.SKILLS -> if (skillConflicts > 0) "${t.title} ($skillConflicts conflicts)" else t.title
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(start = gutter, end = gutter, bottom = 8.dp),
                    fill = true,
                ) { t, sel ->
                    val text = when (t) {
                        HomeTab.CHATS -> t.title
                        HomeTab.ROUTINES -> if (activeJobs > 0) "${t.title} · $activeJobs" else t.title
                        HomeTab.SKILLS -> if (skillConflicts > 0) "${t.title} · $skillConflicts" else t.title
                    }
                    Text(
                        text,
                        style = MaterialTheme.typography.labelLarge.tabular,
                        color = if (sel) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (tab == HomeTab.CHATS) {
                    ChatFilterBar(
                        selected = chatFilter,
                        counts = filterCounts,
                        onSelect = { chatFilter = it },
                        modifier = Modifier.padding(start = gutter, end = gutter, bottom = 8.dp),
                    )
                }
            }
        }) { top ->
            LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(start = gutter, top = top, end = gutter, bottom = 24.dp)) {
                when (tab) {
                    HomeTab.CHATS -> {
                        if (live) {
                            if (needsUpdate) item("update") { Notice("Helm needs the newer Layer app to work.", null) {} }
                            else if (needsModel) item("model") { Notice("Helm needs a model to think with.", "Open Layer", host.allowModels) }
                            if (connected == null && shell != LayerShell.State.UNKNOWN && shell != LayerShell.State.READY && !(needsUpdate && shell == LayerShell.State.OLD_LAYER)) item("control") {
                                Notice(
                                    when (shell) {
                                        LayerShell.State.HELPER_STOPPED -> "Layer's phone bridge stops when the phone restarts. Start it again in Layer."
                                        LayerShell.State.OLD_LAYER -> "Update Layer so Helm can connect to the phone."
                                        else -> "Helm can answer, but Layer hasn't allowed phone access yet."
                                    },
                                    if (shell == LayerShell.State.OLD_LAYER) null else "Open Layer",
                                    host.startControl,
                                )
                            }
                        }
                        trouble?.let { t -> item("trouble") { Notice(t, "OK", agent::understood) } }
                        fun rows(heads: List<Head>, bucket: String? = null) {
                            items(heads, key = { it.id }) { c ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.weight(1f)) {
                                        val run = runs[c.id]
                                        val indicators = liveStates[c.id]?.indicators.orEmpty()
                                        if (run != null) WorkingRow(c, run, now, live, indicators, { onChat(c.id) }) { onGrow(c.id, it) }
                                        else DoneRow(c, compactTimestamp(c.updatedAt, bucket, now, zone, is24Hour),
                                            chatMetaSegments(c, cues[c.id], now), indicators) { onChat(c.id) }
                                    }
                                    ChatMenu(agent, c)
                                }
                            }
                        }
                        if (sections.pinned.isNotEmpty()) {
                            item("pinned") { SectionHeader("Pinned", sectionSummary(sections.pinned), topPad = 8.dp) }
                            rows(sections.pinned)
                        }
                        if (working.isNotEmpty()) {
                            item("working") { SectionHeader("Working", working.size.toString(), topPad = 8.dp) }
                            rows(working)
                        }
                        if (chatFilter != ChatFilter.All && filteredResults?.isEmpty() == true) item("no-filter-matches") {
                            Column(Modifier.fillMaxWidth().padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(chatFilter.emptyLabel, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                TextButton({ chatFilter = ChatFilter.All }) { Text("Show all") }
                            }
                        } else if (term.isNotEmpty() && shownTerm == term && results?.isEmpty() == true) item("no matches") {
                            Text("No chats found", Modifier.fillMaxWidth().padding(vertical = 24.dp),
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center)
                        }
                        if (live && term.isEmpty() && chatFilter == ChatFilter.All && list?.isEmpty() == true) item("ideas") { Ideas(Modifier.padding(top = 8.dp)) { onChat(agent.send(null, it)) } }
                        if (done.isNotEmpty()) {
                            if (term.isNotEmpty() || chatFilter != ChatFilter.All) {
                                item("matches") { SectionHeader(if (term.isNotEmpty()) "Matches" else chatFilter.label, sectionSummary(done), topPad = 12.dp) }
                                rows(done)
                            } else {
                                val today = LocalDate.now(zone)
                                val grouped = done.groupBy { chatBucket(it.updatedAt, today, zone) }
                                for (bucket in CHAT_BUCKETS) {
                                    val heads = grouped[bucket].orEmpty()
                                    if (heads.isEmpty()) continue
                                    item("bucket-$bucket") { SectionHeader(bucket, sectionSummary(heads), topPad = 16.dp) }
                                    rows(heads, bucket)
                                }
                            }
                        }
                        if (sections.archived.isNotEmpty()) {
                            item("archived") {
                                HorizontalDivider()
                                DisclosureRow("Archived (${sections.archived.size})", archivedExpanded,
                                    onToggle = { archivedExpanded = !archivedExpanded })
                            }
                            if (archivedExpanded) rows(sections.archived)
                        }
                    }
                    HomeTab.ROUTINES -> {
                        routineItems(projection,jobList,term,runsOpen,{runsOpen=!runsOpen},onOpenJob,onChat,{onTab(HomeTab.CHATS)},
                            if((projection?.runs?.sumOf{it.size}?:0)>=limit)({limit+=60})else null)
                    }
                    HomeTab.SKILLS -> {
                        val data = library
                        if (data != null) {
                            skillsListItems(
                                data, query,
                                onSelect = onOpenSkill,
                                onForgetNote = { note -> mutateSkills { agent.forgetNote(note) } },
                                onResolveConflict = { conflict, keep -> mutateSkills { agent.resolveSkill(conflict, keep) } },
                            )
                        }
                    }
                }
            }
        }
        undo?.let{item->
            androidx.compose.material3.Snackbar(action={TextButton({jobs.scope.launch{jobs.restore(item)}}){Text("Undo")}}){Text(item.label)}
        }
        if (tab == HomeTab.CHATS) {
            val model by agent.model.collectAsState()
            val off by agent.off.collectAsState()
            var picking by remember { mutableStateOf(false) }
            if (picking) ModelSheet(model, "Model", { picking = false }) { picking = false; agent.choose(it, null) }
            Composer(
                host, null, "What do you want done?", Modifier.padding(horizontal = gutter).padding(bottom = 12.dp),
                model = model.label, onModel = { picking = true }, off = off, onAllow = { g, on -> agent.allow(g, on, null) },
            ) { d, _ -> onChat(agent.send(null, d.text.trim(), files = d.files)) }
        }
    }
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
            val bg by animateColorAsState(if (sel) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent, tween(100), label = "seg")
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
                        .background(bg)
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
        DetailBar("Settings", gutter, "Helm", onBack)
        LazyColumn(
            Modifier.fillMaxSize(), state,
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            item("sec-defaults") {
                SectionTitle("Defaults for new chats", Modifier.padding(start = gutter, end = gutter, top = 12.dp, bottom = 4.dp))
            }
            item("default-model") {
                Row(
                    Modifier.fillMaxWidth().clickable { pickingModel = true }.heightIn(min = 60.dp).padding(horizontal = gutter, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Model", style = MaterialTheme.typography.bodyLarge)
                        Text(model.label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(painterResource(R.drawable.ic_helm_down), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item("assist-model") {
                Row(
                    Modifier.fillMaxWidth().clickable { pickingAssistModel = true }.heightIn(min = 60.dp).padding(horizontal = gutter, vertical = 8.dp),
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
                    Icon(painterResource(R.drawable.ic_helm_down), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            for (g in Tools.Group.entries) if (g != Tools.Group.LINUX || linux != Linux.State.NONE) {
                item("tool-${g.name}") {
                    ToolRow(
                        g = g,
                        enabled = g !in off,
                        linux = linux,
                        phoneUnavailable = phoneUnavailable,
                        shell = shell,
                        horizontalPadding = gutter,
                        showAccessAction = false,
                        onPhoneFix = host.startControl,
                        onLinux = host.allowLinux,
                        onAllow = { on -> agent.allow(g, on, null) },
                    )
                }
            }
            item("div-shortcuts") {
                HorizontalDivider(Modifier.padding(horizontal = gutter, vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
                SectionTitle("Shortcuts", Modifier.padding(start = gutter, end = gutter, top = 8.dp, bottom = 4.dp))
            }
            item("power-button") {
                Row(
                    Modifier.fillMaxWidth().clickable { host.usePowerButton() }.heightIn(min = 60.dp).padding(horizontal = gutter, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Power button", style = MaterialTheme.typography.bodyLarge)
                        Text("Hold to open Helm", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            item("full-screen") {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .toggleable(fullScreen, role = Role.Switch) { agent.setFullScreen(it) }
                        .heightIn(min = 60.dp)
                        .padding(horizontal = gutter, vertical = 8.dp),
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
            item("div-layer") {
                HorizontalDivider(Modifier.padding(horizontal = gutter, vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    Modifier.fillMaxWidth().padding(start = gutter, end = gutter, top = 8.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(painterResource(LayerIcons.LayerMark), null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                    SectionTitle("Layer")
                }
            }
            item("layer-phone") {
                val problem = phoneUnavailable
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = gutter, vertical = 8.dp),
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
            }
            item("layer-linux") {
                val linuxProblem = linux == Linux.State.NOT_ALLOWED
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = gutter, vertical = 8.dp),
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

@Composable
private fun Notice(text: String, action: String?, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
) {
    Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (action != null) FilledTonalButton(onClick, Modifier.heightIn(min = 48.dp)) { Text(action) }
}

@Composable
private fun WorkingRow(c: Head, run: Run, now: Long, live: Boolean, indicators: List<ChatIndicator>, onClick: () -> Unit, onGrow: (Rect) -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
) {
    if (live && run.screen != null && run.transfer == null) {
        Miniature(run.screen, run.shape, Modifier.width(if (run.preview == PreviewAvailability.Visible) 72.dp else 112.dp), preview = run.preview, onOpen = onGrow)
    }
    Column(Modifier.weight(1f)) {
        val elapsed = if (live && run.transfer == null) compactElapsed(run.startedAt, now) else null
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(c.title, Modifier.weight(1f).alignByBaseline(), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (elapsed != null) {
                Text(
                    elapsed,
                    Modifier.alignByBaseline(),
                    style = MaterialTheme.typography.labelSmall.tabular,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                )
            }
        }
        val status = if (c.archivedAt != null) "Archived · ${run.ownerStatus}" else run.ownerStatus
        if (live) Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        ChatIndicatorsRow(indicators, Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun DoneRow(c: Head, timestamp: String, segments: List<MetaSegment>, indicators: List<ChatIndicator>, onClick: () -> Unit) = Column(
    Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(onClick = onClick).padding(vertical = 9.dp),
    verticalArrangement = Arrangement.Center,
) {
    val mutedMeta = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
    val metaStyle = MaterialTheme.typography.labelSmall.tabular
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(c.title, Modifier.weight(1f).alignByBaseline(), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(timestamp, Modifier.alignByBaseline(), style = metaStyle, color = mutedMeta, maxLines = 1)
    }
    if (c.summary.startsWith("Question · ")) {
        val primary = MaterialTheme.colorScheme.primary
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = primary, fontWeight = FontWeight.Medium)) { append("Question") }
                append(c.summary.removePrefix("Question"))
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    } else {
        Text(c.summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    ChatIndicatorsRow(indicators, Modifier.padding(top = 4.dp))
    if (segments.isNotEmpty()) {
        val measurer = rememberTextMeasurer()
        val primary = MaterialTheme.colorScheme.primary
        BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 2.dp)) {
            val maxPx = constraints.maxWidth
            val fitted = fitMetaSegments(segments) { candidate ->
                val text = candidate.joinToString(" · ") { it.text }
                measurer.measure(text, style = metaStyle, maxLines = 1).size.width <= maxPx
            }
            Text(
                buildAnnotatedString {
                    fitted.forEachIndexed { i, seg ->
                        if (i > 0) withStyle(SpanStyle(color = mutedMeta)) { append(" · ") }
                        val color = when {
                            seg.strong -> primary
                            seg.accent -> primary.copy(alpha = 0.85f)
                            else -> mutedMeta
                        }
                        val weight = if (seg.strong) FontWeight.Medium else null
                        withStyle(SpanStyle(color = color, fontWeight = weight)) { append(seg.text) }
                    }
                },
                style = metaStyle,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

// ---- a chat ----

/** In place of a chat that isn't open. */
@Composable
private fun Unread(lost: Boolean, gutter: Dp, modifier: Modifier, onBack: () -> Unit) = Column(modifier) {
    if (!lost) return@Column
    CutoutTopBar("", gutter, height = 56.dp, leadingIcon = LayerIcons.Back, leadingDescription = "Back", onLeadingClick = onBack)
    Text("This chat can't be read. Its part of Helm's file may be damaged. Your other chats still work.", Modifier.padding(horizontal = gutter), style = MaterialTheme.typography.bodyLarge)
}

@Composable
private fun ChatPane(
    host: Host, drafts: BoardDrafts, reveal: String?, revealed: () -> Unit, chat: Chat, run: Run?, summary: GroupSummary, boardSelected: Boolean,
    gutter: Dp, modifier: Modifier, showLive: Boolean, spineLeft: Boolean, spineRight: Boolean, triggerId: String?,
    onBack: () -> Unit, onLeaveChat: () -> Unit, onOpenBoard: () -> Unit, onOpenChat: (String) -> Unit,
    onOpenReview: (ChatReview) -> Unit, onView: (Viewing) -> Unit, onGrow: (Rect) -> Unit,
) {
    val agent = LocalContext.current.agent
    val link = chat.agent
    val memberState = summary.members.find { it.chatId == chat.id }?.state
    val state = key(chat.id) { rememberLazyListState() }
    var picking by remember { mutableStateOf<Picking?>(null) }
    /** Counts up each time a waiting message is taken into the box. */
    var changing by remember { mutableIntStateOf(0) }
    var rewriting by rememberSaveable(chat.id) { mutableStateOf<String?>(null) }
    val path = chat.path
    val deliveries = remember(path) { deliveryRows(path) }
    val compactions = remember(path) { CompactionSummary.Branch(path) }
    val contextUsage by remember(agent, chat.id) { agent.observeContext(chat.id) }.collectAsState()
    val trialPreviews by agent.trialPreviews.collectAsState()
    val watches by agent.watchViews.collectAsState()
    val notices by agent.watches.notices.collectAsState()
    val trialPreview = trialPreviews[chat.id]
    var expandedCompactions by rememberSaveable(chat.id) { mutableStateOf(emptyList<String>()) }
    val idle = run == null
    // Of steps asked for together, the one being done now. Only it moves.
    val current = if (idle) null else (path.lastOrNull { it.tool?.state == ToolRun.State.RUNNING } ?: path.lastOrNull { it.tool?.state == ToolRun.State.FORMING })?.id
    val context = LocalContext.current
    val openArtifact = LocalOpenArtifact.current
    fun openFile(file: Attached, gallery: Viewing? = null) {
        openChatFile(chat.id, file, onView, openArtifact, gallery)
    }
    val is24Hour = android.text.format.DateFormat.is24HourFormat(context)
    val focus = LocalFocusManager.current
    val pendingEntry = if (idle && link == null) chat.pendingQuestions() else null
    val form = remember(chat.id, pendingEntry) { pendingEntry?.let { QuestionForm(chat.id, it, agent.questionDrafts) } }
    val active = form?.takeUnless { it.draft.dismissed }
    val lastQuestion = path.indexOfLast { it.kind == Entry.Kind.OWNER }

    val zone = ZoneId.systemDefault()
    val spineIndex = remember(path, link != null, zone) { ChatSpine(path, link != null, zone) }
    val spine = rememberSpineState(state)
    val accent = MaterialTheme.colorScheme.primary

    // Stay with the newest line while it grows, unless the owner has scrolled up to read.
    var follow by rememberSaveable(chat.id) { mutableStateOf(true) }
    LaunchedEffect(state) {
        snapshotFlow { state.isScrollInProgress to state.canScrollForward }.collect { (moving, more) ->
            if (spine.visible) return@collect
            if (!more && state.layoutInfo.totalItemsCount > 0) follow = true else if (moving) follow = false
        }
    }
    LaunchedEffect(reveal) {
        if (reveal != null) {
            val index = path.indexOfFirst { it.id == reveal }
            if (index >= 0) {
                follow = false
                state.scrollToItem(index)
            }
            revealed()
        }
    }
    val jobs by LocalContext.current.jobs.list.collectAsState()
    val linked = remember(jobs,chat.id) {
        jobs.triggers.filter { t ->
            t.chat == chat.id && jobs.plans.any { it.canContinue(t) }
        }.associateBy { it.id }
    }
    var attached by rememberSaveable(chat.id, triggerId) { mutableStateOf(triggerId) }
    val target = linked[attached]
    LaunchedEffect(attached, linked.keys) {
        val anchor = target?.let { chat.triggerAnchor(it.id) } ?: return@LaunchedEffect
        val index = path.indexOfFirst { it.id == anchor.id }
        if (index >= 0 && path.count { it.routineRunId != null } > 1 && idle) {
            follow = false
            state.scrollToItem(index)
        }
    }
    val approvals = jobs.pending.filter { it.plan.source == chat.id }
    val issues = jobs.issues.filter { it.source == chat.id }
    val end = path.size + approvals.size + issues.size // index of "now"
    val grown = path.lastOrNull()?.let { entry ->
        if (entry.kind == Entry.Kind.THINKING) 0
        else entry.text.length + (entry.tool?.let { t -> t.args.length + t.output.length } ?: 0)
    } ?: 0
    val interrupting = run?.status == "Interrupting"
    LaunchedEffect(chat.id, chat.leaf, end, grown, run?.screen, run?.transfer, run?.queued, interrupting, active?.id, active?.draft?.page) {
        if (active != null) {
            if (follow || (active.focusHeading && !spine.visible)) state.scrollToItem(end)
        } else if (follow) state.scrollToItem(end, Int.MAX_VALUE / 2)
    }
    // The keyboard and the messages waiting take room from below, where the newest line is.
    val last by rememberUpdatedState(end)
    LaunchedEffect(state, active) {
        if (active == null) snapshotFlow { state.layoutInfo.viewportSize.height }.collect {
            if (follow) state.scrollToItem(last, Int.MAX_VALUE / 2)
        }
    }

    Column(modifier.navigationBarsPadding().imePadding()) {
        BoxWithConstraints(Modifier.weight(1f)) {
            val room = waitingRoom(maxHeight)
            Column(Modifier.fillMaxSize()) {
                SpineHeader(spine, spineIndex, is24Hour, gutter) {
                    if (link == null) ChatHeader(chat, gutter, onBack, onLeaveChat, summary, onOpenBoard, onOpenReview)
                    else CutoutTopBar("@${link.name}", gutter, subtitle = "${memberState?.name ?: "Loading…"} · ${chat.model.label}",
                        leadingIcon = LayerIcons.Back, leadingDescription = "Back", onLeadingClick = onBack,
                        trailing = { WorkerSideMenu(chat.id) })
                }
                Box(Modifier.weight(1f)) {
                    LazyColumn(
                        Modifier.fillMaxSize(), state,
                        contentPadding = PaddingValues(gutter, 8.dp, gutter, 8.dp),
                    ) {
                            itemsIndexed(path, key = { _, e -> e.id }) { i, e ->
                                val next = path.getOrNull(i + 1)
                                val versions = chat.versions(e)
                                Column(Modifier.fillMaxWidth().spineAccent(spine, spineIndex, i, accent)) {
                                    linked[e.routineRunId]?.takeIf { idle && it.id != target?.id }?.let { occurrence ->
                                        InlineAction("Reply to trigger · " + formatHumanTime(occurrence.created, is24Hour = is24Hour)) {
                                            attached = occurrence.id
                                            changing++
                                        }
                                    }
                                    val openLink: (String) -> Unit = { id -> path.visibleFile(i, id)?.let { openFile(it) } }
                                    CompositionLocalProvider(LocalChatFileOpener provides openLink) {
                                        when (e.kind) {
                                            Entry.Kind.MESSAGE -> AgentMessageCard(chat.agent, e, host)
                                            Entry.Kind.OWNER -> if (rewriting == e.id) {
                                                Rewrite(e.text, onCancel = { rewriting = null }) { rewriting = null; follow = true; agent.rewrite(chat.id, e.id, it) }
                                            } else Asked(e, idle && link == null, ::openFile, onCopy = host.copy) { rewriting = e.id }
                                            Entry.Kind.THINKING -> Thought(
                                                e = e,
                                                live = run != null && next == null,
                                                phaseAt = run?.takeIf { next == null && e.turn == run.turnId }?.statusAt,
                                            )
                                            Entry.Kind.SAY -> CompositionLocalProvider(LocalChartHost provides
                                                ChartHost(agent, chat, e, run != null && e.turn == run.turnId && next == null, openArtifact)) {
                                                SelectableChatContent(e) {
                                                    Markdown(e.text, host.copy, Modifier.padding(vertical = 8.dp).widthIn(max = 600.dp))
                                                }
                                            }
                                            Entry.Kind.COMPACTION -> CompactionRow(
                                                e, compactions, i,
                                                open = e.id in expandedCompactions,
                                                fallbackWindowTokens = contextUsage?.tokenLimit,
                                            ) {
                                                expandedCompactions = if (e.id in expandedCompactions) expandedCompactions - e.id else expandedCompactions + e.id
                                            }
                                            Entry.Kind.TOOL -> when (e.tool?.name) {
                                                Questions.NAME -> if (e.id != active?.id) SelectableChatContent(e) { QuestionRow(e) }
                                                Compactor.NAME -> Unit
                                                else -> ToolRow(agent, e, e.id == current, run?.takeIf { e.id == current }?.statusAt, onView)
                                            }
                                            Entry.Kind.PROBLEM -> if (e.text == Agent.STOPPED) {
                                                // The step that was cut off already says so.
                                                if (path.getOrNull(i - 1)?.tool?.state != ToolRun.State.STOPPED) StepLine(R.drawable.ic_helm_stop, "You stopped it", Tone.PAST)
                                            }
                                            else Text(e.text, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                    deliveries[e.id]?.let { DeliverableCards(it) { file, gallery -> openFile(file, gallery) } }
                                    // Alternatives sit where the branches part: on the owner's message, or at the end of the answer they belong to.
                                    if (link == null && versions.size > 1 && e.kind == Entry.Kind.OWNER) Versions(versions, e, idle, Modifier.align(Alignment.End)) { agent.show(chat.id, it) }
                                    val ends = next == null || next.kind == Entry.Kind.OWNER
                                    if (ends && e.kind != Entry.Kind.OWNER && (idle || i < lastQuestion)) {
                                        val question = chat.question(e.id)
                                        val qIndex = if (question == null) -1 else path.indexOf(question)
                                        val first = chat.path.getOrNull(qIndex + 1) ?: e
                                        val slice = TurnSlice.from(path, qIndex, i)
                                        AnswerActions(
                                            e, chat.versions(first), first, idle, slice, readOnly = link != null,
                                            onCopy = host.copy,
                                            onRerun = { follow = true; agent.rerun(chat.id, e.id) },
                                            onRerunWith = { picking = Picking(e.id) },
                                            onBranch = { agent.branch(chat.id, e.id)?.let(onOpenChat) },
                                            onShow = { agent.show(chat.id, it) },
                                        )
                                        if (next == null && active != null && showLive) LeftBehind(host, chat)
                                    }
                                }
                            }
                            items(approvals, key = { it.token }) { JobCard(it) }
                            items(issues,key = { "issue-" + it.id }) { issue ->
                                val alarms = LocalContext.current.jobs
                                InlineAction(issue.reason + " · Dismiss") { alarms.scope.launch { alarms.acknowledge(issue.id) } }
                            }
                            // Keep the whole turn's prose and last screen above the form, without reordering history.
                            if (active != null) item("question-" + active.id) {
                                QuestionCard(active) {
                                    focus.clearFocus()
                                    active.draft = active.draft.copy(dismissed = true)
                                    active.undo = true
                                    RunService.clear(context, chat.id)
                                }
                            }
                            item("now") {
                                if (run != null) Column(Modifier.padding(vertical = 4.dp)) {
                                    val last = path.lastOrNull()
                                    // Say what's going on only when nothing above in the current turn is visibly moving.
                                    val moving = last?.tool?.let { it.name != Compactor.NAME && (it.state == ToolRun.State.FORMING || it.state == ToolRun.State.RUNNING) } == true ||
                                        (last?.kind == Entry.Kind.SAY && run.status == "Answering") ||
                                        (last?.kind == Entry.Kind.THINKING && last.turn == run.turnId && run.status == "Thinking")
                                    if (!moving && !interrupting && run.transfer == null) LivePhaseLine(run.chatId, run.status, run.statusAt)
                                    if (showLive && run.transfer != null) OwnershipRow(run)
                                    else if (showLive && run.screen != null) {
                                        Column(Modifier.padding(top = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                            Miniature(run.screen, run.shape, Modifier.width(168.dp), run.preview, onGrow)
                                            OpenOnPhone(run)
                                        }
                                    }
                                    if (showLive && trialPreview != null) {
                                        HelmCard(Modifier.padding(top = 12.dp)) {
                                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                                Text(
                                                    "Testing · ${trialPreview.name}",
                                                    Modifier.weight(1f),
                                                    style = MaterialTheme.typography.titleSmall,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                TextButton({ agent.stopTrial(chat.id) }) { Text("Stop") }
                                            }
                                            Miniature(trialPreview.screen, trialPreview.shape, Modifier.width(168.dp), trialPreview.preview) {}
                                        }
                                    }
                                    // A gesture under way finishes first, so an interruption can take some seconds. Last, where it's sure to show.
                                    if (interrupting) LivePhaseLine(run.chatId, run.status, run.statusAt)
                                } else if (showLive && active == null) LeftBehind(host, chat)
                            }
                        }
                    SpineOverlay(spineIndex, state, spine, 0.dp, allowLeft = spineLeft, allowRight = spineRight) { follow = false }
                    if (active == null && !spine.visible && !follow && state.canScrollForward) {
                        val scope = androidx.compose.runtime.rememberCoroutineScope()
                        Surface(
                            onClick = { follow = true; scope.launch { state.animateScrollToItem(end, Int.MAX_VALUE / 2) } },
                            Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp).size(48.dp), shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer,
                        ) { Box(contentAlignment = Alignment.Center) { Icon(painterResource(R.drawable.ic_helm_down), "Newest", Modifier.size(24.dp)) } }
                    }
                }
                // By the box they came from, and out of the way of what's being read.
                key(chat.id) {
                    notices[chat.id]?.let { message ->
                        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            TextButton({ agent.watches.dismissNotice(chat.id) }) { Text("Dismiss") }
                        }
                    }
                    if (link == null) Waiting(chat.id, run?.queued.orEmpty(), room, gutter, run?.transfer != null) { a ->
                        // One already being changed goes back first, as far as it's got.
                        agent.putBack(chat.id, undone = false)
                        val taken = agent.takeAsk(chat.id, a.id) != null
                        if (taken) changing++
                        taken
                    }
                }
            }
        }
        val scrollScope = androidx.compose.runtime.rememberCoroutineScope()
        if (form != null) {
            val visible by remember(state, form) {
                androidx.compose.runtime.derivedStateOf {
                    val layout = state.layoutInfo
                    layout.visibleItemsInfo.any {
                        it.key == "question-" + form.id && it.offset + it.size > 0 && it.offset < layout.viewportEndOffset
                    }
                }
            }
            QuestionActions(form, visible, gutter, returnToCard = {
                follow = true
                scrollScope.launch { state.scrollToItem(end) }
            }) {
                if (!form.sending && visible) {
                    val answers = form.draft.answers
                    focus.clearFocus()
                    form.sending = true
                    follow = true
                    scrollScope.launch {
                        try {
                            withContext(Dispatchers.IO) { agent.answerQuestions(chat.id, checkNotNull(chat.leaf), form.id, answers) }
                        } finally { form.sending = false }
                    }
                }
            }
        }
        if (target != null && idle) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = gutter),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Replying to ${formatHumanTime(target.created, is24Hour = is24Hour)}",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge.tabular,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton({ attached = "" }, Modifier.heightIn(min = 48.dp)) { Text("Detach") }
            }
        }
        val ring: @Composable () -> Unit = {
            ContextRing(contextUsage, chat, path) { index ->
                val id = path.getOrNull(index)?.id
                if (id != null && id !in expandedCompactions) expandedCompactions = expandedCompactions + id
                follow = false
                scrollScope.launch { state.scrollToItem(index) }
            }
        }
        if (link == null) key(chat.id) {
            var detail by remember(chat.id) { mutableStateOf<ActivityDetail?>(null) }
            val watch = watches[chat.id].orEmpty()
            val checklist by remember(agent, chat.id, chat.leaf) { agent.observeChecklist(chat) }.collectAsState(null)
            val previews by agent.linuxPreviews.active.collectAsState()
            ChatActivityStripe(watch, summary, gutter, { detail = it }, onOpenBoard, boardSelected, checklist, idle,
                previewPorts = previews.filter { it.chatId == chat.id }.map { it.guestPort },
                onPreviews = { onOpenReview(ChatReview.Workspace) })
            ActivitySheets(detail, agent, watch, checklist, idle, { agent.clearPlan(chat.id) }) { detail = null }
        }
        if (link != null) {
            ChildControls(agent, drafts, chat, memberState, gutter, ring)
        } else if (active?.editing == true && androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp < 900) {
            TextButton({ focus.clearFocus(); changing++ }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Reply another way") }
        } else Composer(
            host, chat.id, if (run != null) "Add something" else if (form != null) "Reply another way" else "Ask for more", Modifier.padding(horizontal = gutter).padding(bottom = 12.dp),
            contextRing = ring,
            ownership = run?.ownership,
            onStop = if (run != null) ({ agent.stop(chat.id) }) else null,
            model = chat.model.label, onModel = { picking = Picking(null) },
            off = chat.off, onAllow = { g, on -> agent.allow(g, on, chat.id) }, focus = changing,
        ) { d, how ->
            follow = true
            if (target != null && idle && d.editing == null) {
                attached = target.id
                val reply = Ask(newId(), d.text.trim(), d.files, how)
                context.jobs.scope.launch {
                    runCatching { context.jobs.continueTrigger(target,reply) }.onFailure {
                        agent.drafts.add(chat.id,reply.text,reply.files,reply.id)
                        context.jobs.failed(it)
                    }
                }
            } else agent.send(chat.id, d.text.trim(), files = d.files, how = how, at = d.editing?.at)
        }
    }
    picking?.let { p ->
        ModelSheet(chat.model, if (p.rerun == null) "Model" else "Answer again with", { picking = null }) { m ->
            picking = null
            if (p.rerun == null) agent.choose(m, chat.id) else { follow = true; agent.rerun(chat.id, p.rerun, m) }
        }
    }
}

@Composable
private fun ChatHeader(
    chat: Chat, gutter: Dp, onBack: () -> Unit, onLeaveChat: () -> Unit, summary: GroupSummary, onOpenBoard: () -> Unit,
    onOpenReview: (ChatReview) -> Unit,
) {
    CutoutTopBar(
        chat.title, gutter, height = 56.dp, leadingIcon = LayerIcons.Back, leadingDescription = "Back", onLeadingClick = onBack,
        trailing = {
            ChatReviewActions(chat, onOpenReview, onLeaveChat, onOpenBoard.takeIf { summary.members.isNotEmpty() })
        },
    )
}

/** Choosing a model: for the chat, or to answer [rerun] again with. */
private data class Picking(val rerun: String?)

@Composable
private fun Asked(e: Entry, canEdit: Boolean, openFile: (Attached, Viewing?) -> Unit, onCopy: (String) -> Unit, onEdit: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(start = 48.dp, top = 12.dp, bottom = 4.dp), Arrangement.spacedBy(8.dp), Alignment.End) {
        if (e.files.isNotEmpty()) FileRow(e.files, null, openFile, Alignment.End)
        if (e.text.isNotBlank()) Surface(
            onClick = { menu = true }, shape = TileShape, color = MaterialTheme.colorScheme.secondaryContainer,
        ) {
            SelectableChatContent(e) {
                Markdown(e.text, onCopy, Modifier.padding(horizontal = 16.dp, vertical = 12.dp), bubble = true)
            }
        }
        DropdownMenu(menu, { menu = false }) {
            if (canEdit) DropdownMenuItem(text = { Text("Edit and ask again") }, onClick = { menu = false; onEdit() })
            DropdownMenuItem(text = { Text("Copy") }, onClick = { menu = false; onCopy(e.text) })
        }
    }
}

@Composable
private fun Rewrite(text: String, onCancel: () -> Unit, onSend: (String) -> Unit) {
    var t by rememberSaveable { mutableStateOf(text) }
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.End) {
        TextField(
            t, { t = it }, Modifier.fillMaxWidth(), shape = TileShape,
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
        Text("${i + 1} of ${all.size}", style = MaterialTheme.typography.labelMedium.tabular, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SmallAction(R.drawable.ic_helm_next, "Later version", enabled && i < all.lastIndex) { onShow(all[i + 1].id) }
    }
}

@Composable
private fun SmallAction(icon: Int, description: String, enabled: Boolean = true, onClick: () -> Unit) = IconButton(onClick, Modifier.size(TouchMin), enabled) {
    Icon(painterResource(icon), description, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.3f))
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AnswerActions(
    e: Entry, versions: List<Entry>, first: Entry, idle: Boolean, slice: TurnSlice, readOnly: Boolean,
    onCopy: (String) -> Unit, onRerun: () -> Unit, onRerunWith: () -> Unit, onBranch: () -> Unit, onShow: (String) -> Unit,
) = androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().offset(x = (-12).dp)) {
    if (!readOnly && versions.size > 1) Versions(versions, first, idle, onShow = onShow)
    var copyMenu by remember(e.id) { mutableStateOf(false) }
    val hasBoth = slice.answer.isNotBlank() && slice.available.size > 1
    Box {
        SmallAction(LayerIcons.Copy, "Copy", enabled = !slice.isEmpty) {
            if (hasBoth) copyMenu = true else onCopy(slice.wholeTurn())
        }
        if (hasBoth) DropdownMenu(copyMenu, { copyMenu = false }) {
            DropdownMenuItem(text = { Text("Copy answer") }, onClick = { copyMenu = false; onCopy(slice.answer) })
            DropdownMenuItem(text = { Text("Copy whole turn") }, onClick = { copyMenu = false; onCopy(slice.wholeTurn()) })
        }
    }
    if (readOnly) return@FlowRow
    SmallAction(LayerIcons.Refresh, "Answer again", idle, onRerun)
    SmallAction(R.drawable.ic_helm_branch, "Branch into a new chat", onClick = onBranch)
    val name = e.model.ifEmpty { first.model }
    TextButton(onRerunWith, Modifier.heightIn(min = TouchMin), enabled = idle) {
        Text(name.ifEmpty { "Another model" }, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        Icon(painterResource(R.drawable.ic_helm_down), "Answer again with another model", Modifier.padding(start = 2.dp).size(16.dp))
    }
}

private val THOUGHT_WHITESPACE = Regex("\\s+")

/** Normalizes a bounded suffix of streaming thought text into a calm single-paragraph preview. */
internal fun liveThoughtPreview(text: String, maxChars: Int = 120): String {
    val clean = text.takeLast(512).replace("**", "").replace(THOUGHT_WHITESPACE, " ").trim()
    if (clean.length <= maxChars) return clean
    val tail = clean.takeLast(maxChars)
    val cut = tail.indexOf(' ')
    val body = if (cut in 1 until tail.length - 8) tail.substring(cut + 1) else tail
    return "…$body"
}

/** The model's thinking: a fixed-height calm 2-line preview while streaming, folded cleanly when done. */
@Composable
private fun AgentMessageCard(agent: AgentLink?, entry: Entry, host: Host) {
    val header = messageHeader(agent, entry.sender, entry.channel)
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = TileShape,
        color = if (header.private) colors.secondaryContainer.copy(alpha = 0.35f) else colors.surfaceContainerLow,
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (header.private) Icon(painterResource(LayerIcons.Lock), null, Modifier.size(14.dp), tint = colors.onSurfaceVariant)
                Text(header.label, style = MaterialTheme.typography.labelMedium, color = colors.primary)
                if (header.private) Text("Private", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
            SelectableChatContent(entry) { Markdown(entry.text, host.copy) }
        }
    }
}

@Composable
private fun Thought(e: Entry, live: Boolean, phaseAt: Long? = null) {
    val id = e.id
    val text = e.text
    if (text.isBlank()) return
    var open by rememberSaveable(id) { mutableStateOf(false) }
    val latest by rememberUpdatedState(text)
    val preview by produceState(initialValue = liveThoughtPreview(text), id, live, open) {
        if (!live || open) {
            value = liveThoughtPreview(latest)
            return@produceState
        }
        while (true) {
            value = liveThoughtPreview(latest)
            kotlinx.coroutines.delay(220)
        }
    }
    val elapsed = if (live && phaseAt != null) rememberElapsedLabel(id, phaseAt) else null
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().clickable { open = !open }) {
        StepLine(
            R.drawable.ic_helm_now,
            if (live) "Thinking" else "Thought about it",
            if (live) Tone.NOW else Tone.PAST,
            trailing = elapsed,
        )
        AnimatedVisibility(
            visible = live && !open,
            enter = EnterTransition.None,
            exit = if (open) ExitTransition.None else fadeOut(tween(140)) + shrinkVertically(tween(200)),
        ) {
            Text(
                text = preview,
                modifier = Modifier.padding(start = 30.dp, bottom = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                minLines = 2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (open) {
            SelectableChatContent(e) {
                Text(
                    text = text.replace("**", ""),
                    modifier = Modifier.padding(start = 30.dp, bottom = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** One tool call: what it's for, the code as it's written, its output as it comes, and all of it on a tap. */
@Composable
private fun ToolRow(agent: Agent, e: Entry, current: Boolean, phaseAt: Long?, onView: (Viewing) -> Unit) {
    val t = e.tool ?: return
    var open by rememberSaveable(e.id) { mutableStateOf(false) }
    val body = remember(t.args) { Tools.body(t) }
    val busy = t.state == ToolRun.State.FORMING || t.state == ToolRun.State.RUNNING
    val elapsed = if (current && busy && phaseAt != null) rememberElapsedLabel(e.id, phaseAt) else null
    val scheme = MaterialTheme.colorScheme
    val icon = if ("ui." in body) R.drawable.ic_helm_app else if ("guide(" in body || "learn(" in body || "note(" in body) R.drawable.ic_helm_guide else R.drawable.ic_helm_shell
    Column(Modifier.fillMaxWidth().clickable { open = !open }) {
        StepLine(
            if (t.state == ToolRun.State.STOPPED) R.drawable.ic_helm_stop else icon,
            remember(t.args) { Tools.title(t) },
            when { t.state == ToolRun.State.FAILED -> Tone.FAILED; current || t.state == ToolRun.State.RUNNING -> Tone.NOW; else -> Tone.PAST },
            note = when {
                t.state == ToolRun.State.FAILED -> t.output.removePrefix("error: ").lineSequence().firstOrNull()?.take(120) ?: "Didn't finish"
                t.state == ToolRun.State.STOPPED -> cutShort(t.output)
                busy || open -> null
                else -> t.output.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.takeIf { !it.startsWith("Your screen") && !it.startsWith("(") }?.take(120)
            },
            quoted = t.state != ToolRun.State.STOPPED,
            trailing = elapsed,
        )
        val pad = Modifier.padding(start = 30.dp, bottom = 8.dp)
        if (open) {
            SelectableChatContent(e) {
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
                LaunchedEffect(id, open) {
                    withContext(Dispatchers.IO) { agent.chats.picture(id, if (open) 960 else 320) }?.let { shown[id] = it }
                }
                shown[id]?.let { b ->
                    Image(
                        b, about(i),
                        Modifier.width(if (open) 260.dp else 96.dp).onGloballyPositioned { spots[id] = it.spot() }.clip(TileShape).clickable(onClickLabel = "Open preview") {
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
internal fun rememberElapsedLabel(key: Any, sinceMs: Long): String? {
    var secs by remember(key, sinceMs) { mutableStateOf(((android.os.SystemClock.elapsedRealtime() - sinceMs) / 1000L).coerceAtLeast(0L)) }
    LaunchedEffect(key, sinceMs) {
        while (true) {
            secs = ((android.os.SystemClock.elapsedRealtime() - sinceMs) / 1000L).coerceAtLeast(0L)
            kotlinx.coroutines.delay(1_000L)
        }
    }
    if (secs < 5L) return null
    val m = secs / 60L
    val s = secs % 60L
    return if (m > 0L) "${m}m ${s.toString().padStart(2, '0')}s" else "${s}s"
}

@Composable
private fun LivePhaseLine(chatId: String, status: String, statusAt: Long) {
    val elapsed = rememberElapsedLabel(chatId, statusAt)
    Row(Modifier.fillMaxWidth().heightIn(min = TouchMin).padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        val scheme = MaterialTheme.colorScheme
        Icon(painterResource(R.drawable.ic_helm_now), null, Modifier.padding(top = 1.dp).size(18.dp), tint = scheme.primary)
        Text(
            status,
            Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = scheme.onSurface,
        )
        if (elapsed != null) Text(
            elapsed,
            style = MaterialTheme.typography.bodySmall.tabular,
            color = scheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StepLine(icon: Int, text: String, tone: Tone, note: String? = null, quoted: Boolean = true, trailing: String? = null) = Row(
    Modifier.fillMaxWidth().heightIn(min = TouchMin).padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
) {
    val scheme = MaterialTheme.colorScheme
    Icon(
        painterResource(icon), null, Modifier.padding(top = 1.dp).size(18.dp),
        tint = when (tone) { Tone.NOW -> scheme.primary; Tone.PAST -> scheme.onSurfaceVariant; Tone.FAILED -> scheme.error },
    )
    Column(Modifier.weight(1f)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = if (tone == Tone.NOW) FontWeight.Medium else null,
                color = if (tone == Tone.NOW) scheme.onSurface else scheme.onSurfaceVariant,
            )
            if (trailing != null) Text(
                trailing, style = MaterialTheme.typography.bodySmall.tabular, color = scheme.onSurfaceVariant,
            )
        }
        if (note != null) Text(
            note, style = MaterialTheme.typography.bodySmall, fontFamily = if (tone == Tone.FAILED || !quoted) null else FontFamily.Monospace,
            color = if (tone == Tone.FAILED) scheme.error else scheme.onSurfaceVariant, maxLines = if (tone == Tone.FAILED) 3 else 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

// ---- models ----

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun ModelSheet(
    current: ModelChoice,
    title: String,
    onDismiss: () -> Unit,
    followDefaultLabel: String? = null,
    followingDefault: Boolean = false,
    onFollowDefault: (() -> Unit)? = null,
    onPick: (ModelChoice) -> Unit,
) {
    val agent = LocalContext.current.agent
    val models by agent.models.collectAsState()
    LaunchedEffect(Unit) { agent.refreshModels() }
    ModalBottomSheet(onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Text(title, Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
        LazyColumn(Modifier.navigationBarsPadding()) {
            if (followDefaultLabel != null && onFollowDefault != null) {
                item("follow-default") {
                    Row(
                        Modifier.fillMaxWidth().selectable(followingDefault) { onFollowDefault() }.heightIn(min = 56.dp).padding(horizontal = 24.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Same as default", style = MaterialTheme.typography.bodyLarge)
                            Text(followDefaultLabel, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (followingDefault) Icon(painterResource(LayerIcons.Check), "In use", Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            items(models.ifEmpty { if (followingDefault) emptyList() else listOf(current) }) { m ->
                val (name, from) = m.label.substringBefore(" · ").substringAfter(": ") to m.label.substringAfter(" · ", "")
                val selected = !followingDefault && m.modelId == current.modelId && m.accountId == current.accountId
                Row(
                    Modifier.fillMaxWidth().selectable(selected) { onPick(m) }.heightIn(min = 56.dp).padding(horizontal = 24.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(name, style = MaterialTheme.typography.bodyLarge)
                        val source = from.ifEmpty { if (m.onPhone) "On this phone" else if (m.modelId == null) "The default set in Layer" else "" }
                        if (source.isNotBlank()) Text(source, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (selected) Icon(painterResource(LayerIcons.Check), "In use", Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

/** How the app looked when Helm was done with it. It's among the owner's recent apps now; a tap goes there. */
@Composable
private fun ColumnScope.LeftBehindPicture(b: ImageBitmap, onClick: (() -> Unit)?) = Image(
    b, "The app as Helm left it",
    Modifier.width(168.dp).aspectRatio(b.width.toFloat() / b.height).clip(TileShape).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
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

private val ContextUsage.title get() = if (routineContext) "Routine context" else "Context"
private val ContextUsage.percent get() = "${(maxOf(tokenRatio ?: 0f, wireRatio) * 100).roundToInt()}%"

@Composable
private fun ContextRing(usage: ContextUsage?, chat: Chat, path: List<Entry>, onView: (Int) -> Unit) = key(chat.id) {
    var details by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val arc = when (usage?.level) {
        ContextLevel.GETTING_FULL -> scheme.primary
        ContextLevel.TIGHT -> if (scheme.surface.luminance() < 0.5f) Color(0xFFFFBF47) else Color(0xFF925500)
        ContextLevel.FULL -> scheme.error
        else -> scheme.onSurfaceVariant.copy(alpha = 0.55f)
    }
    val label = when {
        usage == null -> "Measuring context"
        usage.fill == null -> "${usage.title}, limit unknown. Tap for details"
        else -> {
            val resource = if (usage.limiting == ContextConstraint.WIRE) "request size" else "tokens"
            "${usage.title} ${usage.percent} full, $resource. Tap for details"
        }
    }
    IconButton({ details = true }, Modifier.size(48.dp).semantics { contentDescription = label }, enabled = usage != null) {
        Canvas(Modifier.size(16.dp)) {
            val width = if (usage?.level == ContextLevel.TIGHT) 2.5.dp.toPx() else 2.dp.toPx()
            val radius = (size.minDimension - width) / 2
            drawCircle(scheme.onSurfaceVariant.copy(alpha = 0.18f), radius, style = Stroke(width))
            usage?.fill?.let {
                drawArc(arc, -90f, 360f * it, false, Offset(width / 2, width / 2),
                    Size(radius * 2, radius * 2), style = Stroke(width))
            }
        }
    }
    if (details && usage != null) {
        val index = usage.lastCompactionId?.let { id -> path.indexOfFirst { it.id == id } } ?: -1
        val lastSummary by produceState<CompactionSummary?>(null, path, index) {
            value = if (index < 0) null else withContext(Dispatchers.Default) { CompactionSummary.from(path[index], path, index) }
        }
        ContextSheet(usage, chat, lastSummary, { details = false }, if (index < 0) null else ({ details = false; onView(index) }))
    }
}

internal fun requestSize(bytes: Int) = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${(bytes / 1024f).roundToInt()} KiB"
    bytes % (1024 * 1024) == 0 -> "${bytes / (1024 * 1024)} MiB"
    else -> String.format(Locale.US, "%.2f MiB", bytes / 1048576f)
}

@Composable
private fun ContextLine(name: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium.tabular)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ContextSheet(
    usage: ContextUsage,
    chat: Chat,
    lastCompaction: CompactionSummary?,
    onDismiss: () -> Unit,
    onView: (() -> Unit)?,
) {
    fun count(n: Number) = String.format(Locale.US, "%,d", n)
    val scheme = MaterialTheme.colorScheme
    ModalBottomSheet(onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = scheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
            .padding(horizontal = 24.dp).padding(bottom = 24.dp), Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(usage.title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                if (usage.fill != null) Text(usage.percent, style = MaterialTheme.typography.titleLarge.tabular)
            }
            val active = "~${count(usage.activeTokens)}"
            Text(usage.tokenLimit?.let { "$active of ${count(it)} tokens" } ?: "$active tokens · limit unknown", style = MaterialTheme.typography.bodyLarge.tabular)
            val barRatio = usage.fill ?: usage.tokenRatio
            barRatio?.let { ratio ->
                val fill = ratio.coerceIn(0f, 1f)
                val barColor = scheme.primary
                val trackColor = scheme.surfaceContainerHighest
                Canvas(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(trackColor)) {
                    val w = if (fill > 0f) maxOf(size.width * fill, 3.dp.toPx()).coerceAtMost(size.width) else 0f
                    if (w > 0f) {
                        drawRoundRect(barColor, topLeft = Offset.Zero, size = Size(w, size.height), cornerRadius = CornerRadius(size.height / 2f, size.height / 2f))
                    }
                }
            }
            if (usage.routineContext || usage.wireRatio >= 0.5f || usage.limiting == ContextConstraint.WIRE) {
                val label = if (usage.limiting == ContextConstraint.WIRE) "Request size (limiting)" else "Request size"
                ContextLine(label, "${requestSize(usage.wireBytes)} / ${requestSize(usage.wireLimit)}")
            }
            Text(when {
                usage.routineContext -> "Helm can omit older runs to fit the routine budget."
                usage.smallContext -> "Long tool results are shortened to fit this model."
                else -> "Helm can shorten older context while keeping your chat intact."
            }, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            val changes = buildList {
                val t = usage.trimmedCount
                val c = usage.collapsedCount
                if (t > 0) add(if (t == 1) "1 tool result trimmed" else "$t tool results trimmed")
                if (c > 0) add(if (c == 1) "1 section summarized" else "$c sections summarized")
            }.joinToString(", ")
            val delta = lastCompaction?.deltaLabel()
            if (usage.lastCompactionId != null && (delta != null || changes.isNotEmpty() || onView != null)) {
                Row(
                    Modifier.fillMaxWidth()
                        .then(if (onView != null) Modifier.clickable(onClickLabel = "Jump to last compaction", onClick = onView) else Modifier)
                        .heightIn(min = 48.dp)
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Last compaction", style = MaterialTheme.typography.titleSmall)
                        if (delta != null) Text(delta, style = MaterialTheme.typography.bodyMedium.tabular)
                        if (changes.isNotEmpty()) Text(changes, style = MaterialTheme.typography.bodySmall.tabular, color = scheme.onSurfaceVariant)
                    }
                    if (onView != null) {
                        Text("View", style = MaterialTheme.typography.labelLarge, color = scheme.primary)
                    }
                }
            }
            HorizontalDivider()
            Text("Whole chat", style = MaterialTheme.typography.titleMedium)
            ContextLine("Input", "${count(chat.tokensIn)} tokens")
            ContextLine("Output", "${count(chat.tokensOut)} tokens")
            if (chat.spent > 0) ContextLine("Reported cost", String.format(Locale.US, "$%.2f", chat.spent / 1_000_000.0))
        }
    }
}

/**
 * What to do next, all within reach of a thumb: the message on top, and under
 * it what goes with it (files, tools, the model) and ways to send it. What's in
 * it is the draft of [chat], or Home's. While the chat is busy ([onStop]) and
 * there's something to send, when it'll be read takes the place of tools and model.
 * Each new [focus] puts the cursor in it.
 */
@Composable
fun Composer(
    host: Host, chat: String?, hint: String, modifier: Modifier = Modifier,
    ownership: ScreenOwnership? = null, listenAtOnce: Boolean = false, onStop: (() -> Unit)? = null, model: String? = null, onModel: () -> Unit = {},
    off: Set<Tools.Group> = emptySet(), onAllow: ((Tools.Group, Boolean) -> Unit)? = null, focus: Int = 0,
    contextRing: (@Composable () -> Unit)? = null, onSend: (Draft, How) -> Unit,
) {
    val agent = LocalContext.current.agent
    val drafts = agent.drafts
    val draft = drafts[chat]
    var adding by remember { mutableStateOf(false) }
    var allowing by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val ready = draft.text.isNotBlank() || draft.files.isNotEmpty()
    /** Sent with nothing more said. */
    val usual = draft.editing?.ask?.how ?: DEFAULT_ENQUEUED_HOW
    fun send(how: How? = null) {
        host.voice.stop()
        if (drafts[chat].let { it.text.isBlank() && it.files.isEmpty() }) return
        val d = drafts.take(chat)
        onSend(d, how ?: d.editing?.ask?.how ?: DEFAULT_ENQUEUED_HOW)
    }
    fun listen() {
        val before = drafts[chat].text.trimEnd()
        host.dictate { t, last -> drafts.write(chat, if (before.isEmpty()) t else "$before $t"); if (last && listenAtOnce) send() }
    }
    LaunchedEffect(Unit) { if (listenAtOnce) listen() }
    val cursor = remember { FocusRequester() }
    LaunchedEffect(focus) { if (focus > 0) cursor.requestFocus() }
    // What's put in from elsewhere leaves the cursor after it.
    var typed by rememberSaveable(chat, stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(draft.text, TextRange(draft.text.length))) }
    val value = if (typed.text == draft.text) typed else TextFieldValue(draft.text, TextRange(draft.text.length)).also { typed = it }
    Surface(modifier.fillMaxWidth(), shape = SearchShape, color = scheme.surfaceContainerHigh) {
        Column {
            draft.editing?.let {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Editing", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = scheme.primary)
                    TextButton({
                        host.voice.stop()
                        // With nothing to wait for any more, it's the owner's to send or not.
                        if (chat != null) if (onStop != null) agent.putBack(chat, undone = true) else drafts.cancel(chat)?.let { e -> drafts.add(chat, e.ask.text, e.ask.files) }
                    }, Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                }
            }
            if (draft.files.isNotEmpty()) FileRow(draft.files, { drafts.remove(chat, it) }, null, Alignment.Start, Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp))
            Box(Modifier.fillMaxWidth()) {
                TextField(
                    value = value,
                    onValueChange = { v -> typed = v; if (v.text != draft.text) { host.voice.stop(); drafts.write(chat, v.text) } },
                    modifier = Modifier.fillMaxWidth().padding(end = if (contextRing == null) 0.dp else 48.dp).focusRequester(cursor),
                    placeholder = { Text(if (host.voice.listening) "Listening" else hint) },
                    maxLines = 6,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                    ),
                )
                if (contextRing != null) Box(Modifier.align(Alignment.BottomEnd).padding(bottom = 4.dp)) { contextRing() }
            }
            BoxWithConstraints {
                val narrow = maxWidth < 320.dp
                Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    LayerIconButton(LayerIcons.Add, "Add photos or files", onClick = { adding = true })
                    if (onStop != null && ready) Box(Modifier.weight(1f)) {
                        var choosing by remember { mutableStateOf(false) }
                        Named(usual.queueLabel(ownership is ScreenOwnership.Transfer), "Choose delivery time", lines = 2) { choosing = true }
                        SendMenu(choosing, usual, { choosing = false }) { send(it) }
                    } else {
                        // Coloured while something is off, or error-tinted when Phone is enabled but Layer can't connect.
                        if (onAllow != null) {
                            val connected by Phone.server.collectAsState()
                            val shell by LayerShell.state.collectAsState()
                            val phoneBlocked = Tools.Group.PHONE !in off && connected == null &&
                                shell != LayerShell.State.UNKNOWN && shell != LayerShell.State.READY
                            LayerIconButton(
                                R.drawable.ic_helm_tools,
                                when {
                                    phoneBlocked -> "Tools, phone access unavailable"
                                    off.isEmpty() -> "Tools"
                                    else -> "Tools, ${off.size} off"
                                },
                                onClick = { allowing = true },
                                tint = when {
                                    phoneBlocked -> scheme.error
                                    off.isNotEmpty() -> scheme.primary
                                    else -> scheme.onSurfaceVariant
                                },
                            )
                        }
                        Box(Modifier.weight(1f)) { if (model != null) Named(model.substringBefore(" · ").substringAfter(": "), "Change model", onClick = onModel) }
                    }
                    // Beside a narrow box's Stop and Send, the words matter more: the keyboard has a microphone too.
                    if (!narrow || onStop == null || !ready || host.voice.listening) LayerIconButton(
                        R.drawable.ic_helm_mic, "Speak", onClick = { if (host.voice.listening) host.voice.stop() else listen() },
                        tint = if (host.voice.listening) scheme.primary else scheme.onSurfaceVariant,
                    )
                    if (onStop != null && ownership !is ScreenOwnership.RecoveryRequired) {
                        if (ready) LayerIconButton(R.drawable.ic_helm_stop, "Stop this answer", onClick = onStop)
                        else IconButton(onStop, Modifier.size(TouchMin), colors = IconButtonDefaults.iconButtonColors(containerColor = scheme.primary, contentColor = scheme.onPrimary)) {
                            Icon(painterResource(R.drawable.ic_helm_stop), "Stop this answer", Modifier.size(24.dp))
                        }
                    }
                    if (ready) SendButton(if (onStop != null) usual else null) { send(it) }
                }
            }
        }
    }
    if (allowing && onAllow != null) ToolSheet(off, { allowing = false }, { allowing = false; host.startControl() }, { allowing = false; host.allowLinux() }, onAllow)
    if (adding) AddSheet({ adding = false }) { adding = false; host.pick(chat, it) }
}

/** What's chosen now, in words, and a mark that says there's a choice. */
@Composable
private fun Named(text: String, description: String, lines: Int = 1, onClick: () -> Unit) = TextButton(onClick, Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 8.dp)) {
    Text(text, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge, maxLines = lines, overflow = TextOverflow.Ellipsis)
    Icon(painterResource(R.drawable.ic_helm_down), description, Modifier.padding(start = 4.dp).size(18.dp))
}

/** Sends as [usual], or when held asks when. With no [usual] the chat is idle, so there's nothing to ask. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun SendButton(usual: How?, onSend: (How?) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    val feel = LocalHapticFeedback.current
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier.size(TouchMin).clip(CircleShape).background(scheme.primary).combinedClickable(
            role = Role.Button, onLongClickLabel = if (usual != null) "Choose delivery time" else null,
            onLongClick = if (usual != null) ({ feel.performHapticFeedback(HapticFeedbackType.LongPress); choosing = true }) else null,
        ) { onSend(null) }.semantics {
            if (usual != null) customActions = HOWS.filter { it != usual }.map { h -> CustomAccessibilityAction(h.sending) { onSend(h); true } }
        },
        Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_helm_send), usual?.sending ?: "Send", Modifier.size(24.dp), tint = scheme.onPrimary)
        if (usual != null) SendMenu(choosing, usual, { choosing = false }, onSend)
    }
}

@Composable
private fun SendMenu(open: Boolean, usual: How, onDismiss: () -> Unit, onSend: (How) -> Unit) = DropdownMenu(open, onDismiss, properties = OVER_KEYBOARD) {
    for (h in HOWS) HowItem(h, h.sending, h == usual) { onDismiss(); onSend(h) }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun AddSheet(onDismiss: () -> Unit, onPick: (Pick) -> Unit) = ModalBottomSheet(onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
    Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 24.dp, end = 24.dp, bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        for ((what, icon, name) in listOf(
            Triple(Pick.CAMERA, R.drawable.ic_helm_camera, "Camera"), Triple(Pick.PHOTOS, LayerIcons.Image, "Photos"), Triple(Pick.FILES, R.drawable.ic_helm_file, "Files"),
        )) Surface({ onPick(what) }, Modifier.weight(1f), shape = TileShape, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
            Column(Modifier.padding(vertical = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
                Icon(painterResource(icon), null, Modifier.size(24.dp))
                Text(name, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
        }
    }
}

/** What Helm may use in this chat. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun ToolSheet(
    off: Set<Tools.Group>, onDismiss: () -> Unit, onPhoneFix: () -> Unit, onLinux: () -> Unit,
    onAllow: (Tools.Group, Boolean) -> Unit,
) = androidx.compose.material3.ModalBottomSheet(onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
    Column(Modifier.navigationBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 8.dp)) {
        Text("Tools", Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
        val ctx = LocalContext.current
        val agent = ctx.agent
        val linux by agent.linux.state.collectAsState()
        val connected by Phone.server.collectAsState()
        val shell by LayerShell.state.collectAsState()
        LaunchedEffect(Unit) {
            agent.linux.refresh()
            if (connected == null) Phone.connect(ctx)
        }
        val phoneUnavailable = connected == null && shell != LayerShell.State.UNKNOWN && shell != LayerShell.State.READY
        for (g in Tools.Group.entries) if (g != Tools.Group.LINUX || linux != Linux.State.NONE) {
            ToolRow(
                g = g,
                enabled = g !in off,
                linux = linux,
                phoneUnavailable = phoneUnavailable,
                shell = shell,
                horizontalPadding = 24.dp,
                onPhoneFix = onPhoneFix,
                onLinux = onLinux,
                onAllow = { on -> onAllow(g, on) },
            )
        }
    }
}

/** Shared tool toggle row for both composer ToolSheet and SettingsScreen. */
@Composable
private fun ToolRow(
    g: Tools.Group, enabled: Boolean, linux: Linux.State, phoneUnavailable: Boolean, shell: LayerShell.State,
    horizontalPadding: Dp, showAccessAction: Boolean = true, onPhoneFix: () -> Unit, onLinux: () -> Unit, onAllow: (Boolean) -> Unit,
) {
    val linuxBlocked = g == Tools.Group.LINUX && linux != Linux.State.READY
    val phoneBlocked = g == Tools.Group.PHONE && phoneUnavailable
    Row(
        Modifier.fillMaxWidth()
            .then(
                if (linuxBlocked) Modifier
                else Modifier.toggleable(enabled, role = Role.Switch, onValueChange = onAllow),
            ).heightIn(min = 64.dp).padding(horizontal = horizontalPadding, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(g.label, style = MaterialTheme.typography.bodyLarge)
                if (g.needsLayer) {
                    Icon(
                        painterResource(LayerIcons.LayerMark),
                        contentDescription = "Powered by Layer",
                        modifier = Modifier.size(14.dp),
                        tint = if (phoneBlocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                when {
                    g == Tools.Group.LINUX && linux == Linux.State.SETTING_UP -> "Setting up Linux…"
                    else -> g.about
                },
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (phoneBlocked) {
                Text(
                    when (shell) {
                        LayerShell.State.HELPER_STOPPED -> "Layer's phone bridge stopped after restart."
                        LayerShell.State.OLD_LAYER -> "Update Layer to connect."
                        else -> "Allow phone access in Layer to connect."
                    },
                    modifier = Modifier.padding(top = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                if (showAccessAction && shell != LayerShell.State.OLD_LAYER) InlineAction("Open Layer", onClick = onPhoneFix)
            }
        }
        if (g == Tools.Group.LINUX && linux == Linux.State.NOT_ALLOWED) {
            if (showAccessAction) FilledTonalButton(onLinux, Modifier.heightIn(min = 48.dp)) { Text("Open Layer") }
        } else if (!linuxBlocked) {
            androidx.compose.material3.Switch(enabled, null)
        }
    }
}

/** Files with a message: pictures as themselves, the rest by name. Once sent, there's nothing to remove and the pictures open. */
@Composable
private fun FileRow(files: List<Attached>, onRemove: ((Attached) -> Unit)?, openFile: ((Attached, Viewing?) -> Unit)?, align: Alignment.Horizontal, modifier: Modifier = Modifier) {
    val agent = LocalContext.current.agent
    val shown = remember { mutableStateMapOf<String, ImageBitmap>() }
    val spots = remember { mutableMapOf<String, Rect>() }
    fun gallery(selected: Attached): Viewing? {
        if (selected.pictures == 0) return null
        val shots = files.filter { it.pictures > 0 }.flatMap { file ->
            val at = { spots[file.id] ?: Rect.Zero }
            val original = agent.chats.attachment(file.id)
            if (file.pages == 0) listOf(file to Shot(file.displayTitle, original, preview = shown[file.id], at = at))
            else List(file.pages) { p -> file to Shot("${file.displayTitle}, page ${p + 1}", original, p, shown[file.id].takeIf { p == 0 }, at) }
        }
        val first = shots.indexOfFirst { it.first == selected }
        return if (first >= 0) Viewing(shots.map { it.second }, first) else null
    }
    LazyRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, align)) {
        items(files, key = { it.id }) { a ->
            LaunchedEffect(a.id) {
                if (a.pictures > 0) withContext(Dispatchers.IO) { agent.chats.picture(a.picture(0), 256) }?.let { shown[a.id] = it }
            }
            val picture = shown[a.id]
            Box {
                Surface(Modifier.height(72.dp).then(if (openFile == null) Modifier else Modifier.clickable { openFile(a, gallery(a)) }), shape = TileShape, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                    if (picture != null) Image(
                        picture, a.name,
                        Modifier.size(72.dp).onGloballyPositioned { spots[a.id] = it.spot() },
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

@Composable
private fun DeliverableCards(files: List<Attached>, open: (Attached, Viewing?) -> Unit) {
    val context = LocalContext.current
    val chats = context.agent.chats
    val mimes = remember(files) { mutableStateMapOf<String, String>() }
    val previews = remember(files) { mutableStateMapOf<String, ImageBitmap>() }
    val spots = remember(files) { mutableMapOf<String, Rect>() }

    fun mimeOf(file: Attached): String = mimes[file.id] ?: file.mime

    fun imageGallery(selected: Attached): Viewing? {
        val images = files.filter { isRasterImageMime(mimeOf(it)) }
        val index = images.indexOfFirst { it.id == selected.id }
        if (index < 0) return null
        val shots = images.map { f ->
            Shot(f.displayTitle, chats.attachment(f.id), preview = previews[f.id], at = { spots[f.id] ?: Rect.Zero })
        }
        return Viewing(shots, index)
    }

    Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (file in files) key(file.id) {
            LaunchedEffect(file.id, file.mime) {
                val disk = chats.attachment(file.id)
                val resolved = withContext(Dispatchers.IO) { resolvedMime(file, disk) }
                mimes[file.id] = resolved
                if (isRasterImageMime(resolved) && file.id !in previews) {
                    withContext(Dispatchers.IO) { DisplayPictures.read(disk, 960) }?.let { previews[file.id] = it }
                }
            }
            val mime = mimeOf(file)
            val isImage = isRasterImageMime(mime)
            val badge = fileBadge(file, mime)
            val preview = previews[file.id]
            val resolvedName = ensureExtension(file.name, mime)
            val meta = buildString {
                append(badge)
                append(" · ")
                append(Attached.sizeText(file.size))
                if (!isImage && file.title.isNotBlank() && !resolvedName.equals(file.displayTitle, ignoreCase = true)) {
                    append(" · ")
                    append(resolvedName)
                }
            }
            var menu by remember { mutableStateOf(false) }
            Surface(
                onClick = { open(file, if (isImage) imageGallery(file) else null) },
                modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth(),
                shape = TileShape,
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Column(Modifier.fillMaxWidth()) {
                    if (isImage && preview != null) {
                        Image(
                            bitmap = preview,
                            contentDescription = file.displayTitle,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                                .onGloballyPositioned { spots[file.id] = it.spot() },
                            contentScale = ContentScale.Fit,
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (!isImage || preview == null) {
                            Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.primaryContainer) {
                                Text(badge, Modifier.padding(horizontal = 10.dp, vertical = 12.dp), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        Column(Modifier.weight(1f)) {
                            Text(file.displayTitle, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Box {
                            LayerIconButton(LayerIcons.More, "Actions for ${file.displayTitle}", onClick = { menu = true })
                            DropdownMenu(menu, { menu = false }) {
                                DropdownMenuItem({ Text("Open with…") }, { menu = false; openExternalFile(context, chats, file) })
                                DropdownMenuItem({ Text("Share") }, { menu = false; shareFile(context, chats, file) })
                                DropdownMenuItem({ Text("Save to Downloads") }, { menu = false; saveToDownloads(context, chats, file, mime) })
                            }
                        }
                    }
                }
            }
        }
    }
}
