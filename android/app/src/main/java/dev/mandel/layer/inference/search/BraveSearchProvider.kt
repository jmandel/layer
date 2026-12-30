package dev.mandel.layer.inference.search

import dev.mandel.layer.client.inference.*
import dev.mandel.layer.client.inference.InferenceErrorCode.*
import dev.mandel.layer.inference.awaitResponse
import dev.mandel.layer.inference.withImmediateCancelHook
import java.io.IOException
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

internal class BraveSearchProvider(builder: OkHttpClient.Builder = OkHttpClient.Builder()) : SearchProvider {
    override val id = "brave"
    override val kinds = SearchKind.entries.toSet()
    internal val http = builder.connectTimeout(5, SECONDS).readTimeout(15, SECONDS)
        .writeTimeout(5, SECONDS).callTimeout(18, SECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()

    private val unexpected = failure(PROVIDER_ERROR, "Brave Search returned an unexpected response.")

    override suspend fun search(request: SearchRequest, apiKey: String): SearchResult {
        val context = request.kind == SearchKind.CONTEXT
        val path = if (context) "llm/context" else "${request.kind.wire}/search"
        val url = "https://api.search.brave.com/res/v1/$path".toHttpUrl().newBuilder()
            .addQueryParameter("q", request.query)
            .addQueryParameter(if (context) "maximum_number_of_urls" else "count", request.count.toString())
        if (context) url.addQueryParameter("maximum_number_of_tokens", "4096")
        if (request.kind == SearchKind.WEB) {
            url.addQueryParameter("text_decorations", "false").addQueryParameter("result_filter", "web")
        }
        if (request.offset > 0) url.addQueryParameter("offset", request.offset.toString())
        request.country?.let { url.addQueryParameter("country", it.uppercase()) }
        request.freshness?.let { url.addQueryParameter("freshness", "p${it.first()}") }
        val call = http.newCall(Request.Builder().url(url.build()).header("Accept", "application/json")
            .header("X-Subscription-Token", apiKey).build())
        return try {
            withImmediateCancelHook(call::cancel) {
                call.awaitResponse().use { response ->
                    if (!response.isSuccessful) {
                        val body = response.peekBody(16_384).string()
                        return@use errorResponse(response.code, body)
                    }
                    // OkHttp transparently decompresses before this limit.
                    val source = response.body?.source() ?: return@use unexpected
                    if (source.request(2L * 1024 * 1024 + 1)) return@use unexpected
                    val result = normalize(JSONObject(source.buffer.readUtf8()), request)
                    // Check before JSON escaping, including snippets and URL fields.
                    if (result.results.any { it.containsKeyText(apiKey) }) unexpected else result
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            failure(NETWORK, "Could not reach Brave Search.")
        } catch (_: Exception) {
            unexpected
        }
    }

    private fun SearchItem.containsKeyText(key: String) =
        listOfNotNull(title, url, snippet, age, source, imageUrl, thumbnailUrl, duration).any { key in it } ||
            chunks.any { key in it }

    private fun errorResponse(status: Int, body: String): SearchResult {
        val root = runCatching { JSONObject(body) }.getOrNull()
        val code = root?.optJSONObject("error")?.opt("code") ?: root?.opt("code")
        return when {
            status == 401 || status == 422 && code == "SUBSCRIPTION_TOKEN_INVALID" ->
                failure(SIGN_IN_REQUIRED, "Reconnect Brave Search in Layer.")
            status == 422 -> failure(UNSUPPORTED_INPUT, "Brave Search rejected the search options.")
            status == 429 && code == "QUOTA_LIMITED" -> failure(QUOTA_EXCEEDED, "Search quota exhausted.")
            status == 429 -> failure(RATE_LIMITED, "Search rate limit reached. Try again later.")
            status == 400 && code == "OPTION_NOT_IN_PLAN" || status == 403 && code == "API_KEY_NOT_GRANTED" ->
                failure(PROVIDER_ERROR, "Your Brave Search plan doesn't include this kind.")
            else -> unexpected
        }
    }

    private fun normalize(root: JSONObject, request: SearchRequest): SearchResult.Success {
        val rows = when (request.kind) {
            SearchKind.WEB -> root.optJSONObject("web")?.optJSONArray("results")
            SearchKind.CONTEXT -> root.optJSONObject("grounding")?.optJSONArray("generic")
            else -> root.optJSONArray("results")
        } ?: JSONArray()
        var truncated = false
        fun clean(value: Any?, limit: Int = 512): String? {
            val text = (value as? String)?.replace(tags, " ")?.replace(entities) {
                when (it.value) {
                    "&amp;" -> "&"
                    "&lt;" -> "<"
                    "&gt;" -> ">"
                    "&quot;" -> "\""
                    "&nbsp;" -> " "
                    else -> "'"
                }
            }?.replace(spaces, " ")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (text.length <= limit) return text
            truncated = true
            return text.take(if (text[limit - 1].isHighSurrogate()) limit - 1 else limit)
        }
        fun url(value: Any?): String? {
            val raw = value as? String ?: return null
            if (raw.length > 4096) { truncated = true; return null }
            if (raw.any { it.isISOControl() }) return null
            return raw.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }
                ?.takeIf { it.toHttpUrlOrNull() != null }
        }

        val results = mutableListOf<SearchItem>()
        val seen = mutableSetOf<String>()
        for (i in 0 until rows.length()) {
            if (results.size == request.count) { truncated = true; break }
            val row = rows.getJSONObject(i)
            val page = url(row.opt("url")) ?: continue
            val image = url(row.optJSONObject("properties")?.opt("url")).takeIf { request.kind == SearchKind.IMAGES }
            if (!seen.add(image ?: page)) continue
            val meta = root.optJSONObject("sources")?.optJSONObject(page)
            val ages = meta?.optJSONArray("age")
            val age = ages?.let { array ->
                (0 until array.length()).firstNotNullOfOrNull { clean(array.opt(it)) }
            }
            val chunks = buildList {
                if (request.kind == SearchKind.CONTEXT) {
                    val snippets = row.optJSONArray("snippets") ?: JSONArray()
                    for (j in 0 until snippets.length()) {
                        if (size == 6) { truncated = true; break }
                        clean(snippets.opt(j), 2000)?.let { add(it) }
                    }
                }
            }
            val host = page.toHttpUrl().host
            results += SearchItem(
                title = clean(row.opt("title")) ?: clean(meta?.opt("title")) ?: host,
                url = page, snippet = clean(row.opt("description"), 1500), chunks = chunks,
                age = age ?: clean(row.opt("age")),
                source = clean(row.optJSONObject("meta_url")?.opt("hostname")) ?: host,
                imageUrl = image, thumbnailUrl = url(row.optJSONObject("thumbnail")?.opt("src")),
                duration = clean(row.optJSONObject("video")?.opt("duration")),
            )
        }
        return SearchResult.Success(id, request.kind, results, truncated)
    }

    private companion object {
        val tags = Regex("</?[a-zA-Z][^<>]*>")
        val entities = Regex("&(?:amp|lt|gt|quot|nbsp|apos|#39|#x27);")
        val spaces = Regex("\\s+")
    }
}
