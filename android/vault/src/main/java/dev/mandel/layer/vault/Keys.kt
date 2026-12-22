package dev.mandel.layer.vault

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * This phone's identity for one vault: an age hybrid (ML-KEM-768 + X25519)
 * keypair from core/vault. The secret half is stored encrypted by an
 * AES-256-GCM key in the Android Keystore (StrongBox when available) that
 * can only be used right after a biometric or device-PIN prompt (timeout 0:
 * one use per prompt, through a CryptoObject). The public half and member id
 * are plain. [prefs], [file] and [alias] name where it lives (each app keeps
 * its own; Pass's are "pass", "identity.wrapped", "pass-identity").
 */
class Identity(ctx: Context, private val crypto: VaultCrypto, prefs: String, file: String, private val alias: String) {
    private val prefs = ctx.getSharedPreferences(prefs, Context.MODE_PRIVATE)
    private val file = File(ctx.filesDir, file)

    val exists get() = file.exists() && prefs.contains("member")
    val memberId: String get() = prefs.getString("member", null) ?: Membership.newId().also { prefs.edit().putString("member", it).apply() }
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
        val id = crypto.newIdentity()
        try {
            val recipient = crypto.recipientOf(id)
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

    /** Pin an approved member's recipient locally (never synced over the layer). */
    fun pinRecipient(member: String, recipient: String) {
        if (member.isNotBlank() && recipient.isNotBlank()) {
            prefs.edit().putString("pin.$member", recipient).apply()
        }
    }

    /** Locally pinned member recipients, always including this device's own identity when present. */
    fun pinnedRecipients(): Map<String, String> {
        val out = mutableMapOf<String, String>()
        for ((k, v) in prefs.all) {
            if (k.startsWith("pin.") && v is String && v.isNotBlank()) {
                out[k.removePrefix("pin.")] = v
            }
        }
        val mine = recipient
        if (exists && mine.isNotBlank()) {
            out[memberId] = mine
        }
        return out
    }

    /** Forget this phone's identity (a wipe, or a key the Keystore invalidated). */
    fun reset() {
        file.delete()
        val editor = prefs.edit().remove("member").remove("recipient")
        for (k in prefs.all.keys) {
            if (k.startsWith("pin.")) editor.remove(k)
        }
        editor.apply()
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias) }
    }

    private fun key(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create) { "This phone's key is gone; set it up again" }
        fun gen(strongBox: Boolean): SecretKey {
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                // The device PIN also unlocks, so a new fingerprint adds no new
                // access; don't lock this phone out when one is enrolled.
                .setInvalidatedByBiometricEnrollment(false)
            if (strongBox) spec.setIsStrongBoxBacked(true)
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec.build()) }.generateKey()
        }
        return try { gen(true) } catch (e: StrongBoxUnavailableException) { gen(false) }
    }
}

/**
 * An unlocked vault key held in this process (so rotating, unfolding or a
 * text-size change don't ask again) for [windowMs] after the last unlock.
 * Locking zeroes it. Each app has one (Pass: 2 minutes from the prompt,
 * shared with autofill; Codes: until screen-off or 2 minutes away).
 */
open class KeySession(private val windowMs: Long) {
    private var key: ByteArray? = null
    private var until = 0L

    /**
     * The key, or null once the window has closed. Expiry only drops the key
     * ([clear]); it doesn't call [lock], which apps extend (Codes' lock also
     * ends its plain screen unlock, and reading the key must never do that).
     */
    @Synchronized
    fun key(): ByteArray? {
        if (key != null && System.currentTimeMillis() > until) clear()
        return key
    }

    private fun clear() {
        key?.fill(0)
        key = null
        until = 0
    }

    @Synchronized
    fun open(k: ByteArray) {
        if (key !== k) key?.fill(0)
        key = k
        val now = System.currentTimeMillis()
        until = if (windowMs > Long.MAX_VALUE - now) Long.MAX_VALUE else now + windowMs
    }

    @Synchronized
    open fun lock() = clear()

    val unlocked get() = key() != null
}
