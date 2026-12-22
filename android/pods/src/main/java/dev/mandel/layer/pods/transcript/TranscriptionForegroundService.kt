package dev.mandel.layer.pods.transcript

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.mandel.layer.pods.PodsApp
import dev.mandel.layer.pods.R
import dev.mandel.layer.pods.model.TranscriptThermalBanner
import dev.mandel.layer.pods.ui.Fmt
import dev.mandel.layer.pods.ui.MainActivity
import dev.mandel.layer.pods.ui.eta
import dev.mandel.layer.pods.ui.queued
import dev.mandel.layer.pods.ui.transcriptCoverage
import kotlin.math.roundToInt

/** Snapshot of an interactive transcription session rendered in the foreground notification. */
data class TranscriptionNotificationState(
    val feedId: String,
    val epId: String,
    val episodeTitle: String,
    val coveredMs: Long = 0L,
    val durationMs: Long? = null,
    val estimatedRemainingMs: Long? = null,
    val queuedAhead: Int? = null,
    val thermal: TranscriptThermalBanner = TranscriptThermalBanner.NONE,
)

/** Pure, formatted notification content derived from [TranscriptionNotificationState]. */
data class TranscriptionNotificationContent(
    val title: String,
    val contentText: String,
    val progressMax: Int = PROGRESS_MAX,
    val progressCurrent: Int = 0,
    val indeterminate: Boolean = true,
) {
    companion object {
        const val PROGRESS_MAX = 1000
    }
}

/**
 * Formats live truthful notification copy and progress bar state (§8):
 * - Title: `"Transcribing · <episode title>"` (or `"Transcribing episode"` fallback)
 * - Content: `"8:00 of 30:20 · 26% · ~2 min left"` using [Fmt.transcriptCoverage] + [Fmt.eta],
 *   or `"Starting…"` before chunk 1 commits (unless already queued ahead or thermally paused)
 * - Progress: determinate `0..1000` permille whenever duration is known; indeterminate ONLY when
 *   duration is unknown.
 */
fun formatTranscriptionNotification(
    state: TranscriptionNotificationState,
): TranscriptionNotificationContent {
    val cleanTitle = state.episodeTitle.trim()
    val title = if (cleanTitle.isNotEmpty()) {
        "Transcribing · $cleanTitle"
    } else {
        "Transcribing episode"
    }

    val dur = state.durationMs?.takeIf { it > 0L }
    val indeterminate = dur == null
    val permille = if (dur != null) {
        val ratio = state.coveredMs.coerceIn(0L, dur).toDouble() / dur.toDouble()
        (ratio * TranscriptionNotificationContent.PROGRESS_MAX)
            .roundToInt()
            .coerceIn(0, TranscriptionNotificationContent.PROGRESS_MAX)
    } else {
        0
    }

    val thermalPaused = state.thermal == TranscriptThermalBanner.PAUSED ||
        state.thermal == TranscriptThermalBanner.CRITICAL

    val contentText = when {
        thermalPaused -> {
            if (state.coveredMs > 0L) {
                "Paused while cooling · ${Fmt.transcriptCoverage(state.coveredMs, dur, null)}"
            } else {
                "Paused while your phone cools down"
            }
        }
        state.queuedAhead != null -> Fmt.queued(state.queuedAhead)
        state.coveredMs <= 0L && state.estimatedRemainingMs == null -> "Starting…"
        else -> {
            val coverage = Fmt.transcriptCoverage(state.coveredMs, dur, null)
            val etaPart = state.estimatedRemainingMs?.let { Fmt.eta(it) }
            val slowPart = if (state.thermal == TranscriptThermalBanner.REDUCED) {
                "Going slower to stay cool"
            } else {
                null
            }
            listOfNotNull(coverage, etaPart, slowPart).joinToString(" · ")
        }
    }

    return TranscriptionNotificationContent(
        title = title,
        contentText = contentText,
        progressMax = TranscriptionNotificationContent.PROGRESS_MAX,
        progressCurrent = permille,
        indeterminate = indeterminate,
    )
}

