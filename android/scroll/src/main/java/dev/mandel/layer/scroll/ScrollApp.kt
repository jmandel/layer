package dev.mandel.layer.scroll

import android.app.Application
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.scroll.ai.ImageReaderEngine
import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.net.BlueskyClient
import dev.mandel.layer.scroll.net.SessionStore
import dev.mandel.layer.scroll.sync.ScrollLayerSync
import dev.mandel.layer.scroll.ui.ImageCache
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class ScrollApp : Application() {
    lateinit var http: OkHttpClient
        private set
    lateinit var repo: ScrollRepository
        private set
    lateinit var bsky: BlueskyClient
        private set
    lateinit var layerSync: ScrollLayerSync
        private set
    lateinit var images: ImageCache
        private set
    lateinit var layerInference: LayerInference
        private set
    lateinit var imageReader: ImageReaderEngine
        private set
    internal lateinit var controller: ScrollController
        private set

    override fun onCreate() {
        super.onCreate()
        http = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
        repo = ScrollRepository(this)
        bsky = BlueskyClient(http, SessionStore(this))
        layerSync = ScrollLayerSync(this, repo)
        images = ImageCache(this, http)
        layerInference = LayerInference(this)
        imageReader = ImageReaderEngine(this, images, layerInference)
        controller = ScrollController(repo, bsky, layerSync, imageReader)
        controller.start()
    }
}
