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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.helm.Agent
import dev.mandel.layer.helm.ChatDetail
import dev.mandel.layer.helm.DetailBar
import dev.mandel.layer.helm.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch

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
        val subtitle = tab?.let { if (it.ephemeral) "Ephemeral · ${it.hostOrTitle}" else it.hostOrTitle }
        DetailBar("Browser", gutter, subtitle, back, primary = {
            if (tab != null && !tab.crashed) {
                FilledTonalButton({
                    scope.launch {
                        if (tab.ownerControl) browser.returnToAgent(tab.id) else browser.takeControl(tab.id)
                    }
                }) { Text(if (tab.ownerControl) "Return to agent" else "Take control") }
            }
        })
        if (tab == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("No browser tabs open") }
            return@Column
        }
        if (!tab.crashed && !tab.handoffReason.isNullOrBlank()) {
            Column(Modifier.fillMaxWidth().background(colors.secondaryContainer)
                .padding(horizontal = gutter).padding(top = 8.dp)) {
                Text("Helm needs you: ${tab.handoffReason}", style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSecondaryContainer)
                TextButton({ scope.launch { browser.returnToAgent(tab.id) } }, Modifier.align(Alignment.End)) {
                    Text("Done · Return to agent")
                }
            }
        }
        if (tabs.size > 1) {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = gutter),
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (item in tabs) key(item.id) {
                    Surface(selected = item.id == tab.id, onClick = { selected = item.id }, shape = MaterialTheme.shapes.large,
                        color = if (item.id == tab.id) colors.secondaryContainer else colors.surfaceContainer) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(item.hostOrTitle, Modifier.padding(start = 12.dp).widthIn(max = 144.dp),
                                style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (item.ephemeral) Badge(Modifier.padding(start = 6.dp)) { Text("Guest") }
                            LayerIconButton(LayerIcons.Close, "Close ${item.hostOrTitle}",
                                { scope.launch { browser.closeTab(item.id) } })
                        }
                    }
                }
            }
        }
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
                BrowserNavigation(browser, tab)
                Box(Modifier.weight(1f).fillMaxWidth()) { BrowserViewport(browser, tab) }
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
private fun BrowserNavigation(browser: Browser, tab: BrowserTabSummary) {
    val scope = rememberCoroutineScope()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (tab.ownerControl) {
            IconButton({ scope.launch { browser.goBackFromUi(tab.id) } }, enabled = tab.canGoBack) {
                Icon(painterResource(R.drawable.ic_helm_prev), "Back")
            }
            IconButton({ scope.launch { browser.goForwardFromUi(tab.id) } }, enabled = tab.canGoForward) {
                Icon(painterResource(R.drawable.ic_helm_next), "Forward")
            }
            LayerIconButton(LayerIcons.Refresh, "Reload", { scope.launch { browser.reloadFromUi(tab.id) } })
            var address by remember(tab.url) { mutableStateOf(tab.url) }
            var invalid by remember(tab.url) { mutableStateOf(false) }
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
            TextField(address, { address = it; invalid = false }, Modifier.weight(1f).onPreviewKeyEvent {
                if (it.key == Key.Enter || it.key == Key.NumPadEnter) {
                    if (it.type == KeyEventType.KeyUp) submit()
                    true
                } else false
            }, singleLine = true, isError = invalid, textStyle = MaterialTheme.typography.bodySmall,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { submit() }))
        } else {
            Text(tab.url, Modifier.weight(1f).padding(start = 16.dp), style = MaterialTheme.typography.bodySmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        LayerIconButton(LayerIcons.Close, "Close tab", { scope.launch { browser.closeTab(tab.id) } })
    }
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
