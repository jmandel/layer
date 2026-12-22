package dev.mandel.layer.pods.rss

import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.UserAgentMode
import dev.mandel.layer.pods.refresh.RefreshEngine
import dev.mandel.layer.pods.sync.Keys
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLException
import kotlin.coroutines.cancellation.CancellationException

/** Classification of the unified "Add show" input field. */
sealed interface AddShowInput {
    data object Empty : AddShowInput
    data class Search(val query: String) : AddShowInput
    data class Url(val normalizedUrl: String, val displayUrl: String) : AddShowInput
}

/** Validated, pre-parsed feed ready to be persisted atomically into SQLite. */
data class ValidatedFeed(
    val feedUrl: String,
    val parsed: ParsedFeed,
    val etag: String? = null,
    val lastModified: String? = null,
)

/** Outcome of fetching, auto-discovering, and validating a candidate podcast feed URL. */
sealed interface FeedValidationOutcome {
    data class Valid(val validated: ValidatedFeed) : FeedValidationOutcome
    data class SearchMatches(
        val query: String,
        val results: List<dev.mandel.layer.pods.model.PodcastSearchResult>,
        val message: String,
    ) : FeedValidationOutcome
    data class Invalid(
        val message: String,
        val canSuggestSearch: Boolean = false,
        val suggestedSearchQuery: String? = null,
    ) : FeedValidationOutcome
}

/**
 * Pure URL classification, canonical feed matching, HTML RSS/Atom auto-discovery,
 * and search-fallback query extraction for the unified "Add show" flow.
 */
object FeedDiscovery {
    private val SCHEME_PREFIXES = listOf("https://", "http://", "podcast://", "pcast://", "itpc://", "feed://")
    private val ALT_SCHEMES = listOf("podcast://", "pcast://", "itpc://", "feed://")
    private val DOMAIN_LABEL = Regex("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")
    private val ALPHA_TLD = Regex("^[A-Za-z]{2,24}$")
    private val LINK_TAG = Regex("(?is)<link\\b((?:[^<>\"']|\"[^\"]*\"|'[^']*')*)>")
    private val META_TAG = Regex("(?is)<meta\\b((?:[^<>\"']|\"[^\"]*\"|'[^']*')*)>")
    private val ATTR_PATTERN = Regex("""([A-Za-z_:][A-Za-z0-9_.:-]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))""")
    private val APPLE_PODCAST_ID = Regex("""(?i)^https?://(?:podcasts|itunes)\.apple\.com/[^?#]*?/id(\d+)(?:[/?#]|$)""")
    private val SPOTIFY_SHOW_URL = Regex("""(?i)^https?://open\.spotify\.com/(?:intl-[^/]+/)?show/[A-Za-z0-9]+(?:[/?#]|$)""")
    private val SPOTIFY_TITLE_SUFFIX = Regex("""(?i)\s*(?:\||[-–—])\s*podcast on spotify\s*$""")
    private val GENERIC_HOSTS = setOf(
        "www", "feeds", "feed", "rss", "podcast", "podcasts", "audio", "media", "cdn",
        "megaphone", "simplecast", "libsyn", "buzzsprout", "anchor", "spotify", "podbean",
        "transistor", "omny", "omnycontent", "acast", "art19", "npr", "apple", "soundcloud",
        "spreaker", "captivate", "audioboom", "fireside", "pdrl", "prx", "wondery", "stitcher",
        "pacific-content", "substack", "patreon", "youtube", "com", "org", "net", "fm", "io", "co",
    )
    private val GENERIC_PATH_SEGMENTS = setOf(
        "podcast", "podcasts", "show", "shows", "feed", "feeds", "rss", "xml", "atom",
        "episodes", "episode", "us", "gb", "ca", "au", "en", "public", "d", "playlist", "s",
    )

    /** Normalizes podcast URI schemes (`podcast://`, `pcast://`, `itpc://`, `feed://`) and bare domains to `http(s)://`. */
    fun normalizeFeedUrl(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        val lower = t.lowercase(Locale.ROOT)
        for (scheme in ALT_SCHEMES) {
            if (lower.startsWith(scheme)) {
                val rest = t.substring(scheme.length)
                val restLower = rest.lowercase(Locale.ROOT)
                return if (restLower.startsWith("http://") || restLower.startsWith("https://")) {
                    rest
                } else {
                    "https://$rest"
                }
            }
        }
        if (lower.startsWith("http://") || lower.startsWith("https://")) return t
        return "https://$t"
    }

