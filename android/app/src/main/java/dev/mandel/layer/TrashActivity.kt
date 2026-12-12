package dev.mandel.layer

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.concurrent.thread

/**
 * Trash for every layer app: deleted records, newest first, with Restore and
 * Delete forever; Empty erases all shown. Apps open it filtered to their own
 * collections (extra "colls", comma-separated). Restores and erasures sync to
 * every device like any other change.
 */
class TrashActivity : ComponentActivity() {
    private var items by mutableStateOf<List<Trash.Item>?>(null)
    private var error by mutableStateOf<String?>(null)
    private val colls get() = intent.getStringExtra("colls")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()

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
        Layer.init(this)
        setContent { Screen() }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() = thread {
        runCatching { Trash.items(colls, viewer) }
            .onSuccess { runOnUiThread { items = it; error = null } }
            .onFailure { e -> runOnUiThread { error = e.message } }
    }

    private fun act(f: () -> Unit) = thread {
        runCatching(f).onFailure { e -> runOnUiThread { error = e.message } }
        reload()
    }

    @Composable
    private fun Screen() {
        val dark = isSystemInDarkTheme()
        val ctx = LocalContext.current
        val scheme = when {
            Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
            dark -> darkColorScheme()
            else -> lightColorScheme()
        }
        var confirmEmpty by remember { mutableStateOf(false) }
        MaterialTheme(colorScheme = scheme) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(Modifier.statusBarsPadding()) {
                    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Trash", style = MaterialTheme.typography.headlineSmall)
                            val apps = items.orEmpty().map { it.app }.distinct()
                            if (colls != null && apps.size == 1) Text(apps[0], style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (!items.isNullOrEmpty()) TextButton(onClick = { confirmEmpty = true }) { Text("Empty") }
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 20.dp)) }
                    val list = items
                    when {
                        list == null -> {}
                        list.isEmpty() -> Text(
                            "Nothing here. Deleted items stay for 30 days, then they're erased.",
                            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(20.dp),
                        )
                        else -> LazyColumn(Modifier.navigationBarsPadding(), contentPadding = PaddingValues(bottom = 16.dp)) {
                            items(list, key = { it.coll + "/" + it.id }) { item -> Row(item) }
                            item {
                                Text(
                                    "Deleted items are erased automatically after 30 days, on every device.",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(20.dp),
                                )
                            }
                        }
                    }
                }
                if (confirmEmpty) AlertDialog(
                    onDismissRequest = { confirmEmpty = false },
                    title = { Text("Empty trash?") },
                    text = { Text("${items.orEmpty().size} items will be erased on every device. This can't be undone.") },
                    confirmButton = {
                        TextButton(onClick = { confirmEmpty = false; val all = items.orEmpty(); act { Trash.eraseAll(all) } }) {
                            Text("Empty", color = MaterialTheme.colorScheme.error)
                        }
                    },
                    dismissButton = { TextButton(onClick = { confirmEmpty = false }) { Text("Cancel") } },
                )
            }
        }
    }

    @Composable
    private fun Row(item: Trash.Item) {
        val showApp = colls == null
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(item.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val detail = listOfNotNull(
                        item.subtitle.ifEmpty { null },
                        if (showApp) item.app else null,
                        "deleted " + ago(item.deletedAt),
                    ).joinToString(" · ")
                    Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.width(4.dp))
                TextButton(onClick = { act { Trash.restore(item) } }) { Text("Restore") }
                IconButton(onClick = { act { Trash.erase(item) } }) {
                    Icon(Icons.Filled.Delete, "Delete ${item.title} forever", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            HorizontalDivider()
        }
    }

    private fun ago(t: Long): String {
        val m = (System.currentTimeMillis() - t) / 60_000
        return when {
            m < 1 -> "just now"
            m < 60 -> "$m min ago"
            m < 48 * 60 -> "${m / 60} h ago"
            else -> "${m / 60 / 24} days ago"
        }
    }
}
