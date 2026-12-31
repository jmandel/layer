package dev.mandel.layer.pods.backup

import dev.mandel.layer.pods.model.AutoDeletePolicy
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.EpisodeDisplayPrefs
import dev.mandel.layer.pods.model.EpisodeQuote
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.FeedSortMode
import dev.mandel.layer.pods.model.LibraryExportFormat
import dev.mandel.layer.pods.model.ShowDefaults
import dev.mandel.layer.pods.model.UserAgentMode
import dev.mandel.layer.pods.rss.OpmlParser
import dev.mandel.layer.pods.sync.Keys
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

data class BackupFeed(
    val url: String,
    val title: String,
    val archived: Boolean = false,
)

data class BackupShowDefaultsPatch(
    val autoRefresh: Boolean? = null,
    val autoDownload: Boolean? = null,
    val autoDownloadKeep: Int? = null,
    val autoDeletePolicy: AutoDeletePolicy? = null,
    val removeAds: Boolean? = null,
    val playbackSpeed: Float? = null,
    val autoTranscribe: Boolean? = null,
)

data class BackupEpisodeDisplayPatch(
    val showDate: Boolean? = null,
    val showDuration: Boolean? = null,
    val descriptionLines: Int? = null,
    val showEpisodeArt: Boolean? = null,
    val showEpisodeNumber: Boolean? = null,
    val showFileSize: Boolean? = null,
    val showAdCutCount: Boolean? = null,
)

data class BackupEpisode(
    val id: String? = null,
    val guid: String? = null,
    val mediaUrl: String = "",
    val title: String = "",
    val publishedAt: Long = 0L,
    val played: Boolean = false,
    val playedAt: Long = 0L,
    val completedAt: Long = 0L,
    val starred: Boolean = false,
    val starredAt: Long = 0L,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
) {
    /** Canonical episode ID matching [Keys.episode] (preferring guid/mediaUrl, falling back to explicit id). */
    fun resolveId(): String? = Keys.episode(guid, mediaUrl) ?: id?.trim()?.takeIf { it.isNotEmpty() }
}

data class BackupQuote(
    val quoteId: String,
    val feedId: String,
    val feedUrl: String? = null,
    val epId: String,
    val startMs: Long? = null,
    val endMs: Long? = null,
    val displayMs: Long? = null,
    val body: String,
    val episodeTitle: String = "",
    val showTitle: String = "",
    val sourceKey: String? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    fun resolveFeedId(): String =
        feedUrl?.trim()?.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            ?.let(Keys::feed)
            ?: feedId

    fun toEpisodeQuote(): EpisodeQuote = EpisodeQuote(
        quoteId = quoteId,
        feedId = resolveFeedId(),
        epId = epId,
        startMs = startMs,
        endMs = endMs,
        displayMs = displayMs,
        body = body,
        episodeTitle = episodeTitle,
        showTitle = showTitle,
        sourceKey = sourceKey,
        createdAt = createdAt,
        updatedAt = updatedAt,
        deletedAt = null,
    )
}

data class ParsedLibraryBackup(
    val format: LibraryExportFormat,
    val version: Int = PodsBackup.BACKUP_VERSION,
    val feeds: List<BackupFeed> = emptyList(),
    val showDefaults: BackupShowDefaultsPatch? = null,
    val episodeDisplay: BackupEpisodeDisplayPatch? = null,
    /** Keyed by feedId (`Keys.feed(url)` or fallback feedId key). */
    val feedPrefsByFeedId: Map<String, FeedPrefs> = emptyMap(),
    /** Keyed by feedId (`Keys.feed(url)` or fallback feedId key). */
    val episodesByFeedId: Map<String, List<BackupEpisode>> = emptyMap(),
    /** Saved episode quotes (`episode_quotes`, P10). */
    val quotes: List<BackupQuote> = emptyList(),
)

data class LocalEpisodeState(
    val id: String,
    val guid: String? = null,
    val mediaUrl: String = "",
    val title: String = "",
    val publishedAt: Long = 0L,
    val played: Boolean = false,
    val playedAt: Long = 0L,
    val completedAt: Long = 0L,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
)

data class MergedEpisodeState(
    val played: Boolean,
    val playedAt: Long,
    val completedAt: Long,
    val positionMs: Long,
    val durationMs: Long,
    val changed: Boolean,
)