    /** Classifies the unified Add Show input as Empty, Search query, or URL (auto-normalizing missing `https://`). */
    fun classifyInput(raw: String): AddShowInput {
        val t = raw.trim()
        if (t.isEmpty()) return AddShowInput.Empty
        if (t.any { it.isWhitespace() }) return AddShowInput.Search(t)

        val lower = t.lowercase(Locale.ROOT)
        if (SCHEME_PREFIXES.any { lower.startsWith(it) }) {
            val normalized = normalizeFeedUrl(t)
            val parsed = normalized.toHttpUrlOrNull()
            if (parsed != null && parsed.host.isNotBlank()) {
                return AddShowInput.Url(
                    normalizedUrl = normalized,
                    displayUrl = displayUrl(normalized),
                )
            }
            return AddShowInput.Search(t)
        }

        if (looksLikeBareDomainUrl(t)) {
            val normalized = "https://$t"
            if (normalized.toHttpUrlOrNull() != null) {
                return AddShowInput.Url(
                    normalizedUrl = normalized,
                    displayUrl = displayUrl(normalized),
                )
            }
        }

        return AddShowInput.Search(t)
    }

    private fun looksLikeBareDomainUrl(token: String): Boolean {
        if (token.isEmpty() || token.any { it.isWhitespace() }) return false
        val authorityEnd = token.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val authority = if (authorityEnd >= 0) token.substring(0, authorityEnd) else token
        if (authority.isEmpty() || '@' in authority) return false
        val hostPart = authority.substringBefore(':')
        val portPart = if (':' in authority) authority.substringAfter(':') else null
        if (portPart != null) {
            val port = portPart.toIntOrNull() ?: return false
            if (port !in 1..65535) return false
        }
        if ('.' !in hostPart || hostPart.startsWith('.') || hostPart.endsWith('.')) return false
        val labels = hostPart.split('.')
        if (labels.size < 2) return false
        if (!ALPHA_TLD.matches(labels.last())) return false
        return labels.all { DOMAIN_LABEL.matches(it) }
    }

    internal fun displayUrl(url: String): String = url
        .removePrefix("https://")
        .removePrefix("http://")
        .removePrefix("HTTPS://")
        .removePrefix("HTTP://")
        .trimEnd('/')

    /**
     * Scheme- and `www.`-normalized canonical URL for already-subscribed matching across
     * `http://` vs `https://`, `www.`, default ports, and trailing slashes.
     */
    fun canonicalFeedUrl(url: String): String {
        val norm = normalizeFeedUrl(url)
        val parsed = norm.toHttpUrlOrNull() ?: return norm.lowercase(Locale.ROOT).trimEnd('/')
        val host = parsed.host.lowercase(Locale.ROOT).removePrefix("www.")
        val defaultPort = (parsed.scheme == "https" && parsed.port == 443) || (parsed.scheme == "http" && parsed.port == 80)
        val portSuffix = if (defaultPort) "" else ":${parsed.port}"
        val path = parsed.encodedPath.trimEnd('/')
        val query = parsed.encodedQuery?.let { "?$it" }.orEmpty()
        return "$host$portSuffix$path$query"
    }

    /** Finds an existing subscribed (or archived) [Feed] matching [feedUrl] by feed ID or canonical URL. */
    fun findSubscribedFeed(feedUrl: String, feeds: Collection<Feed>): Feed? {
        if (feedUrl.isBlank() || feeds.isEmpty()) return null
        val norm = normalizeFeedUrl(feedUrl)
        val targetIdRaw = Keys.feed(feedUrl.trim())
        val targetIdNorm = Keys.feed(norm)
        feeds.firstOrNull { it.id == targetIdRaw || it.id == targetIdNorm }?.let { return it }
        val targetCanon = canonicalFeedUrl(norm)
        return feeds.firstOrNull { canonicalFeedUrl(it.url) == targetCanon }
    }

    /** Extracts numeric Apple Podcasts show ID from `podcasts.apple.com/.../id<digits>` URLs. */
    fun extractApplePodcastId(url: String): String? =
        APPLE_PODCAST_ID.find(url.trim())?.groupValues?.getOrNull(1)

