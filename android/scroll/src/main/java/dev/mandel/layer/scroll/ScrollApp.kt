package dev.mandel.layer.scroll

import android.app.Application
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.scroll.ai.ImageReaderEngine
import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.net.BlueskyClient
import dev.mandel.layer.scroll.net.SessionStore
import dev.mandel.layer.scroll.sync.ScrollLayerSync
import dev.mandel.layer.scroll.ui.ImageCache
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

class ScrollApp : Application() {
    lateinit var images: ImageCache
        private set
    internal lateinit var controller: ScrollController
        private set

    override fun onCreate() {
        super.onCreate()
        // The first network call runs on IO. Keep TLS initialization off the cold launch path.
        val client by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .build()
        }
        val calls = okhttp3.Call.Factory { request -> client.newCall(request) }
        val repo = ScrollRepository(this)
        val bsky = BlueskyClient(calls, SessionStore(this))
        val sync = ScrollLayerSync(this, repo)
        images = ImageCache(this, calls)
        val reader = ImageReaderEngine(this, images, LayerInference(this))
        controller = ScrollController(repo, bsky, sync, reader)
        controller.start()
    }
}
