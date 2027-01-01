package dev.mandel.layer.helm.web

import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.helm.ActionMenu
import dev.mandel.layer.helm.Agent
import dev.mandel.layer.helm.ChatDetail
import dev.mandel.layer.helm.DetailBar
import dev.mandel.layer.helm.Driver
import dev.mandel.layer.helm.HelmTheme
import dev.mandel.layer.helm.OwnershipButton
import dev.mandel.layer.helm.OwnershipLabel
import dev.mandel.layer.helm.OwnershipReason
import dev.mandel.layer.helm.Presence
import dev.mandel.layer.helm.PresenceMark
import dev.mandel.layer.helm.ownershipFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch

internal fun compactUrl(url: String): String = url
    .removePrefix("https://")
    .removePrefix("http://")
    .removePrefix("www.")
    .trimEnd('/')

internal fun compactTabLabel(tab: BrowserTabSummary): String {
    val title = tab.title.trim()
    if (title.isNotBlank() && !title.equals("about:blank", ignoreCase = true)) return title
    val host = tab.hostOrTitle.removePrefix("www.")
    return host.ifBlank { "New tab" }
}

/** A subagent's tabs show here too, but only the chat's own can move to the saved browser. */
internal fun canUseSavedBrowser(tab: BrowserTabSummary, chatId: String) = tab.ephemeral && tab.chatId == chatId

private val BAR = 52.dp
private const val REOPENED = "Reopened. Anything typed there before is gone."

@Composable
internal fun BrowserPane(agent: Agent, detail: ChatDetail.Browser, gutter: Dp, unfolded: Boolean, back: () -> Unit) {
    val browser = agent.browser
    val all by browser.tabs.collectAsState()
    val tabs = all.filter { it.chatId == detail.sourceChatId || agent.rootFor(it.chatId) == detail.sourceChatId }
    val source = detail.sourceChatId
    val chosen by browser.selected.collectAsState()
    val shown = pickTab(tabs, chosen[source])
    val tab = tabs.find { it.id == shown }
    DisposableEffect(browser, source) {
        browser.paneOpened(source)
        onDispose { browser.paneClosed(source) }
    }
    LaunchedEffect(browser, source, tabs.map { it.id }) { browser.settle(source, tabs.map { it.id }) }
    val scope = rememberCoroutineScope()
    fun select(id: String) { scope.launch { browser.select(source, id) } }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        if (tab == null) {
            DetailBar("Browser", gutter, null, back)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No browser tabs open", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            return@Column
        }
        // On loan the owner can use the page, but Helm still has it. Taking it for longer is one tap.
        val driver = Driver.of(tab.taken, tab.handoffReason)
        BrowserTopBar(agent, tab, tabs, driver, unfolded, { select(it) }, back)
        if (tabs.size > 1 && unfolded) TabStrip(tabs, tab, { select(it) }) { scope.launch { browser.closeTab(it) } }
        key(tab.id) {
            // Only the one on screen loads.
            var unreachable by remember { mutableStateOf(false) }
            LaunchedEffect(tab.asleep) { if (tab.asleep) unreachable = runCatching { browser.wakeFromUi(tab.id) }.isFailure }
            if (tab.asleep) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(if (unreachable) "Couldn’t reopen page" else "Opening…", style = MaterialTheme.typography.bodyMedium,
                    color = if (unreachable) colors.error else colors.onSurfaceVariant)
            } else if (tab.crashed) {
                var opening by remember { mutableStateOf(false) }
                var failed by remember { mutableStateOf(false) }
                Column(Modifier.fillMaxSize().padding(gutter), verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Page crashed", style = MaterialTheme.typography.titleMedium)
                    Text(tab.url, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (failed) Text("Couldn’t reopen page", color = colors.error)
                    Row {
                        TextButton({ scope.launch { browser.closeTab(tab.id) } }, enabled = !opening) { Text("Close") }
                        Button({
                            opening = true
                            scope.launch {
                                runCatching { browser.reopenFromUi(tab.id) }.onFailure { failed = true }
                                opening = false
                            }
                        }, enabled = !opening) { Text(if (opening) "Opening…" else "Reopen") }
                    }
                }
            } else Column(Modifier.weight(1f).fillMaxWidth().ownershipFrame(driver, RectangleShape)) {
                if (driver == Driver.NeedsYou) OwnershipReason("Helm needs you: ${tab.handoffReason}")
                if (tab.reopened) Text(REOPENED, Modifier.fillMaxWidth().background(colors.surfaceContainer).padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (tab.ephemeral && driver == Driver.You) GuestNote(if (!canUseSavedBrowser(tab, source)) null else ({
                    scope.launch { runCatching { browser.openInSavedBrowserFromUi(tab.id) }.onSuccess(::select) }
                }))
                // Working on the page is taking it.
                val touched = if (driver != Driver.NeedsYou) Modifier else Modifier.pointerInput(tab.id) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        scope.launch { browser.takeControl(tab.id) }
                    }
                }
                Box(Modifier.weight(1f).fillMaxWidth().then(touched)) { BrowserViewport(browser, tab) }
            }
        }
    }
}

