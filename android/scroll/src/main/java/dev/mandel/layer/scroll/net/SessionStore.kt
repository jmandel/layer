package dev.mandel.layer.scroll.net

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.mandel.layer.scroll.model.BlueskySession
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/**
 * Stores Bluesky ATProto session tokens encrypted at rest under a non-exportable
 * Android Keystore AES-256-GCM key (per-device, never synced to Layer).
 */
class SessionStore(context: Context) {
    private val file by lazy { File(context.filesDir, "bsky_session.enc") }

    @Synchronized
    fun load(): BlueskySession? {
        if (!file.exists()) return null
        return runCatching {
            val raw = file.readBytes()
            if (raw.size < 28) return null
            val iv = raw.copyOfRange(0, 12)
            val ct = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            val json = JSONObject(String(cipher.doFinal(ct), Charsets.UTF_8))
            val did = json.optString("did")
            val access = json.optString("accessJwt")
            val refresh = json.optString("refreshJwt")
            if (did.isBlank() || access.isBlank() || refresh.isBlank()) return null
            BlueskySession(
                did = did,
                handle = json.optString("handle"),
                pds = json.optString("pds").ifBlank { DEFAULT_PDS },
                accessJwt = access,
                refreshJwt = refresh,
            )
        }.getOrNull()
    }

    @Synchronized
    fun save(session: BlueskySession) {
        val payload = JSONObject().apply {
            put("did", session.did)
            put("handle", session.handle)
            put("pds", session.pds)
            put("accessJwt", session.accessJwt)
            put("refreshJwt", session.refreshJwt)
        }.toString().toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(payload)
        val out = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, out, 0, iv.size)
        System.arraycopy(ct, 0, out, iv.size, ct.size)
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(out)
        if (!tmp.renameTo(file)) {
            file.writeBytes(out)
            tmp.delete()
        }
    }

    @Synchronized
    fun clear() {
        file.delete()
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    companion object {
        const val DEFAULT_PDS = "https://bsky.social"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "dev.mandel.layer.scroll.bsky_session_v1"
    }
}
