package dev.mandel.layer.vault

import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import javax.crypto.Cipher

/**
 * The two prompts an app with a vault shows: setting up this phone (encrypt
 * a new identity) and unlocking (decrypt the identity, unwrap the vault key).
 * Both go through BiometricPrompt with a CryptoObject, so the Keystore key
 * works only for that one authenticated operation.
 */
class Prompt(private val act: FragmentActivity, private val identity: Identity, private val texts: VaultTexts) {
    private var showing = false

    /**
     * One guard for every prompt this activity shows: a second BiometricPrompt
     * takes over the first one's callback (androidx keeps one per activity),
     * so the first's result would reach the wrong handler.
     */
    private fun show(title: String, subtitle: String, cipher: Cipher?, onOk: (Cipher?) -> Unit, onFail: (String) -> Unit, onCancel: () -> Unit) {
        if (showing) return
        showing = true
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title).setSubtitle(subtitle.ifEmpty { null })
            .setAllowedAuthenticators((if (cipher != null) BIOMETRIC_STRONG else BIOMETRIC_WEAK) or DEVICE_CREDENTIAL)
            .setConfirmationRequired(false)
            .build()
        val p = BiometricPrompt(act, ContextCompat.getMainExecutor(act), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                showing = false
                val c = result.cryptoObject?.cipher
                if (cipher != null && c == null) return onFail("No cipher from the prompt")
                runCatching { onOk(c) }.onFailure { onFail(it.message ?: it.toString()) }
            }

            override fun onAuthenticationError(code: Int, msg: CharSequence) {
                showing = false
                if (code != BiometricPrompt.ERROR_USER_CANCELED && code != BiometricPrompt.ERROR_NEGATIVE_BUTTON && code != BiometricPrompt.ERROR_CANCELED) onFail(msg.toString())
                else onCancel()
            }
        })
        if (cipher != null) p.authenticate(info, BiometricPrompt.CryptoObject(cipher)) else p.authenticate(info)
    }

    /**
     * The plain screen prompt (no key), for a phone with no identity yet;
     * Codes shows names and any accounts not sealed yet after it.
     */
    fun plain(onOk: () -> Unit, onFail: (String) -> Unit, onCancel: () -> Unit) =
        show(texts.unlockPromptTitle, texts.unlockPromptSubtitle, null, { onOk() }, onFail, onCancel)

    /** Make this phone's identity; [onDone] gets its public half. */
    fun setup(onDone: (String) -> Unit, onFail: (String) -> Unit) {
        val c = runCatching { identity.encryptCipher() }.getOrElse { return onFail(it.message ?: "$it") }
        show(texts.setupPromptTitle, texts.setupPromptSubtitle, c, { onDone(identity.create(it!!)) }, onFail, {})
    }

    /**
     * Unlock: decrypt this phone's identity and hand it to [use], which
     * unwraps what it needs; the identity is zeroed afterwards.
     */
    fun unlock(use: (ByteArray) -> Unit, onFail: (String) -> Unit, onCancel: () -> Unit = {}) {
        if (showing) return // don't start a Keystore operation for a prompt that won't show
        val c = try {
            identity.decryptCipher()
        } catch (e: KeyPermanentlyInvalidatedException) {
            identity.reset()
            return onFail("This phone's ${texts.app} key was invalidated. Set it up again and ask another device to allow it.")
        } catch (e: Exception) {
            return onFail(e.message ?: "$e")
        }
        show(texts.unlockPromptTitle, texts.unlockPromptSubtitle, c, { cipher ->
            val id = identity.open(cipher!!)
            try {
                use(id)
            } finally {
                id.fill(0)
            }
        }, onFail, onCancel)
    }
}
