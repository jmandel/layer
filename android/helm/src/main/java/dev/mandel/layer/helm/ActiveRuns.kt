package dev.mandel.layer.helm

import org.json.JSONObject
import java.io.File

/**
 * Tracks owner-initiated runs currently executing so that if Helm is killed by an app update
 * (`ACTION_MY_PACKAGE_REPLACED` / `REASON_PACKAGE_UPDATED`), the new process can safely resume them.
 * Cleared on normal finish, error, delete, and explicit Stop (before cancellation) so stopped runs
 * are never resurrected.
 */
data class ActiveRun(
    val chatId: String,
    val startedAt: Long,
    val appUpdateTime: Long,
    val resumeCount: Int = 0,
)

class ActiveRuns(private val file: File) {
    private val current = LinkedHashMap<String, ActiveRun>()

    private val paused = mutableMapOf<String, ActiveRun>()

    @Synchronized
    fun pause(id: String) {
        paused[id] = current.remove(id) ?: return
        save()
    }

    @Synchronized
    fun resume(id: String) {
        current[id] = paused.remove(id) ?: return
        save()
    }

    /** Runs that were active when the previous process died, until [consumed]. */
    var left: Map<String, ActiveRun> = read(file)
        private set

    @Synchronized
    fun mark(chatId: String, startedAt: Long, appUpdateTime: Long, resumeCount: Int = 0) {
        paused.remove(chatId)
        current[chatId] = ActiveRun(chatId, startedAt, appUpdateTime, resumeCount)
        save()
    }

    @Synchronized
    fun clear(chatId: String) {
        paused.remove(chatId)
        val removedCurrent = current.remove(chatId) != null
        val removedLeft = if (chatId in left) {
            left = left - chatId
            true
        } else false
        if (removedCurrent || removedLeft) save()
    }

    @Synchronized
    fun consumed() {
        if (left.isEmpty()) return
        left = emptyMap()
        save()
    }

    @Synchronized
    private fun save() {
        val o = JSONObject()
        for ((k, r) in left + current) {
            o.put(
                k,
                JSONObject()
                    .put("startedAt", r.startedAt)
                    .put("appUpdateTime", r.appUpdateTime)
                    .put("resumeCount", r.resumeCount),
            )
        }
        val tmp = File(file.path + ".tmp")
        runCatching {
            if (o.length() == 0) {
                file.delete()
                tmp.delete()
            } else {
                val json = o.toString()
                tmp.writeText(json)
                if (!tmp.renameTo(file)) {
                    file.writeText(json)
                    tmp.delete()
                }
            }
        }
    }

    companion object {
        const val FILE_NAME = "active_runs.json"
        /** Ignore active-run markers older than 6 hours (e.g. phone was off for days). */
        const val STALE_MS = 6 * 60 * 60_000L
        /** At most two automatic resumes per original run (prevents crash-loops across restarts or repeated updates). */
        const val MAX_RESUMES = 2

        fun hasPending(file: File): Boolean = read(file).isNotEmpty()

        fun eligible(run: ActiveRun, nowMs: Long, currentUpdateTime: Long): Boolean {
            if (nowMs - run.startedAt > STALE_MS) return false
            if (run.resumeCount >= MAX_RESUMES) return false
            return if (currentUpdateTime > 0L && run.appUpdateTime > 0L && run.appUpdateTime != currentUpdateTime) {
                true
            } else {
                run.resumeCount < 1
            }
        }

        private fun read(file: File): Map<String, ActiveRun> = runCatching {
            if (!file.exists()) return emptyMap()
            val o = JSONObject(file.readText())
            LinkedHashMap<String, ActiveRun>().apply {
                for (k in o.keys()) {
                    val v = o.getJSONObject(k)
                    put(
                        k,
                        ActiveRun(
                            chatId = k,
                            startedAt = v.optLong("startedAt", 0L),
                            appUpdateTime = v.optLong("appUpdateTime", 0L),
                            resumeCount = v.optInt("resumeCount", 0),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyMap())
    }
}
