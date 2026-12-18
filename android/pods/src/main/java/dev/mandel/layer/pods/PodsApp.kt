package dev.mandel.layer.pods

import android.app.Application
import dev.mandel.layer.pods.db.PodsLocalPrefs
import dev.mandel.layer.pods.db.PodsRepository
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
import dev.mandel.layer.pods.widget.PodsWidgets
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class PodsApp : Application(), PodsController.Provider {

    lateinit var repo: PodsRepository
        private set

    lateinit var localPrefs: PodsLocalPrefs
        private set

    lateinit var httpClient: OkHttpClient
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

    lateinit var controllerImpl: PodsControllerImpl
        private set

    override val controller: PodsController
        get() = controllerImpl

    override fun onCreate() {
        super.onCreate()

        repo = PodsRepository(this)
        localPrefs = PodsLocalPrefs(this)
        httpClient = OkHttpClient.Builder()
            .addInterceptor(PodsUserAgentInterceptor())
            .addNetworkInterceptor(PodsUserAgentInterceptor.Apply())
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        adCutEngine = AdCutPlaybackEngine(this, httpClient)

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
            },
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
            onAutoDownloadCandidates = { candidates -> downloader.enqueue(candidates) },
        )

        layerSync = PodsLayerSync(
            context = this,
            repo = repo,
            localPrefs = localPrefs,
            currentlyPlayingMediaId = {
                PodsPlaybackService.instance?.currentLoadedMediaId()
                    ?: if (::controllerImpl.isInitialized) controllerImpl.playbackState.value.episode?.mediaId else null
            },
            onNewSubscriptionsFromLayer = { newFeedIds ->
                controllerImpl.refreshFeedIds(newFeedIds)
            },
        )

        controllerImpl = PodsControllerImpl(
            context = this,
            repo = repo,
            localPrefs = localPrefs,
            layerSync = layerSync,
            refreshEngine = refreshEngine,
            downloader = downloader,
            predictiveCache = predictiveCache,
        )

        // All SQLite, WorkManager, and Layer Binder startup runs off-main inside controllerImpl's
        // two-phase startup so Application.onCreate() completes in a few milliseconds.
        PodsWidgets.install(this)
    }
}
