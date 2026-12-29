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
                    val parts = uri.pathSegments
                    if (uri.scheme == "helm-watch" && parts.size == 2) {
                        alarms.watchAlarm(id, parts.first().toLong(), parts.last().toLong())
                        return@launch
                    }
                    require(uri.scheme == "helm-job" && parts.size in 2..3 && parts.all { it.matches(Regex("[0-9]+")) })
                    val rev = parts.first()
                    val due = parts.last()
                    val generation = if (parts.size == 3) parts[1].toLong().also { require(it > Int.MAX_VALUE) } else 0L
                    val key = newId()
                    locks.entries.removeIf { !it.value.isHeld }
                    locks[key] = wake
                    try {
                        handedOff = alarms.fire(id, rev.toInt(), due.toLong(), key, generation)
                    } finally { if (!handedOff) locks.remove(key, wake) }
                } else {
                    alarms.reconcile()
                    if ((intent.action == Intent.ACTION_MY_PACKAGE_REPLACED || intent.action == Intent.ACTION_BOOT_COMPLETED) &&
                        alarms.watchStore.tasks().any { it.active }) {
                        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED && !resumeHandedOff) RunService.start(app)
                        app.agent.awaitRecovered()
                    }
                }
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
