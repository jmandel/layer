package dev.mandel.layer

import dev.mandel.layer.client.feedback.ShakeFeedback
import dev.mandel.layer.appapi.*
import dev.mandel.layer.client.appapi.AppApiAccess
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import android.app.NotificationChannel
import android.provider.Settings
import android.content.ComponentName
import dev.mandel.layer.notifications.Broker
import dev.mandel.layer.notifications.CLIENT
import dev.mandel.layer.notifications.LayerNotificationListener
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dev.mandel.layer.ui.BusyLine
import dev.mandel.layer.ui.LayerTheme
import dev.mandel.layer.ui.LayerTopBar
import dev.mandel.layer.ui.SectionTitle
import dev.mandel.layer.ui.TileShape
import dev.mandel.layer.ui.formatRelativeTime
import dev.mandel.layer.ui.screenGutter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Apps with access": what each app may read and write on this phone
 * (core/access), pending requests to allow or deny, grants to revoke, and
 * the local access log. Only the owner, in the layer app, changes the policy.
 *
 * The access store, its JSON and the PackageManager (labels, installed?) are
 * only touched on a background thread; the list composes from an immutable
 * [AccessScreen], so scrolling does no IPC or parsing.
 */
class AccessActivity : ComponentActivity() {
    private var screen by mutableStateOf<AccessScreen?>(null)
    private var loading by mutableStateOf(true)
    private var errorText by mutableStateOf<String?>(null)

    /** One at a time, in order: an allow/deny/revoke and the reload after it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val io = Dispatchers.IO.limitedParallelism(1)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        ShakeFeedback.attach(this, "Layer") { "Access" }
        Layer.init(this)
        setContent { LayerTheme { Screen() } }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private val notifications get() = Broker.of(this)
    private fun openNotifications() {
        val component = ComponentName(this,LayerNotificationListener::class.java)
        runCatching {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,component.flattenToString()))
        }.recoverCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            .onFailure { errorText = "Open Notification access in Android settings." }
    }

    private fun reload() = act(null)

    /** Run a policy change (if any) off the main thread, then rebuild the screen from a fresh snapshot. */
    private fun act(change: (() -> Unit)?) {
        loading = true
        lifecycleScope.launch {
            val result = withContext(io) {
                runCatching {
                    change?.invoke()
                    val store = AppApiGrantStore(this@AccessActivity)
                    val grants = targets.keys.associateWith { store.grant(it) }
                    val base = AccessModel.merge(AccessModel.parse(Layer.access.snapshot(), ::appMeta),notifications.call { snapshot() },::appMeta)
                    base.copy(helm = grants.mapValues { it.value.level },
                        pendingApis = grants.filterValues { it.pending }.keys,
                        recent = (base.recent + store.recent()).sortedByDescending { it.at }.take(AccessScreen.RECENT_LIMIT))
                }
            }
            loading = false
            result.onSuccess { next ->
                screen = next
                errorText = null
            }.onFailure {
                errorText = "Couldn't load app access settings. Try again."
            }
        }
    }

    private fun appMeta(pkg: String): AppMeta = try {
        val info = packageManager.getApplicationInfo(pkg, 0)
        AppMeta(packageManager.getApplicationLabel(info).toString(), installed = true)
    } catch (_: PackageManager.NameNotFoundException) {
        AppMeta(pkg, installed = false)
    } catch (_: RuntimeException) {
        AppMeta(pkg, installed = true)
    }

