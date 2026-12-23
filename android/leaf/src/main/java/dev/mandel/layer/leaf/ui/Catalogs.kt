package dev.mandel.layer.leaf.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.*
import dev.mandel.layer.leaf.LeafController
import dev.mandel.layer.leaf.catalog.*
import dev.mandel.layer.leaf.db.*
import java.util.UUID
import kotlinx.coroutines.*

private data class Screen(val url: String, val page: CatalogPage)

@Composable
fun Catalogs(c: LeafController, close: () -> Unit) {
    val context = LocalContext.current
    val catalog = remember { Catalog(c) }
    val changes by c.db.changes.collectAsState()
    val sources by produceState(defaults, changes) { value = withContext(Dispatchers.IO) { catalog.sources() } }
    val transfer by c.transfer.collectAsState()
    val scope = rememberCoroutineScope()
    var current by remember { mutableStateOf<Source?>(null) }
    var connection by remember { mutableStateOf<Connection?>(null) }
    var selected by remember { mutableStateOf<Entry?>(null) }
    var setup by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(listOf<Screen>()) }
    var task by remember { mutableStateOf<Job?>(null) }
    var issue by remember { mutableStateOf("") }
    val screen = history.lastOrNull()
    val source = current
    fun back() {
        issue = ""
        when {
            task != null -> { task?.cancel(); task = null }
            setup -> setup = false
            selected != null -> selected = null
            history.size > 1 -> history = history.dropLast(1)
            current != null -> { history = emptyList(); current = null; connection = null }
            else -> close()
        }
    }
    BackHandler { back() }
    fun load(item: Source, conn: Connection? = null, link: String? = null, save: Boolean = false,
             share: Boolean = false, refresh: Boolean = false, query: String? = null) {
        if (task != null) return
        issue = ""
        current = item
        task = scope.launch {
            try {
                val auth = conn ?: withContext(Dispatchers.IO) { catalog.connect(item) }
                connection = auth
                if (auth == null) { setup = true; return@launch }
                val address = if (query == null) link ?: auth.url else withContext(Dispatchers.IO) {
                    catalog.search(screen!!.url, screen.page.search!!, auth, query)
                }
                if (!save && !refresh && history.any { it.url == address }) {
                    history = history.take(history.indexOfFirst { it.url == address } + 1)
                    return@launch
                }
                val result = withContext(Dispatchers.IO) {
                    val page = catalog.page(address, auth, refresh || save, !save)
                    if (save) catalog.save(item, auth, share)
                    page
                }
                selected = null
                setup = false
                val before = when { save -> emptyList(); refresh -> history.dropLast(1); else -> history }
                history = before + Screen(address, result)
            } catch (e: CancellationException) { throw e }
            catch (_: SignIn) { setup = true; issue = "Feed access required. Check your account." }
            catch (_: SlowDown) { issue = "Please wait a few seconds and retry." }
            catch (_: Exception) { issue = "Couldn’t load this feed. Check the HTTPS address or connection." }
            finally { if (task == coroutineContext[Job]) task = null }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val gutter = screenGutter(maxWidth)
        val wide = maxWidth >= TwoPaneMin
        val entry = selected
        Column(Modifier.fillMaxSize()) {
            LayerTopBar(screen?.page?.title ?: source?.name ?: "Catalogs", gutter,
                leadingIcon = LayerIcons.Back, leadingDescription = "Back", onLeadingClick = ::back, trailing = {
                    if (source == null) LayerIconButton(LayerIcons.Add, "Add catalog", {
                        current = Source(UUID.randomUUID().toString(), "", "")
                        setup = true
                    })
                    else {
                        if (screen != null) TextButton({ load(source, connection, screen.url, refresh = true) }) { Text("Refresh") }
                        LayerIconButton(LayerIcons.Settings, "Catalog details", { setup = true })
                    }
                })
            BusyLine(task != null)
            if (issue.isNotBlank() && !setup) Text(issue, Modifier.padding(gutter))
            if (task != null) TextButton(::back) { Text("Cancel") }
            if (source == null) {
                LazyColumn(Modifier.fillMaxWidth()) {
                    items(sources) { item ->
                        Column(Modifier.fillMaxWidth().clickable { load(item) }.padding(gutter)) {
                            Text(item.name, style = MaterialTheme.typography.titleMedium)
                            Text(if (item.id == "standard") "Feed access required" else item.origin,
                                style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            } else if (screen == null) {
                if (task == null) TextButton({ load(source) }) { Text("Connect this catalog") }
            } else key(screen.url) {
                val page = screen.page
                if (page.cached) Text("Saved feed · Refresh for updates", Modifier.padding(horizontal = gutter))
                if (page.search != null) {
                    var q by remember { mutableStateOf("") }
                    Row(Modifier.padding(horizontal = gutter), verticalAlignment = Alignment.CenterVertically) {
                        PillSearch(q, { q = it }, "Search catalog", Modifier.weight(1f))
                        TextButton({ load(source, connection, query = q) }, enabled = q.isNotBlank()) { Text("Search") }
                    }
                }
                Row {
                    LazyColumn(Modifier.weight(1f)) {
                        if (page.entries.isEmpty()) item { Text("No titles here.", Modifier.padding(gutter)) }
                        items(page.entries) { item ->
                            Row(Modifier.fillMaxWidth().clickable {
                                if (item.page != null) load(source, connection, item.page)
                                else selected = item
                            }.padding(horizontal = gutter, vertical = 12.dp)) {
                                if (item.cover != null) {
                                    val art by produceState<android.graphics.Bitmap?>(null, item.cover) {
                                        value = withContext(Dispatchers.IO) { catalog.cover(item.cover, connection!!) }
                                    }
                                    Box(Modifier.size(58.dp, 80.dp).padding(end = 10.dp)) {
                                        art?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize()) }
                                    }
                                }
                                Column {
                                    if (item.section.isNotBlank()) Text(item.section, style = MaterialTheme.typography.labelSmall)
                                    Text(item.title, style = MaterialTheme.typography.titleMedium, maxLines = 3)
                                    if (item.author.isNotBlank()) Text(item.author, style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                                    if (item.files.isNotEmpty()) Text(item.files.joinToString(" · ") { it.first },
                                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                        page.next?.let { next -> item { TextButton({ load(source, connection, next) }) { Text("Next page") } } }
                    }
                    if (entry != null) {
                        val detail: @Composable () -> Unit = {
                            Text(entry.title, style = MaterialTheme.typography.titleLarge)
                            Text(entry.author)
                            if (entry.files.isEmpty()) Text("No direct EPUB or PDF. Loans and protected books aren’t supported.")
                            entry.files.forEach { (format, link) ->
                                Text(secure(link).host, style = MaterialTheme.typography.labelSmall)
                                Button({
                                    catalog.download(link, entry.title, connection!!, source.id)
                                    selected = null
                                }, enabled = transfer == null) { Text("Download $format") }
                            }
                            Text(entry.description)
                        }
                        if (wide) Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(gutter),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) { detail() }
                        else Sheet("Book", { selected = null }) { detail() }
                    }
                }
            }
        }
    }
    if (source != null && setup) {
        val builtin = source in defaults
        var name by remember { mutableStateOf(source.name) }
        var url by remember { mutableStateOf(connection?.url ?: source.endpoint) }
        var user by remember { mutableStateOf(connection?.user.orEmpty()) }
        var password by remember { mutableStateOf(connection?.password.orEmpty()) }
        var share by remember { mutableStateOf(false) }
        fun dismiss() {
            task?.cancel()
            task = null
            setup = false
            issue = ""
            if (screen == null) { current = null; connection = null }
        }
        Sheet(if (source.name.isEmpty()) "Add catalog" else "Connect this catalog", ::dismiss) {
            if (issue.isNotBlank()) Text(issue)
            if (source.id == "standard") {
                Text("Use your eligible email address and leave the password empty.")
                TextButton({ context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://standardebooks.org/feeds"))) }) {
                    Text("Visit Standard Ebooks")
                }
            }
            if (!builtin) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                Text("Use Calibre-Web /opds or your personal Kavita link. Only the name and site sync by default.")
                OutlinedTextField(url, { url = it.trim() }, label = { Text("HTTPS feed URL") }, singleLine = true)
                if (publicUrl(url)) Toggle("Sync this public URL", share) { share = it }
            }
            OutlinedTextField(user, { user = it }, label = { Text("Username or email (optional)") }, singleLine = true)
            OutlinedTextField(password, { password = it }, label = { Text("Password") },
                visualTransformation = PasswordVisualTransformation(), singleLine = true)
            val valid = runCatching { secure(url) }.isSuccess
            Button({ load(source.copy(name = name), Connection(url, user, password), save = true, share = share) },
                enabled = valid && name.isNotBlank() && task == null) {
                Text(if (task != null) "Checking…" else if (source.name.isEmpty()) "Add" else "Connect")
            }
            if (!builtin && source.name.isNotEmpty()) TextButton({
                c.remove(Key(CATALOG, source.id))
                history = emptyList()
                current = null
                connection = null
                setup = false
            }) { Text("Remove catalog") }
        }
    }
}
