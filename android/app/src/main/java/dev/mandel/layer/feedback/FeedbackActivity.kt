package dev.mandel.layer.feedback

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mandel.layer.Layer
import dev.mandel.layer.R
import dev.mandel.layer.client.feedback.LayerFeedback
import dev.mandel.layer.ui.BusyLine
import dev.mandel.layer.ui.LayerTheme
import dev.mandel.layer.ui.LayerTopBar
import dev.mandel.layer.ui.PillShape
import dev.mandel.layer.ui.SectionTitle
import dev.mandel.layer.ui.TileShape
import dev.mandel.layer.ui.formatRelativeTime
import dev.mandel.layer.ui.screenGutter
import kotlinx.coroutines.delay

/**
 * Parsed launch metadata passed via [LayerFeedback] intent extras (or defaulted from the current
 * device configuration when opened directly from Layer Home / Quick Settings).
 */
@Immutable
data class FeedbackLaunchContext(
    val appName: String,
    val appPackage: String,
    val appVersion: String,
    val screen: String,
    val folded: Boolean,
    val dark: Boolean,
)

/** Single column below this width (cover screen); compose + inbox side by side at or above it. */
private val FeedbackTwoPaneMin = 600.dp

/** Smallest compose card that still shows two lines of the note plus every control. */
private val ComposeCardMin = 256.dp

/** The same minimum without the attachment strip, plus what each strip row (48 dp + 8 dp gap) adds. */
private val ComposeCardBase = 232.dp
private val StripRowHeight = 56.dp

/** Visible gap above and below the attachment strip. */
private val StripGap = 12.dp

/** How long "Saved. Returning to …" stays visible before going back to the app that was shaken. */
private const val RETURN_DELAY_MS = 900L

/** Anti-flash delay before an inline "Loading…" for millisecond local reads (§2). */
private const val LOADING_REVEAL_MS = 120L

/** How long a still-loading chip stays quiet before it says "Adding…" (§1). */
private const val PENDING_REVEAL_MS = 150L

private val ChipShape = RoundedCornerShape(12.dp)

/**
 * Layer's Shake-to-Feedback / Send feedback screen.
 *
 * Opens dictation-ready (field focused, keyboard up), saves to the encrypted `layer.feedback`
 * collection via [FeedbackStore], and lists recent feedback with replies from the user's agent.
 * When another Layer app opened it, Send returns straight to that app.
 *
 * Exported, so it never reads a mailbox key from its intent: here a key can only be pasted by the
 * user. Keys passed by intent go through the unexported [FeedbackKeySetupActivity].
 */
class FeedbackActivity : ComponentActivity() {
    private val vm: FeedbackViewModel by viewModels()
    private var launchContext by mutableStateOf<FeedbackLaunchContext?>(null)
    private var firstResume = true

