package dev.mandel.layer.pods.playback

import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaConstants
import dev.mandel.layer.pods.art.ArtworkCache
import dev.mandel.layer.pods.art.PodsArtworkProvider
import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedSortMode
import dev.mandel.layer.pods.model.PredictedEpisode
import dev.mandel.layer.pods.model.SearchResults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy

@OptIn(UnstableApi::class)
class AndroidAutoLibraryTest {

    private val feedUpFirst = Feed(
        id = "f-upfirst",
        url = "https://feeds.npr.org/510318/podcast.xml",
        title = "Up First",
        author = "NPR",
        imageUrl = "https://cdn.example.com/art/up-first.jpg",
        newestReleaseAt = 3_000L,
        lastListenAt = 2_500L,
    )

    private val feedHardFork = Feed(
        id = "f-hardfork",
        url = "https://feeds.simplecast.com/l2i9YnTd",
        title = "Hard Fork",
        author = "NYT",
        imageUrl = "https://cdn.example.com/art/hard-fork.jpg",
        newestReleaseAt = 4_000L,
        lastListenAt = 1_000L,
    )

    private val epUpFirstNew = Episode(
        id = "ep-uf-2",
        feedId = feedUpFirst.id,
        mediaUrl = "https://cdn.example.com/audio/uf2.mp3",
        title = "Friday News Brief",
        showTitle = "Up First",
        imageUrl = "", // Intentionally blank: must fall back to feedUpFirst.imageUrl!
        publishedAt = 3_000L,
        durationMs = 900_000L,
        positionMs = 0L,
        played = false,
        downloadState = DownloadState.DOWNLOADED,
        localPath = "/data/user/0/dev.mandel.layer.pods/files/uf2.mp3",
    )

    private val epUpFirstInProgress = Episode(
        id = "ep-uf-1",
        feedId = feedUpFirst.id,
        mediaUrl = "https://cdn.example.com/audio/uf1.mp3",
        title = "Thursday News Brief",
        showTitle = "Up First",
        imageUrl = "https://cdn.example.com/art/uf1-ep.jpg",
        publishedAt = 2_000L,
        durationMs = 1_000_000L,
        positionMs = 400_000L,
        played = false,
        downloadState = DownloadState.NONE,
    )

    private val epHardForkPlayed = Episode(
        id = "ep-hf-2",
        feedId = feedHardFork.id,
        mediaUrl = "https://cdn.example.com/audio/hf2.mp3",
        title = "AI Agents Deep Dive",
        showTitle = "Hard Fork",
        imageUrl = "",
        publishedAt = 4_000L,
        durationMs = 3_600_000L,
        positionMs = 0L,
        played = true,
        downloadState = DownloadState.DOWNLOADING,
    )

    private val epHardForkUnplayed = Episode(
        id = "ep-hf-1",
        feedId = feedHardFork.id,
        mediaUrl = "https://cdn.example.com/audio/hf1.mp3",
        title = "Cars and Software",
        showTitle = "Hard Fork",
        imageUrl = "",
        publishedAt = 3_500L,
        durationMs = 3_000_000L,
        positionMs = 300_000L,
        played = false,
        downloadState = DownloadState.DOWNLOADED,
    )

    private class FakeBrowseSource(
        val feeds: List<Feed>,
        val sortMode: FeedSortMode = FeedSortMode.ALPHABETICAL,
        val predictions: List<PredictedEpisode> = emptyList(),
        val inProgress: List<Episode> = emptyList(),
        val downloaded: List<Episode> = emptyList(),
        val recent: List<Episode> = emptyList(),
        val byFeed: Map<String, List<Episode>> = emptyMap(),
        val parked: Episode? = null,
    ) : AndroidAutoLibrary.BrowseDataSource {
        override fun getPredictions(maxResults: Int) = predictions.take(maxResults)
        override fun getParkedEpisode() = parked
        override fun getAllActiveFeeds() = feeds
        override fun getFeedSortMode() = sortMode
        override fun getInProgressEpisodes(limit: Int) = inProgress.take(limit)
        override fun getDownloadedEpisodes() = downloaded
        override fun getRecentEpisodes(limit: Int, offset: Int) = recent.drop(offset).take(limit)
        override fun getEpisodesForFeed(feedId: String, limit: Int, offset: Int) =
            byFeed[feedId].orEmpty().drop(offset).take(limit)
        override fun getFeed(feedId: String) = feeds.firstOrNull { it.id == feedId }
    }

