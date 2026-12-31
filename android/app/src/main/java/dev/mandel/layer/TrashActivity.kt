package dev.mandel.layer

import dev.mandel.layer.client.feedback.ShakeFeedback
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dev.mandel.layer.ui.BusyLine
import dev.mandel.layer.ui.LayerTheme
import dev.mandel.layer.ui.LayerTopBar
import dev.mandel.layer.ui.TileShape
import dev.mandel.layer.ui.formatRelativeTime
import dev.mandel.layer.ui.screenGutter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Trash for every layer app: deleted records, newest first, with Restore and
 * Delete forever; Empty erases all shown. Apps open it filtered to their own
 * collections (extra "colls", comma-separated). Restores and erasures sync to
 * every device like any other change.
 */
class TrashActivity : ComponentActivity() {
    private var items by mutableStateOf<List<Trash.Item>?>(null)
    private var loading by mutableStateOf(true)
    private var error by mutableStateOf<String?>(null)
    private val colls get() = intent.getStringExtra("colls")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val io = Dispatchers.IO.limitedParallelism(1)

    /**
     * The app that opened Trash, verified by the platform (Android 14+, when the
     * app shares its identity: LayerClient.openTrash does). It sees only what
     * it may read. Opened from the layer app itself: everything. Unknown
     * caller: nothing ("~" matches no principal).
     */
    private val viewer: String? by lazy {
        val from = if (Build.VERSION.SDK_INT >= 34) launchedFromPackage else null
        when (from) {
            packageName -> null
            null -> "~"
            else -> from.also { Layer.declareFrom(it) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        ShakeFeedback.attach(this, "Layer") { "Trash" }
        Layer.init(this)
        setContent { LayerTheme { Screen() } }
    }

    override fun onResume() {
        super.onResume()
        runSerialized(null)
    }

    private fun runSerialized(action: (() -> Unit)?) {
        loading = true
        lifecycleScope.launch {
            val (actionErr, listResult) = withContext(io) {
                val aErr = action?.let { runCatching(it).exceptionOrNull() }
                val res = runCatching { Trash.items(colls, viewer) }
                aErr to res
            }
            loading = false
            listResult.onSuccess { items = it }
            error = when {
                actionErr != null -> "Couldn't complete that action. Try again."
                listResult.isFailure -> "Couldn't load deleted items. Try again."
                action == null -> null
                else -> error
            }
        }
    }

    @Composable
    private fun Screen() {
        var confirmEmpty by remember { mutableStateOf(false) }
        var confirmErase by remember { mutableStateOf<Trash.Item?>(null) }
        val scheme = MaterialTheme.colorScheme
        val nowMs = System.currentTimeMillis()
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val apps = items.orEmpty().map { it.app }.distinct()
        val subtitle = if (colls != null && apps.size == 1) apps[0] else null

        Surface(Modifier.fillMaxSize(), color = scheme.background) {
            BoxWithConstraints(
                Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
            ) {
                val gutter = screenGutter(maxWidth)
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    LayerTopBar(
                        title = "Trash",
                        subtitle = subtitle,
                        gutter = gutter,
                        leadingIcon = R.drawable.pl_door_back,
                        leadingDescription = "Back",
                        onLeadingClick = ::finish,
                        trailing = if (!items.isNullOrEmpty()) {
                            {
                                TextButton(
                                    onClick = { confirmEmpty = true },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Text("Empty") }
                            }
                        } else null,
                    )
                    BusyLine(loading)

                    error?.let { err ->
                        Surface(
                            color = scheme.errorContainer,
                            shape = TileShape,
                            modifier = Modifier
                                .widthIn(max = 560.dp + gutter * 2)
                                .fillMaxWidth()
                                .padding(horizontal = gutter, vertical = 8.dp),
                        ) {
                            Row(
                                Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(err, style = MaterialTheme.typography.bodyMedium, color = scheme.onErrorContainer, modifier = Modifier.weight(1f))
                                TextButton(
                                    onClick = { error = null },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                    colors = ButtonDefaults.textButtonColors(contentColor = scheme.onErrorContainer),
                                ) { Text("Dismiss") }
                            }
                        }
                    }

                    val list = items
                    when {
                        list == null -> Spacer(Modifier.weight(1f))
                        list.isEmpty() -> Box(
                            Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(horizontal = 32.dp, vertical = 24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "Nothing here. Deleted items stay for 30 days, then they're erased.",
                                style = MaterialTheme.typography.bodyLarge,
                                color = scheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                        else -> LazyColumn(
                            Modifier
                                .weight(1f)
                                .widthIn(max = 560.dp + gutter * 2)
                                .fillMaxWidth(),
                            contentPadding = PaddingValues(bottom = navBottom + 24.dp),
                        ) {
                            items(list, key = { it.coll + "/" + it.id }) { item ->
                                TrashRow(
                                    item = item,
                                    gutter = gutter,
                                    nowMs = nowMs,
                                    onRestore = { runSerialized { Trash.restore(item) } },
                                    onRequestErase = { confirmErase = item },
                                )
                            }
                            item(key = "footer") {
                                Text(
                                    "Deleted items are erased automatically after 30 days, on every device.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = gutter, vertical = 16.dp),
                                )
                            }
                        }
                    }
                }
            }

            if (confirmEmpty) {
                AlertDialog(
                    onDismissRequest = { confirmEmpty = false },
                    title = { Text("Empty trash?") },
                    text = { Text("${items.orEmpty().size} items will be erased on every device. This can't be undone.") },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                confirmEmpty = false
                                val all = items.orEmpty()
                                runSerialized { Trash.eraseAll(all) }
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text("Empty", color = scheme.error) }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmEmpty = false }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("Cancel")
                        }
                    },
                )
            }

            confirmErase?.let { target ->
                AlertDialog(
                    onDismissRequest = { confirmErase = null },
                    title = { Text("Delete forever?") },
                    text = { Text("“${target.title}” will be erased on every device. This can't be undone.") },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                confirmErase = null
                                runSerialized { Trash.erase(target) }
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text("Delete", color = scheme.error) }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmErase = null }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("Cancel")
                        }
                    },
                )
            }
        }
    }

    @Composable
    private fun TrashRow(
        item: Trash.Item,
        gutter: Dp,
        nowMs: Long,
        onRestore: () -> Unit,
        onRequestErase: () -> Unit,
    ) {
        val showApp = colls == null
        val scheme = MaterialTheme.colorScheme
        Column {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = gutter, end = (gutter - 12.dp).coerceAtLeast(4.dp), top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(item.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val detail = listOfNotNull(
                        item.subtitle.ifEmpty { null },
                        if (showApp) item.app else null,
                        "deleted " + formatRelativeTime(nowMs, item.deletedAt),
                    ).joinToString(" · ")
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        color = scheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(4.dp))
                TextButton(onClick = onRestore, modifier = Modifier.heightIn(min = 48.dp)) { Text("Restore") }
                IconButton(onClick = onRequestErase, modifier = Modifier.size(48.dp)) {
                    Icon(
                        painterResource(R.drawable.pl_trash),
                        contentDescription = "Delete ${item.title} forever",
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = gutter),
                color = scheme.outlineVariant.copy(alpha = 0.5f),
            )
        }
    }
}
