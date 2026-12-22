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
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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

/** How long "Sent. Returning to …" stays visible before going back to the app that was shaken. */
private const val RETURN_DELAY_MS = 900L

/** Anti-flash delay before an inline "Loading…" for millisecond local reads (§2). */
private const val LOADING_REVEAL_MS = 120L

/**
 * Layer's Shake-to-Feedback / Send feedback screen.
 *
 * Opens dictation-ready (field focused, keyboard up), saves to the encrypted `layer.feedback`
 * collection via [FeedbackStore], and lists recent feedback with replies from the user's agent.
 * When another Layer app opened it, Send returns straight to that app.
 */
class FeedbackActivity : ComponentActivity() {
    private val vm: FeedbackViewModel by viewModels()
    private var launchContext by mutableStateOf<FeedbackLaunchContext?>(null)
    private var firstResume = true

    private val changes = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = vm.refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Layer.init(this)
        launchContext = readLaunchContext(intent, resources)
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
        launchContext = readLaunchContext(intent, resources)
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

    val inbox = InboxUi(
        items = vm.visibleItems,
        loaded = vm.loaded,
        showLoading = showLoading,
        loadFailed = vm.loadFailed,
        layerReady = vm.layerReady,
        inFlightIds = vm.inFlightIds,
        nowMs = nowMs,
    )

    val compose: @Composable () -> Unit = {
        ComposeCard(
            draft = vm.draft,
            onDraftChange = vm::updateDraft,
            appName = ctx.appName,
            external = external,
            contextLabel = contextLabel,
            includeContext = vm.includeContext,
            onToggleContext = vm::toggleIncludeContext,
            sendState = sendState,
            layerReady = vm.layerReady,
            onSend = { vm.send(ctx, ownPackage) },
            focusRequester = focusRequester,
        )
    }
    val shake: @Composable () -> Unit = {
        ShakeCard(enabled = vm.shakeEnabled, onChange = vm::setShake)
    }

    Surface(Modifier.fillMaxSize(), color = scheme.background) {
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
                            Column(
                                Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .imePadding()
                                    .verticalScroll(rememberScrollState())
                                    .padding(top = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                compose()
                                shake()
                                Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
                            }
                            LazyColumn(
                                Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                inboxItems(inbox, fillHeight = true, onDelete = vm::requestDelete, onRetry = vm::refresh)
                                item(key = "nav-spacer") {
                                    Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
                                }
                            }
                        }
                    } else {
                        LazyColumn(
                            Modifier
                                .weight(1f)
                                .widthIn(max = 560.dp + gutter * 2)
                                .fillMaxWidth()
                                .imePadding(),
                            contentPadding = PaddingValues(start = gutter, end = gutter, top = 8.dp, bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            item(key = "compose") { compose() }
                            item(key = "shake") { shake() }
                            inboxItems(inbox, fillHeight = false, onDelete = vm::requestDelete, onRetry = vm::refresh)
                            item(key = "nav-spacer") {
                                Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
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
    sendState: SendState,
    layerReady: Boolean?,
    onSend: () -> Unit,
    focusRequester: FocusRequester,
) {
    val scheme = MaterialTheme.colorScheme
    val locked = sendState is SendState.Sent || (external && sendState == SendState.Sending)
    Surface(
        color = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        shape = TileShape,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painterResource(R.drawable.pl_feedback),
                    contentDescription = null,
                    tint = scheme.primary,
                    modifier = Modifier.size(24.dp),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    if (external) "Feedback about $appName" else "What's on your mind?",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
            }
            Spacer(Modifier.height(12.dp))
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
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester),
            )
            Spacer(Modifier.height(8.dp))
            ContextPill(
                label = contextLabel,
                checked = includeContext,
                enabled = !locked,
                onToggle = onToggleContext,
            )
            Spacer(Modifier.height(8.dp))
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
                            is SendState.Sent -> "Sent"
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
        is SendState.Sent -> "Sent. Returning to ${sendState.returnTo}…" to scheme.primary
        is SendState.Failed -> sendState.message to scheme.error
        SendState.Idle -> when {
            layerReady == false -> "Finish Layer setup on this phone to save feedback." to scheme.onSurfaceVariant
            !includeContext -> "Sent without app or screen details." to scheme.onSurfaceVariant
            else -> "Saved encrypted in Layer." to scheme.onSurfaceVariant
        }
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = color)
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
    val nowMs: Long,
)

private fun LazyListScope.inboxItems(
    inbox: InboxUi,
    fillHeight: Boolean,
    onDelete: (FeedbackItem) -> Unit,
    onRetry: () -> Unit,
) {
    item(key = "inbox-header") {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = if (fillHeight) 0.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionTitle("Recent feedback", Modifier.weight(1f))
            if (inbox.items.isNotEmpty()) {
                Text(
                    inbox.items.size.toString(),
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    when {
        inbox.items.isNotEmpty() -> items(inbox.items, key = { it.id }) { item ->
            FeedbackRow(
                item = item,
                nowMs = inbox.nowMs,
                saving = item.id in inbox.inFlightIds,
                onDelete = { onDelete(item) },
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
                onAction = onRetry,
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
    nowMs: Long,
    saving: Boolean,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        color = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        shape = TileShape,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 16.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (item.appName.isNotBlank()) {
                    SmallPill(
                        text = item.appName,
                        background = scheme.secondaryContainer,
                        foreground = scheme.onSecondaryContainer,
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    if (item.createdAtMs > 0L) formatRelativeTime(nowMs, item.createdAtMs) else "",
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (saving) {
                    Text("Saving…", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                } else {
                    StatusPill(item)
                }
                // Reserve the delete slot while saving so the row never shifts (§3).
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    if (!saving) {
                        IconButton(onClick = onDelete, modifier = Modifier.size(48.dp)) {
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
                item.text,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(end = 12.dp),
            )
            val reply = item.reply
            if (reply != null) {
                Spacer(Modifier.height(12.dp))
                ReplyBlock(reply = reply, resolvedAtMs = item.resolvedAtMs, nowMs = nowMs)
            }
        }
    }
}

@Composable
private fun StatusPill(item: FeedbackItem) {
    val scheme = MaterialTheme.colorScheme
    val resolved = item.isResolved
    val bg = if (resolved) scheme.primaryContainer else scheme.surfaceContainerHighest
    val fg = if (resolved) scheme.onPrimaryContainer else scheme.onSurfaceVariant
    Row(
        Modifier
            .clip(PillShape)
            .background(bg)
            .padding(start = if (resolved) 8.dp else 10.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (resolved) {
            Icon(
                painterResource(R.drawable.pl_door_check),
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(4.dp))
        }
        Text(FeedbackUiModel.statusLabel(item), style = MaterialTheme.typography.labelMedium, color = fg)
    }
}

@Composable
private fun SmallPill(text: String, background: Color, foreground: Color, maxWidth: Dp = 160.dp) {
    Box(
        Modifier
            .widthIn(max = maxWidth)
            .clip(PillShape)
            .background(background)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ReplyBlock(reply: String, resolvedAtMs: Long?, nowMs: Long) {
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
                    buildString {
                        append("Reply")
                        if (resolvedAtMs != null && resolvedAtMs > 0L) {
                            append(" · fixed ")
                            append(formatRelativeTime(nowMs, resolvedAtMs))
                        }
                    },
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = scheme.primary,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(reply, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurface)
        }
    }
}
