package dev.mandel.layer.inference

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class LocalModelSlot {
    EMPTY,
    GEMMA,
    ASR,
}

enum class LocalWorkPriority(val rank: Int) {
    INTERACTIVE(0),
    BACKGROUND(1),
}

/**
 * Shared local-inference residency and priority scheduler inside Layer's `:inference` process.
 *
 * Enforces:
 * 1. **Exclusive local model residency**: Gemma 4 and Parakeet ASR never hold loaded native sessions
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
) {
    private val stateLock = Mutex()
    private val seqGen = AtomicLong(0L)

    private val activeLeases = mutableSetOf<Lease>()
    private val activeSlot get() = activeLeases.firstOrNull()?.slot
    private var residentSlot: LocalModelSlot = LocalModelSlot.EMPTY

    private val waiters = PriorityQueue<Waiter>(
        compareBy<Waiter> { it.priority.rank }.thenBy { it.seq },
    )

    private class Waiter(
        val slot: LocalModelSlot,
        val priority: LocalWorkPriority,
        val seq: Long,
        val onPreempt: (() -> Unit)?,
        val ready: CompletableDeferred<Lease> = CompletableDeferred(),
        var handedLease: Lease? = null,
    )

    class Lease internal constructor(
        val slot: LocalModelSlot,
        val priority: LocalWorkPriority,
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

    /** Returns how many requests are currently ahead of a new request with [priority]. */
    suspend fun queuedAhead(priority: LocalWorkPriority): Int = stateLock.withLock {
        val waitingAhead = waiters.count { it.priority.rank <= priority.rank }
        activeLeases.size + waitingAhead
    }

    /**
     * Returns true if any queued waiter has priority at least as high as [atLeastPriority].
     * Defaults to [LocalWorkPriority.BACKGROUND] (any waiter).
     */
    suspend fun hasWaiting(atLeastPriority: LocalWorkPriority = LocalWorkPriority.BACKGROUND): Boolean =
        stateLock.withLock {
            waiters.any { it.priority.rank <= atLeastPriority.rank }
        }

    suspend fun currentResidentSlot(): LocalModelSlot = stateLock.withLock { residentSlot }

    /**
     * Acquires [slot] at [priority]. Parakeet serializes decodes, so ASR clients can share residency.
     *
     * Throws [InsufficientMemoryException] if [canAdmit] fails after unloading any other resident model.
     */
    suspend fun acquire(
        slot: LocalModelSlot,
        priority: LocalWorkPriority,
        onPreempt: (() -> Unit)? = null,
    ): Lease {
        require(slot != LocalModelSlot.EMPTY) { "Cannot acquire EMPTY slot." }

        val waiter = stateLock.withLock {
            if (priority == LocalWorkPriority.INTERACTIVE) {
                activeLeases.forEach { if (it.priority == LocalWorkPriority.BACKGROUND) it.signalPreempt() }
            }
            val request = Waiter(slot, priority, seqGen.incrementAndGet(), onPreempt)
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
        onPreempt: (() -> Unit)? = null,
        block: suspend (Lease) -> T,
    ): T {
        val lease = acquire(slot, priority, onPreempt)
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
            if (activeLeases.isNotEmpty() || waiters.isNotEmpty()) return false
            Lease(slot, LocalWorkPriority.BACKGROUND, onPreempt = null, ::releaseLease).also {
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
            if (activeLeases.isNotEmpty()) return
            unloadSlotLocked(LocalModelSlot.GEMMA)
            unloadSlotLocked(LocalModelSlot.ASR)
            residentSlot = LocalModelSlot.EMPTY
        }
    }

    /**
     * Marks [slot] as unloaded (e.g. after idle unload or explicit model release).
     */
    suspend fun markUnloaded(slot: LocalModelSlot) {
        stateLock.withLock {
            if (residentSlot == slot && activeLeases.isEmpty()) {
                residentSlot = LocalModelSlot.EMPTY
            }
        }
    }

    private suspend fun prepareResidentLocked(lease: Lease): Lease {
        if (residentSlot != LocalModelSlot.EMPTY && residentSlot != lease.slot) {
            unloadSlotLocked(residentSlot)
            residentSlot = LocalModelSlot.EMPTY
        }
        // Both acquisition paths release their own lease if preparation fails.
        if (residentSlot != lease.slot && !canAdmit(lease.slot)) {
            throw InsufficientMemoryException("Not enough free memory to load ${lease.slot.name.lowercase()} model.")
        }
        residentSlot = lease.slot
        return lease
    }

    private suspend fun unloadSlotLocked(slot: LocalModelSlot) {
        when (slot) {
            LocalModelSlot.GEMMA -> unloadGemma()
            LocalModelSlot.ASR -> unloadAsr()
            LocalModelSlot.EMPTY -> Unit
        }
    }

    private suspend fun releaseLease(lease: Lease) {
        stateLock.withLock {
            if (activeLeases.remove(lease)) wakeNextLocked()
        }
    }

    private fun wakeNextLocked() {
        // Admit only the contiguous ASR group at the head of the priority/FIFO queue.
        while (true) {
            val next = waiters.peek() ?: return
            if (activeSlot != null && (activeSlot != LocalModelSlot.ASR || next.slot != LocalModelSlot.ASR)) return
            waiters.poll()
            val lease = Lease(next.slot, next.priority, next.onPreempt, ::releaseLease)
            activeLeases.add(lease)
            next.handedLease = lease
            next.ready.complete(lease)
        }
    }

    class InsufficientMemoryException(message: String) : IllegalStateException(message)
}
