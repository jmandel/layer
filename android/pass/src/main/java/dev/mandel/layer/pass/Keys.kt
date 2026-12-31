package dev.mandel.layer.pass

import android.content.Context
import dev.mandel.layer.vault.Identity
import dev.mandel.layer.vault.KeySession
import dev.mandel.layer.vault.Prompt
import dev.mandel.layer.vault.VaultCrypto
import dev.mandel.layer.vault.VaultSpec
import dev.mandel.layer.vault.VaultTexts
import dev.mandel.layer.vault.core.vaultmobile.Vaultmobile

/** Pass's vault (core/pass.Spec): records under "pass.", every record test-marked. */
val PassSpec = VaultSpec("pass", "pass.", test = true)

/** core/vault through gomobile, for Pass's vault: runs in this process, so keys never reach the layer app. */
object GoCrypto : VaultCrypto {
    private const val N = "pass"
    override fun newIdentity(): ByteArray = Vaultmobile.newIdentity()
    override fun recipientOf(identity: ByteArray): String = Vaultmobile.recipientOf(identity)
    override fun fingerprint(recipient: String): String = Vaultmobile.fingerprint(recipient)
    override fun newVaultKey(): ByteArray = Vaultmobile.newVaultKey()
    override fun vaultId(key: ByteArray): String = Vaultmobile.vaultID(N, key)
    override fun sealedVault(sealed: String): String = Vaultmobile.sealedVault(N, sealed)
    override fun wrap(recipient: String, key: ByteArray): String = Vaultmobile.wrap(recipient, key)
    override fun unwrap(identity: ByteArray, blob: String): ByteArray = Vaultmobile.unwrap(identity, blob)
    override fun seal(key: ByteArray, id: String, text: ByteArray): String = Vaultmobile.seal(N, key, id, text)
    override fun open(key: ByteArray, id: String, sealed: String): ByteArray = Vaultmobile.open(N, key, id, sealed)
}

/** This phone's pass identity (where the prototype kept it). */
fun passIdentity(ctx: Context) = Identity(ctx, GoCrypto, prefs = "pass", file = "identity.wrapped", alias = "pass-identity")

/**
 * The unlocked vault key, held in this process for two minutes after the
 * last unlock, shared by the app and autofill. Locking zeroes it. Screen-off
 * locks too.
 */
object Session : KeySession(2 * 60_000L)

val PassTexts = VaultTexts(
    app = "Pass",
    setupPromptTitle = "Set up Pass on this phone",
    setupPromptSubtitle = "Creates this phone's key for the TEST vault",
    unlockPromptTitle = "Unlock Pass",
    unlockPromptSubtitle = "TEST VAULT",
    setUpBody = "Pass makes a key for this phone, protected by your fingerprint or PIN, then asks for access to the vault.",
    noVaultTitle = "No vault yet",
    noVaultBody = "Create the TEST vault here. If another phone already has one, wait for it to sync instead.",
    createLabel = "Create test vault",
    waitingBody = "Open Pass on a device that already has access and allow this phone. Check that it shows this code:",
    removedBody = "This phone was removed from the vault, or its request was denied.",
    allowWhat = "asks to read every password in the TEST vault.",
    denyHint = "If you didn't just set up Pass on that device, deny.",
    devicesIntro = "TEST VAULT · sample data only. These devices can read passwords. Entry names and websites are visible on all Layer devices.",
    removeBody = "It loses access, and the vault key is replaced: every entry is re-encrypted and the other devices get the new key. Anything it already copied stays readable to it, as with any lost device.",
    created = "Created the TEST vault",
)

/** Unwrap the vault key (prompting unless the window is open); it goes into [Session] and to [onDone]. */
fun Prompt.unlockPass(vault: Vault, access: Access, onDone: (ByteArray) -> Unit, onFail: (String) -> Unit) {
    Session.key()?.let { return onDone(it) }
    unlock(use = { id ->
        val key = vault.unlock(id, access)
        Session.open(key)
        onDone(key)
    }, onFail = onFail)
}
