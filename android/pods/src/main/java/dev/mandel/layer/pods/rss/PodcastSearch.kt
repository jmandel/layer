package dev.mandel.layer.pods.rss

import dev.mandel.layer.pods.model.PodcastSearchResult
import dev.mandel.layer.pods.model.UserAgentMode
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

/**
 * Pure OkHttp + `org.json` podcast directory search client backed by the public
 * Apple Podcasts / iTunes Search API (zero API key, zero extra dependencies).
 */
class PodcastSearchClient(
    private val execute: (Request) -> Response,
) {
    constructor(http: OkHttpClient) : this({ req -> http.newCall(req).execute() })

    fun search(query: String, limit: Int = DEFAULT_LIMIT): Result<List<PodcastSearchResult>> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return Result.success(emptyList())
        val url = buildSearchUrl(trimmed, limit.coerceIn(1, 50))
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .tag(UserAgentMode::class.java, UserAgentMode.ANTENNAPOD)
            .build()

        return try {
            execute(req).use { resp ->
                if (!resp.isSuccessful) {
                    return Result.failure(IOException("Couldn't search podcasts right now."))
                }
                val body = resp.body?.string().orEmpty()
                Result.success(parseItunesSearchJson(body))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            Result.failure(IOException("Couldn't reach the podcast directory. Check your connection."))
        }
    }

    companion object {
        const val DEFAULT_LIMIT = 20
        private val BASE_URL = "https://itunes.apple.com/search".toHttpUrl()

        fun buildSearchUrl(query: String, limit: Int = DEFAULT_LIMIT): HttpUrl =
            BASE_URL.newBuilder()
                .addQueryParameter("media", "podcast")
                .addQueryParameter("entity", "podcast")
                .addQueryParameter("limit", limit.coerceIn(1, 50).toString())
                .addQueryParameter("term", query.trim())
                .build()

        /**
         * Parses an iTunes Search / Lookup API JSON response, dropping entries without a usable
         * `http(s)://` `feedUrl` and deduplicating by [FeedDiscovery.canonicalFeedUrl].
         */
        fun parseItunesSearchJson(json: String): List<PodcastSearchResult> {
            if (json.isBlank()) return emptyList()
            val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
            val arr = root.optJSONArray("results") ?: return emptyList()

            val out = mutableListOf<PodcastSearchResult>()
            val seen = HashSet<String>()

            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val feedUrl = obj.optString("feedUrl", "").trim()
                val feedLower = feedUrl.lowercase(Locale.ROOT)
                if (!feedLower.startsWith("http://") && !feedLower.startsWith("https://")) continue

                val canon = FeedDiscovery.canonicalFeedUrl(feedUrl)
                if (!seen.add(canon)) continue

                val title = obj.optString("collectionName", "").trim()
                    .ifEmpty { obj.optString("trackName", "").trim() }
                if (title.isEmpty()) continue

                val author = obj.optString("artistName", "").trim()
                val rawArt = obj.optString("artworkUrl600", "").trim()
                    .ifEmpty { obj.optString("artworkUrl100", "").trim() }
                    .ifEmpty { obj.optString("artworkUrl60", "").trim() }
                val artworkUrl = upgradeKnownArtworkHttps(rawArt)
                val episodeCount = obj.optInt("trackCount", 0).coerceAtLeast(0)
                val genre = obj.optString("primaryGenreName", "").trim()

                out += PodcastSearchResult(
                    title = title,
                    author = author,
                    feedUrl = feedUrl,
                    artworkUrl = artworkUrl,
                    episodeCount = episodeCount,
                    genre = genre,
                )
            }
            return out
        }

        private fun upgradeKnownArtworkHttps(url: String): String {
            if (url.startsWith("http://", ignoreCase = true) && "mzstatic.com" in url.lowercase(Locale.ROOT)) {
                return "https://" + url.substring("http://".length)
            }
            return url
        }
    }
}
