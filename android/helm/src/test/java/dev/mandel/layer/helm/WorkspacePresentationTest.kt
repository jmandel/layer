package dev.mandel.layer.helm

import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.unit.IntRect
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class WorkspacePresentationTest {
    private val crease = Posture(352, 0, 352, 800, horizontal = false, halfOpen = false, separating = false, occluding = false)

    private fun layout(
        width: Float = 673f, height: Float = 800f, homeOnLeft: Boolean = false,
        fraction: Float? = null, fold: Posture? = null, density: Float = 1f, inset: Float = 0f,
    ) = resolvePaneLayout(width, height, 664f, homeOnLeft, fraction, fold, density, inset)

    @Test fun breakpointsUseTheWindowBeforeImeOrStatusBarInsets() {
        assertFalse(layout(360f).split)
        assertFalse(layout(663f).split)
        assertFalse(layout(height = 479f).split)
        assertTrue(layout(664f, 480f, inset = 32f).split)
        val wide = layout()
        assertEquals(PaneRect(0f, 0f, 336f, 800f), wide.primary)
        assertEquals(PaneRect(336f, 0f, 1f, 800f), wide.divider)
        assertEquals(PaneRect(337f, 0f, 336f, 800f), wide.secondary)
    }

    @Test fun homeAndDetailResizeOnOppositeSides() {
        val small = layout(801f, homeOnLeft = true, fraction = .35f)
        assertEquals(280f, small.secondary!!.width, .001f)
        assertEquals(520f, small.primary.width, .001f)
        val home = layout(homeOnLeft = true)
        assertEquals(PaneRect(0f, 0f, 336f, 800f), home.secondary)
        assertEquals(337f, home.primary.x, .001f)
        val detail = layout(width = 801f, fraction = .65f)
        assertEquals(0f, detail.primary.x, .001f)
        assertEquals(280f, detail.primary.width, .001f)
        assertEquals(520f, detail.secondary!!.width, .001f)
        assertEquals(281f, detail.secondary.x, .001f)
        assertEquals(336f, layout(fraction = .5f).primary.width, .001f)
    }

    @Test fun draggingPastEitherEdgeKeepsBothPanesReadable() {
        assertEquals(240f, layout(fraction = 2f).primary.width, .001f)
        assertEquals(240f, layout(fraction = -1f).secondary!!.width, .001f)
        assertEquals(.65f, detailFraction(1f, 800f), .001f)
        assertEquals(.35f, detailFraction(0f, 800f), .001f)
        assertEquals(.58f, detailFraction(.58f, 800f), .001f)
    }

    @Test fun flatOffsetCreaseIsASnapTargetAndStaleBoundsAreIgnored() {
        val flat = layout(width = 720f, fold = crease)
        assertFalse(flat.fixed)
        assertEquals(352f, flat.divider!!.x + .5f, .001f)
        assertEquals(351.5f, layout(720f, homeOnLeft = true, fold = crease).divider!!.x, .001f)
        for (invalid in listOf(crease.copy(bottom = 500), crease.copy(left = 800, right = 800),
            crease.copy(left = 370, right = 340), crease.copy(left = 100, right = 100))) {
            assertEquals(layout(), layout(fold = invalid))
        }
    }

    @Test fun separatingHingeOverridesPreferencesAndBothPanesAvoidOcclusion() {
        val hinge = crease.copy(left = 320, right = 340, separating = true, occluding = true)
        val home = layout(homeOnLeft = true, fraction = .35f, fold = hinge)
        assertTrue(home.fixed)
        assertEquals(320f, home.secondary!!.width, 0f)
        assertEquals(340f, home.primary.x, 0f)
        val fixed = layout(fraction = 0f, fold = hinge)
        assertTrue(fixed.fixed)
        assertEquals(320f, fixed.primary.width, 0f)
        assertEquals(340f, fixed.secondary!!.x, 0f)
        assertEquals(20f, fixed.divider!!.width, 0f)
        val narrow = layout(fold = hinge.copy(left = 250, right = 270))
        assertFalse(narrow.split)
        assertEquals(PaneRect(270f, 0f, 403f, 800f), narrow.primary)
    }

    @Test fun tabletopUsesWindowPixelsAndLeavesTheConversationBelowTheHinge() {
        val fold = Posture(0, 600, 1200, 624, horizontal = true, halfOpen = true, separating = true, occluding = true)
        for (homeOnLeft in listOf(true, false)) {
            val table = layout(600f, 660f, homeOnLeft, .35f, fold, density = 2f, inset = 24f)
            assertTrue(table.tabletop && table.fixed)
            assertTrue(table.raiseEditor(300f, primaryFocused = true))
            assertFalse(table.raiseEditor(300f, primaryFocused = false))
            assertFalse(table.raiseEditor(100f, primaryFocused = true))
            assertEquals(PaneRect(0f, 0f, 600f, 276f), table.secondary)
            assertEquals(PaneRect(0f, 276f, 600f, 12f), table.divider)
            assertEquals(PaneRect(0f, 288f, 600f, 348f), table.primary)
        }
        assertFalse(layout(600f, fold = fold.copy(right = 400)).split)
    }

    @Test fun primaryScreenEdgesTrackOnlyOuterWindowEdges() {
        assertEquals(true to true, layout(360f).primary.screenEdges(360f))
        assertEquals(false to true, layout(673f, homeOnLeft = true, fraction = .35f).primary.screenEdges(673f))
        assertEquals(true to false, layout(673f, homeOnLeft = false, fraction = .5f).primary.screenEdges(673f))
        assertEquals(true to true, layout(673f, homeOnLeft = true, fraction = 0f).primary.screenEdges(673f))
        assertEquals(true to false, layout(673f, homeOnLeft = false, fraction = 0f).primary.screenEdges(673f))
        val tabletop = Posture(0, 600, 1200, 624, horizontal = true, halfOpen = true, separating = true, occluding = true)
        assertEquals(true to true, layout(600f, 660f, fold = tabletop, density = 2f, inset = 24f).primary.screenEdges(600f))
        val rightHinge = crease.copy(left = 250, right = 270, separating = true, occluding = true)
        assertEquals(false to true, layout(673f, fold = rightHinge).primary.screenEdges(673f))
        val leftHinge = crease.copy(left = 403, right = 423, separating = true, occluding = true)
        assertEquals(true to false, layout(673f, fold = leftHinge).primary.screenEdges(673f))
        assertEquals(false to false, layout(0f).primary.screenEdges(0f))
    }

    @Test fun homeDividerCanSlideAllTheWayLeftToGiveActiveFullWidth() {
        val collapsed = layout(801f, homeOnLeft = true, fraction = 0f)
        assertFalse(collapsed.split)
        assertNull(collapsed.secondary)
        assertEquals(PaneRect(0f, 0f, 801f, 800f), collapsed.primary)
        assertEquals(PaneRect(0f, 0f, 0f, 800f), collapsed.divider)
        val sliding = layout(801f, homeOnLeft = true, fraction = HOME_RAIL).dragged(80f)
        assertEquals("Only under the finger", 720f, sliding.primary.width, .001f)
        assertEquals(0f, snapHomeFraction(.10f, 800f), .001f)
        assertEquals(.35f, snapHomeFraction(.25f, 800f), .001f)
        assertEquals(.50f, snapHomeFraction(.50f, 800f), .001f)
        // A detail is closed rather than kept at nothing, so no fraction hides it.
        assertEquals(280f, layout(801f, homeOnLeft = false, fraction = 0f).secondary!!.width, .001f)
    }

    @Test fun aHomeWidthKeptFromAWiderDisplayIsStillReadable() {
        val rail = HomeRail().settled(.35f)
        fun home(width: Float) = layout(width, homeOnLeft = true, fraction = rail.beside(true))
        assertEquals(350f, home(1001f).secondary!!.width, .001f)
        val narrow = home(664f)
        assertEquals(240f, narrow.secondary!!.width, .001f)
        assertEquals(423f, narrow.primary.width, .001f)
        assertEquals("Unfolded again, it's as it was", 350f, home(1001f).secondary!!.width, .001f)
        assertEquals("However little is asked for", 280f, layout(801f, homeOnLeft = true, fraction = .1f).secondary!!.width, .001f)
        assertFalse("Only nothing hides it", layout(664f, homeOnLeft = true, fraction = 0f).split)
    }

    @Test fun besideAnOpenDestinationHomeIsTheNarrowOne() {
        fun home(rail: HomeRail, active: Boolean = true) = layout(801f, homeOnLeft = true, fraction = rail.beside(active))
        val rail = home(HomeRail())
        assertEquals(.38f * 800f, rail.secondary!!.width, .001f)
        assertEquals(.62f * 800f, rail.primary.width, .001f)
        val deck = home(HomeRail(.45f, .45f), active = false)
        assertEquals("Beside the Deck it's half", 400f, deck.secondary!!.width, .001f)
        val detail = layout(801f)
        assertEquals("So is a detail beside a chat", detail.primary.width, detail.secondary!!.width, .001f)
        val hinge = crease.copy(left = 320, right = 340, separating = true, occluding = true)
        assertEquals("A hinge stays where it is", 320f, layout(homeOnLeft = true, fraction = HomeRail().beside(true), fold = hinge).secondary!!.width, 0f)
    }

    @Test fun homeComesBackAsWideAsItWas() {
        val hidden = HomeRail(.45f, .45f).toggled()
        assertEquals(0f, hidden.beside(true))
        assertEquals(HomeRail(.45f, .45f), hidden.toggled())
        assertEquals("The default comes back as the default", HOME_RAIL, HomeRail().toggled().toggled().beside(true)!!, 0f)
        val dragged = HomeRail(.45f, .45f).settled(0f)
        assertEquals(0f, dragged.beside(true))
        assertEquals(.45f, dragged.toggled().beside(true)!!, 0f)
        assertEquals(.5f, HomeRail().settled(.5f).toggled().toggled().beside(true)!!, 0f)
    }

    @Test fun theToggleTellsOfOtherChatsOnly() {
        val heads = listOf(Head("a", "A", "", 0), Head("b", "B", "", 0))
        assertFalse(othersNeedOwner(heads, emptyMap(), "a"))
        assertFalse(othersNeedOwner(heads, mapOf("a" to ChatLiveState(failed = true)), "a"))
        assertTrue(othersNeedOwner(heads, mapOf("b" to ChatLiveState(failed = true)), "a"))
        assertTrue(othersNeedOwner(heads, mapOf("b" to ChatLiveState(hasQuestion = true, needsAttention = true)), "a"))
        assertFalse(othersNeedOwner(heads, mapOf("b" to ChatLiveState(running = true)), "a"))
    }

    // ---- the strip ----

    private val rest: Nav = Nav().open(ActiveDest.Chat("a"))
    private val open: Nav = rest.showDetail(ChatDetail.Board)

    private fun stripFor(width: Float = 673f, rail: Float? = HOME_RAIL, detail: Float? = null, fold: Posture? = null) =
        stripBetween(layout(width, homeOnLeft = true, fraction = rail, fold = fold), layout(width, fraction = detail, fold = fold))

    @Test fun theStripEndsExactlyOnBothLayouts() {
        for (density in listOf(1f, 2.625f, 3f)) for ((rail, detail) in listOf(.38f to null, .45f to .62f, .5f to .4f)) {
            val before = layout(homeOnLeft = true, fraction = rail)
            val after = layout(fraction = detail)
            val strip = requireNotNull(stripBetween(before, after))
            val closed = before.arrange(rest.project(true), density)
            val opened = after.arrange(open.project(true), density)
            for (pane in listOf(Pane.Home, Pane.Active)) assertEquals(closed.panes[pane], strip.at(0f, density).panes[pane])
            for (pane in listOf(Pane.Active, Pane.Detail)) assertEquals(opened.panes[pane], strip.at(1f, density).panes[pane])
            assertTrue(closed.lines.single() in strip.at(0f, density).lines)
            assertTrue(opened.lines.single() in strip.at(1f, density).lines)
            assertTrue(strip.at(0f, density).panes.getValue(Pane.Detail).left >= (673 * density).roundToInt())
            assertTrue(strip.at(1f, density).panes.getValue(Pane.Home).right <= 0)
        }
    }

    @Test fun theStripFollowsItsEquationsAndNeverOpensASeam() {
        val density = 2.625f
        val strip = requireNotNull(stripFor(detail = .6f))
        val h = .38f * 672f
        val d = .6f * 672f
        val ends = strip.at(0f, density)
        for (step in 0..1000) {
            val p = step / 1000f
            val now = strip.at(p, density)
            val (home, active, detail) = listOf(Pane.Home, Pane.Active, Pane.Detail).map(now.panes::getValue)
            assertEquals((1 - p) * (h + 1) * density, active.left.toFloat(), 1f)
            assertEquals((673f - p * (d + 1)) * density, active.right.toFloat(), 1f)
            assertEquals(-p * (h + 1) * density, home.left.toFloat(), 1f)
            assertEquals(listOf(IntRect(home.right, 0, active.left, 2100), IntRect(active.right, 0, detail.left, 2100)), now.lines)
            // Home and the detail are only moved. Were they a pixel wider for a frame, they'd be laid out again.
            assertEquals(ends.panes.getValue(Pane.Home).size, home.size)
            assertEquals(ends.panes.getValue(Pane.Detail).size, detail.size)
        }
        assertEquals(strip.at(0f, density), strip.at(-.2f, density))
        assertEquals(strip.at(1f, density), strip.at(1.2f, density))
    }

    @Test fun onlyAContinuousSplitWithHomeInViewHasAStrip() {
        assertNotNull(stripFor())
        assertNotNull("A flat crease off center", stripFor(720f, fold = crease))
        assertNull("Folded", stripFor(360f))
        assertNull("Home is hidden", stripFor(rail = 0f))
        assertNull("Hinge", stripFor(fold = crease.copy(left = 330, right = 340, separating = true, occluding = true)))
        assertNull("Half open", stripFor(fold = crease.copy(left = 336, right = 336, halfOpen = true)))
        val tabletop = Posture(0, 400, 673, 400, horizontal = true, halfOpen = true, separating = true, occluding = false)
        assertNull("Tabletop", stripFor(fold = tabletop))
    }

    @Test fun onlyADetailComingOrGoingBesideTheSameEntitySlides() {
        assertTrue(rest.slidesTo(open) && open.slidesTo(rest))
        assertTrue(rest.slidesTo(rest.showDetail(ChatDetail.Worker("w"))))
        assertFalse("Drilling", open.slidesTo(rest.showDetail(ChatDetail.Worker("w"))))
        assertFalse("Another chat", rest.slidesTo(Nav().open(ActiveDest.Chat("b", ChatDetail.Board))))
        assertFalse(rest.slidesTo(rest.selectHome(HomeTab.SKILLS)))
        assertFalse(Nav().slidesTo(open) || open.slidesTo(Nav()))
    }

    @Test fun theActivePaneIsComposedOnceAndWhatLeavesKeepsItsOwner() {
        val wide = layout()
        val beside = layout(homeOnLeft = true, fraction = HOME_RAIL)
        val closing = paneSlots(rest, beside, other = open, otherLayout = wide)
        assertEquals(listOf(Pane.Home, Pane.Active, Pane.Detail), closing.map { it.pane })
        assertEquals(listOf(true, true, false), closing.map { it.live })
        assertEquals(ChatDetail.Board, closing.last().nav.open?.active?.detail)
        assertEquals(wide.secondary, closing.last().rect)
        val opening = paneSlots(open, wide, other = rest, otherLayout = beside)
        assertEquals(listOf(Pane.Home, Pane.Active, Pane.Detail), opening.map { it.pane })
        assertEquals(listOf(false, true, true), opening.map { it.live })
        assertEquals(listOf(Pane.Active, Pane.Detail), paneSlots(open, wide).map { it.pane })
        assertEquals(listOf(Pane.Detail), paneSlots(open, layout(360f)).map { it.pane })
    }

    // ---- moving along it ----

    private class Frames : MonotonicFrameClock {
        var now = 0L
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            yield()
            now += 16_000_000
            return onFrame(now)
        }
    }

    private fun moving(context: CoroutineContext = Frames(), test: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runBlocking(context, test)

    @Test fun whatLeavesStaysUntilItIsOutOfSight() = moving {
        val motion = PaneMotion(rest)
        assertNull(motion.leaving(rest))
        assertEquals("From the first frame", rest, motion.leaving(open))
        val job = launch { motion.follow(open, motion.leaving(open)) }
        repeat(6) { yield() }
        assertTrue(motion.progress.value > 0f && motion.progress.value < 1f)
        assertEquals(rest, motion.leaving(open))
        job.join()
        assertEquals(1f, motion.progress.value, 0f)
        assertNull(motion.leaving(open))
    }

    @Test fun closingHalfwayTurnsBackFromWhereItWas() = moving {
        val motion = PaneMotion(rest)
        val opening = launch { motion.follow(open, motion.leaving(open)) }
        repeat(12) { yield() }
        val caught = motion.progress.value
        assertTrue(caught > 0f && caught < 1f)
        opening.cancel()
        assertEquals("The detail leaves now", open, motion.leaving(rest))
        val closing = launch { motion.follow(rest, motion.leaving(rest)) }
        repeat(3) { yield() }
        assertTrue(motion.progress.value > 0f && motion.progress.value <= caught)
        // Another detail opens before the first is gone. Home leaves, and there's still one detail.
        closing.cancel()
        val worker = rest.showDetail(ChatDetail.Worker("w"))
        assertEquals(rest, motion.leaving(worker))
        motion.follow(worker, rest)
        assertEquals(1f, motion.progress.value, 0f)
        assertNull(motion.leaving(worker))
    }

    @Test fun goingElsewhereOrFoldingEndsTheSlideAtOnce() = moving {
        val motion = PaneMotion(rest)
        val job = launch { motion.follow(open, rest) }
        repeat(6) { yield() }
        job.cancel()
        assertNull(motion.leaving(Nav().open(ActiveDest.Settings)))
        // The layout has no strip any more, so nothing is said to leave.
        motion.follow(open, null)
        assertEquals(1f, motion.progress.value, 0f)
        assertNull(motion.leaving(open))
    }

    @Test fun aCancelledBackSwipeGoesHomeAgainAndACommittedOneCarriesOn() = moving {
        val motion = PaneMotion(open)
        motion.peeking = true
        motion.peek(.4f)
        assertEquals(.6f, motion.progress.value, .001f)
        assertNull("Nothing has been closed", motion.leaving(open))
        motion.restore()
        assertEquals(1f, motion.progress.value, 0f)
        assertFalse(motion.peeking)
        motion.peek(.4f)
        assertEquals("No longer its swipe", 1f, motion.progress.value, 0f)

        motion.peeking = true
        motion.peek(.4f)
        val job = launch { motion.follow(rest, motion.leaving(rest)) }
        repeat(3) { yield() }
        assertTrue(motion.progress.value in .3f.. .6f)
        job.join()
        assertEquals(0f, motion.progress.value, 0f)
        assertFalse(motion.peeking)
    }

    @Test fun reducedMotionSlidesInOneFrame() {
        val frames = Frames()
        moving(frames + object : MotionDurationScale { override val scaleFactor = 0f }) {
            val motion = PaneMotion(rest)
            motion.follow(open, rest)
            assertEquals(1f, motion.progress.value, 0f)
            assertNull(motion.leaving(open))
        }
        assertTrue(frames.now <= 32_000_000L)
    }

    @Test fun backClosesADetailOnlyFromItsRoot() {
        assertTrue(open.backClosesDetail)
        assertFalse(rest.showDetail(ChatDetail.Worker("w")).backClosesDetail)
        assertFalse(rest.backClosesDetail || Nav().backClosesDetail)
        assertEquals(rest, open.back())
        assertEquals(open, rest.showDetail(ChatDetail.Worker("w")).back())
        // Entered at the board, Back leaves the chat, so there's no strip to slide.
        val board = ActiveDest.Chat("a", ChatDetail.Board)
        assertFalse(Nav().open(board).backClosesDetail)
        assertTrue(Nav().deepLink(board).backClosesDetail)
    }

    // ---- the divider ----

    @Test fun homeKeepsItsReadableWidthWhileItIsPushedOut() {
        val wide = layout(801f, homeOnLeft = true, fraction = HOME_RAIL)
        val pushed = wide.dragged(80f)
        assertEquals(280f, pushed.secondary!!.width, .001f)
        assertEquals("80 dp of it still show", 80f, pushed.secondary.x + pushed.secondary.width, .001f)
        assertEquals(720f, pushed.primary.width, .001f)
        assertEquals(81f, pushed.primary.x, .001f)
        val out = wide.dragged(0f)
        assertEquals(0f, out.secondary!!.x + out.secondary.width, .001f)
        assertEquals(PaneRect(0f, 0f, 801f, 800f), out.primary)
        assertEquals(400f, wide.dragged(400f).secondary!!.width, .001f)
        val detail = layout(801f).dragged(300f)
        assertEquals(500f, detail.primary.width, .001f)
        assertEquals(501f, detail.secondary!!.x, .001f)
        assertEquals(300f, detail.secondary.width, .001f)
    }

    @Test fun aDetailKeepsItsReadableWidthWhileItIsPushedOut() {
        val wide = layout(801f)
        val pushed = wide.dragged(80f)
        assertEquals("80 dp of it still show", PaneRect(721f, 0f, 280f, 800f), pushed.secondary)
        assertEquals(PaneRect(0f, 0f, 720f, 800f), pushed.primary)
        val out = wide.dragged(0f)
        assertEquals("Without Home, the active pane has it all", PaneRect(0f, 0f, 801f, 800f), out.primary)
        assertEquals(PaneRect(801f, 0f, 280f, 800f), out.secondary)
    }

    @Test fun homeComesInAsTheDetailIsPushedOut() = moving {
        val rest = layout(801f, homeOnLeft = true, fraction = HOME_RAIL)
        val wide = layout(801f, fraction = .6f)
        val strip = requireNotNull(stripBetween(rest, layout(801f, fraction = 0f)))
        val drag = DividerDrag(home = false, room = 800f, density = 1f, crease = null) {}
        fun now() = drag.arrange(wide, open.project(true), 1f, strip)
        drag.grab(480f)
        drag.move(190f)
        assertFalse(drag.under)
        assertEquals("Only resized so far", setOf(Pane.Active, Pane.Detail), now().panes.keys)
        assertEquals(290, now().panes.getValue(Pane.Detail).width)
        for (lane in 279 downTo 1) {
            drag.move(drag.lane - lane)
            assertTrue(drag.under)
            val panes = now().panes
            assertEquals(280, panes.getValue(Pane.Detail).width)
            assertEquals("It stays under the finger", 801f - lane, panes.getValue(Pane.Detail).left.toFloat(), 1.5f)
            assertEquals("Home is only moved", 304, panes.getValue(Pane.Home).width)
            assertEquals("The detail's line is the one held", panes.getValue(Pane.Detail).left, now().handle(false)!!.right)
        }
        drag.move(1f)
        val closed = rest.arrange(this@WorkspacePresentationTest.rest.project(true), 1f)
        for (pane in listOf(Pane.Home, Pane.Active)) assertEquals("Closing it moves nothing more", closed.panes[pane], now().panes[pane])
        drag.cancel()
    }

    @Test fun aDividerSettlesByWhereItIsAndHowItIsThrown() {
        fun settle(lane: Float, velocity: Float = 0f, crease: Float? = null) = settleDivider(lane, velocity, 800f, crease)
        assertEquals(.35f, settle(200f), .001f)
        assertEquals(0f, settle(120f), 0f)
        assertEquals("55% of the minimum, 154 dp", 0f, settle(153f), 0f)
        assertEquals(.35f, settle(155f), .001f)
        assertEquals("Thrown shut", 0f, settle(270f, -900f), 0f)
        assertEquals("Thrown open", .35f, settle(60f, 900f), .001f)
        assertEquals("Too wide to throw shut", .5f, settle(400f, -3000f), .001f)
        assertEquals(.44f, settle(343f, crease = 352f), .001f)
        assertEquals(.4125f, settle(330f, crease = 352f), .001f)
        assertEquals(.44f, settle(362f, crease = 352f), .001f)
        assertEquals("No crease where a pane couldn't be read", .3875f, settle(310f, crease = 270f), .001f)
    }

    @Test fun theCreaseIsKnownForEitherLaneOnlyWhenFlat() {
        assertEquals(351.5f, layout(720f, homeOnLeft = true, fraction = .4f, fold = crease).crease!!, .001f)
        assertEquals(367.5f, layout(720f, fraction = .4f, fold = crease).crease!!, .001f)
        assertNull(layout().crease)
        assertNull(layout(720f, fold = crease.copy(separating = true)).crease)
    }

    @Test fun nothingIsKeptUntilTheDividerSettles() = moving {
        val kept = mutableListOf<Float?>()
        val drag = DividerDrag(home = true, room = 800f, density = 2f, crease = null) { kept += it }
        drag.grab(304f)
        assertFalse(drag.move(-100f))
        assertEquals(254f, drag.lane, .001f)
        assertTrue("Letting go would hide it now", drag.move(-300f))
        assertFalse(drag.move(-20f))
        assertTrue("And now not", drag.move(200f))
        drag.move(-200f)
        assertTrue(kept.isEmpty())
        drag.release(this, 0f)
        repeat(4) { yield() }
        assertTrue(kept.isEmpty() && drag.active && !drag.held)
        while (drag.active) yield()
        assertEquals(listOf<Float?>(0f), kept)
    }

    @Test fun aCancelledDragKeepsNothingAndALetGoOneIsNotLost() = moving {
        val kept = mutableListOf<Float?>()
        val drag = DividerDrag(home = false, room = 800f, density = 1f, crease = null) { kept += it }
        drag.grab(400f)
        drag.move(-600f)
        assertEquals("Neither pane gets narrower than it reads", 520f, drag.lane, .001f)
        drag.move(100f)
        assertEquals("The finger has to come back first", 520f, drag.lane, .001f)
        drag.cancel()
        drag.finish()
        assertTrue(kept.isEmpty() && !drag.active)
        drag.grab(400f)
        drag.move(-50f)
        drag.release(this, 0f)
        // The window changes shape before it has settled.
        drag.finish()
        assertEquals(.5625f, kept.single()!!, .001f)
        repeat(6) { yield() }
        assertEquals(1, kept.size)
    }

    /** A detail beside a chat, with a drag of it as [rememberDividerDrag] makes one. */
    private inner class Pushed {
        val navigation = OwnerNavigation(open) {}
        val kept = mutableListOf<Float?>()
        var asked = 0
        val drag = DividerDrag(
            home = false, room = 800f, density = 1f, crease = null,
            close = {
                asked++
                if (navigation.nav == open) navigation.dispatch(rest)
                navigation.nav == rest
            },
            asks = { navigation.dirty },
        ) { kept += it }
        fun pushTo(lane: Float) { drag.grab(400f); drag.move(400f - lane) }
        suspend fun settled() { while (drag.active) yield() }
    }

    @Test fun aDetailPushedOutIsClosedOnceItIsOutOfSight() = moving {
        val it = Pushed()
        it.drag.grab(400f)
        assertFalse(it.drag.move(200f))
        assertTrue("Letting go would close it now", it.drag.move(60f))
        assertTrue("And now not", it.drag.move(-60f))
        it.drag.move(100f)
        it.drag.release(this, 0f)
        repeat(4) { yield() }
        assertEquals("Still on its way", open, it.navigation.nav)
        it.settled()
        assertEquals(rest, it.navigation.nav)
        assertEquals(1, it.asked)
        assertTrue("Nothing is no width to keep", it.kept.isEmpty())
    }

    @Test fun aDetailIsThrownShutToTheRightAndOpenToTheLeft() = moving {
        val shut = Pushed()
        shut.pushTo(260f)
        shut.drag.release(this, 900f)
        shut.settled()
        assertEquals(rest, shut.navigation.nav)
        val back = Pushed()
        back.pushTo(60f)
        back.drag.release(this, -900f)
        back.settled()
        assertEquals(open, back.navigation.nav)
        assertEquals(listOf<Float?>(.35f), back.kept)
    }

    @Test fun aDetailLetGoEarlyComesBackToItsReadableWidth() = moving {
        val it = Pushed()
        it.pushTo(200f)
        it.drag.release(this, 0f)
        it.settled()
        assertEquals(open, it.navigation.nav)
        assertEquals(0, it.asked)
        assertEquals(listOf<Float?>(.35f), it.kept)
    }

    @Test fun anUnsavedEditIsBackInPlaceBehindTheQuestion() = moving {
        val it = Pushed()
        it.navigation.dirty = true
        it.pushTo(100f)
        it.drag.release(this, 0f)
        assertNotNull("Asked at once", it.navigation.pending)
        var lowest = it.drag.lane
        while (it.drag.active) { lowest = minOf(lowest, it.drag.lane); yield() }
        assertEquals("It never goes further out", 100f, lowest, .001f)
        assertEquals(280f, it.drag.lane, .001f)
        assertEquals(listOf<Float?>(.35f), it.kept)
        it.navigation.confirm(false)
        assertEquals(open, it.navigation.nav)
        it.pushTo(100f)
        it.drag.release(this, 0f)
        it.navigation.confirm(true)
        assertEquals(rest, it.navigation.nav)
        it.drag.cancel()
    }

    @Test fun anEditMadeAfterLettingGoIsAskedAboutToo() = moving {
        val it = Pushed()
        it.pushTo(100f)
        it.drag.release(this, 0f)
        repeat(3) { yield() }
        assertNull(it.navigation.pending)
        it.navigation.dirty = true
        it.settled()
        assertEquals(open, it.navigation.nav)
        assertNotNull(it.navigation.pending)
        assertEquals("And it's back", listOf<Float?>(.35f), it.kept)
    }

    @Test fun aChangeOfWindowEndsTheDragWithoutAsking() = moving {
        val clean = Pushed()
        clean.pushTo(100f)
        clean.drag.release(this, 0f)
        clean.drag.finish()
        clean.drag.finish()
        assertEquals("It was let go to be closed", rest, clean.navigation.nav)
        assertEquals(1, clean.asked)
        val dirty = Pushed()
        dirty.pushTo(100f)
        dirty.drag.release(this, 0f)
        dirty.navigation.dirty = true
        dirty.drag.finish()
        assertEquals(open, dirty.navigation.nav)
        assertNull(dirty.navigation.pending)
        val held = Pushed()
        held.pushTo(10f)
        held.drag.finish()
        assertEquals("Never let go", open, held.navigation.nav)
        assertTrue(clean.kept.isEmpty() && dirty.kept.isEmpty() && held.kept.isEmpty())
    }
}
