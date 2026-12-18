package dev.mandel.layer.pods.ui

import dev.mandel.layer.pods.ui.Screen.Archived
import dev.mandel.layer.pods.ui.Screen.EpisodeDetail
import dev.mandel.layer.pods.ui.Screen.Home
import dev.mandel.layer.pods.ui.Screen.Show
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitLayoutTest {
    private val feeds = listOf("a", "b", "c")
    private val picks = listOf(EpisodeDetail("b", "b1"), EpisodeDetail("c", "c1"))

    private fun resolve(
        vararg stack: Screen, tab: HomeTab = HomeTab.FEEDS, feeds: List<String> = this.feeds,
        predicted: List<EpisodeDetail> = picks, playing: String? = null, heldShow: HeldShow? = null, heldEpisode: EpisodeDetail? = null,
    ) = Split.resolve(stack.toList(), tab, feeds, predicted, playing, heldShow, heldEpisode)

    private fun UiModel.draw(playing: String? = null, feeds: List<String> = this@SplitLayoutTest.feeds, predicted: List<EpisodeDetail> = picks): SplitPanes =
        panes(feeds, predicted, playing).also { hold(it.right, playing) } // what PodsRoot does every time it draws

    private fun unfolded() = UiModel().apply { split = true }

    // ---- breakpoint ----

    @Test fun splitsOnlyWhenUnfolded() {
        for (w in listOf(360f, 411f, 600f, 663.9f)) assertFalse("$w", Split.isSplit(w))
        for (w in listOf(664f, 673.5f, 840f, 1280f)) assertTrue("$w", Split.isSplit(w))
        // Half a Fold is tight; no phone is.
        assertTrue(Split.isHalfPane((664f - 1f) / 2))
        assertTrue(Split.isHalfPane(336.25f))
        assertFalse(Split.isHalfPane(360f))
    }

    // ---- what the halves show ----

    @Test fun homePicksThePlayingShowThenTheFirst() {
        assertEquals(SplitPanes(Home, Show("a")), resolve(Home))
        assertEquals(SplitPanes(Home, Show("b")), resolve(Home, playing = "b"))
        // Playing something archived or unsubscribed isn't a reason to show it.
        assertEquals(SplitPanes(Home, Show("a")), resolve(Home, playing = "gone"))
        assertEquals(SplitPanes(Home, null), resolve(Home, feeds = emptyList(), predicted = emptyList()))
    }

    @Test fun levelOneShowsWhatWasOpened() {
        assertEquals(SplitPanes(Home, Show("c")), resolve(Home, Show("c"), playing = "b"))
        assertEquals(SplitPanes(Archived, Show("old")), resolve(Home, Archived, Show("old")))
        assertEquals(SplitPanes(Archived, Show("b")), resolve(Home, Archived, playing = "b"))
    }

    @Test fun forYouShowsItsTopPickOrTheOneTapped() {
        assertEquals(SplitPanes(Home, picks[0]), resolve(Home, tab = HomeTab.FOR_YOU))
        assertEquals(SplitPanes(Home, EpisodeDetail("c", "c1")), resolve(Home, EpisodeDetail("c", "c1"), tab = HomeTab.FOR_YOU))
        assertEquals(SplitPanes(Home, Show("a")), resolve(Home, tab = HomeTab.FOR_YOU, predicted = emptyList()))
        // Home falls back to Feeds (Welcome) without shows, and so does the right half.
        assertEquals(SplitPanes(Home, null), resolve(Home, tab = HomeTab.FOR_YOU, feeds = emptyList()))
    }

    @Test fun levelTwoIsTheShowAndItsEpisode() {
        assertEquals(SplitPanes(Show("a"), EpisodeDetail("a", "1")), resolve(Home, Show("a"), EpisodeDetail("a", "1")))
        assertEquals(SplitPanes(Show("old"), EpisodeDetail("old", "1")), resolve(Home, Archived, Show("old"), EpisodeDetail("old", "1")))
        // Piled up while folded: the episode's own show, never some other one that happens to be underneath.
        assertEquals(SplitPanes(Show("b"), EpisodeDetail("b", "1")), resolve(Home, Show("a"), EpisodeDetail("b", "1")))
        assertEquals(SplitPanes(Show("b"), EpisodeDetail("b", "1")), resolve(Home, EpisodeDetail("a", "1"), EpisodeDetail("b", "1")))
        assertEquals(SplitPanes(Home, Show("a")), resolve(Home, EpisodeDetail("a", "1"), Show("a")))
    }

    @Test fun picksHoldStillWhileListsReRank() {
        // A guess follows playback when it starts; anything else stays until it's gone.
        assertEquals(HeldShow("b"), Split.pickShow(HeldShow("a", guess = true), playing = "b", feeds = feeds))
        assertEquals(HeldShow("a", guess = true), Split.pickShow(HeldShow("a", guess = true), null, listOf("c", "b", "a")))
        assertEquals(HeldShow("a"), Split.pickShow(HeldShow("a"), playing = "b", feeds = feeds))
        assertEquals(HeldShow("b"), Split.pickShow(HeldShow("gone"), playing = "b", feeds = feeds))
        assertNull(Split.pickShow(HeldShow("a"), null, emptyList()))

        assertEquals(picks[0], Split.pickEpisode(picks[0], picks.reversed()))
        assertEquals(picks[1], Split.pickEpisode(EpisodeDetail("a", "dismissed"), picks.drop(1)))

        val vm = unfolded()
        assertEquals(Show("a"), vm.draw().right)
        assertEquals(Show("a"), vm.draw(feeds = listOf("c", "b", "a")).right) // re-sorted
        assertEquals(Show("b"), vm.draw(playing = "b").right) // playback arrives
        assertEquals(Show("b"), vm.draw(playing = "c").right) // and moves on
    }

    // ---- tapping while unfolded ----

    @Test fun showsReplaceEachOther() {
        val vm = unfolded()
        vm.openShow("a"); vm.openShow("b"); vm.openShow("b"); vm.openShow("c")
        assertEquals(listOf(Home, Show("c")), vm.stack.toList())
        vm.openArchived()
        vm.openShow("old"); vm.openShow("older")
        assertEquals(listOf(Home, Archived, Show("older")), vm.stack.toList())
    }

    @Test fun episodesReplaceEachOtherAndBackIsOneStep() {
        val vm = unfolded()
        // From the show Home picked by itself: it becomes a real step.
        assertEquals(Show("a"), vm.draw().right)
        vm.openEpisode("a", "1")
        vm.openEpisode("a", "2")
        assertEquals(listOf(Home, Show("a"), EpisodeDetail("a", "2")), vm.stack.toList())
        assertEquals(SplitPanes(Show("a"), EpisodeDetail("a", "2")), vm.draw())
        // From the player or Downloads: another show's episode brings its show along.
        vm.openEpisode("b", "9")
        assertEquals(SplitPanes(Show("b"), EpisodeDetail("b", "9")), vm.draw())
        assertTrue(vm.back())
        assertEquals(SplitPanes(Home, Show("b")), vm.draw())
        assertEquals(listOf(Home, Show("b")), vm.stack.toList())
    }

    @Test fun backLeavesTheAppFromLevelOne() {
        val vm = unfolded()
        assertFalse(vm.canGoBack)
        vm.openShow("a")
        assertFalse(vm.canGoBack)
        assertFalse(vm.back())
        assertEquals(listOf(Home, Show("a")), vm.stack.toList())
        // Search closes first, and what's on the right stays.
        vm.updateQuery("x")
        assertTrue(vm.canGoBack)
        assertTrue(vm.back())
        assertFalse(vm.searching)
        assertEquals(SplitPanes(Home, Show("a")), vm.draw())
        assertFalse(vm.canGoBack)
    }

    @Test fun forYouStaysPutWhileBrowsingItsEpisodes() {
        val vm = unfolded()
        vm.openShow("c")
        vm.draw()
        vm.selectTab(HomeTab.FOR_YOU)
        assertEquals(SplitPanes(Home, picks[0]), vm.draw())
        vm.openEpisode("b", "b1", besideHome = true)
        vm.openEpisode("c", "c1", besideHome = true)
        assertEquals(listOf(Home, EpisodeDetail("c", "c1")), vm.stack.toList())
        assertEquals(SplitPanes(Home, EpisodeDetail("c", "c1")), vm.draw())
        // Back goes to Feeds, with the show that was open there; For You remembers its episode too.
        assertTrue(vm.back())
        assertEquals(HomeTab.FEEDS, vm.tab)
        assertEquals(SplitPanes(Home, Show("c")), vm.draw())
        assertFalse(vm.canGoBack)
        vm.selectTab(HomeTab.FOR_YOU)
        assertEquals(EpisodeDetail("c", "c1"), vm.draw().right)
    }

    @Test fun showTitleOnAnEpisodeBringsTheShowIn() {
        val vm = unfolded()
        vm.selectTab(HomeTab.FOR_YOU)
        vm.draw()
        // Straight from the automatic pick: nothing is on the stack for it yet.
        vm.openShowFrom("b", "b1")
        assertEquals(SplitPanes(Show("b"), EpisodeDetail("b", "b1")), vm.draw())
        assertTrue(vm.back())
        assertEquals(SplitPanes(Home, Show("b")), vm.draw())
        assertEquals(HomeTab.FOR_YOU, vm.tab)
    }

    @Test fun searchResultsStayBesideTheirEpisode() {
        val vm = unfolded()
        vm.updateQuery("x")
        vm.openEpisode("b", "1", besideHome = true)
        assertEquals(SplitPanes(Home, EpisodeDetail("b", "1")), vm.draw())
        // Clearing the field, by Back or by hand, doesn't swap the left half away.
        assertTrue(vm.back())
        assertEquals(SplitPanes(Home, EpisodeDetail("b", "1")), vm.draw())
    }

    @Test fun archivedIsALevelOfItsOwn() {
        val vm = unfolded()
        vm.openArchived()
        assertEquals(SplitPanes(Archived, Show("a")), vm.draw())
        vm.openShow("old")
        vm.openEpisode("old", "1")
        assertEquals(SplitPanes(Show("old"), EpisodeDetail("old", "1")), vm.draw())
        assertTrue(vm.back())
        assertEquals(SplitPanes(Archived, Show("old")), vm.draw())
        assertTrue(vm.back())
        assertEquals(SplitPanes(Home, Show("a")), vm.draw()) // an archived show doesn't follow you to Home
        assertFalse(vm.canGoBack)
    }

    // ---- folded, unchanged ----

    @Test fun foldedNavigationStacksAndPops() {
        val vm = UiModel()
        vm.openShow("a"); vm.openShow("a")
        vm.openEpisode("a", "1")
        assertEquals(listOf(Home, Show("a"), EpisodeDetail("a", "1")), vm.stack.toList())
        // The show title goes back to the show underneath instead of stacking another.
        vm.openShowFrom("a", "1")
        assertEquals(listOf(Home, Show("a")), vm.stack.toList())
        assertTrue(vm.canGoBack)
        assertTrue(vm.back())
        assertEquals(Home, vm.top)
        assertFalse(vm.back())

        // From For You there's no show underneath: it opens on top, and Back retraces.
        vm.selectTab(HomeTab.FOR_YOU)
        vm.openEpisode("b", "b1", besideHome = true)
        vm.openShowFrom("b", "b1")
        assertEquals(listOf(Home, EpisodeDetail("b", "b1"), Show("b")), vm.stack.toList())
        assertTrue(vm.back()); assertTrue(vm.back())
        assertEquals(Home, vm.top)
        assertEquals(HomeTab.FOR_YOU, vm.tab)
        assertTrue(vm.back())
        assertEquals(HomeTab.FEEDS, vm.tab)
        assertFalse(vm.canGoBack)
    }

    @Test fun foldedSearchSurvivesOpeningAResult() {
        val vm = UiModel()
        vm.updateQuery("x")
        vm.openEpisode("a", "1", besideHome = true)
        assertTrue(vm.back())
        assertTrue(vm.searching)
        assertTrue(vm.back())
        assertFalse(vm.searching)
        assertFalse(vm.canGoBack)
    }

    // ---- fold <-> unfold ----

    @Test fun foldingKeepsYourPlace() {
        val vm = unfolded()
        vm.openShow("b")
        vm.split = false
        assertEquals(Show("b"), vm.top)
        assertTrue(vm.back())
        assertEquals(Home, vm.top)
        // The show last opened is still the one beside Home.
        vm.split = true
        assertEquals(SplitPanes(Home, Show("b")), vm.draw(playing = "c"))

        vm.openEpisode("b", "1")
        vm.split = false
        assertEquals(EpisodeDetail("b", "1"), vm.top)
        vm.split = true
        assertEquals(SplitPanes(Show("b"), EpisodeDetail("b", "1")), vm.draw())
        vm.split = false
        assertTrue(vm.back())
        assertEquals(Show("b"), vm.top)
        assertTrue(vm.back())
        assertEquals(Home, vm.top)
    }

    // ---- selecting ----

    @Test fun selectionFollowsItsShowAcrossHalvesAndFolds() {
        val vm = unfolded()
        assertEquals(Show("a"), vm.draw().right)
        // In the show Home picked by itself: it's opened for real, so folding still shows the selection.
        vm.toggleSelect("a", "1")
        assertEquals(listOf(Home, Show("a")), vm.stack.toList())
        assertTrue(vm.selectionShown)
        vm.split = false
        assertTrue(vm.selectionShown)
        vm.split = true
        assertTrue(vm.back())
        assertFalse(vm.selecting)

        // On the left, beside an episode; then folded onto the episode and back.
        vm.openEpisode("a", "1")
        vm.toggleSelect("a", "2")
        assertEquals(listOf(Home, Show("a"), EpisodeDetail("a", "1")), vm.stack.toList())
        assertTrue(vm.selectionShown)
        vm.split = false
        assertFalse(vm.selectionShown)
        assertTrue(vm.back())
        assertEquals(Show("a"), vm.top)
        assertEquals(setOf("2"), vm.selected)
        assertTrue(vm.selectionShown)
        assertTrue(vm.back())
        assertFalse(vm.selecting)
        assertEquals(Show("a"), vm.top)
    }

    // ---- archive / unsubscribe ----

    @Test fun removedShowsLeaveTheStackWhereverTheyAre() {
        val vm = unfolded()
        vm.openEpisode("b", "1")
        vm.draw()
        vm.onFeedRemoved("b") // underneath its episode
        assertEquals(listOf<Screen>(Home), vm.stack.toList())
        assertEquals(SplitPanes(Home, Show("a")), vm.draw(feeds = listOf("a", "c")))

        vm.openShow("c")
        vm.onFeedRemoved("a") // some other show
        assertEquals(listOf(Home, Show("c")), vm.stack.toList())
        vm.toggleSelect("c", "1")
        vm.onFeedRemoved("c")
        assertFalse(vm.selecting)
        assertEquals(SplitPanes(Home, null), vm.draw(feeds = emptyList(), predicted = emptyList()))

        val folded = UiModel()
        folded.openShow("a")
        folded.onFeedRemoved("a")
        assertEquals(Home, folded.top)
    }

    // ---- player deck geometry ----

    private val half = DeckMetrics.of(336.25f)

    @Test fun deckIsUnchangedFromPhoneWidthUp() {
        val phone = DeckMetrics.of(360f)
        assertEquals(64f, phone.playWidth, 0f)
        assertEquals(8f, phone.gap, 0f)
        assertEquals(92f, phone.flank, 0.01f)
        assertFalse(phone.tight)
        assertFalse(phone.sleepStacked("15m", canDismiss = false, fontScale = 1f))
        assertTrue(phone.sleepStacked("15m", canDismiss = true, fontScale = 1f))
        assertEquals(48f, phone.dismissWidth, 0f)
        val pixel = DeckMetrics.of(411f)
        assertEquals(12f, pixel.gap, 0f)
        assertEquals(113.5f, pixel.flank, 0.01f)
    }

    @Test fun deckFitsHalfAFold() {
        // Narrowest half (664 dp window) and the Fold's own.
        for (w in listOf(331.5f, 336.25f)) {
            val m = DeckMetrics.of(w)
            assertTrue(m.tight)
            // Play is dead centre and everything adds up to the pane.
            assertEquals(w, m.flank * 2 + m.playWidth + m.gap * 2 + DeckMetrics.TOUCH * 2, 0.01f)
            // Playing: "15m" sits beside its moon at default and slightly large text; an hour and more stacks.
            assertFalse(m.sleepStacked("15m", canDismiss = false, fontScale = 1f))
            assertFalse(m.sleepStacked("15m", canDismiss = false, fontScale = 1.15f))
            assertTrue(m.sleepStacked("1h 5m", canDismiss = false, fontScale = 1f))
            // Paused with a timer: two equal targets, at least 43 dp wide (and 56 tall), never past the edge.
            assertTrue(m.sleepStacked("15m", canDismiss = true, fontScale = 1f))
            assertTrue(m.dismissWidth >= 43f)
            assertTrue(m.dismissWidth * 2 <= m.flank)
            // "1.75×": 20 dp of padding and ~36 dp of text.
            assertTrue(DeckMetrics.EDGE + 56f <= m.flank)
        }
        assertEquals(56f, half.playWidth, 0f)
        assertEquals(90.125f, half.flank, 0.01f)
    }

    @Test fun adPillKeepsItsIconUntilTextIsHuge() {
        // The same "↺ Ad" on every width, so nothing is reworded when the Fold opens.
        for (w in listOf(331.5f, 336.25f, 360f, 411f, 673.5f)) {
            for (scale in listOf(1f, 1.15f, 1.3f, 1.5f)) assertTrue("$w @ $scale", DeckMetrics.of(w).adIconFits(scale))
        }
        assertFalse(half.adIconFits(2f))
        assertTrue(DeckMetrics.of(411f).adIconFits(2f))
    }

    @Test fun tilesOnHalfAFoldMatchTheCoverScreen() {
        val w = 336.25f
        assertEquals(3, Fmt.tileColumns(w))
        assertEquals(10f, Fmt.tileGap(w), 0f)
        assertEquals(12f, Fmt.tileGap(360f), 0f)
        val tile = (w - 24f - Fmt.tileGap(w) * 2) / 3
        assertTrue("$tile", tile in 97f..98f)
    }

    // ---- snackbar anchoring ----

    private fun snackBottom(dock: Int = 0, tappable: Int = 0, ime: Int = 0) =
        SnackbarSpot.bottom(dock, tappable, ime, edge = 39, gap = 20) // Pixel 11 Pro Fold @ 390 dpi: 16 dp = 39 px, 8 dp = 20 px

    @Test fun snackbarClearsOnlyWhatIsThere() {
        // Gesture nav, folded or unfolded, no dock: crisp 16 dp above bottom edge (never double-padded with taskbar/gesture inset).
        assertEquals(39, snackBottom())
        // 3-button nav or persistent taskbar, no dock: 16 dp above the tappable bar.
        assertEquals(182 + 39, snackBottom(tappable = 182))
        // Player deck visible: 8 dp above the deck hairline (deck already owns its navigation bar inset).
        assertEquals(395 + 20, snackBottom(dock = 395))
        assertEquals(489 + 20, snackBottom(dock = 489, tappable = 182))
        // Keyboard open (window already imePadded): 8 dp above keyboard.
        assertEquals(20, snackBottom(ime = 800))
        assertEquals(20, snackBottom(tappable = 182, ime = 800))
    }

    @Test fun snackbarNeverDropsWhileKeyboardOpens() {
        val fromScreenBottom = (0..800).map { it + snackBottom(tappable = 182, ime = it) }
        assertEquals(fromScreenBottom.sorted(), fromScreenBottom)
        val gestureFromScreenBottom = (0..800).map { it + snackBottom(tappable = 0, ime = it) }
        assertEquals(gestureFromScreenBottom.sorted(), gestureFromScreenBottom)
    }

    @Test fun snackbarKeepsGuttersAndMaxWidth() {
        assertEquals(1080 - 58, SnackbarSpot.maxWidth(pane = 1080, gutter = 29, cap = 1463))
        assertEquals(1463, SnackbarSpot.maxWidth(pane = 2400, gutter = 29, cap = 1463))
        assertEquals(0, SnackbarSpot.maxWidth(pane = 20, gutter = 29, cap = 1463))
    }

    @Test fun recentTabPicksAndHoldsRecentEpisodeAndForYouKeepsPlayingEpisode() {
        val recentPicks = listOf(EpisodeDetail("a", "r1"), EpisodeDetail("b", "r2"))
        assertEquals(
            SplitPanes(Home, recentPicks[0]),
            Split.resolve(listOf(Home), HomeTab.RECENT, feeds, picks, playing = null, recent = recentPicks),
        )
        // Empty Recent falls back to the show
        assertEquals(
            SplitPanes(Home, Show("a")),
            Split.resolve(listOf(Home), HomeTab.RECENT, feeds, picks, playing = null, recent = emptyList()),
        )

        // Unfolded: tapping Play on a For You episode removes it from unstarted `predicted`,
        // yet the right pane MUST stay on that playing episode instead of jumping away!
        val vm = unfolded()
        vm.selectTab(HomeTab.FOR_YOU)
        val first = vm.panes(feeds, picks, playing = null, recent = recentPicks, playingEpisode = null)
        vm.hold(first.right, null)
        assertEquals(picks[0], first.right)
        // picks[0] just started playing and left unstarted `picks`
        val afterPlay = vm.panes(feeds, picks.drop(1), playing = picks[0].feedId, recent = recentPicks, playingEpisode = picks[0])
        assertEquals(picks[0], afterPlay.right)

        // Recent tab keeps its own held episode independent of For You, and Back returns to Feeds
        vm.selectTab(HomeTab.RECENT)
        val rec = vm.panes(feeds, picks, playing = null, recent = recentPicks, playingEpisode = null)
        vm.hold(rec.right, null)
        assertEquals(recentPicks[0], rec.right)
        vm.openEpisode("b", "r2", besideHome = true)
        vm.hold(EpisodeDetail("b", "r2"), null)
        assertTrue(vm.back())
        assertEquals(HomeTab.FEEDS, vm.tab)
        vm.selectTab(HomeTab.RECENT)
        assertEquals(
            EpisodeDetail("b", "r2"),
            vm.panes(feeds, picks, playing = null, recent = recentPicks, playingEpisode = null).right,
        )
    }
}
