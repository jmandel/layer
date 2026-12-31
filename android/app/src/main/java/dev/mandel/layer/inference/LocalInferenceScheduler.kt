package dev.mandel.layer.inference

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.EnumSet
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class LocalModelSlot {
    EMPTY,
    GEMMA,
    ASR,
    TTS,
}

enum class LocalWorkPriority(val rank: Int) {
    INTERACTIVE(0),
    BACKGROUND(1),
}

/**
 * Shared local-inference residency and priority scheduler inside Layer's `:inference` process.
 *
 * Enforces:
 * 1. **Exclusive local model residency**: Gemma 4 and the speech engines never hold loaded native sessions
 *    concurrently. Switching slots awaits confirmed unload of the outgoing runtime before admitting
 *    the incoming runtime.
 * 2. **Interactive preempts background**: Interactive generation or transcription signals any active
 *    background transcription job to checkpoint & yield at the next safe chunk boundary, and jumps
 *    ahead of queued background work while applying FIFO aging within the same priority class.
 * 3. **Memory admission check**: Optional memory check after unloading rejects unsafe admissions
 *    cleanly so the caller can return `InferenceErrorCode.BUSY`.
 */
class LocalInferenceScheduler(
    private val unloadGemma: suspend () -> Unit,
    private val unloadAsr: suspend () -> Unit,
    private val canAdmit: (LocalModelSlot) -> Boolean = { true },
    private val unloadTts: suspend () -> Unit = {},
    private val dwellMs: Long = 0L,
    private val scope: CoroutineScope? = null,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val sleep: suspend (Long) -> Unit = ::delay,
) {
    private val stateLock = Mutex()
    private val seqGen = AtomicLong(0L)

    private val activeLeases = mutableSetOf<Lease>()
    private val residents = EnumSet.noneOf(LocalModelSlot::class.java)

    private var dwellUntilMs = 0L
    private var dwellTimer: Job? = null
    private var dwellGeneration = 0L
    private var memoryPressurePending = false
    private var closed = false

    private fun compatible(a: LocalModelSlot, b: LocalModelSlot) =
        a != LocalModelSlot.GEMMA && b != LocalModelSlot.GEMMA

    private val waiters = PriorityQueue<Waiter>(
        compareBy<Waiter> { it.priority.rank }.thenBy { it.seq },
    )

    private class Waiter(
        val slot: LocalModelSlot,
        val priority: LocalWorkPriority,
        val liveSession: Boolean,
        val seq: Long,
        val onPreempt: (() -> Unit)?,
        val ready: CompletableDeferred<Lease> = CompletableDeferred(),
        var handedLease: Lease? = null,
    )

    class Lease internal constructor(
        val slot: LocalModelSlot,
        val priority: LocalWorkPriority,
        val liveSession: Boolean,
        private val onPreempt: (() -> Unit)?,
        private val onRelease: suspend (Lease) -> Unit,
    ) {
        private val released = AtomicBoolean(false)
        private val preempted = AtomicBoolean(false)

        val isPreempted: Boolean
            get() = preempted.get()

        internal fun signalPreempt() {
            if (preempted.compareAndSet(false, true)) {
                runCatching { onPreempt?.invoke() }
            }
        }

        suspend fun release() {
            if (released.compareAndSet(false, true)) {
                withContext(NonCancellable) {
                    onRelease(this@Lease)
                }
            }
        }
    }

    /** Count a dwell blocking background speech as one position, even with no active lease. */
    suspend fun queuedAhead(
        priority: LocalWorkPriority,
        slot: LocalModelSlot = LocalModelSlot.ASR,
    ): Int = stateLock.withLock {
        val dwelling = dwellingLocked()
        val blocked = dwelling && blocksDuringDwell(slot, priority)
        val waitingAhead = waiters.count {
            it.priority.rank <= priority.rank && (!dwelling || blocked || !blocksDuringDwell(it.slot, it.priority))
        }
        activeLeases.size + waitingAhead + if (blocked) 1 else 0
    }

    /**
     * Returns true if any queued waiter has priority at least as high as [atLeastPriority].
     * Defaults to [LocalWorkPriority.BACKGROUND] (any waiter).
     */
    suspend fun hasWaiting(atLeastPriority: LocalWorkPriority = LocalWorkPriority.BACKGROUND): Boolean =
        stateLock.withLock {
            waiters.any { it.priority.rank <= atLeastPriority.rank }
        }

    suspend fun currentResidentSlot(): LocalModelSlot = stateLock.withLock {
        residents.firstOrNull() ?: LocalModelSlot.EMPTY
    }

    suspend fun currentResidentSlots(): Set<LocalModelSlot> = stateLock.withLock { residents.toSet() }

    private fun liveAsrLocked() = activeLeases.any { it.slot == LocalModelSlot.ASR && it.liveSession }

    suspend fun hasActiveLiveAsr(): Boolean = stateLock.withLock { liveAsrLocked() }

    /**
     * Acquires [slot] at [priority]. Parakeet serializes decodes, so ASR clients can share residency.
     *
     * Throws [InsufficientMemoryException] if [canAdmit] fails after unloading any other resident model.
     */
    suspend fun acquire(
        slot: LocalModelSlot,
        priority: LocalWorkPriority,
        liveSession: Boolean = false,
        onPreempt: (() -> Unit)? = null,
    ): Lease {
        require(slot != LocalModelSlot.EMPTY) { "Cannot acquire EMPTY slot." }

        val waiter = stateLock.withLock {
            if (closed) throw CancellationException("Scheduler closed")
            val effectivePriority = if (liveSession) LocalWorkPriority.INTERACTIVE else priority
            if (effectivePriority == LocalWorkPriority.INTERACTIVE) {
                activeLeases.forEach { if (it.priority == LocalWorkPriority.BACKGROUND) it.signalPreempt() }
            }
            val request = Waiter(slot, effectivePriority, liveSession, seqGen.incrementAndGet(), onPreempt)
            waiters.add(request)
            wakeNextLocked()
            request
        }

        val acquiredLease = try {
            waiter.ready.await()
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                stateLock.withLock {
                    // Cancelling a queued Gemma can unblock ASR even while other readers are active.
                    if (waiters.remove(waiter)) wakeNextLocked()
                    waiter.handedLease
                }?.release()
            }
            throw ce
        }

        return try {
            stateLock.withLock {
                prepareResidentLocked(acquiredLease)
            }
        } catch (t: Throwable) {
            acquiredLease.release()
            throw t
        }
    }

    suspend fun <T> withSlot(
        slot: LocalModelSlot,
        priority: LocalWorkPriority,
        liveSession: Boolean = false,
        onPreempt: (() -> Unit)? = null,
        block: suspend (Lease) -> T,
    ): T {
        val lease = acquire(slot, priority, liveSession, onPreempt)
        return try {
            block(lease)
        } finally {
            lease.release()
        }
    }

    /**
     * Runs [block] on [slot] only if the scheduler is completely idle (no active lease or queued waiters).
     * Never preempts or delays real interactive or background work; returns true if [block] ran.
     */
    suspend fun tryWithSlotIfIdle(
        slot: LocalModelSlot,
        block: suspend (Lease) -> Unit,
    ): Boolean {
        val candidate = stateLock.withLock {
            if (closed || activeLeases.isNotEmpty() || waiters.isNotEmpty()) return false
            // An idle Gemma prewarm keeps the current deadline and never renews it.
            if (dwellingLocked() && blocksDuringDwell(slot, LocalWorkPriority.BACKGROUND)) return false
            Lease(slot, LocalWorkPriority.BACKGROUND, false, null, ::releaseLease).also {
                activeLeases.add(it)
            }
        }
        val lease = try {
            stateLock.withLock {
                prepareResidentLocked(candidate)
            }
        } catch (t: Throwable) {
            candidate.release()
            throw t
        }
        return try {
            block(lease)
            true
        } finally {
            lease.release()
        }
    }

    /**
     * Unloads all resident local models immediately when no lease is active.
     */
    suspend fun unloadAllNow() {
        stateLock.withLock {
            clearDwellLocked()
            memoryPressurePending = activeLeases.isNotEmpty()
            if (memoryPressurePending) return
            try {
                for (slot in listOf(LocalModelSlot.GEMMA, LocalModelSlot.ASR, LocalModelSlot.TTS)) {
                    unloadSlotLocked(slot)
                    residents.remove(slot)
                }
            } finally {
                wakeNextLocked()
            }
        }
    }

    suspend fun close() {
        stateLock.withLock {
            closed = true
            clearDwellLocked()
            while (waiters.isNotEmpty()) waiters.remove().ready.cancel()
        }
    }

    suspend fun markUnloaded(slot: LocalModelSlot) {
        unloadIfIdle(slot) { true }
    }

    /** Return true from [unload] only when the runtime is no longer loaded. */
    suspend fun unloadIfIdle(
        slot: LocalModelSlot,
        skipDuringLiveAsr: Boolean = false,
        unload: suspend () -> Boolean,
    ) {
        stateLock.withLock {
            if (skipDuringLiveAsr && liveAsrLocked()) return
            if (activeLeases.none { it.slot == slot } && unload()) {
                residents.remove(slot)
                if (slot == LocalModelSlot.GEMMA) {
                    clearDwellLocked()
                    wakeNextLocked()
                }
            }
        }
    }

    private suspend fun prepareResidentLocked(lease: Lease): Lease {
        for (slot in residents.filter { it != lease.slot && !compatible(it, lease.slot) }) {
            unloadSlotLocked(slot)
            residents.remove(slot)
        }
        if (lease.slot !in residents) {
            if (!canAdmit(lease.slot)) {
                throw InsufficientMemoryException("Not enough free memory to load ${lease.slot.name.lowercase()} model.")
            }
            residents.add(lease.slot)
        }
        return lease
    }

    private suspend fun unloadSlotLocked(slot: LocalModelSlot) {
        when (slot) {
            LocalModelSlot.GEMMA -> unloadGemma()
            LocalModelSlot.ASR -> unloadAsr()
            LocalModelSlot.TTS -> unloadTts()
            LocalModelSlot.EMPTY -> Unit
        }
    }

    private suspend fun releaseLease(lease: Lease) {
        stateLock.withLock {
            if (!activeLeases.remove(lease)) return
            if (!closed && !memoryPressurePending && lease.slot == LocalModelSlot.GEMMA &&
                lease.priority == LocalWorkPriority.INTERACTIVE && lease.slot in residents
            ) {
                armDwellLocked()
            }
            if (activeLeases.isEmpty()) memoryPressurePending = false
            wakeNextLocked()
        }
    }

    private fun dwellingLocked() =
        dwellTimer != null && LocalModelSlot.GEMMA in residents && nowMs() < dwellUntilMs

    // Live sessions are normalized to INTERACTIVE before entering the queue.
    private fun blocksDuringDwell(slot: LocalModelSlot, priority: LocalWorkPriority) =
        priority == LocalWorkPriority.BACKGROUND && slot != LocalModelSlot.GEMMA

    private fun clearDwellLocked() {
        dwellGeneration++
        dwellTimer?.cancel()
        dwellTimer = null
        dwellUntilMs = 0L
    }

    private fun armDwellLocked() {
        if (dwellMs <= 0L || scope == null) return
        clearDwellLocked()
        val generation = dwellGeneration
        val deadline = nowMs() + dwellMs
        dwellUntilMs = deadline
        dwellTimer = scope.launch {
            while (true) {
                val remaining = deadline - nowMs()
                if (remaining <= 0L) break
                sleep(remaining)
            }
            stateLock.withLock {
                if (generation != dwellGeneration) return@launch
                dwellTimer = null
                dwellUntilMs = 0L
                wakeNextLocked()
            }
        }
    }

    private fun wakeNextLocked() {
        while (true) {
            val head = waiters.peek() ?: return
            val next = if (dwellingLocked() && blocksDuringDwell(head.slot, head.priority)) {
                // A background Gemma request can reuse residency past parked speech.
                waiters.filter { it.slot == LocalModelSlot.GEMMA }.minByOrNull { it.seq } ?: return
            } else head
            if (activeLeases.any { !compatible(it.slot, next.slot) }) break
            waiters.remove(next)
            admitLocked(next)
        }
        // A live call can need speech output before it will ever release its ASR lease.
        if (waiters.peek()?.slot == LocalModelSlot.GEMMA && liveAsrLocked()) {
            val speech = waiters.filter { it.slot == LocalModelSlot.TTS }.sortedWith(waiters.comparator())
            for (next in speech) {
                waiters.remove(next)
                admitLocked(next)
            }
        }
    }

    private fun admitLocked(next: Waiter) {
        if (dwellTimer != null) clearDwellLocked()
        val lease = Lease(next.slot, next.priority, next.liveSession, next.onPreempt, ::releaseLease)
        activeLeases.add(lease)
        next.handedLease = lease
        next.ready.complete(lease)
    }

    class InsufficientMemoryException(message: String) : IllegalStateException(message)
}