/**
 * Pure JVM export, parse, and lossless merge logic for Pods library backups:
 * - Standard OPML 2.0 XML (`.opml`) for portable feed lists across any podcast app.
 * - Versioned Full Pods Backup JSON (`.pods.json`, `v: 1`) carrying feeds, archived flags,
 *   global [ShowDefaults] + [EpisodeDisplayPrefs], sparse per-show [FeedPrefs], and optional
 *   per-episode playback history (`played`, `playedAt`, `completedAt`, `positionMs`, `durationMs`).
 *
 * Works identically with or without Layer installed.
 */
object PodsBackup {
    const val FORMAT_ID = "dev.mandel.layer.pods.backup"
    const val BACKUP_VERSION = 1
    const val MIME_OPML = "text/x-opml"
    const val MIME_JSON = "application/json"

    private val FILE_DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

    fun suggestedFileName(
        format: LibraryExportFormat,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val date = Instant.ofEpochMilli(nowMs).atZone(zone).format(FILE_DATE_FMT)
        return when (format) {
            LibraryExportFormat.OPML -> "pods-subscriptions-$date.opml"
            LibraryExportFormat.PODS_JSON -> "pods-backup-$date.pods.json"
        }
    }

    fun mimeType(format: LibraryExportFormat): String = when (format) {
        LibraryExportFormat.OPML -> MIME_OPML
        LibraryExportFormat.PODS_JSON -> MIME_JSON
    }

