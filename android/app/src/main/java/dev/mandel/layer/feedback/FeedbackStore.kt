package dev.mandel.layer.feedback

import android.content.Context
import android.content.Intent
import android.util.Log
import dev.mandel.layer.FlushUrgency
import dev.mandel.layer.Layer
import dev.mandel.layer.client.feedback.LayerFeedback
import dev.mandel.layer.core.mobile.Mobile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

private const val TAG = "FeedbackStore"

/**
 * Feedback mailbox store backed by atomic file-per-report local storage under
 * `context.noBackupFilesDir/feedback_mailbox/` and authenticated `/v1/feedback` HTTP requests
 * via Go's `Node.feedbackRequest` (ZERO Layer KV writes for reports).
 *
 * Layer KV is used solely for `layer.feedback.key/mailbox` (woodear's age encryption recipient +
 * Ed25519 reply-verification public key): read and cached locally for offline use, and optionally
 * published once via explicit user confirmation ([publishMailboxKey]) using the phone's unlocked
 * Layer device key.
 */
object FeedbackStore {
    const val KEY_COLLECTION = FeedbackMailboxEngine.KEY_COLLECTION
    const val KEY_RECORD_ID = FeedbackMailboxEngine.KEY_RECORD_ID
    const val PREFS_NAME = "layer_feedback"
    const val KEY_SHAKE_ENABLED = "shake_feedback_enabled"
    const val MAX_LOCAL_ATTACHMENTS_BYTES = FeedbackMailboxEngine.MAX_LOCAL_ATTACHMENTS_BYTES

    val ALLOWED_ATTACHMENT_PACKAGES: Set<String> = FeedbackMailboxEngine.ALLOWED_ATTACHMENT_PACKAGES

