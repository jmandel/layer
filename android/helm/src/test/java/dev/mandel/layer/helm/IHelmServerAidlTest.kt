package dev.mandel.layer.helm

import android.os.IBinder
import dev.mandel.layer.helm.server.IHelmServer
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Guards [IHelmServer]'s append-only Binder transaction codes so upgrades can always call
 * `version()` and `quit()` to evict an older running `HelmServer` process.
 */
class IHelmServerAidlTest {
    private fun txCode(name: String): Int {
        val field = IHelmServer.Stub::class.java.getDeclaredField("TRANSACTION_$name")
        field.isAccessible = true
        return field.getInt(null)
    }

    @Test
    fun versionAndQuitKeepHistoricalTransactionCodes() {
        assertEquals(IBinder.FIRST_CALL_TRANSACTION + 0, txCode("version"))
        assertEquals(IBinder.FIRST_CALL_TRANSACTION + 30, txCode("quit"))
    }
}
