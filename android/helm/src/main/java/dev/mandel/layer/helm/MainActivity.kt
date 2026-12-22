package dev.mandel.layer.helm

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.mandel.layer.design.LayerTheme
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shared by the app and the power-button sheet: permissions, dictation, phone control. */
abstract class HelmActivity : ComponentActivity() {
    private var afterMic: (() -> Unit)? = null
    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) afterMic?.invoke()
        afterMic = null
    }
    private val askNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val voice by lazy { Voice(this) }

    protected val host by lazy {
        Host(
            startControl = {
                lifecycleScope.launch {
                    if (!Phone.connect(this@HelmActivity)) runCatching { startActivity(LayerShell.settingsIntent()) }
                }
            },
            stopControl = {
                runCatching { Phone.server.value?.quit() }
                runCatching { startActivity(LayerShell.settingsIntent().putExtra("off", true)) }
            },
            allowModels = { runCatching { startActivity(agent.accessIntent()) } },
            usePowerButton = ::takePowerButton,
            openApp = { app -> packageManager.getLaunchIntentForPackage(app)?.let { runCatching { startActivity(it) } } },
            dictate = { onText ->
                val go = { voice.start(onText) }
                if (granted(Manifest.permission.RECORD_AUDIO)) go() else {
                    afterMic = go
                    askMic.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
            voice = voice,
        )
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    protected fun askToNotify() {
        if (!granted(Manifest.permission.POST_NOTIFICATIONS)) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun takePowerButton() {
        val s = Phone.server.value
        lifecycleScope.launch {
            val out = withContext(Dispatchers.IO) {
                runCatching { s?.shell("setup", "cmd role add-role-holder android.app.role.ASSISTANT $packageName", 10_000) }.getOrNull()
            }
            if (out != null && !out.contains("rror") && !out.contains("exit")) toast("Hold the power button to open Helm")
            else runCatching { startActivity(Intent(android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS)) }
        }
    }

    protected fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onStop() {
        voice.stop()
        super.onStop()
    }
}

class MainActivity : HelmActivity() {
    private var chat by mutableStateOf<String?>(null)
    private var draft by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        chat = savedInstanceState?.getString("chat")
        if (savedInstanceState == null) take(intent)
        askToNotify()
        setContent {
            LayerTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    HelmUi(host, chat, ::show, draft) { draft = null }
                }
            }
        }
    }

    private fun show(id: String?) {
        chat = id
        showing = id
        if (id != null) RunService.clear(this, id)
    }

    private fun take(i: Intent) {
        i.getStringExtra(CHAT)?.let(::show)
        if (i.hasExtra("screen")) Phone.openedByOwner.value = i.getIntExtra("screen", -1)
        if (i.action == Intent.ACTION_SEND) {
            show(null)
            draft = listOfNotNull(i.getStringExtra(Intent.EXTRA_SUBJECT), i.getStringExtra(Intent.EXTRA_TEXT)).joinToString("\n")
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        take(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("chat", chat)
    }

    override fun onResume() {
        super.onResume()
        showing = chat
        agent.refreshModels()
        lifecycleScope.launch { Phone.connect(this@MainActivity) }
    }

    override fun onPause() {
        showing = null
        super.onPause()
    }

    companion object {
        private const val CHAT = "chat"
        /** The chat on screen now, which needs no notification. */
        @Volatile var showing: String? = null

        fun intent(ctx: Context, chat: String?): Intent = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(CHAT, chat)
    }
}

/** The sheet the power button opens over any app. It has already read what's on screen. */
class AssistActivity : HelmActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val screen: Deferred<String?> = lifecycleScope.async(Dispatchers.IO) {
            if (!Phone.connect(this@AssistActivity)) null
            else runCatching { Phone.server.value?.seeOwner() }.getOrNull()?.takeIf { !it.startsWith("error") }?.take(8_000)
        }
        setContent {
            LayerTheme {
                var app by remember { mutableStateOf<String?>(null) }
                androidx.compose.runtime.LaunchedEffect(Unit) {
                    val pkg = screen.await()?.lineSequence()?.firstOrNull()?.removePrefix("App: ") ?: return@LaunchedEffect
                    app = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrNull()
                }
                Box(
                    Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.32f))
                        .clickable(remember { MutableInteractionSource() }, null, onClick = ::finish),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Surface(
                        Modifier.widthIn(max = 600.dp).fillMaxWidth().clickable(remember { MutableInteractionSource() }, null) {},
                        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Column(Modifier.navigationBarsPadding().imePadding().padding(16.dp)) {
                            Text(
                                app?.let { "Can see: $it" } ?: "Helm", style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 4.dp, bottom = 12.dp),
                            )
                            Composer(host, "What do you want done?", listenAtOnce = true) { text ->
                                lifecycleScope.launch {
                                    agent.send(null, text, screen.await())
                                    finish()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
