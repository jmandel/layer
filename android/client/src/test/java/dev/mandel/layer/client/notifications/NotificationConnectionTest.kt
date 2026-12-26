package dev.mandel.layer.client.notifications

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotificationConnectionTest {
    @Test
    fun reconnectsBindsExplicitlyAndUnbindsEvenAfterFailure() = runBlocking {
        val bindings = mutableListOf<ServiceConnection>()
        val released = mutableListOf<ServiceConnection>()
        val remote =
            object : ILayerNotifications.Stub() {
                override fun version() = 1

                override fun drain(limit: Int) = """{"ok":true,"limit":$limit}"""

                override fun ack(eventIdsJson: String) = """{"ok":true,"acked":$eventIdsJson}"""

                override fun recent(packageName: String, limit: Int) = """{"ok":true,"package":"$packageName"}"""

                override fun replace(generation: Long, subscriptionsJson: String) = """{"ok":true,"generation":$generation}"""
            }
        val context =
            object : ContextWrapper(RuntimeEnvironment.getApplication()) {
                override fun getApplicationContext(): Context = this

                override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                    bindings += conn
                    val name = service.component!!
                    assertEquals("dev.mandel.layer.notifications.NotificationBrokerService", name.className)
                    if (bindings.size == 1) conn.onBindingDied(name) else conn.onServiceConnected(name, remote)
                    return true
                }

                override fun unbindService(conn: ServiceConnection) {
                    released += conn
                }
            }
        val client = LayerNotifications(context)
        assertEquals(5, client.drain(5).getInt("limit"))
        assertEquals(7, client.replace(7, JSONArray()).getInt("generation"))
        assertEquals("test", client.ack(listOf("test")).getJSONArray("acked").getString(0))
        assertEquals("com.shop", client.recent("com.shop").getString("package"))
        assertEquals("TOO_LARGE", client.replace(8, JSONArray().put("a".repeat(65536))).getString("error"))
        assertEquals(5, bindings.size)
        assertEquals(bindings, released)
    }
}
