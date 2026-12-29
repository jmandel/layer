package dev.mandel.layer.linux

import android.app.Service
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import dev.mandel.layer.client.linux.ILayerLinux
import dev.mandel.layer.remote.HelperBootstrap
import dev.mandel.layer.remote.ShellService
import org.json.JSONObject
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.TimeUnit

/**
 * Lets an app the owner allowed use the phone's Linux ([LinuxServer]). Helm's
 * leave to run the phone covers it; no other app has any.
 */
class LinuxService : Service() {
    override fun onBind(intent: Intent?): IBinder = object : ILayerLinux.Stub() {
        private fun allowed(): Boolean {
            val pkgs = packageManager.getPackagesForUid(Binder.getCallingUid())
            return pkgs?.singleOrNull() == ShellService.HELM && ShellService.allowed(this@LinuxService)
        }

        private fun server(): ILayerLinux {
            if (!allowed()) throw SecurityException("the owner hasn't allowed this")
            return LinuxHost.connect(applicationContext) ?: throw IllegalStateException("Layer's helper isn't running")
        }

        override fun state(): Int = when {
            !allowed() -> ILayerLinux.NOT_ALLOWED
            else -> LinuxHost.connect(applicationContext)?.state() ?: ILayerLinux.HELPER_STOPPED
        }

        override fun status(): String = server().status()
        override fun run(folder: String, run: String, script: String, seconds: Int): ParcelFileDescriptor = server().run(folder, run, script, seconds)
        override fun stop(run: String) = server().stop(run)
        override fun put(path: String, data: ParcelFileDescriptor, size: Long): String = data.use { server().put(path, it, size) }
        override fun get(path: String): ParcelFileDescriptor? = server().get(path)
        override fun connect(port: Int): ParcelFileDescriptor? = server().connect(port)
        override fun startTask(folder: String, taskId: String, script: String, seconds: Int): String =
            server().startTask(folder, taskId, script, seconds)
        override fun listTasks(): String = server().listTasks()
        override fun stopTask(taskId: String) = server().stopTask(taskId)
        override fun ackTask(taskId: String) = server().ackTask(taskId)
        override fun reset(): String = server().reset()
    }
}

/** The connection to [LinuxServer], which outlives this process. */
object LinuxHost {
    private const val TAG = "LayerLinux"
    @Volatile private var server: ILayerLinux? = null
    @Volatile private var version = 0
    private val arrived = SynchronousQueue<ILayerLinux>()

    internal fun tasksChanged(ctx: Context) {
        ctx.sendBroadcast(Intent("dev.mandel.layer.TASKS_READY")
            .setClassName(ShellService.HELM, "${ShellService.HELM}.NotificationReadyReceiver"), "dev.mandel.layer.ACCESS")
    }

    internal fun invalidatePreviews(ctx: Context) {
        ctx.contentResolver.notifyChange(Uri.parse("content://dev.mandel.layer.linux/previews"), null, 0)
    }

    internal fun attach(ctx: Context, b: IBinder, v: Int) {
        val s = ILayerLinux.Stub.asInterface(b)
        runCatching {
            b.linkToDeath({
                if (server === s) {
                    server = null
                    invalidatePreviews(ctx)
                    tasksChanged(ctx)
                }
            }, 0)
        }.onFailure { return }
        version = v
        server = s
        arrived.offer(s, 2, TimeUnit.SECONDS)
    }

    /** Null if Layer's helper isn't there to start one. */
    @Synchronized
    fun connect(ctx: Context): ILayerLinux? {
        server?.takeIf { it.asBinder().pingBinder() }?.let { s ->
            // One from before an update still works; it's replaced once nothing is running in it.
            if (version == LinuxServer.VERSION || JSONObject(s.status()).optInt("commands") > 0) return s
            server = null
            if (!HelperBootstrap.start(ctx, command(ctx) + " quit")) return s
        }
        if (HelperBootstrap.pingConfirmed(ctx) == null) return null
        HelperBootstrap.start(ctx, "mkdir -p $HOME; ${command(ctx, detached = true)} </dev/null >>$HOME/server.log 2>&1 & sleep 1")
        return (server ?: arrived.poll(10, TimeUnit.SECONDS)).also { if (it == null) Log.w(TAG, "the server didn't come; see $HOME/server.log") }
    }

    private const val HOME = "/data/local/tmp/layer-linux"

    private fun command(ctx: Context, detached: Boolean = false) =
        "CLASSPATH=${ctx.applicationInfo.sourceDir} ${if (detached) "setsid " else ""}app_process /system/bin ${LinuxServer::class.java.name}"
}

/** Where [LinuxServer] hands over its binder. Only the shell user may call it. */
class LinuxProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val uid = Binder.getCallingUid()
        if (uid != 2000 && uid != 0) throw SecurityException("shell only")
        if (method == "tasks") {
            val token = Binder.clearCallingIdentity()
            try { context?.let { LinuxHost.tasksChanged(it) } }
            finally { Binder.restoreCallingIdentity(token) }
        }
        if (method == "reset") context?.let { LinuxHost.invalidatePreviews(it) }
        if (method == "server") extras?.getBinder("server")?.let { LinuxHost.attach(requireNotNull(context), it, extras.getInt("version")) }
        return null
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
