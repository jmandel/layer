package dev.mandel.layer.pass

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import dev.mandel.layer.pass.core.passmobile.Passmobile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** core/pass through gomobile: runs in this process, so keys never reach the layer app. */
object GoCrypto : PassCrypto {
    override fun newIdentity(): ByteArray = Passmobile.newIdentity()
    override fun recipientOf(identity: ByteArray): String = Passmobile.recipientOf(identity)
    override fun fingerprint(recipient: String): String = Passmobile.fingerprint(recipient)
    override fun newVaultKey(): ByteArray = Passmobile.newVaultKey()
    override fun vaultId(key: ByteArray): String = Passmobile.vaultID(key)
    override fun sealedVault(sealed: String): String = Passmobile.sealedVault(sealed)
    override fun wrap(recipient: String, key: ByteArray): String = Passmobile.wrap(recipient, key)
    override fun unwrap(identity: ByteArray, blob: String): ByteArray = Passmobile.unwrap(identity, blob)
    override fun seal(key: ByteArray, id: String, text: ByteArray): String = Passmobile.seal(key, id, text)
    override fun open(key: ByteArray, id: String, sealed: String): ByteArray = Passmobile.open(key, id, sealed)
}

/**
 * This phone's pass identity: an age hybrid (ML-KEM-768 + X25519) keypair
 * from core/pass. The secret half is stored encrypted by an AES-256-GCM key
 * in the Android Keystore (StrongBox when available) that can only be used
 * right after a biometric or device-PIN prompt (timeout 0: one use per
 * prompt, through a CryptoObject). The public half and member id are plain.
 */
class Identity(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("pass", Context.MODE_PRIVATE)
    private val file = File(ctx.filesDir, "identity.wrapped")

    val exists get() = file.exists() && prefs.contains("member")
    val memberId: String get() = prefs.getString("member", null) ?: Vault.newId().also { prefs.edit().putString("member", it).apply() }
    val recipient: String get() = prefs.getString("recipient", "").orEmpty()

    /** Cipher for the setup prompt: encrypts a new identity once authenticated. */
    fun encryptCipher(): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(create = true)) }

    /** Cipher for the unlock prompt; throws KeyPermanentlyInvalidatedException if the key is gone. */
    fun decryptCipher(): Cipher {
        val blob = file.readBytes()
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, blob, 0, 12)) }
    }

    /** After the setup prompt: make the identity, store it encrypted, return its recipient. */
    fun create(authenticated: Cipher): String {
        val id = GoCrypto.newIdentity()
        try {
            val recipient = GoCrypto.recipientOf(id)
            file.writeBytes(authenticated.iv + authenticated.doFinal(id))
            prefs.edit().putString("member", memberId).putString("recipient", recipient).apply()
            return recipient
        } finally {
            id.fill(0)
        }
    }

    /** After the unlock prompt: the identity secret. Callers zero it after use. */
    fun open(authenticated: Cipher): ByteArray {
        val blob = file.readBytes()
        return authenticated.doFinal(blob, 12, blob.size - 12)
    }

    /** Forget this phone's identity (Wipe test vault, or a key the Keystore invalidated). */
    fun reset() {
        file.delete()
        prefs.edit().remove("member").remove("recipient").apply()
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS) }
    }

    private fun key(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create) { "This phone's Pass key is gone; set it up again" }
        fun gen(strongBox: Boolean): SecretKey {
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                // The device PIN also unlocks, so a new fingerprint adds no new
                // access; don't lock this phone out when one is enrolled.
                .setInvalidatedByBiometricEnrollment(false)
            if (strongBox && Build.VERSION.SDK_INT >= 28) spec.setIsStrongBoxBacked(true)
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec.build()) }.generateKey()
        }
        return try { gen(true) } catch (e: StrongBoxUnavailableException) { gen(false) }
    }

    companion object {
        private const val ALIAS = "pass-identity"
    }
}

/**
 * The unlocked vault key, held in this process for [WINDOW_MS] after the
 * last unlock (like Codes' 2 minutes), shared by the app and autofill.
 * Locking zeroes it. Screen-off locks too.
 */
object Session {
    const val WINDOW_MS = 2 * 60_000L
    private var key: ByteArray? = null
    private var until = 0L

    @Synchronized
    fun key(): ByteArray? {
        if (System.currentTimeMillis() > until) lock()
        return key
    }

    @Synchronized
    fun open(k: ByteArray) {
        if (key !== k) key?.fill(0)
        key = k
        until = System.currentTimeMillis() + WINDOW_MS
    }

    @Synchronized
    fun lock() {
        key?.fill(0)
        key = null
        until = 0
    }

    val unlocked get() = key() != null
}
