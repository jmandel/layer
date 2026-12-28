package dev.mandel.layer.helm

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.charset.MalformedInputException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WatchProbeTest {
    @Test fun privateLiteralsAndDnsResultsAreDeterministic() = runBlocking {
        val dns = object : Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
        }
        for (host in listOf("127.0.0.1", "[::1]", "example.org")) {
            val failure = runCatching { withTimeout(5000) { WatchProbe.get("https://$host/", dns) } }.exceptionOrNull()
            assertTrue("$host: $failure", failure is IllegalArgumentException)
            assertEquals("HTTP requires a public address", failure?.message)
        }
    }

    @Test fun redirectsAndOverflowFailButOtherStatusesReturnBodies() {
        fun response(code: Int, size: Int) = WatchProbe.response(code, ByteArrayInputStream(ByteArray(size) { 65 }))
        assertEquals("HTTP redirects are not allowed", runCatching { response(302, 0) }.exceptionOrNull()?.message)
        assertEquals("HTTP response exceeds 64 KiB", runCatching { response(200, 65537) }.exceptionOrNull()?.message)
        for (code in listOf(200, 404, 429, 503)) {
            val result = response(code, 65536)
            assertEquals(code, result.getInt("status"))
            assertEquals(65536, result.getString("body").length)
        }
    }

    @Test fun failedBindingAndUnexpectedDisconnectionReleaseTheProbeSlot() = runBlocking {
        for (disconnect in listOf(false, true)) {
            val context = object : ContextWrapper(null) {
                override fun getPackageName() = "dev.mandel.layer.helm"
                override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                    if (disconnect) conn.onServiceDisconnected(ComponentName(packageName, "ProbeService"))
                    return disconnect
                }
                override fun unbindService(conn: ServiceConnection) {}
            }
            val failure = runCatching { withTimeout(2000) { WatchProbe.submit(context, JSONObject()) } }.exceptionOrNull()
            assertTrue("$failure", failure is TransientWatchFailure)
            assertEquals(if (disconnect) "Probe disconnected" else "Probe unavailable", failure?.message)
        }
    }

    @Test fun onlyTransportFailuresRetry() {
        assertTrue(httpFailure(SocketTimeoutException()) is TransientWatchFailure)
        assertTrue(httpFailure(IOException()) is TransientWatchFailure)
        assertFalse(httpFailure(MalformedInputException(1)) is TransientWatchFailure)
        assertFalse(httpFailure(SSLHandshakeException("certificate")) is TransientWatchFailure)
    }
}
