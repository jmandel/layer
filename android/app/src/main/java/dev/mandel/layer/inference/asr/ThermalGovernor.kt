package dev.mandel.layer.inference.asr

import android.content.Context
import android.os.Build
import android.os.PowerManager
import dev.mandel.layer.client.inference.TranscriptionPriority
import dev.mandel.layer.client.inference.TranscriptionThermalState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class WorkerTopology(
    val workers: Int,
    val threadsPerWorker: Int,
)

/**
 * Monitors Android `PowerManager.currentThermalStatus` with hysteresis for on-device ASR.
 *
 * Policy (Astra §1.5 + big.LITTLE core tuning):
 * - `NONE` / `LIGHT`     -> [TranscriptionThermalState.NORMAL] (4 threads single-session, or 3×2 / 2×2 workers for fast CTC models on ≥6 cores)
 * - `MODERATE`           -> [TranscriptionThermalState.REDUCED] (1 worker × 2 threads at next safe boundary)
 * - `SEVERE`             -> [TranscriptionThermalState.PAUSED] (interactive yields & pauses; background defers)
 * - `CRITICAL` / higher  -> [TranscriptionThermalState.CRITICAL] (abort, unload, resumable failure)
 *
 * Hysteresis:
 * - Escalation is immediate.
 * - Resume from `PAUSED` (or `CRITICAL` for subsequent work) after [RESUME_BELOW_SEVERE_MS] (60s)
 *   continuously below `SEVERE`.
 * - Restore full throughput (`REDUCED` -> `NORMAL`) after [RESTORE_NORMAL_MS] (120s) continuously
 *   at `LIGHT` or below.
 */
