package dev.mandel.layer.design

import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

class ScrollAwayStateTest {
    private val state = ScrollAwayState().apply { resize(100) }

    private fun move(y: Float, available: Float = 0f, source: NestedScrollSource = NestedScrollSource.UserInput) {
        assertEquals(Offset.Zero, state.connection.onPostScroll(Offset(40f, y), Offset(0f, available), source))
    }

    @Test fun tracksOnlyConsumedVerticalDistanceAndClampsAtBothEnds() {
        move(-13.5f, -80f)
        assertEquals(-13.5f, state.offsetPx)
        move(-200f, source = NestedScrollSource.SideEffect)
        assertEquals(-100f, state.offsetPx)
        move(1f)
        assertEquals(-99f, state.offsetPx)
        move(300f)
        assertEquals(0f, state.offsetPx)
    }

    @Test fun shortListAndHorizontalScrollLeaveChromeAlone() {
        move(0f, -200f)
        move(0f)
        assertEquals(0f, state.offsetPx)
    }

    @Test fun pinningImmediatelyRevealsAndIgnoresScrollUntilReleased() {
        move(-100f)
        state.pinned = true
        assertEquals(0f, state.offsetPx)
        move(-60f)
        assertEquals(0f, state.target(false))
        assertEquals(0f, state.offsetPx)
        state.pinned = false
        move(-60f)
        assertEquals(-60f, state.offsetPx)
        state.show()
        assertEquals(0f, state.offsetPx)
    }

    @Test fun resizingPreservesTheFractionEvenWhenFullyHidden() {
        move(-30f)
        state.resize(200)
        assertEquals(-60f, state.offsetPx, 0.001f)
        move(-200f)
        state.resize(80)
        assertEquals(-80f, state.offsetPx)
    }

    @Test fun splitPanesScrollAndPinIndependently() {
        val detail = ScrollAwayState().apply { resize(64) }
        move(-90f)
        detail.connection.onPostScroll(Offset(0f, -50f), Offset.Zero, NestedScrollSource.UserInput)
        state.pinned = true
        assertEquals(0f, state.offsetPx)
        assertEquals(-50f, detail.offsetPx)
        detail.connection.onPostScroll(Offset(0f, 1f), Offset.Zero, NestedScrollSource.UserInput)
        assertEquals(-49f, detail.offsetPx)
    }

    @Test fun zeroHeightResetsAndCannotCollapse() {
        move(-70f)
        state.resize(0)
        move(-50f)
        assertEquals(0f, state.offsetPx, 0f)
        assertEquals(0f, state.target(false))
        state.resize(80)
        assertEquals(0f, state.offsetPx, 0f)
    }

    @Test fun goingAwayFinishesFromAThirdUnlessThatWouldExposeTopPadding() {
        move(-34f)
        assertEquals(0f, state.target(false))
        move(-2f)
        assertEquals(-100f, state.target(false))
        assertEquals(0f, state.target(true))
    }

    @Test fun comingBackFinishesFromAThird() {
        move(-100f)
        move(34f)
        assertEquals(-100f, state.target(false))
        move(2f)
        assertEquals(0f, state.target(false))
    }

    @Test fun withoutAClearDirectionHalfHeightDecides() {
        repeat(49) { move(-0.99f) }
        assertEquals(0f, state.target(false))
        repeat(2) { move(-0.99f) }
        assertEquals(-100f, state.target(false))
    }

    @Test fun aTinyReversalDoesNotChangeTheDirection() {
        move(-40f)
        move(0.9f)
        assertEquals(-100f, state.target(false))
        move(1f)
        assertEquals(0f, state.target(false))
    }

    @Test fun showingAndSettlingForgetTheDirection() {
        fun drift(steps: Int) = repeat(steps) { move(-0.99f) }
        move(-40f)
        state.show()
        drift(40)
        assertEquals(0f, state.target(false))
        state.show()
        move(-30f)
        runBlocking(Frames()) { state.settle(this, false) }
        assertEquals(0f, state.offsetPx)
        drift(40)
        assertEquals(0f, state.target(false))
    }

    private class Frames : MonotonicFrameClock {
        var now = 0L
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            yield()
            now += 16_000_000
            return onFrame(now)
        }
    }

    @Test fun settleRunsToEitherEnd() {
        move(-30f)
        runBlocking(Frames()) { state.settle(this, false) }
        assertEquals(0f, state.offsetPx)
        move(-60f)
        runBlocking(Frames()) { state.settle(this, false) }
        assertEquals(-100f, state.offsetPx)
    }

    @Test fun revealCancelsPendingClose() {
        move(-70f)
        runBlocking(Frames()) {
            state.settle(this, false)
            yield()
            state.show()
        }
        assertEquals(0f, state.offsetPx)
    }

    @Test fun reducedMotionFinishesOnFirstFrame() {
        val frames = Frames()
        val reduced = object : MotionDurationScale { override val scaleFactor = 0f }
        move(-80f)
        runBlocking(frames + reduced) { state.settle(this, false) }
        assertEquals(-100f, state.offsetPx)
        assertEquals(16_000_000L, frames.now)
    }
}