/** Directive emitted by [TranscriptionForegroundTracker] to drive the foreground service host. */
sealed interface ForegroundDirective {
    data object NoOp : ForegroundDirective
    data class StartOrUpdate(
        val state: TranscriptionNotificationState,
        val startService: Boolean,
    ) : ForegroundDirective
    data object Stop : ForegroundDirective
}

/**
 * Pure, thread-safe lifecycle & throttling state machine for interactive foreground transcription:
 * - Tracks all active interactive sessions by `mediaId` (preserving start order)
 * - Throttles routine notification updates to [throttleIntervalMs] (~1 Hz) so NotificationManager
 *   is never spammed
 * - Ignores stale updates for sessions that have already stopped/paused/cancelled
 * - Emits [ForegroundDirective.Stop] automatically as soon as the last active interactive session ends
 */
class TranscriptionForegroundTracker(
    private val throttleIntervalMs: Long = DEFAULT_THROTTLE_MS,
) {
    private val lock = Any()
    private val active = LinkedHashMap<String, TranscriptionNotificationState>()
    private var serviceRunning = false
    private var lastPublishedAtMs = Long.MIN_VALUE
    private var lastPublishedMediaId: String? = null

    fun onSessionStarted(
        mediaId: String,
        state: TranscriptionNotificationState,
        nowMs: Long,
    ): ForegroundDirective = synchronized(lock) {
        val isInitialStart = !serviceRunning
        active[mediaId] = state
        serviceRunning = true
        val primaryEntry = active.entries.first()
        if (isInitialStart || primaryEntry.key == mediaId) {
            lastPublishedAtMs = nowMs
            lastPublishedMediaId = primaryEntry.key
            ForegroundDirective.StartOrUpdate(
                state = primaryEntry.value,
                startService = isInitialStart,
            )
        } else {
            ForegroundDirective.NoOp
        }
    }

    fun onSessionUpdated(
        mediaId: String,
        state: TranscriptionNotificationState,
        nowMs: Long,
        force: Boolean = false,
    ): ForegroundDirective = synchronized(lock) {
        if (mediaId !in active) return ForegroundDirective.NoOp
        active[mediaId] = state
        val primaryEntry = active.entries.first()
        if (primaryEntry.key != mediaId) return ForegroundDirective.NoOp

        val elapsed = if (lastPublishedAtMs == Long.MIN_VALUE) {
            Long.MAX_VALUE
        } else {
            nowMs - lastPublishedAtMs
        }
        if (!force && lastPublishedMediaId == mediaId && elapsed in 0L until throttleIntervalMs) {
            return ForegroundDirective.NoOp
        }

        lastPublishedAtMs = nowMs
        lastPublishedMediaId = mediaId
        ForegroundDirective.StartOrUpdate(
            state = state,
            startService = false,
        )
    }

    fun onSessionStopped(
        mediaId: String,
        nowMs: Long,
    ): ForegroundDirective = synchronized(lock) {
        val removed = active.remove(mediaId) != null
        if (!removed) return ForegroundDirective.NoOp

        if (active.isEmpty()) {
            if (!serviceRunning) return ForegroundDirective.NoOp
            serviceRunning = false
            lastPublishedAtMs = Long.MIN_VALUE
            lastPublishedMediaId = null
            return ForegroundDirective.Stop
        }

        val nextPrimary = active.entries.first()
        lastPublishedAtMs = nowMs
        lastPublishedMediaId = nextPrimary.key
        ForegroundDirective.StartOrUpdate(
            state = nextPrimary.value,
            startService = false,
        )
    }

    fun activeCount(): Int = synchronized(lock) { active.size }

    fun isServiceRunning(): Boolean = synchronized(lock) { serviceRunning }

    fun currentDisplayed(): TranscriptionNotificationState? = synchronized(lock) {
        active.values.firstOrNull()
    }

    companion object {
        const val DEFAULT_THROTTLE_MS = 1_000L
    }
}

/** Abstraction over [TranscriptionForegroundService] so [TranscriptionCoordinator] stays JVM-testable. */
interface TranscriptionForegroundHost {
    fun startOrUpdate(state: TranscriptionNotificationState, startService: Boolean)
    fun stop()
}

internal class AndroidTranscriptionForegroundHost(
    private val context: Context,
) : TranscriptionForegroundHost {
    override fun startOrUpdate(state: TranscriptionNotificationState, startService: Boolean) {
        TranscriptionForegroundService.startOrUpdate(context, state, startService)
    }

    override fun stop() {
        TranscriptionForegroundService.stop(context)
    }
}

