package dev.mandel.layer.helm

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.shell.ILayerShell
import dev.mandel.layer.helm.server.HelmServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/** Starts [HelmServer] with the shell access Layer holds. */
object LayerShell {
    enum class State { UNKNOWN, READY, NOT_ALLOWED, HELPER_STOPPED, OLD_LAYER }

    /** Why phone control isn't running, for the screen that offers to start it. */
    val state = MutableStateFlow(State.UNKNOWN)

    fun settingsIntent(): Intent = Intent().setClassName(LayerClient.LAYER_PACKAGE, "dev.mandel.layer.remote.ShellAccessActivity")

    suspend fun start(ctx: Context): Boolean {
        val app = ctx.applicationContext
        val got = CompletableDeferred<ILayerShell?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(n: ComponentName?, b: IBinder?) { got.complete(ILayerShell.Stub.asInterface(b)) }
            override fun onServiceDisconnected(n: ComponentName?) { got.complete(null) }
            override fun onNullBinding(n: ComponentName?) { got.complete(null) }
        }
        val bound = runCatching {
            app.bindService(Intent().setClassName(LayerClient.LAYER_PACKAGE, "dev.mandel.layer.remote.ShellService"), conn, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        try {
            val shell = if (bound) withTimeoutOrNull(5_000) { got.await() } else null
            if (shell == null) {
                state.value = State.OLD_LAYER
                return false
            }
            var rawState = runCatching { shell.state() }.getOrNull()
            // If Layer's HelperSupervisor is silently starting the helper on Wi-Fi, give it a brief
            // bounded window to come up so Helm's virtual displays & calls heal on the first attempt.
            var tries = 0
            while (rawState == ILayerShell.HELPER_STOPPED && tries++ < 4) {
                kotlinx.coroutines.delay(1_000)
                rawState = runCatching { shell.state() }.getOrNull()
            }
            state.value = when (rawState) {
                ILayerShell.READY -> State.READY
                ILayerShell.NOT_ALLOWED -> State.NOT_ALLOWED
                ILayerShell.HELPER_STOPPED -> State.HELPER_STOPPED
                else -> State.UNKNOWN
            }
            return state.value == State.READY && runCatching { shell.start(command(app)) }.getOrDefault(false)
        } finally {
            runCatching { app.unbindService(conn) }
        }
    }

    /** The shell user can read our APK, so the server needs no copy of its own. */
    fun command(ctx: Context) = "CLASSPATH=${ctx.applicationInfo.sourceDir} setsid app_process /system/bin " +
        "${HelmServer::class.java.name} </dev/null >/data/local/tmp/helm-server.log 2>&1 & sleep 1"
}
