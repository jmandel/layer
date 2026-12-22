package dev.mandel.layer.pods.transcript

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.mandel.layer.pods.PodsApp
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.TranscriptLayerReadiness
import dev.mandel.layer.pods.playback.AdCutPlan
import dev.mandel.layer.pods.taste.EpisodeDigestBuilder
import dev.mandel.layer.pods.taste.ScoreCandidateInput
import dev.mandel.layer.pods.taste.BatchScoringResult
import dev.mandel.layer.pods.taste.TasteScoringMode
import kotlinx.coroutines.CancellationException
import java.io.File
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Schedules bounded overnight charging auto-transcription (`22:00–07:00` local, charging,
 * battery not low, storage not low) via unique WorkManager jobs.
 */
object AutoTranscribeScheduler {
    const val WORK_NAME = "pods_auto_transcribe_overnight"
    private const val CONTINUATION_DELAY_MIN = 2L

    fun syncSchedule(
        context: Context,
        anyFeedEnabled: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        isContinuation: Boolean = false,
        scheduleNextNight: Boolean = false,
    ) {
        val wm = runCatching { WorkManager.getInstance(context.applicationContext) }.getOrNull() ?: return
        if (!anyFeedEnabled) {
            wm.cancelUniqueWork(WORK_NAME)
            return
        }
        val initialDelayMs = when {
            isContinuation -> TimeUnit.MINUTES.toMillis(CONTINUATION_DELAY_MIN)
            scheduleNextNight -> AutoTranscribePlanner.millisUntilTomorrowOvernightWindow(nowMs, zone)
            else -> AutoTranscribePlanner.millisUntilNextOvernightWindow(nowMs, zone)
        }
        val constraints = Constraints.Builder()
            .setRequiresCharging(true)
            .setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true)
            .build()
        val req = OneTimeWorkRequestBuilder<AutoTranscribeWorker>()
            .setConstraints(constraints)
            .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            .build()
        val policy = if (isContinuation || scheduleNextNight) {
            ExistingWorkPolicy.REPLACE
        } else {
            // Never cancel an already-running overnight worker when a download completes during 22:00-07:00.
            ExistingWorkPolicy.KEEP
        }
        wm.enqueueUniqueWork(WORK_NAME, policy, req)
    }
}

/**
 * Bounded 8-minute-slice overnight charging worker:
 * 1. Verifies charging, battery >= 30%, free disk >= 1 GB, and thermal status below `SEVERE`.
 * 2. Selects eligible already-downloaded recent episodes via [AutoTranscribePlanner] (<=3 eps / 180 min/night).
 * 3. Uses publisher transcripts first when on unmetered Wi-Fi; otherwise runs local ASR checkpoints.
 * 4. After transcribing while still charging & cool, runs a free local Gemma 4 (`Privacy.LOCAL_ONLY`)
 *    Taste scoring pass over newly transcribed cached episodes when a Taste Profile is set!
 * 5. Enforces the 100 MB automatic transcript soft retention cap and schedules continuation if needed.
 */
class AutoTranscribeWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? PodsApp ?: return Result.success()
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()

        val feeds = app.repo.getAllFeeds(includeArchived = false)
        val defaults = app.repo.getShowDefaults()
        val feedPrefs = app.repo.getAllFeedPrefs()
        val anyEnabled = feeds.any { f -> (feedPrefs[f.id] ?: dev.mandel.layer.pods.model.FeedPrefs(f.id)).resolve(defaults).autoTranscribe }
        if (!anyEnabled) return Result.success()

        // Reschedule cleanly if woken outside overnight window or under battery/disk/thermal constraints
        if (!AutoTranscribePlanner.isInOvernightWindow(now, zone)) {
            AutoTranscribeScheduler.syncSchedule(applicationContext, anyFeedEnabled = true, nowMs = now, zone = zone)
            return Result.success()
        }
        if (!checkDeviceGuards()) {
            Log.i(TAG, "Device guards not met (charging/battery/storage/thermal); deferring overnight run.")
            return Result.retry()
        }

        val sliceDeadlineMs = now + SLICE_BUDGET_MS
        val minPub = now - AutoTranscribePlanner.MAX_EPISODE_AGE_DAYS * 86_400_000L
        val downloaded = app.repo.getRecentDownloadedUnplayedEpisodes(publishedSinceMs = minPub)
        val pairs = downloaded.map { it.feedId to it.id }
        val transcriptMetas = app.transcriptRepo.getTranscriptMetaByMediaIds(pairs)
        val nightKey = AutoTranscribePlanner.nightKeyFor(now, zone)
        val existingRuns = app.transcriptRepo.getNightRuns(nightKey)

        val asrReadiness = app.transcriptionCoordinator.probeLayerReadiness()
        val plan = AutoTranscribePlanner.selectCandidates(
            feeds = feeds,
            defaults = defaults,
            feedPrefsByFeedId = feedPrefs,
            downloadedEpisodes = downloaded,
            transcriptMetaByMediaId = transcriptMetas,
            existingNightRuns = existingRuns,
            nowMs = now,
            zone = zone,
            supportedLanguages = asrReadiness.supportedLanguages,
        )

        val readyTranscribedDownloads = downloaded.filter {
            transcriptMetas[it.mediaId]?.status == dev.mandel.layer.pods.model.TranscriptStatus.READY
        }

        if (plan.selected.isEmpty()) {
            // Still prune old ledger entries, score any already-transcribed unscored downloads locally,
            // and schedule tomorrow's 22:00 window so overnight automation continues every night.
            runOvernightLocalTastePass(
                app = app,
                feeds = feeds,
                newlyTranscribed = emptyList(),
                fallbackTranscribed = readyTranscribedDownloads,
                sliceDeadlineMs = sliceDeadlineMs,
            )
            app.transcriptRepo.pruneOldNightRuns(now - 14L * 86_400_000L)
            AutoTranscribeScheduler.syncSchedule(
                context = applicationContext,
                anyFeedEnabled = true,
                nowMs = System.currentTimeMillis(),
                zone = zone,
                scheduleNextNight = true,
            )
            return Result.success()
        }

        val newlyTranscribed = mutableListOf<Episode>()
        var hitSliceOrThermal = false
        val unmetered = isUnmeteredWifi()

        try {
            for (ep in plan.selected) {
                val remainingSlice = sliceDeadlineMs - System.currentTimeMillis()
                if (remainingSlice < MIN_REMAINING_SLICE_MS || !checkDeviceGuards()) {
                    hitSliceOrThermal = true
                    break
                }

                // 1. Publisher transcript first if on unmetered Wi-Fi and publisher sources exist.
                val pubSources = app.transcriptRepo.getTranscriptSources(ep.feedId, ep.id)
                if (unmetered && pubSources.isNotEmpty()) {
                    val fetch = app.transcriptResolver.fetchPublisherTranscript(
                        feedId = ep.feedId,
                        epId = ep.id,
                        durationMs = ep.durationMs.takeIf { it > 0L },
                    )
                    if (fetch is PublisherFetchResult.Success || fetch is PublisherFetchResult.NotModified) {
                        val reservedPub = app.transcriptRepo.reserveNightSlot(
                            nightKey = nightKey,
                            feedId = ep.feedId,
                            epId = ep.id,
                            maxDistinctPerNight = AutoTranscribePlanner.MAX_EPISODES_PER_NIGHT,
                        )
                        if (reservedPub) {
                            app.transcriptRepo.finishNightSlot(nightKey, ep.feedId, ep.id, AutoTranscribePlanner.RESULT_READY)
                        }
                        newlyTranscribed += ep
                        continue
                    }
                }

                // 2. Check Layer ASR readiness BEFORE reserving a nightly slot so an uninstalled model
                //    or missing permission never burns a nightly slot/budget.
                if (asrReadiness.readiness != TranscriptLayerReadiness.READY) {
                    app.localPrefs.autoTranscribeBlockedReason = TranscriptionCoordinator.readinessMessage(asrReadiness.readiness)
                    break
                } else {
                    app.localPrefs.autoTranscribeBlockedReason = null
                }

                val file = ep.localPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L } ?: continue

                val reserved = app.transcriptRepo.reserveNightSlot(
                    nightKey = nightKey,
                    feedId = ep.feedId,
                    epId = ep.id,
                    maxDistinctPerNight = AutoTranscribePlanner.MAX_EPISODES_PER_NIGHT,
                )
                if (!reserved) break

                val outcome = app.transcriptionCoordinator.runBackgroundSlice(
                    episode = ep,
                    file = file,
                    sliceDurationMs = remainingSlice,
                )
                app.transcriptRepo.finishNightSlot(nightKey, ep.feedId, ep.id, outcome.result)
                if (outcome.readinessBlockedReason != null) {
                    app.localPrefs.autoTranscribeBlockedReason = outcome.readinessBlockedReason
                }
                if (outcome.completedNow) {
                    newlyTranscribed += ep
                }
                if (outcome.thermalBlocked || outcome.result == AutoTranscribePlanner.RESULT_SLICE_LIMIT) {
                    hitSliceOrThermal = true
                    break
                }
            }

            // 3. Free overnight local Gemma 4 Taste scoring pass over newly/already transcribed episodes (while charging & cool!)
            if ((newlyTranscribed.isNotEmpty() || readyTranscribedDownloads.isNotEmpty()) && checkDeviceGuards()) {
                runOvernightLocalTastePass(
                    app = app,
                    feeds = feeds,
                    newlyTranscribed = newlyTranscribed,
                    fallbackTranscribed = readyTranscribedDownloads,
                    sliceDeadlineMs = sliceDeadlineMs,
                )
            }

            app.transcriptRepo.enforceAutomaticRetentionBudget()
            app.transcriptRepo.pruneOldNightRuns(now - 14L * 86_400_000L)
        } catch (ce: CancellationException) {
            throw ce
        }

        val finishedAt = System.currentTimeMillis()
        if (hitSliceOrThermal && AutoTranscribePlanner.isInOvernightWindow(finishedAt, zone)) {
            AutoTranscribeScheduler.syncSchedule(
                context = applicationContext,
                anyFeedEnabled = true,
                nowMs = finishedAt,
                zone = zone,
                isContinuation = true,
            )
        } else {
            // Always schedule tomorrow's 22:00 window on normal completion so overnight automation recurs!
            AutoTranscribeScheduler.syncSchedule(
                context = applicationContext,
                anyFeedEnabled = true,
                nowMs = finishedAt,
                zone = zone,
                scheduleNextNight = true,
            )
        }
        return Result.success()
    }

    /**
     * Overnight charging local pass (`Privacy.LOCAL_ONLY` via Gemma 4):
     * Evaluates newly transcribed (and unscored already-transcribed) cached episodes against the
     * user's Taste Profile for $0 with zero network calls and stores scores with `source = "local"`.
     */
    private suspend fun runOvernightLocalTastePass(
        app: PodsApp,
        feeds: List<dev.mandel.layer.pods.model.Feed>,
        newlyTranscribed: List<Episode>,
        fallbackTranscribed: List<Episode>,
        sliceDeadlineMs: Long,
    ) {
        val remaining = sliceDeadlineMs - System.currentTimeMillis()
        if (remaining < 30_000L || !checkDeviceGuards()) return
        val profile = app.tasteRepo.getProfile()
        if (profile.isEmpty) return

        val route = app.tasteInference.probeRouteInfo()
        if (!route.layerAvailable || !route.localAvailable || !route.localGranted) return

        val now = System.currentTimeMillis()
        val existingScores = app.tasteRepo.getValidScores(profile.revision, now)
        val feedsById = feeds.associateBy { it.id }

        // Prioritize newly transcribed episodes; also fill up to MAX_LOCAL_OVERNIGHT_SCORE_BATCH unscored cached episodes with transcripts.
        val targets = LinkedHashMap<String, Episode>()
        for (ep in newlyTranscribed) {
            if (!ep.played && ep.mediaId !in existingScores) targets[ep.mediaId] = ep
        }
        for (ep in fallbackTranscribed) {
            if (targets.size >= MAX_LOCAL_OVERNIGHT_SCORE_BATCH) break
            if (!ep.played && ep.mediaId !in existingScores && ep.mediaId !in targets) {
                targets[ep.mediaId] = ep
            }
        }
        if (targets.isEmpty()) return

        val candidates = targets.values.take(MAX_LOCAL_OVERNIGHT_SCORE_BATCH).mapIndexedNotNull { idx, ep ->
            val feed = feedsById[ep.feedId] ?: return@mapIndexedNotNull null
            val (meta, cues) = app.transcriptRepo.getTranscriptSnapshot(ep.feedId, ep.id)
            val excerpt = if (meta != null && cues.isNotEmpty()) {
                val plan = AdCutPlan.fromEditMapJson(app.repo.getEditMapJson(ep.feedId, ep.id), ep.durationMs)
                val timeline = TranscriptTimeline.build(
                    cues = cues,
                    coverage = meta.coverage,
                    timed = meta.timed,
                    adCutPlan = plan,
                    rawDurationMs = meta.durationMs ?: ep.durationMs.takeIf { it > 0L },
                    provenance = meta.source,
                )
                EpisodeDigestBuilder.selectTranscriptExcerpt(timeline.paragraphs, signal = null)
            } else null

            val digest = EpisodeDigestBuilder.build(
                ephemeralId = "e%02d".format(idx + 1),
                showTitle = feed.title,
                episode = ep,
                rawShowNotesHtml = app.repo.getShowNotesHtml(ep.feedId, ep.id),
                notesMaxChars = EpisodeDigestBuilder.SCORING_TARGET_NOTES_CHARS,
                excerpt = excerpt,
            )
            ScoreCandidateInput(
                episode = ep,
                feed = feed,
                digest = digest,
                digestHash = EpisodeDigestBuilder.computeDigestHash(digest),
            )
        }
        if (candidates.isEmpty()) return

        when (
            val res = app.tasteInference.scoreEpisodes(
                profile = profile,
                candidates = candidates,
                mode = TasteScoringMode.LOCAL_OVERNIGHT,
                nowMs = now,
            )
        ) {
            is BatchScoringResult.Success -> {
                app.tasteRepo.upsertScores(res.scores, now = now)
                Log.i(TAG, "Overnight local Taste scoring scored ${res.scores.size} transcribed episodes via Gemma.")
            }
            is BatchScoringResult.Failure -> {
                Log.i(TAG, "Overnight local Taste scoring skipped: ${res.message}")
            }
        }
    }

    private fun checkDeviceGuards(): Boolean {
        if (!isChargingWithSufficientBattery()) return false
        if (freeDataBytes() < MIN_FREE_STORAGE_BYTES) return false
        if (isThermallyConstrained()) return false
        return true
    }

    private fun isChargingWithSufficientBattery(): Boolean {
        val intent = applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return false
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        if (!charging) return false
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val pct = if (level >= 0) (level * 100) / scale else 100
        return pct >= MIN_BATTERY_PERCENT
    }

    private fun freeDataBytes(): Long = runCatching {
        val st = StatFs(applicationContext.filesDir.absolutePath)
        st.availableBytes
    }.getOrDefault(Long.MAX_VALUE)

    private fun isThermallyConstrained(): Boolean {
        val pm = applicationContext.getSystemService(PowerManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        } else {
            false
        }
    }

    private fun isUnmeteredWifi(): Boolean {
        val cm = applicationContext.getSystemService(ConnectivityManager::class.java) ?: return false
        return runCatching {
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "AutoTranscribeWorker"
        private const val SLICE_BUDGET_MS = 8L * 60_000L
        private const val MIN_REMAINING_SLICE_MS = 45_000L
        private const val MIN_BATTERY_PERCENT = 30
        private const val MIN_FREE_STORAGE_BYTES = 1L * 1024L * 1024L * 1024L // 1 GB
        private const val MAX_LOCAL_OVERNIGHT_SCORE_BATCH = 5
    }
}
