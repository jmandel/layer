package dev.mandel.layer.helm

import dev.mandel.layer.helm.server.IHelmServer
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class ScreenParkingTest {
    private val parking = ScreenParking()
    private val calls = mutableListOf<String>()
    private var alive = true
    private var restored = true

    private fun fakeServer() = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IHelmServer::class.java)) { _, method, args ->
        calls += method.name + " " + args.joinToString()
        when (method.name) {
            "parkScreen", "releaseScreen" -> null
            "unparkScreen" -> alive
            "createScreen" -> 42
            "takeBack" -> restored
            else -> error(method.name)
        }
    } as IHelmServer

    private val server = fakeServer()
    private val chat = Chat("a", "Order").with(Entry("answer", null, Entry.Kind.SAY))
    private val display = ParkedScreen("a", "answer", 7, server, "calendar", Shape(720, 900), 123L)

    @Test fun sameBranchKeepsTheLiveDisplayAndSessionExactlyOnce() {
        assertTrue(parking.park(display))
        val next = chat.with(Entry("follow-up", "answer", Entry.Kind.OWNER))
        assertSame(display, parking.reclaim("a", next, server))
        assertNull(parking.reclaim("a", next, server))
        assertEquals(listOf("parkScreen 7, 75000", "unparkScreen 7"), calls)
    }

    @Test fun branchSwitchDeletionAndPhoneRevocationReleaseWithoutUnparking() {
        val sibling = chat.with(Entry("rewrite", null, Entry.Kind.OWNER))
        for (changed in listOf(sibling, null, chat.copy(off = setOf(Tools.Group.PHONE)))) {
            calls.clear()
            parking.park(display)
            assertNull(parking.reclaim("a", changed, server))
            assertNull(parking.reclaim("a", chat, server))
            assertEquals(listOf("parkScreen 7, 75000", "releaseScreen 7"), calls)
        }
    }

    @Test fun serverReplacementCannotReuseAnOldDisplayId() {
        parking.park(display)
        assertNull(parking.reclaim("a", chat, fakeServer()))
        assertEquals("releaseScreen 7", calls.last())
    }

    @Test fun newestParkWinsAndOpeningAnotherDisplayEvictsIt() {
        parking.park(display)
        parking.park(display.copy(chatId = "b", screenId = 8))
        assertNull(parking.reclaim("a", chat, server))
        parking.evict("a")
        assertEquals(listOf("parkScreen 7, 75000", "releaseScreen 7", "parkScreen 8, 75000"), calls)
        parking.takeBack(server, display.shape, "other")
        assertEquals("releaseScreen 8", calls[3])
        assertNull(parking.reclaim("b", chat.copy(id = "b"), server))
    }

    @Test fun expiredOrTakenDisplayFallsBackToTakeBackAndReleasesFailedReplacement() {
        alive = false
        parking.park(display)
        val screen = parking.reclaim("a", chat, server)?.screenId
            ?: parking.takeBack(server, display.shape, "calendar")
        assertEquals(42, screen)
        assertEquals(listOf("parkScreen 7, 75000", "unparkScreen 7",
            "createScreen 720, 900, ${Shape.DPI}", "takeBack 42, calendar"), calls)
        restored = false
        assertNull(parking.takeBack(server, display.shape, "calendar"))
        assertEquals("releaseScreen 42", calls.last())
    }
}
