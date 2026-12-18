package dev.mandel.layer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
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

    /** One at a time, in order: an allow/deny/revoke and the reload after it. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val io = Dispatchers.IO.limitedParallelism(1)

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

    private fun reload() = act(null)

    /** Run a policy change (if any) off the main thread, then rebuild the screen from a fresh snapshot. */
    private fun act(change: (() -> Unit)?) {
        lifecycleScope.launch {
            val next = withContext(io) {
                change?.let { runCatching(it) }
                runCatching { AccessModel.parse(Layer.access.snapshot(), ::appMeta) }.getOrDefault(AccessScreen.EMPTY)
            }
            screen = next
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

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Screen() {
        val dark = isSystemInDarkTheme()
        val ctx = LocalContext.current
        val scheme = remember(dark) {
            when {
                Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
        }
        val s = screen

        MaterialTheme(colorScheme = scheme) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                LazyColumn(Modifier.statusBarsPadding().navigationBarsPadding(), contentPadding = PaddingValues(bottom = 24.dp)) {
                    item(key = "title") { Text("Apps with access", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(20.dp, 12.dp)) }
                    if (s == null) return@LazyColumn
                    if (s.requests.isNotEmpty()) {
                        item(key = "h:requests") { Section("Asking for access") }
                        items(s.requests, key = { it.key }, contentType = { "request" }) { r ->
                            OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                                Column(Modifier.padding(16.dp)) {
                                    Text(r.question, style = MaterialTheme.typography.titleMedium)
                                    r.reason?.let { Text("“$it”", style = MaterialTheme.typography.bodyMedium) }
                                    Text("Applies on this phone only.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    FlowRow {
                                        TextButton(onClick = { act { Layer.access.deny(r.principal, r.prefix) } }) { Text("Deny") }
                                        TextButton(onClick = { act { Layer.access.allow(r.principal, r.prefix) } }) { Text("Allow") }
                                    }
                                }
                            }
                        }
                    }
                    item(key = "h:apps") { Section("Apps") }
                    items(s.apps, key = { it.key }, contentType = { "app" }) { app ->
                        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
                            Text(app.label, style = MaterialTheme.typography.titleMedium)
                            app.owns?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                            for (g in app.grants) {
                                FlowRow {
                                    Text(g.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 12.dp))
                                    TextButton(onClick = { act { Layer.access.revoke(app.principal, g.prefix) } }) { Text("Revoke") }
                                }
                            }
                            if (app.notInstalled) {
                                TextButton(onClick = { act { Layer.access.forget(app.principal) } }) { Text("Not installed: forget") }
                            }
                        }
                        HorizontalDivider()
                    }
                    item(key = "h:recent") { Section("Recent access (this phone)") }
                    if (s.recent.isEmpty()) item(key = "recent:none") { Text("Nothing yet.", modifier = Modifier.padding(horizontal = 20.dp)) }
                    items(s.recent, key = { it.key }, contentType = { "log" }) { e ->
                        Text(
                            e.text + " · " + ago(e.at),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (e.denied) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 3.dp),
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun Section(title: String) = Text(
        title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp),
    )

    private fun ago(t: Long): String {
        val m = (System.currentTimeMillis() - t) / 60_000
        return when {
            m < 1 -> "just now"
            m < 60 -> "$m min ago"
            m < 48 * 60 -> "${m / 60} h ago"
            else -> "${m / 60 / 24} days ago"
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
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle("$label asks for access")
                .setContentText("To ${prefix.trimEnd('/', '.')}. Tap to allow or deny.")
                .setContentIntent(pi).setAutoCancel(true).build()
            runCatching { nm.notify((who + prefix).hashCode(), n) }
        }
    }
}
