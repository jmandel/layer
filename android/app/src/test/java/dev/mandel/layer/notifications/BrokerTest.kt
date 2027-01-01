package dev.mandel.layer.notifications

import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class BrokerTest {
    private val root = Files.createTempDirectory("broker").toFile()
    private val file = root.resolve("notifications.db")
    private var at = 5000L
    private var store = NotificationStore(file) { at }
    private val post = Post("com.shop", "private-key", "orders", "status", "  Cafe\u0301  sent  ", "Shipped   parcel", 1, false, false)
    private val sub =
        JSONObject(
            """{"id":"12345678-abcd/1","epoch":2,"packageName":"com.shop","titleContains":"CAFÉ","textContains":"parcel","exclude":["advert"]}""")

    private fun allow(scope: String = "MATCH") {
        store.change(post.pkg, scope, "PENDING", "signed")
        store.change(post.pkg, scope, "ALLOWED", "signed")
    }

    private fun replace(n: Long = 1) = store.replace(n, "[$sub]", "ON")

    @Test fun acceptsNamespacedWatchSubscriptions() {
        Subscription(sub.put("id", "watch/w-12345678-abcd/2"))
        assertTrue(runCatching { Subscription(sub.put("id", "watch/w-invalid/2")) }.isFailure)
    }

    @After
    fun close() {
        store.close()
        root.deleteRecursively()
    }

    @Test
    fun authenticatorPackagesExcludedWhileNormalOrdersAndDatesDeliver() {
        for (text in listOf("Assigning your shopper", "Delivery 10-12 PM", "Order 48213", "Jan 1, 2027", "Hotplate ready")) {
            assertNotNull(text, post.copy(text = text).safe())
        }
        assertNotNull("Long text truncates instead of dropping", post.copy(text = "x".repeat(16385)).safe())
        for (pkg in
            listOf(
                CLIENT,
                "dev.mandel.layer",
                "dev.mandel.layer.pass",
                "dev.mandel.layer.totp",
                "com.azure.authenticator",
                "com.google.android.apps.authenticator2")) assertNull(post.copy(pkg = pkg).safe())
        assertEquals("🙂".repeat(64), post.copy(title = "🙂".repeat(65)).safe()!!.title)
        val rich = post.copy(
            messages = listOf(JSONObject().put("sender", "Shopper").put("text", "Want 32 oz instead?").put("time", 100L)),
            lines = listOf("Line 1", "Line 2"),
            actions = listOf(JSONObject().put("id", "action-0").put("title", "Reply").put("reply", true).put("opensApp", false)),
        ).safe()!!
        val json = rich.json(at)
        assertEquals(1, json.getJSONArray("messages").length())
        assertEquals(2, json.getJSONArray("lines").length())
        assertTrue(json.getJSONArray("actions").getJSONObject(0).getBoolean("reply"))

        // Actionable notifications with empty title/text (e.g. Android MetricStyle Clock timers) are preserved.
        val timerAction = post.copy(
            pkg = "com.google.android.deskclock",
            title = "",
            text = "",
            ongoing = true,
            actions = listOf(JSONObject().put("id", "action-0").put("title", "Pause").put("reply", false).put("opensApp", false)),
        ).safe()
        assertNotNull("Actionable blank-text timer notification must not be dropped", timerAction)
        assertFalse(timerAction!!.json(at).getJSONArray("actions").getJSONObject(0).getBoolean("opensApp"))
    }

    @Test
    fun prospectiveLiteralMatchAndReconnectBaseline() {
        val safe = post.safe()!!
        assertEquals("Café sent", safe.title)
        val s = Subscription(sub)
        assertTrue(s.matches(safe, at))
        assertFalse(s.matches(safe.copy(ongoing = true), at))
        assertFalse(s.matches(safe.copy(summary = true), at))
        assertFalse(s.matches(safe.copy(text = "parcel ADVERT"), at))
        assertFalse(s.matches(safe.copy(text = "item"), at))
        val baseline = Baseline()
        repeat(2) {
            baseline.connect(listOf(safe))
            assertFalse(baseline.changed(safe))
            assertTrue(baseline.changed(safe.copy(text = "changed")))
            baseline.removed(safe.key)
            assertTrue(baseline.changed(safe))
        }
    }

    @Test
    fun idempotentGenerationLostAckAndEpochInvalidation() {
        allow()
        assertTrue(replace().getBoolean("ok"))
        assertTrue(store.post(post.safe()!!))
        val first = store.drain(1).getJSONArray("events").getJSONObject(0)
        assertFalse(first.toString().contains("private-key"))
        store.close()
        store = NotificationStore(file) { at }
        assertTrue(replace().getBoolean("ok"))
        assertEquals("STALE", store.replace(1, "[]", "ON").getString("error"))
        assertEquals("STALE", replace(0).getString("error"))
        val id = first.getString("eventId")
        assertEquals(id, store.drain(1).getJSONArray("events").getJSONObject(0).getString("eventId"))
        repeat(2) { store.ack(JSONArray(listOf(id)).toString()) }
        assertFalse(store.pending())
        store.post(post.safe()!!)
        store.change(post.pkg, "MATCH", "NONE", "signed")
        assertFalse(store.interested(post.pkg))
        val control = store.drain(32).getJSONArray("events")
        assertEquals(1, control.length())
        assertEquals("REVOKED", control.getJSONObject(0).getString("kind"))
        assertFalse(control.toString().contains("parcel"))
        allow()
        assertEquals("STALE", replace().getString("error"))
        assertEquals(1, replace(2).getJSONArray("blocked").length())
    }

    @Test
    fun recentAndSubscriptionsAutoAllowUnlessExplicitlyDenied() {
        assertEquals(1, store.recent(post.pkg, 1) { listOf(post.safe()!!) }.getJSONArray("items").length())
        val autoSub = store.replace(1, "[$sub]", "ON")
        assertTrue(autoSub.getBoolean("ok"))
        assertEquals(0, autoSub.getJSONArray("blocked").length())
        val pending = store.change(post.pkg, "RECENT", "PENDING", "signed")
        assertEquals(pending, store.change(post.pkg, "RECENT", "PENDING", "signed"))
        store.change(post.pkg, "RECENT", "DENIED", "signed")
        assertEquals("DENIED", store.grant(post.pkg, "RECENT")!!.state)
        assertEquals("DENIED", store.recent(post.pkg, 1) { error("queried") }.getString("error"))
        val allowed = store.ensureAllowed(post.pkg, "MATCH", "signed")
        assertEquals("ALLOWED", allowed.state)
        assertEquals(allowed.epoch, store.ensureAllowed(post.pkg, "MATCH", "signed").epoch)
    }

    @Test
    fun replaceAllowsUpdatingSubscriptionExpiryInPlace() {
        allow()
        sub.put("expiresAt", at + 1_000)
        assertTrue(replace(1).getBoolean("ok"))
        sub.put("expiresAt", at + 301_000)
        assertTrue(replace(2).getBoolean("ok"))
        at += 2_000
        assertTrue(store.post(post.safe()!!))
        // Changing filter terms while reusing the same subscription id must still be rejected.
        sub.put("titleContains", "other")
        assertThrows(IllegalArgumentException::class.java) { replace(3) }
    }

    @Test
    fun revokeFromAllowedPersistsDeniedAndBlocksAutoAllow() {
        val allowed = store.ensureAllowed(post.pkg, "MATCH", "signed")
        assertEquals("ALLOWED", allowed.state)
        val denied = store.change(post.pkg, "MATCH", "DENIED", "signed")
        assertEquals("DENIED", denied.state)
        assertEquals("DENIED", store.ensureAllowed(post.pkg, "MATCH", "signed").state)
    }

    @Test
    fun expiryAndQueueBounds() {
        allow()
        sub.put("expiresAt", at + 500)
        replace()
        repeat(258) { store.post(post.safe()!!) }
        var count = 0
        var lost = 0
        while (store.pending()) {
            val reply = store.drain(32)
            assertTrue(reply.toString().toByteArray().size <= MAX)
            val batch = reply.getJSONArray("events")
            val ids = JSONArray()
            repeat(batch.length()) {
                val item = batch.getJSONObject(it)
                if (item.getString("kind") == "MATCH") count++ else lost += item.getInt("lost")
                ids.put(item.getString("eventId"))
            }
            store.ack(ids.toString())
        }
        assertEquals(256, count)
        assertEquals(2, lost)
        store.post(post.safe()!!)
        at += 500
        assertFalse(store.pending())
        assertFalse(store.post(post.safe()!!))
    }

    @Test
    fun reconcileDeliversNewActiveNotificationsAcrossRestartWithoutReplayingOldOnes() {
        at = 100_000L
        allow()
        assertTrue(replace().getBoolean("ok"))
        // Notification posted before the subscription was created should not be spuriously replayed.
        val oldPreSub = post.copy(key = "old-key", posted = at - 60_000L).safe()!!
        // Notification posted while Layer was disconnected should be delivered on reconnect.
        val missedDuringRestart = post.copy(key = "new-key", posted = at + 1_000L).safe()!!
        at += 2_000L
        assertTrue(store.reconcile(listOf(oldPreSub, missedDuringRestart)))
        val batch1 = store.drain(32).getJSONArray("events")
        assertEquals(1, batch1.length())
        assertEquals(missedDuringRestart.keyHash, batch1.getJSONObject(0).getString("notificationKey"))
        store.ack(JSONArray(listOf(batch1.getJSONObject(0).getString("eventId"))).toString())

        // Reopen DB (simulating process restart / APK upgrade): same notification must NOT redeliver.
        store.close()
        store = NotificationStore(file) { at }
        assertFalse(store.reconcile(listOf(oldPreSub, missedDuringRestart)))
        assertFalse(store.pending())

        // Updated content under the same key MUST deliver on reconnect.
        val updated = post.copy(key = "new-key", text = "Shipped parcel updated", posted = at + 500L).safe()!!
        assertTrue(store.reconcile(listOf(updated)))
        val batch2 = store.drain(32).getJSONArray("events")
        assertEquals(1, batch2.length())
        assertEquals(updated.hash, batch2.getJSONObject(0).getString("contentHash"))
    }

    @Test
    fun gapCarriesDisconnectedDuration() {
        allow()
        assertTrue(replace().getBoolean("ok"))
        store.gap(120_000L)
        val events = store.drain(32).getJSONArray("events")
        assertEquals(1, events.length())
        assertEquals("GAP", events.getJSONObject(0).getString("kind"))
        assertEquals(120_000L, events.getJSONObject(0).getLong("disconnectedMs"))
    }
}
