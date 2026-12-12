package dev.mandel.layer.pass

import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import javax.crypto.Cipher

/**
 * The two prompts Pass shows: setting up this phone (encrypt a new identity)
 * and unlocking the vault (decrypt the identity, unwrap the vault key). Both
 * go through BiometricPrompt with a CryptoObject, so the Keystore key works
 * only for that one authenticated operation.
 */
class Prompt(private val act: FragmentActivity, private val identity: Identity) {
    private var showing = false

    private fun show(title: String, subtitle: String, cipher: Cipher, onOk: (Cipher) -> Unit, onFail: (String) -> Unit) {
        if (showing) return
        showing = true
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title).setSubtitle(subtitle)
            .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
            .setConfirmationRequired(false)
            .build()
        BiometricPrompt(act, ContextCompat.getMainExecutor(act), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                showing = false
                val c = result.cryptoObject?.cipher ?: return onFail("No cipher from the prompt")
                runCatching { onOk(c) }.onFailure { onFail(it.message ?: it.toString()) }
            }

            override fun onAuthenticationError(code: Int, msg: CharSequence) {
                showing = false
                if (code != BiometricPrompt.ERROR_USER_CANCELED && code != BiometricPrompt.ERROR_NEGATIVE_BUTTON && code != BiometricPrompt.ERROR_CANCELED) onFail(msg.toString())
            }
        }).authenticate(info, BiometricPrompt.CryptoObject(cipher))
    }

    /** Make this phone's pass identity; [onDone] gets its public half. */
    fun setup(onDone: (String) -> Unit, onFail: (String) -> Unit) {
        val c = runCatching { identity.encryptCipher() }.getOrElse { return onFail(it.message ?: "$it") }
        show("Set up Pass on this phone", "Creates this phone's key for the TEST vault", c, { onDone(identity.create(it)) }, onFail)
    }

    /** Unwrap the vault key; it goes into [Session] and to [onDone]. */
    fun unlock(vault: Vault, access: Access, onDone: (ByteArray) -> Unit, onFail: (String) -> Unit) {
        Session.key()?.let { return onDone(it) }
        val c = try {
            identity.decryptCipher()
        } catch (e: KeyPermanentlyInvalidatedException) {
            identity.reset()
            return onFail("This phone's Pass key was invalidated. Set it up again and ask another device to allow it.")
        } catch (e: Exception) {
            return onFail(e.message ?: "$e")
        }
        show("Unlock Pass", "TEST VAULT", c, { cipher ->
            val id = identity.open(cipher)
            try {
                val key = vault.unlock(id, access)
                Session.open(key)
                onDone(key)
            } finally {
                id.fill(0)
            }
        }, onFail)
    }
}
