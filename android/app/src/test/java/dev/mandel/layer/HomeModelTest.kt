package dev.mandel.layer

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeModelTest {
    @Test
    fun humanizeSyncErrorMapsUglyNetworkAndAuthTraces() {
        assertNull(HomeModel.humanizeSyncError(null))
        assertNull(HomeModel.humanizeSyncError("   "))

        val dnsErr = HomeModel.humanizeSyncError("error: Post \"https://woodear.ts.net/sync\": dial tcp: lookup woodear.ts.net: no such host")
        assertTrue(dnsErr!!.contains("offline"))

        val timeoutErr = HomeModel.humanizeSyncError("error: dial tcp 100.64.0.1:443: i/o timeout")
        assertTrue(timeoutErr!!.contains("woodear"))
        assertFalse(timeoutErr.contains("100.64.0.1"))

        val rosterErr = HomeModel.humanizeSyncError("error: 403 Forbidden: unknown device in roster")
        assertTrue(rosterErr!!.contains("roster"))

        val tlsErr = HomeModel.humanizeSyncError("error: x509: certificate signed by unknown authority")
        assertTrue(tlsErr!!.contains("Secure connection"))

        val keystoreErr = HomeModel.humanizeSyncError("javax.crypto.AEADBadTagException: keystore unwrap failed")
        assertTrue(keystoreErr!!.contains("Layer key"))
    }

    @Test
    fun humanizeBtResultMapsErrorsAndPreservesCleanSuccess() {
        assertEquals("2 records synced", HomeModel.humanizeBtResult("2 records synced"))
        assertTrue(HomeModel.humanizeBtResult("error: SecurityException: BLUETOOTH_CONNECT permission denied")!!.contains("Bluetooth permission"))
        assertTrue(HomeModel.humanizeBtResult("error: adapter disabled")!!.contains("Turn on Bluetooth"))
        assertTrue(HomeModel.humanizeBtResult("error: no bonded devices")!!.contains("Pair the two phones"))
    }

    @Test
    fun parseJoinLinkValidatesAndExtractsPeerHosts() {
        val ok = HomeModel.parseJoinLink(
            "layer://join?pinned=age1abc123&peers=https%3A%2F%2Fwoodear.tail.ts.net%3A8443%2Chttps%3A%2F%2F100.64.0.1%3A8443",
            alreadyJoined = true,
        ).getOrThrow()
        assertEquals("age1abc123", ok.pinned)
        assertEquals(listOf("woodear.tail.ts.net", "100.64.0.1"), ok.peerHosts)
        assertTrue(ok.replacingExisting)

        assertTrue(HomeModel.parseJoinLink("https://example.com", false).isFailure)
        assertTrue(HomeModel.parseJoinLink("layer://join?pinned=only", false).isFailure)
    }

    @Test
    fun parseDevicesExtractsRosterAndCurrentPhone() {
        val status = JSONObject(
            """
            {
              "name": "Pixel 11 Pro Fold",
              "roster": 4,
              "devices": [
                {"name": "woodear", "me": false},
                {"name": "Pixel 11 Pro Fold", "me": true}
              ]
            }
            """.trimIndent(),
        )
        val devices = HomeModel.parseDevices(status)
        assertEquals(2, devices.size)
        assertEquals(DeviceUi("woodear", isMe = false), devices[0])
        assertEquals(DeviceUi("Pixel 11 Pro Fold", isMe = true), devices[1])
    }

    @Test
    fun mapWaitingHidesReviewActionForThisPhonesOwnVaultRequest() {
        val selfMember = dev.mandel.layer.vault.Member("m_self", "Pixel 11 Pro Fold", "phone", "age1pq1self")
        val otherMember = dev.mandel.layer.vault.Member("m_other", "woodear", "desktop", "age1pq1other")
        val items = listOf(
            Waiting.Device(
                request = dev.mandel.layer.vault.Request("pass.", selfMember),
                owner = "dev.mandel.layer.pass",
                app = "Pass L",
                code = "1111 2222 3333",
                isThisPhone = true,
            ),
            Waiting.Device(
                request = dev.mandel.layer.vault.Request("totp.", otherMember),
                owner = "dev.mandel.layer.totp",
                app = "Codes",
                code = "4444 5555 6666",
                isThisPhone = false,
            ),
        )
        val mapped = HomeModel.mapWaiting(items, nowMs = 1_000_000L) { _, _ -> "2 h ago" }
        assertEquals(2, mapped.size)
        assertNull(mapped[0].actionLabel)
        assertTrue(mapped[0].title.contains("another device"))
        assertTrue(mapped[0].title.contains("Pass L"))
        assertTrue(mapped[0].kind is WaitingUi.Kind.SelfAwaitingApproval)

        assertEquals("Review", mapped[1].actionLabel)
        assertTrue(mapped[1].title.contains("woodear"))
        assertTrue(mapped[1].kind is WaitingUi.Kind.DeviceApproval)
    }
}
