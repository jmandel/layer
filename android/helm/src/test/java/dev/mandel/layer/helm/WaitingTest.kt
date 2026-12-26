package dev.mandel.layer.helm

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class WaitingTest {
    @Test fun aDraggedRowLandsWhereItWasHeld() {
        assertEquals(1, landing(1, 20f, 48, 5))
        assertEquals(2, landing(1, 30f, 48, 5))
        assertEquals(0, landing(3, -900f, 48, 5))
        assertEquals(4, landing(3, 900f, 48, 5))
        assertEquals(3, landing(3, 900f, 0, 5)) // not measured yet
    }

    @Test fun theListLeavesTheConversationMostOfASmallPane() {
        assertEquals(168.dp, waitingRoom(700.dp))
        assertEquals(120.dp, waitingRoom(300.dp))
        assertEquals(72.dp, waitingRoom(180.dp))
        assertEquals(50.dp, waitingRoom(100.dp))
        assertEquals(48.dp, waitingRoom(60.dp))
    }

    @Test fun interruptingIsFurthestFromTheThumb() = assertEquals(How.NOW, HOWS.first())

    @Test fun defaultEnqueuedHowIsWhenDoneAndClosestToThumb() {
        assertEquals(How.AFTER, DEFAULT_ENQUEUED_HOW)
        assertEquals(DEFAULT_ENQUEUED_HOW, HOWS.last())
    }

    @Test fun aStepCutShortSaysHow() {
        assertEquals("Not started", cutShort(Told.skipped("the owner sent a message")))
        assertEquals("Ended early for your message", cutShort(Told.halted("ui.back()")))
        assertEquals("You stopped this", cutShort(Told.cut("the owner stopped it")))
    }
}
