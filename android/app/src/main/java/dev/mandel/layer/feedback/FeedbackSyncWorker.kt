package dev.mandel.layer.feedback

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.mandel.layer.Layer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "FeedbackSyncWorker"

/**
 * Dedicated WorkManager [CoroutineWorker] for draining the feedback mailbox outbox/ops and
 * refreshing `GET /v1/feedback`.
 *
 * Unlike `SyncWorker` (which always returns `Result.success()`), this worker returns
 * `Result.retry()` whenever any retryable failure occurs (`401`, `404`, `507`, `5xx`, network
 * error, or waiting for `layer.feedback.key/mailbox`) and `Result.success()` once the queue is
 * drained or only permanent errors (`409`, `413`, `422`) remain.
 */
class FeedbackSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext
        Layer.init(app)
        if (!Layer.hasDevice || !Layer.joined) return Result.success()

        val result = runDrain(app)
        return if (result.shouldRetry) Result.retry() else Result.success()
    }

    companion object {
        const val WORK_NAME = "feedback_mailbox_sync"

        /** Minimum interval between passive/sync-driven drains or refreshes triggered by `Layer.syncNow()`. */
        internal const val PASSIVE_DRAIN_COOLDOWN_MS = 5L * 60_000L
        private const val PASSIVE_REFRESH_INTERVAL_MS = 5L * 60_000L

        private val immediateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val activeDrains = AtomicInteger(0)
        private val passiveGate = PassiveSyncGate(cooldownMs = PASSIVE_DRAIN_COOLDOWN_MS)

        private val _isSyncing = MutableStateFlow(false)

        /** True while either [FeedbackSyncWorker] or an immediate coroutine drain is running. */
        val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

        private val _inFlightIds = MutableStateFlow<Set<String>>(emptySet())

        /**
         * Feedback report IDs currently being uploaded over HTTP. Used by [FeedbackStore.list]
         * and [FeedbackViewModel] to derive [FeedbackDeliveryState.SENDING] live (never persisted).
         */
        val inFlightIds: StateFlow<Set<String>> = _inFlightIds.asStateFlow()

        /**
         * Enqueues a network-constrained [FeedbackSyncWorker] run using
         * [ExistingWorkPolicy.APPEND_OR_REPLACE]. Reserved ONLY for explicit user-initiated writes
         * (`submit`, `delete`, `removeAttachments`) so a new mutation is never dropped behind an
         * in-flight drain.
         */
        fun enqueue(context: Context) = enqueueInternal(context, ExistingWorkPolicy.APPEND_OR_REPLACE)

        /**
         * Passive/sync-driven WorkManager enqueue using [ExistingWorkPolicy.KEEP] so repeated KV
         * sync ticks or retries never append unbounded chains or reset exponential backoff.
         */
        fun enqueuePassive(context: Context) = enqueueInternal(context, ExistingWorkPolicy.KEEP)

        private fun enqueueInternal(context: Context, policy: ExistingWorkPolicy) {
            val req = OneTimeWorkRequestBuilder<FeedbackSyncWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniqueWork(WORK_NAME, policy, req)
            }.onFailure {
                Log.w(TAG, "WorkManager enqueue skipped: ${it.message}")
            }
        }

        /**
         * Launches an immediate off-main drain right after `submit`, `delete`, `removeAttachments`,
         * or when `FeedbackActivity` opens. If any retryable work remains (offline, 507, waiting
         * for key), ensures [FeedbackSyncWorker] is enqueued (with `KEEP`) for automatic retry.
         */
        fun triggerImmediate(context: Context) {
            val app = context.applicationContext
            immediateScope.launch {
                Layer.init(app)
                if (!Layer.hasDevice || !Layer.joined) return@launch
                val res = runDrain(app)
                if (res.shouldRetry) {
                    enqueuePassive(app)
                }
            }
        }

        /**
         * Called at the end of `Layer.syncNow()` when KV sync succeeds:
         * - Skips completely if a feedback drain is already active (`activeDrains > 0`).
         * - Uses `ExistingWorkPolicy.KEEP` ([enqueuePassive]) so WorkManager chains never grow.
         * - When pending feedback work exists, triggers an immediate drain ONLY if `hasMailboxKey`
         *   newly transitioned `false -> true` OR the 5-minute passive cooldown has elapsed;
         *   otherwise lets WorkManager's exponential backoff handle retries cleanly.
         * - Opportunistically refreshes inbox replies if the cache is older than 5 minutes.
         */
        fun onLayerSyncSucceeded(context: Context) {
            if (activeDrains.get() > 0) return
            val app = context.applicationContext
            val nowMs = System.currentTimeMillis()
            if (FeedbackStore.hasPendingWork(app)) {
                enqueuePassive(app)
                val hasKey = FeedbackStore.hasMailboxKey(app)
                if (passiveGate.shouldTriggerImmediateDrain(hasMailboxKey = hasKey, nowMs = nowMs)) {
                    triggerImmediate(app)
                }
                return
            }
            val lastSynced = FeedbackStore.inboxLastSyncedMs(app) ?: 0L
            if (nowMs - lastSynced >= PASSIVE_REFRESH_INTERVAL_MS) {
                enqueuePassive(app)
            }
        }

        private suspend fun runDrain(app: Context): FeedbackDrainResult {
            if (activeDrains.incrementAndGet() == 1) {
                _isSyncing.value = true
            }
            return try {
                var result = FeedbackStore.drainAndRefresh(app) { id, inFlight ->
                    _inFlightIds.update { current ->
                        if (inFlight) current + id else current - id
                    }
                    FeedbackStore.emitChanged()
                }
                // If items are waiting for `layer.feedback.key/mailbox`, pull KV once and retry sealing.
                if (result.waitingForKey) {
                    val synced = runCatching { Layer.syncNow().isSuccess }.getOrDefault(false)
                    if (synced && FeedbackStore.hasMailboxKey(app)) {
                        result = FeedbackStore.drainAndRefresh(app) { id, inFlight ->
                            _inFlightIds.update { current ->
                                if (inFlight) current + id else current - id
                            }
                            FeedbackStore.emitChanged()
                        }
                    }
                }
                passiveGate.recordDrainAttempt(
                    hasMailboxKey = FeedbackStore.hasMailboxKey(app),
                    nowMs = System.currentTimeMillis(),
                )
                result
            } catch (e: Exception) {
                Log.w(TAG, "Feedback drain failed: ${e.message}")
                passiveGate.recordDrainAttempt(
                    hasMailboxKey = runCatching { FeedbackStore.hasMailboxKey(app) }.getOrDefault(false),
                    nowMs = System.currentTimeMillis(),
                )
                FeedbackDrainResult(shouldRetry = true)
            } finally {
                if (activeDrains.decrementAndGet() <= 0) {
                    activeDrains.set(0)
                    _isSyncing.value = false
                }
            }
        }
    }
}

/**
 * Pure, synchronized gate deciding whether a passive `Layer.syncNow()` tick should trigger an
 * immediate feedback drain or let WorkManager's exponential backoff handle retries.
 */
internal class PassiveSyncGate(
    private val cooldownMs: Long = FeedbackSyncWorker.PASSIVE_DRAIN_COOLDOWN_MS,
) {
    private var lastHasMailboxKey: Boolean? = null
    private var lastPassiveDrainMs: Long = Long.MIN_VALUE

    @Synchronized
    fun recordDrainAttempt(hasMailboxKey: Boolean, nowMs: Long) {
        lastHasMailboxKey = hasMailboxKey
        lastPassiveDrainMs = nowMs
    }

    @Synchronized
    fun shouldTriggerImmediateDrain(hasMailboxKey: Boolean, nowMs: Long): Boolean {
        val keyNewlyArrived = lastHasMailboxKey == false && hasMailboxKey
        val cooldownElapsed = lastPassiveDrainMs == Long.MIN_VALUE || (nowMs - lastPassiveDrainMs) >= cooldownMs
        lastHasMailboxKey = hasMailboxKey
        if (keyNewlyArrived || cooldownElapsed) {
            lastPassiveDrainMs = nowMs
            return true
        }
        return false
    }
}