    @Before
    fun setUp() {
        PodsArtworkProvider.clearRegistryForTest()
    }

    @Test
    fun browseTreeExposesFourTabsAndPreservesNightstandCompatNodes() {
        val source = FakeBrowseSource(
            feeds = listOf(feedUpFirst, feedHardFork),
            sortMode = FeedSortMode.ALPHABETICAL,
            predictions = listOf(PredictedEpisode(epUpFirstNew, feedUpFirst, 0.95f, "Morning")),
            inProgress = listOf(epUpFirstInProgress),
            downloaded = listOf(epUpFirstNew, epHardForkUnplayed),
            recent = listOf(epHardForkPlayed, epUpFirstNew),
            byFeed = mapOf(
                feedUpFirst.id to listOf(epUpFirstNew, epUpFirstInProgress),
                feedHardFork.id to listOf(epHardForkPlayed, epHardForkUnplayed),
            ),
        )

        // Root has exact 4 AA tabs, preserving "subscriptions" ID for Nightstand
        val rootChildren = AndroidAutoLibrary.resolveChildren(AndroidAutoLibrary.ROOT_ID, 0, 50, source)
        assertEquals(4, rootChildren.size)
        val tabs = rootChildren.map { (it as AndroidAutoLibrary.BrowseChild.Tab).spec }
        assertEquals(
            listOf(
                AndroidAutoLibrary.NODE_FOR_YOU,
                AndroidAutoLibrary.NODE_SUBSCRIPTIONS,
                AndroidAutoLibrary.NODE_IN_PROGRESS,
                AndroidAutoLibrary.NODE_DOWNLOADED,
            ),
            tabs.map { it.id },
        )
        assertEquals(listOf("For You", "Shows", "In Progress", "Downloaded"), tabs.map { it.title })
        // Shows uses GRID_ITEM for browsable children; episode tabs use LIST_ITEM
        assertEquals(MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM, tabs[1].browsableStyle)
        assertEquals(MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM, tabs[0].browsableStyle)
        assertEquals(MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM, tabs[2].browsableStyle)
        assertEquals(MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM, tabs[3].browsableStyle)

        // Subscriptions sorted by FeedSortMode (ALPHABETICAL -> Hard Fork before Up First)
        val shows = AndroidAutoLibrary.resolveChildren(AndroidAutoLibrary.NODE_SUBSCRIPTIONS, 0, 50, source)
        assertEquals(
            listOf(feedHardFork.id, feedUpFirst.id),
            shows.map { (it as AndroidAutoLibrary.BrowseChild.Show).feed.id },
        )

        // For You, In Progress, Downloaded
        val forYou = AndroidAutoLibrary.resolveChildren(AndroidAutoLibrary.NODE_FOR_YOU, 0, 50, source)
        assertEquals(listOf(epUpFirstNew.mediaId), forYou.map { (it as AndroidAutoLibrary.BrowseChild.EpisodeEntry).episode.mediaId })

        // Verify For You strictly enforces For You === Cached even if source returns uncached entries
        val uncachedSource = FakeBrowseSource(
            feeds = listOf(feedUpFirst),
            predictions = listOf(
                PredictedEpisode(epUpFirstNew, feedUpFirst, 0.90f, "Usually weekday mornings"),
                PredictedEpisode(epUpFirstInProgress, feedUpFirst, 0.85f, "Uncached pick"),
            ),
        )
        val filteredForYou = AndroidAutoLibrary.resolveChildren(AndroidAutoLibrary.NODE_FOR_YOU, 0, 50, uncachedSource)
        assertEquals(
            listOf(epUpFirstNew.mediaId),
            filteredForYou.map { (it as AndroidAutoLibrary.BrowseChild.EpisodeEntry).episode.mediaId },
        )

        val inProg = AndroidAutoLibrary.resolveChildren(AndroidAutoLibrary.NODE_IN_PROGRESS, 0, 50, source)
        assertEquals(listOf(epUpFirstInProgress.mediaId), inProg.map { (it as AndroidAutoLibrary.BrowseChild.EpisodeEntry).episode.mediaId })

        val dl = AndroidAutoLibrary.resolveChildren(AndroidAutoLibrary.NODE_DOWNLOADED, 0, 50, source)
        assertEquals(
            listOf(epUpFirstNew.mediaId, epHardForkUnplayed.mediaId),
            dl.map { (it as AndroidAutoLibrary.BrowseChild.EpisodeEntry).episode.mediaId },
        )

        // Legacy Nightstand "recent" node remains directly routable
        val recent = AndroidAutoLibrary.resolveChildren(AndroidAutoLibrary.NODE_RECENT, 0, 50, source)
        assertEquals(
            listOf(epHardForkPlayed.mediaId, epUpFirstNew.mediaId),
            recent.map { (it as AndroidAutoLibrary.BrowseChild.EpisodeEntry).episode.mediaId },
        )

        // Show drill-down "feed:<id>" includes parent feed for fallback art
        val feedEps = AndroidAutoLibrary.resolveChildren("${AndroidAutoLibrary.FEED_PREFIX}${feedUpFirst.id}", 0, 50, source)
        assertEquals(2, feedEps.size)
        assertEquals(feedUpFirst, (feedEps[0] as AndroidAutoLibrary.BrowseChild.EpisodeEntry).feed)
    }

