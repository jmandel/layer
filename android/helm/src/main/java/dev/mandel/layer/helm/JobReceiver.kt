package dev.mandel.layer.helm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Repair broadcasts never run scheduled jobs themselves; on app update they also prompt RunService to resume interrupted owner chats. */
class JobReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val alarms = app.jobs
        val wake = app.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "helm:alarm").apply {
                setReferenceCounted(false)
                acquire(10_000)
            }
        // On package replacement, publish the replacement flag BEFORE constructing lazy app.agent,
        // then start RunService promptly inside the broadcast FGS exemption if any owner chat was mid-run.
        var resumeHandedOff = false
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            Agent.notePackageReplaced()
            if (ActiveRuns.hasPending(File(app.filesDir, ActiveRuns.FILE_NAME))) {
                val key = newId()
                locks.entries.removeIf { !it.value.isHeld }
                locks[key] = wake
                resumeHandedOff = runCatching {
                    RunService.startResume(app, key)
                    true
                }.getOrElse {
                    locks.remove(key, wake)
                    alarms.failed(it)
                    false
                }
            }
        }
        val pending = goAsync()
        alarms.scope.launch {
            var handedOff = resumeHandedOff
            try {
                if (intent.action == JobAlarms.FIRE) {
                    val uri = requireNotNull(intent.data)
                    val id = requireNotNull(uri.authority)
                    val (rev, due) = uri.pathSegments
                    val key = newId()
                    locks.entries.removeIf { !it.value.isHeld }
                    locks[key] = wake
                    try {
                        handedOff = alarms.fire(id, rev.toInt(), due.toLong(), key)
                    } finally { if (!handedOff) locks.remove(key, wake) }
                } else alarms.reconcile()
            } catch (e: Exception) {
                alarms.failed(e)
            } finally {
                if (!handedOff) wake.release()
                pending.finish()
            }
        }
    }

    companion object {
        private val locks = ConcurrentHashMap<String, PowerManager.WakeLock>()
        fun release(key: String?) { if (key != null) locks.remove(key)?.release() }
    }
}
