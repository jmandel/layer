package dev.mandel.layer.pass

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.BusyLine
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.PillSearch
import dev.mandel.layer.design.ScrollAwayScaffold
import dev.mandel.layer.design.SectionTitle
import dev.mandel.layer.pass.MainActivity.Screen
import dev.mandel.layer.vault.AccessCard
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
private fun rememberResults(snapshot: Vault.Snapshot?, term: String): Results? {
    if (snapshot == null) return null
    val all = remember(snapshot) { Results("", snapshot.sections) }
    if (term.isEmpty()) return all
    // Small metadata-only searches can paint their first match with the keystroke.
    if (snapshot.entries.size <= 64) return remember(snapshot, term) { searchResults(snapshot.entries, term) }
    val filtered by produceState(all, snapshot, term) {
        value = withContext(Dispatchers.Default) { searchResults(snapshot.entries, term) }
    }
    return filtered
}

@Composable
internal fun ListPane(
    act: PassHost, query: String, onQuery: (String) -> Unit, browse: LazyListState, search: LazyListState,
    go: (Screen) -> Unit, gutter: Dp, split: Boolean, modifier: Modifier,
) {
    val snapshot = act.snapshot
    val entries = snapshot?.entries.orEmpty()
    val term = query.trim()
    val shown = rememberResults(snapshot, term)
    val state = when {
        shown == null -> rememberLazyListState()
        shown.term.isEmpty() -> browse
        else -> search
    }
    var focused by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    fun clear() { focus.clearFocus(); onQuery("") }
    BackHandler(focused || (act.screen == Screen.List && query.isNotEmpty())) { clear() }
    val selected = when (val s = act.screen) {
        is Screen.View -> s.id
        is Screen.Edit -> s.id
        else -> null
    }
    val canAdd = snapshot?.access?.mine != null
    val add = { focus.clearFocus(); go(Screen.Edit(null)) }
    val showLock = act.unlocked && LocalDensity.current.fontScale <= 1.3f
    val stale = act.syncStatus?.takeIf { it.stale(System.currentTimeMillis()) }
    ScrollAwayScaffold(
        state, modifier.fillMaxHeight().navigationBarsPadding().imePadding(),
        pinned = focused || query.isNotEmpty(),
        header = {
            Column {
                Row(
                    Modifier.fillMaxWidth().padding(start = gutter, end = gutter - 12.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PillSearch(query, onQuery, "Search entries", Modifier.weight(1f).onFocusChanged { focused = it.hasFocus },
                        trailing = if (canAdd) ({ LayerIconButton(LayerIcons.Add, "New entry", add) }) else null)
                    if (showLock) LayerIconButton(LayerIcons.Lock, "Lock now", act::lock)
                    Overflow(act, showLock, go)
                }
                val slow by produceState(false, act.refreshing) {
                    value = false
                    if (act.refreshing) { delay(120); value = true }
                }
                BusyLine(snapshot != null && slow)
            }
        },
    ) { top ->
        LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(top = top, bottom = 24.dp)) {
            item("mode") { TestLabel(Modifier.padding(horizontal = gutter, vertical = 4.dp)) }
            if (snapshot != null && act.loadError != null) item("retry") {
                TextButton(act::refresh, Modifier.padding(horizontal = gutter - 8.dp)) { Text("Couldn’t refresh · Try again") }
            } else if (stale != null) item("offline") {
                val last = if (stale.lastOkAt == 0L) "never" else DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(stale.lastOkAt))
                Text("Offline · last synced $last", Modifier.padding(horizontal = gutter, vertical = 4.dp),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (snapshot != null) item("access") { AccessCard(act.access, onCreate = { act.access.createVault() }, gutter = gutter) }
            when {
                snapshot == null && act.loadError != null -> item("failed") {
                    Notice(LayerIcons.LayerMark, "Can’t reach Layer", "Check that Layer is installed and set up.",
                        Modifier.fillParentMaxHeight(0.65f), "Try again" to act::refresh)
                }
                snapshot == null || shown == null -> item("loading") {
                    val slow by produceState(false) { delay(120); value = true }
                    if (slow) Box(Modifier.fillMaxWidth().fillParentMaxHeight(0.65f), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                entries.isEmpty() -> if (canAdd && !act.refreshing) item("empty") {
                    Notice(LayerIcons.Key, "No entries yet", "Add an entry or choose Add sample entries from More.",
                        Modifier.fillParentMaxHeight(0.65f), "Add entry" to add)
                }
                shown.groups.all { it.entries.isEmpty() } && shown.term == term -> item("none") {
                    Notice(LayerIcons.Search, "No matching entries", "Try another name, folder or website.",
                        Modifier.fillParentMaxHeight(0.65f), "Clear search" to { clear() })
                }
                else -> for (folder in shown.groups) {
                    if (folder.name.isNotEmpty()) item("folder-" + folder.name) {
                        SectionTitle(folder.name, Modifier.padding(start = gutter, end = gutter, top = 20.dp, bottom = 4.dp))
                    }
                    items(folder.entries, key = { "entry-" + it.id }) { e ->
                        Box(Modifier.padding(horizontal = gutter - 8.dp)) {
                            EntryRow(e, shown.term, split && selected == e.id) {
                                focus.clearFocus()
                                if (selected != e.id) go(Screen.View(e.id))
                            }
                        }
                    }
                }
            }
        }
    }
}
