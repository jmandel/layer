package dev.mandel.layer.helm

import android.text.format.DateFormat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.helm.web.PlacedTabCard
import dev.mandel.layer.helm.web.TabCard
import dev.mandel.layer.helm.web.TabCardStatus
import dev.mandel.layer.helm.web.cardHost
import dev.mandel.layer.helm.web.compactTabLabel
import dev.mandel.layer.helm.web.tabCardRows
import dev.mandel.layer.helm.web.tabCardStatus
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ChatPane(
    host: Host, drafts: BoardDrafts, reveal: String?, revealed: () -> Unit, chat: Chat, run: Run?, summary: GroupSummary, selected: DetailDest?,
    screens: List<Run>,
    gutter: Dp, modifier: Modifier, showLive: Boolean, spineLeft: Boolean, spineRight: Boolean, triggerId: String?,
    onBack: () -> Unit, onLeaveChat: () -> Unit, onOpenBoard: () -> Unit, onOpenChat: (String) -> Unit,
    onDetail: (ChatDetail?) -> Unit, onView: (Viewing) -> Unit, onGrow: (Rect) -> Unit,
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
    val calls by agent.calls.allCalls.collectAsState()
    val queuedAgents by agent.queuedAgents.collectAsState()
    // A forked worker has its parent's entries, but not what they started.
    val receipts = remember(calls, summary, queuedAgents, chat.id) {
        if (link != null) emptyMap() else threadReceipts(calls.filter { it.chatId == chat.id }, summary, queuedAgents)
    }
    val tabStore = agent.chats.db.browserTabs
    val tabRevision by tabStore.revision.collectAsState()
    val tabCards by produceState(emptyList<TabCard>(), chat.id, tabRevision) {
        value = withContext(Dispatchers.IO) { runCatching { tabStore.cards(chat.id) }.getOrDefault(emptyList()) }
    }
    val tabRows = remember(path, tabCards) { tabCardRows(path, tabCards) }
    val contextUsage by remember(agent, chat.id) { agent.observeContext(chat.id) }.collectAsState()
    val trialPreviews by agent.trialPreviews.collectAsState()
    val trialPreview = trialPreviews[chat.id]
    var expandedCompactions by rememberSaveable(chat.id) { mutableStateOf(emptyList<String>()) }
    val idle = run == null
    val runs = remember(path, idle) { workRuns(path, live = !idle) }
    val timings by produceState(TurnTimings.EMPTY, chat.id, chat.updatedAt, idle) {
        value = withContext(Dispatchers.IO) {
            runCatching { TurnTimings.from(agent.chats.db.traces(chat.id)) }.getOrDefault(TurnTimings.EMPTY)
        }
    }
    val thinkingFold = remember(path, idle, timings) { foldThinking(path, live = !idle, timings = timings) }
    var openRuns by rememberSaveable(chat.id) { mutableStateOf(emptyList<String>()) }
    // Of steps asked for together, the one being done now. Only it moves.
    val current = if (idle) null else (path.lastOrNull { it.tool?.state == ToolRun.State.RUNNING } ?: path.lastOrNull { it.tool?.state == ToolRun.State.FORMING })?.id
    val context = LocalContext.current
    val openArtifact = LocalOpenArtifact.current
    fun openFile(file: Attached, gallery: Viewing? = null) {
        openChatFile(chat.id, file, onView, openArtifact, gallery)
    }
    val is24Hour = android.text.format.DateFormat.is24HourFormat(context)
    val focus = LocalFocusManager.current
    val selectionClear = remember(chat.id) { SelectionClearController() }
    val clearSelection: () -> Unit = {
        if (selectionClear.clearAll()) focus.clearFocus(force = true)
    }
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
    val scrollScope = rememberCoroutineScope()
    // On its way to the newest line. Until it's there, nothing else scrolls and its own movement isn't the owner's.
    var newestJob by remember(chat.id) { mutableStateOf<Job?>(null) }
    fun stopNewest() {
        newestJob?.cancel()
        newestJob = null
    }
    DisposableEffect(chat.id) { onDispose { stopNewest() } }
    LaunchedEffect(state, spine.visible) {
        if (spine.visible) return@LaunchedEffect
        snapshotFlow { Triple(state.isScrollInProgress, state.canScrollForward, newestJob != null) }.collect { (moving, more, going) ->
            if (going) return@collect
            if (atNewest(more, state.layoutInfo.totalItemsCount)) follow = true else if (moving) follow = false
        }
    }
    /** Has the entry there at the top, taken out of a folded run if it's in one. */
    suspend fun bring(index: Int) {
        stopNewest()
        follow = false
        runs.getOrNull(index)?.key?.takeIf { it !in openRuns }?.let {
            openRuns = openRuns + it
            // While folded it has no height, and the list would pass over it. By the second frame it's been laid out.
            repeat(2) { withFrameNanos {} }
        }
        state.scrollToItem(index)
    }
    LaunchedEffect(reveal) {
        if (reveal != null) {
            val index = path.indexOfFirst { it.id == reveal }
            if (index >= 0) bring(index)
            revealed()
        }
    }
    val jobs by LocalContext.current.jobs.list.collectAsState()
    val linked = remember(jobs,chat.id) {
        jobs.triggers.filter { t ->
            t.chat == chat.id && jobs.plans.any { it.canContinue(t) }
        }.associateBy { it.id }
    }
    var attached by key(triggerId) { rememberSaveable(chat.id) { mutableStateOf(triggerId) } }
    val target = linked[attached]
    LaunchedEffect(attached, linked.keys) {
        val anchor = target?.let { chat.triggerAnchor(it.id) } ?: return@LaunchedEffect
        val index = path.indexOfFirst { it.id == anchor.id }
        if (index >= 0 && path.count { it.routineRunId != null } > 1 && idle) bring(index)
    }
    val approvals = jobs.pending.filter { it.plan.source == chat.id }
    val issues = jobs.issues.filter { it.source == chat.id }
    val end = path.size + approvals.size + issues.size // index of "now"
    val grown = path.lastOrNull()?.let { entry ->
        if (entry.kind == Entry.Kind.THINKING) 0
        else entry.text.length + (entry.tool?.let { t -> t.args.length + t.output.length } ?: 0)
    } ?: 0
    val navigation = LocalNavigation.current
    /** A link and not a toggle: a page that's there already stays. */
    fun openTab(card: TabCard) {
        scrollScope.launch {
            runCatching { agent.openTabCard(card) }.onSuccess {
                val activeChat = navigation.nav.open?.active as? ActiveDest.Chat
                if (activeChat != null && (activeChat.rootId == chat.id || activeChat.detail?.source(activeChat.rootId) == chat.id)) {
                    val currentDetail = activeChat.chain.lastOrNull { it !is ChatDetail.Files }
                    if ((currentDetail as? ChatDetail.Browser)?.sourceChatId != chat.id) onDetail(ChatDetail.Browser(chat.id))
                }
            }.onFailure {
                if (it !is java.util.concurrent.CancellationException)
                    android.widget.Toast.makeText(context, "Couldn’t open page", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    val interrupting = run?.status == "Interrupting"
    LaunchedEffect(chat.id, chat.leaf, end, grown, receipts.values.sumOf { it.size }, tabCards.size, run?.screen, run?.transfer, run?.queued, interrupting, active?.id, active?.draft?.page) {
        if (newestJob != null) return@LaunchedEffect
        if (active != null) {
            if (follow || (active.focusHeading && !spine.visible)) state.scrollToItem(end)
        } else if (follow) state.scrollToItem(end, Int.MAX_VALUE / 2)
    }
    // The keyboard and the messages waiting take room from below, where the newest line is.
    val last by rememberUpdatedState(end)
    LaunchedEffect(state, active) {
        if (active == null) snapshotFlow { state.layoutInfo.viewportSize.height }.collect {
            if (follow && newestJob == null) state.scrollToItem(last, Int.MAX_VALUE / 2)
        }
    }
    val asking by rememberUpdatedState(active != null)
    fun toNewest() {
        stopNewest()
        // A finger on the list outranks this scroll, and cancels it.
        val job = scrollScope.launch {
            do {
                val aim = last
                state.animateScrollToItem(aim, Int.MAX_VALUE / 2)
            } while (aim != last)
            // The last line may have grown on the way, or become a question, which is read from its top.
            state.scrollToItem(last, if (asking) 0 else Int.MAX_VALUE / 2)
            // A tall question leaves some of itself below.
            follow = atNewest(state.canScrollForward, state.layoutInfo.totalItemsCount)
        }
        newestJob = job
        job.invokeOnCompletion { if (newestJob === job) newestJob = null }
    }

    Column(modifier.navigationBarsPadding().imePadding()) {
        BoxWithConstraints(Modifier.weight(1f)) {
            val room = waitingRoom(maxHeight)
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.scrolledLine { state.canScrollBackward }) { SpineHeader(spine, spineIndex, is24Hour, gutter) {
                    if (link == null) ChatHeader(chat, run, gutter, onBack, onLeaveChat, summary, onOpenBoard, onDetail)
                    else CutoutTopBar("@${link.name}", gutter, subtitle = "${memberState?.name ?: "Loading…"} · ${chat.model.label}",
                        leadingIcon = LayerIcons.Back, leadingDescription = "Back", onLeadingClick = onBack,
                        trailing = { WorkerSideMenu(chat.id) })
                } }
                Box(Modifier.weight(1f).spineGestures(spineIndex, state, spine, gutter, spineLeft, spineRight) {
                    stopNewest()
                    follow = false
                }) {
                    CompositionLocalProvider(LocalSelectionClear provides selectionClear) {
                    LazyColumn(
                        Modifier.fillMaxSize(), state,
                        contentPadding = PaddingValues(gutter, 8.dp, gutter, 8.dp),
                    ) {
                            itemsIndexed(path, key = { _, e -> e.id }, contentType = { _, e -> e.kind }) { i, e ->
                                val next = path.getOrNull(i + 1)
                                val versions = chat.versions(e)
                                Column(Modifier.fillMaxWidth().spineAccent(spine, spineIndex, i, accent)) {
                                    linked[e.routineRunId]?.takeIf { idle && it.id != target?.id }?.let { occurrence ->
                                        InlineAction("Reply to trigger · " + formatHumanTime(occurrence.created, is24Hour = is24Hour), Modifier.reading()) {
                                            attached = occurrence.id
                                            changing++
                                        }
                                    }
                                    // A run's first step carries its line. The others keep their place in the list, with nothing in it.
                                    val work = runs[i]
                                    val opened = work != null && work.key in openRuns
                                    if (work != null && i == work.first) WorkSummary(work, opened, Modifier.reading()) {
                                        openRuns = if (opened) openRuns - work.key else openRuns + work.key
                                    }
                                    val openLink: (String) -> Unit = { id -> path.visibleFile(i, id)?.let { openFile(it) } }
                                    if (work == null || opened) CompositionLocalProvider(LocalChatFileOpener provides openLink) {
                                        if (e.kind == Entry.Kind.SAY) CompositionLocalProvider(LocalChartHost provides
                                            ChartHost(agent, chat, e, run != null && e.turn == run.turnId && next == null, openArtifact)) {
                                            SelectableChatContent(e) {
                                                Markdown(e.text, host.copy, Modifier.fillMaxWidth().padding(vertical = 8.dp), measure = ReadingMeasure)
                                            }
                                        } else Box(Modifier.reading()) {
                                            when (e.kind) {
                                                Entry.Kind.SAY -> Unit
                                                Entry.Kind.MESSAGE -> AgentMessageCard(chat.agent, e, host)
                                                Entry.Kind.OWNER -> if (rewriting == e.id) {
                                                    Rewrite(e.text, onCancel = { rewriting = null }) { rewriting = null; follow = true; agent.rewrite(chat.id, e.id, it) }
                                                } else Asked(e, idle && link == null, { file, gallery -> openFile(file, gallery) }, onCopy = host.copy,
                                                    onMenuOpen = clearSelection,
                                                    // The list's own padding does for the first.
                                                    Modifier.padding(top = if (i == 0) 0.dp else if (path[i - 1].kind == Entry.Kind.OWNER) 8.dp else 24.dp)) { rewriting = e.id }
                                                Entry.Kind.THINKING -> if (e.id !in thinkingFold.hiddenThinkingIds) Thought(
                                                    e = e,
                                                    live = run != null && next == null,
                                                    phaseAt = run?.takeIf { next == null && e.turn == run.turnId }?.statusAt,
                                                )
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
                                                    else -> ToolRow(
                                                        agent, e, e.id == current, run?.takeIf { e.id == current }?.statusAt, onView,
                                                        thoughts = thinkingFold.forTool[e.id].orEmpty(),
                                                        drawerHeader = timings.toolDrawerHeader(e.id),
                                                    )
                                                }
                                                Entry.Kind.PROBLEM -> if (e.text == Agent.STOPPED) {
                                                    // The step that was cut off already says so.
                                                    if (path.getOrNull(i - 1)?.tool?.state != ToolRun.State.STOPPED) StepLine(R.drawable.ic_helm_stop, "You stopped it", Tone.PAST)
                                                }
                                                else Text(e.text, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                                            }
                                        }
                                    }
                                    // Outside the fold: what a step started is still there when the step is out of sight.
                                    receipts[e.id]?.forEach { receipt ->
                                        ReceiptRow(receipt, Modifier.reading()) {
                                            if (receipt.callId == null) onOpenBoard() else onDetail(ChatDetail.Call(chat.id, receipt.callId))
                                        }
                                    }
                                    deliveries[e.id]?.let { DeliverableCards(it) { file, gallery -> openFile(file, gallery) } }
                                    tabRows[e.id]?.let { TabCards(agent, it, run) { card -> openTab(card) } }
                                    // Alternatives sit where the branches part: on the owner's message, or at the end of the answer they belong to.
                                    if (link == null && versions.size > 1 && e.kind == Entry.Kind.OWNER) Box(Modifier.reading(), Alignment.CenterEnd) {
                                        Versions(versions, e, idle) { agent.show(chat.id, it) }
                                    }
                                    val ends = next == null || next.kind == Entry.Kind.OWNER
                                    if (ends && e.kind != Entry.Kind.OWNER && (idle || i < lastQuestion)) {
                                        val qIndex = path.subList(0, i + 1).indexOfLast { it.kind == Entry.Kind.OWNER }
                                        val first = path.getOrNull(qIndex + 1) ?: e
                                        val ownerTurns = path.count { it.kind == Entry.Kind.OWNER }
                                        val turnModel = shortModel(e.model.ifEmpty { first.model })
                                        val fallbackCost = if (ownerTurns == 1 && chat.spent > 0L) chat.spent else null
                                        AnswerActions(
                                            e, chat.versions(first), first, chat.model.label, idle, { TurnSlice.from(path, qIndex, i) }, readOnly = link != null, latest = next == null, is24Hour,
                                            Modifier.reading(),
                                            accounting = timings.turnAccounting(path, qIndex, i, turnModel, fallbackCost),
                                            thoughts = thinkingFold.forTurnEnd[e.id].orEmpty(),
                                            onCopy = host.copy,
                                            onMenuOpen = clearSelection,
                                            onRerun = { follow = true; agent.rerun(chat.id, e.id) },
                                            onRerunWith = { picking = Picking(e.id) },
                                            onBranch = { agent.branch(chat.id, e.id)?.let(onOpenChat) },
                                            onShow = { agent.show(chat.id, it) },
                                        )
                                        if (next == null && active != null && showLive) Box(Modifier.reading()) { LeftBehind(host, chat) }
                                    }
                                }
                            }
                            items(approvals, key = { it.token }) { Box(Modifier.reading()) { JobCard(it) } }
                            items(issues,key = { "issue-" + it.id }) { issue ->
                                val alarms = LocalContext.current.jobs
                                InlineAction(issue.reason + " · Dismiss", Modifier.reading()) { alarms.scope.launch { alarms.acknowledge(issue.id) } }
                            }
                            // Keep the whole turn's prose and last screen above the form, without reordering history.
                            if (active != null) item("question-" + active.id) {
                                Box(Modifier.reading()) {
                                    QuestionCard(active) {
                                        focus.clearFocus()
                                        active.draft = active.draft.copy(dismissed = true)
                                        active.undo = true
                                        RunService.clear(context, chat.id)
                                    }
                                }
                            }
                            item("now") {
                                if (run != null) Column(Modifier.reading().padding(vertical = 4.dp)) {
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
                                            MiniatureAction(run.chatId, HandoffHint.shouldSuggest(run.preview, run.screenErrors)) {
                                                onGrow(Rect.Zero)
                                            }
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
                                } else if (showLive && active == null) Box(Modifier.reading()) { LeftBehind(host, chat) }
                            }
                        }
                    }
                    SpineOverlay(spineIndex, state, spine, allowLeft = spineLeft, allowRight = spineRight)
                }
                // By the box they came from, and out of the way of what's being read.
                key(chat.id) {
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
        var usageOpen by remember(chat.id) { mutableStateOf(false) }
        val ring: @Composable () -> Unit = { ContextRing(contextUsage) { usageOpen = true } }
        contextUsage?.takeIf { usageOpen }?.let { usage ->
            ContextDetails(usage, chat, path, { usageOpen = false }) { index ->
                usageOpen = false
                val id = path.getOrNull(index)?.id
                if (id != null && id !in expandedCompactions) expandedCompactions = expandedCompactions + id
                stopNewest()
                follow = false
                scrollScope.launch { state.scrollToItem(index) }
            }
        }
        key(chat.id) {
            ChatDock(agent, chat, idle, summary, selected, screens, gutter,
                newest = { if (active == null && !spine.visible && !follow && newestJob == null && state.canScrollForward) ({ toNewest() }) else null },
                onDetail = onDetail) { follow = true; agent.send(chat.id, it) }
        }
        if (link != null) {
            ChildControls(agent, drafts, chat, memberState, gutter, ring)
        } else if (active?.editing == true && androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp < 900) {
            TextButton({ focus.clearFocus(); changing++ }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Reply another way") }
        } else Composer(
            host, chat.id, if (run != null) "Add something" else if (form != null) "Reply another way" else "Ask for more", Modifier.padding(horizontal = gutter).padding(bottom = 12.dp).reading(),
            contextLevel = contextUsage?.level, contextRing = ring,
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

/** Whether a list is at its end. An empty one hasn't been laid out yet, and isn't anywhere. */
internal fun atNewest(moreBelow: Boolean, items: Int) = !moreBelow && items > 0

/** What it's doing before what it runs on. */
internal fun chatSubtitle(model: String, startedAt: Long?, needsYou: Boolean, now: Long): String {
    if (startedAt == null) return shortModel(model)
    return listOfNotNull(if (needsYou) "Needs you" else "Running", compactElapsed(startedAt, now), shortModel(model).ifEmpty { null }).joinToString(" · ")
}

@Composable
private fun ChatHeader(
    chat: Chat, run: Run?, gutter: Dp, onBack: () -> Unit, onLeaveChat: () -> Unit, summary: GroupSummary, onOpenBoard: () -> Unit,
    onDetail: (ChatDetail?) -> Unit,
) {
    val home = LocalHomeToggle.current
    val now by produceState(System.currentTimeMillis(), run?.startedAt) {
        while (run != null) {
            value = System.currentTimeMillis()
            kotlinx.coroutines.delay(10_000)
        }
    }
    CutoutTopBar(
        chat.title, gutter, chatSubtitle(chat.model.label, run?.startedAt, run?.ownership?.awaitsOwner == true, now).ifEmpty { null },
        // Beside Home there's nowhere to go back to that isn't already there. The system's Back still leaves the chat.
        leadingIcon = if (home != null) LayerIcons.Sidebar else LayerIcons.Back, leadingDescription = home?.description ?: "Back",
        onLeadingClick = home?.toggle ?: onBack,
        leadingBadge = if (home?.attention == true) HelmTheme.signals.attention else null,
        trailing = {
            ChatActions(chat, onDetail, onLeaveChat, onOpenBoard.takeIf { summary.members.isNotEmpty() })
        },
    )
}

/** Choosing a model: for the chat, or to answer [rerun] again with. */
private data class Picking(val rerun: String?)

@Composable
private fun Asked(e: Entry, canEdit: Boolean, openFile: (Attached, Viewing?) -> Unit, onCopy: (String) -> Unit, onMenuOpen: () -> Unit, modifier: Modifier = Modifier, onEdit: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().wrapContentWidth(Alignment.End).fillMaxWidth(.85f).padding(bottom = 4.dp), Arrangement.spacedBy(8.dp), Alignment.End) {
        if (e.files.isNotEmpty()) FileRow(e.files, null, openFile, Alignment.End)
        if (e.text.isNotBlank()) Surface(
            onClick = { onMenuOpen(); menu = true }, Modifier.widthIn(max = 520.dp), shape = BubbleShape, color = MaterialTheme.colorScheme.surfaceContainer,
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
            t, { t = it }, Modifier.widthIn(max = 520.dp).fillMaxWidth(), shape = BubbleShape,
            colors = TextFieldDefaults.colors(
                focusedContainerColor = scheme.surfaceContainer, unfocusedContainerColor = scheme.surfaceContainer,
                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
            ),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            TextButton(onCancel, Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
            FilledTonalButton({ if (t.isNotBlank()) onSend(t.trim()) }, Modifier.heightIn(min = 48.dp)) { Text("Ask") }
        }
    }
}

/** Which of the versions this is, between a step to each side. */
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
    Icon(painterResource(icon), description, Modifier.size(20.dp), tint = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.outlineVariant)
}

/** All that can be done with the [latest] answer. An earlier one has Copy, when it was, and the rest in a menu. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AnswerActions(
    e: Entry, versions: List<Entry>, first: Entry, chatModel: String, idle: Boolean, slice: () -> TurnSlice, readOnly: Boolean, latest: Boolean, is24Hour: Boolean,
    modifier: Modifier,
    accounting: TurnAccounting? = null,
    thoughts: List<AttachedThought> = emptyList(),
    onCopy: (String) -> Unit, onMenuOpen: () -> Unit, onRerun: () -> Unit, onRerunWith: () -> Unit, onBranch: () -> Unit, onShow: (String) -> Unit,
) {
    var showLedger by rememberSaveable(e.id) { mutableStateOf(false) }
    val ink3 = HelmTheme.signals.ink3
    val hasLedger = accounting != null || thoughts.isNotEmpty()
    Column(modifier) {
        androidx.compose.foundation.layout.FlowRow(Modifier.offset(x = (-14).dp)) {
            if (!readOnly && versions.size > 1) Versions(versions, first, idle, onShow = onShow)
            var copyMenu by remember(e.id) { mutableStateOf(false) }
            Box {
                SmallAction(LayerIcons.Copy, "Copy") {
                    onMenuOpen()
                    // Put together on the tap: a turn's steps can be long, and this row is made while the list is moving.
                    val turn = slice()
                    if (turn.answer.isNotBlank() && turn.available.size > 1) copyMenu = true else if (!turn.isEmpty) onCopy(turn.wholeTurn())
                }
                DropdownMenu(copyMenu, { copyMenu = false }) {
                    DropdownMenuItem(text = { Text("Copy answer") }, onClick = { copyMenu = false; onCopy(slice().answer) })
                    DropdownMenuItem(text = { Text("Copy whole turn") }, onClick = { copyMenu = false; onCopy(slice().wholeTurn()) })
                }
            }
            val name = shortModel(e.model.ifEmpty { first.model })
            if (latest && !readOnly) {
                SmallAction(LayerIcons.Refresh, "Answer again", idle, onRerun)
                SmallAction(R.drawable.ic_helm_branch, "Branch into a new chat", onClick = onBranch)
                TextButton(onRerunWith, Modifier.heightIn(min = TouchMin), enabled = idle) {
                    Text(name.ifEmpty { "Another model" }, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    Icon(painterResource(R.drawable.ic_helm_down), "Answer again with another model", Modifier.padding(start = 2.dp).size(16.dp))
                }
                if (hasLedger) {
                    TurnReceiptChip(
                        prefix = null,
                        accounting = accounting,
                        hasThoughts = thoughts.isNotEmpty(),
                        expanded = showLedger,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    ) { showLedger = !showLedger }
                }
            } else {
                if (!readOnly) Box {
                    var more by remember(e.id) { mutableStateOf(false) }
                    SmallAction(LayerIcons.More, "More for this answer") { onMenuOpen(); more = true }
                    DropdownMenu(more, { more = false }) {
                        DropdownMenuItem({ Text("Answer again") }, { more = false; onRerun() }, enabled = idle)
                        DropdownMenuItem({ Text("Answer again with…") }, { more = false; onRerunWith() }, enabled = idle)
                        DropdownMenuItem({ Text("Branch into a new chat") }, { more = false; onBranch() })
                    }
                }
                val other = name.takeIf { it.isNotEmpty() && it != shortModel(chatModel) }
                val prefix = listOfNotNull(formatHumanTime(e.at, is24Hour = is24Hour), other).joinToString(" · ")
                if (hasLedger) {
                    TurnReceiptChip(
                        prefix = prefix,
                        accounting = accounting,
                        hasThoughts = thoughts.isNotEmpty(),
                        expanded = showLedger,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    ) { showLedger = !showLedger }
                } else {
                    Text(prefix, Modifier.align(Alignment.CenterVertically).padding(horizontal = 6.dp),
                        style = MaterialTheme.typography.labelSmall.tabular, color = ink3, maxLines = 1)
                }
            }
        }
        AnimatedVisibility(visible = showLedger && hasLedger) {
            SelectableChatContent(e) {
                TurnLedgerCard(
                    accounting = accounting,
                    thoughts = thoughts,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun TurnReceiptChip(
    prefix: String?,
    accounting: TurnAccounting?,
    hasThoughts: Boolean,
    expanded: Boolean,
    modifier: Modifier = Modifier,
    onToggle: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val ink3 = HelmTheme.signals.ink3
    val timeText = accounting?.footerTimeLabel
    val costText = accounting?.costLabel
    val fallbackText = if (timeText == null && costText == null && hasThoughts) "Reasoning" else null
    val text = buildAnnotatedString {
        if (!prefix.isNullOrEmpty()) {
            withStyle(SpanStyle(color = ink3)) { append(prefix) }
            if (timeText != null || costText != null || fallbackText != null) {
                withStyle(SpanStyle(color = ink3)) { append(" · ") }
            }
        }
        if (timeText != null) {
            withStyle(SpanStyle(color = ink3)) { append(timeText) }
        } else if (fallbackText != null) {
            withStyle(SpanStyle(color = ink3)) { append(fallbackText) }
        }
        if (costText != null) {
            if (timeText != null || fallbackText != null) withStyle(SpanStyle(color = ink3)) { append(" · ") }
            withStyle(SpanStyle(color = scheme.onSurface)) { append(costText) }
        }
    }
    Box(
        modifier.heightIn(min = TouchMin)
            .clip(TileShape)
            .clickable(role = Role.Button, onClickLabel = if (expanded) "Hide turn breakdown" else "Show turn breakdown", onClick = onToggle)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall.tabular, maxLines = 1)
    }
}

@Composable
private fun TurnLedgerCard(
    accounting: TurnAccounting?,
    thoughts: List<AttachedThought>,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val ink3 = HelmTheme.signals.ink3
    var showThinking by remember { mutableStateOf(accounting == null && thoughts.isNotEmpty()) }
    Surface(modifier, shape = TileShape, color = scheme.surfaceContainerLow) {
        Column(Modifier.padding(12.dp)) {
            if (accounting != null) {
                val multiCategory = accounting.categoryCount >= 2
                if (accounting.hasModel) {
                    LedgerRow(
                        label = accounting.modelLabel,
                        value = formatLedgerSeconds(accounting.modelMs),
                        meta = if (!multiCategory) accounting.costLabel else null,
                        metaBright = !multiCategory && accounting.costLabel != null,
                    )
                }
                if (accounting.toolCalls > 0) {
                    LedgerRow(
                        label = "tools",
                        value = formatLedgerSeconds(accounting.toolMs),
                        meta = pluralize(accounting.toolCalls, "call"),
                    )
                }
                if (accounting.showWait) {
                    LedgerRow(
                        label = "wait",
                        value = formatLedgerSeconds(accounting.retryMs),
                        meta = pluralize(accounting.retries, "retry"),
                    )
                }
                if (multiCategory) {
                    LedgerRow(
                        label = "total",
                        value = formatLedgerSeconds(accounting.totalMs),
                        meta = accounting.costLabel,
                        metaBright = accounting.costLabel != null,
                    )
                } else if (!accounting.hasModel && accounting.costLabel != null) {
                    LedgerRow(label = "cost", value = accounting.costLabel!!, meta = null)
                }
                if (accounting.hasTokens) {
                    Spacer(Modifier.height(8.dp))
                    accounting.inputTokens?.let { inp ->
                        LedgerRow(
                            label = "in",
                            value = formatTokenCount(inp),
                            meta = accounting.cacheHitPercent?.let { "$it% cached" },
                        )
                    }
                    accounting.outputTokens?.let { out ->
                        LedgerRow(label = "out", value = formatTokenCount(out), meta = null)
                    }
                }
                accounting.identity?.let { id ->
                    Spacer(Modifier.height(8.dp))
                    Text(id, style = MaterialTheme.typography.labelSmall, color = ink3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (thoughts.isNotEmpty()) {
                if (accounting != null) {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp), thickness = 0.5.dp, color = scheme.outlineVariant)
                }
                val chevronAngle by animateFloatAsState(if (showThinking) 90f else 0f, label = "ledgerThinking")
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 36.dp)
                        .clip(TileShape)
                        .clickable(role = Role.Button, onClickLabel = if (showThinking) "Hide thinking" else "Show thinking") { showThinking = !showThinking },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(painterResource(R.drawable.ic_helm_next), null, Modifier.size(16.dp).rotate(chevronAngle), tint = ink3)
                    Text("Thinking", style = MaterialTheme.typography.labelSmall, color = ink3)
                }
                AnimatedVisibility(visible = showThinking) {
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 200.dp).verticalScroll(rememberScrollState()).padding(top = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        thoughts.forEach { th ->
                            Text(th.text.replace("**", ""), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LedgerRow(label: String, value: String, meta: String?, metaBright: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val ink3 = HelmTheme.signals.ink3
    val style = MaterialTheme.typography.labelSmall.tabular
    Row(Modifier.fillMaxWidth().padding(vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(48.dp), style = style, color = ink3, maxLines = 1)
        Text(value, Modifier.width(72.dp), style = style, color = scheme.onSurface, textAlign = TextAlign.End, maxLines = 1)
        Text(
            meta.orEmpty(),
            Modifier.weight(1f).padding(start = 8.dp),
            style = style, color = if (metaBright) scheme.onSurface else ink3, textAlign = TextAlign.End, maxLines = 1,
        )
    }
}

@Composable
private fun FoldedThoughtsBox(thoughts: List<AttachedThought>, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Surface(modifier, shape = TileShape, color = scheme.surfaceContainerLow) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            thoughts.forEachIndexed { idx, th ->
                Text("Thinking", style = MaterialTheme.typography.labelSmall, color = HelmTheme.signals.ink3)
                Text(th.text.replace("**", ""), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                if (idx < thoughts.lastIndex) Spacer(Modifier.height(2.dp))
            }
        }
    }
}

/** What a run of finished steps came to, in one line. */
@Composable
private fun WorkSummary(run: WorkRun, open: Boolean, modifier: Modifier, toggle: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val (text, tail) = run.label
    Row(
        modifier.heightIn(min = TouchMin).semantics(mergeDescendants = true) { stateDescription = if (open) "Expanded" else "Collapsed" }
            .clickable(role = Role.Button, onClickLabel = if (open) "Hide steps" else "Show steps", onClick = toggle),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(run.headlineIcon?.res ?: LayerIcons.Check), null, Modifier.padding(end = 12.dp).size(18.dp), tint = HelmTheme.signals.ink3)
        Text(text, Modifier.weight(1f, fill = false), style = HelmText.trace.tabular, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (tail.isNotEmpty()) Text(tail, style = HelmText.trace.tabular, color = scheme.onSurfaceVariant, maxLines = 1, softWrap = false)
        Icon(painterResource(R.drawable.ic_helm_next), null, Modifier.padding(start = 4.dp).size(18.dp).rotate(if (open) 90f else 0f), tint = scheme.onSurfaceVariant)
    }
}

/** What a step started, and the way back to it. */
@Composable
private fun ReceiptRow(
    receipt: ThreadReceipt, modifier: Modifier,
    kind: ActivityKind = if (receipt.callId == null) ActivityKind.Board else ActivityKind.Call, onOpen: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(modifier.heightIn(min = TouchMin).clickable(role = Role.Button, onClick = onOpen), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(kind.icon), null, Modifier.padding(end = 12.dp).size(18.dp), tint = HelmTheme.signals.ink3)
        Text(receipt.text, Modifier.weight(1f, fill = false), style = HelmText.trace.tabular, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(painterResource(R.drawable.ic_helm_next), null, Modifier.padding(start = 4.dp).size(18.dp), tint = scheme.onSurfaceVariant)
    }
}

/** Pages Helm put in front of the owner, each with how it stands now. Only one of them ever stands out: the one that waits. */
@Composable
private fun TabCards(agent: Agent, cards: List<PlacedTabCard>, run: Run?, onOpen: (TabCard) -> Unit) {
    val tabs by agent.browser.tabs.collectAsState()
    val scheme = MaterialTheme.colorScheme
    val attention = HelmTheme.signals.attention
    for ((card, full) in cards) key(card.id) {
        val tab = tabs.find { it.id == card.tabId }
        val host = cardHost(tab?.url?.ifBlank { null } ?: card.url)
        val title = tab?.let(::compactTabLabel) ?: card.title.ifBlank { host }
        if (!full) ReceiptRow(ThreadReceipt(if (title == host) host else "$title · $host"), Modifier.reading(), ActivityKind.Browser) { onOpen(card) }
        else {
            val status = tabCardStatus(tab, run)
            val waits = status == TabCardStatus.NeedsYou
            Surface(
                { onOpen(card) }, Modifier.fillMaxWidth().padding(vertical = 8.dp), shape = TileShape, color = scheme.surfaceContainer,
                border = if (waits) BorderStroke(1.5.dp, attention) else null,
            ) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Row {
                        Text(if (card.guest) "$host · Guest" else host, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        status.label?.let {
                            Text(" · $it", style = MaterialTheme.typography.bodySmall, color = if (waits) attention else scheme.onSurfaceVariant, maxLines = 1, softWrap = false)
                        }
                    }
                    if (card.note.isNotBlank()) Text(card.note, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        }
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
        color = colors.surfaceContainerLow,
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (entry.sender.isNotBlank() && entry.sender != "Helm") AgentAvatar(entry.sender)
                if (header.private) Icon(painterResource(LayerIcons.Lock), null, Modifier.size(14.dp), tint = colors.onSurfaceVariant)
                Text(header.label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = colors.onSurface)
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
            moving = live,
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

/** What went wrong, cut a step short, or came back concisely before the user taps to expand. */
internal fun toolNote(t: ToolRun): String? = ToolLogPresentation.present(t).note

/** One tool call: what it's for, and on a tap the code as it's written and its output as it comes. */
@Composable
private fun ToolRow(
    agent: Agent, e: Entry, current: Boolean, phaseAt: Long?, onView: (Viewing) -> Unit,
    thoughts: List<AttachedThought> = emptyList(),
    drawerHeader: String? = null,
) {
    val t = e.tool ?: return
    var open by rememberSaveable(e.id) { mutableStateOf(false) }
    val body = remember(t.args) { Tools.body(t) }
    val line = remember(t.args, t.output, t.state, t.pictures.size) { ToolLogPresentation.present(t) }
    val busy = t.state == ToolRun.State.FORMING || t.state == ToolRun.State.RUNNING
    val elapsed = if (current && busy && phaseAt != null) rememberElapsedLabel(e.id, phaseAt) else null
    Column(Modifier.fillMaxWidth().clickable { open = !open }) {
        StepLine(
            if (t.state == ToolRun.State.STOPPED) R.drawable.ic_helm_stop else line.icon.res,
            line.title,
            when { t.state == ToolRun.State.FAILED -> Tone.FAILED; current || t.state == ToolRun.State.RUNNING -> Tone.NOW; else -> Tone.PAST },
            note = line.note,
            trailing = elapsed,
            moving = current,
        )
        val pad = Modifier.padding(start = 30.dp, bottom = 8.dp)
        if (open) {
            SelectableChatContent(e) {
                Column(pad, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (drawerHeader != null) {
                        Text(
                            drawerHeader,
                            Modifier.fillMaxWidth(),
                            style = MaterialTheme.typography.labelSmall.tabular,
                            color = HelmTheme.signals.ink3,
                            textAlign = TextAlign.End,
                        )
                    }
                    if (thoughts.isNotEmpty()) FoldedThoughtsBox(thoughts, Modifier.fillMaxWidth())
                    CodeBox(body)
                    CodeBox(t.output.take(6_000))
                }
            }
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
    }
}

/** Where it is in the window, even where that's scrolled out of sight. */
internal fun LayoutCoordinates.spot() = Rect(positionInRoot(), size.toSize())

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
        StepWheel()
        Text(
            status,
            Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            style = HelmText.trace,
            color = scheme.onSurface,
        )
        if (elapsed != null) Text(
            elapsed,
            style = MaterialTheme.typography.bodySmall.tabular,
            color = scheme.onSurfaceVariant,
        )
    }
}

/** The 18 dp the icons have, though the mark's own slot is larger. */
@Composable
private fun StepWheel() = Box(Modifier.size(18.dp), Alignment.Center) { PresenceMark(Presence.Running, Modifier.requiredSize(20.dp)) }

@Composable
private fun StepLine(icon: Int, text: String, tone: Tone, note: String? = null, trailing: String? = null, moving: Boolean = false) = Row(
    Modifier.fillMaxWidth().heightIn(min = TouchMin).padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
) {
    val scheme = MaterialTheme.colorScheme
    if (moving) StepWheel() else Icon(
        painterResource(icon), null, Modifier.padding(top = 1.dp).size(18.dp),
        tint = when (tone) { Tone.NOW -> HelmTheme.signals.running; Tone.PAST -> scheme.onSurfaceVariant; Tone.FAILED -> scheme.error },
    )
    Column(Modifier.weight(1f)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text, Modifier.weight(1f), style = HelmText.trace,
                color = if (tone == Tone.NOW) scheme.onSurface else scheme.onSurfaceVariant,
            )
            if (trailing != null) Text(
                trailing, style = MaterialTheme.typography.bodySmall.tabular, color = scheme.onSurfaceVariant,
            )
        }
        if (note != null) Text(
            note, style = MaterialTheme.typography.bodySmall,
            color = if (tone == Tone.FAILED) scheme.error else scheme.onSurfaceVariant, maxLines = if (tone == Tone.FAILED) 3 else 1, overflow = TextOverflow.Ellipsis,
        )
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
    val agent = LocalContext.current.agent
    val picture = rememberPicture(chat)
    Column(Modifier.padding(vertical = 8.dp)) {
        picture?.let {
            LeftBehindPicture(it, chat.lastApp?.let { app ->
                { agent.releaseParkedScreen(chat.id); host.openApp(app) }
            })
        } ?: Spacer(Modifier.height(364.dp))
    }
}

@Composable
private fun rememberPicture(chat: Chat): ImageBitmap? {
    val agent = LocalContext.current.agent
    return produceState<ImageBitmap?>(null, chat.pictureAt) {
        value = withContext(Dispatchers.IO) { agent.chats.picture("left-${chat.pictureAt}", 960) }
    }.value
}
