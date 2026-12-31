package dev.mandel.layer.pods.backup

import dev.mandel.layer.pods.model.AutoDeletePolicy
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.EpisodeDisplayPrefs
import dev.mandel.layer.pods.model.EpisodeQuote
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.LibraryExportFormat
import dev.mandel.layer.pods.model.ShowDefaults
import dev.mandel.layer.pods.model.UserAgentMode
import dev.mandel.layer.pods.sync.Keys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.ZoneOffset

class PodsBackupTest {

    private val upFirstUrl = "https://feeds.npr.org/510318/podcast.xml"
    private val readingRainbowUrl = "https://example.com/reading-rainbow/feed.xml"
    private val archivedUrl = "https://example.com/old-show/rss.xml"

    private val sampleFeeds = listOf(
        Feed(id = Keys.feed(readingRainbowUrl), url = readingRainbowUrl, title = "Reading Rainbow & Friends"),
        Feed(id = Keys.feed(upFirstUrl), url = upFirstUrl, title = "Up First"),
        Feed(id = Keys.feed(archivedUrl), url = archivedUrl, title = "Archived Classic", archived = true),
    )

    @Test
    fun opmlExportAndImportRoundTripEscapesXmlAndExcludesArchived() {
        val xml = PodsBackup.exportOpml(sampleFeeds, nowMs = 1_766_000_000_000L)
        assertTrue(xml.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"))
        assertTrue(xml.contains("<opml version=\"2.0\">"))
        assertTrue(xml.contains("Reading Rainbow &amp; Friends"))
        assertFalse("Archived shows should not be in OPML subscription list", xml.contains(archivedUrl))

        val parsed = PodsBackup.parseAny(xml)
        assertEquals(LibraryExportFormat.OPML, parsed.format)
        assertEquals(2, parsed.feeds.size)
        assertEquals("Reading Rainbow & Friends", parsed.feeds[0].title)
        assertEquals(readingRainbowUrl, parsed.feeds[0].url)
        assertEquals("Up First", parsed.feeds[1].title)
        assertEquals(upFirstUrl, parsed.feeds[1].url)
        assertNull(parsed.showDefaults)
        assertTrue(parsed.feedPrefsByFeedId.isEmpty())
        assertTrue(parsed.episodesByFeedId.isEmpty())
    }

    @Test
    fun fullJsonExportAndImportRoundTripWithPlaybackHistory() {
        val defaults = ShowDefaults(
            autoRefresh = true,
            autoDownload = true,
            autoDownloadKeep = 5,
            autoDeletePolicy = AutoDeletePolicy.NEVER,
            removeAds = false,
            playbackSpeed = 1.4f,
        )
        val display = EpisodeDisplayPrefs(
            showDate = true,
            showDuration = true,
            descriptionLines = 1,
            showEpisodeArt = false,
            showEpisodeNumber = true,
            showFileSize = true,
            showAdCutCount = false,
        )
        val rrId = Keys.feed(readingRainbowUrl)
        val ufId = Keys.feed(upFirstUrl)
        val feedPrefs = mapOf(
            rrId to FeedPrefs(
                feedId = rrId,
                autoRefresh = false,
                autoDeletePolicy = AutoDeletePolicy.IMMEDIATE,
                playbackSpeed = 1.0f,
                userAgent = UserAgentMode.CHROME,
                pinnedExactWake = true,
            ),
            // All-default show should be omitted from sparse export
            ufId to FeedPrefs(feedId = ufId),
        )
        val playedEp = Episode(
            id = Keys.episode("ep-guid-1", "https://cdn.example.com/1.mp3")!!,
            feedId = ufId,
            guid = "ep-guid-1",
            mediaUrl = "https://cdn.example.com/1.mp3",
            title = "Monday News",
            publishedAt = 1_765_000_000_000L,
            durationMs = 900_000L,
            programmeDurationMs = 820_000L,
            positionMs = 820_000L,
            played = true,
            playedAt = 1_765_010_000_000L,
            completedAt = 1_765_010_000_000L,
        )
        val inProgressEp = Episode(
            id = Keys.episode(null, "https://cdn.example.com/2.mp3")!!,
            feedId = rrId,
            guid = null,
            mediaUrl = "https://cdn.example.com/2.mp3",
            title = "LeVar Reads",
            publishedAt = 1_764_000_000_000L,
            durationMs = 1_800_000L,
            positionMs = 450_000L,
            played = false,
            playedAt = 1_765_020_000_000L,
        )
        val untouchedEp = Episode(
            id = Keys.episode("untouched", "https://cdn.example.com/3.mp3")!!,
            feedId = ufId,
            guid = "untouched",
            mediaUrl = "https://cdn.example.com/3.mp3",
            title = "Brand New Unplayed",
            publishedAt = 1_765_900_000_000L,
            durationMs = 600_000L,
        )

        val json = PodsBackup.exportJson(
            feeds = sampleFeeds,
            showDefaults = defaults,
            episodeDisplayPrefs = display,
            feedPrefsByFeedId = feedPrefs,
            touchedEpisodesByFeedId = mapOf(
                ufId to listOf(playedEp, untouchedEp),
                rrId to listOf(inProgressEp),
            ),
            includePlaybackHistory = true,
            nowMs = 1_766_000_000_000L,
        )

        val parsed = PodsBackup.parseAny("\uFEFF$json")
        assertEquals(LibraryExportFormat.PODS_JSON, parsed.format)
        assertEquals(1, parsed.version)
        assertEquals(3, parsed.feeds.size)
        assertTrue(parsed.feeds.first { it.url == archivedUrl }.archived)
        assertFalse(parsed.feeds.first { it.url == upFirstUrl }.archived)

        assertEquals(defaults, PodsBackup.mergeShowDefaults(ShowDefaults.DEFAULT, parsed.showDefaults))
        assertEquals(display, PodsBackup.mergeEpisodeDisplayPrefs(EpisodeDisplayPrefs(), parsed.episodeDisplay))

        assertEquals(1, parsed.feedPrefsByFeedId.size)
        val restoredRrPrefs = parsed.feedPrefsByFeedId.getValue(rrId)
        assertEquals(false, restoredRrPrefs.autoRefresh)
        assertEquals(AutoDeletePolicy.IMMEDIATE, restoredRrPrefs.autoDeletePolicy)
        assertEquals(1.0f, restoredRrPrefs.playbackSpeed)
        assertEquals(UserAgentMode.CHROME, restoredRrPrefs.userAgent)
        assertTrue(restoredRrPrefs.pinnedExactWake)
        assertNull(restoredRrPrefs.autoDownload)
        assertNull(restoredRrPrefs.removeAds)

        val ufEps = parsed.episodesByFeedId.getValue(ufId)
        assertEquals("Untouched episodes must not be exported", 1, ufEps.size)
        assertEquals(playedEp.id, ufEps[0].resolveId())
        assertEquals("ep-guid-1", ufEps[0].guid)
        assertTrue(ufEps[0].played)
        assertEquals(820_000L, ufEps[0].positionMs)
        assertEquals(820_000L, ufEps[0].durationMs)
        assertEquals(1_765_010_000_000L, ufEps[0].playedAt)
        assertEquals(1_765_010_000_000L, ufEps[0].completedAt)

        val rrEps = parsed.episodesByFeedId.getValue(rrId)
        assertEquals(1, rrEps.size)
        assertEquals(inProgressEp.id, rrEps[0].resolveId())
        assertFalse(rrEps[0].played)
        assertEquals(450_000L, rrEps[0].positionMs)
    }

    @Test
    fun fullJsonExportWithoutPlaybackHistoryOmitsEpisodesButPreservesSettings() {
        val ufId = Keys.feed(upFirstUrl)
        val ep = Episode(
            id = Keys.episode("g1", "https://cdn.example.com/1.mp3")!!,
            feedId = ufId,
            guid = "g1",
            mediaUrl = "https://cdn.example.com/1.mp3",
            title = "Played Ep",
            played = true,
            playedAt = 1_765_000_000_000L,
        )
        val json = PodsBackup.exportJson(
            feeds = sampleFeeds,
            showDefaults = ShowDefaults(playbackSpeed = 1.5f),
            episodeDisplayPrefs = EpisodeDisplayPrefs(descriptionLines = 3),
            feedPrefsByFeedId = mapOf(ufId to FeedPrefs(feedId = ufId, removeAds = false)),
            touchedEpisodesByFeedId = mapOf(ufId to listOf(ep)),
            includePlaybackHistory = false,
        )
        val parsed = PodsBackup.parseAny(json)
        assertEquals(3, parsed.feeds.size)
        assertEquals(1.5f, PodsBackup.mergeShowDefaults(ShowDefaults.DEFAULT, parsed.showDefaults).playbackSpeed, 0.001f)
        assertEquals(3, PodsBackup.mergeEpisodeDisplayPrefs(EpisodeDisplayPrefs(), parsed.episodeDisplay).descriptionLines)
        assertEquals(false, parsed.feedPrefsByFeedId.getValue(ufId).removeAds)
        assertTrue(parsed.episodesByFeedId.isEmpty())
    }

    @Test
    fun losslessMergeFeedPrefsNeverWipesLocalOverridesWhenBackupInherits() {
        val local = FeedPrefs(
            feedId = "f1",
            autoRefresh = false,
            removeAds = false,
            userAgent = UserAgentMode.ANTENNAPOD,
            pinnedExactWake = true,
        )
        val imported = FeedPrefs(
            feedId = "f1",
            autoDeletePolicy = AutoDeletePolicy.NEVER,
            playbackSpeed = 1.6f,
        )
        val merged = PodsBackup.mergeFeedPrefs(local, imported)
        assertEquals(false, merged.autoRefresh)
        assertEquals(false, merged.removeAds)
        assertEquals(AutoDeletePolicy.NEVER, merged.autoDeletePolicy)
        assertEquals(1.6f, merged.playbackSpeed)
        assertEquals(UserAgentMode.ANTENNAPOD, merged.userAgent)
        assertTrue(merged.pinnedExactWake)
    }

    @Test
    fun losslessMergeEpisodeStateRespectsLwwAndMaxProgress() {
        val importedOlder = BackupEpisode(
            guid = "g1",
            played = false,
            playedAt = 1000L,
            positionMs = 60_000L,
            durationMs = 600_000L,
        )
        val localNewer = LocalEpisodeState(
            id = "e1",
            guid = "g1",
            played = true,
            playedAt = 5000L,
            completedAt = 5000L,
            positionMs = 590_000L,
            durationMs = 600_000L,
        )
        // Newer local state must never regress
        val keepLocal = PodsBackup.mergeEpisodeState(localNewer, importedOlder)
        assertFalse(keepLocal.changed)
        assertTrue(keepLocal.played)
        assertEquals(590_000L, keepLocal.positionMs)
        assertEquals(5000L, keepLocal.playedAt)

        // Newer imported state updates older local state
        val importedNewer = BackupEpisode(
            guid = "g1",
            played = true,
            playedAt = 9000L,
            completedAt = 9000L,
            positionMs = 600_000L,
            durationMs = 600_000L,
        )
        val localOlder = LocalEpisodeState(
            id = "e1",
            guid = "g1",
            played = false,
            playedAt = 2000L,
            positionMs = 120_000L,
            durationMs = 600_000L,
        )
        val takeImported = PodsBackup.mergeEpisodeState(localOlder, importedNewer)
        assertTrue(takeImported.changed)
        assertTrue(takeImported.played)
        assertEquals(600_000L, takeImported.positionMs)
        assertEquals(9000L, takeImported.playedAt)

        // Missing timestamps fall back to lossless max-progress merge
        val localNoTs = LocalEpisodeState(id = "e2", played = false, playedAt = 0L, positionMs = 180_000L)
        val importedNoTs = BackupEpisode(guid = "g2", played = false, playedAt = 0L, positionMs = 300_000L)
        val maxMerged = PodsBackup.mergeEpisodeState(localNoTs, importedNoTs)
        assertTrue(maxMerged.changed)
        assertFalse(maxMerged.played)
        assertEquals(300_000L, maxMerged.positionMs)

        // Idempotent re-import produces changed = false
        val same = PodsBackup.mergeEpisodeState(
            LocalEpisodeState(
                id = "e1",
                played = true,
                playedAt = 9000L,
                completedAt = 9000L,
                positionMs = 600_000L,
                durationMs = 600_000L,
            ),
            importedNewer,
        )
        assertFalse(same.changed)
    }

    @Test
    fun parseAnySupportsTsvAndRejectsInvalidOrFutureVersionFiles() {
        val tsv = "Up First\t$upFirstUrl\n"
        val parsedTsv = PodsBackup.parseAny(tsv)
        assertEquals(LibraryExportFormat.OPML, parsedTsv.format)
        assertEquals(1, parsedTsv.feeds.size)
        assertEquals(upFirstUrl, parsedTsv.feeds[0].url)

        for (bad in listOf("", "   ", "not a feed file", """{"foo":"bar"}""", """{"format":"dev.mandel.layer.pods.backup","v":99}""")) {
            try {
                PodsBackup.parseAny(bad)
                fail("Expected IllegalArgumentException for: $bad")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun suggestedFileNamesMatchExpectedExtensions() {
        val dec18 = 1_797_552_000_000L // 2026-12-18T00:00:00Z
        assertEquals(
            "pods-subscriptions-2026-12-18.opml",
            PodsBackup.suggestedFileName(LibraryExportFormat.OPML, dec18, ZoneOffset.UTC),
        )
        assertEquals(
            "pods-backup-2026-12-18.pods.json",
            PodsBackup.suggestedFileName(LibraryExportFormat.PODS_JSON, dec18, ZoneOffset.UTC),
        )
    }

    @Test
    fun savedQuotesRoundTripInBackupJsonExcludingSoftDeletedAndMergingLww() {
        val ufId = Keys.feed(upFirstUrl)
        val rrId = Keys.feed(readingRainbowUrl)
        val q1 = EpisodeQuote(
            quoteId = "q-1",
            feedId = ufId,
            epId = "ep-1",
            startMs = 120_000L,
            endMs = 135_000L,
            displayMs = 115_000L,
            body = "Systems fail at the seams where ownership is unclear.",
            episodeTitle = "Monday News",
            showTitle = "Up First",
            sourceKey = "manual_on_device",
            createdAt = 1_765_100_000_000L,
            updatedAt = 1_765_100_000_000L,
            deletedAt = null,
        )
        val q2 = EpisodeQuote(
            quoteId = "q-2",
            feedId = rrId,
            epId = "ep-2",
            startMs = null,
            endMs = null,
            displayMs = 45_000L,
            body = "But you don't have to take my word for it.",
            episodeTitle = "LeVar Reads",
            showTitle = "Reading Rainbow & Friends",
            sourceKey = "https://example.com/transcript.vtt",
            createdAt = 1_765_200_000_000L,
            updatedAt = 1_765_200_500_000L,
            deletedAt = null,
        )
        val deletedQuote = EpisodeQuote(
            quoteId = "q-deleted",
            feedId = ufId,
            epId = "ep-1",
            body = "Deleted quote should not export",
            episodeTitle = "Monday News",
            showTitle = "Up First",
            createdAt = 1_765_000_000_000L,
            updatedAt = 1_765_050_000_000L,
            deletedAt = 1_765_050_000_000L,
        )

        // Export even with includePlaybackHistory = false -> saved quotes are still preserved!
        val json = PodsBackup.exportJson(
            feeds = sampleFeeds,
            showDefaults = ShowDefaults.DEFAULT,
            episodeDisplayPrefs = EpisodeDisplayPrefs(),
            feedPrefsByFeedId = emptyMap(),
            touchedEpisodesByFeedId = emptyMap(),
            includePlaybackHistory = false,
            nowMs = 1_766_000_000_000L,
            quotes = listOf(q1, q2, deletedQuote),
        )
        assertFalse(json.contains("q-deleted"))

        val parsed = PodsBackup.parseAny(json)
        assertEquals(2, parsed.quotes.size)
        // Ordered newest createdAt first
        assertEquals("q-2", parsed.quotes[0].quoteId)
        assertEquals(rrId, parsed.quotes[0].resolveFeedId())
        assertEquals(readingRainbowUrl, parsed.quotes[0].feedUrl)
        assertEquals(null, parsed.quotes[0].startMs)
        assertEquals(45_000L, parsed.quotes[0].displayMs)
        assertEquals(q2.body, parsed.quotes[0].body)
        assertEquals(q2, parsed.quotes[0].toEpisodeQuote())

        assertEquals("q-1", parsed.quotes[1].quoteId)
        assertEquals(ufId, parsed.quotes[1].resolveFeedId())
        assertEquals(upFirstUrl, parsed.quotes[1].feedUrl)
        assertEquals(120_000L, parsed.quotes[1].startMs)
        assertEquals(135_000L, parsed.quotes[1].endMs)
        assertEquals(115_000L, parsed.quotes[1].displayMs)
        assertEquals(q1, parsed.quotes[1].toEpisodeQuote())

        // LWW merge: missing adopts, identical/older returns null, newer adopts
        assertEquals(q1, PodsBackup.mergeQuote(local = null, imported = q1))
        assertNull(PodsBackup.mergeQuote(local = q1, imported = q1))
        assertNull(PodsBackup.mergeQuote(local = q1.copy(updatedAt = q1.updatedAt + 1000L), imported = q1))
        val newerQ1 = q1.copy(body = "Edited quote body", updatedAt = q1.updatedAt + 5000L)
        assertEquals(newerQ1, PodsBackup.mergeQuote(local = q1, imported = newerQ1))
    }

    @Test fun starOnlyAndUnstarredEpisodesRoundTripWithoutProgress() {
        val feed = sampleFeeds.first()
        val ep = Episode(id = "one", feedId = feed.id, mediaUrl = "u", title = "Star", starred = true, starredAt = 20)
        val other = ep.copy(id = "two", mediaUrl = "v", starred = false, starredAt = 30)
        val json = PodsBackup.exportJson(sampleFeeds, ShowDefaults(), EpisodeDisplayPrefs(), emptyMap(),
            mapOf(feed.id to listOf(ep, other)))
        val episodes = PodsBackup.parseAny(json).episodesByFeedId.getValue(feed.id)
        assertEquals(setOf(true to 20L, false to 30L), episodes.map { it.starred to it.starredAt }.toSet())
    }

    @Test fun backupWithoutHistoryPreservesStarsWithoutPlaybackFields() {
        val feed = sampleFeeds.first()
        val ep = Episode(id = "one", feedId = feed.id, mediaUrl = "u", title = "Star", starred = true,
            starredAt = 30, played = true, playedAt = 20, completedAt = 21, positionMs = 12345)
        val json = PodsBackup.exportJson(sampleFeeds, ShowDefaults(), EpisodeDisplayPrefs(), emptyMap(),
            mapOf(feed.id to listOf(ep)), includePlaybackHistory = false)
        val restored = PodsBackup.parseAny(json).episodesByFeedId.getValue(feed.id).single()
        assertTrue(restored.starred)
        assertEquals(30L, restored.starredAt)
        assertFalse(restored.played)
        assertEquals(0L, restored.playedAt)
        assertEquals(0L, restored.completedAt)
        assertEquals(0L, restored.positionMs)
    }
}
