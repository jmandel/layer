package dev.mandel.layer.scroll

import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.model.BlueskySession
import dev.mandel.layer.scroll.net.BlueskyClient
import dev.mandel.layer.scroll.sync.ScrollLayerSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

internal fun jsonOk(req: Request, body: String): Response = Response.Builder()
    .request(req)
    .protocol(Protocol.HTTP_1_1)
    .code(200)
    .message("OK")
    .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
    .build()

internal fun testSession() = BlueskySession(
    did = "did:plc:me",
    handle = "me.bsky.social",
    pds = "https://bsky.social",
    accessJwt = "jwt-access",
    refreshJwt = "jwt-refresh",
)

internal suspend fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
    withTimeout(timeoutMs) {
        while (!predicate()) {
            delay(10L)
        }
    }
}

internal fun buildController(
    store: InMemoryScrollStore = InMemoryScrollStore(),
    layerGateway: FakeLayerGateway = FakeLayerGateway().apply { available = false },
    session: BlueskySession? = testSession(),
    aiReader: AiReaderBackend? = null,
    httpHandler: (Request) -> Response = { req -> jsonOk(req, """{"feed":[]}""") },
): Triple<ScrollController, ScrollRepository, FakeLayerGateway> {
    val repo = ScrollRepository(store)
    val storedSession = arrayOf(session)
    val http = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain -> httpHandler(chain.request()) })
        .build()
    val bsky = BlueskyClient(
        http = http,
        loadSession = { storedSession[0] },
        saveSession = { storedSession[0] = it },
        clearSession = { storedSession[0] = null },
    )
    val layerSync = ScrollLayerSync(repo, layerGateway)
    val controller = ScrollController(
        repo = repo,
        bsky = bsky,
        layerSync = layerSync,
        imageReader = aiReader,
        ioDispatcher = Dispatchers.IO,
        parseDispatcher = Dispatchers.Default,
    )
    return Triple(controller, repo, layerGateway)
}
