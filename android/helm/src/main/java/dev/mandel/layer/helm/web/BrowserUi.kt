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
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.helm.Agent
import dev.mandel.layer.helm.ChatDetail
import dev.mandel.layer.helm.DetailBar
import dev.mandel.layer.helm.R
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

@Composable
internal fun BrowserPane(agent: Agent, detail: ChatDetail.Browser, gutter: Dp, back: () -> Unit) {
    val browser = agent.browser
    val all by browser.tabs.collectAsState()
    val tabs = all.filter { it.chatId == detail.sourceChatId }
    var selected by rememberSaveable(detail) { mutableStateOf(detail.tabId) }
    val tab = tabs.find { it.id == selected } ?: tabs.firstOrNull { it.handoffReason != null }
        ?: tabs.firstOrNull { !it.crashed } ?: tabs.firstOrNull()
    LaunchedEffect(tab?.id) { selected = tab?.id }
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        if (tab == null) {
            DetailBar("Browser", gutter, null, back)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("No browser tabs open") }
            return@Column
        }
        // Compact single top bar: back + URL/nav controls + Take control / Done (+ close when single tab).
        BrowserTopBar(
            browser = browser,
            tab = tab,
            singleTab = tabs.size == 1,
            onBack = back,
        )
        if (!tab.crashed && tab.ephemeral && tab.ownerControl) {
            Row(
                Modifier.fillMaxWidth().background(colors.tertiaryContainer)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Guest tab — sign-ins won’t save when closed",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onTertiaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = {
                        scope.launch {
                            runCatching { browser.openInSavedBrowserFromUi(tab.id) }
                                .onSuccess { selected = it }
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.height(28.dp),
                ) { Text("Saved browser", style = MaterialTheme.typography.labelMedium) }
            }
        }
        if (!tab.crashed && !tab.handoffReason.isNullOrBlank()) {
            Row(
                Modifier.fillMaxWidth().background(colors.secondaryContainer)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Helm needs you: ${tab.handoffReason}",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSecondaryContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = { scope.launch { browser.returnToAgent(tab.id) } },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.height(28.dp),
                ) { Text("Done", style = MaterialTheme.typography.labelMedium) }
            }
        }
        if (tabs.size > 1) {
            Row(
                Modifier.fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (item in tabs) key(item.id) {
                    val active = item.id == tab.id
                    val label = compactTabLabel(item)
                    val shape = RoundedCornerShape(7.dp)
                    Row(
                        Modifier
                            .height(26.dp)
                            .clip(shape)
                            .background(if (active) colors.secondaryContainer else colors.surfaceContainerLow)
                            .clickable { selected = item.id }
                            .padding(start = 8.dp, end = if (active) 4.dp else 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (item.ephemeral) {
                            Text(
                                "Guest",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.primary,
                            )
                        }
                        Text(
                            label,
                            Modifier.widthIn(max = if (active) 160.dp else 116.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (active) {
                            Box(
                                Modifier
                                    .size(20.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable(role = Role.Button) { scope.launch { browser.closeTab(item.id) } }
                                    .semantics { contentDescription = "Close $label" },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painterResource(LayerIcons.Close),
                                    null,
                                    Modifier.size(13.dp),
                                    tint = colors.onSecondaryContainer,
                                )
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))
        key(tab.id) {
            if (tab.crashed) {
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
                                runCatching { browser.reopenFromUi(tab.id) }
                                    .onSuccess { selected = it }
                                    .onFailure { failed = true }
                                opening = false
                            }
                        }, enabled = !opening) { Text(if (opening) "Opening…" else "Reopen") }
                    }
                }
            } else {
                Box(Modifier.weight(1f).fillMaxWidth()) { BrowserViewport(browser, tab) }
            }
        }
    }
}

@Composable
private fun CompactChromeIcon(
    resId: Int,
    description: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .size(32.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(resId),
            null,
            Modifier.size(18.dp),
            tint = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.35f),
        )
    }
}

@Composable
private fun BrowserTopBar(
    browser: Browser,
    tab: BrowserTabSummary,
    singleTab: Boolean,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .height(42.dp)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        CompactChromeIcon(LayerIcons.Back, "Back", onClick = onBack)
        if (tab.ownerControl && !tab.crashed) {
            CompactChromeIcon(R.drawable.ic_helm_prev, "Back page", enabled = tab.canGoBack) {
                scope.launch { browser.goBackFromUi(tab.id) }
            }
            CompactChromeIcon(R.drawable.ic_helm_next, "Forward page", enabled = tab.canGoForward) {
                scope.launch { browser.goForwardFromUi(tab.id) }
            }
            CompactChromeIcon(LayerIcons.Refresh, "Reload") {
                scope.launch { browser.reloadFromUi(tab.id) }
            }
            var address by remember(tab.id, tab.url) { mutableStateOf(tab.url) }
            var invalid by remember(tab.id, tab.url) { mutableStateOf(false) }
            val focus = LocalFocusManager.current
            fun submit() {
                val url = runCatching { normalizeBrowserUrl(address) }.getOrNull()
                invalid = url == null
                if (url != null) {
                    focus.clearFocus()
                    address = url
                    scope.launch { browser.navigateFromUi(tab.id, url) }
                }
            }
            val fieldShape = RoundedCornerShape(8.dp)
            Box(
                Modifier
                    .weight(1f)
                    .height(30.dp)
                    .clip(fieldShape)
                    .background(colors.surfaceContainerHigh)
                    .then(if (invalid) Modifier.border(1.dp, colors.error, fieldShape) else Modifier)
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                BasicTextField(
                    value = address,
                    onValueChange = { address = it; invalid = false },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { submit() }),
                    modifier = Modifier.fillMaxWidth().onPreviewKeyEvent {
                        if (it.key == Key.Enter || it.key == Key.NumPadEnter) {
                            if (it.type == KeyEventType.KeyUp) submit()
                            true
                        } else false
                    },
                )
            }
        } else {
            Row(
                Modifier.weight(1f).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (tab.ephemeral) {
                    Text("Guest", style = MaterialTheme.typography.labelSmall, color = colors.primary)
                }
                Text(
                    compactUrl(tab.url).ifBlank { compactTabLabel(tab) },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!tab.crashed) {
            FilledTonalButton(
                onClick = {
                    scope.launch {
                        if (tab.ownerControl) browser.returnToAgent(tab.id) else browser.takeControl(tab.id)
                    }
                },
                modifier = Modifier.height(30.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
            ) {
                Text(
                    if (tab.ownerControl) "Return" else "Take control",
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
        if (singleTab) {
            CompactChromeIcon(LayerIcons.Close, "Close tab") {
                scope.launch { browser.closeTab(tab.id) }
            }
        }
    }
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
