package dev.mandel.layer.reed

import android.app.Application
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.reed.ai.ImageReaderEngine
import dev.mandel.layer.reed.db.ReedRepository
import dev.mandel.layer.reed.net.BlueskyClient
import dev.mandel.layer.reed.net.SessionStore
import dev.mandel.layer.reed.sync.ReedLayerSync
import dev.mandel.layer.reed.ui.ImageCache
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class ReedApp : Application() {
    lateinit var http: OkHttpClient
        private set
    lateinit var repo: ReedRepository
        private set
    lateinit var bsky: BlueskyClient
        private set
    lateinit var layerSync: ReedLayerSync
        private set
    lateinit var images: ImageCache
        private set
    lateinit var layerInference: LayerInference
        private set
    lateinit var imageReader: ImageReaderEngine
        private set
    lateinit var controller: ReedController
        private set

    override fun onCreate() {
        super.onCreate()
        http = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
        repo = ReedRepository(this)
        bsky = BlueskyClient(http, SessionStore(this))
        layerSync = ReedLayerSync(this, repo)
        images = ImageCache(this, http)
        layerInference = LayerInference(this)
        imageReader = ImageReaderEngine(this, images, layerInference)
        controller = ReedController(repo, bsky, layerSync, imageReader)
        controller.start()
    }
}