@Composable
private fun GuestNote(openSaved: (() -> Unit)?) = Row(
    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).heightIn(min = TouchMin).padding(start = 16.dp, end = 4.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
) {
    Text("Guest tab. Sign-ins won’t be saved.", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (openSaved != null) TextButton(openSaved, Modifier.heightIn(min = TouchMin)) { Text("Use saved browser") }
}

/** Every open tab in view, where there's the width for it. */
@Composable
private fun TabStrip(tabs: List<BrowserTabSummary>, current: BrowserTabSummary, select: (String) -> Unit, close: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup().padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        for (item in tabs) key(item.id) {
            val active = item.id == current.id
            val label = compactTabLabel(item)
            val ink = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant
            Row(Modifier.height(TouchMin).padding(vertical = 4.dp).clip(CircleShape)
                .background(if (active) colors.secondaryContainer else Color.Transparent),
                verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.fillMaxHeight().selectable(active, role = Role.Tab) { select(item.id) }
                    .padding(start = 14.dp, end = if (active) 4.dp else 14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (item.handoffReason != null) PresenceMark(Presence.NeedsYou)
                    Text(if (item.ephemeral) "$label · Guest" else label, Modifier.widthIn(max = 200.dp),
                        style = MaterialTheme.typography.labelLarge, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (active) Box(Modifier.size(40.dp).clip(CircleShape).clickable(role = Role.Button) { close(item.id) },
                    contentAlignment = Alignment.Center) {
                    Icon(painterResource(LayerIcons.Close), "Close $label", Modifier.size(18.dp), tint = ink)
                }
            }
        }
    }
}

/** The same tabs behind one button, where the page needs the width. */
@Composable
private fun TabsButton(tabs: List<BrowserTabSummary>, current: BrowserTabSummary, select: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val waiting = tabs.any { it.id != current.id && it.handoffReason != null }
    Box {
        TextButton({ open = true }, Modifier.heightIn(min = TouchMin).widthIn(min = TouchMin),
            contentPadding = PaddingValues(horizontal = 8.dp),
            colors = ButtonDefaults.textButtonColors(contentColor = if (waiting) HelmTheme.signals.attention else MaterialTheme.colorScheme.onSurface)) {
            Text("${tabs.size} tabs", maxLines = 1)
        }
        DropdownMenu(open, { open = false }) {
            for (item in tabs) DropdownMenuItem(
                text = {
                    Column(Modifier.widthIn(max = 260.dp)) {
                        Text(compactTabLabel(item), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(item.handoffReason?.let { "Needs you: $it" }
                            ?: listOfNotNull("Guest".takeIf { item.ephemeral }, compactUrl(item.url).ifBlank { null }).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                onClick = { open = false; select(item.id) },
                modifier = Modifier.semantics { this.selected = item.id == current.id },
                trailingIcon = if (item.id != current.id) null else ({ Icon(painterResource(LayerIcons.Check), null, Modifier.size(20.dp)) }),
            )
        }
    }
}

@Composable
private fun BrowserTopBar(
    agent: Agent, tab: BrowserTabSummary, tabs: List<BrowserTabSummary>, driver: Driver, unfolded: Boolean,
    select: (String) -> Unit, onBack: () -> Unit,
) {
    val browser = agent.browser
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    var typing by remember(tab.id, driver) { mutableStateOf(false) }
    // An address takes the whole bar while it's typed on a narrow screen.
    val roomy = unfolded || !typing
    Row(Modifier.fillMaxWidth().statusBarsPadding().height(BAR).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        LayerIconButton(LayerIcons.Back, "Back", { if (typing) focus.clearFocus() else onBack() })
        Box(Modifier.weight(1f).heightIn(min = TouchMin).clip(CircleShape).background(colors.surfaceContainerHigh)
            .padding(horizontal = 14.dp), contentAlignment = Alignment.CenterStart) {
            if (driver == Driver.You && !tab.crashed) AddressField(browser, tab) { typing = it }
            else if (tab.crashed) Text(compactUrl(tab.url), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            else OwnershipLabel(driver, tab.hostOrTitle.removePrefix("www.").ifBlank { "New tab" } + if (tab.ephemeral) " · Guest" else "",
                stacked = !unfolded)
        }
        if (roomy) {
            if (tabs.size > 1 && !unfolded) TabsButton(tabs, tab, select)
            if (!tab.crashed) OwnershipButton(driver, "Take control", short = !unfolded) {
                scope.launch { if (driver == Driver.You) agent.returnTab(tab.id) else browser.takeControl(tab.id) }
            }
            ActionMenu(buildList {
                if (tab.ownerControl && !tab.crashed) {
                    if (tab.canGoBack) add("Back a page" to { scope.launch { browser.goBackFromUi(tab.id) }; Unit })
                    if (tab.canGoForward) add("Forward" to { scope.launch { browser.goForwardFromUi(tab.id) }; Unit })
                    add("Reload" to { scope.launch { browser.reloadFromUi(tab.id) }; Unit })
                }
                add("Close tab" to { scope.launch { browser.closeTab(tab.id) }; Unit })
                if (tabs.size > 1) add("Close all tabs" to { scope.launch { browser.closeTabs(tabs.map { it.id }) }; Unit })
            })
        }
    }
}

@Composable
private fun AddressField(browser: Browser, tab: BrowserTabSummary, onTyping: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    var address by remember(tab.id, tab.url) { mutableStateOf(tab.url) }
    var invalid by remember(tab.id, tab.url) { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    fun submit() {
        val url = runCatching { normalizeBrowserUrl(address) }.getOrNull()
        invalid = url == null
        if (url != null) {
            focus.clearFocus()
            address = url
            scope.launch { browser.navigateFromUi(tab.id, url) }
        }
    }
    BasicTextField(
        value = if (focused) address else compactUrl(address),
        onValueChange = { if (focused) { address = it; invalid = false } },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = if (invalid) colors.error else colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { submit() }),
        modifier = Modifier.fillMaxWidth()
            .semantics { contentDescription = if (invalid) "Address, not valid" else "Address" }
            .onFocusChanged { if (it.isFocused != focused) { focused = it.isFocused; onTyping(focused) } }
            .onPreviewKeyEvent {
                if (it.key == Key.Enter || it.key == Key.NumPadEnter) {
                    if (it.type == KeyEventType.KeyUp) submit()
                    true
                } else false
            },
        // The whole pill is the target.
        decorationBox = { field -> Box(Modifier.fillMaxWidth().heightIn(min = TouchMin), contentAlignment = Alignment.CenterStart) { field() } },
    )
}

internal fun normalizeBrowserUrl(input: String): String {
    val value = input.trim()
    val hostPort = Regex("""(?:localhost|[^/:?#]+[.][^/:?#]+):[0-9]+([/?#].*)?""").matches(value)
    val scheme = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*:""").containsMatchIn(value)
    return validateHttpUrl(if (scheme && !hostPort) value else "https://$value")
}

@Composable
private fun BrowserViewport(browser: Browser, tab: BrowserTabSummary) {
    val context = LocalContext.current
    val container = remember(context) { FrameLayout(context) }
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    fun complete(uris: Array<Uri>?) {
        val callback = pending
        pending = null
        callback?.onReceiveValue(uris)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        complete(WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data))
    }
    val ownerChrome = remember(launcher) {
        object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>,
                                           params: FileChooserParams): Boolean {
                if (pending != null) {
                    callback.onReceiveValue(null)
                    return true
                }
                pending = callback
                try {
                    launcher.launch(params.createIntent())
                } catch (_: Exception) {
                    complete(null)
                }
                return true
            }
        }
    }
    DisposableEffect(tab.ownerControl) { onDispose { complete(null) } }
    AndroidView(factory = { container }, modifier = Modifier.fillMaxSize()) {
        it.descendantFocusability = if (tab.ownerControl) ViewGroup.FOCUS_AFTER_DESCENDANTS else ViewGroup.FOCUS_BLOCK_DESCENDANTS
        it.importantForAutofill = if (tab.ownerControl) View.IMPORTANT_FOR_AUTOFILL_YES
            else View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        it.importantForAccessibility = if (tab.ownerControl) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (!tab.ownerControl) it.clearFocus()
    }
    // Stop also runs when the owner switches to an authenticator. Only move the view.
    LifecycleStartEffect(tab.id, container) {
        scope.launch(Dispatchers.Main.immediate) { browser.attachToUi(tab.id, context, container, ownerChrome) }
        onStopOrDispose {
            scope.launch(NonCancellable + Dispatchers.Main.immediate) { browser.detachFromUi(tab.id, container) }
        }
    }
    if (!tab.ownerControl) {
        Box(Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent().changes.forEach { it.consume() }
            }
        })
    }
}
