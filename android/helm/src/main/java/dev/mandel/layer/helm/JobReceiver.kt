package dev.mandel.layer.helm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** Repair broadcasts never run work themselves. Only an explicit alarm can carry a slot. */
class JobReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val alarms = app.jobs
        val wake = app.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "helm:alarm").apply {
                setReferenceCounted(false)
                acquire(10_000)
            }
        val pending = goAsync()
        alarms.scope.launch {
            var handedOff = false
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