/**
 * Runs [block] while catching Android 12–16 foreground service start refusals
 * (`ForegroundServiceStartNotAllowedException`, `IllegalStateException`, `SecurityException`)
 * so best-effort transcription never crashes when handed off from a backgrounded state.
 */
internal inline fun runSafeForegroundCall(
    onRefused: (Throwable) -> Unit = {},
    block: () -> Unit,
): Boolean = try {
    block()
    true
} catch (e: IllegalStateException) {
    onRefused(e)
    false
} catch (e: SecurityException) {
    onRefused(e)
    false
}

/**
 * Platform operations for a [TranscriptionForegroundService] instance, abstracted so the
 * synchronized notification & pre-`startForeground` stop lifecycle is directly JVM-testable.
 */
internal interface ForegroundServiceOps {
    fun startForegroundWithState(state: TranscriptionNotificationState): Boolean
    fun updateNotification(state: TranscriptionNotificationState): Boolean
    fun stopForegroundRemove()
    fun cancelNotification()
    fun stopSelfNow()
    fun refreshWakeLock()
    fun releaseWakeLock()
}

/**
 * Thread-safe lifecycle & notification gate shared between [TranscriptionForegroundService]
 * callbacks (main thread) and `startOrUpdate` / `stop` calls (`Dispatchers.IO`):
 * - Serializes `inForeground`, `destroyed`, `stopRequested`, `notify`, and `cancel` under a single
 *   [lock] so `updateIfRunning()` can never post a ghost ongoing notification after teardown.
 * - Ensures `stop()` only calls `stopForegroundAndSelf` directly when `inForeground == true`;
 *   when stopped before `onStartCommand()` enters foreground, leaves `stopRequested = true` so
 *   `onStartCommand()` satisfies Android 12–16's `startForegroundService()` contract first and
 *   then tears down cleanly.
 */
internal class ForegroundServiceLifecycle {
    private class InstanceState(
        val ops: ForegroundServiceOps,
        var inForeground: Boolean = false,
        var destroyed: Boolean = false,
    )

    private val lock = Any()
    private val instances = java.util.IdentityHashMap<ForegroundServiceOps, InstanceState>()
    private var running: InstanceState? = null
    private var latestState: TranscriptionNotificationState? = null
    private var stopRequested: Boolean = false

    fun latestStateSnapshot(): TranscriptionNotificationState? = synchronized(lock) { latestState }

    fun onCreated(ops: ForegroundServiceOps) {
        synchronized(lock) {
            val inst = instances.getOrPut(ops) { InstanceState(ops) }
            inst.destroyed = false
            inst.inForeground = false
            running = inst
        }
    }

    fun onStartCommand(
        ops: ForegroundServiceOps,
        intentState: TranscriptionNotificationState?,
    ): Boolean = synchronized(lock) {
        val inst = instances.getOrPut(ops) { InstanceState(ops) }
        val state = latestState ?: intentState
        if (stopRequested || state == null) {
            // Satisfy Android's startForegroundService() contract if we haven't entered
            // foreground yet, then immediately tear down cleanly.
            if (!inst.inForeground) {
                val fallback = state ?: TranscriptionNotificationState(
                    feedId = "",
                    epId = "",
                    episodeTitle = "",
                )
                if (ops.startForegroundWithState(fallback)) {
                    inst.inForeground = true
                }
            }
            stopInstanceLocked(inst)
            return false
        }
        if (!ops.startForegroundWithState(state)) {
            stopInstanceLocked(inst)
            return false
        }
        inst.inForeground = true
        ops.refreshWakeLock()
        true
    }

    fun onDestroyed(ops: ForegroundServiceOps) {
        synchronized(lock) {
            val inst = instances.remove(ops)
            inst?.destroyed = true
            inst?.inForeground = false
            if (running?.ops === ops) {
                running = null
            }
            ops.releaseWakeLock()
        }
    }

    fun updateIfRunning(
        ops: ForegroundServiceOps,
        state: TranscriptionNotificationState,
    ): Boolean = synchronized(lock) {
        val inst = instances[ops] ?: return false
        updateIfRunningLocked(inst, state)
    }

