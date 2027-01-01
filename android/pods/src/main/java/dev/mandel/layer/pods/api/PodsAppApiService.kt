package dev.mandel.layer.pods.api

import dev.mandel.layer.client.appapi.*
import dev.mandel.layer.pods.PodsApp
import dev.mandel.layer.pods.model.*
import dev.mandel.layer.pods.rss.FeedDiscovery
import dev.mandel.layer.pods.rss.RssParser
import dev.mandel.layer.pods.sync.Keys
import org.json.JSONArray
import org.json.JSONObject

class PodsAppApiService : BaseAppApiService() {
    override fun register(api: AppApiRegistry) = PodsApi(application as PodsApp).register(api)
}

private const val MAX_BATCH = 100
private fun invalid(message: String): Nothing = throw AppApiError("INVALID_ARGUMENT", message)
private fun missing(): Nothing = throw AppApiError("NOT_FOUND", "Unknown show or episode")
private fun JSONObject.string(key: String) = (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
    ?: invalid("Expected $key")
private fun JSONObject.flag(key: String): Boolean? = if (!has(key)) null else
    opt(key) as? Boolean ?: invalid("Expected boolean $key")
private fun JSONObject.limit() = optInt("limit", DEFAULT_LIST_LIMIT).coerceIn(1, MAX_LIST_LIMIT)
private fun JSONObject.offset() = optString("cursor", "0").toIntOrNull()?.takeIf { it >= 0 }
    ?: invalid("Invalid cursor")

private fun <T> JSONObject.page(rows: List<T>, render: (T) -> JSONObject): JSONObject {
    val size = limit()
    val page = JSONObject().put("items", JSONArray(rows.take(size).map(render)))
    if (rows.size > size) page.put("nextCursor", (offset() + size).toString())
    return page
}

private fun JSONObject.preferences(reset: Boolean = false): (FeedPrefs) -> FeedPrefs {
    val speed = if (has("speed")) (opt("speed") as? Number)?.toFloat()?.takeIf { it in 0.5f..3f }
        ?: invalid("Use speed from 0.5 to 3") else null
    if (reset && speed != null) invalid("Choose speed or resetSpeed")
    val auto = flag("autoDownload")
    return { it.copy(playbackSpeed = if (reset) null else speed ?: it.playbackSpeed,
        autoDownload = auto ?: it.autoDownload) }
}

internal class PodsApi(private val app: PodsApp) {
    private val controller = app.localController
    private val repo = app.repo
    private val transcripts = app.transcriptRepo

    fun register(api: AppApiRegistry) {
        val query = "query" to "string"
        val limit = "limit" to "integer"
        val cursor = "cursor" to "string"
        val feed = "feedId" to "string"
        val id = "id" to "string"
        val starred = "starred" to "boolean"
        val speed = "speed" to "number"
        val auto = "autoDownload" to "boolean"
        fun method(name: String, description: String, schema: JSONObject = inputSchema(),
                   mutating: Boolean = false, network: Boolean = false, sensitivity: String = "metadata",
                   handle: suspend (JSONObject) -> JSONObject) {
            api.method(name, description, mutating, network, sensitivity, inputSchema = schema) { args, _ ->
                controller.localReady.await()
                AppApiResult(handle(args))
            }
        }

        method("shows", "List subscriptions. archived defaults to false.",
            inputSchema(query, "archived" to "boolean", limit, cursor)) { a ->
            val q = a.optString("query").trim()
            val feeds = if (a.flag("archived") == true) repo.getArchivedFeeds() else repo.getAllFeeds()
            a.page(feeds.filter { it.title.contains(q, true) || it.author.contains(q, true) ||
                it.url.contains(q, true) }.drop(a.offset())) { show(it) }
        }
        method("find", "Search the online podcast directory for feed URLs (up to 50)",
            inputSchema(query, limit, required = listOf("query")), network = true) { a ->
            val results = controller.searchPodcasts(a.string("query"), a.limit()).getOrElse {
                throw AppApiError("SEARCH_FAILED", "Podcast search failed")
            }
            JSONObject().put("items", JSONArray(results.take(a.limit()).map {
                JSONObject().put("title", it.title).put("author", it.author).put("feedUrl", it.feedUrl)
                    .put("artworkUrl", it.artworkUrl).put("episodeCount", it.episodeCount).put("genre", it.genre)
            }))
        }
        method("episodes", "Search newest first. show is a feed ID, since is epoch milliseconds.",
            inputSchema("show" to "string", query, starred, "unplayed" to "boolean", "downloaded" to "boolean",
                "since" to "integer", limit, cursor)) { a ->
            a.page(repo.listEpisodes(a.optString("show").takeIf { it.isNotBlank() }, a.optString("query"),
                a.flag("starred"), a.flag("unplayed"), a.flag("downloaded"),
                if (a.has("since")) a.getLong("since") else null, a.limit() + 1, a.offset()), ::metadata)
        }
        method("episode", "Episode details and plain text notes. Supply feedId and id, or compound feedId:id.",
            inputSchema(feed, id, required = listOf("id"))) { a ->
            val ep = if (a.has("feedId")) resolve(a, requireMedia = false).episode else {
                val (fid, eid) = Keys.parseQueueId(a.string("id").replaceFirst(':', '.'))
                    ?: invalid("Supply feedId and id")
                resolve(fid, eid, requireMedia = false).episode
            }
            metadata(ep).put("summary", RssParser.cleanHtml(ep.summary))
                .put("notes", RssParser.cleanHtml(repo.getShowNotesHtml(ep.feedId, ep.id)))
                .put("mediaUrl", ep.mediaUrl).put("imageUrl", ep.imageUrl).put("guid", ep.guid)
                .put("season", ep.season).put("episodeNumber", ep.episodeNumber)
                .put("fileSizeBytes", ep.fileSizeBytes).put("playedAt", ep.playedAt)
                .put("programmeDurationMs", ep.programmeDurationMs)
        }
        method("transcript", "Read a local excerpt, up to 16000 characters. Pass cursor (char offset) to continue. Never starts transcription.",
            inputSchema(feed, id, "startMs" to "integer", "endMs" to "integer", "maxChars" to "integer", cursor,
                required = listOf("feedId", "id")), sensitivity = "private", handle = ::excerpt)
        method("play", "Start or resume playing an episode, or resume current playback if no episode is supplied",
            inputSchema(feed, id, "positionMs" to "integer"), mutating = true) { a ->
            if (a.has("feedId") || a.has("id")) {
                val resolved = resolve(a, requireMedia = true)
                if (a.has("positionMs")) {
                    val pos = a.getLong("positionMs").coerceAtLeast(0L)
                    controller.playEpisodeAt(resolved.episode.feedId, resolved.episode.id, pos)
                } else {
                    controller.play(PlayTarget.SpecificEpisode(resolved.episode.feedId, resolved.episode.id))
                }
                val state = controller.playbackState.value
                JSONObject().put("started", true).put("playing", state.isPlaying).put("episode", metadata(resolved.episode))
            } else {
                controller.play(PlayTarget.Resume)
                val state = controller.playbackState.value
                JSONObject().put("started", true).put("playing", state.isPlaying)
                    .put("episode", state.episode?.let(::metadata) ?: JSONObject.NULL)
            }
        }
        method("player", "Control playback: action is play, pause, toggle, or seek (with positionMs)",
            inputSchema("action" to "string", "positionMs" to "integer", required = listOf("action")), mutating = true) { a ->
            when (a.string("action").lowercase()) {
                "play" -> controller.play(PlayTarget.Resume)
                "pause" -> controller.pause()
                "toggle" -> controller.togglePlayPause()
                "seek" -> {
                    if (!a.has("positionMs")) invalid("Expected positionMs")
                    controller.seekTo(a.getLong("positionMs").coerceAtLeast(0L))
                }
                else -> invalid("Use action play, pause, toggle, or seek")
            }
            val state = controller.playbackState.value
            JSONObject().put("playing", state.isPlaying).put("positionMs", state.positionMs)
                .put("episode", state.episode?.let(::metadata) ?: JSONObject.NULL)
        }
        method("queue", "List Up Next and the parked episode", inputSchema(limit, cursor)) { a ->
            a.page(controller.queueState.value.drop(a.offset())) { metadata(it.episode) }
                .put("parked", controller.playbackState.value.episode?.let(::metadata) ?: JSONObject.NULL)
        }
        method("status", "Current player and download status") {
            val state = controller.playbackState.value
            JSONObject().put("playing", state.isPlaying).put("episode", state.episode?.let(::metadata) ?: JSONObject.NULL)
                .put("positionMs", state.positionMs).put("durationMs", state.durationMs).put("speed", state.speed)
                .put("activeDownloads", controller.downloadsState.value.activeCount)
        }

        method("subscribe", "Subscribe by RSS URL. Initial preferences apply only to new subscriptions.",
            inputSchema("url" to "string", speed, auto, required = listOf("url")), mutating = true, network = true) { a ->
            val url = a.string("url")
            val change = a.preferences()
            val existing = FeedDiscovery.findSubscribedFeed(url, repo.getAllFeeds(includeArchived = true))
            val result = if (existing != null) AddShowResult.Success(existing, true)
                else controller.addShowByUrl(url, null, null)
            when (result) {
                is AddShowResult.Failure -> throw AppApiError("INVALID_FEED", result.message)
                is AddShowResult.SearchMatches -> throw AppApiError("RSS_REQUIRED", result.message)
                is AddShowResult.Success -> {
                    if (!result.alreadySubscribed && (a.has("speed") || a.has("autoDownload")))
                        controller.configureShow(result.feed.id, change)
                    show(result.feed).put("alreadySubscribed", result.alreadySubscribed)
                }
            }
        }
        method("configure", "Set show speed (0.5–3), reset to default, or set auto-download",
            inputSchema("showId" to "string", speed, "resetSpeed" to "boolean", auto, required = listOf("showId")),
            mutating = true) { a ->
            val feed = repo.getFeed(a.string("showId")) ?: missing()
            val reset = a.flag("resetSpeed") == true
            if (!reset && !a.has("speed") && !a.has("autoDownload")) invalid("Supply a preference")
            controller.configureShow(feed.id, a.preferences(reset))
            show(feed)
        }

        fun batch(name: String, description: String, requireMedia: Boolean = true, action: suspend (List<QueuedEpisode>, JSONObject) -> Unit) {
            val fields = mutableListOf("episodes" to "array")
            if (name == "star") fields += starred
            val schema = inputSchema(*fields.toTypedArray(), required = listOf("episodes"))
            schema.getJSONObject("properties").getJSONObject("episodes")
                .put("items", inputSchema(feed, id, required = listOf("feedId", "id")))
                .put("minItems", 1).put("maxItems", MAX_BATCH)
            method(name, description, schema, mutating = true, network = name == "download") { a ->
                val array = a.optJSONArray("episodes") ?: invalid("Expected episodes")
                if (array.length() !in 1..MAX_BATCH) invalid("Supply 1 to $MAX_BATCH episodes")
                val rows = List(array.length()) { resolve(array.getJSONObject(it), requireMedia = requireMedia) }.distinctBy { it.episode.mediaId }
                action(rows, a)
                JSONObject().put("count", rows.size)
            }
        }
        batch("star", "Star episodes, or unstar with starred=false", requireMedia = false) { rows, a ->
            controller.setStarred(rows.map { it.episode }, a.flag("starred") ?: true)
        }
        batch("download", "Queue manual downloads, including while offline") { rows, _ ->
            app.downloader.enqueue(rows.map { it.episode.feedId to it.episode.id })
        }
        batch("queueAdd", "Append to Up Next, parking the first if idle") { rows, _ -> controller.editQueue(rows, true) }
        batch("queueRemove", "Remove from Up Next", requireMedia = false) { rows, _ -> controller.editQueue(rows, false) }
    }

    private fun resolve(a: JSONObject, requireMedia: Boolean = true) = resolve(a.string("feedId"), a.string("id"), requireMedia)
    private fun resolve(feedId: String, id: String, requireMedia: Boolean = true) = QueuedEpisode(
        repo.getEpisode(feedId, id)?.takeIf { !requireMedia || it.mediaUrl.isNotBlank() || it.localPath != null } ?: missing(),
        repo.getFeed(feedId) ?: missing(),
    )

    private fun show(feed: Feed): JSONObject {
        val prefs = repo.getFeedPrefs(feed.id)
        val effective = prefs.resolve(controller.showDefaults.value)
        return JSONObject().put("id", feed.id).put("title", feed.title).put("author", feed.author)
            .put("feedUrl", feed.url).put("archived", feed.archived).put("unplayedCount", feed.unplayedCount)
            .put("prefs", JSONObject().put("playbackSpeed", effective.playbackSpeed)
                .put("customSpeed", prefs.isPlaybackSpeedCustom).put("autoDownload", effective.autoDownload)
                .put("keepCount", effective.keepCount).put("autoRefresh", effective.autoRefresh)
                .put("removeAds", effective.removeAds))
    }

    private fun metadata(ep: Episode) = JSONObject().put("feedId", ep.feedId).put("id", ep.id)
        .put("showTitle", ep.showTitle).put("title", ep.title).put("publishedAt", ep.publishedAt)
        .put("durationMs", ep.durationMs).put("positionMs", ep.positionMs).put("played", ep.played)
        .put("starred", ep.starred).put("starredAt", ep.starredAt).put("downloadState", ep.downloadState.name)
        .put("hasTranscript", transcripts.hasTranscript(ep.feedId, ep.id))

    private fun excerpt(a: JSONObject): JSONObject {
        val ep = resolve(a, requireMedia = false).episode
        val start = if (a.has("startMs")) a.getLong("startMs") else 0L
        val end = if (a.has("endMs")) a.getLong("endMs") else Long.MAX_VALUE
        if (start < 0 || end <= start) invalid("Invalid transcript range")
        val max = a.optInt("maxChars", 4000).coerceIn(1, 16000)
        val offset = a.offset()
        val need = offset + max + 1
        val text = StringBuilder()
        val available = transcripts.visitSegments(ep.feedId, ep.id) { cue ->
            val time = cue.startMs ?: cue.sortMs
            if (time >= end) return@visitSegments false
            if (cue.endMs?.let { it <= start } ?: (time < start)) return@visitSegments true
            if (text.isNotEmpty()) text.append('\n')
            cue.speaker?.let { text.append(it).append(": ") }
            val remaining = (need - text.length).coerceAtLeast(0)
            text.append(cue.text, 0, minOf(cue.text.length, remaining))
            text.length < need
        }
        if (!available) throw AppApiError("NOT_AVAILABLE", "No local transcript")
        if (offset >= text.length) {
            return JSONObject().put("text", "").put("truncated", false)
        }
        val slice = text.substring(offset)
        val truncated = slice.length > max
        val size = when {
            !truncated -> slice.length
            slice[max - 1].isHighSurrogate() -> if (max == 1 && slice.length >= 2) 2 else max - 1
            else -> max
        }
        val more = size < slice.length
        return JSONObject().put("text", slice.substring(0, size)).put("truncated", more).apply {
            if (more) put("nextCursor", (offset + size).toString())
        }
    }
}
