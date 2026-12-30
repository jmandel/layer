package dev.mandel.layer.helm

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
        val sliding = layout(801f, homeOnLeft = true, fraction = .10f)
        assertEquals(80f, sliding.secondary!!.width, .001f)
        assertEquals(720f, sliding.primary.width, .001f)
        assertEquals(0f, snapHomeFraction(.10f, 800f), .001f)
        assertEquals(.35f, snapHomeFraction(.25f, 800f), .001f)
        assertEquals(.50f, snapHomeFraction(.50f, 800f), .001f)
        // Right-hand Detail pane still stays readable on both sides.
        assertEquals(280f, layout(801f, homeOnLeft = false, fraction = 0f).secondary!!.width, .001f)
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
        // Dragged shut, on the way passing every width there is.
        val dragged = HomeRail(.45f, .45f).dragged(.2f).dragged(.05f).settled(0f)
        assertEquals(0f, dragged.beside(true))
        assertEquals(.45f, dragged.toggled().beside(true)!!, 0f)
        assertEquals(.5f, HomeRail().dragged(.5f).settled(.5f).toggled().toggled().beside(true)!!, 0f)
    }

    @Test fun theToggleTellsOfOtherChatsOnly() {
        val heads = listOf(Head("a", "A", "", 0), Head("b", "B", "", 0))
        assertFalse(othersNeedOwner(heads, emptyMap(), "a"))
        assertFalse(othersNeedOwner(heads, mapOf("a" to ChatLiveState(failed = true)), "a"))
        assertTrue(othersNeedOwner(heads, mapOf("b" to ChatLiveState(failed = true)), "a"))
        assertTrue(othersNeedOwner(heads, mapOf("b" to ChatLiveState(hasQuestion = true, needsAttention = true)), "a"))
        assertFalse(othersNeedOwner(heads, mapOf("b" to ChatLiveState(running = true)), "a"))
    }
}
