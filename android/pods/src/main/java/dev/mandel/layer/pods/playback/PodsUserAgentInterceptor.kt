package dev.mandel.layer.pods.playback

import dev.mandel.layer.pods.model.UserAgentMode
import okhttp3.Interceptor
import okhttp3.Response
import java.util.Locale

/**
 * Per-show User-Agent interceptor matching AntennaPod L's `UserAgentChoiceInterceptor`:
 * - `AUTO` (default): strips `User-Agent`; if an idempotent `GET`/`HEAD` returns HTTP >= 400
 *   or `text/html`, retries once with AntennaPod's UA.
 * - `ANTENNAPOD`: sends `AntennaPod/3.13.0`.
 * - `NONE`: strips `User-Agent`, no retry.
 * - `CHROME`: sends desktop Chrome UA.
 *
 * Attach `.tag(UserAgentMode::class.java, prefs.userAgent)` to any OkHttp `Request`.
 * Add this class as an application interceptor and [Apply] as a network interceptor so
 * OkHttp's default `okhttp/4.x` UA never leaks on `NONE`/`AUTO`.
 */
class PodsUserAgentInterceptor : Interceptor {
    internal enum class ResolvedChoice { ANTENNAPOD, NONE, CHROME }

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        if (req.tag(ResolvedChoice::class.java) != null) {
            return chain.proceed(req)
        }
        val mode = req.tag(UserAgentMode::class.java) ?: UserAgentMode.AUTO
        val first = firstChoice(mode)
        val response = chain.proceed(req.newBuilder().tag(ResolvedChoice::class.java, first).build())
        val idempotent = req.method == "GET" || req.method == "HEAD"
        if (mode != UserAgentMode.AUTO || !idempotent || !shouldRetry(response.code, response.header("Content-Type"))) {
            return response
        }
        response.close()
        return chain.proceed(req.newBuilder().tag(ResolvedChoice::class.java, ResolvedChoice.ANTENNAPOD).build())
    }

    class Apply : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            val choice = req.tag(ResolvedChoice::class.java) ?: return chain.proceed(req)
            val next = when (choice) {
                ResolvedChoice.NONE -> req.newBuilder().removeHeader("User-Agent").build()
                ResolvedChoice.ANTENNAPOD -> req.newBuilder().header("User-Agent", UA_ANTENNAPOD).build()
                ResolvedChoice.CHROME -> req.newBuilder().header("User-Agent", UA_CHROME).build()
            }
            return chain.proceed(next)
        }
    }

    companion object {
        const val UA_ANTENNAPOD = "AntennaPod/3.13.0"
        const val UA_CHROME =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        internal fun firstChoice(mode: UserAgentMode): ResolvedChoice = when (mode) {
            UserAgentMode.AUTO, UserAgentMode.NONE -> ResolvedChoice.NONE
            UserAgentMode.ANTENNAPOD -> ResolvedChoice.ANTENNAPOD
            UserAgentMode.CHROME -> ResolvedChoice.CHROME
        }

        internal fun shouldRetry(code: Int, contentType: String?): Boolean {
            if (code >= 400) return true
            return code in 200..299 && contentType != null &&
                contentType.lowercase(Locale.ROOT).startsWith("text/html")
        }
    }
}