    fun stopInstance(ops: ForegroundServiceOps) {
        synchronized(lock) {
            val inst = instances[ops] ?: InstanceState(ops)
            stopInstanceLocked(inst)
        }
    }

    fun startOrUpdate(
        state: TranscriptionNotificationState,
        startService: Boolean,
        launchForegroundService: () -> Unit,
    ) {
        val shouldStartService = synchronized(lock) {
            if (startService) {
                stopRequested = false
                latestState = state
            } else if (stopRequested) {
                return
            } else {
                latestState = state
            }

            val current = running
            if (current != null && updateIfRunningLocked(current, state)) {
                return
            }
            startService
        }

        // Only invoke startForegroundService on initial start (avoid spamming failed background
        // starts on every 1 Hz progress tick if Android refused FGS promotion on handoff).
        if (!shouldStartService) return
        launchForegroundService()
    }

    fun stop() {
        synchronized(lock) {
            latestState = null
            stopRequested = true
            val current = running
            if (current != null && !current.destroyed && current.inForeground) {
                stopInstanceLocked(current)
            }
            // Otherwise, if startForegroundService() is still in flight (before onCreate or
            // between onCreate and onStartCommand), leave stopRequested = true so onStartCommand()
            // enters foreground briefly to satisfy Android 12–16's FGS contract before stopping.
        }
    }

    private fun updateIfRunningLocked(
        inst: InstanceState,
        state: TranscriptionNotificationState,
    ): Boolean {
        if (inst.destroyed || !inst.inForeground || stopRequested) return false
        val updated = inst.ops.updateNotification(state)
        if (updated) {
            inst.ops.refreshWakeLock()
        }
        return updated
    }

    private fun stopInstanceLocked(inst: InstanceState) {
        stopRequested = true
        inst.ops.releaseWakeLock()
        if (inst.inForeground) {
            inst.inForeground = false
            inst.ops.stopForegroundRemove()
        }
        inst.ops.cancelNotification()
        inst.ops.stopSelfNow()
    }
}

/**
 * Foreground service (`dataSync`) that keeps Pods and Layer's bound `:inference` process out of
 * Android 15/16's Cached Apps Freezer during interactive on-device transcription:
 * - Low-importance silent ongoing notification on channel `"transcription_progress"`
 * - Live truthful coverage + ETA + Pause/Cancel actions + tap-to-open-episode intent
 * - Bounded `PARTIAL_WAKE_LOCK` (`"pods:transcription"`, 10-minute rolling timeout refreshed on
 *   each update, guaranteed released on stop / timeout / destroy)
 * - Graceful fallback if Android refuses background FGS promotion (e.g., download handoff while
 *   backgrounded)
 */
class TranscriptionForegroundService : Service() {

    private val wakeLockLock = Any()
    private var wakeLock: PowerManager.WakeLock? = null