    /** True for Spotify show links (`open.spotify.com/show/<id>`), which never expose public RSS feeds. */
    fun isSpotifyShowUrl(url: String): Boolean =
        SPOTIFY_SHOW_URL.containsMatchIn(url.trim())

    /** Extracts `<meta property="og:title" content="...">` (handling attribute order & HTML entities). */
    fun extractHtmlOgTitle(html: String): String? {
        if (html.isBlank()) return null
        for (match in META_TAG.findAll(html)) {
            val attrs = HashMap<String, String>(6)
            for (am in ATTR_PATTERN.findAll(match.groupValues[1])) {
                val name = am.groupValues[1].lowercase(Locale.ROOT)
                val value = am.groupValues[2].ifEmpty { am.groupValues[3].ifEmpty { am.groupValues[4] } }
                attrs[name] = value
            }
            val prop = (attrs["property"] ?: attrs["name"])?.trim()?.lowercase(Locale.ROOT)
            if (prop == "og:title") {
                val content = attrs["content"]?.trim().orEmpty()
                if (content.isNotEmpty()) {
                    return RssParser.cleanHtml(content).takeIf { it.isNotBlank() }
                }
            }
        }
        return null
    }

    /** Extracts a clean show title from a Spotify show page's `og:title` metadata. */
    fun extractSpotifyShowTitle(html: String): String? {
        val raw = extractHtmlOgTitle(html) ?: return null
        val cleaned = raw.replace(SPOTIFY_TITLE_SUFFIX, "").trim()
        if (cleaned.isEmpty() || cleaned.equals("Spotify", ignoreCase = true)) return null
        return cleaned
    }

    /**
     * Extracts candidate podcast RSS/Atom feed URLs from HTML `<link rel="alternate" ...>` tags,
     * resolving relative `href`s against [baseUrl] and prioritizing `application/rss+xml` before
     * `application/atom+xml` before generic XML.
     */
    fun discoverFeedUrlsFromHtml(html: String, baseUrl: String): List<String> {
        if (html.isBlank()) return emptyList()
        val base = baseUrl.toHttpUrlOrNull()
        val candidates = mutableListOf<Pair<Int, String>>()

        for (match in LINK_TAG.findAll(html)) {
            val attrText = match.groupValues[1]
            val attrs = HashMap<String, String>(8)
            for (am in ATTR_PATTERN.findAll(attrText)) {
                val name = am.groupValues[1].lowercase(Locale.ROOT)
                val value = am.groupValues[2].ifEmpty { am.groupValues[3].ifEmpty { am.groupValues[4] } }
                attrs[name] = value
            }

            val relTokens = attrs["rel"]?.lowercase(Locale.ROOT)?.split(Regex("\\s+")).orEmpty()
            if ("alternate" !in relTokens) continue

            val mime = attrs["type"]?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val hrefRaw = decodeBasicHtmlEntities(attrs["href"]?.trim().orEmpty())
            if (hrefRaw.isEmpty()) continue

            val titleLow = attrs["title"]?.lowercase(Locale.ROOT).orEmpty()
            val hrefLow = hrefRaw.lowercase(Locale.ROOT)
            val priority = when (mime) {
                "application/rss+xml" -> 0
                "application/atom+xml" -> 1
                "application/rdf+xml", "text/xml", "application/xml" -> {
                    if ("oembed" in hrefLow || "oembed" in titleLow || "osd.xml" in hrefLow || "opensearch" in titleLow) {
                        continue
                    }
                    2
                }
                else -> continue
            }

            // Skip WordPress comment feeds when other feeds exist by giving them lower priority
            val effectivePriority = if ("comments/feed" in hrefLow || "comments feed" in titleLow) {
                priority + 10
            } else {
                priority
            }

            val resolved = resolveUrl(base, hrefRaw) ?: continue
            candidates += effectivePriority to resolved
        }

        val seen = LinkedHashSet<String>()
        return candidates
            .sortedBy { it.first }
            .mapNotNull { (_, url) -> if (seen.add(url)) url else null }
    }

    private fun resolveUrl(base: HttpUrl?, href: String): String? {
        val resolved = if (base != null) base.resolve(href) else href.toHttpUrlOrNull()
        if (resolved == null) return null
        val scheme = resolved.scheme.lowercase(Locale.ROOT)
        return if (scheme == "http" || scheme == "https") resolved.toString() else null
    }

    private fun decodeBasicHtmlEntities(s: String): String = s
        .replace("&amp;", "&")
        .replace("&#38;", "&")
        .replace("&#x26;", "&")
        .replace("&#X26;", "&")