class ThermalGovernor(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val resumeBelowSevereMs: Long = RESUME_BELOW_SEVERE_MS,
    private val restoreNormalMs: Long = RESTORE_NORMAL_MS,
    private val availableProcessors: Int = Runtime.getRuntime().availableProcessors(),
) {
    private val lock = Any()
    private var lastRawStatus: Int = RAW_NONE
    private var belowSevereSinceMs: Long? = null
    private var lightOrBelowSinceMs: Long? = null

    private val _state = MutableStateFlow(TranscriptionThermalState.NORMAL)
    val state: StateFlow<TranscriptionThermalState> = _state.asStateFlow()

    val currentState: TranscriptionThermalState
        get() = evaluate()

    /**
     * Records a new raw Android thermal status code (`PowerManager.THERMAL_STATUS_*`) and updates
     * [state] according to immediate-escalation + hysteresis-recovery rules.
     */
    fun onRawStatus(rawStatus: Int): TranscriptionThermalState = synchronized(lock) {
        val now = clockMs()
        lastRawStatus = rawStatus
        updateCooldownClocksLocked(rawStatus, now)
        recomputeLocked(now)
    }

    /** Re-evaluates cooldown hysteresis timers against the current clock without a new callback. */
    fun evaluate(): TranscriptionThermalState = synchronized(lock) {
        val now = clockMs()
        updateCooldownClocksLocked(lastRawStatus, now)
        recomputeLocked(now)
    }

    /**
     * Single-session thread count kept at [NORMAL_THREADS] (4) on big/mid ARM cores so ONNX Runtime
     * does not stall OpenMP barriers waiting on slow LITTLE efficiency cores.
     */
    fun recommendedThreads(priority: TranscriptionPriority): Int = when (evaluate()) {
        TranscriptionThermalState.NORMAL -> NORMAL_THREADS
        TranscriptionThermalState.REDUCED -> REDUCED_THREADS
        TranscriptionThermalState.PAUSED,
        TranscriptionThermalState.CRITICAL,
        -> 0
    }

    /**
     * Recommends parallel worker count and threads-per-worker for a model capped at [maxWorkers]:
     * - Ultra-fast CTC models (`maxWorkers >= 3`) during interactive `NORMAL` thermal state on ≥6-core
     *   SoCs run `3 × 2` (3 independent workers × 2 threads = 6 cores in parallel).
     * - Fast small models (`maxWorkers >= 2`) during interactive `NORMAL` thermal state on ≥6-core
     *   SoCs run `2 × 2` (2 independent workers × 2 threads = 4 big/mid cores in parallel).
     * - All other active cases run a single worker (`4` threads for `NORMAL`, `2` for `REDUCED`).
     * - `PAUSED` / `CRITICAL` return `WorkerTopology(0, 0)`.
     */
    fun recommendedWorkerTopology(
        priority: TranscriptionPriority,
        maxWorkers: Int,
    ): WorkerTopology = when (evaluate()) {
        TranscriptionThermalState.PAUSED,
        TranscriptionThermalState.CRITICAL,
        -> WorkerTopology(workers = 0, threadsPerWorker = 0)
        TranscriptionThermalState.REDUCED ->
            WorkerTopology(workers = 1, threadsPerWorker = REDUCED_THREADS)
        TranscriptionThermalState.NORMAL -> {
            if (priority == TranscriptionPriority.INTERACTIVE &&
                availableProcessors >= MIN_CORES_FOR_PARALLEL_WORKERS
            ) {
                when {
                    maxWorkers >= 3 -> WorkerTopology(workers = 3, threadsPerWorker = PARALLEL_WORKER_THREADS)
                    maxWorkers >= 2 -> WorkerTopology(workers = 2, threadsPerWorker = PARALLEL_WORKER_THREADS)
                    else -> WorkerTopology(workers = 1, threadsPerWorker = NORMAL_THREADS)
                }
            } else {
                WorkerTopology(workers = 1, threadsPerWorker = NORMAL_THREADS)
            }
        }
    }

    fun shouldPause(priority: TranscriptionPriority): Boolean {
        val cur = evaluate()
        return cur == TranscriptionThermalState.PAUSED && priority == TranscriptionPriority.INTERACTIVE
    }

    fun shouldStopAndDefer(priority: TranscriptionPriority): Boolean {
        val cur = evaluate()
        return cur == TranscriptionThermalState.CRITICAL ||
            (cur == TranscriptionThermalState.PAUSED && priority == TranscriptionPriority.BACKGROUND)
    }

    /**
     * Attaches to Android's [PowerManager] thermal listener and seeds initial status.
     * Close the returned handle when inference ends or the service stops.
     */
    fun attach(context: Context): AutoCloseable {
        val pm = context.applicationContext.getSystemService(PowerManager::class.java)
            ?: return AutoCloseable { }
        runCatching { onRawStatus(pm.currentThermalStatus) }
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            onRawStatus(status)
        }
        runCatching { pm.addThermalStatusListener(listener) }
        return AutoCloseable {
            runCatching { pm.removeThermalStatusListener(listener) }
        }
    }

    private fun updateCooldownClocksLocked(rawStatus: Int, now: Long) {
        if (rawStatus < RAW_SEVERE) {
            if (belowSevereSinceMs == null) belowSevereSinceMs = now
        } else {
            belowSevereSinceMs = null
        }

        if (rawStatus <= RAW_LIGHT) {
            if (lightOrBelowSinceMs == null) lightOrBelowSinceMs = now
        } else {
            lightOrBelowSinceMs = null
        }
    }

    private fun recomputeLocked(now: Long): TranscriptionThermalState {
        val rawMapped = mapRawStatus(lastRawStatus)
        val cur = _state.value

        val next = when {
            // Escalation is always immediate.
            rawMapped.ordinal > cur.ordinal -> rawMapped

            cur == TranscriptionThermalState.CRITICAL || cur == TranscriptionThermalState.PAUSED -> {
                val belowSince = belowSevereSinceMs
                if (belowSince != null && now - belowSince >= resumeBelowSevereMs) {
                    val lightSince = lightOrBelowSinceMs
                    if (lightSince != null && now - lightSince >= restoreNormalMs) {
                        TranscriptionThermalState.NORMAL
                    } else {
                        TranscriptionThermalState.REDUCED
                    }
                } else {
                    cur
                }
            }

            cur == TranscriptionThermalState.REDUCED -> {
                val lightSince = lightOrBelowSinceMs
                if (lightSince != null && now - lightSince >= restoreNormalMs) {
                    TranscriptionThermalState.NORMAL
                } else {
                    TranscriptionThermalState.REDUCED
                }
            }

            else -> TranscriptionThermalState.NORMAL
        }

        if (next != cur) {
            _state.value = next
        }
        return next
    }

    companion object {
        // Matches android.os.PowerManager.THERMAL_STATUS_* constants for JVM testability.
        const val RAW_NONE = 0
        const val RAW_LIGHT = 1
        const val RAW_MODERATE = 2
        const val RAW_SEVERE = 3
        const val RAW_CRITICAL = 4
        const val RAW_EMERGENCY = 5
        const val RAW_SHUTDOWN = 6

        const val NORMAL_THREADS = 4
        const val REDUCED_THREADS = 2
        const val PARALLEL_WORKER_THREADS = 2
        const val MIN_CORES_FOR_PARALLEL_WORKERS = 6
        const val RESUME_BELOW_SEVERE_MS = 60_000L
        const val RESTORE_NORMAL_MS = 120_000L

        fun mapRawStatus(rawStatus: Int): TranscriptionThermalState = when {
            rawStatus <= RAW_LIGHT -> TranscriptionThermalState.NORMAL
            rawStatus == RAW_MODERATE -> TranscriptionThermalState.REDUCED
            rawStatus == RAW_SEVERE -> TranscriptionThermalState.PAUSED
            else -> TranscriptionThermalState.CRITICAL
        }
    }
}
