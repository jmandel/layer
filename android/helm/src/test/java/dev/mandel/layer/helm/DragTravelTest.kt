package dev.mandel.layer.helm

import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DragTravelTest {
    private class Frames(val each: () -> Unit = {}) : MonotonicFrameClock {
        var now = 0L
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            yield()
            now += 16_000_000
            return onFrame(now).also { each() }
        }
    }

    @Test fun everyDeltaCountsAtOnce() {
        val travel = DragTravel()
        repeat(5) { travel.move(travel.at - 10f) }
        assertEquals(-50f, travel.at, 0f)
        assertEquals(-50f, travel.target, 0f)
    }

    @Test fun releaseVelocityCarriesOnBeforeItSettles() {
        val travel = DragTravel().apply { move(-100f) }
        var farthest = 0f
        runBlocking(Frames { farthest = minOf(farthest, travel.at) }) { travel.settle(this, -120f, velocity = -4_000f) }
        assertTrue(farthest < -130f)
        assertEquals(-120f, travel.at, 0f)
    }

    @Test fun aFlingStaysWithinItsBoundsAndEndsThere() {
        val travel = DragTravel().apply { move(-100f) }
        var ended = false
        runBlocking(Frames { assertTrue(travel.at <= 0f) }) {
            travel.settle(this, 0f, velocity = 6_000f, within = -400f..0f) { ended = true }
        }
        assertTrue(ended)
        assertEquals(0f, travel.at, 0f)
    }

    @Test fun aNewDragTakesOverWhereSettlingHadGotTo() {
        val travel = DragTravel().apply { move(-200f) }
        var ended = false
        runBlocking(Frames()) {
            travel.settle(this, 0f) { ended = true }
            assertEquals(0f, travel.target, 0f)
            repeat(6) { yield() }
            val caught = travel.at
            assertTrue(caught > -200f && caught < 0f)
            travel.stop()
            travel.move(caught - 5f)
            repeat(6) { yield() }
            assertEquals(caught - 5f, travel.at, 0f)
        }
        assertFalse(ended)
    }

    @Test fun reducedMotionArrivesOnTheFirstFrame() {
        val frames = Frames()
        val reduced = object : MotionDurationScale { override val scaleFactor = 0f }
        val travel = DragTravel().apply { move(-80f) }
        runBlocking(frames + reduced) { travel.settle(this, 0f, velocity = -500f) }
        assertEquals(0f, travel.at, 0f)
        assertEquals(16_000_000L, frames.now)
    }

    /** A flick open swings past the tray. Caught there, a small move must not archive. */
    @Test fun catchingARevealOnItsWayNeverArmsArchive() {
        val reveal = 116f
        val full = fullSwipeThresholdPx(rowWidthPx = 412f, revealPx = reveal)
        for (released in listOf(20f, 60f, 130f)) for (velocity in listOf(900f, 4_000f, 20_000f)) {
            val travel = DragTravel().apply { move(-released) }
            val limit = revealLimitPx(released, reveal, full)
            var farthest = 0f
            runBlocking(Frames { farthest = maxOf(farthest, -travel.at) }) {
                travel.settle(this, -reveal, -velocity, within = -limit..0f)
            }
            assertFalse("$released at $velocity", isFullSwipeArmed(farthest + 30f, armed = false, fullThresholdPx = full))
            assertEquals(-reveal, travel.at, 0f)
        }
        // A row held farther out than that isn't pulled back by the limit.
        assertEquals(180f, revealLimitPx(180f, reveal, full), 0f)
    }

    @Test fun anAbandonedCloseNeverReachesItsReplacement() {
        var closed = 0
        runBlocking(Frames()) {
            val old = DragTravel()
            old.settle(this, 400f) { closed++ }
            repeat(4) { yield() }
            old.stop()
            DragTravel(400f).settle(this, 0f)
        }
        assertEquals(0, closed)
    }

    @Test fun aPictureGrowsOnlyFromWhereItReallyIs() {
        val picture = Rect(400f, 200f, 600f, 600f)
        fun from(rect: Rect) = growthOrigin(rect, 1000, 800, ratio = .5f)
        assertEquals(picture, from(picture))
        assertNotNull("Rounded to pixels", from(Rect(400f, 200f, 601f, 600f)))
        for (bad in listOf(Rect.Zero, Rect(400f, 200f, 400f, 600f), Rect(400f, 200f, 600f, 200f), Rect(600f, 200f, 400f, 600f),
            Rect(1200f, 200f, 1400f, 600f), Rect(400f, -500f, 600f, -100f), Rect(400f, 200f, 500f, 600f), Rect(400f, 200f, 600f, 420f),
            Rect(Float.NaN, 0f, 200f, 400f))) assertNull("$bad", from(bad))
    }
}