    @Test
    fun libraryRootRoutingAndStyleCapabilitiesMatchAndroidAutoContract() {
        assertEquals(
            AndroidAutoLibrary.NODE_FOR_YOU,
            AndroidAutoLibrary.resolveRootId(AndroidAutoLibrary.GOOGLE_QUICK_SEARCH_BOX, isSuggested = false, isRecent = false),
        )
        assertEquals(
            AndroidAutoLibrary.NODE_FOR_YOU,
            AndroidAutoLibrary.resolveRootId("com.google.android.projection.gearhead", isSuggested = true, isRecent = false),
        )
        assertEquals(
            AndroidAutoLibrary.NODE_IN_PROGRESS,
            AndroidAutoLibrary.resolveRootId("com.google.android.projection.gearhead", isSuggested = false, isRecent = true),
        )
        assertEquals(
            AndroidAutoLibrary.ROOT_ID,
            AndroidAutoLibrary.resolveRootId("com.google.android.projection.gearhead", isSuggested = false, isRecent = false),
        )

        val rootExtras = AndroidAutoLibrary.rootExtrasMap()
        assertEquals(true, rootExtras[AndroidAutoLibrary.EXTRA_CONTENT_STYLE_SUPPORTED])
        assertEquals(true, rootExtras[AndroidAutoLibrary.EXTRA_SEARCH_SUPPORTED])
        assertEquals(
            MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
            rootExtras[MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE],
        )
        assertEquals(
            MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            rootExtras[MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE],
        )
    }

    @Test
    fun completionAndDownloadExtrasUseVerifiedMedia3Constants() {
        // Verify Bug 1 fix: exact Media3 1.10.0 constant keys
        assertEquals("android.media.extra.PLAYBACK_STATUS", AndroidAutoLibrary.EXTRA_COMPLETION_STATUS)
        assertEquals("android.media.extra.PLAYBACK_STATUS", PodsPlaybackService.EXTRA_COMPLETION_STATUS)
        assertEquals("androidx.media.MediaItem.Extras.COMPLETION_PERCENTAGE", AndroidAutoLibrary.EXTRA_COMPLETION_PERCENTAGE)
        assertEquals("android.media.extra.DOWNLOAD_STATUS", AndroidAutoLibrary.EXTRA_DOWNLOAD_STATUS)

        // Unplayed + downloaded
        val unplayedDl = AndroidAutoLibrary.computeEpisodeExtras(epUpFirstNew)
        assertEquals(MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED, unplayedDl.completionStatus)
        assertEquals(0.0, unplayedDl.completionPercentage!!, 1e-6)
        assertEquals(MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED, unplayedDl.downloadStatus)
        assertEquals(2L, unplayedDl.downloadStatus)
        assertFalse(unplayedDl.played)

        // In progress (40%) + not downloaded
        val inProg = AndroidAutoLibrary.computeEpisodeExtras(epUpFirstInProgress)
        assertEquals(MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED, inProg.completionStatus)
        assertEquals(0.4, inProg.completionPercentage!!, 1e-6)
        assertEquals(MediaConstants.EXTRAS_VALUE_STATUS_NOT_DOWNLOADED, inProg.downloadStatus)
        assertEquals(400_000L, inProg.positionMs)
        assertEquals(1_000_000L, inProg.durationMs)

        // Played + downloading
        val played = AndroidAutoLibrary.computeEpisodeExtras(epHardForkPlayed)
        assertEquals(MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED, played.completionStatus)
        assertEquals(1.0, played.completionPercentage!!, 1e-6)
        assertEquals(MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADING, played.downloadStatus)
        assertTrue(played.played)
    }

