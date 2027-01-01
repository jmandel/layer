package dev.mandel.layer.helm

import dev.mandel.layer.helm.web.BrowserOwner
import dev.mandel.layer.helm.web.CdpMatchEvent
import dev.mandel.layer.helm.web.CdpWatchEnd
import dev.mandel.layer.helm.web.CdpWatchSource
import dev.mandel.layer.helm.web.json
import dev.mandel.layer.helm.web.summarizeCdpEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Ties browser-event watches to their tabs while this process lives. Events go into the store as notifications do, and
 * are judged, delivered and timed out from there. One coroutine per watch settles what came in before it ends it, so a
 * match is never lost to a deadline or a dropped socket.
 */
internal class CdpWatchHost(
    private val scope: CoroutineScope,
    private val source: () -> CdpWatchSource,
    private val db: () -> WatchStore,
    /** Judges the next queued event. False when there's none to take. */
    private val sample: suspend (String) -> Boolean,
    /** The watch changed, and its chat may have a wake waiting. */
    private val settled: (chat: String) -> Unit,
    private val notice: (chat: String, message: String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Armed(val row: WatchRecord, val on: WatchTrigger.Cdp) {
        val signals = Channel<Unit>(Channel.CONFLATED)
        val matched = AtomicBoolean(false)
        @Volatile var end: CdpWatchEnd? = null
        @Volatile var overflow = false
        @Volatile var pump: Job? = null
    }

    private val armed = ConcurrentHashMap<String, Armed>()

    /** Follows the tab for an installing watch. True if events since its cursor are gone. */
    suspend fun arm(row: WatchRecord, owner: BrowserOwner): Boolean {
        val on = row.spec.on as WatchTrigger.Cdp
        val watch = Armed(row, on)
        armed[row.id] = watch
        try {
            val at = now()
            val subscription = source().subscribeCdp(owner, on.tabId, row.id, on.since, on.methods, on.match,
                onMatch = { take(watch, listOf(it), now()) },
                onEnded = { end(watch, it) })
            take(watch, subscription.initial, at)
            return subscription.missed
        } catch (e: Throwable) {
            release(row.id)
            throw e
        }
    }

    private fun end(watch: Armed, reason: CdpWatchEnd) {
        if (watch.end == null) watch.end = reason
        watch.signals.trySend(Unit)
    }

    /** This can be the socket's own thread, so a failure here ends the watch and not the connection. */
    private fun take(watch: Armed, events: List<CdpMatchEvent>, at: Long) {
        if (events.isEmpty()) return
        runCatching {
            val inputs = if (watch.row.spec.check != null) events.map {
                it.seq to json("seq" to it.seq, "method" to it.method, "params" to it.params)
            } else {
                if (!watch.matched.compareAndSet(false, true)) return
                events.first().let { listOf(it.seq to summarizeCdpEvent(it.seq, it.method, it.params)) }
            }
            if (!db().enqueueCdp(watch.row.id, inputs, at)) watch.overflow = true
        }.onFailure { end(watch, CdpWatchEnd.Unavailable) }
        watch.signals.trySend(Unit)
    }

    /** The program that armed it is over. Until then nothing is judged, for the watch may still be rolled back. */
    fun activated(id: String) {
        val watch = armed[id] ?: return
        watch.pump = scope.launch {
            val deadline = launch {
                while (now() < watch.row.expiresAt) delay((watch.row.expiresAt - now()).coerceAtLeast(1))
                watch.signals.trySend(Unit)
            }
            while (!settle(watch)) watch.signals.receive()
            // A wake can wait behind the owner, and holds the service until the deadline at most.
            deadline.join()
            settled(watch.row.chatId)
        }
    }

    /** Judges what's queued, then sees whether the watch is over. */
    private suspend fun settle(watch: Armed): Boolean {
        val id = watch.row.id
        while (true) {
            if (sample(id)) continue
            // A background dispatch can have the same watch in hand.
            if (db().get(id)?.checking != true) break
            delay(50)
        }
        if (db().get(id)?.active == true) when {
            watch.overflow -> db().conclude(id, "error",
                watchError("Too many browser events waited for a check. Narrow methods or match."))
            watch.end == CdpWatchEnd.Unavailable -> db().conclude(id, "unavailable")
            watch.end != null -> {
                db().stop(id)
                notice(watch.row.chatId, if (watch.end == CdpWatchEnd.Closed) "The tab it was watching was closed."
                    else "You have the tab now, so Helm stopped waiting for its events.")
            }
            now() >= watch.row.expiresAt -> db().expire()
        }
        if (db().get(id)?.active == true) return false
        source().unsubscribeCdp(watch.on.tabId, id)
        settled(watch.row.chatId)
        return true
    }

    /** Catches up with changes made in the store: lets go of what was stopped, and ends the events of what's done. */
    fun sync() {
        for ((id, watch) in armed) {
            val row = db().get(id)
            if (row == null || row.status == WatchStatus.Stopped) release(id)
            else if (!row.active && row.status != WatchStatus.Installing) watch.signals.trySend(Unit)
        }
    }

    /** Lets the tab rest again. It's kept awake through the turn that a match wakes. */
    fun release(id: String) {
        val watch = armed.remove(id) ?: return
        watch.pump?.cancel()
        source().unsubscribeCdp(watch.on.tabId, id)
        source().unpinWatch(watch.on.tabId, id)
    }
}