    @Composable
    private fun Screen() {
        val s = screen
        androidx.compose.runtime.LaunchedEffect(s?.notificationSystem) {
            while (screen?.notificationSystem == "CONNECTING") {
                kotlinx.coroutines.delay(2000)
                if (!loading) reload()
            }
        }
        val scheme = MaterialTheme.colorScheme
        val nowMs = System.currentTimeMillis()
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

        Surface(Modifier.fillMaxSize(), color = scheme.background) {
            BoxWithConstraints(
                Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
            ) {
                val gutter = screenGutter(maxWidth)
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    LayerTopBar(
                        title = "Apps with access",
                        gutter = gutter,
                        leadingIcon = R.drawable.pl_door_back,
                        leadingDescription = "Back",
                        onLeadingClick = ::finish,
                    )
                    BusyLine(loading)
                    errorText?.let { err ->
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
                                    onClick = ::reload,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                    colors = ButtonDefaults.textButtonColors(contentColor = scheme.onErrorContainer),
                                ) { Text("Retry") }
                            }
                        }
                    }

                    LazyColumn(
                        Modifier
                            .weight(1f)
                            .widthIn(max = 560.dp + gutter * 2)
                            .fillMaxWidth(),
                        contentPadding = PaddingValues(bottom = navBottom + 24.dp),
                    ) {
                        if (s == null) return@LazyColumn

                        item(key = "helm") {
                            Column(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 8.dp)) {
                                SectionTitle("Helm can use", Modifier.padding(vertical = 8.dp))
                                Text("View lets Helm read shows and your library, including book text and notes. Change also lets it subscribe, star, download, import and edit.",
                                    style = MaterialTheme.typography.bodyMedium)
                                for ((pkg, label) in targets) {
                                    val pending = pkg in s.pendingApis
                                    fun choose(level: AppApiAccess) = act {
                                        AppApiGrantStore(this@AccessActivity).set(pkg, level)
                                        getSystemService(NotificationManager::class.java).cancel(("dev.mandel.layer.helm" + label).hashCode())
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(label, Modifier.weight(1f).padding(vertical = 10.dp), style = MaterialTheme.typography.titleMedium)
                                        if (pending) {
                                            Text("Access requested", style = MaterialTheme.typography.labelMedium, color = scheme.primary)
                                            TextButton(onClick = { choose(AppApiAccess.OFF) }) { Text("Deny") }
                                        }
                                    }
                                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                        AppApiAccess.entries.forEachIndexed { i, level ->
                                            SegmentedButton(selected = s.helm[pkg] == level, onClick = { choose(level) },
                                                shape = SegmentedButtonDefaults.itemShape(i, 3), enabled = !loading) {
                                                Text(level.wire.replaceFirstChar { it.uppercase() })
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        item(key = "notifications") {
                            Column(Modifier.fillMaxWidth().padding(horizontal = gutter,vertical = 8.dp)) {
                                Text("Notification access · " + s.notificationSystem.lowercase().replaceFirstChar { it.uppercase() },style = MaterialTheme.typography.titleMedium)
                                Text("Android lets Layer read notifications across apps. Choose which apps may receive text below.",style = MaterialTheme.typography.bodyMedium)
                                TextButton(onClick = ::openNotifications) { Text(if (s.notificationSystem == "OFF") "Set up" else "Manage in Android") }
                            }
                        }
                        if (s.requests.isNotEmpty()) {
                            item(key = "h:requests") {
                                SectionTitle("Asking for access", Modifier.padding(start = gutter, end = gutter, top = 12.dp, bottom = 8.dp))
                            }
                            items(s.requests, key = { it.key }, contentType = { "request" }) { r ->
                                Surface(
                                    color = scheme.secondaryContainer,
                                    contentColor = scheme.onSecondaryContainer,
                                    shape = TileShape,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 6.dp),
                                ) {
                                    Column(Modifier.padding(16.dp)) {
                                        Text(r.question, style = MaterialTheme.typography.titleMedium)
                                        r.reason?.let {
                                            Spacer(Modifier.height(4.dp))
                                            Text("“$it”", style = MaterialTheme.typography.bodyMedium)
                                        }
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            "Applies on this phone only.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = scheme.onSecondaryContainer.copy(alpha = 0.8f),
                                        )
                                        Spacer(Modifier.height(10.dp))
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                                        ) {
                                            TextButton(
                                                onClick = { act { if (r.notification != null) notifications.call { decide(r.notification,"DENIED") } else Layer.access.deny(r.principal, r.prefix) } },
                                                modifier = Modifier.heightIn(min = 48.dp),
                                                colors = ButtonDefaults.textButtonColors(contentColor = scheme.onSecondaryContainer),
                                            ) { Text("Deny") }
                                            FilledTonalButton(
                                                enabled = r.notification == null || s.notificationSystem != "OFF",
                                                onClick = { act { if (r.notification != null) notifications.call { decide(r.notification,"ALLOWED") } else Layer.access.allow(r.principal, r.prefix) } },
                                                modifier = Modifier.heightIn(min = 48.dp),
                                            ) { Text("Allow") }
                                        }
                                    }
                                }
                            }
                        }

                        item(key = "h:apps") {
                            SectionTitle("Apps", Modifier.padding(start = gutter, end = gutter, top = 16.dp, bottom = 4.dp))
                        }
                        if (s.apps.isEmpty()) {
                            item(key = "apps:none") {
                                Text(
                                    "No apps have connected to Layer yet.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = scheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = gutter, vertical = 8.dp),
                                )
                            }
                        }
                        items(s.apps, key = { it.key }, contentType = { "app" }) { app ->
                            Column(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 10.dp)) {
                                Text(app.label, style = MaterialTheme.typography.titleMedium)
                                app.owns?.let {
                                    Spacer(Modifier.height(2.dp))
                                    Text(it, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                                }
                                for (g in app.grants) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(top = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(g.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                        Spacer(Modifier.width(8.dp))
                                        val denied = g.notification?.state == "DENIED"
                                        TextButton(
                                            onClick = {
                                                act {
                                                    if (g.notification != null) notifications.call { decide(g.notification, if (denied) "ALLOWED" else "DENIED") }
                                                    else Layer.access.revoke(app.principal, g.prefix)
                                                }
                                            },
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        ) { Text(if (denied) "Allow" else "Revoke") }
                                    }
                                }
                                if (app.notInstalled) {
                                    TextButton(
                                        onClick = { act { Layer.access.forget(app.principal); if (app.principal == CLIENT) notifications.call { forget() } } },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        contentPadding = PaddingValues(horizontal = 0.dp),
                                    ) { Text("Not installed: forget") }
                                }
                            }
                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = gutter),
                                color = scheme.outlineVariant.copy(alpha = 0.5f),
                            )
                        }