    /**
     * Generates standard OPML 2.0 XML for subscriptions, compatible with AntennaPod,
     * Pocket Casts, Apple Podcasts, Overcast, etc.
     */
    fun exportOpml(
        feeds: List<Feed>,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val sorted = FeedSortMode.sortFeeds(feeds.filter { !it.archived && it.url.isNotBlank() }, FeedSortMode.ALPHABETICAL)
        val created = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(nowMs).atZone(ZoneOffset.UTC))
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<opml version=\"2.0\">\n")
            append("  <head>\n")
            append("    <title>Pods Subscriptions</title>\n")
            append("    <dateCreated>").append(escapeXml(created)).append("</dateCreated>\n")
            append("  </head>\n")
            append("  <body>\n")
            for (feed in sorted) {
                val title = escapeXml(feed.title.ifBlank { feed.url })
                val url = escapeXml(feed.url.trim())
                append("    <outline type=\"rss\" text=\"").append(title)
                    .append("\" title=\"").append(title)
                    .append("\" xmlUrl=\"").append(url).append("\" />\n")
            }
            append("  </body>\n")
            append("</opml>\n")
        }
    }

    /**
     * Generates a versioned (`v: 1`) Full Pods Backup JSON string.
     * Keys `feedPrefs` and `episodes` by feed URL so the file is human-readable and self-contained.
     */
    fun exportJson(
        feeds: List<Feed>,
        showDefaults: ShowDefaults,
        episodeDisplayPrefs: EpisodeDisplayPrefs,
        feedPrefsByFeedId: Map<String, FeedPrefs>,
        touchedEpisodesByFeedId: Map<String, List<Episode>>,
        includePlaybackHistory: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
        quotes: List<EpisodeQuote> = emptyList(),
    ): String {
        val validFeeds = FeedSortMode.sortFeeds(feeds.filter { it.url.isNotBlank() }, FeedSortMode.ALPHABETICAL)
        val urlByFeedId = validFeeds.associate { it.id to it.url.trim() }

        val root = JSONObject().apply {
            put("format", FORMAT_ID)
            put("v", BACKUP_VERSION)
            put("exportedAt", nowMs)
            put("includePlaybackHistory", includePlaybackHistory)
        }

        val feedsArr = JSONArray()
        for (feed in validFeeds) {
            feedsArr.put(
                JSONObject().apply {
                    put("url", feed.url.trim())
                    put("title", feed.title.ifBlank { feed.url.trim() })
                    put("archived", feed.archived)
                },
            )
        }
        root.put("feeds", feedsArr)

        val displayObj = JSONObject().apply {
            put("showDate", episodeDisplayPrefs.showDate)
            put("showDuration", episodeDisplayPrefs.showDuration)
            put("descriptionLines", episodeDisplayPrefs.descriptionLines.coerceIn(0, 3))
            put("showEpisodeArt", episodeDisplayPrefs.showEpisodeArt)
            put("showEpisodeNumber", episodeDisplayPrefs.showEpisodeNumber)
            put("showFileSize", episodeDisplayPrefs.showFileSize)
            put("showAdCutCount", episodeDisplayPrefs.showAdCutCount)
        }
        val defaultsObj = JSONObject().apply {
            put("autoRefresh", showDefaults.autoRefresh)
            put("autoDownload", showDefaults.autoDownload)
            put("autoDownloadKeep", showDefaults.autoDownloadKeep.coerceIn(1, 50))
            put("autoDeletePolicy", showDefaults.autoDeletePolicy.wire)
            put("removeAds", showDefaults.removeAds)
            put("playbackSpeed", ShowDefaults.clampSpeed(showDefaults.playbackSpeed).toDouble())
            put("autoTranscribe", showDefaults.autoTranscribe)
            put("episodeDisplay", displayObj)
        }
        root.put("defaults", defaultsObj)

        val prefsObj = JSONObject()
        for (feed in validFeeds) {
            val p = feedPrefsByFeedId[feed.id] ?: continue
            if (!hasNonDefaultPrefs(p)) continue
            prefsObj.put(
                feed.url.trim(),
                JSONObject().apply {
                    if (p.autoRefresh != null) put("autoRefresh", p.autoRefresh)
                    if (p.autoDownload != null) put("autoDownload", p.autoDownload)
                    if (p.keepCount != null) put("keepCount", p.keepCount.coerceIn(1, 50))
                    if (p.autoDeletePolicy != null) put("autoDeletePolicy", p.autoDeletePolicy.wire)
                    if (p.removeAds != null) put("removeAds", p.removeAds)
                    if (p.playbackSpeed != null) put("playbackSpeed", ShowDefaults.clampSpeed(p.playbackSpeed).toDouble())
                    if (p.autoTranscribe != null) put("autoTranscribe", p.autoTranscribe)
                    if (p.userAgent != UserAgentMode.AUTO) put("userAgent", p.userAgent.wire)
                    if (p.pinnedExactWake) put("pinnedExactWake", true)
                },
            )
        }
        root.put("feedPrefs", prefsObj)

        if (includePlaybackHistory || touchedEpisodesByFeedId.isNotEmpty()) {
            val epsObj = JSONObject()
            for (feed in validFeeds) {
                val touched = touchedEpisodesByFeedId[feed.id]
                    ?.filter { ep ->
                        ep.starredAt > 0L || ep.starred || (includePlaybackHistory &&
                            (ep.played || ep.positionMs > 0L || ep.playedAt > 0L || ep.completedAt > 0L))
                    }
                    ?.sortedWith(compareByDescending<Episode> { if (includePlaybackHistory) it.playedAt else 0L }.thenByDescending { it.publishedAt }.thenBy { it.id })
                    .orEmpty()
                if (touched.isEmpty()) continue
                val arr = JSONArray()
                for (ep in touched) {
                    arr.put(
                        JSONObject().apply {
                            put("id", ep.id)
                            if (!ep.guid.isNullOrBlank()) put("guid", ep.guid)
                            if (ep.mediaUrl.isNotBlank()) put("mediaUrl", ep.mediaUrl)
                            if (ep.title.isNotBlank()) put("title", ep.title)
                            if (ep.publishedAt > 0L) put("publishedAt", ep.publishedAt)
                            if (ep.starredAt > 0L || ep.starred) {
                                put("starred", ep.starred)
                                put("starredAt", ep.starredAt.coerceAtLeast(1))
                            }
                            if (includePlaybackHistory) {
                                put("played", ep.played)
                                if (ep.playedAt > 0L) put("playedAt", ep.playedAt)
                                if (ep.completedAt > 0L) put("completedAt", ep.completedAt)
                                if (ep.positionMs > 0L) put("positionMs", ep.positionMs)
                            }
                            val dur = ep.effectiveDurationMs
                            if (dur > 0L) put("durationMs", dur)
                        },
                    )
                }
                val key = urlByFeedId[feed.id] ?: continue
                epsObj.put(key, arr)
            }
            if (includePlaybackHistory || epsObj.length() > 0) root.put("episodes", epsObj)
        }

        val liveQuotes = quotes
            .filter { it.deletedAt == null && it.quoteId.isNotBlank() && it.epId.isNotBlank() && it.body.isNotBlank() }
            .sortedWith(compareByDescending<EpisodeQuote> { it.createdAt }.thenBy { it.quoteId })
        if (liveQuotes.isNotEmpty()) {
            val quotesArr = JSONArray()
            for (q in liveQuotes) {
                quotesArr.put(
                    JSONObject().apply {
                        put("quoteId", q.quoteId)
                        put("feedId", q.feedId)
                        urlByFeedId[q.feedId]?.let { put("feedUrl", it) }
                        put("epId", q.epId)
                        if (q.startMs != null) put("startMs", q.startMs)
                        if (q.endMs != null) put("endMs", q.endMs)
                        if (q.displayMs != null) put("displayMs", q.displayMs)
                        put("body", q.body)
                        if (q.episodeTitle.isNotBlank()) put("episodeTitle", q.episodeTitle)
                        if (q.showTitle.isNotBlank()) put("showTitle", q.showTitle)
                        if (!q.sourceKey.isNullOrBlank()) put("sourceKey", q.sourceKey)
                        put("createdAt", q.createdAt)
                        put("updatedAt", q.updatedAt)
                    },
                )
            }
            root.put("quotes", quotesArr)
        }

        return root.toString(2)
    }

    /**
     * Auto-detects and parses `.pods.json`, `.opml`, or `.tsv` library files.
     */
    fun parseAny(rawContent: String): ParsedLibraryBackup {
        val cleaned = rawContent.removePrefix("\uFEFF").trim()
        if (cleaned.isEmpty()) {
            throw IllegalArgumentException("That file is empty")
        }
        return when {
            cleaned.startsWith("{") -> parseJson(cleaned)
            cleaned.startsWith("<") -> {
                val entries = OpmlParser.parseOpml(cleaned)
                ParsedLibraryBackup(
                    format = LibraryExportFormat.OPML,
                    feeds = entries.map { BackupFeed(url = it.url, title = it.title, archived = false) },
                )
            }
            else -> {
                val entries = OpmlParser.parseTsv(cleaned)
                if (entries.isEmpty()) {
                    throw IllegalArgumentException("Not a recognized Pods backup or OPML file")
                }
                ParsedLibraryBackup(
                    format = LibraryExportFormat.OPML,
                    feeds = entries.map { BackupFeed(url = it.url, title = it.title, archived = false) },
                )
            }
        }
    }

    /** Parses a Full Pods Backup `.pods.json` document. */
    fun parseJson(jsonText: String): ParsedLibraryBackup {
        val root = try {
            JSONObject(jsonText.removePrefix("\uFEFF").trim())
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid Pods backup JSON: ${e.message}")
        }
        val version = root.optInt("v", 1)
        if (version > BACKUP_VERSION) {
            throw IllegalArgumentException("This backup requires a newer version of Pods (v$version)")
        }

        val feeds = mutableListOf<BackupFeed>()
        val seenUrls = LinkedHashSet<String>()
        val feedsArr = root.optJSONArray("feeds")
        if (feedsArr != null) {
            for (i in 0 until feedsArr.length()) {
                val obj = feedsArr.optJSONObject(i) ?: continue
                val url = obj.optString("url", "").trim()
                if (!isHttpUrl(url) || !seenUrls.add(url)) continue
                val title = obj.optString("title", "").trim().ifBlank { url }
                val archived = obj.optBoolean("archived", false)
                feeds += BackupFeed(url = url, title = title, archived = archived)
            }
        }

        val defaultsObj = root.optJSONObject("defaults")
        val showDefaultsPatch = defaultsObj?.let { parseShowDefaultsPatch(it) }
        val episodeDisplayPatch = defaultsObj?.optJSONObject("episodeDisplay")?.let { parseEpisodeDisplayPatch(it) }

        val feedPrefsMap = LinkedHashMap<String, FeedPrefs>()
        val prefsObj = root.optJSONObject("feedPrefs")
        if (prefsObj != null) {
            for (key in prefsObj.keys()) {
                val obj = prefsObj.optJSONObject(key) ?: continue
                val feedId = resolveFeedKeyToId(key) ?: continue
                val parsed = parseSparseFeedPrefs(feedId, obj)
                if (hasNonDefaultPrefs(parsed)) {
                    feedPrefsMap[feedId] = parsed
                }
            }
        }

        val episodesMap = LinkedHashMap<String, List<BackupEpisode>>()
        val epsObj = root.optJSONObject("episodes")
        if (epsObj != null) {
            for (key in epsObj.keys()) {
                val arr = epsObj.optJSONArray(key) ?: continue
                val feedId = resolveFeedKeyToId(key) ?: continue
                val list = mutableListOf<BackupEpisode>()
                for (i in 0 until arr.length()) {
                    val eo = arr.optJSONObject(i) ?: continue
                    val ep = BackupEpisode(
                        id = eo.optString("id", "").trim().takeIf { it.isNotEmpty() },
                        guid = eo.optString("guid", "").trim().takeIf { it.isNotEmpty() },
                        mediaUrl = eo.optString("mediaUrl", "").trim(),
                        title = eo.optString("title", "").trim(),
                        publishedAt = eo.optLong("publishedAt", 0L).coerceAtLeast(0L),
                        played = eo.optBoolean("played", false),
                        starred = eo.optBoolean("starred", false),
                        starredAt = eo.optLong("starredAt", 0L).coerceAtLeast(if (eo.optBoolean("starred")) 1L else 0L),
                        playedAt = eo.optLong("playedAt", 0L).coerceAtLeast(0L),
                        completedAt = eo.optLong("completedAt", 0L).coerceAtLeast(0L),
                        positionMs = eo.optLong("positionMs", 0L).coerceAtLeast(0L),
                        durationMs = eo.optLong("durationMs", 0L).coerceAtLeast(0L),
                    )
                    if (ep.resolveId() != null && (ep.played || ep.positionMs > 0L || ep.playedAt > 0L || ep.completedAt > 0L || ep.starredAt > 0L)) {
                        list += ep
                    }
                }
                if (list.isNotEmpty()) {
                    episodesMap[feedId] = list
                }
            }
        }

        val quotesList = mutableListOf<BackupQuote>()
        val seenQuoteIds = LinkedHashSet<String>()
        val quotesArr = root.optJSONArray("quotes")
        if (quotesArr != null) {
            for (i in 0 until quotesArr.length()) {
                val qo = quotesArr.optJSONObject(i) ?: continue
                val quoteId = qo.optString("quoteId", "").trim()
                val feedUrl = qo.optString("feedUrl", "").trim().takeIf { it.isNotEmpty() }
                val rawFeedId = qo.optString("feedId", "").trim()
                val resolvedFeedId = feedUrl?.let(::resolveFeedKeyToId) ?: rawFeedId
                val epId = qo.optString("epId", "").trim()
                val body = qo.optString("body", "").trim()
                if (quoteId.isEmpty() || resolvedFeedId.isEmpty() || epId.isEmpty() || body.isEmpty()) continue
                if (!seenQuoteIds.add(quoteId)) continue
                val createdAt = qo.optLong("createdAt", 0L).coerceAtLeast(0L)
                val updatedAt = qo.optLong("updatedAt", createdAt).coerceAtLeast(createdAt)
                quotesList += BackupQuote(
                    quoteId = quoteId,
                    feedId = resolvedFeedId,
                    feedUrl = feedUrl,
                    epId = epId,
                    startMs = if (qo.has("startMs") && !qo.isNull("startMs")) qo.optLong("startMs").coerceAtLeast(0L) else null,
                    endMs = if (qo.has("endMs") && !qo.isNull("endMs")) qo.optLong("endMs").coerceAtLeast(0L) else null,
                    displayMs = if (qo.has("displayMs") && !qo.isNull("displayMs")) qo.optLong("displayMs").coerceAtLeast(0L) else null,
                    body = body,
                    episodeTitle = qo.optString("episodeTitle", "").trim(),
                    showTitle = qo.optString("showTitle", "").trim(),
                    sourceKey = qo.optString("sourceKey", "").trim().takeIf { it.isNotEmpty() },
                    createdAt = createdAt,
                    updatedAt = updatedAt,
                )
            }
        }

        val recognized = root.optString("format") == FORMAT_ID ||
            feedsArr != null ||
            defaultsObj != null ||
            prefsObj != null ||
            epsObj != null ||
            quotesArr != null
        if (!recognized) {
            throw IllegalArgumentException("That JSON file isn't a Pods backup")
        }

        return ParsedLibraryBackup(
            format = LibraryExportFormat.PODS_JSON,
            version = version,
            feeds = feeds,
            showDefaults = showDefaultsPatch,
            episodeDisplay = episodeDisplayPatch,
            feedPrefsByFeedId = feedPrefsMap,
            episodesByFeedId = episodesMap,
            quotes = quotesList,
        )
    }

    /**
     * Lossless LWW merge for an imported [EpisodeQuote]:
     * - Absent locally -> adopts [imported].
     * - Present locally -> adopts [imported] only if `imported.updatedAt > local.updatedAt`;
     *   otherwise returns `null` (keep local unchanged, idempotent on re-import).
     */
    fun mergeQuote(local: EpisodeQuote?, imported: EpisodeQuote): EpisodeQuote? {
        if (imported.quoteId.isBlank() || imported.body.isBlank()) return null
        if (local == null) return imported.copy(deletedAt = null)
        return if (imported.updatedAt > local.updatedAt) {
            imported.copy(deletedAt = null)
        } else {
            null
        }
    }

    /** Merges an imported [BackupShowDefaultsPatch] onto [local], keeping any omitted fields unchanged. */
    fun mergeShowDefaults(local: ShowDefaults, patch: BackupShowDefaultsPatch?): ShowDefaults {
        if (patch == null) return local
        return ShowDefaults(
            autoRefresh = patch.autoRefresh ?: local.autoRefresh,
            autoDownload = patch.autoDownload ?: local.autoDownload,
            autoDownloadKeep = (patch.autoDownloadKeep ?: local.autoDownloadKeep).coerceIn(1, 50),
            autoDeletePolicy = patch.autoDeletePolicy ?: local.autoDeletePolicy,
            removeAds = patch.removeAds ?: local.removeAds,
            playbackSpeed = ShowDefaults.clampSpeed(patch.playbackSpeed ?: local.playbackSpeed),
            autoTranscribe = patch.autoTranscribe ?: local.autoTranscribe,
        )
    }

    /** Merges an imported [BackupEpisodeDisplayPatch] onto [local], keeping any omitted fields unchanged. */
    fun mergeEpisodeDisplayPrefs(local: EpisodeDisplayPrefs, patch: BackupEpisodeDisplayPatch?): EpisodeDisplayPrefs {
        if (patch == null) return local
        return EpisodeDisplayPrefs(
            showDate = patch.showDate ?: local.showDate,
            showDuration = patch.showDuration ?: local.showDuration,
            descriptionLines = (patch.descriptionLines ?: local.descriptionLines).coerceIn(0, 3),
            showEpisodeArt = patch.showEpisodeArt ?: local.showEpisodeArt,
            showEpisodeNumber = patch.showEpisodeNumber ?: local.showEpisodeNumber,
            showFileSize = patch.showFileSize ?: local.showFileSize,
            showAdCutCount = patch.showAdCutCount ?: local.showAdCutCount,
        )
    }

    /**
     * Lossless sparse merge for per-show [FeedPrefs]:
     * Explicit overrides in [imported] apply on top of [local], while `null` (inherited) fields
     * in [imported] NEVER wipe existing local custom overrides.
     */
    fun mergeFeedPrefs(local: FeedPrefs, imported: FeedPrefs): FeedPrefs {
        val mergedAutoDownload = if (imported.isAutoDownloadCustom) imported.autoDownload else local.autoDownload
        val mergedKeepCount = if (imported.isAutoDownloadCustom) imported.keepCount else local.keepCount
        return FeedPrefs(
            feedId = local.feedId,
            autoDownload = mergedAutoDownload,
            keepCount = mergedKeepCount?.coerceIn(1, 50),
            autoDeletePolicy = imported.autoDeletePolicy ?: local.autoDeletePolicy,
            removeAds = imported.removeAds ?: local.removeAds,
            userAgent = if (imported.userAgent != UserAgentMode.AUTO) imported.userAgent else local.userAgent,
            pinnedExactWake = local.pinnedExactWake || imported.pinnedExactWake,
            autoRefresh = imported.autoRefresh ?: local.autoRefresh,
            playbackSpeed = (imported.playbackSpeed ?: local.playbackSpeed)?.let(ShowDefaults::clampSpeed),
            autoTranscribe = imported.autoTranscribe ?: local.autoTranscribe,
        )
    }

    /**
     * Lossless LWW / max-progress merge for episode playback state on import:
     * - When no local row exists, adopts the imported state verbatim.
     * - When both have `playedAt > 0`, the newer timestamp wins (so import never regresses newer
     *   local playback, while newer backup state updates older local state).
     * - On equal timestamps or when either side lacks `playedAt`, uses lossless max-progress merge
     *   (`played = local || imported`, `positionMs = max`, `playedAt = max`, `completedAt = max`).
     */
    fun mergeEpisodeState(local: LocalEpisodeState?, imported: BackupEpisode): MergedEpisodeState {
        val impPos = imported.positionMs.coerceAtLeast(0L)
        val impPlayedAt = imported.playedAt.coerceAtLeast(0L)
        val impCompletedAt = if (imported.played) {
            imported.completedAt.takeIf { it > 0L } ?: impPlayedAt
        } else {
            0L
        }
        val impDur = imported.durationMs.coerceAtLeast(0L)

        if (local == null) {
            return MergedEpisodeState(
                played = imported.played,
                playedAt = impPlayedAt,
                completedAt = impCompletedAt,
                positionMs = impPos,
                durationMs = impDur,
                changed = true,
            )
        }

        val locPos = local.positionMs.coerceAtLeast(0L)
        val locPlayedAt = local.playedAt.coerceAtLeast(0L)
        val locCompletedAt = local.completedAt.coerceAtLeast(0L)
        val locDur = local.durationMs.coerceAtLeast(0L)
        val localUntouched = !local.played && locPos == 0L && locPlayedAt == 0L && locCompletedAt == 0L

        val mergedPlayed: Boolean
        val mergedPos: Long
        val mergedPlayedAt: Long
        val mergedCompletedAt: Long

        when {
            localUntouched -> {
                mergedPlayed = imported.played
                mergedPos = impPos
                mergedPlayedAt = impPlayedAt
                mergedCompletedAt = impCompletedAt
            }
            locPlayedAt > 0L && impPlayedAt > 0L && impPlayedAt > locPlayedAt -> {
                mergedPlayed = imported.played
                mergedPos = impPos
                mergedPlayedAt = impPlayedAt
                mergedCompletedAt = if (imported.played) maxOf(locCompletedAt, impCompletedAt) else 0L
            }
            locPlayedAt > 0L && impPlayedAt > 0L && locPlayedAt > impPlayedAt -> {
                mergedPlayed = local.played
                mergedPos = locPos
                mergedPlayedAt = locPlayedAt
                mergedCompletedAt = locCompletedAt
            }
            else -> {
                mergedPlayed = local.played || imported.played
                mergedPos = maxOf(locPos, impPos)
                mergedPlayedAt = maxOf(locPlayedAt, impPlayedAt)
                mergedCompletedAt = if (mergedPlayed) maxOf(locCompletedAt, impCompletedAt) else 0L
            }
        }

        val mergedDur = if (locDur > 0L) locDur else impDur
        val changed = mergedPlayed != local.played ||
            mergedPos != locPos ||
            mergedPlayedAt != locPlayedAt ||
            mergedCompletedAt != locCompletedAt ||
            mergedDur != locDur

        return MergedEpisodeState(
            played = mergedPlayed,
            playedAt = mergedPlayedAt,
            completedAt = mergedCompletedAt,
            positionMs = mergedPos,
            durationMs = mergedDur,
            changed = changed,
        )
    }

    internal fun hasNonDefaultPrefs(p: FeedPrefs): Boolean =
        p.customCount > 0 || p.userAgent != UserAgentMode.AUTO || p.pinnedExactWake

    private fun parseShowDefaultsPatch(o: JSONObject): BackupShowDefaultsPatch? {
        val autoRefresh = if (o.has("autoRefresh") && !o.isNull("autoRefresh")) o.optBoolean("autoRefresh") else null
        val autoDownload = if (o.has("autoDownload") && !o.isNull("autoDownload")) o.optBoolean("autoDownload") else null
        val autoDownloadKeep = if (o.has("autoDownloadKeep") && !o.isNull("autoDownloadKeep")) {
            o.optInt("autoDownloadKeep", ShowDefaults.DEFAULT_AUTO_DOWNLOAD_KEEP).coerceIn(1, 50)
        } else null
        val autoDeletePolicy = if (o.has("autoDeletePolicy") && !o.isNull("autoDeletePolicy")) {
            AutoDeletePolicy.fromWire(o.optString("autoDeletePolicy"))
        } else null
        val removeAds = if (o.has("removeAds") && !o.isNull("removeAds")) o.optBoolean("removeAds") else null
        val playbackSpeed = if (o.has("playbackSpeed") && !o.isNull("playbackSpeed")) {
            ShowDefaults.clampSpeed(o.optDouble("playbackSpeed", ShowDefaults.DEFAULT_PLAYBACK_SPEED.toDouble()).toFloat())
        } else null
        val autoTranscribe = if (o.has("autoTranscribe") && !o.isNull("autoTranscribe")) o.optBoolean("autoTranscribe") else null
        if (autoRefresh == null && autoDownload == null && autoDownloadKeep == null &&
            autoDeletePolicy == null && removeAds == null && playbackSpeed == null && autoTranscribe == null
        ) {
            return null
        }
        return BackupShowDefaultsPatch(
            autoRefresh = autoRefresh,
            autoDownload = autoDownload,
            autoDownloadKeep = autoDownloadKeep,
            autoDeletePolicy = autoDeletePolicy,
            removeAds = removeAds,
            playbackSpeed = playbackSpeed,
            autoTranscribe = autoTranscribe,
        )
    }

    private fun parseEpisodeDisplayPatch(o: JSONObject): BackupEpisodeDisplayPatch? {
        val showDate = if (o.has("showDate") && !o.isNull("showDate")) o.optBoolean("showDate") else null
        val showDuration = if (o.has("showDuration") && !o.isNull("showDuration")) o.optBoolean("showDuration") else null
        val descLines = if (o.has("descriptionLines") && !o.isNull("descriptionLines")) {
            o.optInt("descriptionLines", 2).coerceIn(0, 3)
        } else null
        val showArt = if (o.has("showEpisodeArt") && !o.isNull("showEpisodeArt")) o.optBoolean("showEpisodeArt") else null
        val showNum = if (o.has("showEpisodeNumber") && !o.isNull("showEpisodeNumber")) o.optBoolean("showEpisodeNumber") else null
        val showSize = if (o.has("showFileSize") && !o.isNull("showFileSize")) o.optBoolean("showFileSize") else null
        val showAds = if (o.has("showAdCutCount") && !o.isNull("showAdCutCount")) o.optBoolean("showAdCutCount") else null
        if (showDate == null && showDuration == null && descLines == null &&
            showArt == null && showNum == null && showSize == null && showAds == null
        ) {
            return null
        }
        return BackupEpisodeDisplayPatch(
            showDate = showDate,
            showDuration = showDuration,
            descriptionLines = descLines,
            showEpisodeArt = showArt,
            showEpisodeNumber = showNum,
            showFileSize = showSize,
            showAdCutCount = showAds,
        )
    }

    private fun parseSparseFeedPrefs(feedId: String, o: JSONObject): FeedPrefs {
        val autoDl = if (o.has("autoDownload") && !o.isNull("autoDownload")) o.optBoolean("autoDownload") else null
        val keep = if (o.has("keepCount") && !o.isNull("keepCount")) o.optInt("keepCount", 3).coerceIn(1, 50) else null
        return FeedPrefs(
            feedId = feedId,
            autoDownload = autoDl,
            keepCount = if (autoDl != null || keep != null) keep else null,
            autoDeletePolicy = if (o.has("autoDeletePolicy") && !o.isNull("autoDeletePolicy")) {
                AutoDeletePolicy.fromWire(o.optString("autoDeletePolicy"))
            } else null,
            removeAds = if (o.has("removeAds") && !o.isNull("removeAds")) o.optBoolean("removeAds") else null,
            userAgent = if (o.has("userAgent") && !o.isNull("userAgent")) {
                UserAgentMode.fromWire(o.optString("userAgent"))
            } else UserAgentMode.AUTO,
            pinnedExactWake = if (o.has("pinnedExactWake") && !o.isNull("pinnedExactWake")) {
                o.optBoolean("pinnedExactWake", false)
            } else false,
            autoRefresh = if (o.has("autoRefresh") && !o.isNull("autoRefresh")) o.optBoolean("autoRefresh") else null,
            playbackSpeed = if (o.has("playbackSpeed") && !o.isNull("playbackSpeed")) {
                ShowDefaults.clampSpeed(o.optDouble("playbackSpeed", ShowDefaults.DEFAULT_PLAYBACK_SPEED.toDouble()).toFloat())
            } else null,
            autoTranscribe = if (o.has("autoTranscribe") && !o.isNull("autoTranscribe")) o.optBoolean("autoTranscribe") else null,
        )
    }

    private fun resolveFeedKeyToId(rawKey: String): String? {
        val key = rawKey.trim()
        if (key.isEmpty()) return null
        return if (isHttpUrl(key)) Keys.feed(key) else key
    }

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    internal fun escapeXml(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> {
                    val code = ch.code
                    if (code == 0x09 || code == 0x0A || code == 0x0D || code >= 0x20) {
                        append(ch)
                    }
                }
            }
        }
    }
}
