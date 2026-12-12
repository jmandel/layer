package dev.mandel.layer.totp

import android.content.Context
import dev.mandel.layer.vault.Identity
import dev.mandel.layer.vault.KeySession
import dev.mandel.layer.vault.VaultCrypto
import dev.mandel.layer.vault.VaultSpec
import dev.mandel.layer.vault.VaultTexts
import dev.mandel.layer.vault.core.vaultmobile.Vaultmobile

/** Codes' own vault (core/codes.Spec): wraps and members under "totp.", real data. Separate from Pass's. */
val CodesSpec = VaultSpec("codes", "totp.", test = false)

/** core/vault through gomobile, for Codes' vault, in this process (keys never reach the layer app). */
object GoCrypto : VaultCrypto {
    private const val N = "codes"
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

/** This phone's Codes identity, behind its own biometric-bound Keystore key. */
fun codesIdentity(ctx: Context) = Identity(ctx, GoCrypto, prefs = "codes-vault", file = "codes-identity.wrapped", alias = "codes-identity")

/**
 * Unlock lives with the process, not the activity, so unfolding, rotating
 * or a text-size change (which recreate the activity) don't ask again. The
 * key stays while Codes is in use; screen-off or two minutes away lock it
 * (MainActivity). [legacy]: unlocked by the plain screen prompt on a phone
 * that isn't in the vault (yet), which shows only names and any accounts not
 * sealed yet; no key.
 */
object CodesSession : KeySession(Long.MAX_VALUE) {
    @Volatile var legacy = false
    @Volatile var stoppedAt = 0L
    override fun lock() {
        super.lock()
        legacy = false
    }
}

val CodesTexts = VaultTexts(
    app = "Codes",
    setupPromptTitle = "Set up Codes on this phone",
    setupPromptSubtitle = "Creates this phone's key for the Codes vault",
    unlockPromptTitle = "Unlock Codes",
    unlockPromptSubtitle = "",
    setUpBody = "Each account's secret is sealed with the Codes vault key. Set up makes a key for this phone, protected by your fingerprint or PIN, then asks for access.",
    noVaultTitle = "Seal your codes",
    noVaultBody = "No Codes vault yet. Create it here: every account's secret is sealed with it, checked, and only then the unsealed copy removed. If your other phone already did this, wait for it to sync instead.",
    createLabel = "Create Codes vault",
    waitingBody = "Codes are sealed; this phone shows them once a device with access allows it. Open Codes there and check it shows this code:",
    removedBody = "This phone was removed from the Codes vault, or its request was denied, so it can't show codes.",
    allowWhat = "asks to show every code in Codes.",
    denyHint = "If you didn't just set up Codes on that device, deny.",
    devicesIntro = "Each can unwrap the Codes vault key and show codes; service names and logos are readable by Codes on every layer device.",
    removeBody = "It loses access, and the vault key is replaced: every account's secret is re-sealed and the other devices get the new key. Secrets it already opened stay known to it, as with any lost device: if the device is lost, reset 2FA on the accounts that matter.",
    created = "Created the Codes vault",
)
