package dev.mandel.layer.helm

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Test

class ZoomTest {
    private val window = Size(1000f, 2000f)
    private val wide = Size(1000f, 500f)

    /** Which part of the picture, unzoomed and from its middle, is under [p]. */
    private fun Zoom.under(p: Offset) = (p - off) / scale
    private fun near(a: Offset, b: Offset) { assertEquals(a.x, b.x, 0.01f); assertEquals(a.y, b.y, 0.01f) }

    @Test fun whatsBetweenTheFingersStaysThere() {
        val at = Offset(200f, -300f)
        val z = Zoom(1.5f, Offset(40f, 10f))
        near(z.under(at), z.pinched(1.7f, at, Offset.Zero, 5f).under(at))
        // and follows them when they move
        val pan = Offset(30f, -20f)
        near(z.under(at - pan), z.pinched(1.7f, at, pan, 5f).under(at))
    }

    @Test fun stopsAtTheEndsWithoutSliding() {
        val at = Offset(200f, -300f)
        val z = Zoom(4f, Offset(50f, 60f))
        assertEquals(z, z.pinched(3f, at, Offset.Zero, 4f))
        assertEquals(1f, z.pinched(0.01f, at, Offset.Zero, 4f).scale)
    }

    @Test fun edgesStayOutsideTheWindow() {
        assertEquals(Offset(500f, 0f), Zoom(2f, Offset(900f, 700f)).within(window, wide).off) // 2000 x 1000: only sideways
        assertEquals(Offset(-2000f, 250f), Zoom(5f, Offset(-9000f, 9000f)).within(window, wide).off) // 5000 x 2500
        assertEquals(Offset(120f, 0f), Zoom(2f, Offset(120f, 0f)).within(window, wide).off)
    }

    @Test fun unzoomedIsAlwaysCentred() {
        val z = Zoom(3f, Offset(700f, 0f)).pinched(0.1f, Offset(300f, 40f), Offset(9f, 9f), 4f).within(window, wide)
        assertEquals(1f, z.scale)
        near(Offset.Zero, z.off)
    }

    @Test fun resetRunsStraightBack() {
        val z = Zoom(3f, Offset(600f, -90f))
        assertEquals(z, z.toward(Zoom(), 0f))
        assertEquals(Zoom(2f, Offset(300f, -45f)), z.toward(Zoom(), 0.5f))
        assertEquals(Zoom(), z.toward(Zoom(), 1f))
    }
}
