package dev.mandel.layer.appapi

import dev.mandel.layer.client.appapi.AppApiAccess.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AppApiGrantStoreTest {
    private val target = "dev.mandel.layer.leaf"
    private val data = mutableMapOf<String, JSONObject>()
    private var signer = "signed"
    private val store = AppApiGrantStore({ data[it] ?: JSONObject() }, { k, v -> data[k] = v }, { signer })

    @Test fun vaultAndUnknownTargetsRejectedBeforeStorage() {
        var touched = false
        val empty = AppApiGrantStore({ touched = true; JSONObject() }, { _, _ -> touched = true }, { touched = true; signer })
        for (pkg in listOf("pass", "totp", "pass.debug", "totpBeta", "unknown", "vault", "leaf.debug")) {
            assertThrows(IllegalArgumentException::class.java) { empty.request("dev.mandel.layer.$pkg") }
        }
        assertFalse(touched)
    }

    @Test fun defaultsToChangeAndHonorsManualOptOut() {
        // Same-signature Layer apps default to CHANGE until explicitly restricted.
        assertEquals(CHANGE, store.grant(target).level)
        assertTrue(store.checkAccess(target, CHANGE, "add").second)
        store.set(target, OFF)
        assertEquals(OFF, store.grant(target).level)
        assertEquals(false to true, store.request(target))
        store.set(target, VIEW)
        assertTrue(store.checkAccess(target, VIEW, "books").second)
        assertFalse(store.checkAccess(target, CHANGE, "add").second)
        store.set(target, CHANGE)
        assertTrue(store.checkAccess(target, CHANGE, "add").second)
        assertEquals(3L, store.grant(target).epoch)
        signer = "different"
        assertEquals(OFF, store.grant(target).level)
        repeat(65) { store.checkAccess(target, VIEW, "books") }
        assertEquals(60, store.recent().size)
        assertTrue(store.recent().all { it.denied })
    }
}
