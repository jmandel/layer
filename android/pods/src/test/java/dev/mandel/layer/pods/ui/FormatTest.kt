package dev.mandel.layer.pods.ui

import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.model.DeleteDownloadsResult
import dev.mandel.layer.pods.model.DownloadQueueItem
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.DownloadWaitReason
import dev.mandel.layer.pods.model.DownloadsActivityState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.EpisodeDisplayPrefs
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.DownloadOrigin
import dev.mandel.layer.pods.model.FeedSortMode
import dev.mandel.layer.pods.model.FeedViewMode
import dev.mandel.layer.pods.model.HomeState
import dev.mandel.layer.pods.model.LayerSyncMode
import dev.mandel.layer.pods.model.PlaybackStateUi
import dev.mandel.layer.pods.model.LayerSyncState
import dev.mandel.layer.pods.model.LibraryExportFormat
import dev.mandel.layer.pods.model.LibraryExportResult
import dev.mandel.layer.pods.model.LibraryExportStats
import dev.mandel.layer.pods.model.LibraryImportResult
import dev.mandel.layer.pods.model.PredictedEpisode
import dev.mandel.layer.pods.model.PredictiveCacheStatus
import dev.mandel.layer.pods.model.RefreshProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class FormatTest {
    private val zone = ZoneId.of("America/Chicago")
    private val now = ZonedDateTime.of(2026, 12, 17, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
    private val min = 60_000L
    private val hour = 60 * min
    private val day = 24 * hour

    @Test fun ago() {
        assertEquals("now", Fmt.ago(now - 10_000, now, zone))
        assertEquals("12 min", Fmt.ago(now - 12 * min, now, zone))
        assertEquals("2 h", Fmt.ago(now - 2 * hour - 5 * min, now, zone))
        assertEquals("3 d", Fmt.ago(now - 3 * day, now, zone))
        assertEquals("Dec 2", Fmt.ago(now - 15 * day, now, zone))
        assertEquals("Mar 2024", Fmt.ago(ZonedDateTime.of(2024, 3, 4, 0, 0, 0, 0, zone).toInstant().toEpochMilli(), now, zone))
        assertEquals("", Fmt.ago(0, now, zone))
    }

    @Test fun clockAndWords() {
        assertEquals("0:00", Fmt.clock(0))
        assertEquals("3:40", Fmt.clock(220_000))
        assertEquals("1:02:03", Fmt.clock(3_723_000))
        assertEquals("42 min", Fmt.words(42 * min))
        assertEquals("1 h 5 min", Fmt.words(65 * min))
        assertEquals("2 h", Fmt.words(120 * min))
        assertEquals("", Fmt.words(0))
    }

    @Test fun bytesAndCounts() {
        assertEquals("48 GB", Fmt.bytes(48L * 1024 * 1024 * 1024))
        assertEquals("1.5 GB", Fmt.bytes(1536L * 1024 * 1024))
        assertEquals("62 MB", Fmt.bytes(62L * 1024 * 1024))
        assertEquals("unknown size", Fmt.bytes(0))
        assertEquals("1,240", Fmt.count(1240).replace('\u00a0', ','))
    }

    @Test fun speeds() {
        assertEquals("1×", Fmt.speed(1f))
        assertEquals("1.2×", Fmt.speed(1.2f))
        assertEquals("1.75×", Fmt.speed(1.75f))
        assertEquals("2×", Fmt.speed(2f))
    }

    private val feed = Feed(id = "f1", url = "u", title = "Up First")

    @Test fun showSubtitleNewRelease() {
        val f = feed.copy(latestEpisodeTitle = "Ep 313", latestEpisodePublishedAt = now - 2 * hour, newestReleaseAt = now - 2 * hour, unplayedCount = 1)
        assertEquals("New · Ep 313 · 2 h", Fmt.showSubtitle(f, now, zone))
    }

    @Test fun showSubtitleListeningWins() {
        val f = feed.copy(
            latestEpisodeTitle = "Ep 313", newestReleaseAt = now - 2 * day, latestEpisodePublishedAt = now - 2 * day,
            lastListenAt = now - hour, inProgressEpisodeTitle = "Ep 312", inProgressFraction = 0.4f, unplayedCount = 1,
        )
        assertEquals("40% · Ep 312", Fmt.showSubtitle(f, now, zone))
    }

    @Test fun showSubtitleOldReleaseNotNew() {
        val f = feed.copy(latestEpisodeTitle = "Ep 300", latestEpisodePublishedAt = now - 10 * day, newestReleaseAt = now - 10 * day, unplayedCount = 3)
        assertEquals("Ep 300 · Dec 7", Fmt.showSubtitle(f, now, zone))
    }

    @Test fun showSubtitleListenedAfterRelease() {
        // Released, then listened to (and finished): no "New".
        val f = feed.copy(latestEpisodeTitle = "Ep 313", latestEpisodePublishedAt = now - 5 * hour, newestReleaseAt = now - 5 * hour, lastListenAt = now - hour, unplayedCount = 0)
        assertEquals("Ep 313 · 5 h", Fmt.showSubtitle(f, now, zone))
    }

    @Test fun cadence() {
        assertEquals("Weekdays ~6am · 1,240 eps", Fmt.cadenceLine(feed.copy(cadenceSummary = "Weekdays ~6am", episodeCount = 1240)).replace('\u00a0', ','))
        assertEquals("", Fmt.cadenceLine(feed))
        // A count already inside the cadence text isn't repeated.
        assertEquals("Weekly Thu · 789 eps", Fmt.cadenceLine(feed.copy(cadenceSummary = "Weekly Thu · 200 eps", episodeCount = 789)))
    }

    private val ep = Episode(id = "e1", feedId = "f1", mediaUrl = "m", title = "Ep 312", durationMs = 40 * min, publishedAt = now - 3 * hour)

    @Test fun episodeMeta() {
        assertEquals("3 h · 40 min", Fmt.episodeMeta(ep, now, zone))
        assertEquals("40% · 24 min left", Fmt.episodeMeta(ep.copy(positionMs = 16 * min), now, zone))
        // Played is the row's check + dimming, never repeated in the subtitle (One Indicator Per Fact).
        assertEquals("3 h · 40 min", Fmt.episodeMeta(ep.copy(played = true), now, zone))
        assertEquals("Downloading 50% · 3 h · 40 min", Fmt.episodeMeta(ep.copy(downloadState = DownloadState.DOWNLOADING, downloadProgress = 0.5f), now, zone))
        assertEquals("3 h · 38 min · 2 ads removed", Fmt.episodeMeta(ep.copy(programmeDurationMs = 38 * min, adCutCount = 2), now, zone))
    }

    @Test fun adSummary() {
        assertEquals("2 ads removed · 3:40", Fmt.adSummary(2, 220_000))
        assertEquals("1 ad removed", Fmt.adSummary(1, 0))
        assertEquals("", Fmt.adSummary(0, 0))
    }

    @Test fun predictionLine() {
        assertEquals("Usually weekday mornings · Up First", Fmt.predictionLine(PredictedEpisode(ep, feed, 0.9f, "Usually weekday mornings")))
        assertEquals("Up First", Fmt.predictionLine(PredictedEpisode(ep, feed, 0.5f, "  ")))
        assertEquals("In progress · 18m left · Up First", Fmt.predictionLine(PredictedEpisode(ep, feed, 0.99f, "In progress · 18m left")))
    }

    @Test fun tileColumns() {
        assertEquals(3, Fmt.tileColumns(336.25f)) // half an unfolded Fold
        assertEquals(3, Fmt.tileColumns(360f)) // small phone still gets 3
        assertEquals(3, Fmt.tileColumns(411f)) // Pixel-class phone
        assertEquals(5, Fmt.tileColumns(673f)) // unfolded Fold
        assertEquals(8, Fmt.tileColumns(1280f)) // capped on tablets
    }

    @Test fun sortNames() {
        assertEquals("A–Z", Fmt.sortName(FeedSortMode.ALPHABETICAL))
        assertEquals("Newest release", Fmt.sortName(FeedSortMode.RECENT_RELEASE))
        // Home opens alphabetical, in tiles.
        assertEquals(FeedSortMode.ALPHABETICAL, HomeState().sortMode)
        assertEquals(FeedViewMode.TILES, HomeState().viewMode)
    }

    private val gib = 1024L * 1024 * 1024

    @Test fun cacheBudgetAndUsage() {
        assertEquals(listOf("1 GB", "2 GB", "5 GB", "10 GB", "20 GB"), listOf(1L, 2, 5, 10, 20).map { Fmt.budget(it * gib) })
        assertEquals("512 MB", Fmt.budget(gib / 2))
        assertEquals("1.8 / 5 GB", Fmt.cacheUsage((1.8 * gib).toLong(), 5 * gib))
        assertEquals("64 MB / 5 GB", Fmt.cacheUsage(64L * 1024 * 1024, 5 * gib))
        assertEquals("0 / 5 GB", Fmt.cacheUsage(0, 5 * gib))
        assertEquals(5 * gib, PredictiveCacheStatus().budgetBytes)
    }

    @Test fun cachePill() {
        val s = PredictiveCacheStatus(usedBytes = (1.8 * gib).toLong(), cachedCount = 14)
        assertEquals("3 picks · 1.8 / 5 GB", Fmt.cachePill(s, 3))
        assertEquals("1 pick · Smart Cache off", Fmt.cachePill(s.copy(enabled = false), 1))
        assertEquals("2 picks · Caching…", Fmt.cachePill(s.copy(isRunning = true), 2))
        assertEquals("0 picks · 0 / 5 GB", Fmt.cachePill(PredictiveCacheStatus(), 0))
        assertEquals("1 pick · 0 / 5 GB", Fmt.cachePill(PredictiveCacheStatus(manualCount = 1), 1))
        assertEquals("14 episodes · 1.8 / 5 GB", Fmt.cacheCaption(s))
    }

    @Test fun manualCaptionSaysPinnedAreSafe() {
        assertEquals("Episodes you download yourself are never touched", Fmt.manualCaption(PredictiveCacheStatus()))
        assertEquals("Your 3 downloads (420 MB) are kept separately, never removed", Fmt.manualCaption(PredictiveCacheStatus(manualCount = 3, manualUsedBytes = 420L * 1024 * 1024)))
    }

    @Test fun lastOptimized() {
        assertEquals("Not optimized yet · runs on Wi-Fi while charging", Fmt.lastOptimized(PredictiveCacheStatus(), now, zone))
        assertEquals("Last optimized 2 h ago", Fmt.lastOptimized(PredictiveCacheStatus(lastRunAt = now - 2 * hour), now, zone))
        assertEquals("Last optimized just now", Fmt.lastOptimized(PredictiveCacheStatus(lastRunAt = now - 5_000), now, zone))
        assertEquals("Optimizing · Up First", Fmt.lastOptimized(PredictiveCacheStatus(isRunning = true, currentTitle = "Up First"), now, zone))
    }

    @Test fun offlineState() {
        val done = ep.copy(downloadState = DownloadState.DOWNLOADED)
        assertEquals("Auto-cached, plays offline", Fmt.offline(done.copy(downloadOrigin = DownloadOrigin.AUTO_CACHE)))
        assertEquals("Downloaded, plays offline", Fmt.offline(done.copy(downloadOrigin = DownloadOrigin.MANUAL)))
        assertEquals("Streams", Fmt.offline(ep))
    }

    // ---- episode display ----

    @Test fun episodeMetaFollowsDisplayPrefs() {
        val numbered = ep.copy(season = 2, episodeNumber = 14, fileSizeBytes = 48L * 1024 * 1024, adCutCount = 1)
        // Defaults: date, duration, ads; no number or size.
        assertEquals("3 h · 40 min · 1 ad removed", Fmt.episodeMeta(numbered, now, zone))
        val all = EpisodeDisplayPrefs(showEpisodeNumber = true, showFileSize = true)
        assertEquals("S2 E14 · 3 h · 40 min · 48 MB · 1 ad removed", Fmt.episodeMeta(numbered, now, zone, all))
        val bare = EpisodeDisplayPrefs(showDate = false, showDuration = false, showAdCutCount = false)
        assertEquals("", Fmt.episodeMeta(numbered, now, zone, bare))
        // Progress and download state always show: they say what a tap does.
        assertEquals("40%", Fmt.episodeMeta(numbered.copy(positionMs = 16 * min), now, zone, bare))
        assertEquals("Downloading 50%", Fmt.episodeMeta(numbered.copy(played = true, downloadState = DownloadState.DOWNLOADING, downloadProgress = 0.5f), now, zone, bare))
        // Size is skipped when unknown, not shown as "unknown size".
        assertEquals("3 h · 40 min", Fmt.episodeMeta(ep, now, zone, all))
    }

    @Test fun episodeNumbers() {
        assertEquals("S2 E14", Fmt.episodeNumber(2, 14))
        assertEquals("E312", Fmt.episodeNumber(null, 312))
        assertEquals("S3", Fmt.episodeNumber(3, null))
        assertEquals("", Fmt.episodeNumber(null, null))
        assertEquals("E5", Fmt.episodeNumber(0, 5)) // season 0 is "no season" in many feeds
    }

    @Test fun descriptionLineLabels() {
        assertEquals(listOf("Off", "1 line", "2 lines", "3 lines"), (0..3).map { Fmt.descriptionLines(it) })
    }

    // ---- show page body & feed status ----

    @Test fun showBodyNeverBlank() {
        assertEquals(ShowBody.LIST, Fmt.showBody(3, refreshing = true, fetchedAt = 0, error = "boom"))
        // Unhydrated peekShow shell (episodesLoaded = false): ALWAYS LOADING, NEVER EMPTY or ERROR!
        assertEquals(ShowBody.LOADING, Fmt.showBody(0, refreshing = false, fetchedAt = now, error = null, episodesLoaded = false))
        assertEquals(ShowBody.LOADING, Fmt.showBody(0, refreshing = false, fetchedAt = now, error = "HTTP 500", episodesLoaded = false))
        assertEquals(ShowBody.LIST, Fmt.showBody(2, refreshing = false, fetchedAt = now, error = null, episodesLoaded = false))
        // Never fetched: loading (ensureFeedLoaded is on its way).
        assertEquals(ShowBody.LOADING, Fmt.showBody(0, refreshing = false, fetchedAt = 0, error = null, episodesLoaded = true))
        assertEquals(ShowBody.LOADING, Fmt.showBody(0, refreshing = true, fetchedAt = now, error = "old", episodesLoaded = true))
        // A failed first fetch says so instead of spinning forever.
        assertEquals(ShowBody.ERROR, Fmt.showBody(0, refreshing = false, fetchedAt = 0, error = "HTTP 404", episodesLoaded = true))
        assertEquals(ShowBody.EMPTY, Fmt.showBody(0, refreshing = false, fetchedAt = now, error = null, episodesLoaded = true))
    }

    @Test fun hosts() {
        assertEquals("feeds.npr.org", Fmt.host("https://feeds.npr.org/510318/podcast.xml"))
        assertEquals("example.com", Fmt.host("http://WWW.Example.com:8080/rss?x=1"))
        assertEquals("", Fmt.host("not a url"))
        assertEquals("", Fmt.host(""))
    }

    @Test fun shouldDelayShowSpinnerSuppressesLocalHydrationFlash() {
        // Cold tap on uncached show (!episodesLoaded): always delay 120 ms so 3 ms WAL load never flashes spinner
        assertEquals(true, Fmt.shouldDelayShowSpinner(ShowBody.LOADING, episodesLoaded = false, fetchedAt = now))
        assertEquals(true, Fmt.shouldDelayShowSpinner(ShowBody.LOADING, episodesLoaded = false, fetchedAt = 0L))
        // Hydrated previously-fetched empty show refreshing: delay 120 ms
        assertEquals(true, Fmt.shouldDelayShowSpinner(ShowBody.LOADING, episodesLoaded = true, fetchedAt = now))
        // Hydrated brand-new unfetched show (fetchedAt == 0): show spinner immediately
        assertEquals(false, Fmt.shouldDelayShowSpinner(ShowBody.LOADING, episodesLoaded = true, fetchedAt = 0L))
        // Non-loading states never delay
        assertEquals(false, Fmt.shouldDelayShowSpinner(ShowBody.LIST, episodesLoaded = true, fetchedAt = now))
        assertEquals(false, Fmt.shouldDelayShowSpinner(ShowBody.ERROR, episodesLoaded = true, fetchedAt = 0L))
    }

    @Test fun fetchErrors() {
        // KUOW exact All Things Considered stored XmlPullParser HTML failure
        assertEquals(
            "This link opens a web page, not a podcast feed",
            Fmt.fetchError("Attr.value missing f. crossorigin (position:START_TAG <link rel='preconnect' href='https://www.kuow.org'>@1:240)"),
        )
        assertEquals(
            "This link opens a web page, not a podcast feed",
            Fmt.fetchError("<!DOCTYPE html><html><head><title>404</title></head></html>"),
        )
        // KUOW exact Morning Edition / Weekend Edition Sunday cleartext error
        assertEquals(
            "This feed uses an insecure http:// address",
            Fmt.fetchError("java.net.UnknownServiceException: CLEARTEXT communication to www.kuow.org not permitted by network security policy"),
        )
        // Non-HTML raw XML parser error
        assertEquals(
            "This podcast feed has an error and can't be read",
            Fmt.fetchError("org.xmlpull.v1.XmlPullParserException: expected: END_TAG {null}item (position:END_TAG </channel>@12:10)"),
        )
        // Network, TLS, timeout, HTTP status codes
        assertEquals(
            "No connection, or the server is unavailable",
            Fmt.fetchError("java.net.UnknownHostException: Unable to resolve host \"feeds.npr.org\"\n\tat foo"),
        )
        assertEquals(
            "The server took too long to respond",
            Fmt.fetchError("java.net.SocketTimeoutException: failed to connect to feeds.npr.org after 10000ms"),
        )
        assertEquals(
            "A secure connection to the server failed",
            Fmt.fetchError("javax.net.ssl.SSLHandshakeException: Chain validation failed"),
        )
        assertEquals(
            "The connection to the server failed",
            Fmt.fetchError("java.net.ConnectException: Failed to connect to example.com/1.2.3.4:443"),
        )
        assertEquals("No feed found at this address (404)", Fmt.fetchError("HTTP 404"))
        assertEquals("Feed is no longer available (410)", Fmt.fetchError("HTTP 410"))
        assertEquals("This feed is private or blocking access", Fmt.fetchError("HTTP 403"))
        assertEquals("The server asked to wait before trying again", Fmt.fetchError("HTTP 429"))
        assertEquals("The server is having problems (503)", Fmt.fetchError("HTTP 503"))
        assertEquals("The feed came back empty", Fmt.fetchError("Empty response"))
        // Already human-readable error passes through cleanly
        assertEquals("This link opens a web page, not a podcast feed", Fmt.fetchError("This link opens a web page, not a podcast feed"))
        assertEquals("Download failed", Fmt.fetchError("Download failed"))
        assertEquals("Unknown error", Fmt.fetchError("  "))
        val long = Fmt.fetchError("x".repeat(200))
        assertEquals(80, long.length)
        assertEquals('…', long.last())
    }

    private val home = HomeState(feeds = listOf(feed.copy(lastRefreshAt = now), feed.copy(id = "f2", title = "The Daily", lastRefreshAt = now)))

    @Test fun homeStatusProgressWhileRefreshing() {
        val r = RefreshProgress(active = true, completed = 12, total = 79, currentTitle = "Up First")
        assertEquals(HomeStatus("Fetching feeds · 12 / 79 · Up First", busy = true), Fmt.homeStatus(home.copy(refresh = r), now, zone))
        assertEquals(HomeStatus("Fetching feeds · 0 / 79", busy = true), Fmt.homeStatus(home.copy(refresh = r.copy(completed = 0, currentTitle = null)), now, zone))
        assertEquals(HomeStatus("Fetching feeds…", busy = true), Fmt.homeStatus(home.copy(refresh = RefreshProgress(active = true)), now, zone))
    }

    @Test fun homeStatusQuietForIndividualFeedErrorsAndDeadUnfetchedFeeds() {
        assertEquals(null, Fmt.homeStatus(home, now, zone))
        // Individual/dead feed errors NEVER nag persistently in the Home header
        assertEquals(
            null,
            Fmt.homeStatus(
                home.copy(
                    feeds = home.feeds + feed.copy(id = "dead", lastRefreshAt = 0L, lastError = "CLEARTEXT not permitted", consecutiveMisses = 5),
                    refresh = RefreshProgress(lastError = "CLEARTEXT not permitted", total = 76, completed = 76, succeededCount = 73, failedCount = 3),
                ),
                now,
                zone,
            ),
        )
        // Even unfetched feeds (lastRefreshAt = 0) never create a permanent Home header banner
        val imported = HomeState(feeds = (1..79).map { feed.copy(id = "f$it") })
        assertEquals(null, Fmt.homeStatus(imported, now, zone))

        // Whole-app Layer sync offline DOES show quietly when connected
        assertEquals(
            HomeStatus("Layer sync offline · last synced 2 h ago"),
            Fmt.homeStatus(home.copy(sync = LayerSyncState(granted = true, available = true, checked = true, stale = true, lastOkAt = now - 2 * hour)), now, zone),
        )
        assertEquals(
            HomeStatus("Layer sync offline · last synced Dec 2"),
            Fmt.homeStatus(home.copy(sync = LayerSyncState(granted = true, available = true, checked = true, stale = true, lastOkAt = now - 15 * day)), now, zone),
        )
        // When Layer is absent (even with a remembered grant) or not connected, NEVER show "Layer sync offline"!
        assertEquals(
            null,
            Fmt.homeStatus(home.copy(sync = LayerSyncState(granted = true, available = false, checked = true, stale = true, lastOkAt = now - 2 * hour, error = "offline")), now, zone),
        )
        assertEquals(
            null,
            Fmt.homeStatus(home.copy(sync = LayerSyncState(granted = false, available = true, checked = true, stale = true, lastOkAt = now - 2 * hour)), now, zone),
        )

        // Transient snackbar copy triggers ONLY when every single feed in a manual refresh failed
        assertEquals(
            null,
            Fmt.homeRefreshFailedMessage(RefreshProgress(active = false, total = 76, completed = 76, succeededCount = 73, failedCount = 3)),
        )
        assertEquals(
            "Couldn't refresh shows · Check your connection",
            Fmt.homeRefreshFailedMessage(RefreshProgress(active = false, total = 12, completed = 12, succeededCount = 0, failedCount = 12, lastError = "Unable to resolve host")),
        )
    }

    // ---- episode page, mini-player, show notes ----

    private val e = Episode(id = "e1", feedId = "f1", mediaUrl = "https://x/e1.mp3", title = "Ep", showTitle = "Up First", publishedAt = now - 2 * day)

    @Test fun episodeDetailMetaListsEveryFact() {
        val full = e.copy(durationMs = 62 * min, season = 2, episodeNumber = 14, fileSizeBytes = 48L * 1024 * 1024, adCutCount = 2, adCutTotalMs = 220_000)
        assertEquals(listOf("Dec 15, 2026", "1 h 2 min", "S2 E14", "48 MB", "2 ads removed · 3:40"), Fmt.episodeDetailMeta(full, zone))
        val started = full.copy(positionMs = 30 * min, season = null, episodeNumber = null, fileSizeBytes = 0, adCutCount = 0)
        assertEquals(listOf("Dec 15, 2026", "32 min left of 1 h 2 min"), Fmt.episodeDetailMeta(started, zone))
        assertEquals(listOf("Played"), Fmt.episodeDetailMeta(e.copy(publishedAt = 0, played = true), zone))
    }

    @Test fun playLabelSaysWhatATapDoes() {
        assertEquals("Play", Fmt.playLabel(e, current = false, playing = false))
        assertEquals("Resume", Fmt.playLabel(e.copy(durationMs = hour, positionMs = 20 * min), current = false, playing = false))
        assertEquals("Resume", Fmt.playLabel(e, current = true, playing = false))
        assertEquals("Pause", Fmt.playLabel(e, current = true, playing = true))
        // Played and not loaded: a tap starts over.
        val done = e.copy(durationMs = hour, positionMs = 0, played = true)
        assertEquals("Replay", Fmt.playLabel(done, current = false, playing = false))
        // A stale position on a played episode still means Replay, never Resume.
        assertEquals("Replay", Fmt.playLabel(done.copy(positionMs = 20 * min), current = false, playing = false))
        // Played but still loaded in the player: the tap acts on the player.
        assertEquals("Pause", Fmt.playLabel(done, current = true, playing = true))
        assertEquals("Resume", Fmt.playLabel(done, current = true, playing = false))
    }

    @Test fun markPlayedLabelNamesTheAction() {
        assertEquals("Mark played", Fmt.markPlayedLabel(false))
        assertEquals("Mark unplayed", Fmt.markPlayedLabel(true))
    }

    @Test fun miniSubtitleShowsLiveStatusWhileLoading() {
        val p = PlaybackStateUi(episode = e, isPlaying = true, isLoading = true, statusText = "Scanning for ads…")
        assertEquals(true, Fmt.loading(p))
        assertEquals("Scanning for ads…", Fmt.miniSubtitle(p, 0, hour))
        assertEquals("Connecting…", Fmt.miniSubtitle(p.copy(statusText = null), 0, hour))
        // Buffering mid-play also counts as loading; a paused, buffered player does not.
        val buffering = PlaybackStateUi(episode = e, isPlaying = true, isBuffering = true)
        assertEquals("Buffering…", Fmt.miniSubtitle(buffering, 0, hour))
        assertEquals(false, Fmt.loading(buffering.copy(isPlaying = false)))
        // Playing: show and time left.
        assertEquals("Up First · 40 min left", Fmt.miniSubtitle(PlaybackStateUi(episode = e, isPlaying = true), 20 * min, hour))
        assertEquals("Skipped ad", Fmt.miniSubtitle(PlaybackStateUi(episode = e, isPlaying = true, canUndoAdSkip = true), 20 * min, hour))
    }

    // ---- player deck ----

    @Test fun compactWordsForTightBadges() {
        assertEquals("", Fmt.compactWords(0))
        assertEquals("", Fmt.compactWords(-5_000))
        assertEquals("<1m", Fmt.compactWords(29_000))
        assertEquals("1m", Fmt.compactWords(30_000))
        assertEquals("34m", Fmt.compactWords(34 * min))
        assertEquals("1h", Fmt.compactWords(59 * min + 40_000)) // rounds up to the hour, never "60m"
        assertEquals("1h 5m", Fmt.compactWords(65 * min))
        assertEquals("2h", Fmt.compactWords(2 * hour))
    }

    @Test fun deckRemainingAndSleepCountdown() {
        assertEquals("34m left", Fmt.deckRemaining(6 * min, 40 * min))
        assertEquals("1h 5m left", Fmt.deckRemaining(0, 65 * min))
        assertEquals("<1m left", Fmt.deckRemaining(40 * min - 10_000, 40 * min))
        assertEquals("", Fmt.deckRemaining(40 * min, 40 * min)) // over
        assertEquals("", Fmt.deckRemaining(41 * min, 40 * min)) // past the end
        assertEquals("", Fmt.deckRemaining(5 * min, 0)) // length unknown

        assertEquals("24m", Fmt.sleepCountdown(24 * min))
        assertEquals("<1m", Fmt.sleepCountdown(12_000))
        assertEquals("1h 5m", Fmt.sleepCountdown(65 * min))
        assertEquals("", Fmt.sleepCountdown(null))
        assertEquals("", Fmt.sleepCountdown(0))
    }

    @Test fun deckSubtitlePutsTheMostUsefulFactFirst() {
        val playing = PlaybackStateUi(episode = e, feed = feed, isPlaying = true, positionMs = 2 * min, adCutCount = 2)
        assertEquals("Up First · 2 ads removed", Fmt.deckSubtitle(playing))
        assertEquals("Up First · 1 ad removed", Fmt.deckSubtitle(playing.copy(adCutCount = 1)))
        assertEquals("Up First", Fmt.deckSubtitle(playing.copy(adCutCount = 0)))
        // No feed yet: the episode knows its show.
        assertEquals("Up First", Fmt.deckSubtitle(playing.copy(feed = null, adCutCount = 0)))
        // A chapter beats the show, from the state or from the live position; a blank one doesn't.
        val chaptered = playing.copy(chapters = listOf(Chapter(" Headlines ", startMs = 0)))
        assertEquals("Headlines", Fmt.deckSubtitle(chaptered))
        assertEquals("Interview", Fmt.deckSubtitle(chaptered, "Interview"))
        assertEquals("Up First · 2 ads removed", Fmt.deckSubtitle(chaptered, null))
        assertEquals("Up First · 2 ads removed", Fmt.deckSubtitle(playing, "  "))
        // Loading beats everything.
        assertEquals("Scanning for ads…", Fmt.deckSubtitle(chaptered.copy(isLoading = true, statusText = "Scanning for ads…")))
        assertEquals("Connecting…", Fmt.deckSubtitle(chaptered.copy(isLoading = true)))
        assertEquals("Buffering…", Fmt.deckSubtitle(chaptered.copy(isBuffering = true)))
        assertEquals("", Fmt.deckSubtitle(PlaybackStateUi()))
    }

    @Test fun deckSubtitleSaysAnAdWasJustSkipped() {
        val skipped = PlaybackStateUi(episode = e, feed = feed, isPlaying = true, adCutCount = 2, canUndoAdSkip = true)
        assertEquals("Skipped ad", Fmt.deckSubtitle(skipped))
        // It beats the chapter while the ad can still be played, then the chapter comes back.
        assertEquals("Skipped ad", Fmt.deckSubtitle(skipped, "Interview"))
        assertEquals("Interview", Fmt.deckSubtitle(skipped.copy(canUndoAdSkip = false), "Interview"))
        // The engine's own label never shows.
        assertEquals("Skipped ad", Fmt.deckSubtitle(skipped.copy(lastSkippedAdLabel = "reservoir-free runs")))
        // Loading still wins.
        assertEquals("Connecting…", Fmt.deckSubtitle(skipped.copy(isLoading = true)))
        assertEquals("Buffering…", Fmt.deckSubtitle(skipped.copy(isBuffering = true)))
    }

    @Test fun chapterTitleAtMatchesTheModel() {
        val chapters = listOf(
            Chapter("Intro", startMs = 0, endMs = 60_000),
            Chapter("  ", startMs = 90_000, endMs = 100_000),
            Chapter("Interview", startMs = 120_000), // open-ended
        )
        assertEquals("Intro", Fmt.chapterTitleAt(chapters, 0))
        assertEquals(null, Fmt.chapterTitleAt(chapters, 60_000)) // a gap between chapters
        assertEquals(null, Fmt.chapterTitleAt(chapters, 95_000)) // blank title
        assertEquals("Interview", Fmt.chapterTitleAt(chapters, 500_000))
        assertEquals(null, Fmt.chapterTitleAt(emptyList(), 0))
        for (t in 0L..150_000L step 5_000L) {
            assertEquals(PlaybackStateUi(chapters = chapters, positionMs = t).currentChapterTitle, Fmt.chapterTitleAt(chapters, t))
        }
        // Feeds don't always list them in order.
        assertEquals("Interview", Fmt.chapterTitleAt(chapters.reversed(), 130_000))
    }

    // ---- downloads ----

    private val mib = 1024L * 1024

    private fun item(
        id: String, state: DownloadState, progress: Float = 0f, bytes: Long = 0, total: Long = 0,
        show: String = "Reading Rainbow", title: String = "Ep $id",
    ) = DownloadQueueItem(
        feedId = "f1", episodeId = id, mediaId = "f1.$id", episodeTitle = title, feedTitle = show, imageUrl = "",
        state = state, origin = DownloadOrigin.MANUAL, progress = progress, bytesDownloaded = bytes, totalBytes = total,
    )

    private fun queued(n: Int, total: Long = 0) = (1..n).map { item("q$it", DownloadState.QUEUED, total = total) }
    private fun failed(n: Int) = (1..n).map { item("x$it", DownloadState.FAILED) }

    @Test fun episodeMetaSpeaksTheDownloadVocabulary() {
        assertEquals("Queued · 3 h · 40 min", Fmt.episodeMeta(ep.copy(downloadState = DownloadState.QUEUED), now, zone))
        assertEquals("Download failed · 3 h · 40 min", Fmt.episodeMeta(ep.copy(downloadState = DownloadState.FAILED), now, zone))
    }

    @Test fun downloadStripSaysTheOneThingThatMatters() {
        val active = item("a", DownloadState.DOWNLOADING, progress = 0.42f)
        val batch = DownloadsActivityState(active = listOf(active), queued = queued(15), failed = failed(1), completedInBatch = 2)
        assertEquals("Downloading 3 of 18 · Reading Rainbow · 42%", Fmt.downloadStripText(batch))
        assertEquals("Downloading 1 of 1 · Reading Rainbow · 42%", Fmt.downloadStripText(DownloadsActivityState(active = listOf(active))))
        // The percent is split off so a long show name can't push it out.
        assertEquals("Downloading 3 of 18 · Reading Rainbow", Fmt.downloadStripLead(batch))
        assertEquals("42%", Fmt.downloadStripPercent(batch))
        // Nothing received yet, and an item whose show isn't known yet.
        assertEquals("Downloading 1 of 1 · Reading Rainbow", Fmt.downloadStripText(DownloadsActivityState(active = listOf(active.copy(progress = 0f)))))
        assertEquals("Downloading 1 of 1 · Ep a · 42%", Fmt.downloadStripText(DownloadsActivityState(active = listOf(active.copy(feedTitle = "")))))
        assertEquals("Downloading 1 of 1 · 42%", Fmt.downloadStripText(DownloadsActivityState(active = listOf(active.copy(feedTitle = "", episodeTitle = "")))))

        assertEquals("Queued · 4 downloads", Fmt.downloadStripText(DownloadsActivityState(queued = queued(4))))
        assertEquals("Queued · 1 download", Fmt.downloadStripText(DownloadsActivityState(queued = queued(1), failed = failed(2))))
        assertEquals("2 downloads failed · Review", Fmt.downloadStripText(DownloadsActivityState(failed = failed(2))))
        assertEquals("1 download failed · Review", Fmt.downloadStripText(DownloadsActivityState(failed = failed(1))))
        assertEquals("", Fmt.downloadStripText(DownloadsActivityState()))
    }

    @Test fun waitingDownloadsSayWhatTheyWaitFor() {
        val offline = DownloadsActivityState(waitReason = DownloadWaitReason.OFFLINE, queued = queued(3))
        assertEquals("Waiting for connection · 3 downloads", Fmt.downloadStripText(offline))
        assertEquals("Waiting for connection", Fmt.waitLabel(offline))
        assertEquals("Waiting for Wi-Fi · 1 download", Fmt.downloadStripText(DownloadsActivityState(waitReason = DownloadWaitReason.NEEDS_WIFI, queued = queued(1))))
        assertEquals("Queued", Fmt.waitLabel(DownloadsActivityState(queued = queued(1))))

        assertEquals("Waiting", Fmt.queuedLabel(offline))
        assertEquals("Queued", Fmt.queuedLabel(DownloadsActivityState(active = listOf(item("a", DownloadState.DOWNLOADING)), queued = queued(1))))
    }

    @Test fun askingForDownloadsNeverPromisesProgressOffline() {
        assertEquals("Downloading…", Fmt.downloadStarted(online = true))
        assertEquals("Downloading 1 episode", Fmt.downloadStarted(online = true, count = 1))
        assertEquals("Downloading 7 episodes", Fmt.downloadStarted(online = true, count = 7))
        assertEquals("Will download when you're online", Fmt.downloadStarted(online = false))
        assertEquals("Will download when you're online", Fmt.downloadStarted(online = false, count = 7))
    }

    @Test fun speedStepsStayExactAndInRange() {
        assertEquals(1.25f, Fmt.stepSpeed(1.2f, 1), 0f)
        assertEquals(1.32f, Fmt.stepSpeed(1.37f, -1), 0f)
        // Many steps never drift off the hundredths.
        assertEquals(2f, (1..20).fold(1f) { s, _ -> Fmt.stepSpeed(s, 1) }, 0f)
        assertEquals(3f, Fmt.stepSpeed(2.98f, 1), 0f)
        assertEquals(0.5f, Fmt.stepSpeed(0.5f, -1), 0f)
    }

    @Test fun typedSpeedsAreParsedAndClamped() {
        assertEquals(1.37f, Fmt.parseSpeed("1.37")!!, 0f)
        assertEquals(1.35f, Fmt.parseSpeed("1,35")!!, 0f)
        assertEquals(0.8f, Fmt.parseSpeed(".8")!!, 0f)
        assertEquals(1f, Fmt.parseSpeed("1.")!!, 0f)
        assertEquals(3f, Fmt.parseSpeed("9")!!, 0f)
        assertEquals(0.5f, Fmt.parseSpeed("0.1")!!, 0f)
        assertNull(Fmt.parseSpeed(""))
        assertNull(Fmt.parseSpeed("."))
        assertNull(Fmt.parseSpeed("NaN"))

        for (ok in listOf("", "1", "1.", "1.3", "1.35", "1,35", ".5")) assertTrue(ok, Fmt.isSpeedInput(ok))
        for (bad in listOf("12", "1.355", "1.3.5", "-1", "1x")) assertFalse(bad, Fmt.isSpeedInput(bad))
    }

    @Test fun downloadsSheetHeaderSummarizesTheBatch() {
        val active = item("a", DownloadState.DOWNLOADING, progress = 0.5f, bytes = 20 * mib, total = 40 * mib)
        val batch = DownloadsActivityState(active = listOf(active), queued = queued(15), completedInBatch = 2)
        assertEquals("3 of 18 · 20 MB left", Fmt.downloadsSheetHeader(batch))
        assertEquals("3 of 18 · 240 MB left", Fmt.downloadsSheetHeader(batch.copy(queued = queued(11, total = 20 * mib) + queued(4))))
        assertEquals("3 of 18", Fmt.downloadsSheetHeader(batch.copy(active = listOf(active.copy(bytesDownloaded = 0, totalBytes = 0)))))
        assertEquals("4 queued · 80 MB left", Fmt.downloadsSheetHeader(DownloadsActivityState(queued = queued(4, total = 20 * mib))))
        assertEquals("2 failed", Fmt.downloadsSheetHeader(DownloadsActivityState(failed = failed(2))))
        assertEquals("", Fmt.downloadsSheetHeader(DownloadsActivityState()))
    }

    @Test fun downloadItemProgressKeepsOneUnit() {
        fun of(progress: Float, bytes: Long = 0, total: Long = 0) = Fmt.downloadItemProgress(item("a", DownloadState.DOWNLOADING, progress, bytes, total))
        assertEquals("42% · 14 / 33 MB", of(0.42f, 14 * mib, 33 * mib))
        assertEquals("50% · 20 / 40 MB", of(0.5f, 0, 40 * mib)) // no byte count: work it out
        assertEquals("25% · 10 / 40 MB", of(0f, 10 * mib, 40 * mib)) // no fraction: work it out
        assertEquals("50% · 0.8 / 1.5 GB", of(0.5f, 768 * mib, 1536 * mib))
        assertEquals("50% · 256 / 512 KB", of(0.5f, 256L * 1024, 512L * 1024))
        assertEquals("42%", of(0.42f))
        assertEquals("14 MB", of(0f, 14 * mib)) // size never announced
        assertEquals("Starting…", of(0f, 0, 33 * mib))
        assertEquals("100% · 33 / 33 MB", of(1f, 40 * mib, 33 * mib)) // ran past the announced size
    }

    @Test fun downloadOriginTags() {
        assertEquals("Manual", Fmt.downloadOriginTag(DownloadOrigin.MANUAL))
        assertEquals("Smart cache", Fmt.downloadOriginTag(DownloadOrigin.AUTO_CACHE))
    }

    @Test fun linksInPlainNotes() {
        val t = "Sponsor: https://example.com/deal. More at www.npr.org/upfirst, or (see https://en.wikipedia.org/wiki/Foo_(bar))."
        val l = Fmt.links(t)
        assertEquals(listOf("https://example.com/deal", "https://www.npr.org/upfirst", "https://en.wikipedia.org/wiki/Foo_(bar)"), l.map { it.url })
        assertEquals("https://example.com/deal", t.substring(l[0].start, l[0].end))
        assertEquals("www.npr.org/upfirst", t.substring(l[1].start, l[1].end))
        assertEquals(emptyList<Fmt.Link>(), Fmt.links("no links here, just text"))
    }

    @Test fun timestampsInNotes() {
        val t = "(0:00) Intro\n12:34 Interview\n1:02:03 Outro · ratio 3:1 · v1.2:30 · 99:75"
        assertEquals(listOf(0L, (12 * 60 + 34) * 1000L, ((60 + 2) * 60 + 3) * 1000L), Fmt.timestamps(t).map { it.ms })
        val first = Fmt.timestamps(t)[1]
        assertEquals("12:34", t.substring(first.start, first.end))
    }

    @Test fun tidyRangesDropsImagesAndBlankRuns() {
        fun tidy(s: String) = Fmt.tidyRanges(s).joinToString("") { s.substring(it.first, it.last + 1) }
        assertEquals("Hello\n\nWorld", tidy("\n \uFFFC\nHello\n\n\n \n\nWorld\n\n"))
        assertEquals("a\nb", tidy("a\nb"))
        assertEquals("a b", tidy("a\uFFFC b"))
        assertEquals("", tidy(" \n\uFFFC "))
    }

    @Test fun playerLayoutAdaptsToFoldAndLandscape() {
        // Fold cover screen (360×780): single pane, art fits without pushing transport off-screen.
        assertEquals(false, Fmt.playerTwoPane(360f, 780f))
        val coverArt = Fmt.playerArtSizeDp(360f, 780f, twoPane = false)
        assertEquals(true, coverArt in 140f..240f)
        // Unfolded Fold (~673×740) and landscape phone (~780×360): two-pane side-by-side.
        assertEquals(true, Fmt.playerTwoPane(673f, 740f))
        assertEquals(true, Fmt.playerTwoPane(780f, 360f))
        val landscapeArt = Fmt.playerArtSizeDp(780f, 360f, twoPane = true)
        assertEquals(true, landscapeArt <= 264f)
    }

    @Test fun deleteDownloadMessageRespectsPlayingGuard() {
        val guarded = DeleteDownloadsResult(deletedCount = 0, skippedPlayingCount = 1, message = "Can't delete while playing")
        assertEquals("Can't delete while playing", Fmt.deleteDownloadMessage(guarded, isAutoCached = false))
        assertEquals(
            "Pause playback before deleting the playing episode",
            Fmt.deleteDownloadMessage(DeleteDownloadsResult(deletedCount = 0, skippedPlayingCount = 1), isAutoCached = false),
        )
        assertEquals("Download deleted", Fmt.deleteDownloadMessage(DeleteDownloadsResult(deletedCount = 1), isAutoCached = false))
        assertEquals("Removed from cache", Fmt.deleteDownloadMessage(DeleteDownloadsResult(deletedCount = 1), isAutoCached = true))
    }

    @Test fun autoDeleteConfirmBodyPluralizes() {
        assertEquals("This will immediately delete 1 played download for this show.", Fmt.autoDeleteConfirmBody(1))
        assertEquals("This will immediately delete 5 played downloads for this show.", Fmt.autoDeleteConfirmBody(5))
    }

    @Test fun seekingStatusCountsAsLoadingWhileBuffering() {
        val seeking = PlaybackStateUi(episode = e, isPlaying = false, isBuffering = true, statusText = "Seeking…")
        assertEquals(true, Fmt.loading(seeking))
        assertEquals("Seeking…", Fmt.miniSubtitle(seeking, 0, hour))
    }

    @Test fun filterShowEpisodesMatchesTitleDescriptionSeasonEpisodeAndDate() {
        val eps = listOf(
            e.copy(
                id = "a",
                title = "The Architecture of Bridges",
                summary = "Roman Mars visits suspension bridges in San Francisco.",
                season = 2,
                episodeNumber = 14,
                publishedAt = ZonedDateTime.of(2024, 3, 12, 12, 0, 0, 0, zone).toInstant().toEpochMilli(),
            ),
            e.copy(
                id = "b",
                title = "Curb Cuts",
                summary = "How sidewalk ramps changed universal design forever.",
                season = 1,
                episodeNumber = 308,
                publishedAt = ZonedDateTime.of(2026, 12, 15, 12, 0, 0, 0, zone).toInstant().toEpochMilli(),
            ),
        )
        // Blank query returns full list
        assertEquals(listOf("a", "b"), Fmt.filterShowEpisodes(eps, "   ", now, zone).map { it.id })
        // Title substring (case-insensitive)
        assertEquals(listOf("a"), Fmt.filterShowEpisodes(eps, "BRIDGES", now, zone).map { it.id })
        // Description / summary match
        assertEquals(listOf("b"), Fmt.filterShowEpisodes(eps, "universal design", now, zone).map { it.id })
        // Season / episode number formats
        assertEquals(listOf("a"), Fmt.filterShowEpisodes(eps, "S2 E14", now, zone).map { it.id })
        assertEquals(listOf("a"), Fmt.filterShowEpisodes(eps, "s2e14", now, zone).map { it.id })
        assertEquals(listOf("b"), Fmt.filterShowEpisodes(eps, "#308", now, zone).map { it.id })
        // Date match (year, month name, ISO date)
        assertEquals(listOf("a"), Fmt.filterShowEpisodes(eps, "2024", now, zone).map { it.id })
        assertEquals(listOf("a"), Fmt.filterShowEpisodes(eps, "March bridges", now, zone).map { it.id })
        assertEquals(listOf("b"), Fmt.filterShowEpisodes(eps, "2026-12-15", now, zone).map { it.id })
        // Non-matching token
        assertEquals(emptyList<String>(), Fmt.filterShowEpisodes(eps, "quantum", now, zone).map { it.id })
    }

    @Test fun parseSeasonEpisodeQueryExtractsSeasonEpisodeAndRemainingText() {
        assertEquals(Triple(2, 14, ""), dev.mandel.layer.pods.db.PodsRepository.parseSeasonEpisodeQuery("S2 E14"))
        assertEquals(Triple(2, 14, ""), dev.mandel.layer.pods.db.PodsRepository.parseSeasonEpisodeQuery("s02e14"))
        assertEquals(Triple(null, 308, "curb cuts"), dev.mandel.layer.pods.db.PodsRepository.parseSeasonEpisodeQuery("curb #308 cuts"))
        assertEquals(Triple(null, null, "hard fork"), dev.mandel.layer.pods.db.PodsRepository.parseSeasonEpisodeQuery("hard fork"))
    }

    @Test fun layerSyncModeDerivesConsistentlyAcrossAllStates() {
        // Absent Layer ALWAYS wins over a remembered grant or stale state
        assertEquals(LayerSyncMode.STANDALONE, LayerSyncState(granted = true, available = false, checked = true, stale = true).mode)
        assertEquals(LayerSyncMode.STANDALONE, LayerSyncState(granted = false, available = false, checked = true).mode)
        // Unchecked startup without prior grant draws calm standalone UI (zero Frame-0 jump)
        assertEquals(LayerSyncMode.STANDALONE, LayerSyncState(granted = false, available = true, checked = false).mode)
        // Installed + checked + not yet granted -> OFFERED
        assertEquals(LayerSyncMode.OFFERED, LayerSyncState(granted = false, available = true, checked = true).mode)
        // Installed + granted -> CONNECTED
        assertEquals(LayerSyncMode.CONNECTED, LayerSyncState(granted = true, available = true, checked = true).mode)
        assertEquals(LayerSyncMode.CONNECTED, LayerSyncState(granted = true, available = true, checked = false).mode)
    }

    @Test fun layerSyncStatusIsQuietWhenHealthyAndActionableOnlyWhenNeeded() {
        val active = Fmt.layerSyncStatus(LayerSyncState(granted = true, available = true, checked = true, lastOkAt = now - 5 * min), now, zone)
        assertEquals(LayerSyncStatusUi("Layer sync", "Last synced 5 min ago", action = null, isError = false), active)

        val activeFirst = Fmt.layerSyncStatus(LayerSyncState(granted = true, available = true, checked = true, lastOkAt = 0L), now, zone)
        assertEquals(LayerSyncStatusUi("Layer sync", "Connected", action = null, isError = false), activeFirst)

        val ungranted = Fmt.layerSyncStatus(LayerSyncState(granted = false, available = true, checked = true), now, zone)
        assertEquals(LayerSyncStatusUi("Layer sync", "Sync shows and progress across devices", action = "Connect"), ungranted)

        val unavailable = Fmt.layerSyncStatus(LayerSyncState(granted = false, available = false, checked = true), now, zone)
        assertEquals(LayerSyncStatusUi("Saved on this phone", "Shows, progress and downloads", action = null, isError = false), unavailable)

        // Remembered grant after Layer uninstall STILL reads calmly as standalone!
        val uninstalledAfterGrant = Fmt.layerSyncStatus(LayerSyncState(granted = true, available = false, checked = true, stale = true, error = "boom"), now, zone)
        assertEquals(LayerSyncStatusUi("Saved on this phone", "Shows, progress and downloads", action = null, isError = false), uninstalledAfterGrant)

        val errored = Fmt.layerSyncStatus(LayerSyncState(granted = true, available = true, checked = true, error = "java.io.IOException: timeout"), now, zone)
        assertEquals(LayerSyncStatusUi("Layer sync problem", "The server took too long to respond", action = "Retry", isError = true), errored)

        val stale = Fmt.layerSyncStatus(LayerSyncState(granted = true, available = true, checked = true, stale = true, lastOkAt = now - 2 * hour), now, zone)
        assertEquals(LayerSyncStatusUi("Layer sync offline", "Last synced 2 h ago", action = "Retry", isError = false), stale)

        val staleNever = Fmt.layerSyncStatus(LayerSyncState(granted = true, available = true, checked = true, stale = true, lastOkAt = 0L), now, zone)
        assertEquals(LayerSyncStatusUi("Layer sync offline", "Not synced yet", action = "Retry", isError = false), staleNever)
    }

    @Test fun pausedAutoRefreshShowsUpdatesPausedAndNeverErrors() {
        val f = Feed(id = "rr", url = "https://rr/rss", title = "Reading Rainbow", cadenceSummary = "Weekly", episodeCount = 155)
        assertEquals("Weekly · 155 eps", Fmt.cadenceLine(f, autoRefresh = true))
        assertEquals("Updates paused · 155 eps", Fmt.cadenceLine(f, autoRefresh = false))
        assertEquals(ShowBody.EMPTY, Fmt.showBody(episodes = 0, refreshing = false, fetchedAt = 0L, error = "Timeout", episodesLoaded = true, autoRefresh = false))
        assertEquals(ShowBody.LIST, Fmt.showBody(episodes = 155, refreshing = false, fetchedAt = 0L, error = "Timeout", episodesLoaded = true, autoRefresh = false))
    }

    @Test fun exportCountsAndMessages() {
        val stats = LibraryExportStats(activeFeedCount = 79, touchedEpisodeCount = 412)
        assertEquals("79 shows", Fmt.exportFeedsCount(stats))
        assertEquals("79 shows · 412 episodes of history", Fmt.exportBackupCount(stats, includeHistory = true))
        assertEquals("79 shows", Fmt.exportBackupCount(stats, includeHistory = false))
        assertEquals("82 shows (3 archived)", Fmt.exportBackupCount(stats.copy(archivedFeedCount = 3), includeHistory = false))

        val backup = LibraryExportResult(
            format = LibraryExportFormat.PODS_JSON, feedCount = 79, episodeCount = 412, customPrefsCount = 2,
            includePlaybackHistory = true, content = "{}", suggestedFileName = "b.pods.json", mimeType = "application/json",
        )
        assertEquals("Backed up 79 shows · 412 episodes of history", Fmt.exportResultMessage(backup))
        assertEquals("Backed up 79 shows and settings", Fmt.exportResultMessage(backup.copy(episodeCount = 0, includePlaybackHistory = false)))
        assertEquals("Exported 1 show", Fmt.exportResultMessage(backup.copy(format = LibraryExportFormat.OPML, feedCount = 1)))
    }

    @Test fun importMessageSaysWhatChanged() {
        val none = LibraryImportResult(
            format = LibraryExportFormat.PODS_JSON, totalFeedsInFile = 79, feedsAdded = 0,
            episodesUpdated = 0, feedPrefsUpdated = 0, defaultsUpdated = false,
        )
        assertEquals("Added 12 shows · Updated 40 episodes and settings", Fmt.importResultMessage(none.copy(feedsAdded = 12, episodesUpdated = 40, feedPrefsUpdated = 2)))
        assertEquals("Added 1 show", Fmt.importResultMessage(none.copy(feedsAdded = 1)))
        assertEquals("Updated settings", Fmt.importResultMessage(none.copy(defaultsUpdated = true)))
        assertEquals("Nothing new in that file", Fmt.importResultMessage(none))
        assertEquals("No shows in that file", Fmt.importResultMessage(none.copy(totalFeedsInFile = 0)))
    }

    @Test fun showDefaultsReachSummaryAndConfirmationsFormatCleanly() {
        assertEquals("78 shows follow · 1 custom", Fmt.defaultsReach(78, 1))
        assertEquals("79 shows follow", Fmt.defaultsReach(79, 0))
        assertEquals("1 show follows", Fmt.defaultsReach(1, 0))

        assertEquals(
            "Check on · After 24 h · Stream · Ads cut · 1.2×",
            Fmt.showDefaultsSummaryLine(dev.mandel.layer.pods.model.ShowDefaults.DEFAULT),
        )
        assertEquals(
            "Paused · Never · Download 5 · Ads kept · 1.5×",
            Fmt.showDefaultsSummaryLine(
                dev.mandel.layer.pods.model.ShowDefaults(
                    autoRefresh = false,
                    autoDownload = true,
                    autoDownloadKeep = 5,
                    autoDeletePolicy = dev.mandel.layer.pods.model.AutoDeletePolicy.NEVER,
                    removeAds = false,
                    playbackSpeed = 1.5f,
                ),
            ),
        )
        assertEquals(
            "78 shows will stop checking for new episodes. 1 show with a custom setting keeps it.",
            Fmt.stopCheckingConfirmBody(78, 1),
        )
        assertEquals(
            "New episodes for 75 shows will download automatically (up to 3 per show).",
            Fmt.autoDownloadConfirmBody(75, 3),
        )
        assertEquals(
            "12 played downloads (640 MB) across shows using defaults.",
            Fmt.globalImmediateDeleteConfirmBody(12, 640L * 1024L * 1024L),
        )
    }

    // ---- truthful show notes & recent tab ----

    private fun notesBody(
        html: String = "",
        summary: String = "",
        parsed: String? = null,
        loaded: Boolean = true,
        refreshing: Boolean = false,
        lastRefreshAt: Long = 1L,
        canAutoRefresh: Boolean = true,
        mediaUrl: String = "https://cdn/ep.mp3",
    ) = Fmt.showNotesBody(html, summary, parsed, loaded, refreshing, lastRefreshAt, canAutoRefresh, mediaUrl)

    @Test fun showNotesBodyNeverLiesWhileLoadingOrRefreshing() {
        // Non-empty HTML or summary is always CONTENT even while local hydration is still running
        assertEquals(ShowNotesBody.CONTENT, notesBody(html = "<p>Notes</p>"))
        assertEquals(ShowNotesBody.CONTENT, notesBody(summary = "Summary on Frame 0", loaded = false))
        assertEquals(ShowNotesBody.CONTENT, notesBody(parsed = "Rendered notes", loaded = false))

        // Blank notes while local SQLite hasn't hydrated -> LOADING_LOCAL (never EMPTY!)
        assertEquals(ShowNotesBody.LOADING_LOCAL, notesBody(loaded = false, refreshing = false))
        assertEquals(ShowNotesBody.LOADING_LOCAL, notesBody(loaded = false, refreshing = true))

        // Blank notes after local hydration while feed is refreshing or unfetched stub -> LOADING_FEED
        assertEquals(ShowNotesBody.LOADING_FEED, notesBody(parsed = "", loaded = true, refreshing = true))
        assertEquals(ShowNotesBody.LOADING_FEED, notesBody(parsed = "", loaded = true, lastRefreshAt = 0L, mediaUrl = ""))

        // Genuinely empty ONLY when hydrated, not refreshing, and not awaiting an initial stub fetch
        assertEquals(ShowNotesBody.EMPTY, notesBody(parsed = "", loaded = true, refreshing = false))
        assertEquals(ShowNotesBody.EMPTY, notesBody(parsed = "", loaded = true, lastRefreshAt = 0L, mediaUrl = "", canAutoRefresh = false))
        assertEquals(ShowNotesBody.EMPTY, notesBody(parsed = "", loaded = true, lastRefreshAt = 0L))
        // Image-only HTML that parses to empty falls through cleanly to EMPTY when hydrated & idle
        assertEquals(ShowNotesBody.EMPTY, notesBody(html = "<img src='x'/>", parsed = "", loaded = true, refreshing = false))
    }

    @Test fun notesPreviewDecodesMarkupAndEntitiesForFrameZero() {
        assertEquals("Plain text", Fmt.notesPreview("  Plain text  "))
        assertEquals("A & B\n\nC", Fmt.notesPreview("<p>A &amp; B</p><p>C</p>"))
        assertEquals("Hello — world’s best\nLine two", Fmt.notesPreview("Hello &mdash; world&rsquo;s best\nLine two"))
        assertEquals("", Fmt.notesPreview("   "))
    }

    @Test fun recentLineAndSectionsFormatInProgressAndPlayedCleanly() {
        val inProg = ep.copy(positionMs = 16 * min, played = false, playedAt = now - 20 * min)
        val startedNoDur = ep.copy(durationMs = 0L, positionMs = 30_000L, played = false, playedAt = now - 30 * min)
        val done2h = ep.copy(id = "e2", played = true, playedAt = now - 2 * hour)
        val doneJustNow = ep.copy(id = "e3", played = true, playedAt = now - 20_000L)
        val doneOld = ep.copy(id = "e4", played = true, playedAt = now - 15 * day)

        val l1 = Fmt.recentLine(inProg, "The Allusionist", inProg.playedAt, now, zone)
        assertEquals("24 min left", l1.lead)
        assertEquals("The Allusionist", l1.rest)
        assertEquals("24 min left · The Allusionist", l1.text)

        val l2 = Fmt.recentLine(startedNoDur, "The Allusionist", startedNoDur.playedAt, now, zone)
        assertEquals("In progress", l2.lead)
        assertEquals("In progress · The Allusionist", l2.text)

        val l3 = Fmt.recentLine(done2h, "The Allusionist", done2h.playedAt, now, zone)
        assertEquals("", l3.lead)
        assertEquals("Played 2 h ago · The Allusionist", l3.text)

        assertEquals("Played just now", Fmt.playedAgo(doneJustNow.playedAt, now, zone))
        assertEquals("Played Dec 2", Fmt.playedAgo(doneOld.playedAt, now, zone))
        assertEquals("Played", Fmt.playedAgo(0L, now, zone))

        // recentSections puts in-progress first, then played, preserving latest-first order within each
        val mixed = listOf(
            dev.mandel.layer.pods.model.RecentEpisode(doneJustNow, feed),
            dev.mandel.layer.pods.model.RecentEpisode(inProg, feed),
            dev.mandel.layer.pods.model.RecentEpisode(done2h, feed),
            dev.mandel.layer.pods.model.RecentEpisode(startedNoDur.copy(id = "e5"), feed),
        )
        val (started, done) = recentSections(mixed)
        assertEquals(listOf("e1", "e5"), started.map { it.episode.id })
        assertEquals(listOf("e3", "e2"), done.map { it.episode.id })
    }

    @Test fun showErrorOmitsPauseUpdatesOnTransientConnectivityAndKeepsItOnPersistentErrors() {
        assertEquals(null, Fmt.showError(null))
        assertEquals(null, Fmt.showError("   "))

        // Transient connectivity errors: Retry only (canPause = false)
        val offline = Fmt.showError("java.net.UnknownHostException: Unable to resolve host \"feeds.npr.org\": No address associated with hostname")!!
        assertEquals("No connection, or the server is unavailable", offline.message)
        assertEquals("Couldn't refresh · No connection, or the server is unavailable", offline.bannerText)
        assertEquals(false, offline.canPause)

        val unreachable = Fmt.showError("Network is unreachable")!!
        assertEquals("No connection, or the server is unavailable", unreachable.message)
        assertEquals(false, unreachable.canPause)

        val timeout = Fmt.showError("java.net.SocketTimeoutException: failed to connect after 15000ms")!!
        assertEquals("The server took too long to respond", timeout.message)
        assertEquals(false, timeout.canPause)

        val abort = Fmt.showError("java.net.SocketException: Software caused connection abort")!!
        assertEquals("The connection to the server failed", abort.message)
        assertEquals(false, abort.canPause)

        val resetDuringSsl = Fmt.showError("javax.net.ssl.SSLHandshakeException: Connection reset by peer")!!
        assertEquals("The connection to the server failed", resetDuringSsl.message)
        assertEquals(false, resetDuringSsl.canPause)

        // Genuine persistent feed/server errors: offer Pause updates + Retry (canPause = true)
        val notFound = Fmt.showError("HTTP 404")!!
        assertEquals("No feed found at this address (404)", notFound.message)
        assertEquals(true, notFound.canPause)

        val gone = Fmt.showError("HTTP 410")!!
        assertEquals("Feed is no longer available (410)", gone.message)
        assertEquals(true, gone.canPause)

        val gatewayTimeout = Fmt.showError("HTTP 504 Gateway Timeout")!!
        assertEquals("The server is having problems (504)", gatewayTimeout.message)
        assertEquals(true, gatewayTimeout.canPause)

        val kuowHtml = Fmt.showError("Attr.value missing f. crossorigin (position:START_TAG <link rel='preconnect' href='https://www.kuow.org'>@1:240)")!!
        assertEquals("This link opens a web page, not a podcast feed", kuowHtml.message)
        assertEquals(true, kuowHtml.canPause)

        val kuowCleartext = Fmt.showError("java.net.UnknownServiceException: CLEARTEXT communication to www.kuow.org not permitted by network security policy")!!
        assertEquals("This feed uses an insecure http:// address", kuowCleartext.message)
        assertEquals(true, kuowCleartext.canPause)

        val xmlErr = Fmt.showError("org.xmlpull.v1.XmlPullParserException: expected: END_TAG {null}item (position:END_TAG </channel>@12:10)")!!
        assertEquals("This podcast feed has an error and can't be read", xmlErr.message)
        assertEquals(true, xmlErr.canPause)

        val tlsCert = Fmt.showError("javax.net.ssl.SSLHandshakeException: Chain validation failed")!!
        assertEquals("A secure connection to the server failed", tlsCert.message)
        assertEquals(true, tlsCert.canPause)
    }

    @Test fun finishedEpisodeStillLoadedLooksPlayed() {
        // Finished, still loaded in the mini-player.
        assertEquals(true, Fmt.playedIdle(played = true, current = true, playing = false, loading = false))
        // Replay tapped: connecting, then playing.
        assertEquals(false, Fmt.playedIdle(played = true, current = true, playing = false, loading = true))
        assertEquals(false, Fmt.playedIdle(played = true, current = true, playing = true, loading = false))
        // Another episode loading or playing never un-checks this one.
        assertEquals(true, Fmt.playedIdle(played = true, current = false, playing = false, loading = true))
        assertEquals(true, Fmt.playedIdle(played = true, current = false, playing = true, loading = true))
        assertEquals(false, Fmt.playedIdle(played = false, current = true, playing = false, loading = false))
        assertEquals(false, Fmt.playedIdle(played = false, current = false, playing = false, loading = false))
    }

    @Test fun endedOnlyAtTheVeryEndWithNothingInFlight() {
        val p = PlaybackStateUi(episode = e, positionMs = hour, durationMs = hour)
        assertEquals(true, Fmt.ended(p))
        assertEquals(false, Fmt.ended(p.copy(positionMs = hour - 10_000)))
        assertEquals(false, Fmt.ended(p.copy(isPlaying = true)))
        assertEquals(false, Fmt.ended(p.copy(isLoading = true)))
        assertEquals(false, Fmt.ended(p.copy(positionMs = 0, durationMs = 0)))
        assertEquals(false, Fmt.ended(PlaybackStateUi()))
    }

    @Test fun upNextSummary() {
        assertEquals("Up next · The Interview · 3", Fmt.upNextSummary("The Interview", 3))
        assertEquals("Up next · The Interview · 1", Fmt.upNextSummary(" The Interview ", 1))
        assertEquals("Up next · 2", Fmt.upNextSummary("", 2))
        assertEquals("", Fmt.upNextSummary("The Interview", 0))
        assertEquals("Up next · The Interview", Fmt.upNextLead("The Interview"))
    }

    @Test fun queuedSubtitle() {
        val ep = Episode(id = "e", feedId = "f", mediaUrl = "u", title = "T", showTitle = "Fallback", durationMs = 60 * min)
        assertEquals("Hard Fork · 1 h", Fmt.queuedSubtitle(ep, "Hard Fork"))
        assertEquals("Hard Fork · 40 min left", Fmt.queuedSubtitle(ep.copy(positionMs = 20 * min), "Hard Fork"))
        assertEquals("Fallback", Fmt.queuedSubtitle(ep.copy(durationMs = 0), ""))
    }
}
