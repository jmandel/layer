package dev.mandel.layer.pods

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.pods.db.PodsLocalPrefs
import dev.mandel.layer.pods.db.PodsRepository
import dev.mandel.layer.pods.db.TasteRepository
import dev.mandel.layer.pods.db.TranscriptRepository
import dev.mandel.layer.pods.download.EpisodeDownloader
import dev.mandel.layer.pods.download.PredictiveCacheManager
import dev.mandel.layer.pods.model.PodsController
import dev.mandel.layer.pods.playback.AdCutEngine
import dev.mandel.layer.pods.playback.AdCutPlaybackEngine
import dev.mandel.layer.pods.playback.PassthroughAdCutEngine
import dev.mandel.layer.pods.playback.PodsPlaybackService
import dev.mandel.layer.pods.playback.PodsUserAgentInterceptor
import dev.mandel.layer.pods.refresh.RefreshEngine
import dev.mandel.layer.pods.sync.PodsLayerSync
import dev.mandel.layer.pods.taste.TasteInference
import dev.mandel.layer.pods.transcript.TranscriptResolver
import dev.mandel.layer.pods.transcript.TranscriptionCoordinator
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class PodsApp : Application(), PodsController.Provider {

    lateinit var repo: PodsRepository
        private set

    lateinit var transcriptRepo: TranscriptRepository
        private set

    lateinit var tasteRepo: TasteRepository
        private set

    lateinit var localPrefs: PodsLocalPrefs
        private set

    lateinit var httpClient: OkHttpClient
        private set

    lateinit var layerInference: LayerInference
        private set

    lateinit var transcriptResolver: TranscriptResolver
        private set

    lateinit var transcriptionCoordinator: TranscriptionCoordinator
        private set

    lateinit var tasteInference: TasteInference
        private set

    @Volatile
    var adCutEngine: AdCutEngine = PassthroughAdCutEngine

    lateinit var layerSync: PodsLayerSync
        private set

    lateinit var refreshEngine: RefreshEngine
        private set

    lateinit var downloader: EpisodeDownloader
        private set

    lateinit var predictiveCache: PredictiveCacheManager
        private set

    internal lateinit var localController: PodsControllerImpl
        private set

    // API-only binds use localController. The first normal consumer enables background work.
    val controllerImpl: PodsControllerImpl by lazy {
        localController.also { it.startBackground() }
    }

    override val controller: PodsController
        get() = controllerImpl

    override fun onCreate() {
        super.onCreate()

        repo = PodsRepository(this)
        transcriptRepo = TranscriptRepository(repo.dbHelper)
        tasteRepo = TasteRepository(repo.dbHelper)
        localPrefs = PodsLocalPrefs(this)
        layerInference = LayerInference(this)
        httpClient = OkHttpClient.Builder()
            .addInterceptor(PodsUserAgentInterceptor())
            .addNetworkInterceptor(PodsUserAgentInterceptor.Apply())
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        transcriptResolver = TranscriptResolver(transcriptRepo, httpClient)
        tasteInference = TasteInference(layerInference)

        adCutEngine = AdCutPlaybackEngine(
            context = this,
            httpClient = AdCutPlaybackEngine.newStreamingHttpClient(httpClient),
        )

        downloader = EpisodeDownloader(
            context = this,
            repo = repo,
            http = httpClient,
            onDownloadComplete = { feedId, epId, file ->
                val ep = repo.getEpisode(feedId, epId) ?: return@EpisodeDownloader
                val prefs = repo.getEffectiveFeedPrefs(feedId)
                if (prefs.removeAds) {
                    val plan = adCutEngine.analyzeDownloadedFile(file, ep, prefs)
                    if (plan.cuts.isNotEmpty() || plan.editMapJson != null) {
                        repo.updateAdCutInfo(
                            feedId = feedId,
                            episodeId = epId,
                            adCutCount = plan.cuts.size,
                            adCutTotalMs = plan.totalCutMs,
                            programmeDurationMs = plan.programmeDurationMs,
                            editMapJson = plan.editMapJson,
                        )
                    }
                }
                if (::transcriptionCoordinator.isInitialized) {
                    transcriptionCoordinator.onDownloadCompleted(feedId, epId, file)
                }
                if (::localController.isInitialized) {
                    localController.scheduleAutoTranscribeIfNeeded()
                }
            },
            protectedMediaIds = {
                buildSet {
                    PodsPlaybackService.instance?.currentLoadedMediaId()?.let(::add)
                    if (::localController.isInitialized) {
                        localController.playbackState.value.episode?.mediaId?.let(::add)
                    }
                }
            },
        )

        transcriptionCoordinator = TranscriptionCoordinator(
            context = this,
            repo = repo,
            transcriptRepo = transcriptRepo,
            resolver = transcriptResolver,
            downloader = downloader,
            layerInference = layerInference,
        )

        predictiveCache = PredictiveCacheManager(
            context = this,
            repo = repo,
            downloader = downloader,
            prefs = localPrefs,
        )

        refreshEngine = RefreshEngine(
            context = this,
            repo = repo,
            http = httpClient,
            onAutoDownloadCandidates = { candidates -> downloader.enqueue(candidates, requireUnmetered = true) },
        )

        layerSync = PodsLayerSync(
            context = this,
            repo = repo,
            localPrefs = localPrefs,
            currentlyPlayingMediaId = {
                val svc = PodsPlaybackService.instance
                if (svc != null) {
                    svc.currentActivelyPlayingMediaId()
                } else if (::localController.isInitialized) {
                    val st = localController.playbackState.value
                    if (st.isPlaying || localController.playbackCoordinator.isDesiredPlaying()) {
                        st.episode?.mediaId
                    } else {
                        null
                    }
                } else {
                    null
                }
            },
            onNewSubscriptionsFromLayer = { newFeedIds ->
                localController.refreshFeedIds(newFeedIds)
            },
            tasteRepo = tasteRepo,
            onRemoteEpisodeProgressApplied = { feedId, updates ->
                if (::localController.isInitialized) {
                    localController.onRemoteEpisodeProgressApplied(feedId, updates)
                }
            },
        )

        localController = PodsControllerImpl(
            context = this,
            repo = repo,
            localPrefs = localPrefs,
            layerSync = layerSync,
            refreshEngine = refreshEngine,
            downloader = downloader,
            predictiveCache = predictiveCache,
            http = httpClient,
            transcriptRepo = transcriptRepo,
            tasteRepo = tasteRepo,
            transcriptionCoordinator = transcriptionCoordinator,
            tasteInference = tasteInference,
            layerInference = layerInference,
        )

        // All SQLite, WorkManager, and Layer Binder startup runs off-main inside localController's
        // two-phase startup so Application.onCreate() completes in a few milliseconds.
        registerLayerPackageWatcher()
    }

    /**
     * Watches for `dev.mandel.layer` being installed or uninstalled while Pods is alive so Pods
     * upgrades to synced mode (or returns cleanly to standalone) without requiring a restart.
     */
    private fun registerLayerPackageWatcher() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.data?.schemeSpecificPart == LayerClient.LAYER_PACKAGE) {
                    layerSync.refreshAvailability()
                }
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
        }
    }
}
