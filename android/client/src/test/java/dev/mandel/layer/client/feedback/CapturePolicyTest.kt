package dev.mandel.layer.client.feedback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CapturePolicyTest {
    @Test
    fun vaultPackagesBlockedWithWithheldVaultRegardlessOfFlagSecure() {
        for (pkg in listOf("dev.mandel.layer.pass", "dev.mandel.layer.totp", "dev.mandel.layer.pass.debug", "dev.mandel.layer.totp.staging")) {
            assertTrue("Expected vault package: $pkg", CapturePolicy.isVault(pkg))
            assertFalse("Vault package must not be on capture allowlist: $pkg", CapturePolicy.isCaptureAllowed(pkg))
            for (secure in listOf(false, true)) {
                val allowed = CapturePolicy.decide(pkg, anyWindowSecure = secure)
                assertFalse(allowed.shot)
                assertFalse(allowed.log)
                assertFalse(allowed.state)
                assertEquals(CapturePolicy.WITHHELD_VAULT, allowed.withheld)
            }
        }
    }

    @Test
    fun strictAllowlistPermitsOnlyLayerPodsAndScroll() {
        for (pkg in listOf("dev.mandel.layer", "dev.mandel.layer.pods", "dev.mandel.layer.scroll")) {
            assertFalse("Should not be treated as vault: $pkg", CapturePolicy.isVault(pkg))
            assertTrue("Expected allowlisted package: $pkg", CapturePolicy.isCaptureAllowed(pkg))
            val normal = CapturePolicy.decide(pkg, anyWindowSecure = false)
            assertTrue(normal.shot)
            assertTrue(normal.log)
            assertTrue(normal.state)
            assertNull(normal.withheld)
        }
    }

    @Test
    fun unlistedPackagesFailClosedBeforeCapture() {
        for (pkg in listOf("dev.mandel.layer.passport", "dev.mandel.layer.newvault", "dev.mandel.layer.pods.debug", "dev.mandel.layer.reed", "dev.mandel.layer.scroll.debug", "com.example.other", "")) {
            assertFalse("Should not be treated as vault: $pkg", CapturePolicy.isVault(pkg))
            assertFalse("Unlisted package must not be allowed: $pkg", CapturePolicy.isCaptureAllowed(pkg))
            for (secure in listOf(false, true)) {
                val allowed = CapturePolicy.decide(pkg, anyWindowSecure = secure)
                assertFalse(allowed.shot)
                assertFalse(allowed.log)
                assertFalse(allowed.state)
                assertNull(allowed.withheld)
            }
        }
    }

    @Test
    fun secureWindowInAllowlistedAppAllowsStateOnly() {
        val allowed = CapturePolicy.decide("dev.mandel.layer.pods", anyWindowSecure = true)
        assertFalse(allowed.shot)
        assertFalse(allowed.log)
        assertTrue(allowed.state)
        assertEquals(CapturePolicy.WITHHELD_SECURE, allowed.withheld)
    }
}