    private val publishSyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)

    /** Emits whenever local feedback storage, outbox state, or `inbox_cache.json` changes. */
    val changes: SharedFlow<Unit> = _changes.asSharedFlow()

    @Volatile
    private var engineInstance: FeedbackMailboxEngine? = null

    private fun engine(context: Context): FeedbackMailboxEngine {
        engineInstance?.let { return it }
        return synchronized(this) {
            engineInstance ?: createDefaultEngine(context.applicationContext).also { engineInstance = it }
        }
    }

    private fun createDefaultEngine(app: Context): FeedbackMailboxEngine {
        val rootDir = File(app.noBackupFilesDir, "feedback_mailbox")
        val keySource = object : FeedbackKeySource {
            override fun readMailboxKeyJson(): String {
                Layer.init(app)
                if (!Layer.hasDevice || !Layer.joined) return ""
                return runCatching { Layer.node().get(KEY_COLLECTION, KEY_RECORD_ID).orEmpty() }
                    .getOrDefault("")
            }

            override fun writeMailboxKeyJson(rawJson: String) {
                Layer.init(app)
                check(Layer.hasDevice && Layer.joined) { "Layer isn't set up on this phone yet." }
                val node = Layer.node()
                node.set(KEY_COLLECTION, KEY_RECORD_ID, rawJson)
                node.flush()
            }
        }
        val transport = object : FeedbackTransport {
            override fun request(method: String, pathAndQuery: String, body: ByteArray?): FeedbackHttpResponse {
                Layer.init(app)
                check(Layer.hasDevice && Layer.joined) { "Layer isn't set up on this phone yet." }
                val peers = Layer.peers
                check(peers.isNotBlank()) { "No Layer peers configured." }
                val resp = Layer.node().feedbackRequest(peers, method, pathAndQuery, body)
                return FeedbackHttpResponse(
                    status = resp.status.toInt(),
                    body = resp.body.orEmpty(),
                    peer = resp.peer.orEmpty(),
                )
            }
        }
        val crypto = object : FeedbackCrypto {
            override fun generateReplyKey(): DeviceReplyKey {
                val raw = Mobile.feedbackGenerateReplyKey()
                val obj = JSONObject(raw)
                return DeviceReplyKey(
                    identity = obj.getString("identity"),
                    recipient = obj.getString("recipient"),
                )
            }

            override fun seal(recipient: String, plaintext: ByteArray): ByteArray =
                Mobile.feedbackSeal(recipient, plaintext)

            override fun unseal(identity: String, ciphertext: ByteArray): ByteArray =
                Mobile.feedbackUnseal(identity, ciphertext)

            override fun verifyReply(
                pubB64: String,
                id: String,
                status: String,
                repliedAt: Long,
                message: String,
                sigB64: String,
            ) {
                Mobile.feedbackVerifyReply(pubB64, id, status, repliedAt, message, sigB64)
            }
        }
        return FeedbackMailboxEngine(
            rootDir = rootDir,
            keySource = keySource,
            transport = transport,
            crypto = crypto,
            logger = { msg -> Log.w(TAG, msg) },
        )
    }

    internal fun emitChanged() {
        _changes.tryEmit(Unit)
    }

    // ---- Pure helpers ----

    fun isAttachmentAllowed(appPackage: String): Boolean =
        FeedbackMailboxEngine.isAttachmentAllowed(appPackage)

    /** Generates a chronologically sortable, globally unique feedback record ID (`^\d{13}-[0-9a-f]{8}$`). */
    fun newId(nowMs: Long = System.currentTimeMillis()): String =
        FeedbackMailboxEngine.newId(nowMs)

    /** Extracts the 13-digit millisecond timestamp prefix from a feedback record ID, or `0L`. */
    fun parseIdTimestampMs(id: String): Long =
        FeedbackMailboxEngine.parseIdTimestampMs(id)

    /** Encodes a [FeedbackItem] to its local JSON object. */
    fun encodeJson(item: FeedbackItem): JSONObject =
        FeedbackMailboxEngine.encodeLocalItemJson(item)

    /** Decodes a local [FeedbackItem] JSON object under record key [id]. */
    fun decodeJson(id: String, json: JSONObject): FeedbackItem =
        FeedbackMailboxEngine.decodeLocalItemJson(id, json)

    /** Sorts feedback items newest-first (deterministic tie-break on [FeedbackItem.id]). */
    fun sortNewestFirst(items: List<FeedbackItem>): List<FeedbackItem> =
        FeedbackMailboxEngine.sortNewestFirst(items)

    // ---- Local Shake preference ----

    /** Local preference for Shake-to-Feedback (default ON). Safe to read quickly from SharedPreferences. */
    fun isShakeEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SHAKE_ENABLED, true)

    /** Persists the local `shake_feedback_enabled` preference and invalidates listening processes. */
    fun setShakeEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SHAKE_ENABLED, enabled)
            .apply()
        context.applicationContext.sendBroadcast(
            Intent(LayerFeedback.ACTION_FEEDBACK_SETTING_CHANGED),
            LayerFeedback.ACCESS_PERMISSION,
        )
    }

    // ---- Mailbox status helpers ----

    /** Timestamp (epoch ms) of the last successful server inbox refresh, or `null` if never synced. */
    fun inboxLastSyncedMs(context: Context): Long? =
        engine(context).inboxLastSyncedMs()

    /** True if the mailbox public key (`layer.feedback.key/mailbox`) is synced or cached locally. */
    fun hasMailboxKey(context: Context): Boolean =
        engine(context).hasMailboxKey()

    /**
     * Validates [ageRecipient] and [replyPub] (including an age seal smoke test), writes the
     * public descriptor `{"version":1,"ageRecipient":...,"replyPub":...}` into Layer KV
     * (`layer.feedback.key/mailbox`) using this phone's unlocked device key, immediately updates
     * the local `mailbox_key.json` cache, and kicks off `Layer.syncNow()` +
     * [FeedbackSyncWorker.onLayerSyncSucceeded] so any `WAITING_KEY` reports seal and upload now.
     */
    suspend fun publishMailboxKey(
        context: Context,
        ageRecipient: String,
        replyPub: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val app = context.applicationContext
            Layer.init(app)
            check(Layer.hasDevice && Layer.joined) { "Layer isn't set up on this phone yet." }
            engine(app).publishMailboxKey(ageRecipient, replyPub)
            emitChanged()
            runCatching { app.contentResolver.notifyChange(Layer.uriFor(KEY_COLLECTION), null) }
            Layer.onChange(FlushUrgency.URGENT)
            // Seal & upload any WAITING_KEY reports immediately from the fresh local cache, and
            // kick off Layer.syncNow() + onLayerSyncSucceeded in the background to replicate KV.
            if (engine(app).hasPendingWork()) {
                FeedbackSyncWorker.enqueue(app)
                FeedbackSyncWorker.triggerImmediate(app)
            }
            publishSyncScope.launch {
                runCatching { Layer.syncNow() }
                runCatching { FeedbackSyncWorker.onLayerSyncSucceeded(app) }
            }
            Unit
        }
    }

    /** True if any non-failed outbox reports or delete/rmatt ops are waiting to be synced. */
    fun hasPendingWork(context: Context): Boolean =
        engine(context).hasPendingWork()

    // ---- Public store operations ----

    /**
     * Saves [item] (and optional [payload]) atomically to local storage + outbox off-main,
     * enqueues [FeedbackSyncWorker], and triggers an immediate background drain.
     */
    suspend fun submit(
        context: Context,
        item: FeedbackItem,
        payload: FeedbackAttachmentPayload? = null,
    ): Result<FeedbackItem> =
        withContext(Dispatchers.IO) {
            runCatching { submitBlocking(context, item, payload) }
        }

    /** Blocking IO helper for [submit]; callers must be off the main thread. */
    fun submitBlocking(
        context: Context,
        item: FeedbackItem,
        payload: FeedbackAttachmentPayload? = null,
    ): FeedbackItem {
        val app = context.applicationContext
        Layer.init(app)
        check(Layer.hasDevice && Layer.joined) { "Layer isn't set up on this phone yet." }
        val saved = engine(app).submit(item, payload)
        emitChanged()
        FeedbackSyncWorker.enqueue(app)
        FeedbackSyncWorker.triggerImmediate(app)
        return saved
    }

    /**
     * Returns the merged inbox view (pending outbox + local submitted archive + cached server
     * inbox), sorted newest-first, deriving [FeedbackDeliveryState.SENDING] live from
     * [FeedbackSyncWorker.inFlightIds].
     */
    suspend fun list(context: Context): Result<List<FeedbackItem>> =
        withContext(Dispatchers.IO) {
            runCatching { listBlocking(context) }
        }

    /** Blocking IO helper for [list]; callers must be off the main thread. */
    fun listBlocking(context: Context): List<FeedbackItem> {
        val app = context.applicationContext
        Layer.init(app)
        if (!Layer.hasDevice || !Layer.joined) return emptyList()
        return engine(app).list(inFlightIds = FeedbackSyncWorker.inFlightIds.value)
    }

    /**
     * Fetches `GET /v1/feedback`, verifies & unseals replies, updates `inbox_cache.json`,
     * and returns the merged list.
     */
    suspend fun refreshFromServer(context: Context): Result<List<FeedbackItem>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val app = context.applicationContext
                Layer.init(app)
                check(Layer.hasDevice && Layer.joined) { "Layer isn't set up on this phone yet." }
                engine(app).refreshFromServer()
                emitChanged()
                engine(app).list(inFlightIds = FeedbackSyncWorker.inFlightIds.value)
            }
        }

    /** Reads the local phone copy of debug attachments for [id] (for the viewer). */
    suspend fun readBlob(context: Context, id: String): Result<FeedbackAttachmentPayload?> =
        withContext(Dispatchers.IO) {
            runCatching { readBlobBlocking(context, id) }
        }

    /** Blocking IO helper for [readBlob]; callers must be off the main thread. */
    fun readBlobBlocking(context: Context, id: String): FeedbackAttachmentPayload? =
        engine(context).readLocalAttachment(id)

    /**
     * Immediately removes local attachment copies for [id], updates local metadata, and either
     * strips attachments from an unattempted outbox entry or queues `DELETE /v1/feedback/attachments`.
     */
    suspend fun removeAttachments(context: Context, id: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val app = context.applicationContext
                Layer.init(app)
                check(Layer.hasDevice && Layer.joined) { "Layer isn't set up on this phone yet." }
                engine(app).removeAttachments(id)
                emitChanged()
                FeedbackSyncWorker.enqueue(app)
                FeedbackSyncWorker.triggerImmediate(app)
                Unit
            }
        }

    /**
     * Deletes [id] immediately from the local view and queues `DELETE /v1/feedback?id=<id>` if
     * the item may already exist on the server.
     */
    suspend fun delete(context: Context, id: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val app = context.applicationContext
                Layer.init(app)
                check(Layer.hasDevice && Layer.joined) { "Layer isn't set up on this phone yet." }
                engine(app).delete(id)
                emitChanged()
                if (engine(app).hasPendingWork()) {
                    FeedbackSyncWorker.enqueue(app)
                    FeedbackSyncWorker.triggerImmediate(app)
                }
                Unit
            }
        }

    /** Drains queued ops and outbox entries, then refreshes `inbox_cache.json`. */
    suspend fun drainAndRefresh(
        context: Context,
        onInFlightChanged: (id: String, inFlight: Boolean) -> Unit = { _, _ -> },
    ): FeedbackDrainResult = withContext(Dispatchers.IO) {
        drainAndRefreshBlocking(context, onInFlightChanged)
    }

    /** Blocking drain + refresh used by [FeedbackSyncWorker]. */
    fun drainAndRefreshBlocking(
        context: Context,
        onInFlightChanged: (id: String, inFlight: Boolean) -> Unit = { _, _ -> },
    ): FeedbackDrainResult {
        val app = context.applicationContext
        val result = engine(app).drainAndRefresh(onInFlightChanged = onInFlightChanged)
        emitChanged()
        return result
    }
}
