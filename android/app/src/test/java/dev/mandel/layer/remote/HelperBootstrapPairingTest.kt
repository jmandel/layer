package dev.mandel.layer.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.ConnectException

class HelperBootstrapPairingTest {
    @Test
    fun parseOptionalPortAcceptsBlankBarePortAndHostPort() {
        assertNull(HelperBootstrap.parseOptionalPort(""))
        assertNull(HelperBootstrap.parseOptionalPort("   "))
        assertEquals(36949, HelperBootstrap.parseOptionalPort("36949"))
        assertEquals(36949, HelperBootstrap.parseOptionalPort("  36949  "))
        assertEquals(36949, HelperBootstrap.parseOptionalPort("100.92.187.79:36949"))
        assertEquals(41823, HelperBootstrap.parseOptionalPort("127.0.0.1:41823"))

        for (bad in listOf("0", "65536", "abc", "100.92.187.79:99999", "-5")) {
            try {
                HelperBootstrap.parseOptionalPort(bad)
                fail("Expected IllegalArgumentException for '$bad'")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun directPortOverrideSkipsMdnsCompletely() {
        var mdnsCalled = false
        var pairedPort = -1
        var pairedCode = ""

        val guid = HelperBootstrap.pairWith(
            code = " 794712 ",
            portOverride = 36949,
            discoverPorts = {
                mdnsCalled = true
                error("mDNS must not be called when portOverride is provided")
            },
            performPair = { port, code ->
                pairedPort = port
                pairedCode = code
                "adb-guid-manual"
            },
        )

        assertFalse(mdnsCalled)
        assertEquals(36949, pairedPort)
        assertEquals("794712", pairedCode)
        assertEquals("adb-guid-manual", guid)
    }

    @Test
    fun directPortConnectFailureExplainsManualPort() {
        try {
            HelperBootstrap.pairWith(
                code = "794712",
                portOverride = 36949,
                discoverPorts = { error("mDNS must not run") },
                performPair = { _, _ -> throw ConnectException("Connection refused") },
            )
            fail("Expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("36949"))
            assertTrue(e.message!!.contains("pairing dialog open"))
        }
    }

    @Test
    fun mdnsErrorPropagatesCleanlyWhenPortOmitted() {
        val mdnsErr = IOException("Local network permission is required to find Wireless debugging automatically, or enter the port manually.")
        try {
            HelperBootstrap.pairWith(
                code = "794712",
                portOverride = null,
                discoverPorts = { throw mdnsErr },
                performPair = { _, _ -> error("should not pair when discovery fails") },
            )
            fail("Expected IOException")
        } catch (e: IOException) {
            assertEquals(mdnsErr.message, e.message)
        }
    }

    @Test
    fun mdnsEmptyPortsMentionsManualPortFallback() {
        try {
            HelperBootstrap.pairWith(
                code = "794712",
                portOverride = null,
                discoverPorts = { emptyList() },
                performPair = { _, _ -> error("should not pair") },
            )
            fail("Expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("enter the port manually"))
        }
    }

    @Test
    fun notificationReplyParserSupportsCodeOnlyAndCodePlusPort() {
        assertEquals("794712" to null, PairingNotificationReceiver.parseReply("794712"))
        assertEquals("794712" to 36949, PairingNotificationReceiver.parseReply("794712 36949"))
        assertEquals("794712" to 36949, PairingNotificationReceiver.parseReply(" 794712:36949 "))
        assertNull(PairingNotificationReceiver.parseReply("12345"))
        assertNull(PairingNotificationReceiver.parseReply("794712 99999"))
        assertNull(PairingNotificationReceiver.parseReply("abcdef"))
    }

    @Test
    fun launchCommandDetachesWithoutPipelineAndUsesTokenFile() {
        val cmd = HelperBootstrap.buildLaunchCommand()
        assertFalse("launch command must not pipe into setsid", cmd.contains("|"))
        assertTrue(cmd.contains("chmod 0600"))
        assertTrue(cmd.contains("--token-file /data/local/tmp/layer-agent-helper.tok"))
        assertTrue(cmd.contains("setsid app_process /system/bin"))
        assertTrue(cmd.contains("</dev/null"))
    }
}