    /**
     * Derives a clean search query from a failed URL so the user can 1-tap "Search for it"
     * (e.g. `https://pacific-content.com/podcast/trailblazers/` -> `"trailblazers"`).
     */
    fun suggestSearchQueryFromUrl(rawUrl: String): String? {
        val norm = normalizeFeedUrl(rawUrl)
        val parsed = norm.toHttpUrlOrNull() ?: return null

        // Prefer meaningful path segments first (e.g. `/podcast/trailblazers/`)
        val pathSlug = parsed.pathSegments
            .asReversed()
            .map { seg ->
                seg.substringBefore('.')
                    .trim()
            }
            .firstOrNull { seg ->
                val low = seg.lowercase(Locale.ROOT)
                seg.length >= 2 &&
                    low !in GENERIC_PATH_SEGMENTS &&
                    !low.startsWith("id") &&
                    seg.any { it.isLetter() }
            }
        if (pathSlug != null) {
            return cleanSlugToQuery(pathSlug)
        }

        // Fallback to non-generic host label (e.g. `trailblazers.fm` -> `trailblazers`)
        val hostLabel = parsed.host
            .lowercase(Locale.ROOT)
            .split('.')
            .firstOrNull { it.length >= 2 && it !in GENERIC_HOSTS && it.any { c -> c.isLetter() } }
        return hostLabel?.let(::cleanSlugToQuery)
    }