                        item(key = "h:recent") {
                            SectionTitle("Recent access (this phone)", Modifier.padding(start = gutter, end = gutter, top = 20.dp, bottom = 6.dp))
                        }
                        if (s.recent.isEmpty()) {
                            item(key = "recent:none") {
                                Text(
                                    "Nothing yet.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = scheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = gutter, vertical = 4.dp),
                                )
                            }
                        }
                        items(s.recent, key = { it.key }, contentType = { "log" }) { e ->
                            Text(
                                "${e.text} · ${formatRelativeTime(nowMs, e.at)}",
                                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                color = if (e.denied) scheme.error else scheme.onSurface,
                                modifier = Modifier.padding(horizontal = gutter, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val CHANNEL = "access"

        /** Tell the owner an app asked for access; the notification opens this screen. */
        fun notifyRequest(ctx: Context, who: String, prefix: String) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Access requests", NotificationManager.IMPORTANCE_DEFAULT))
            val label = runCatching { ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(who, 0)).toString() }.getOrDefault(who)
            val pi = PendingIntent.getActivity(
                ctx, 0, Intent(ctx, AccessActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = android.app.Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.pl_layer_mark)
                .setContentTitle("$label asks for access")
                .setContentText("To ${prefix.trimEnd('/', '.')}. Tap to allow or deny.")
                .setContentIntent(pi).setAutoCancel(true).build()
            runCatching { nm.notify((who + prefix).hashCode(), n) }
        }
    }
}
