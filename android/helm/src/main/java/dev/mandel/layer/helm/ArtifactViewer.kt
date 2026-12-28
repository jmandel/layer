package dev.mandel.layer.helm

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal val LocalOpenArtifact = compositionLocalOf<(ArtifactTarget) -> Unit> { {} }
internal data class ChartHost(
    val agent: Agent, val chat: Chat, val entry: Entry, val streaming: Boolean, val open: (ArtifactTarget) -> Unit,
)
internal val LocalChartHost = compositionLocalOf<ChartHost?> { null }

@Composable
private fun chartStyle(width: Float): ChartStyle {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val theme = remember(colors) {
        fun Color.hex() = "#%06x".format(toArgb() and 0xffffff)
        val dark = colors.surface.luminance() < 0.4
        val palette = listOf(colors.primary.hex(), colors.tertiary.hex(), colors.secondary.hex()) +
            if (dark) listOf("#f7bb73", "#87d4a0", "#ef94ae", "#8cc9fb")
            else listOf("#9b5400", "#21714b", "#af385b", "#1675ad")
        JSONObject().put("fg", colors.onSurface.hex()).put("muted", colors.onSurfaceVariant.hex())
            .put("accent", colors.primary.hex()).put("grid", colors.outlineVariant.hex())
            .put("dark", dark).put("palette", JSONArray(palette)).toString()
    }
    return ChartStyle(theme, (width.toInt() / 16 * 16).coerceIn(144, 1600), density.fontScale, density.density.coerceIn(2f, 3f))
}

@Composable
private fun TextPreview(title: String, text: String, copy: (String) -> Unit, dismiss: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(title) }, text = {
        SelectionContainer {
            Text(text, Modifier.verticalScroll(rememberScrollState()), fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = { TextButton({ copy(text) }) { Text("Copy") } },
        dismissButton = { TextButton(dismiss) { Text("Close") } })
}

@Composable
private fun ArtifactBar(
    title: String,
    subtitle: String,
    gutter: Dp,
    companion: Boolean,
    close: () -> Unit,
    actions: List<Pair<String, () -> Unit>> = emptyList(),
) {
    var menu by remember { mutableStateOf(false) }
    CutoutTopBar(
        title = title,
        gutter = gutter,
        subtitle = subtitle,
        leadingIcon = if (companion) null else LayerIcons.Back,
        leadingDescription = "Back",
        onLeadingClick = if (companion) null else close,
        trailing = if (!companion && actions.isEmpty()) null else {
            {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (actions.isNotEmpty()) Box {
                        LayerIconButton(LayerIcons.More, "More options", { menu = true })
                        DropdownMenu(menu, { menu = false }) {
                            actions.forEach { (label, action) ->
                                DropdownMenuItem({ Text(label) }, { menu = false; action() })
                            }
                        }
                    }
                    if (companion) LayerIconButton(LayerIcons.Close, "Close", close)
                }
            }
        },
    )
    HorizontalDivider()
}

@Composable
internal fun ArtifactDestination(
    agent: Agent, host: Host, target: ArtifactTarget, gutter: Dp, companion: Boolean,
    modifier: Modifier, onClose: () -> Unit,
) = key(target) {
    BackHandler(onBack = onClose)
    var loading by remember { mutableStateOf(true) }
    val chat by produceState<Chat?>(null, target) {
        value = withContext(Dispatchers.IO) {
            agent.chat(when (target) {
                is ArtifactTarget.Html -> target.chatId
                is ArtifactTarget.LinuxHtml -> target.chatId
                is ArtifactTarget.Chart -> target.chatId
            })
        }
        loading = false
    }
    Surface(modifier) {
        Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth()) else when (target) {
                is ArtifactTarget.Html -> {
                    val file = chat?.path?.flatMap { it.files }?.find {
                        it.id == target.fileId && it.purpose != FilePurpose.CHART_DATA &&
                            runCatching { artifactOrigin(it.id) }.isSuccess &&
                            (it.isHtml || resolvedMime(it, agent.chats.attachment(it.id)) == "text/html")
                    }
                    if (file != null) key(file.id) { HtmlArtifactWebView(agent, host, file, gutter, companion, onClose) }
                    else ArtifactBar("HTML", "File unavailable", gutter, companion, onClose)
                }
                is ArtifactTarget.LinuxHtml -> {
                    val staged by produceState<Result<java.io.File>?>(null, target) {
                        value = runCatching { agent.materializeLinuxFile(target.chatId, target.relativePath) }
                    }
                    val disk = staged?.getOrNull()
                    val name = target.relativePath.substringAfterLast('/')
                    when {
                        staged == null -> {
                            ArtifactBar(name, "Loading from Linux…", gutter, companion, onClose)
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                        disk != null -> key(disk.path) {
                            LinuxHtmlWebView(host, name, disk, gutter, companion, onClose)
                        }
                        else -> ArtifactBar(name, staged?.exceptionOrNull()?.message ?: "File unavailable", gutter, companion, onClose)
                    }
                }
                is ArtifactTarget.Chart -> {
                    val entry = chat?.path?.find { it.id == target.entryId && it.kind == Entry.Kind.SAY }
                    val block = remember(entry) { entry?.let { parseMarkdown(it.text).getOrNull(target.blockIndex) as? Block.Code } }
                    if (entry != null && block != null && block.closed && isVegaLiteLanguage(block.language))
                        ExpandedChart(agent, host, requireNotNull(chat), entry, block.text, gutter, companion, onClose)
                    else ArtifactBar("Chart", "Chart unavailable", gutter, companion, onClose)
                }
            }
        }
    }
}