    private val changes = object : ContentObserver(Handler(Looper.getMainLooper())) {
        // Local re-read only. A remote drain here would notify this observer again and loop while
        // reports wait for the mailbox key; Layer's own sync already drains feedback.
        override fun onChange(selfChange: Boolean) = vm.refresh(triggerRemote = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Layer.init(this)
        adoptIntent(intent)
        setContent {
            LayerTheme(dark = isSystemInDarkTheme()) {
                FeedbackScreen(
                    vm = vm,
                    ctx = launchContext ?: readLaunchContext(intent, resources),
                    ownPackage = packageName,
                    onBack = ::finish,
                    onReturnToApp = ::finish,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // SINGLE_TOP relaunch (e.g. the Quick Settings tile while already open): adopt the new context.
        setIntent(intent)
        adoptIntent(intent)
    }

    /** Reads context and capture from [intent], then drops its URI list: the loaders have their own. */
    private fun adoptIntent(intent: Intent) {
        val ctx = readLaunchContext(intent, resources)
        launchContext = ctx
        vm.bindCapture(
            appPackage = ctx.appPackage,
            token = intent.getStringExtra(LayerFeedback.EXTRA_CAPTURE_TOKEN),
            withheldExtra = intent.getStringExtra(LayerFeedback.EXTRA_WITHHELD),
            clipUris = FeedbackAttachments.extractClipUris(intent),
        )
        intent.clipData = null
    }

    override fun onResume() {
        super.onResume()
        // Agent replies arrive by sync; re-read whenever any Layer collection changes.
        contentResolver.registerContentObserver(Uri.parse("content://${Layer.AUTHORITY}"), true, changes)
        if (firstResume) firstResume = false else vm.refresh()
    }

    override fun onPause() {
        super.onPause()
        contentResolver.unregisterContentObserver(changes)
    }

    companion object {
        fun readLaunchContext(intent: Intent?, resources: Resources): FeedbackLaunchContext {
            val config = resources.configuration
            val defaultFolded = config.smallestScreenWidthDp < 600
            val defaultDark = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            return FeedbackLaunchContext(
                appName = intent?.getStringExtra(LayerFeedback.EXTRA_APP_NAME).orEmpty().ifBlank { "Layer" },
                appPackage = intent?.getStringExtra(LayerFeedback.EXTRA_APP_PACKAGE).orEmpty(),
                appVersion = intent?.getStringExtra(LayerFeedback.EXTRA_APP_VERSION).orEmpty(),
                screen = intent?.getStringExtra(LayerFeedback.EXTRA_SCREEN).orEmpty(),
                folded = intent?.getBooleanExtra(LayerFeedback.EXTRA_FOLDED, defaultFolded) ?: defaultFolded,
                dark = intent?.getBooleanExtra(LayerFeedback.EXTRA_DARK, defaultDark) ?: defaultDark,
            )
        }

        fun intent(
            context: Context,
            appName: String = "Layer",
            appPackage: String = context.packageName,
            appVersion: String = "",
            screen: String = "",
        ): Intent {
            val config = context.resources.configuration
            return LayerFeedback.buildIntent(
                appName = appName,
                appPackage = appPackage,
                appVersion = appVersion,
                screen = screen,
                folded = config.smallestScreenWidthDp < 600,
                dark = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES,
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Screen
// ---------------------------------------------------------------------------------------------

@Composable
private fun FeedbackScreen(
    vm: FeedbackViewModel,
    ctx: FeedbackLaunchContext,
    ownPackage: String,
    onBack: () -> Unit,
    onReturnToApp: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val snackbar = remember { SnackbarHostState() }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val external = FeedbackUiModel.isExternalLaunch(ctx, ownPackage)
    val contextLabel = remember(ctx) { FeedbackUiModel.contextLabel(ctx) }
    val sendState = vm.sendState

    val nowMs by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(30_000L)
            value = System.currentTimeMillis()
        }
    }

    // Dictation-ready on open: focus the note and raise the keyboard (and its mic) immediately.
    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
        keyboard?.show()
    }

    // Opened from another app: confirm briefly, then return to exactly where the user shook.
    LaunchedEffect(sendState) {
        if (sendState is SendState.Sent) {
            keyboard?.hide()
            delay(RETURN_DELAY_MS)
            onReturnToApp()
        }
    }

    // Undo for the latest deletion. Timing out or swiping it away commits the delete; a newer
    // delete commits the older one first (in the ViewModel), so nothing is ever dropped.
    val undo = vm.undoTarget
    LaunchedEffect(undo?.id) {
        if (undo == null) return@LaunchedEffect
        snackbar.currentSnackbarData?.dismiss()
        val result = snackbar.showSnackbar(
            message = "Feedback deleted",
            actionLabel = "Undo",
            duration = SnackbarDuration.Long,
        )
        when (result) {
            SnackbarResult.ActionPerformed -> vm.undoDelete(undo.id)
            SnackbarResult.Dismissed -> vm.commitDelete(undo.id)
        }
    }

    val notice = vm.notice
    LaunchedEffect(notice) {
        if (notice != null) {
            vm.consumeNotice()
            snackbar.showSnackbar(notice)
        }
    }

    var showLoading by remember { mutableStateOf(false) }
    LaunchedEffect(vm.loaded) {
        showLoading = false
        if (!vm.loaded) {
            delay(LOADING_REVEAL_MS)
            showLoading = true
        }
    }

    // The part being inspected before Send. Survives fold/unfold; closes if a new shake drops it.
    var preview by rememberSaveable { mutableStateOf<AttachmentKind?>(null) }
    val capture = vm.capture
    val openPreview = { kind: AttachmentKind ->
        keyboard?.hide()
        preview = kind
    }
    val closePreview = {
        preview = null
        runCatching { focusRequester.requestFocus() }
        keyboard?.show()
        Unit
    }

    val inbox = InboxUi(
        items = vm.visibleItems,
        loaded = vm.loaded,
        showLoading = showLoading,
        loadFailed = vm.loadFailed,
        layerReady = vm.layerReady,
        inFlightIds = vm.inFlightIds,
        uploadingIds = vm.uploadingIds,
        checking = vm.checking || vm.isSyncing,
        freshness = FeedbackUiModel.freshnessLabel(
            nowMs = nowMs,
            syncedMs = vm.inboxLastSyncedMs,
            checking = vm.checking || vm.isSyncing,
            checkFailed = vm.checkFailed,
        ),
        nowMs = nowMs,
    )
    val inboxActions = InboxActions(
        onDelete = vm::requestDelete,
        onReload = vm::refresh,
        onCheckNow = vm::checkNow,
        onDeliveryAction = { item, action ->
            if (action == DeliveryAction.SETUP_KEY) keyboard?.hide()
            vm.performDeliveryAction(item, action)
        },
        onOpenAttachments = { item ->
            keyboard?.hide()
            vm.openViewer(item)
        },
    )

    // [viewport] is the height above the keyboard; the note shrinks to fit so Send stays visible.
    // Chips can wrap to a row each, so the floor grows with them: Send is never squeezed out.
    val chipCount = FeedbackUiModel.chips(capture).size
    val stripRows = (if (vm.includeContext) chipCount else chipCount.coerceAtMost(1)) +
        (if (capture.withheld != CaptureWithheld.NONE) 1 else 0)
    val composeMin = (ComposeCardBase + StripRowHeight * stripRows).coerceAtLeast(ComposeCardMin)
    val compose: @Composable (Dp) -> Unit = { viewport ->
        ComposeCard(
            draft = vm.draft,
            onDraftChange = vm::updateDraft,
            appName = ctx.appName,
            external = external,
            contextLabel = contextLabel,
            includeContext = vm.includeContext,
            onToggleContext = vm::toggleIncludeContext,
            capture = capture,
            thumbnail = vm.captureBitmap,
            onOpenPart = openPreview,
            onRemovePart = vm::removePart,
            onRestorePart = vm::restorePart,
            sendState = sendState,
            layerReady = vm.layerReady,
            onSend = { vm.send(ctx, ownPackage) },
            focusRequester = focusRequester,
            modifier = Modifier.heightIn(max = (viewport - 16.dp).coerceAtLeast(composeMin)),
        )
    }
    val shake: @Composable () -> Unit = {
        ShakeCard(enabled = vm.shakeEnabled, onChange = vm::setShake)
    }

    // While the screenshot overlay covers the screen, hide what's under it from TalkBack too.
    val covered = preview == AttachmentKind.SHOT
    Surface(
        if (covered) Modifier.fillMaxSize().clearAndSetSemantics {} else Modifier.fillMaxSize(),
        color = scheme.background,
    ) {
        Box(Modifier.fillMaxSize()) {
            BoxWithConstraints(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
            ) {
                val gutter = screenGutter(maxWidth)
                val twoPane = maxWidth >= FeedbackTwoPaneMin

                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    LayerTopBar(
                        title = "Send feedback",
                        subtitle = if (external) "About ${ctx.appName}" else null,
                        gutter = gutter,
                        leadingIcon = R.drawable.pl_door_back,
                        leadingDescription = "Back",
                        onLeadingClick = onBack,
                    )
                    // One indicator for an external send: this hairline plus the status line words (§8).
                    BusyLine(external && sendState == SendState.Sending)

                    if (twoPane) {
                        Row(
                            Modifier
                                .weight(1f)
                                .widthIn(max = 960.dp)
                                .fillMaxWidth()
                                .padding(horizontal = gutter),
                            horizontalArrangement = Arrangement.spacedBy(24.dp),
                        ) {
                            BoxWithConstraints(
                                Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .imePadding(),
                            ) {
                                val viewport = maxHeight
                                Column(
                                    Modifier
                                        .fillMaxHeight()
                                        .verticalScroll(rememberScrollState())
                                        .padding(top = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    compose(viewport)
                                    shake()
                                    Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
                                }
                            }
                            LazyColumn(
                                Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                inboxItems(inbox, inboxActions, fillHeight = true)
                                item(key = "nav-spacer") {
                                    Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
                                }
                            }
                        }
                    } else {
                        BoxWithConstraints(
                            Modifier
                                .weight(1f)
                                .widthIn(max = 560.dp + gutter * 2)
                                .fillMaxWidth()
                                .imePadding(),
                        ) {
                            val viewport = maxHeight
                            LazyColumn(
                                Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(start = gutter, end = gutter, top = 8.dp, bottom = 24.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                item(key = "compose") { compose(viewport) }
                                item(key = "shake") { shake() }
                                inboxItems(inbox, inboxActions, fillHeight = false)
                                item(key = "nav-spacer") {
                                    Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
                                }
                            }
                        }
                    }
                }
            }
            // safeDrawing bottom includes the IME, so Undo appears right above the keyboard (§4).
            SnackbarHost(
                snackbar,
                Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)),
            )
        }
    }

    preview?.let { kind ->
        AttachmentPreview(
            kind = kind,
            capture = capture,
            bitmap = vm.captureBitmap,
            onToggle = {
                if (kind in capture.removed) vm.restorePart(kind) else vm.removePart(kind)
                closePreview()
            },
            onClose = closePreview,
        )
    }
    vm.viewer?.let { open ->
        ReportViewerSheet(open, onRemove = { vm.removeAttachments(open.item) }, onClose = vm::closeViewer)
    }
    if (vm.keySheetOpen) {
        MailboxKeySheet(
            save = vm.keySave,
            onEdit = vm::clearKeyError,
            onTrust = vm::saveMailboxKey,
            onClose = vm::closeKeySheet,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Compose card
// ---------------------------------------------------------------------------------------------

@Composable
private fun ComposeCard(
    draft: String,
    onDraftChange: (String) -> Unit,
    appName: String,
    external: Boolean,
    contextLabel: String,
    includeContext: Boolean,
    onToggleContext: (Boolean) -> Unit,
    capture: CaptureUi,
    thumbnail: ImageBitmap?,
    onOpenPart: (AttachmentKind) -> Unit,
    onRemovePart: (AttachmentKind) -> Unit,
    onRestorePart: (AttachmentKind) -> Unit,
    sendState: SendState,
    layerReady: Boolean?,
    onSend: () -> Unit,
    focusRequester: FocusRequester,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val locked = sendState is SendState.Sent || (external && sendState == SendState.Sending)
    Surface(
        color = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        shape = TileShape,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 12.dp)) {
            // No heading: the top bar already says what this is and which app it's about, and on the
            // cover screen with the keyboard up those lines belong to the note.
            OutlinedTextField(
                value = draft,
                onValueChange = onDraftChange,
                enabled = !locked,
                minLines = 4,
                maxLines = 10,
                placeholder = { Text("Say what happened or what you'd change. Tap the mic on your keyboard to dictate.") },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    autoCorrectEnabled = true,
                    keyboardType = KeyboardType.Text,
                    imeAction = ImeAction.Default,
                ),
                shape = RoundedCornerShape(12.dp),
                // The only part that gives way: with a short viewport the note scrolls inside itself.
                modifier = Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .focusRequester(focusRequester),
            )
            AttachmentStrip(
                capture = capture,
                thumbnail = thumbnail,
                appName = appName,
                includeContext = includeContext,
                enabled = !locked,
                onOpen = onOpenPart,
                onRemove = onRemovePart,
                onRestore = onRestorePart,
            )
            // The pill's 48 dp touch target already adds 6 dp above its 36 dp shape.
            Spacer(Modifier.height(StripGap - 6.dp))
            ContextPill(
                label = contextLabel,
                checked = includeContext,
                enabled = !locked,
                onToggle = onToggleContext,
            )
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    contentAlignment = Alignment.CenterStart,
                ) {
                    StatusLine(sendState, layerReady, includeContext)
                }
                Spacer(Modifier.width(12.dp))
                Button(
                    onClick = onSend,
                    enabled = draft.isNotBlank() && !locked && sendState != SendState.Sending && layerReady != false,
                    shape = PillShape,
                    contentPadding = PaddingValues(horizontal = 28.dp),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        when (sendState) {
                            SendState.Sending -> "Sending…"
                            is SendState.Sent -> "Saved"
                            else -> "Send"
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusLine(sendState: SendState, layerReady: Boolean?, includeContext: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val (text, color) = when (sendState) {
        SendState.Sending -> "Saving to Layer…" to scheme.onSurfaceVariant
        SendState.Saved -> "Saved to Recent feedback." to scheme.primary
        is SendState.Sent -> "Saved. Returning to ${sendState.returnTo}…" to scheme.primary
        is SendState.Failed -> sendState.message to scheme.error
        SendState.Idle -> when {
            layerReady == false -> "Finish Layer setup on this phone to save feedback." to scheme.onSurfaceVariant
            !includeContext -> "Leaves out app and screen details." to scheme.onSurfaceVariant
            else -> "Encrypted before it leaves this phone." to scheme.onSurfaceVariant
        }
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = color)
}

/**
 * Chips under the note, wrapping onto as many rows as the width needs so every remove button stays
 * on screen. Vault apps get a single privacy notice and no controls at all.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AttachmentStrip(
    capture: CaptureUi,
    thumbnail: ImageBitmap?,
    appName: String,
    includeContext: Boolean,
    enabled: Boolean,
    onOpen: (AttachmentKind) -> Unit,
    onRemove: (AttachmentKind) -> Unit,
    onRestore: (AttachmentKind) -> Unit,
) {
    if (capture.withheld == CaptureWithheld.VAULT) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = ChipShape,
            modifier = Modifier.padding(top = StripGap).fillMaxWidth(),
        ) {
            WithheldLine(
                "Screenshot, state and logs withheld for ${appName.trim().ifEmpty { "this app" }}",
                Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            )
        }
        return
    }
    FeedbackUiModel.withheldNote(capture, appName)?.let { note ->
        WithheldLine(note, Modifier.padding(top = StripGap))
    }
    val chips = FeedbackUiModel.chips(capture)
    if (chips.isEmpty()) return
    if (!includeContext) {
        QuietText(FeedbackUiModel.CONTEXT_OFF_NOTE, Modifier.padding(top = StripGap))
        return
    }
    FlowRow(
        Modifier
            .padding(top = StripGap)
            .fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        chips.forEach { chip ->
            key(chip.kind) {
                AttachmentChipView(
                    chip = chip,
                    thumbnail = thumbnail.takeIf { chip.kind == AttachmentKind.SHOT },
                    enabled = enabled,
                    onOpen = { onOpen(chip.kind) },
                    onRemove = { onRemove(chip.kind) },
                    onRestore = { onRestore(chip.kind) },
                )
            }
        }
    }
}

@Composable
private fun WithheldLine(text: String, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(
            painterResource(R.drawable.pl_lock),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(8.dp))
        QuietText(text, Modifier.weight(1f))
    }
}

/**
 * Body inspects, trailing button removes; each is its own 48 dp target. A removed chip keeps its
 * size and text (struck through) and its button puts it back, so nothing shifts under the thumb.
 */
@Composable
private fun AttachmentChipView(
    chip: AttachmentChip,
    thumbnail: ImageBitmap?,
    enabled: Boolean,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
    onRestore: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val removed = chip.status == ChipStatus.REMOVED
    val filled = chip.status == ChipStatus.INCLUDED
    val inspectable = chip.status == ChipStatus.INCLUDED || (removed && chip.detail != "Adding…")
    val strike = if (removed) TextDecoration.LineThrough else null
    val foreground = if (filled) scheme.onSurface else scheme.onSurfaceVariant

    // Local parts usually land within a frame or two; only say "Adding…" if one takes longer (§2).
    var revealPending by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(PENDING_REVEAL_MS)
        revealPending = true
    }
    val detail = if (chip.status == ChipStatus.PENDING && !revealPending) "" else chip.detail

    Row(
        Modifier
            .height(48.dp)
            .clip(ChipShape)
            .background(if (filled) scheme.surface else Color.Transparent)
            .border(1.dp, if (filled) Color.Transparent else scheme.outlineVariant, ChipShape),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Only the body gives way when space is short; the button always keeps its full 48 dp.
        val body = Modifier
            .weight(1f, fill = false)
            .fillMaxHeight()
            .widthIn(min = 48.dp)
            .clickable(enabled = enabled && inspectable, onClickLabel = "Inspect", role = Role.Button, onClick = onOpen)
            .semantics(mergeDescendants = true) {
                contentDescription = chip.label
                stateDescription = when (chip.status) {
                    ChipStatus.INCLUDED -> "Included"
                    ChipStatus.REMOVED -> "Left out"
                    ChipStatus.PENDING -> "Adding"
                    ChipStatus.UNAVAILABLE -> "Not available"
                }
            }
        Row(
            body.padding(
                start = if (thumbnail != null) 4.dp else 12.dp,
                end = if (chip.status == ChipStatus.UNAVAILABLE) 12.dp else 0.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (thumbnail != null) {
                Image(
                    thumbnail,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    alignment = Alignment.TopCenter,
                    alpha = if (removed) 0.35f else 1f,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .border(1.dp, scheme.outlineVariant, RoundedCornerShape(8.dp)),
                )
                Spacer(Modifier.width(8.dp))
            }
            Column(Modifier.weight(1f, fill = false)) {
                Text(
                    chip.title,
                    style = MaterialTheme.typography.labelLarge,
                    color = foreground,
                    textDecoration = strike,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (detail.isNotEmpty()) {
                    Text(
                        detail,
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = scheme.onSurfaceVariant,
                        textDecoration = strike,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (chip.status != ChipStatus.UNAVAILABLE) {
            IconButton(
                onClick = if (removed) onRestore else onRemove,
                enabled = enabled,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    painterResource(R.drawable.pl_close),
                    contentDescription = if (removed) "Add ${chip.title} back" else "Remove ${chip.title}",
                    tint = if (removed) scheme.primary else scheme.onSurfaceVariant,
                    // The close glyph turned 45° is a plus.
                    modifier = Modifier.size(16.dp).rotate(if (removed) 45f else 0f),
                )
            }
        }
    }
}

@Composable
private fun QuietText(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

// ---------------------------------------------------------------------------------------------
// Attachment previews
// ---------------------------------------------------------------------------------------------

/** Shows exactly what Send would encode for one part, with a way to leave it out or put it back. */
@Composable
private fun AttachmentPreview(
    kind: AttachmentKind,
    capture: CaptureUi,
    bitmap: ImageBitmap?,
    onToggle: () -> Unit,
    onClose: () -> Unit,
) {
    val part = capture.part(kind) as? AttachmentPartState.Ready<*>
    if (part == null || (kind == AttachmentKind.SHOT && bitmap == null)) {
        // Replaced by a new shake while open.
        LaunchedEffect(Unit) { onClose() }
        return
    }
    val removed = kind in capture.removed
    val toggleLabel = if (removed) "Add back" else "Remove"
    val subtitle = if (removed) "Left out. This won't be sent." else "This is exactly what will be sent."
    if (kind == AttachmentKind.SHOT) {
        ScreenshotOverlay(bitmap!!, subtitle, toggleLabel, onToggle, onClose)
        return
    }
    FeedbackSheet(onClose) {
        SheetHeader(
            title = if (kind == AttachmentKind.STATE) "App state" else "Recent logs",
            subtitle = subtitle,
            action = toggleLabel,
            onAction = onToggle,
        )
        LazyColumn(
            Modifier.weight(1f, fill = false),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 32.dp),
        ) {
            when (val value = part.value) {
                is Map<*, *> -> stateRows(value.entries.map { it.key.toString() to it.value.toString() })
                is LogPart -> logRows(value.text)
            }
        }
    }
}

/**
 * Full-screen, opaque, pinch-to-zoom view of the captured pixels. Drawn inside the activity rather
 * than in a dialog window, which would leave a dimmed band behind the status bar.
 */
@Composable
private fun ScreenshotOverlay(
    bitmap: ImageBitmap,
    subtitle: String,
    toggleLabel: String,
    onToggle: () -> Unit,
    onClose: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    BackHandler(onBack = onClose)
    Surface(Modifier.fillMaxSize(), color = scheme.surface, contentColor = scheme.onSurface) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
                    Icon(
                        painterResource(R.drawable.pl_close),
                        contentDescription = "Close",
                        modifier = Modifier.size(24.dp),
                    )
                }
                Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                    Text(
                        "Screenshot",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    QuietText(subtitle)
                }
                TextButton(onClick = onToggle, modifier = Modifier.heightIn(min = 48.dp)) { Text(toggleLabel) }
            }
            ZoomableImage(bitmap, Modifier.weight(1f).fillMaxWidth().padding(8.dp))
        }
    }
}

@Composable
private fun ZoomableImage(bitmap: ImageBitmap, modifier: Modifier = Modifier) {
    var scale by remember(bitmap) { mutableFloatStateOf(1f) }
    var offset by remember(bitmap) { mutableStateOf(Offset.Zero) }
    Box(
        modifier
            .clipToBounds()
            .pointerInput(bitmap) {
                detectTransformGestures { _, pan, zoom, _ ->
                    scale = (scale * zoom).coerceIn(1f, 5f)
                    val maxX = size.width * (scale - 1f) / 2f
                    val maxY = size.height * (scale - 1f) / 2f
                    offset = Offset(
                        (offset.x + pan.x).coerceIn(-maxX, maxX),
                        (offset.y + pan.y).coerceIn(-maxY, maxY),
                    )
                }
            }
            .pointerInput(bitmap) {
                detectTapGestures(
                    onDoubleTap = {
                        scale = if (scale > 1f) 1f else 2.5f
                        offset = Offset.Zero
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            bitmap,
            contentDescription = "Captured screenshot",
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
        )
    }
}

/** Read-only copy of what a saved report carried, plus the one irreversible action, confirmed in place. */
@Composable
private fun ReportViewerSheet(viewer: ReportViewer, onRemove: () -> Unit, onClose: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    var confirming by remember(viewer.item.id) { mutableStateOf(false) }
    var showLoading by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(LOADING_REVEAL_MS)
        showLoading = true
    }
    val payload = viewer.payload
    FeedbackSheet(onClose) {
        SheetHeader(
            title = "Debug attachments",
            subtitle = if (payload != null) "This phone's copy of what was attached." else null,
        )
        LazyColumn(
            Modifier.weight(1f, fill = false).fillMaxWidth(),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
        ) {
            if (payload == null) {
                item(key = "message") {
                    Box(Modifier.heightIn(min = 72.dp), contentAlignment = Alignment.CenterStart) {
                        when {
                            viewer.loaded -> QuietText("This phone no longer has a copy, so there's nothing to preview.")
                            showLoading -> QuietText("Loading…")
                        }
                    }
                }
            }
            viewer.screenshot?.let { shot ->
                item(key = "shot") {
                    Image(
                        shot,
                        contentDescription = "Attached screenshot",
                        contentScale = ContentScale.Fit,
                        alignment = Alignment.TopStart,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 480.dp)
                            .clip(ChipShape),
                    )
                }
            }
            if (payload != null && payload.state.isNotEmpty()) {
                item(key = "state-title") { SectionTitle("App state", Modifier.padding(top = 20.dp, bottom = 4.dp)) }
                stateRows(payload.state.entries.map { it.key to it.value })
            }
            payload?.log?.takeIf { it.isNotBlank() }?.let { log ->
                item(key = "log-title") { SectionTitle("Recent logs", Modifier.padding(top = 20.dp, bottom = 4.dp)) }
                logRows(log)
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(start = 24.dp, end = 12.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuietText(
                if (confirming) "Remove for good? The report text stays." else "Removing keeps the report text.",
                Modifier.weight(1f),
            )
            if (confirming) {
                TextButton(onClick = { confirming = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Keep") }
            }
            TextButton(
                onClick = { if (confirming) onRemove() else confirming = true },
                colors = ButtonDefaults.textButtonColors(contentColor = scheme.error),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(if (confirming) "Remove" else "Remove attachments")
            }
        }
    }
}

/** Longest text the key field keeps: many times a real descriptor, small enough for saved state. */
private const val MAX_PASTED_KEY_CHARS = 4_000

/** Paste the output of `layer feedback init`, check the fingerprints, then trust the key. */
@Composable
private fun MailboxKeySheet(
    save: MailboxKeySave,
    onEdit: () -> Unit,
    onTrust: (FeedbackMailboxKey) -> Unit,
    onClose: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    var raw by rememberSaveable { mutableStateOf("") }
    val key = remember(raw) { FeedbackMailboxKey.parseDescriptor(raw) }
    val saving = save == MailboxKeySave.Saving
    val update = { text: String ->
        raw = text.take(MAX_PASTED_KEY_CHARS)
        onEdit()
    }
    FeedbackSheet(onClose) {
        SheetHeader(
            title = "Set up mailbox key",
            subtitle = "Run “layer feedback init” on your desktop, then paste what it prints.",
            action = "Paste",
            onAction = { if (!saving) clipboard.getText()?.text?.let(update) },
        )
        // Only this part scrolls, so "Trust & save" stays in view above the keyboard.
        Column(
            Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = raw,
                onValueChange = update,
                enabled = !saving,
                label = { Text("Mailbox key") },
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                minLines = 2,
                maxLines = 4,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Ascii,
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            if (key != null) {
                MailboxKeyCard(key)
            } else if (raw.isNotBlank()) {
                QuietText(
                    FeedbackUiModel.MAILBOX_KEY_PASTE_HINT,
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            QuietText(FeedbackUiModel.MAILBOX_KEY_EXPLANATION)
            MailboxKeyStatus(save)
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 16.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            TrustKeyButton(save = save, enabled = key != null, onClick = { key?.let(onTrust) })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FeedbackSheet(onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        content = content,
    )
}

@Composable
private fun SheetHeader(
    title: String,
    subtitle: String?,
    action: String? = null,
    onAction: () -> Unit = {},
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(start = 24.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            if (subtitle != null) QuietText(subtitle)
        }
        if (action != null) {
            TextButton(onClick = onAction, modifier = Modifier.heightIn(min = 48.dp)) { Text(action) }
        }
    }
}

private fun LazyListScope.stateRows(rows: List<Pair<String, String>>) {
    items(rows) { (name, value) ->
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            Text(
                name,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(0.42f),
            )
            Spacer(Modifier.width(12.dp))
            Text(
                value,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(0.58f),
            )
        }
    }
}

/** Bounded to 100 lines by the capture limits, so splitting here is trivial work. */
private fun LazyListScope.logRows(log: String) {
    items(log.lines().filter { it.isNotBlank() }) { line ->
        Text(
            line,
            style = MaterialTheme.typography.labelSmall.copy(lineHeight = 16.sp),
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(vertical = 2.dp),
        )
    }
}

/** Single calm toggle pill showing the detected context; on by default. */
@Composable
private fun ContextPill(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val fg = if (checked) scheme.onSecondaryContainer else scheme.onSurfaceVariant
    Row(
        Modifier
            .minimumInteractiveComponentSize()
            .semantics {
                contentDescription = "Include app context: $label"
                stateDescription = if (checked) "Included" else "Not included"
            }
            .clip(PillShape)
            .background(if (checked) scheme.secondaryContainer else Color.Transparent)
            .border(1.dp, if (checked) Color.Transparent else scheme.outlineVariant, PillShape)
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onToggle)
            .padding(start = 8.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(if (checked) scheme.primary else Color.Transparent)
                .border(1.5.dp, if (checked) Color.Transparent else scheme.outline, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) {
                Icon(
                    painterResource(R.drawable.pl_door_check),
                    contentDescription = null,
                    tint = scheme.onPrimary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Shake setting
// ---------------------------------------------------------------------------------------------

@Composable
private fun ShakeCard(enabled: Boolean?, onChange: (Boolean) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        color = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        shape = TileShape,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .toggleable(
                    value = enabled == true,
                    enabled = enabled != null,
                    role = Role.Switch,
                    onValueChange = onChange,
                )
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Shake to send feedback", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                Text(
                    "Works in any Layer app, plus a Quick Settings tile.",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            // Reserve the switch's width; draw it only once the saved value is known (no flip).
            Box(Modifier.width(52.dp), contentAlignment = Alignment.CenterEnd) {
                if (enabled != null) {
                    Switch(checked = enabled, onCheckedChange = null)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Recent feedback inbox
// ---------------------------------------------------------------------------------------------

@Immutable
private data class InboxUi(
    val items: List<FeedbackItem>,
    val loaded: Boolean,
    val showLoading: Boolean,
    val loadFailed: Boolean,
    val layerReady: Boolean?,
    val inFlightIds: Set<String>,
    val uploadingIds: Set<String>,
    val checking: Boolean,
    val freshness: String,
    val nowMs: Long,
)

private class InboxActions(
    val onDelete: (FeedbackItem) -> Unit,
    val onReload: () -> Unit,
    val onCheckNow: () -> Unit,
    val onDeliveryAction: (FeedbackItem, DeliveryAction) -> Unit,
    val onOpenAttachments: (FeedbackItem) -> Unit,
)

private fun LazyListScope.inboxItems(
    inbox: InboxUi,
    actions: InboxActions,
    fillHeight: Boolean,
) {
    item(key = "inbox-header") {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = if (fillHeight) 0.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                SectionTitle(
                    if (inbox.items.isEmpty()) "Recent feedback" else "Recent feedback · ${inbox.items.size}",
                )
                if (inbox.layerReady == true) QuietText(inbox.freshness)
            }
            if (inbox.layerReady == true) {
                IconButton(
                    onClick = actions.onCheckNow,
                    enabled = !inbox.checking,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        painterResource(R.drawable.pl_refresh),
                        contentDescription = "Check for replies",
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
    when {
        inbox.items.isNotEmpty() -> items(inbox.items, key = { it.id }) { item ->
            FeedbackRow(
                item = item,
                delivery = FeedbackUiModel.delivery(item, inbox.uploadingIds, inbox.checking),
                nowMs = inbox.nowMs,
                saving = item.id in inbox.inFlightIds,
                checking = inbox.checking,
                actions = actions,
                modifier = Modifier.animateItem(),
            )
        }
        // Never assert "nothing here" before the first read finishes (§2).
        !inbox.loaded -> item(key = "inbox-loading") {
            InboxMessage(
                text = if (inbox.showLoading) "Loading…" else "",
                fillHeight = fillHeight,
                modifier = if (fillHeight) Modifier.fillParentMaxHeight(0.65f) else Modifier,
            )
        }
        inbox.loadFailed -> item(key = "inbox-error") {
            InboxMessage(
                text = FeedbackUiModel.LOAD_ERROR_MESSAGE,
                fillHeight = fillHeight,
                action = "Retry",
                onAction = actions.onReload,
                modifier = if (fillHeight) Modifier.fillParentMaxHeight(0.65f) else Modifier,
            )
        }
        inbox.layerReady == false -> item(key = "inbox-not-ready") {
            InboxMessage(
                text = "Feedback is kept in Layer once this phone finishes setup.",
                fillHeight = fillHeight,
                modifier = if (fillHeight) Modifier.fillParentMaxHeight(0.65f) else Modifier,
            )
        }
        else -> item(key = "inbox-empty") {
            InboxMessage(
                text = "No feedback yet. Shake any Layer app or write a note, and replies from your agent show up here.",
                fillHeight = fillHeight,
                modifier = if (fillHeight) Modifier.fillParentMaxHeight(0.65f) else Modifier,
            )
        }
    }
}

@Composable
private fun InboxMessage(
    text: String,
    fillHeight: Boolean,
    modifier: Modifier = Modifier,
    action: String? = null,
    onAction: () -> Unit = {},
) {
    Column(
        modifier
            .fillMaxWidth()
            .heightIn(min = if (fillHeight) 0.dp else 120.dp)
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (action != null) {
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onAction, modifier = Modifier.heightIn(min = 48.dp)) { Text(action) }
        }
    }
}

@Composable
private fun FeedbackRow(
    item: FeedbackItem,
    delivery: DeliveryUi,
    nowMs: Long,
    saving: Boolean,
    checking: Boolean,
    actions: InboxActions,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        color = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        shape = TileShape,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 12.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Stacked so the longest badge still fits beside them on the cover screen.
                Column(Modifier.weight(1f)) {
                    if (item.appName.isNotBlank()) {
                        Text(
                            item.appName,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        if (item.createdAtMs > 0L) formatRelativeTime(nowMs, item.createdAtMs) else "",
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                if (saving) {
                    Text("Saving…", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                } else {
                    DeliveryBadge(delivery)
                }
                // Reserve the delete slot while saving so the row never shifts (§3).
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    if (!saving) {
                        IconButton(onClick = { actions.onDelete(item) }, modifier = Modifier.size(48.dp)) {
                            Icon(
                                painterResource(R.drawable.pl_trash),
                                contentDescription = "Delete feedback",
                                tint = scheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
            Text(
                FeedbackUiModel.reportText(item),
                style = MaterialTheme.typography.bodyLarge,
                color = if (item.text.isBlank()) scheme.onSurfaceVariant else scheme.onSurface,
                modifier = Modifier.padding(top = 4.dp, end = 12.dp),
            )
            val attachments = if (saving) null else FeedbackUiModel.reportAttachments(item)
            if (!saving) {
                attachments?.let { att ->
                    ReportAttachmentsLine(att, onOpen = { actions.onOpenAttachments(item) })
                }
                if (delivery.detail != null) {
                    DeliveryDetail(delivery, checking) { action -> actions.onDeliveryAction(item, action) }
                }
            }
            val reply = item.reply
            if (reply != null) {
                // The attachment link's 48 dp touch target already leaves about 14 dp under its text.
                val afterLink = attachments?.label != null && attachments.note == null && delivery.detail == null
                if (!afterLink) Spacer(Modifier.height(12.dp))
                ReplyBlock(reply = reply, heading = FeedbackUiModel.replyHeading(item, nowMs))
            }
        }
    }
}

@Composable
private fun DeliveryBadge(delivery: DeliveryUi) {
    val scheme = MaterialTheme.colorScheme
    val (bg, fg) = when (delivery.tone) {
        BadgeTone.DONE -> scheme.primaryContainer to scheme.onPrimaryContainer
        BadgeTone.ERROR -> scheme.errorContainer to scheme.onErrorContainer
        BadgeTone.NEUTRAL, BadgeTone.PROGRESS -> scheme.surfaceContainerHighest to scheme.onSurfaceVariant
    }
    val leading = delivery.tone == BadgeTone.DONE || delivery.tone == BadgeTone.PROGRESS
    Row(
        Modifier
            .widthIn(max = 200.dp)
            .clip(PillShape)
            .background(bg)
            .padding(start = if (leading) 8.dp else 10.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (delivery.tone == BadgeTone.DONE) {
            Icon(
                painterResource(R.drawable.pl_door_check),
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(14.dp),
            )
        } else if (delivery.tone == BadgeTone.PROGRESS) {
            // Drawn only while this report's bytes are actually going out.
            CircularProgressIndicator(Modifier.size(12.dp), color = fg, strokeWidth = 1.5.dp)
        }
        if (leading) Spacer(Modifier.width(6.dp))
        Text(
            delivery.label,
            style = MaterialTheme.typography.labelMedium,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** One line saying what happens next, and the button that makes it happen now. */
@Composable
private fun DeliveryDetail(delivery: DeliveryUi, checking: Boolean, onAction: (DeliveryAction) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            delivery.detail.orEmpty(),
            style = MaterialTheme.typography.bodySmall,
            color = if (delivery.tone == BadgeTone.ERROR) scheme.error else scheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).padding(end = 4.dp),
        )
        delivery.action?.let { action ->
            TextButton(
                onClick = { onAction(action) },
                // A drain already under way covers this report; resends are independent of it.
                enabled = action != DeliveryAction.SYNC || !checking,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(action.label)
            }
        }
    }
}

@Composable
private fun ReportAttachmentsLine(att: ReportAttachmentsUi, onOpen: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    if (att.label != null) {
        Row(
            Modifier
                .heightIn(min = 48.dp)
                .clip(ChipShape)
                .clickable(onClickLabel = "View attachments", role = Role.Button, onClick = onOpen)
                .padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                att.label,
                style = MaterialTheme.typography.labelLarge,
                color = scheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                painterResource(R.drawable.pl_chevron_right),
                contentDescription = null,
                tint = scheme.primary,
                modifier = Modifier.size(16.dp),
            )
        }
    }
    if (att.note != null) QuietText(att.note, Modifier.padding(top = 4.dp, bottom = 4.dp, end = 12.dp))
}

@Composable
private fun ReplyBlock(reply: String, heading: String) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .padding(end = 12.dp)
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(12.dp))
            .background(scheme.surfaceContainerHigh),
    ) {
        Box(
            Modifier
                .width(3.dp)
                .fillMaxHeight()
                .background(scheme.primary),
        )
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painterResource(R.drawable.pl_layer_mark),
                    contentDescription = null,
                    tint = scheme.primary,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    heading,
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = scheme.primary,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(reply, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurface)
        }
    }
}