    private fun cleanSlugToQuery(slug: String): String? {
        val cleaned = slug
            .replace('-', ' ')
            .replace('_', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        return cleaned.takeIf { it.length >= 2 }
    }
}

/**
 * Fetches and validates a candidate podcast feed URL BEFORE persisting anything to SQLite or Layer:
 * - Follows HTTP redirects and upgrades blocked cleartext `http://` to `https://`.
 * - Resolves `podcasts.apple.com/.../id<N>` links via the iTunes Lookup API.
 * - Detects HTML web pages and follows `<link rel="alternate" type="application/rss+xml">` (and Atom)
 *   auto-discovery links automatically, resolving relative URLs against the final post-redirect URL.
 * - Parses with [RssParser] and verifies at least 1 playable episode with an audio/media enclosure.
 * - Maps every network, HTTP, HTML, and XML failure to a calm, plain-English message.
 */
class FeedValidator(
    private val execute: (Request) -> Response,
) {
    constructor(http: OkHttpClient) : this({ req -> http.newCall(req).execute() })

    fun validate(rawUrl: String): FeedValidationOutcome {
        val normalized = FeedDiscovery.normalizeFeedUrl(rawUrl)
        val initialHttpUrl = normalized.toHttpUrlOrNull()
            ?: return FeedValidationOutcome.Invalid(
                message = "That doesn't look like a valid web address.",
                canSuggestSearch = true,
                suggestedSearchQuery = rawUrl.trim().takeIf { it.length >= 2 },
            )

        val fallbackQuery = FeedDiscovery.suggestSearchQueryFromUrl(normalized)

        // Convenience: resolve Apple Podcasts share links (`podcasts.apple.com/.../id<digits>`)
        FeedDiscovery.extractApplePodcastId(normalized)?.let { appleId ->
            val resolvedFeedUrl = resolveApplePodcastFeedUrl(appleId)
            return if (resolvedFeedUrl != null) {
                validateDirectFeed(resolvedFeedUrl, allowHtmlDiscovery = false, fallbackQuery = fallbackQuery)
            } else {
                FeedValidationOutcome.Invalid(
                    message = "Couldn't find a public podcast feed for that Apple Podcasts link.",
                    canSuggestSearch = fallbackQuery != null,
                    suggestedSearchQuery = fallbackQuery,
                )
            }
        }

        // Convenience: Spotify show links never expose RSS directly; look up `og:title` in podcast directory
        if (FeedDiscovery.isSpotifyShowUrl(normalized)) {
            return resolveSpotifyShowLink(normalized)
        }

        return validateDirectFeed(initialHttpUrl.toString(), allowHtmlDiscovery = true, fallbackQuery = fallbackQuery)
    }

    private fun resolveSpotifyShowLink(url: String): FeedValidationOutcome {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.5")
            .tag(UserAgentMode::class.java, UserAgentMode.CHROME)
            .build()
        val title = try {
            execute(req).use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body ?: return@use null
                val html = readBoundedBytes(body.source(), MAX_HTML_DISCOVERY_BYTES).toString(Charsets.UTF_8)
                FeedDiscovery.extractSpotifyShowTitle(html)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }

        if (title.isNullOrBlank()) {
            return FeedValidationOutcome.Invalid(
                message = "Spotify links don't include a public RSS feed — try searching by show name.",
                canSuggestSearch = false,
            )
        }

        val searchResults = PodcastSearchClient(execute).search(title).getOrDefault(emptyList())
        return if (searchResults.isNotEmpty()) {
            FeedValidationOutcome.SearchMatches(
                query = title,
                results = searchResults,
                message = "Spotify links don't include a public RSS feed — choose the show below to add it.",
            )
        } else {
            FeedValidationOutcome.Invalid(
                message = "Spotify links don't include a public RSS feed, and no matching public feed was found for \"$title\".",
                canSuggestSearch = true,
                suggestedSearchQuery = title,
            )
        }
    }

    private fun resolveApplePodcastFeedUrl(appleId: String): String? {
        val lookupUrl = "https://itunes.apple.com/lookup?id=$appleId&entity=podcast"
        val req = Request.Builder()
            .url(lookupUrl)
            .tag(UserAgentMode::class.java, UserAgentMode.ANTENNAPOD)
            .build()
        return try {
            execute(req).use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                PodcastSearchClient.parseItunesSearchJson(body).firstOrNull()?.feedUrl
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private fun validateDirectFeed(
        url: String,
        allowHtmlDiscovery: Boolean,
        fallbackQuery: String?,
    ): FeedValidationOutcome {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/rss+xml, application/atom+xml, application/xml, text/xml, text/html;q=0.9, */*;q=0.5")
            .tag(UserAgentMode::class.java, UserAgentMode.AUTO)
            .build()

        return try {
            var usedHttpsUpgrade = false
            val response = try {
                execute(req)
            } catch (t: Throwable) {
                if (!RefreshEngine.isCleartextError(t)) throw t
                val httpsReq = RefreshEngine.upgradeHttpToHttps(req) ?: throw t
                usedHttpsUpgrade = true
                execute(httpsReq)
            }

            response.use { resp ->
                if (resp.code !in 200..299) {
                    return mapHttpFailure(resp.code, fallbackQuery)
                }
                val body = resp.body
                    ?: return FeedValidationOutcome.Invalid(
                        message = "That link came back empty.",
                        canSuggestSearch = true,
                        suggestedSearchQuery = fallbackQuery,
                    )

                val finalUrl = resp.request.url.toString()
                val effectiveSavedUrl = if (usedHttpsUpgrade) {
                    RefreshEngine.upgradeHttpToHttps(req)?.url?.toString() ?: finalUrl
                } else {
                    url
                }
                val source = body.source()
                val isHtml = RefreshEngine.inspectResponseForHtml(resp.header("Content-Type"), source) != null

                if (isHtml) {
                    if (!allowHtmlDiscovery) {
                        return FeedValidationOutcome.Invalid(
                            message = "That link isn't a podcast feed.",
                            canSuggestSearch = true,
                            suggestedSearchQuery = fallbackQuery,
                        )
                    }
                    val htmlBytes = readBoundedBytes(source, MAX_HTML_DISCOVERY_BYTES)
                    val html = htmlBytes.toString(Charsets.UTF_8)
                    val pageQuery = fallbackQuery ?: FeedDiscovery.extractHtmlOgTitle(html)
                    val discovered = FeedDiscovery.discoverFeedUrlsFromHtml(html, baseUrl = finalUrl)
                    if (discovered.isEmpty()) {
                        return FeedValidationOutcome.Invalid(
                            message = "That page doesn't link to a podcast audio feed — try searching by show name.",
                            canSuggestSearch = pageQuery != null,
                            suggestedSearchQuery = pageQuery,
                        )
                    }
                    return tryDiscoveredCandidates(discovered, pageQuery)
                }

                val parsed = try {
                    source.inputStream().use { RssParser.parse(it, baseUrl = finalUrl) }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    return FeedValidationOutcome.Invalid(
                        message = "That link isn't a podcast feed.",
                        canSuggestSearch = true,
                        suggestedSearchQuery = fallbackQuery,
                    )
                }

                if (parsed.episodes.isEmpty()) {
                    return if (parsed.title.isNotBlank()) {
                        FeedValidationOutcome.Invalid(
                            message = "This feed doesn't have any playable episodes.",
                            canSuggestSearch = true,
                            suggestedSearchQuery = parsed.title.trim(),
                        )
                    } else {
                        FeedValidationOutcome.Invalid(
                            message = "That link isn't a podcast feed.",
                            canSuggestSearch = true,
                            suggestedSearchQuery = fallbackQuery,
                        )
                    }
                }

                FeedValidationOutcome.Valid(
                    ValidatedFeed(
                        feedUrl = effectiveSavedUrl,
                        parsed = parsed,
                        etag = resp.header("ETag"),
                        lastModified = resp.header("Last-Modified"),
                    ),
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            mapThrowableFailure(t, fallbackQuery)
        }
    }

    private fun tryDiscoveredCandidates(
        candidates: List<String>,
        pageQuery: String?,
    ): FeedValidationOutcome {
        for (candidate in candidates.take(MAX_DISCOVERED_CANDIDATES)) {
            when (val outcome = validateDirectFeed(candidate, allowHtmlDiscovery = false, fallbackQuery = pageQuery)) {
                is FeedValidationOutcome.Valid -> return outcome
                is FeedValidationOutcome.SearchMatches -> return outcome
                is FeedValidationOutcome.Invalid -> Unit
            }
        }
        // None of the page's <link rel="alternate"> feeds yielded playable podcast audio (e.g. WordPress blog RSS).
        // Preserve the page's own slug/title as suggestedSearchQuery instead of the rejected blog feed's title!
        return FeedValidationOutcome.Invalid(
            message = "That page doesn't link to a podcast audio feed — try searching by show name.",
            canSuggestSearch = pageQuery != null,
            suggestedSearchQuery = pageQuery,
        )
    }

    private fun readBoundedBytes(source: okio.BufferedSource, maxBytes: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var remaining = maxBytes
        while (remaining > 0L) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val n = source.read(buf, 0, toRead)
            if (n < 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        return out.toByteArray()
    }

    private fun mapHttpFailure(code: Int, fallbackQuery: String?): FeedValidationOutcome.Invalid = when (code) {
        404, 410 -> FeedValidationOutcome.Invalid(
            message = "No podcast feed was found at that link.",
            canSuggestSearch = true,
            suggestedSearchQuery = fallbackQuery,
        )
        401, 403 -> FeedValidationOutcome.Invalid(
            message = "This feed is private or blocked access.",
            canSuggestSearch = false,
        )
        429 -> FeedValidationOutcome.Invalid(
            message = "That server asked to wait before trying again.",
            canSuggestSearch = false,
        )
        in 500..599 -> FeedValidationOutcome.Invalid(
            message = "That server is having trouble right now.",
            canSuggestSearch = false,
        )
        else -> FeedValidationOutcome.Invalid(
            message = "Couldn't load a podcast feed from that link.",
            canSuggestSearch = true,
            suggestedSearchQuery = fallbackQuery,
        )
    }

    private fun mapThrowableFailure(t: Throwable, fallbackQuery: String?): FeedValidationOutcome.Invalid = when {
        RefreshEngine.isCleartextError(t) -> FeedValidationOutcome.Invalid(
            message = "Couldn't reach that server over a secure connection.",
            canSuggestSearch = true,
            suggestedSearchQuery = fallbackQuery,
        )
        t is SocketTimeoutException -> FeedValidationOutcome.Invalid(
            message = "That server took too long to respond.",
            canSuggestSearch = false,
        )
        t is SSLException -> FeedValidationOutcome.Invalid(
            message = "Couldn't make a secure connection to that server.",
            canSuggestSearch = false,
        )
        t is UnknownHostException || t is NoRouteToHostException || t is ConnectException || t is IOException ->
            FeedValidationOutcome.Invalid(
                message = "Couldn't reach that server.",
                canSuggestSearch = true,
                suggestedSearchQuery = fallbackQuery,
            )
        else -> FeedValidationOutcome.Invalid(
            message = "Couldn't load a podcast feed from that link.",
            canSuggestSearch = true,
            suggestedSearchQuery = fallbackQuery,
        )
    }

    companion object {
        private const val MAX_HTML_DISCOVERY_BYTES = 256L * 1024L
        private const val MAX_DISCOVERED_CANDIDATES = 3
    }
}
