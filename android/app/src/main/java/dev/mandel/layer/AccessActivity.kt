package dev.mandel.layer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

/**
 * "Apps with access": what each app may read and write on this phone
 * (core/access), pending requests to allow or deny, grants to revoke, and
 * the local access log. Only the owner, in the layer app, changes the policy.
 */
class AccessActivity : ComponentActivity() {
    private var policy by mutableStateOf(JSONObject())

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

    private fun reload() {
        policy = runCatching { JSONObject(Layer.access.snapshot()) }.getOrDefault(JSONObject())
    }

    private fun act(f: () -> Unit) {
        runCatching(f)
        reload()
    }

    private fun label(pkg: String): String = when {
        pkg.startsWith("helper:") -> "Helper " + pkg.removePrefix("helper:")
        else -> runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
    }

    private fun describe(prefix: String, write: Boolean, fields: JSONArray?): String {
        val f = fields?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
        return (if (write) "read and write " else "read ") + prefix.trimEnd('/', '.') +
            (if (f.isEmpty()) "" else " (only ${f.joinToString(", ")})")
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Screen() {
        val dark = isSystemInDarkTheme()
        val ctx = LocalContext.current
        val scheme = when {
            Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
            dark -> darkColorScheme()
            else -> lightColorScheme()
        }
        val requests = policy.optJSONArray("requests") ?: JSONArray()
        val grants = policy.optJSONArray("grants") ?: JSONArray()
        val namespaces = policy.optJSONObject("namespaces") ?: JSONObject()
        val log = policy.optJSONArray("log") ?: JSONArray()
        val principals = (namespaces.keys().asSequence().toList() +
            (0 until grants.length()).map { grants.getJSONObject(it).getString("principal") }).distinct().sortedBy { label(it).lowercase() }

        MaterialTheme(colorScheme = scheme) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                LazyColumn(Modifier.statusBarsPadding().navigationBarsPadding(), contentPadding = PaddingValues(bottom = 24.dp)) {
                    item { Text("Apps with access", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(20.dp, 12.dp)) }
                    if (requests.length() > 0) {
                        item { Section("Asking for access") }
                        items((0 until requests.length()).map { requests.getJSONObject(it) }) { r ->
                            val who = r.getString("principal")
                            val prefix = r.getString("prefix")
                            OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                                Column(Modifier.padding(16.dp)) {
                                    Text("Allow ${label(who)} to ${describe(prefix, r.optBoolean("write"), r.optJSONArray("fields"))}?", style = MaterialTheme.typography.titleMedium)
                                    r.optString("reason").takeIf { it.isNotEmpty() }?.let { Text("“$it”", style = MaterialTheme.typography.bodyMedium) }
                                    Text("Applies on this phone only.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    FlowRow {
                                        TextButton(onClick = { act { Layer.access.deny(who, prefix) } }) { Text("Deny") }
                                        TextButton(onClick = { act { Layer.access.allow(who, prefix) } }) { Text("Allow") }
                                    }
                                }
                            }
                        }
                    }
                    item { Section("Apps") }
                    items(principals) { who ->
                        val ns = namespaces.optJSONArray(who)
                        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
                            Text(label(who), style = MaterialTheme.typography.titleMedium)
                            if (ns != null && ns.length() > 0) Text(
                                "Owns " + (0 until ns.length()).map { ns.getString(it) }.filter { !it.startsWith("_") }.joinToString(", ") { it.trimEnd('/', '.') },
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            for (i in 0 until grants.length()) {
                                val g = grants.getJSONObject(i)
                                if (g.getString("principal") != who) continue
                                FlowRow {
                                    Text(
                                        "May " + describe(g.getString("prefix"), g.optBoolean("write"), g.optJSONArray("fields")),
                                        style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 12.dp),
                                    )
                                    TextButton(onClick = { act { Layer.access.revoke(who, g.getString("prefix")) } }) { Text("Revoke") }
                                }
                            }
                            if (!who.startsWith("helper:") && runCatching { packageManager.getApplicationInfo(who, 0) }.isFailure) {
                                TextButton(onClick = { act { Layer.access.forget(who) } }) { Text("Not installed: forget") }
                            }
                        }
                        HorizontalDivider()
                    }
                    item { Section("Recent access (this phone)") }
                    val recent = (0 until log.length()).map { log.getJSONObject(it) }.reversed().take(60)
                    if (recent.isEmpty()) item { Text("Nothing yet.", modifier = Modifier.padding(horizontal = 20.dp)) }
                    items(recent) { e ->
                        val n = e.optInt("records")
                        Text(
                            "${label(e.getString("principal"))} ${if (e.optBoolean("denied")) "was refused" else e.getString("op")} " +
                                e.optString("coll") + (if (n > 1) " ($n)" else "") + " · " + ago(e.getLong("at")),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (e.optBoolean("denied")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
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
