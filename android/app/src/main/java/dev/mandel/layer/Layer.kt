package dev.mandel.layer

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dev.mandel.layer.core.mobile.Mobile
import dev.mandel.layer.core.mobile.Node
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val TAG = "Layer"

/**
 * The layer on this phone: the device key (wrapped by the Android Keystore),
 * the join config, the open Node, and when to sync with woodear.
 */
object Layer {
    private lateinit var ctx: Context
    private var node: Node? = null

    fun init(context: Context) {
        ctx = context.applicationContext
    }

    private val prefs get() = ctx.getSharedPreferences("layer", Context.MODE_PRIVATE)
    private val secretFile get() = File(ctx.filesDir, "device.key.wrapped")
    private val home get() = File(ctx.filesDir, "layer").apply { mkdirs() }.path

    val hasDevice get() = secretFile.exists()
    var pinned: String
        get() = prefs.getString("pinned", "") ?: ""
        private set(v) = prefs.edit().putString("pinned", v).apply()
    var peers: String
        get() = prefs.getString("peers", "") ?: ""
        private set(v) = prefs.edit().putString("peers", v).apply()
    val joined get() = pinned.isNotEmpty() && peers.isNotEmpty()

    fun createDevice(name: String) {
        check(!hasDevice) { "device already exists" }
        secretFile.writeBytes(KeyWrap.wrap(Mobile.newDeviceSecret(name)))
    }

    private fun secret(): ByteArray = KeyWrap.unwrap(secretFile.readBytes())

    fun card(): String = Mobile.deviceCard(secret())
    fun deviceId(): String = Mobile.deviceID(secret())

    /** Apply a layer://join?pinned=..&peers=.. link (no secrets in it). */
    fun applyJoin(pinned: String, peers: String) {
        this.pinned = pinned
        this.peers = peers
        synchronized(this) { node = null }
    }

    /** The open node; the first call fetches from woodear if the copy is empty. */
    @Synchronized
    fun node(): Node {
        node?.let { return it }
        check(hasDevice && joined) { "set up the device and join first" }
        return Mobile.openNode(home, secret(), pinned, peers).also { node = it }
    }

    val isOpen get() = node != null

    // ---- sync with woodear ----

    /** One sync attempt with the first reachable peer URL. Records the outcome. */
    fun syncNow(): Result<String> = runCatching {
        val n = node()
        n.flush()
        n.syncPeers(peers)
    }.also { r ->
        prefs.edit()
            .putLong("lastSyncAt", System.currentTimeMillis())
            .putString("lastSync", r.fold({ it }, { "error: ${it.message}" }))
            .apply()
        r.onFailure { Log.w(TAG, "sync failed", it) }
    }

    /** After a local change: write it locally soon, push to woodear ~5 s later. */
    fun onChange() {
        val req = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInitialDelay(5, TimeUnit.SECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("push", ExistingWorkPolicy.REPLACE, req)
    }

    /** Hourly safety-net sweep, only online and with battery not low. */
    fun schedulePeriodic() {
        val req = PeriodicWorkRequestBuilder<SyncWorker>(60, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresBatteryNotLow(true)
                    .build()
            ).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("sweep", ExistingPeriodicWorkPolicy.KEEP, req)
    }

    fun lastSync(): Pair<Long, String> = prefs.getLong("lastSyncAt", 0) to (prefs.getString("lastSync", "") ?: "")

    fun recordBt(result: String) {
        prefs.edit().putLong("lastBtAt", System.currentTimeMillis()).putString("lastBt", result).apply()
    }

    fun lastBt(): Pair<Long, String> = prefs.getLong("lastBtAt", 0) to (prefs.getString("lastBt", "") ?: "")

    fun status(): JSONObject = JSONObject(node().status())
}

/** AES-256-GCM key in the Android Keystore (StrongBox when available). */
object KeyWrap {
    private const val ALIAS = "layer-device-wrap"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        fun gen(strongBox: Boolean): SecretKey {
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
            if (strongBox && Build.VERSION.SDK_INT >= 28) spec.setIsStrongBoxBacked(true)
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                .apply { init(spec.build()) }.generateKey()
        }
        return try {
            gen(strongBox = true)
        } catch (e: StrongBoxUnavailableException) {
            gen(strongBox = false)
        }
    }

    fun wrap(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        return c.iv + c.doFinal(plain)
    }

    fun unwrap(blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob, 0, 12))
        return c.doFinal(blob, 12, blob.size - 12)
    }
}