@Composable
private fun ReloadNotice(message: String, reload: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        Text(message)
        TextButton(reload) { Text("Reload") }
    }
}

@Composable
private fun HtmlArtifactWebView(agent: Agent, host: Host, file: Attached, gutter: Dp, companion: Boolean, close: () -> Unit) {
    val context = LocalContext.current
    var reload by remember { mutableIntStateOf(0) }
    var source by remember { mutableStateOf(false) }
    ArtifactBar(file.displayTitle, "Interactive HTML · Offline", gutter, companion, close, listOf(
        "Reload" to { reload++ },
        "View source" to { source = true },
        "Save to Downloads" to { saveToDownloads(context, agent.chats, file) },
        "Share" to { shareFile(context, agent.chats, file) },
        "Open in another app" to { openExternalFile(context, agent.chats, file) },
    ))
    if (source) {
        val body by produceState("Loading…") {
            value = withContext(Dispatchers.IO) {
                runCatching { agent.preview(file).read() }.getOrDefault("File unavailable")
            }
        }
        TextPreview("HTML source · first 64 KiB", body, host.copy) { source = false }
    }
    SandboxedHtmlBody(artifactOrigin(file.id), agent.chats.attachment(file.id), reload) { reload++ }
}

@Composable
private fun LinuxHtmlWebView(host: Host, name: String, disk: java.io.File, gutter: Dp, companion: Boolean, close: () -> Unit) {
    val context = LocalContext.current
    var reload by remember { mutableIntStateOf(0) }
    var source by remember { mutableStateOf(false) }
    val originId = remember(disk.path) {
        "lx" + java.security.MessageDigest.getInstance("SHA-256").digest(disk.path.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    }
    ArtifactBar(name, "Interactive HTML · Offline", gutter, companion, close, listOf(
        "Reload" to { reload++ },
        "View source" to { source = true },
        "Save to Downloads" to { saveToDownloads(context, name, "text/html") { out -> disk.inputStream().use { it.copyTo(out) } } },
        "Share" to { openStagedFile(context, disk, name, "text/html", Intent.ACTION_SEND) },
        "Open in another app" to { openStagedFile(context, disk, name, "text/html", Intent.ACTION_VIEW) },
    ))
    if (source) {
        val body by produceState("Loading…") {
            value = withContext(Dispatchers.IO) {
                runCatching { disk.inputStream().use { it.readNBytes(65536).decodeToString() } }.getOrDefault("File unavailable")
            }
        }
        TextPreview("HTML source · first 64 KiB", body, host.copy) { source = false }
    }
    SandboxedHtmlBody(artifactOrigin(originId), disk, reload) { reload++ }
}

@Composable
private fun SandboxedHtmlBody(origin: String, disk: java.io.File, reload: Int, onReload: () -> Unit) {
    val context = LocalContext.current
    key(reload) {
        var link by remember { mutableStateOf<Pair<String, String>?>(null) }
        var failed by remember { mutableStateOf(false) }
        if (failed) ReloadNotice("The page stopped responding.", onReload)
        else AndroidView(factory = {
            sandboxWebView(it, origin, disk,
                external = { domain, url -> if (link == null) link = domain to url },
                gone = { failed = true; link = null })
        }, modifier = Modifier.fillMaxSize(), onRelease = { it.destroy() })
        link?.let { (domain, url) ->
            AlertDialog(onDismissRequest = { link = null }, title = { Text("Open $domain in browser?") },
                text = { Text(url, Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = { TextButton({
                    link = null
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
                        .onFailure { Toast.makeText(context, "Couldn’t open link", Toast.LENGTH_SHORT).show() }
                }) { Text("Open") } },
                dismissButton = { TextButton({ link = null }) { Text("Cancel") } })
        }
    }
}

@Composable
internal fun VegaChartCard(raw: String, blockIndex: Int, closed: Boolean, onCopy: (String) -> Unit) {
    val host = LocalChartHost.current ?: return
    val summary = remember(raw, closed) { if (closed) extractVegaSummary(raw) else "Chart" }
    var spec by remember { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val style = chartStyle(maxWidth.value - 24)
        var result by remember(raw, style) { mutableStateOf<Result<Bitmap>?>(null) }
        LaunchedEffect(raw, closed, host.entry.files, style) {
            if (!closed) return@LaunchedEffect
            val startedAt = android.os.SystemClock.elapsedRealtime()
            val rendered = runCatching {
                val chart = withContext(Dispatchers.IO) { host.agent.resolveChart(host.chat, host.entry, raw).getOrThrow() }
                host.agent.chartRenderer.render(chart, style)
            }
            ensureActive()
            val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
            android.util.Log.d("HelmChart", "chart[$blockIndex] ${if (rendered.isSuccess) "ok" else "err"} in ${elapsed}ms (streaming=${host.streaming})")
            result = rendered
        }
        val bitmap = result?.getOrNull()
        val scheme = MaterialTheme.colorScheme
        Card(
            onClick = { host.open(ArtifactTarget.Chart(host.chat.id, host.entry.id, blockIndex)) },
            enabled = bitmap != null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(summary, style = MaterialTheme.typography.labelLarge)
                when {
                    bitmap != null -> {
                        Image(bitmap.asImageBitmap(), summary, Modifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height))
                        Text("Vega-Lite · Tap to interact", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    }
                    !closed -> {
                        Row(
                            Modifier.fillMaxWidth().height(120.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("Writing chart spec…", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                        }
                    }
                    result == null -> {
                        Row(
                            Modifier.fillMaxWidth().height(160.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("Rendering chart…", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                        }
                    }
                    else -> {
                        Text(
                            result?.exceptionOrNull()?.message?.take(180) ?: "Couldn’t draw chart.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.error,
                        )
                        TextButton({ spec = true }) { Text("View spec") }
                    }
                }
            }
        }
    }
    if (spec) TextPreview("Vega-Lite spec", raw, onCopy) { spec = false }
}

@Composable
private fun ExpandedChart(agent: Agent, host: Host, chat: Chat, entry: Entry, raw: String, gutter: Dp, companion: Boolean, close: () -> Unit) {
    val context = LocalContext.current
    val resolved by produceState<Result<ResolvedChartSpec>?>(null) {
        value = withContext(Dispatchers.IO) { agent.resolveChart(chat, entry, raw) }
    }
    val chart = resolved?.getOrNull()
    var data by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val style = chartStyle(maxWidth.value)
        Column {
            ArtifactBar(extractVegaSummary(raw), "Vega-Lite · Interactive", gutter, companion, close, if (chart == null) emptyList() else listOf(
                "View data" to { data = true },
                "Copy spec" to { host.copy(raw) },
                "Save PNG to Downloads" to {
                    saveToDownloads(context, "chart.png", "image/png") { out ->
                        check(agent.chartRenderer.render(chart, style).compress(Bitmap.CompressFormat.PNG, 100, out))
                    }
                },
            ))
            if (chart != null) key(reload) {
                var error by remember { mutableStateOf<String?>(null) }
                if (error != null) ReloadNotice(requireNotNull(error)) { reload++ }
                else {
                    val page = remember { ChartPage(context) { error = it } }
                    AndroidView(factory = { page.view }, modifier = Modifier.fillMaxSize(), onRelease = { page.destroy() })
                    LaunchedEffect(style) {
                        delay(100)
                        runCatching {
                            page.interactive(withContext(Dispatchers.Default) { style.payload(chart) })
                        }.onFailure {
                            ensureActive()
                            error = it.message ?: "Couldn’t load chart."
                        }
                    }
                }
            } else Text(resolved?.exceptionOrNull()?.message ?: "Loading…", Modifier.padding(16.dp))
        }
    }
    if (data) {
        val preview = remember(chart) { chart?.dataPreview().orEmpty() }
        TextPreview("Chart data", preview, host.copy) { data = false }
    }
}
