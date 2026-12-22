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
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dev.mandel.layer.core.mobile.Mobile
import dev.mandel.layer.core.mobile.Node
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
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

    /**
     * This phone's public card and id. Remembered, because working them out
     * means unlocking the device key, which can take the security chip a second.
     */
    fun card(): String = public("card") { Mobile.deviceCard(secret()) }
    fun deviceId(): String = public("deviceId") { Mobile.deviceID(secret()) }

    private fun public(name: String, read: () -> String): String {
        val key = "$name@${secretFile.lastModified()}" // a new device key makes new ones
        prefs.getString(key, null)?.let { return it }
        return read().also { prefs.edit().putString(key, it).apply() }
    }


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
        val t = android.os.SystemClock.elapsedRealtime()
        val key = secret()
        val unlocked = android.os.SystemClock.elapsedRealtime()
        return Mobile.openNode(home, key, pinned, peers).also {
            node = it
            Log.i(TAG, "store open: key ${unlocked - t} ms, read ${android.os.SystemClock.elapsedRealtime() - unlocked} ms (${it.opened()})")
        }
    }

    val isOpen get() = node != null

    // ---- access control (core/access) ----

    /** This phone's access policy: namespaces, grants, requests, access log. Local, never synced. */
    val access: dev.mandel.layer.core.mobile.Access by lazy {
        Mobile.openAccess(File(ctx.filesDir, "access.json").path, ctx.packageName)
    }

    /** The layer app itself: may do anything (Trash across apps, devices). */
    val admin: String get() = ctx.packageName

    private val declared = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Reads [pkg]'s declared namespaces (manifest meta-data
     * "dev.mandel.layer.namespaces", comma-separated prefixes) into the policy,
     * again whenever the app is updated.
     */
    fun declareFrom(pkg: String) {
        if (pkg == admin) return
        val pm = ctx.packageManager
        val info = runCatching { pm.getPackageInfo(pkg, android.content.pm.PackageManager.GET_META_DATA) }.getOrNull() ?: return
        if (declared[pkg] == info.lastUpdateTime) return
        val ns = info.applicationInfo?.metaData?.getString(NAMESPACES_META).orEmpty()
        val refused = access.declare(pkg, ns)
        if (refused.isNotEmpty()) Log.w(TAG, "$pkg: refused namespaces $refused")
        declared[pkg] = info.lastUpdateTime
    }

    const val NAMESPACES_META = "dev.mandel.layer.namespaces"

    // ---- sync with woodear ----

    /** One sync attempt with the first reachable peer URL. Records the outcome. */
    fun syncNow(): Result<String> = runCatching {
        val n = node()
        n.flush()
        n.syncPeers(peers)
    }.also { r ->
        val now = System.currentTimeMillis()
        prefs.edit()
            .putLong("lastSyncAt", now)
            .putString("lastSync", r.fold({ it }, { "error: ${it.message}" }))
            .apply { if (r.isSuccess) putLong("lastOkAt", now) }
            .apply()
        r.onSuccess { Log.i(TAG, "synced: $it") }
        r.onFailure { Log.w(TAG, "sync failed", it) }
        if (r.isSuccess && now - prefs.getLong("trashSweptAt", 0) > 24 * 3600_000L) {
            prefs.edit().putLong("trashSweptAt", now).apply()
            runCatching { Trash.eraseExpired(now) }
        }
        if (r.isSuccess) {
            runCatching { dev.mandel.layer.feedback.FeedbackSyncWorker.onLayerSyncSucceeded(ctx) }
        }
        notifyChanged()
        ctx.contentResolver.notifyChange(uriFor(SYNC_STATUS), null)
    }

    // ---- telling apps their data changed ----

    fun uriFor(coll: String): Uri = Uri.parse("content://$AUTHORITY/$coll")

    /** Notify observers of each collection that other devices' changes touched. */
    fun notifyChanged() {
        val n = node ?: return
        val colls = runCatching { JSONArray(n.changed()) }.getOrNull() ?: return
        for (i in 0 until colls.length()) ctx.contentResolver.notifyChange(uriFor(colls.getString(i)), null)
    }

    // ---- syncing while an app is on screen ----

    /**
     * Apps call `watch` when they come on screen and again on user activity;
     * while a watch is live, sync every [WATCH_EVERY_MS]. A watch lapses after
     * its lease (2 min by default), so an app left open untouched, or one that
     * died without unwatching, stops costing anything.
     */
    private val watcher = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var watchUntil = 0L
    private var watchTask: ScheduledFuture<*>? = null

    @Synchronized
    fun watch(leaseMs: Long, syncNow: Boolean) {
        val until = System.currentTimeMillis() + leaseMs
        if (until > watchUntil) watchUntil = until
        if (watchTask == null || watchTask!!.isDone) {
            val first = if (syncNow) 0L else WATCH_EVERY_MS
            watchTask = watcher.scheduleWithFixedDelay({
                if (System.currentTimeMillis() > watchUntil) {
                    synchronized(this) { watchTask?.cancel(false); watchTask = null }
                } else if (joined) {
                    syncNow()
                }
            }, first, WATCH_EVERY_MS, TimeUnit.MILLISECONDS)
        } else if (syncNow) {
            watcher.execute { if (joined) syncNow() }
        }
    }

    @Synchronized
    fun unwatch() {
        watchUntil = 0
        watchTask?.cancel(false)
        watchTask = null
    }

    /** For apps' "offline" line: when sync last worked, and the last error if the latest attempt failed. */
    fun syncStatus(): JSONObject {
        val (at, last) = lastSync()
        return JSONObject()
            .put("lastOkAt", prefs.getLong("lastOkAt", 0))
            .put("lastAttemptAt", at)
            .put("error", if (last.startsWith("error:")) last.removePrefix("error: ") else JSONObject.NULL)
    }

    const val AUTHORITY = "dev.mandel.layer.provider"
    /** Pseudo-collection notified after every sync attempt, for apps' offline indicators. */
    const val SYNC_STATUS = "_sync"
    private const val WATCH_EVERY_MS = 15_000L
    private const val PUSH_AFTER_MS = 3_000L

    /**
     * After a local change:
     * - [FlushUrgency.URGENT] (default): push to woodear 3 s later from this process (batching
     *   a burst of writes), with a 60 s WorkManager fallback if offline or the process dies.
     * - [FlushUrgency.LAZY]: data is already flushed locally for instant cross-app visibility;
     *   do NOT wake the radio immediately — piggyback on the next URGENT sync, unmetered Wi-Fi
     *   sync, or periodic sweep.
     */
    @Synchronized
    fun onChange(urgency: FlushUrgency = FlushUrgency.URGENT) {
        flushCoordinator.onChange(urgency)
    }

    private val flushCoordinator = ChangeFlushCoordinator(
        scheduleUrgentPush = {
            pushTask?.cancel(false)
            pushTask = watcher.schedule({
                if (syncNow().isSuccess) {
                    val wm = WorkManager.getInstance(ctx)
                    wm.cancelUniqueWork("push")
                    wm.cancelUniqueWork("push_lazy")
                }
            }, PUSH_AFTER_MS, TimeUnit.MILLISECONDS)
        },
        enqueueUrgentFallback = {
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setInitialDelay(60, TimeUnit.SECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork("push", ExistingWorkPolicy.REPLACE, req)
        },
        enqueueLazyFlush = {
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setInitialDelay(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.UNMETERED)
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork("push_lazy", ExistingWorkPolicy.KEEP, req)
        },
        cancelLazyFlush = {
            WorkManager.getInstance(ctx).cancelUniqueWork("push_lazy")
        },
    )

    private var pushTask: ScheduledFuture<*>? = null

    internal const val SWEEP_WORK_NAME = "sweep"
    internal val SWEEP_WORK_POLICY = ExistingPeriodicWorkPolicy.UPDATE

    internal fun buildPeriodicSweepRequest(): PeriodicWorkRequest =
        PeriodicWorkRequestBuilder<SyncWorker>(24, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED)
                    .setRequiresCharging(true)
                    .setRequiresBatteryNotLow(true)
                    .build(),
            )
            .build()

    internal fun schedulePeriodic(
        enqueue: (String, ExistingPeriodicWorkPolicy, PeriodicWorkRequest) -> Unit,
    ) {
        enqueue(SWEEP_WORK_NAME, SWEEP_WORK_POLICY, buildPeriodicSweepRequest())
    }

    /** Daily safety-net sweep while charging on unmetered Wi-Fi with battery not low. */
    fun schedulePeriodic() {
        val wm = WorkManager.getInstance(ctx)
        schedulePeriodic { name, policy, req -> wm.enqueueUniquePeriodicWork(name, policy, req) }
    }

    fun lastSync(): Pair<Long, String> = prefs.getLong("lastSyncAt", 0) to (prefs.getString("lastSync", "") ?: "")

    fun recordBt(result: String) {
        prefs.edit().putLong("lastBtAt", System.currentTimeMillis()).putString("lastBt", result).apply()
    }

    fun lastBt(): Pair<Long, String> = prefs.getLong("lastBtAt", 0) to (prefs.getString("lastBt", "") ?: "")

    /**
     * Remembers the vault member ID written by a vault app on this phone for [prefix]
     * (e.g. `pass.` or `totp.`), so Layer recognizes this phone's own pending request.
     */
    fun recordLocalVaultMember(prefix: String, memberId: String) {
        if (prefix.isEmpty() || memberId.isEmpty()) return
        prefs.edit().putString("vault_member:$prefix", memberId).apply()
    }

    fun localVaultMember(prefix: String): String? =
        prefs.getString("vault_member:$prefix", null)?.takeIf { it.isNotBlank() }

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