    @Test
    fun adCutPlaybackPreservesFeedFallbackArtworkWhenEpisodeHasNoOwnImage() {
        // Bug 2 fix: episode with blank imageUrl falls back to feed.imageUrl via opaque content:// URI
        val resolvedUrl = AndroidAutoLibrary.resolveArtworkUrl(epUpFirstNew, feedUpFirst)
        assertEquals(feedUpFirst.imageUrl, resolvedUrl)

        val contentUriStr = AndroidAutoLibrary.resolveArtworkUriString(epUpFirstNew, feedUpFirst, ArtworkCache.LARGE)
        assertNotNull(contentUriStr)
        assertTrue(contentUriStr!!.startsWith("content://${PodsArtworkProvider.AUTHORITY}/art/"))
        val parsed = PodsArtworkProvider.parseUriString(contentUriStr)
        assertNotNull(parsed)
        assertEquals(ArtworkCache.LARGE, parsed!!.size)
        assertEquals(feedUpFirst.imageUrl, PodsArtworkProvider.lookupRegisteredUrl(parsed.sha256))

        // Episode with its own imageUrl keeps per-episode artwork
        assertEquals(epUpFirstInProgress.imageUrl, AndroidAutoLibrary.resolveArtworkUrl(epUpFirstInProgress, feedUpFirst))

        // AdCutPlaybackEngine.resolveMediaItemForSource preserves full metadata (show title + fallback art)
        val builtFromFeed = AdCutPlaybackEngine.resolveMediaItemForSource(
            episode = epUpFirstNew,
            feed = feedUpFirst,
            uri = null,
            prebuiltMediaItem = null,
        )
        assertEquals(epUpFirstNew.mediaId, builtFromFeed.mediaId)
        assertEquals("Up First", builtFromFeed.mediaMetadata.albumTitle?.toString())
        assertEquals("Friday News Brief", builtFromFeed.mediaMetadata.title?.toString())

        // Prebuilt MediaItem metadata is also preserved across URI override
        val prebuilt = MediaItem.Builder()
            .setMediaId(epUpFirstNew.mediaId)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("Custom Title")
                    .setAlbumTitle("Up First")
                    .build(),
            )
            .build()
        val preserved = AdCutPlaybackEngine.resolveMediaItemForSource(
            episode = epUpFirstNew,
            feed = feedUpFirst,
            uri = null,
            prebuiltMediaItem = prebuilt,
        )
        assertEquals("Custom Title", preserved.mediaMetadata.title?.toString())
        assertEquals("Up First", preserved.mediaMetadata.albumTitle?.toString())
    }

    @Test
    fun voiceSearchMatchesShowTitleFirstThenEpisodeAndEmptyQueryResumes() {
        val byFeed = mapOf(
            feedUpFirst.id to listOf(epUpFirstNew, epUpFirstInProgress),
            feedHardFork.id to listOf(epHardForkPlayed, epHardForkUnplayed),
        )

        // 1. Empty / blank query -> Resume
        assertEquals(
            AndroidAutoLibrary.VoiceSearchResult.Resume,
            AndroidAutoLibrary.resolveVoiceQuery("", SearchResults(), { byFeed[it].orEmpty() }),
        )
        assertEquals(
            AndroidAutoLibrary.VoiceSearchResult.Resume,
            AndroidAutoLibrary.resolveVoiceQuery("   ", SearchResults(), { byFeed[it].orEmpty() }),
        )

        // 2. Exact show name "Up First" -> picks latest unplayed episode of Up First (even if episode results list something else first)
        val upFirstMatch = AndroidAutoLibrary.resolveVoiceQuery(
            rawQuery = "Up First",
            searchResults = SearchResults(
                query = "Up First",
                feeds = listOf(feedHardFork, feedUpFirst),
                episodes = listOf(epHardForkUnplayed),
            ),
            episodesForFeed = { byFeed[it].orEmpty() },
        )
        assertTrue(upFirstMatch is AndroidAutoLibrary.VoiceSearchResult.MatchedEpisode)
        assertEquals(epUpFirstNew.mediaId, (upFirstMatch as AndroidAutoLibrary.VoiceSearchResult.MatchedEpisode).episode.mediaId)
        assertEquals(feedUpFirst.id, upFirstMatch.feed?.id)

        // 3. Show whose newest episode is already played ("Hard Fork") -> skips played ep to pick latest unplayed/in-progress ep
        val hardForkMatch = AndroidAutoLibrary.resolveVoiceQuery(
            rawQuery = "Hard Fork",
            searchResults = SearchResults(query = "Hard Fork", feeds = listOf(feedHardFork)),
            episodesForFeed = { byFeed[it].orEmpty() },
        )
        assertEquals(
            epHardForkUnplayed.mediaId,
            (hardForkMatch as AndroidAutoLibrary.VoiceSearchResult.MatchedEpisode).episode.mediaId,
        )

        // 4. Episode title match (no matching show) -> returns matching episode
        val epOnlyMatch = AndroidAutoLibrary.resolveVoiceQuery(
            rawQuery = "Cars and Software",
            searchResults = SearchResults(query = "Cars and Software", feeds = emptyList(), episodes = listOf(epHardForkUnplayed)),
            episodesForFeed = { emptyList() },
        )
        assertEquals(
            epHardForkUnplayed.mediaId,
            (epOnlyMatch as AndroidAutoLibrary.VoiceSearchResult.MatchedEpisode).episode.mediaId,
        )

        // 5. No match
        assertEquals(
            AndroidAutoLibrary.VoiceSearchResult.NoMatch,
            AndroidAutoLibrary.resolveVoiceQuery("Nonexistent Podcast", SearchResults(), { emptyList() }),
        )
    }

    @Test
    fun playbackResumptionFalseHydratesWithoutAutoplayAndForwardingPlayerNeverForcesPlay() {
        val source = FakeBrowseSource(
            feeds = listOf(feedUpFirst),
            inProgress = listOf(epUpFirstInProgress),
        )

        // isForPlayback = false -> resolves episode + position, shouldAutoPlay = false
        val hydratePlan = AndroidAutoLibrary.resolveResumptionPlan(
            isForPlayback = false,
            currentEpisode = null,
            currentFeed = null,
            source = source,
        )
        assertNotNull(hydratePlan)
        assertEquals(epUpFirstInProgress.mediaId, hydratePlan!!.episode.mediaId)
        assertEquals(400_000L, hydratePlan.startPositionMs)
        assertFalse(hydratePlan.shouldAutoPlay)

        // Coordinator metadata hydration keeps isPlaying == false & desiredPlaying == false
        val coord = PlaybackSessionCoordinator()
        coord.onMetadataHydrated(
            episode = hydratePlan.episode,
            feed = hydratePlan.feed,
            chapters = listOf(Chapter("Top Stories", 0L, 60_000L)),
            startPositionOverrideMs = hydratePlan.startPositionMs,
        )
        assertFalse(coord.isDesiredPlaying())
        assertFalse(coord.state.value.isPlaying)
        assertFalse(coord.state.value.isLoading)
        assertEquals(epUpFirstInProgress.mediaId, coord.state.value.episode?.mediaId)
        assertEquals(400_000L, coord.state.value.positionMs)

        // isForPlayback = true -> shouldAutoPlay = true
        val playPlan = AndroidAutoLibrary.resolveResumptionPlan(
            isForPlayback = true,
            currentEpisode = null,
            currentFeed = null,
            source = source,
        )
        assertTrue(playPlan!!.shouldAutoPlay)

        // PodsForwardingPlayer.setMediaItems when underlying player is paused passes playWhenReady = false
        var underlyingPlayWhenReady = false
        var playCalledCount = 0
        val fakePlayer = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getPlayWhenReady" -> underlyingPlayWhenReady
                "setPlayWhenReady" -> {
                    underlyingPlayWhenReady = args!![0] as Boolean
                    null
                }
                "play" -> {
                    playCalledCount++
                    underlyingPlayWhenReady = true
                    null
                }
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }
        } as Player

        var capturedPlayWhenReady: Boolean? = null
        var externalPlayTriggered = false
        val forwarding = PodsForwardingPlayer(
            player = fakePlayer,
            onExternalMediaItemSelected = { _, _, pwr ->
                capturedPlayWhenReady = pwr
                true
            },
            onExternalPlay = {
                externalPlayTriggered = true
                true
            },
        )

        val item = MediaItem.Builder().setMediaId(epUpFirstInProgress.mediaId).build()
        forwarding.setMediaItems(mutableListOf(item), 0, 400_000L)
        assertEquals(false, capturedPlayWhenReady)
        assertFalse(underlyingPlayWhenReady)
        assertEquals(0, playCalledCount)

        // Explicit play() triggers onExternalPlay cleanly
        forwarding.play()
        assertTrue(externalPlayTriggered)
    }

    @Test
    fun speedCycleStepsThroughPresetsAndWrapsCleanly() {
        assertEquals(1.2f, AndroidAutoLibrary.nextCycleSpeed(1.0f), 0.001f)
        assertEquals(1.5f, AndroidAutoLibrary.nextCycleSpeed(1.2f), 0.001f)
        assertEquals(2.0f, AndroidAutoLibrary.nextCycleSpeed(1.5f), 0.001f)
        assertEquals(1.0f, AndroidAutoLibrary.nextCycleSpeed(2.0f), 0.001f)
        assertEquals(1.5f, AndroidAutoLibrary.nextCycleSpeed(1.3f), 0.001f)

        assertEquals(CommandButton.ICON_PLAYBACK_SPEED_1_0, AndroidAutoLibrary.speedIconConstant(1.0f))
        assertEquals(CommandButton.ICON_PLAYBACK_SPEED_1_2, AndroidAutoLibrary.speedIconConstant(1.2f))
        assertEquals(CommandButton.ICON_PLAYBACK_SPEED_1_5, AndroidAutoLibrary.speedIconConstant(1.5f))
        assertEquals(CommandButton.ICON_PLAYBACK_SPEED_2_0, AndroidAutoLibrary.speedIconConstant(2.0f))
        assertEquals(CommandButton.ICON_PLAYBACK_SPEED, AndroidAutoLibrary.speedIconConstant(1.35f))
    }

    @Test
    fun resumptionPrefersTheParkedEpisodeOverGuessesButNotOverWhatsLoaded() {
        val parked = epHardForkUnplayed.copy(positionMs = 90_000L)
        val source = FakeBrowseSource(
            feeds = listOf(feedUpFirst, feedHardFork),
            predictions = listOf(PredictedEpisode(epUpFirstNew, feedUpFirst, 0.95f, "Morning")),
            inProgress = listOf(epUpFirstInProgress),
            recent = listOf(epUpFirstNew),
            parked = parked,
        )
        for (isForPlayback in listOf(false, true)) {
            val plan = AndroidAutoLibrary.resolveResumptionPlan(isForPlayback, currentEpisode = null, currentFeed = null, source = source)!!
            assertEquals(parked.mediaId, plan.episode.mediaId)
            assertEquals(feedHardFork.id, plan.feed?.id)
            assertEquals(90_000L, plan.startPositionMs)
            assertEquals(isForPlayback, plan.shouldAutoPlay)
        }

        val loaded = AndroidAutoLibrary.resolveResumptionPlan(true, epUpFirstInProgress, feedUpFirst, source)!!
        assertEquals(epUpFirstInProgress.mediaId, loaded.episode.mediaId)
    }

    @Test
    fun unplayableParkedEpisodeFallsBackToInProgress() {
        val source = FakeBrowseSource(
            feeds = listOf(feedUpFirst),
            inProgress = listOf(epUpFirstInProgress),
            parked = epHardForkUnplayed.copy(mediaUrl = "", localPath = null),
        )
        val plan = AndroidAutoLibrary.resolveResumptionPlan(true, currentEpisode = null, currentFeed = null, source = source)!!
        assertEquals(epUpFirstInProgress.mediaId, plan.episode.mediaId)
    }

    @Test
    fun forwardingPlayerIgnoresPrepareOnlyWhileAnEpisodeIsParked() {
        var parked = true
        val calls = mutableListOf<String>()
        val raw = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            calls += method.name
            null
        } as Player
        val player = PodsForwardingPlayer(raw, onExternalPlay = { true }, onExternalPrepare = { parked })

        // What MediaSession does for Play on an idle player: prepare() must not open the raw stream.
        player.prepare()
        player.play()
        assertTrue("reached ExoPlayer: $calls", calls.none { it == "prepare" || it == "play" })

        parked = false
        player.prepare()
        assertEquals(1, calls.count { it == "prepare" })
    }
}
