package dev.mandel.layer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LayerPersonalDataTest {
    @Test
    fun ordinaryPersonalCollectionsAreReadable() {
        assertTrue(LayerProvider.isPersonalReadAllowed("pods.feed"))
        assertTrue(LayerProvider.isPersonalReadAllowed("pods.episode"))
        assertTrue(LayerProvider.isPersonalReadAllowed("leaf.book"))
        assertTrue(LayerProvider.isPersonalReadAllowed("leaf.mark"))
        assertTrue(LayerProvider.isPersonalReadAllowed("scroll.saved"))
        assertTrue(LayerProvider.isPersonalReadAllowed("reed.saved"))
        assertTrue(LayerProvider.isPersonalReadAllowed("helm.memory"))
        assertTrue(LayerProvider.isPersonalReadAllowed("notes.entry"))
    }

    @Test
    fun credentialVaultAndInternalCollectionsAreAlwaysExcluded() {
        assertFalse(LayerProvider.isPersonalReadAllowed(""))
        assertFalse(LayerProvider.isPersonalReadAllowed("_meta.coll"))
        assertFalse(LayerProvider.isPersonalReadAllowed("_sync"))
        assertFalse(LayerProvider.isPersonalReadAllowed("pass.entry"))
        assertFalse(LayerProvider.isPersonalReadAllowed("pass.vault"))
        assertFalse(LayerProvider.isPersonalReadAllowed("totp.account"))
        assertFalse(LayerProvider.isPersonalReadAllowed("totp.wrap"))
        assertFalse(LayerProvider.isPersonalReadAllowed("totp.member"))
        assertFalse(LayerProvider.isPersonalReadAllowed("custom.wrap"))
        assertFalse(LayerProvider.isPersonalReadAllowed("custom.member"))
        assertFalse(LayerProvider.isPersonalReadAllowed("app.secrets"))
        assertFalse(LayerProvider.isPersonalReadAllowed("app.private_key"))
        assertFalse(LayerProvider.isPersonalReadAllowed("app.tokens"))
        assertFalse(LayerProvider.isPersonalReadAllowed("app.api_key"))
        assertFalse(LayerProvider.isPersonalReadAllowed("app.access_token"))
        assertFalse(LayerProvider.isPersonalReadAllowed("PASS.LOGIN"))
    }
}