    private val serviceOps = object : ForegroundServiceOps {
        override fun startForegroundWithState(state: TranscriptionNotificationState): Boolean {
            ensureChannel()
            val notif = buildNotification(state)
            return enterForeground(notif)
        }

        override fun updateNotification(state: TranscriptionNotificationState): Boolean {
            ensureChannel()
            val notif = buildNotification(state)
            val nm = getSystemService(NotificationManager::class.java) ?: return false
            runCatching { nm.notify(NOTIF_ID, notif) }
            return true
        }

        override fun stopForegroundRemove() {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        }

        override fun cancelNotification() {
            runCatching {
                getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
            }
        }

        override fun stopSelfNow() {
            runCatching { stopSelf() }
        }

        override fun refreshWakeLock() {
            this@TranscriptionForegroundService.refreshWakeLock()
        }

        override fun releaseWakeLock() {
            this@TranscriptionForegroundService.releaseWakeLock()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        lifecycle.onCreated(serviceOps)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_PAUSE -> {
                val (feedId, epId) = resolveTargetIds(intent)
                val app = applicationContext as? PodsApp
                if (feedId != null && epId != null) {
                    app?.transcriptionCoordinator?.pause(feedId, epId)
                }
                if (app?.transcriptionCoordinator?.hasActiveInteractiveForeground() != true) {
                    stopForegroundAndSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_CANCEL -> {
                val (feedId, epId) = resolveTargetIds(intent)
                val app = applicationContext as? PodsApp
                if (feedId != null && epId != null) {
                    app?.transcriptionCoordinator?.cancel(feedId, epId)
                }
                if (app?.transcriptionCoordinator?.hasActiveInteractiveForeground() != true) {
                    stopForegroundAndSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopForegroundAndSelf()
                return START_NOT_STICKY
            }
            else -> {
                lifecycle.onStartCommand(serviceOps, stateFromIntent(intent))
                return START_NOT_STICKY
            }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "dataSync foreground service timeout reached (fgsType=$fgsType); stopping cleanly")
        stopForegroundAndSelf()
    }

    override fun onDestroy() {
        lifecycle.onDestroyed(serviceOps)
        super.onDestroy()
    }

    internal fun updateIfRunning(state: TranscriptionNotificationState): Boolean =
        lifecycle.updateIfRunning(serviceOps, state)

    internal fun stopForegroundAndSelf() {
        lifecycle.stopInstance(serviceOps)
    }

    private fun enterForeground(notif: Notification): Boolean = runSafeForegroundCall(
        onRefused = { err ->
            Log.w(TAG, "Foreground promotion refused for transcription service; continuing best-effort: ${err.message}")
        },
    ) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Transcription",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shows progress while transcribing podcast episodes on this device"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(state: TranscriptionNotificationState): Notification {
        val content = formatTranscriptionNotification(state)

        val openIntent = Intent(this, MainActivity::class.java).apply {
            if (state.feedId.isNotBlank() && state.epId.isNotBlank()) {
                action = MainActivity.ACTION_OPEN_EPISODE
                putExtra(MainActivity.EXTRA_FEED_ID, state.feedId)
                putExtra(MainActivity.EXTRA_EPISODE_ID, state.epId)
            }
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentPi = PendingIntent.getActivity(
            this,
            REQ_OPEN_EPISODE,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val pauseIntent = Intent(this, TranscriptionForegroundService::class.java).apply {
            action = ACTION_PAUSE
            putExtra(EXTRA_FEED_ID, state.feedId)
            putExtra(EXTRA_EP_ID, state.epId)
        }
        val pausePi = PendingIntent.getService(
            this,
            REQ_PAUSE,
            pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val cancelIntent = Intent(this, TranscriptionForegroundService::class.java).apply {
            action = ACTION_CANCEL
            putExtra(EXTRA_FEED_ID, state.feedId)
            putExtra(EXTRA_EP_ID, state.epId)
        }
        val cancelPi = PendingIntent.getService(
            this,
            REQ_CANCEL,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_pods_notification)
            .setContentTitle(content.title)
            .setContentText(content.contentText)
            .setContentIntent(contentPi)
            .setProgress(content.progressMax, content.progressCurrent, content.indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_pause, "Pause", pausePi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPi)
            .build()
    }

    private fun refreshWakeLock() {
        synchronized(wakeLockLock) {
            val pm = getSystemService(PowerManager::class.java) ?: return
            val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                wakeLock = this
            }
            runCatching { wl.acquire(WAKE_LOCK_TIMEOUT_MS) }
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockLock) {
            val wl = wakeLock
            wakeLock = null
            if (wl != null) {
                runCatching { if (wl.isHeld) wl.release() }
            }
        }
    }

    private fun resolveTargetIds(intent: Intent?): Pair<String?, String?> {
        val fallback = lifecycle.latestStateSnapshot()
        val feedId = intent?.getStringExtra(EXTRA_FEED_ID)?.takeIf { it.isNotBlank() }
            ?: fallback?.feedId?.takeIf { it.isNotBlank() }
        val epId = intent?.getStringExtra(EXTRA_EP_ID)?.takeIf { it.isNotBlank() }
            ?: fallback?.epId?.takeIf { it.isNotBlank() }
        return feedId to epId
    }

    private fun stateFromIntent(intent: Intent?): TranscriptionNotificationState? {
        intent ?: return null
        val feedId = intent.getStringExtra(EXTRA_FEED_ID) ?: return null
        val epId = intent.getStringExtra(EXTRA_EP_ID) ?: return null
        val title = intent.getStringExtra(EXTRA_EPISODE_TITLE).orEmpty()
        val coveredMs = intent.getLongExtra(EXTRA_COVERED_MS, 0L)
        val durationMs = intent.getLongExtra(EXTRA_DURATION_MS, -1L).takeIf { it > 0L }
        val etaMs = intent.getLongExtra(EXTRA_ETA_MS, -1L).takeIf { it >= 0L }
        val queuedAhead = intent.getIntExtra(EXTRA_QUEUED_AHEAD, -1).takeIf { it >= 0 }
        val thermalName = intent.getStringExtra(EXTRA_THERMAL)
        val thermal = thermalName?.let { runCatching { TranscriptThermalBanner.valueOf(it) }.getOrNull() }
            ?: TranscriptThermalBanner.NONE
        return TranscriptionNotificationState(
            feedId = feedId,
            epId = epId,
            episodeTitle = title,
            coveredMs = coveredMs,
            durationMs = durationMs,
            estimatedRemainingMs = etaMs,
            queuedAhead = queuedAhead,
            thermal = thermal,
        )
    }

    companion object {
        private const val TAG = "TranscriptionFgs"

        const val CHANNEL_ID = "transcription_progress"
        const val NOTIF_ID = 4203
        const val WAKE_LOCK_TAG = "pods:transcription"
        const val WAKE_LOCK_TIMEOUT_MS = 10L * 60_000L

        const val ACTION_START_OR_UPDATE = "dev.mandel.layer.pods.ACTION_TRANSCRIPTION_START_OR_UPDATE"
        const val ACTION_PAUSE = "dev.mandel.layer.pods.ACTION_TRANSCRIPTION_PAUSE"
        const val ACTION_CANCEL = "dev.mandel.layer.pods.ACTION_TRANSCRIPTION_CANCEL"
        const val ACTION_STOP = "dev.mandel.layer.pods.ACTION_TRANSCRIPTION_STOP"

        private const val EXTRA_FEED_ID = "feed_id"
        private const val EXTRA_EP_ID = "ep_id"
        private const val EXTRA_EPISODE_TITLE = "episode_title"
        private const val EXTRA_COVERED_MS = "covered_ms"
        private const val EXTRA_DURATION_MS = "duration_ms"
        private const val EXTRA_ETA_MS = "eta_ms"
        private const val EXTRA_QUEUED_AHEAD = "queued_ahead"
        private const val EXTRA_THERMAL = "thermal"

        private const val REQ_OPEN_EPISODE = 42031
        private const val REQ_PAUSE = 42032
        private const val REQ_CANCEL = 42033

        private val lifecycle = ForegroundServiceLifecycle()

        fun startOrUpdate(
            context: Context,
            state: TranscriptionNotificationState,
            startService: Boolean,
        ) {
            lifecycle.startOrUpdate(
                state = state,
                startService = startService,
                launchForegroundService = {
                    val intent = Intent(context, TranscriptionForegroundService::class.java).apply {
                        action = ACTION_START_OR_UPDATE
                        putExtra(EXTRA_FEED_ID, state.feedId)
                        putExtra(EXTRA_EP_ID, state.epId)
                        putExtra(EXTRA_EPISODE_TITLE, state.episodeTitle)
                        putExtra(EXTRA_COVERED_MS, state.coveredMs)
                        putExtra(EXTRA_DURATION_MS, state.durationMs ?: -1L)
                        putExtra(EXTRA_ETA_MS, state.estimatedRemainingMs ?: -1L)
                        putExtra(EXTRA_QUEUED_AHEAD, state.queuedAhead ?: -1)
                        putExtra(EXTRA_THERMAL, state.thermal.name)
                    }
                    runSafeForegroundCall(
                        onRefused = { err ->
                            Log.w(
                                TAG,
                                "Cannot start TranscriptionForegroundService (app likely backgrounded); " +
                                    "continuing best-effort: ${err.javaClass.simpleName}: ${err.message}",
                            )
                        },
                    ) {
                        ContextCompat.startForegroundService(context, intent)
                    }
                },
            )
        }

        fun stop(context: Context) {
            lifecycle.stop()
        }
    }
}
