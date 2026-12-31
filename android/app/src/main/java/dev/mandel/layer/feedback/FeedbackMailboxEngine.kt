package dev.mandel.layer.feedback

import androidx.compose.runtime.Immutable
import dev.mandel.layer.client.feedback.CapturePolicy
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Delivery lifecycle of one feedback item in the phone's local outbox / mailbox view. */
enum class FeedbackDeliveryState {
    /** Currently uploading via [FeedbackSyncWorker]. Derived dynamically; NEVER persisted. */
    SENDING,

    /** Sealed into canonical wire bytes locally; waiting for network / next drain. */
    QUEUED_OFFLINE,

    /** Saved locally; waiting for `layer.feedback.key/mailbox` to sync from Layer KV before sealing. */
    WAITING_KEY,

    /** Server permanently rejected the submission (`409`, `413`, `422`, `400`); see [FeedbackItem.syncError]. */
    FAILED,

    /** Confirmed on server (or synced from server inbox). */
    SENT,
}

/**
 * One user feedback item merged from local submission archive, pending outbox, and server inbox cache.
 *
 * When the item exists on the server, the server owns [status], [reply], [repliedAtMs],
 * [resolvedAtMs], [serverHasAttachments], and [attachmentsEvicted]. Local storage supplies
 * [text], [appName], [appVersion], [screen], [folded], [dark], [att], and [blobPresent]
 * (whether a local attachment copy exists on this phone for the viewer).
 */
@Immutable
data class FeedbackItem(
    val id: String,
    val appName: String,
    val appPackage: String,
    val appVersion: String,
    val screen: String,
    val folded: Boolean,
    val dark: Boolean,
    val text: String,
    val status: String = STATUS_OPEN,
    val createdAtMs: Long,
    val reply: String? = null,
    val resolvedAtMs: Long? = null,
    val repliedAtMs: Long? = null,
    val att: FeedbackAttachmentSummary? = null,
    val blobPresent: Boolean = false,
    val serverHasAttachments: Boolean = false,
    val attachmentsEvicted: Boolean = false,
    val serverAttBytes: Long = 0L,
    val deliveryState: FeedbackDeliveryState = FeedbackDeliveryState.SENT,
    val syncError: String? = null,
    val deviceId: String = "",
    val receivedAtMs: Long? = null,
    val updatedAtMs: Long? = null,
) {
    val isResolved: Boolean get() = status.equals(STATUS_RESOLVED, ignoreCase = true)

    companion object {
        const val STATUS_OPEN = "open"
        const val STATUS_RESOLVED = "resolved"
    }
}

/** Source (and optional publisher) for the mailbox public key (`layer.feedback.key` / `mailbox`) in Layer KV. */
interface FeedbackKeySource {
    /** Returns the raw JSON of `layer.feedback.key/mailbox`, or empty string if not yet synced. */
    fun readMailboxKeyJson(): String

    /**
     * Writes the public key descriptor JSON to `layer.feedback.key/mailbox` in Layer KV and flushes
     * locally. Read-only test doubles may rely on the default unsupported implementation.
     */
    @Throws(Exception::class)
    fun writeMailboxKeyJson(rawJson: String) {
        throw UnsupportedOperationException("Mailbox key publishing is not supported by this key source.")
    }
}

/** HTTP response returned by [FeedbackTransport]. */
data class FeedbackHttpResponse(
    val status: Int,
    val body: String,
    val peer: String = "",
)

/** Authenticated HTTP transport for `/v1/feedback` (implemented via `Node.feedbackRequest`). */
interface FeedbackTransport {
    @Throws(Exception::class)
    fun request(method: String, pathAndQuery: String, body: ByteArray? = null): FeedbackHttpResponse
}

/** Per-device X25519 age keypair for receiving sealed replies from woodear. */
data class DeviceReplyKey(
    val identity: String,
    val recipient: String,
)

/** Mailbox public key published once in Layer KV (`layer.feedback.key/mailbox`). */
@Immutable
data class FeedbackMailboxKey(
    val ageRecipient: String,
    val replyPub: String,
    val version: Int = 1,
) {
    /** Short human-verifiable preview of the age encryption key, e.g. `age1abcdef12…xyz789`. */
    fun ageFingerprint(): String = shortFingerprint(ageRecipient, prefixLen = 12, suffixLen = 6)

    /** Short human-verifiable preview of the Ed25519 reply-signing key, e.g. `AbCd1234…wXyZ90`. */
    fun replyPubFingerprint(): String = shortFingerprint(replyPub, prefixLen = 8, suffixLen = 6)

    /** Canonical Layer KV descriptor JSON (`{"version":1,"ageRecipient":...,"replyPub":...}`). */
    fun toDescriptorJson(): String = JSONObject()
        .put("version", version)
        .put("ageRecipient", ageRecipient)
        .put("replyPub", replyPub)
        .toString()

    companion object {
        const val PREFIX_V1 = "layer-feedback-key:v1:"
        const val ED25519_PUBLIC_KEY_BYTES = 32

        /**
         * Parses a mailbox public key descriptor from either:
         * - JSON (e.g. stdout of `layer feedback init`, ignoring extra fields like `keyPath`):
         *   `{"ageRecipient":"age1...","replyPub":"..."}`, or
         * - Compact token form: `layer-feedback-key:v1:<ageRecipient>:<replyPub>`.
         *
         * Validates `age1...` prefix (no whitespace) and that `replyPub` decodes via Base64 to
         * exactly 32 raw Ed25519 public key bytes. Returns `null` if malformed.
         */
        fun parseDescriptor(raw: String): FeedbackMailboxKey? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val candidate = when {
                trimmed.startsWith("{") -> {
                    val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
                    if (obj.has("version") && !obj.isNull("version")) {
                        val ver = runCatching { obj.getInt("version") }.getOrNull() ?: return null
                        if (ver != 1) return null
                    }
                    val ageRecipient = obj.optString("ageRecipient", "").trim()
                    val replyPub = obj.optString("replyPub", "").trim()
                    Triple(1, ageRecipient, replyPub)
                }
                trimmed.startsWith(PREFIX_V1) -> {
                    val rest = trimmed.removePrefix(PREFIX_V1)
                    val colon = rest.indexOf(':')
                    if (colon <= 0 || colon >= rest.length - 1) return null
                    val ageRecipient = rest.substring(0, colon).trim()
                    val replyPub = rest.substring(colon + 1).trim()
                    if (':' in replyPub) return null
                    Triple(1, ageRecipient, replyPub)
                }
                else -> return null
            }
            val (version, ageRecipient, replyPub) = candidate
            return validateAndBuild(
                ageRecipient = ageRecipient,
                replyPub = replyPub,
                version = version,
            ).getOrNull()
        }

        /**
         * Validates [ageRecipient] (`age1...`, non-blank, no whitespace) and [replyPub] (valid
         * standard Base64 decoding to exactly 32 raw Ed25519 public key bytes), returning a
         * canonicalized [FeedbackMailboxKey] or a failure with a clear reason.
         */
        fun validateAndBuild(
            ageRecipient: String,
            replyPub: String,
            version: Int = 1,
        ): Result<FeedbackMailboxKey> = runCatching {
            require(version == 1) { "Unsupported mailbox key version: $version" }
            val cleanAge = ageRecipient.trim()
            val cleanReply = replyPub.trim()
            require(cleanAge.isNotEmpty() && cleanAge.startsWith("age1") && cleanAge.length > 4) {
                "Encryption key must start with \"age1\"."
            }
            require(cleanAge.none { it.isWhitespace() }) {
                "Encryption key must not contain whitespace."
            }
            require(cleanReply.isNotEmpty() && cleanReply.none { it.isWhitespace() }) {
                "Signing key is required."
            }
            val decoded = runCatching { Base64.getDecoder().decode(cleanReply) }.getOrElse {
                throw IllegalArgumentException("Signing key is not valid Base64.", it)
            }
            require(decoded.size == ED25519_PUBLIC_KEY_BYTES) {
                "Signing key must decode to $ED25519_PUBLIC_KEY_BYTES bytes (got ${decoded.size})."
            }
            val canonicalReply = Base64.getEncoder().encodeToString(decoded)
            FeedbackMailboxKey(
                ageRecipient = cleanAge,
                replyPub = canonicalReply,
                version = version,
            )
        }

        private fun shortFingerprint(value: String, prefixLen: Int, suffixLen: Int): String {
            val s = value.trim()
            if (s.length <= prefixLen + suffixLen + 1) return s
            return "${s.take(prefixLen)}…${s.takeLast(suffixLen)}"
        }
    }
}

typealias MailboxPublicKey = FeedbackMailboxKey

/** Age + Ed25519 crypto primitives backed by `dev.mandel.layer.core.mobile.Mobile`. */
interface FeedbackCrypto {
    @Throws(Exception::class)
    fun generateReplyKey(): DeviceReplyKey

    @Throws(Exception::class)
    fun seal(recipient: String, plaintext: ByteArray): ByteArray

    @Throws(Exception::class)
    fun unseal(identity: String, ciphertext: ByteArray): ByteArray

    @Throws(Exception::class)
    fun verifyReply(
        pubB64: String,
        id: String,
        status: String,
        repliedAt: Long,
        message: String,
        sigB64: String,
    )
}

/** Outcome of one [FeedbackMailboxEngine.drainAndRefresh] pass. */
data class FeedbackDrainResult(
    val uploadedCount: Int = 0,
    val opsCompletedCount: Int = 0,
    val refreshed: Boolean = false,
    val shouldRetry: Boolean = false,
    val waitingForKey: Boolean = false,
    val permanentErrors: Int = 0,
)

/**
 * Pure JVM + filesystem feedback mailbox engine.
 *
 * Manages atomic file-per-report local storage under [rootDir] (`noBackupFilesDir/feedback_mailbox/`):
 * - `reply_key.json` (0600): per-device X25519 age keypair for decrypting woodear replies
 * - `mailbox_key.json` (0600): cached `layer.feedback.key/mailbox` public key descriptor
 * - `local_items/<id>.json` (0600): local readable copy of reports submitted on this phone
 * - `local_attachments/<id>.json` (0600): local viewer copy of attachments (2 MiB FIFO cap)
 * - `outbox/<id>.json` (0600): canonical sealed wire bytes + SHA-256 (or `pendingSeal` before key sync)
 * - `ops/del-<id>.json` (0600): queued `DELETE /v1/feedback?id=<id>` ops
 * - `ops/rmatt-<id>.json` (0600): queued `DELETE /v1/feedback/attachments?id=<id>` ops
 * - `inbox_cache.json` (0600): last `GET /v1/feedback` response with verified decrypted replies + `fetchedAtMs`
 */
internal class FeedbackMailboxEngine(
    private val rootDir: File,
    private val keySource: FeedbackKeySource,
    private val transport: FeedbackTransport,
    private val crypto: FeedbackCrypto,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val maxLocalAttachmentsBytes: Long = MAX_LOCAL_ATTACHMENTS_BYTES,
    private val logger: (String) -> Unit = {},
) {
    private val ioLock = Any()
    private val drainLock = ReentrantLock()

    private val localItemsDir get() = File(rootDir, "local_items")
    private val localAttachmentsDir get() = File(rootDir, "local_attachments")
    private val outboxDir get() = File(rootDir, "outbox")
    private val opsDir get() = File(rootDir, "ops")
    private val replyKeyFile get() = File(rootDir, "reply_key.json")
    private val mailboxKeyFile get() = File(rootDir, "mailbox_key.json")
    private val inboxCacheFile get() = File(rootDir, "inbox_cache.json")

    private fun localItemFile(id: String): File {
        requireSafeId(id)
        return File(localItemsDir, "$id.json")
    }

    private fun localAttachmentFile(id: String): File {
        requireSafeId(id)
        return File(localAttachmentsDir, "$id.json")
    }

    private fun outboxFile(id: String): File {
        requireSafeId(id)
        return File(outboxDir, "$id.json")
    }

    private fun deleteOpFile(id: String): File {
        requireSafeId(id)
        return File(opsDir, "del-$id.json")
    }

    private fun rmAttOpFile(id: String): File {
        requireSafeId(id)
        return File(opsDir, "rmatt-$id.json")
    }

    /** Returns `true` if a valid mailbox public key is available (from KV or local cache). */
    fun hasMailboxKey(): Boolean = synchronized(ioLock) { resolveMailboxPublicKeyLocked() != null }

    /**
     * Validates [ageRecipient] and [replyPub], smoke-tests sealing 1 byte with [crypto], writes
     * the canonical descriptor to Layer KV via [keySource], and atomically refreshes the local
     * `mailbox_key.json` cache so any `WAITING_KEY` reports can seal immediately.
     */
    fun publishMailboxKey(ageRecipient: String, replyPub: String): FeedbackMailboxKey {
        val validated = FeedbackMailboxKey.validateAndBuild(
            ageRecipient = ageRecipient,
            replyPub = replyPub,
            version = 1,
        ).getOrThrow()

        // Smoke-test the age recipient using the real/injected age sealer before writing anything.
        val smoke = runCatching { crypto.seal(validated.ageRecipient, byteArrayOf(0)) }.getOrElse { err ->
            throw IllegalArgumentException("Encryption key failed validation: ${err.message}", err)
        }
        require(smoke.isNotEmpty()) { "Encryption key smoke test returned empty ciphertext." }

        val json = validated.toDescriptorJson()
        synchronized(ioLock) {
            keySource.writeMailboxKeyJson(json)
            writeFileAtomic(mailboxKeyFile, json.toByteArray(StandardCharsets.UTF_8), ownerOnly = true)
        }
        return validated
    }

    /** Returns `true` if there are any non-failed outbox items or queued delete/rmatt ops. */
    fun hasPendingWork(): Boolean = synchronized(ioLock) {
        val hasOps = opsDir.listFiles()?.any { it.isFile && it.name.endsWith(".json") } == true
        if (hasOps) return@synchronized true
        readAllOutboxLocked().any { it.permanentError == null }
    }

    /** Timestamp (epoch ms) of the last successful [refreshFromServer], or `null` if never synced. */
    fun inboxLastSyncedMs(): Long? = synchronized(ioLock) {
        readInboxCacheLocked()?.fetchedAtMs?.takeIf { it > 0L }
    }

    /**
     * Submits [item] and optional [payload] locally and queues it for delivery.
     *
     * - Enforces Wall 4/5 strict allowlist: attachments are refused unless `item.appPackage` is in
     *   [ALLOWED_ATTACHMENT_PACKAGES].
     * - Saves local readable copy (`local_items/<id>.json` + optional `local_attachments/<id>.json`).
     * - If the mailbox public key is available, seals ONCE into canonical `wireBytes` + `sha256`
     *   and writes `outbox/<id>.json` atomically.
     * - If the mailbox public key is not yet synced, writes `outbox/<id>.json` with
     *   `pendingSeal = true` so [drainAndRefresh] seals it once the key arrives.
     */
    fun submit(
        item: FeedbackItem,
        payload: FeedbackAttachmentPayload? = null,
        nowMs: Long = clock(),
    ): FeedbackItem = synchronized(ioLock) {
        requireSafeId(item.id)
        val createdAt = if (item.createdAtMs > 0L) item.createdAtMs else nowMs.coerceAtLeast(1L)
        val allowedAtt = isAttachmentAllowed(item.appPackage)
        var finalItem = item.copy(
            createdAtMs = createdAt,
            status = item.status.ifBlank { FeedbackItem.STATUS_OPEN },
            att = if (allowedAtt) item.att else null,
            blobPresent = false,
            serverHasAttachments = false,
            attachmentsEvicted = false,
            syncError = null,
        )

        var encodedAttPair: Pair<JSONObject, FeedbackAttachmentSummary>? = null
        if (allowedAtt && payload != null && !payload.isEmpty) {
            encodedAttPair = runCatching { FeedbackAttachments.encodeBlobPayload(payload) }.getOrNull()
            if (encodedAttPair != null) {
                val blobRecord = JSONObject().put("payload", encodedAttPair.first).toString()
                val wroteLocalAtt = runCatching {
                    writeFileAtomic(localAttachmentFile(finalItem.id), blobRecord.toByteArray(StandardCharsets.UTF_8), ownerOnly = true)
                    true
                }.getOrDefault(false)
                if (wroteLocalAtt) {
                    finalItem = finalItem.copy(att = encodedAttPair.second, blobPresent = true)
                } else {
                    encodedAttPair = null
                    finalItem = finalItem.copy(att = null, blobPresent = false)
                }
            } else {
                finalItem = finalItem.copy(att = null, blobPresent = false)
            }
        } else {
            // Text-only or disallowed package: never claim an attachment summary.
            finalItem = finalItem.copy(att = null, blobPresent = false)
        }

        // Persist local readable copy first so offline viewing works immediately.
        writeLocalItemLocked(finalItem)

        val mailboxKey = resolveMailboxPublicKeyLocked()
        val outboxEntry = if (mailboxKey != null) {
            val replyKey = ensureReplyKeyLocked()
            val sealed = sealWireRequest(
                item = finalItem,
                attachmentJson = encodedAttPair?.first,
                mailboxKey = mailboxKey,
                replyKey = replyKey,
            )
            OutboxEntry(
                id = finalItem.id,
                pendingSeal = false,
                hasAttachments = sealed.hasAttachments,
                sha256 = sealed.sha256,
                wireBytesB64 = Base64.getEncoder().encodeToString(sealed.wireBytes),
                attemptedUpload = false,
                permanentError = null,
                createdAtMs = createdAt,
            )
        } else {
            OutboxEntry(
                id = finalItem.id,
                pendingSeal = true,
                hasAttachments = finalItem.blobPresent,
                sha256 = "",
                wireBytesB64 = "",
                attemptedUpload = false,
                permanentError = null,
                createdAtMs = createdAt,
            )
        }
        writeOutboxLocked(outboxEntry)

        // Bound local attachment cache (excluding pendingSeal items so offline captures aren't lost).
        if (finalItem.blobPresent) {
            runCatching { sweepLocalAttachmentsLocked() }
        }

        finalItem.copy(
            deliveryState = if (outboxEntry.pendingSeal) {
                FeedbackDeliveryState.WAITING_KEY
            } else {
                FeedbackDeliveryState.QUEUED_OFFLINE
            },
        )
    }

    /** Reads the local copy of debug attachments for [id] (for the viewer), or `null` if absent. */
    fun readLocalAttachment(id: String): FeedbackAttachmentPayload? = synchronized(ioLock) {
        if (!isSafeId(id)) return@synchronized null
        val file = localAttachmentFile(id)
        if (!file.isFile) return@synchronized null
        val raw = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return@synchronized null
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return@synchronized null
        val payloadObj = root.optJSONObject("payload") ?: return@synchronized null
        FeedbackAttachments.decodeBlobPayload(payloadObj)
    }

    /**
     * Deletes [id] immediately from the local view.
     *
     * If the item was never uploaded (still `pendingSeal` or `!attemptedUpload`), removes local
     * files only. Otherwise also queues `ops/del-<id>.json` so `DELETE /v1/feedback?id=<id>` is
     * retried until the server returns `204` or `410`.
     */
    fun delete(id: String, nowMs: Long = clock()) = synchronized(ioLock) {
        requireSafeId(id)
        val outbox = readOutboxLocked(id)
        val neverUploaded = outbox != null && (outbox.pendingSeal || !outbox.attemptedUpload) &&
            readInboxCacheLocked()?.items?.none { it.id == id } != false

        outboxFile(id).delete()
        localItemFile(id).delete()
        localAttachmentFile(id).delete()
        rmAttOpFile(id).delete()

        if (!neverUploaded) {
            val op = JSONObject()
                .put("type", "delete")
                .put("id", id)
                .put("createdAtMs", nowMs)
            writeFileAtomic(deleteOpFile(id), op.toString().toByteArray(StandardCharsets.UTF_8), ownerOnly = true)
        }

        // Also prune from inbox cache so it vanishes cleanly.
        val cache = readInboxCacheLocked()
        if (cache != null && cache.items.any { it.id == id }) {
            writeInboxCacheLocked(cache.copy(items = cache.items.filterNot { it.id == id }))
        }
    }

    /**
     * Removes attachments for [id] immediately locally, and updates/queues server removal:
     * - Always deletes `local_attachments/<id>.json` and clears `att` on `local_items/<id>.json`.
     * - If the item is still in `outbox/` and has NOT been attempted (`pendingSeal || !attemptedUpload`),
     *   rebuilds/re-seals the outbox entry without attachments so attachments are never uploaded.
     * - Otherwise (already uploaded or upload was already attempted), preserves existing outbox
     *   `wireBytes` (for SHA-256 idempotency) and queues `ops/rmatt-<id>.json` for
     *   `DELETE /v1/feedback/attachments?id=<id>`.
     */
    fun removeAttachments(id: String, nowMs: Long = clock()) = synchronized(ioLock) {
        requireSafeId(id)
        localAttachmentFile(id).delete()

        val existingLocal = readLocalItemLocked(id)
        val updatedLocal = existingLocal?.copy(att = null, blobPresent = false)
        if (updatedLocal != null) {
            writeLocalItemLocked(updatedLocal)
        }

        val outbox = readOutboxLocked(id)
        when {
            outbox != null && outbox.pendingSeal -> {
                writeOutboxLocked(outbox.copy(hasAttachments = false))
            }
            outbox != null && !outbox.attemptedUpload && updatedLocal != null -> {
                val mailboxKey = resolveMailboxPublicKeyLocked()
                if (mailboxKey != null) {
                    val replyKey = ensureReplyKeyLocked()
                    val sealed = sealWireRequest(
                        item = updatedLocal,
                        attachmentJson = null,
                        mailboxKey = mailboxKey,
                        replyKey = replyKey,
                    )
                    writeOutboxLocked(
                        outbox.copy(
                            pendingSeal = false,
                            hasAttachments = false,
                            sha256 = sealed.sha256,
                            wireBytesB64 = Base64.getEncoder().encodeToString(sealed.wireBytes),
                            permanentError = null,
                        ),
                    )
                } else {
                    writeOutboxLocked(
                        outbox.copy(
                            pendingSeal = true,
                            hasAttachments = false,
                            sha256 = "",
                            wireBytesB64 = "",
                            permanentError = null,
                        ),
                    )
                }
            }
            else -> {
                val op = JSONObject()
                    .put("type", "remove_attachments")
                    .put("id", id)
                    .put("createdAtMs", nowMs)
                writeFileAtomic(rmAttOpFile(id), op.toString().toByteArray(StandardCharsets.UTF_8), ownerOnly = true)
            }
        }

        // Update cached server view optimistically so UI hides attachments right away.
        val cache = readInboxCacheLocked()
        if (cache != null && cache.items.any { it.id == id }) {
            val updated = cache.items.map {
                if (it.id == id) it.copy(hasAttachments = false, attBytes = 0L) else it
            }
            writeInboxCacheLocked(cache.copy(items = updated))
        }
    }

    /**
     * Merges pending outbox items, local submitted archive, and `inbox_cache.json` by ID.
     *
     * - Excludes any ID with a pending `ops/del-<id>.json`.
     * - Derives [FeedbackDeliveryState.SENDING] dynamically from [inFlightIds] (never persisted).
     * - Server owns `status`, `reply`, `repliedAtMs`, `resolvedAtMs`, `attachmentsEvicted`,
     *   and `serverHasAttachments` whenever a server record exists.
     */
    fun list(inFlightIds: Set<String> = emptySet()): List<FeedbackItem> = synchronized(ioLock) {
        val pendingDeletes = readOpIdsLocked("del-")
        val pendingRmAtts = readOpIdsLocked("rmatt-")
        val localItems = readAllLocalItemsLocked().associateBy { it.id }
        val outboxItems = readAllOutboxLocked().associateBy { it.id }
        val serverItems = readInboxCacheLocked()?.items.orEmpty().associateBy { it.id }
        val localAttIds = localAttachmentsDir.listFiles()
            ?.mapNotNull { f -> if (f.isFile && f.name.endsWith(".json")) f.name.removeSuffix(".json") else null }
            ?.toHashSet()
            .orEmpty()

        val allIds = LinkedHashSet<String>()
        allIds.addAll(localItems.keys)
        allIds.addAll(outboxItems.keys)
        allIds.addAll(serverItems.keys)
        allIds.removeAll(pendingDeletes)

        val merged = ArrayList<FeedbackItem>(allIds.size)
        for (id in allIds) {
            val local = localItems[id]
            val outbox = outboxItems[id]
            val server = serverItems[id]

            val deliveryState: FeedbackDeliveryState
            val syncError: String?
            if (outbox != null) {
                when {
                    outbox.permanentError != null -> {
                        deliveryState = FeedbackDeliveryState.FAILED
                        syncError = outbox.permanentError
                    }
                    id in inFlightIds -> {
                        deliveryState = FeedbackDeliveryState.SENDING
                        syncError = null
                    }
                    outbox.pendingSeal -> {
                        deliveryState = FeedbackDeliveryState.WAITING_KEY
                        syncError = null
                    }
                    else -> {
                        deliveryState = FeedbackDeliveryState.QUEUED_OFFLINE
                        syncError = null
                    }
                }
            } else {
                deliveryState = FeedbackDeliveryState.SENT
                syncError = null
            }

            val appPackage = local?.appPackage?.ifBlank { server?.appPackage.orEmpty() }
                ?: server?.appPackage.orEmpty()
            val appName = local?.appName?.ifBlank { fallbackAppName(appPackage) }
                ?: fallbackAppName(appPackage)
            val status = server?.status?.ifBlank { FeedbackItem.STATUS_OPEN }
                ?: local?.status?.ifBlank { FeedbackItem.STATUS_OPEN }
                ?: FeedbackItem.STATUS_OPEN
            val reply = if (server != null) server.reply else local?.reply
            val repliedAtMs = server?.repliedAtMs?.takeIf { it > 0L }
            val resolvedAtMs = if (status.equals(FeedbackItem.STATUS_RESOLVED, ignoreCase = true)) {
                repliedAtMs ?: server?.updatedAtMs?.takeIf { it > 0L } ?: local?.resolvedAtMs
            } else {
                null
            }
            val rmPending = id in pendingRmAtts
            val blobPresent = !rmPending && (id in localAttIds)
            val att = if (rmPending) null else local?.att
            val serverHasAttachments = if (rmPending) false else (server?.hasAttachments ?: false)
            val createdAtMs = local?.createdAtMs?.takeIf { it > 0L }
                ?: server?.createdAtMs?.takeIf { it > 0L }
                ?: outbox?.createdAtMs?.takeIf { it > 0L }
                ?: parseIdTimestampMs(id)

            merged.add(
                FeedbackItem(
                    id = id,
                    appName = appName,
                    appPackage = appPackage,
                    appVersion = local?.appVersion.orEmpty(),
                    screen = local?.screen.orEmpty(),
                    folded = local?.folded ?: false,
                    dark = local?.dark ?: false,
                    text = local?.text.orEmpty(),
                    status = status,
                    createdAtMs = createdAtMs,
                    reply = reply,
                    resolvedAtMs = resolvedAtMs,
                    repliedAtMs = repliedAtMs,
                    att = att,
                    blobPresent = blobPresent,
                    serverHasAttachments = serverHasAttachments,
                    attachmentsEvicted = server?.attachmentsEvicted ?: false,
                    serverAttBytes = if (rmPending) 0L else (server?.attBytes ?: 0L),
                    deliveryState = deliveryState,
                    syncError = syncError,
                    deviceId = server?.deviceId.orEmpty(),
                    receivedAtMs = server?.receivedAtMs?.takeIf { it > 0L },
                    updatedAtMs = server?.updatedAtMs?.takeIf { it > 0L },
                ),
            )
        }
        sortNewestFirst(merged)
    }

    /**
     * Fetches `GET /v1/feedback`, unseals and Ed25519-verifies any `sealedReply` payloads
     * (rejecting forged or mismatched-ID replies), and atomically persists `inbox_cache.json`.
     */
    fun refreshFromServer(nowMs: Long = clock()): List<FeedbackItem> {
        val resp = transport.request("GET", "/v1/feedback", null)
        if (resp.status != 200) {
            throw FeedbackHttpException(resp.status, "GET /v1/feedback failed with HTTP ${resp.status}")
        }
        val root = runCatching { JSONObject(resp.body) }.getOrNull()
            ?: throw IllegalStateException("GET /v1/feedback returned non-JSON body")
        val itemsArr = root.optJSONArray("items")
            ?: throw IllegalStateException("GET /v1/feedback missing items array")

        val replyKey = synchronized(ioLock) { readReplyKeyLocked() }
        val mailboxKey = synchronized(ioLock) { resolveMailboxPublicKeyLocked() }

        val parsed = ArrayList<CachedServerItem>(itemsArr.length())
        for (i in 0 until itemsArr.length()) {
            val obj = itemsArr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").trim()
            if (id.isEmpty() || !isSafeId(id)) continue

            var status = obj.optString("status", FeedbackItem.STATUS_OPEN).ifBlank { FeedbackItem.STATUS_OPEN }
            var repliedAtMs = obj.optLong("repliedAt", 0L)
            var verifiedReply: String? = null

            val sealedReplyB64 = obj.optString("sealedReply", "").trim()
            if (sealedReplyB64.isNotEmpty()) {
                val verified = verifyAndUnsealReply(
                    expectedId = id,
                    sealedReplyB64 = sealedReplyB64,
                    replyKey = replyKey,
                    mailboxKey = mailboxKey,
                )
                if (verified != null) {
                    verifiedReply = verified.message.takeIf { it.isNotEmpty() }
                    if (verified.status.isNotBlank()) status = verified.status
                    if (verified.repliedAt > 0L) repliedAtMs = verified.repliedAt
                }
            }

            parsed.add(
                CachedServerItem(
                    id = id,
                    appPackage = obj.optString("appPackage", ""),
                    deviceId = obj.optString("deviceId", ""),
                    createdAtMs = obj.optLong("createdAt", 0L),
                    receivedAtMs = obj.optLong("receivedAt", 0L),
                    updatedAtMs = obj.optLong("updatedAt", 0L),
                    status = status,
                    repliedAtMs = repliedAtMs,
                    reply = verifiedReply,
                    hasAttachments = obj.optBoolean("hasAttachments", false),
                    attachmentsEvicted = obj.optBoolean("attachmentsEvicted", false),
                    attBytes = obj.optLong("attBytes", 0L),
                    sha256 = obj.optString("sha256", ""),
                ),
            )
        }

        synchronized(ioLock) {
            writeInboxCacheLocked(InboxCache(fetchedAtMs = nowMs, items = parsed))
            runCatching { sweepLocalAttachmentsLocked() }
        }
        return list()
    }

    /**
     * Drains pending delete ops, seals any `pendingSeal` outbox entries if the mailbox key is now
     * available, uploads pending outbox entries with exact-byte SHA-256 idempotency, drains
     * `removeAttachments` ops, and refreshes `inbox_cache.json`.
     *
     * Serialized via [drainLock] so concurrent triggers never double-send. Network I/O never
     * holds [ioLock].
     */
    fun drainAndRefresh(
        onInFlightChanged: (id: String, inFlight: Boolean) -> Unit = { _, _ -> },
        refreshInbox: Boolean = true,
    ): FeedbackDrainResult = drainLock.withLock {
        var uploadedCount = 0
        var opsCompletedCount = 0
        var shouldRetry = false
        var waitingForKey = false
        var permanentErrors = 0

        // 1. Drain pending DELETE /v1/feedback?id=<id> ops first.
        val deleteIds = synchronized(ioLock) { readOpIdsLocked("del-").sorted() }
        for (id in deleteIds) {
            val encodedId = URLEncoder.encode(id, StandardCharsets.UTF_8.name())
            val resp = runCatching { transport.request("DELETE", "/v1/feedback?id=$encodedId", null) }
                .getOrElse {
                    shouldRetry = true
                    continue
                }
            val cleared = when (resp.status) {
                204 -> resp.body.isBlank()
                410 -> isMatchingIdJsonObject(resp.body, id)
                else -> false
            }
            if (cleared) {
                synchronized(ioLock) { deleteOpFile(id).delete() }
                opsCompletedCount++
            } else {
                // 400 (captive portal / proxy), 401, 404 (unconfigured peer), 5xx -> retry
                shouldRetry = true
            }
        }

        // 2. Seal any pendingSeal outbox entries now if mailbox key has arrived.
        val outboxEntries = synchronized(ioLock) {
            val mailboxKey = resolveMailboxPublicKeyLocked()
            val all = readAllOutboxLocked()
                .sortedWith(compareBy<OutboxEntry> { it.createdAtMs }.thenBy { it.id })
            val ready = ArrayList<OutboxEntry>(all.size)
            for (entry in all) {
                if (entry.permanentError != null) {
                    permanentErrors++
                    continue
                }
                if (!entry.pendingSeal) {
                    ready.add(entry)
                    continue
                }
                if (mailboxKey == null) {
                    waitingForKey = true
                    shouldRetry = true
                    continue
                }
                val localItem = readLocalItemLocked(entry.id)
                if (localItem == null) {
                    // Orphaned outbox entry whose local item was removed.
                    outboxFile(entry.id).delete()
                    continue
                }
                val attJson = if (entry.hasAttachments && isAttachmentAllowed(localItem.appPackage)) {
                    readRawAttachmentPayloadJsonLocked(entry.id)
                } else {
                    null
                }
                val sealedResult = runCatching {
                    val replyKey = ensureReplyKeyLocked()
                    sealWireRequest(
                        item = localItem,
                        attachmentJson = attJson,
                        mailboxKey = mailboxKey,
                        replyKey = replyKey,
                    )
                }.getOrElse { err ->
                    logger("Failed to seal pending feedback ${entry.id}: ${err.message}")
                    shouldRetry = true
                    continue
                }
                val updated = entry.copy(
                    pendingSeal = false,
                    hasAttachments = sealedResult.hasAttachments,
                    sha256 = sealedResult.sha256,
                    wireBytesB64 = Base64.getEncoder().encodeToString(sealedResult.wireBytes),
                )
                writeOutboxLocked(updated)
                ready.add(updated)
            }
            ready
        }

        // 3. Upload sealed outbox entries (exact stored wireBytes for Blocking #4 idempotency).
        for (snapshot in outboxEntries) {
            val current = synchronized(ioLock) {
                val fresh = readOutboxLocked(snapshot.id) ?: return@synchronized null
                if (fresh.permanentError != null || fresh.pendingSeal) return@synchronized null
                if (!fresh.attemptedUpload) {
                    val marked = fresh.copy(attemptedUpload = true)
                    writeOutboxLocked(marked)
                    marked
                } else {
                    fresh
                }
            } ?: continue

            val wireBytes = runCatching { Base64.getDecoder().decode(current.wireBytesB64) }.getOrNull()
            if (wireBytes == null || wireBytes.isEmpty()) {
                synchronized(ioLock) {
                    writeOutboxLocked(current.copy(permanentError = "Corrupt queued feedback payload"))
                }
                permanentErrors++
                continue
            }

            onInFlightChanged(current.id, true)
            val resp = try {
                transport.request("POST", "/v1/feedback", wireBytes)
            } catch (e: Exception) {
                shouldRetry = true
                null
            } finally {
                onInFlightChanged(current.id, false)
            }

            if (resp == null) continue

            synchronized(ioLock) {
                // Re-check that the user didn't delete the entry while upload was in flight.
                val stillPresent = readOutboxLocked(current.id) ?: return@synchronized
                when (resp.status) {
                    200, 201 -> {
                        if (isConfirmedSubmitResponse(resp.body, stillPresent.id, stillPresent.sha256)) {
                            outboxFile(stillPresent.id).delete()
                            uploadedCount++
                        } else {
                            // Never clear outbox on generic 200 (captive-portal protection!).
                            logger("POST /v1/feedback ${stillPresent.id} returned ${resp.status} without matching id+sha256")
                            shouldRetry = true
                        }
                    }
                    410 -> {
                        if (isMatchingIdJsonObject(resp.body, stillPresent.id)) {
                            // Deleted / tombstoned on server: clear outbox and local copy.
                            outboxFile(stillPresent.id).delete()
                            localItemFile(stillPresent.id).delete()
                            localAttachmentFile(stillPresent.id).delete()
                            rmAttOpFile(stillPresent.id).delete()
                            uploadedCount++
                        } else {
                            logger("POST /v1/feedback ${stillPresent.id} returned 410 without matching id")
                            shouldRetry = true
                        }
                    }
                    409, 413, 422, 400 -> {
                        val msg = permanentErrorMessage(resp.status, resp.body)
                        writeOutboxLocked(stillPresent.copy(permanentError = msg))
                        permanentErrors++
                    }
                    else -> {
                        // 401, 404, 507, 5xx -> retain outbox and retry.
                        shouldRetry = true
                    }
                }
            }
        }

        // 4. Drain pending DELETE /v1/feedback/attachments?id=<id> ops (only once outbox POST cleared).
        val rmAttIds = synchronized(ioLock) { readOpIdsLocked("rmatt-").sorted() }
        for (id in rmAttIds) {
            val blockedByOutbox = synchronized(ioLock) {
                val ob = readOutboxLocked(id)
                ob != null && ob.permanentError == null
            }
            if (blockedByOutbox) {
                shouldRetry = true
                continue
            }
            val encodedId = URLEncoder.encode(id, StandardCharsets.UTF_8.name())
            val resp = runCatching { transport.request("DELETE", "/v1/feedback/attachments?id=$encodedId", null) }
                .getOrElse {
                    shouldRetry = true
                    continue
                }
            val cleared = when (resp.status) {
                200, 404, 410 -> isMatchingIdJsonObject(resp.body, id)
                else -> false
            }
            if (cleared) {
                synchronized(ioLock) { rmAttOpFile(id).delete() }
                opsCompletedCount++
            } else {
                shouldRetry = true
            }
        }

        // 5. Refresh inbox metadata + verified replies from server.
        var refreshed = false
        if (refreshInbox) {
            runCatching {
                refreshFromServer()
                refreshed = true
            }.onFailure {
                // Keep cached inbox; only mark retry if there was pending work or refresh was needed.
                if (hasPendingWork()) shouldRetry = true
            }
        }

        FeedbackDrainResult(
            uploadedCount = uploadedCount,
            opsCompletedCount = opsCompletedCount,
            refreshed = refreshed,
            shouldRetry = shouldRetry,
            waitingForKey = waitingForKey,
            permanentErrors = permanentErrors,
        )
    }

    // -----------------------------------------------------------------------------------------
    // Crypto sealing & reply verification
    // -----------------------------------------------------------------------------------------

    private data class SealedWireRequest(
        val wireBytes: ByteArray,
        val sha256: String,
        val hasAttachments: Boolean,
    )

    private fun sealWireRequest(
        item: FeedbackItem,
        attachmentJson: JSONObject?,
        mailboxKey: MailboxPublicKey,
        replyKey: DeviceReplyKey,
    ): SealedWireRequest {
        val createdAt = item.createdAtMs.coerceAtLeast(1L)
        val allowed = isAttachmentAllowed(item.appPackage)
        val effectiveAttJson = if (allowed) attachmentJson else null

        val decryptedReport = JSONObject().apply {
            put("id", item.id)
            put("appPackage", item.appPackage)
            put("appName", item.appName)
            put("appVersion", item.appVersion)
            put("screen", item.screen)
            put("folded", item.folded)
            put("dark", item.dark)
            put("title", "")
            put("body", item.text)
            put("text", item.text)
            put("createdAt", createdAt)
            put("replyRecipient", replyKey.recipient)
            if (allowed && effectiveAttJson != null) {
                item.att?.takeIf { !it.isEmpty }?.let { put("att", it.encodeJson()) }
            }
        }
        val reportCiphertext = crypto.seal(
            mailboxKey.ageRecipient,
            decryptedReport.toString().toByteArray(StandardCharsets.UTF_8),
        )
        val sealedReportB64 = Base64.getEncoder().encodeToString(reportCiphertext)

        var sealedAttachmentsB64: String? = null
        var attMetaObj: JSONObject? = null
        if (effectiveAttJson != null) {
            val built = buildDecryptedAttachments(item.appPackage, effectiveAttJson)
            if (built != null) {
                val attCiphertext = crypto.seal(
                    mailboxKey.ageRecipient,
                    built.first.toString().toByteArray(StandardCharsets.UTF_8),
                )
                sealedAttachmentsB64 = Base64.getEncoder().encodeToString(attCiphertext)
                attMetaObj = built.second
            }
        }

        val hasAtt = sealedAttachmentsB64 != null
        val submitReq = JSONObject().apply {
            put("id", item.id)
            put("appPackage", item.appPackage)
            put("createdAt", createdAt)
            put("hasAttachments", hasAtt)
            if (hasAtt && attMetaObj != null) {
                put("attMeta", attMetaObj)
            }
            put("sealedReport", sealedReportB64)
            if (hasAtt) {
                put("sealedAttachments", sealedAttachmentsB64)
            }
        }
        val wireBytes = submitReq.toString().toByteArray(StandardCharsets.UTF_8)
        return SealedWireRequest(
            wireBytes = wireBytes,
            sha256 = sha256Hex(wireBytes),
            hasAttachments = hasAtt,
        )
    }

    /**
     * Converts the internal `FeedbackAttachments` blob JSON (`shot`, `state`, `log`) into Wave 1's
     * `DecryptedAttachments` schema (`appPackage`, `screenshotB64`, `shotWidth`, `shotHeight`,
     * `state`, `log`) and matching unencrypted `attMeta` byte-size hints.
     */
    private fun buildDecryptedAttachments(
        appPackage: String,
        blobPayload: JSONObject,
    ): Pair<JSONObject, JSONObject>? {
        val out = JSONObject().put("appPackage", appPackage)
        val meta = JSONObject()
        var hasAny = false

        blobPayload.optJSONObject("shot")?.let { shot ->
            val b64 = shot.optString("b64", "")
            val w = shot.optInt("w", 0)
            val h = shot.optInt("h", 0)
            if (b64.isNotEmpty() && w > 0 && h > 0) {
                val rawLen = runCatching { Base64.getDecoder().decode(b64).size }.getOrDefault(0)
                if (rawLen > 0) {
                    out.put("screenshotB64", b64)
                    out.put("shotWidth", w)
                    out.put("shotHeight", h)
                    meta.put("shotBytes", rawLen)
                    hasAny = true
                }
            }
        }

        blobPayload.optJSONObject("state")?.let { state ->
            if (state.length() > 0) {
                out.put("state", state)
                meta.put("stateBytes", state.toString().toByteArray(StandardCharsets.UTF_8).size)
                hasAny = true
            }
        }

        if (blobPayload.has("log") && !blobPayload.isNull("log")) {
            val log = blobPayload.optString("log", "")
            if (log.isNotBlank()) {
                out.put("log", log)
                meta.put("logBytes", log.toByteArray(StandardCharsets.UTF_8).size)
                hasAny = true
            }
        }

        return if (hasAny) out to meta else null
    }

    private data class VerifiedReply(
        val id: String,
        val status: String,
        val message: String,
        val repliedAt: Long,
    )

    private fun verifyAndUnsealReply(
        expectedId: String,
        sealedReplyB64: String,
        replyKey: DeviceReplyKey?,
        mailboxKey: MailboxPublicKey?,
    ): VerifiedReply? {
        if (replyKey == null) {
            logger("Skipping sealedReply for $expectedId: no local reply_key.json")
            return null
        }
        if (mailboxKey == null || mailboxKey.replyPub.isBlank()) {
            logger("Skipping sealedReply for $expectedId: mailbox replyPub unavailable")
            return null
        }
        val ciphertext = runCatching { Base64.getDecoder().decode(sealedReplyB64) }.getOrElse {
            logger("Invalid base64 sealedReply for $expectedId")
            return null
        }
        val plaintext = runCatching { crypto.unseal(replyKey.identity, ciphertext) }.getOrElse {
            // Normal when a report was submitted from another phone with a different reply key.
            logger("Could not unseal sealedReply for $expectedId: ${it.message}")
            return null
        }
        val obj = runCatching { JSONObject(String(plaintext, StandardCharsets.UTF_8)) }.getOrElse {
            logger("Invalid JSON inside sealedReply for $expectedId")
            return null
        }
        val id = obj.optString("id", "")
        val status = obj.optString("status", "")
        val message = obj.optString("message", "")
        val repliedAt = obj.optLong("repliedAt", 0L)
        val sig = obj.optString("sig", "")
        if (id != expectedId) {
            logger("Rejecting forged sealedReply for $expectedId: inner id=$id mismatch")
            return null
        }
        if (sig.isBlank()) {
            logger("Rejecting unsigned sealedReply for $expectedId")
            return null
        }
        return try {
            crypto.verifyReply(mailboxKey.replyPub, id, status, repliedAt, message, sig)
            VerifiedReply(id = id, status = status, message = message, repliedAt = repliedAt)
        } catch (e: Exception) {
            logger("Rejecting forged sealedReply for $expectedId: signature verification failed (${e.message})")
            null
        }
    }

    // -----------------------------------------------------------------------------------------
    // Key management (reply_key.json + mailbox_key.json)
    // -----------------------------------------------------------------------------------------

    private fun ensureReplyKeyLocked(): DeviceReplyKey {
        readReplyKeyLocked()?.let { return it }
        val generated = crypto.generateReplyKey()
        require(generated.identity.isNotBlank() && generated.recipient.isNotBlank()) {
            "generateReplyKey returned blank key"
        }
        val json = JSONObject()
            .put("identity", generated.identity)
            .put("recipient", generated.recipient)
            .toString()
        writeFileAtomic(replyKeyFile, json.toByteArray(StandardCharsets.UTF_8), ownerOnly = true)
        return generated
    }

    private fun readReplyKeyLocked(): DeviceReplyKey? {
        if (!replyKeyFile.isFile) return null
        val obj = runCatching { JSONObject(replyKeyFile.readText(StandardCharsets.UTF_8)) }.getOrNull() ?: return null
        val identity = obj.optString("identity", "").trim()
        val recipient = obj.optString("recipient", "").trim()
        if (identity.isEmpty() || recipient.isEmpty()) return null
        return DeviceReplyKey(identity = identity, recipient = recipient)
    }

    /**
     * Reads `layer.feedback.key/mailbox` from [keySource] (read-only KV), refreshing the cached
     * `mailbox_key.json` whenever KV has an updated key; falls back to cached `mailbox_key.json`
     * when offline / KV doesn't have the key yet.
     */
    private fun resolveMailboxPublicKeyLocked(): MailboxPublicKey? {
        val kvRaw = runCatching { keySource.readMailboxKeyJson() }.getOrDefault("")
        val kvKey = parseMailboxPublicKey(kvRaw)
        val cached = readCachedMailboxKeyLocked()
        if (kvKey != null) {
            if (kvKey != cached) {
                val json = JSONObject()
                    .put("version", kvKey.version)
                    .put("ageRecipient", kvKey.ageRecipient)
                    .put("replyPub", kvKey.replyPub)
                    .toString()
                runCatching {
                    writeFileAtomic(mailboxKeyFile, json.toByteArray(StandardCharsets.UTF_8), ownerOnly = true)
                }
            }
            return kvKey
        }
        return cached
    }

    private fun readCachedMailboxKeyLocked(): MailboxPublicKey? {
        if (!mailboxKeyFile.isFile) return null
        val raw = runCatching { mailboxKeyFile.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        return parseMailboxPublicKey(raw)
    }

    // -----------------------------------------------------------------------------------------
    // Local file persistence (atomic temp + fsync + rename)
    // -----------------------------------------------------------------------------------------

    private data class OutboxEntry(
        val id: String,
        val pendingSeal: Boolean,
        val hasAttachments: Boolean,
        val sha256: String,
        val wireBytesB64: String,
        val attemptedUpload: Boolean,
        val permanentError: String?,
        val createdAtMs: Long,
    )

    private data class CachedServerItem(
        val id: String,
        val appPackage: String,
        val deviceId: String,
        val createdAtMs: Long,
        val receivedAtMs: Long,
        val updatedAtMs: Long,
        val status: String,
        val repliedAtMs: Long,
        val reply: String?,
        val hasAttachments: Boolean,
        val attachmentsEvicted: Boolean,
        val attBytes: Long,
        val sha256: String,
    )

    private data class InboxCache(
        val fetchedAtMs: Long,
        val items: List<CachedServerItem>,
    )

    private fun writeLocalItemLocked(item: FeedbackItem) {
        val json = encodeLocalItemJson(item).toString()
        writeFileAtomic(localItemFile(item.id), json.toByteArray(StandardCharsets.UTF_8), ownerOnly = true)
    }

    private fun readLocalItemLocked(id: String): FeedbackItem? {
        val file = localItemFile(id)
        if (!file.isFile) return null
        val raw = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        return runCatching { decodeLocalItemJson(id, JSONObject(raw)) }.getOrNull()
    }

    private fun readAllLocalItemsLocked(): List<FeedbackItem> {
        val files = localItemsDir.listFiles() ?: return emptyList()
        val out = ArrayList<FeedbackItem>(files.size)
        for (f in files) {
            if (!f.isFile || !f.name.endsWith(".json") || f.name.startsWith(".")) continue
            val id = f.name.removeSuffix(".json")
            if (!isSafeId(id)) continue
            readLocalItemLocked(id)?.let(out::add)
        }
        return out
    }

    private fun readRawAttachmentPayloadJsonLocked(id: String): JSONObject? {
        val file = localAttachmentFile(id)
        if (!file.isFile) return null
        val raw = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return root.optJSONObject("payload")
    }

    private fun writeOutboxLocked(entry: OutboxEntry) {
        val obj = JSONObject().apply {
            put("id", entry.id)
            put("pendingSeal", entry.pendingSeal)
            put("hasAttachments", entry.hasAttachments)
            put("sha256", entry.sha256)
            put("wireBytesB64", entry.wireBytesB64)
            put("attemptedUpload", entry.attemptedUpload)
            if (entry.permanentError != null) put("permanentError", entry.permanentError)
            put("createdAtMs", entry.createdAtMs)
        }
        writeFileAtomic(outboxFile(entry.id), obj.toString().toByteArray(StandardCharsets.UTF_8), ownerOnly = true)
    }

    private fun readOutboxLocked(id: String): OutboxEntry? {
        val file = outboxFile(id)
        if (!file.isFile) return null
        val obj = runCatching { JSONObject(file.readText(StandardCharsets.UTF_8)) }.getOrNull() ?: return null
        val err = if (obj.has("permanentError") && !obj.isNull("permanentError")) {
            obj.optString("permanentError").takeIf { it.isNotEmpty() }
        } else {
            null
        }
        return OutboxEntry(
            id = obj.optString("id", id).ifBlank { id },
            pendingSeal = obj.optBoolean("pendingSeal", false),
            hasAttachments = obj.optBoolean("hasAttachments", false),
            sha256 = obj.optString("sha256", ""),
            wireBytesB64 = obj.optString("wireBytesB64", ""),
            attemptedUpload = obj.optBoolean("attemptedUpload", false),
            permanentError = err,
            createdAtMs = obj.optLong("createdAtMs", parseIdTimestampMs(id)),
        )
    }

    private fun readAllOutboxLocked(): List<OutboxEntry> {
        val files = outboxDir.listFiles() ?: return emptyList()
        val out = ArrayList<OutboxEntry>(files.size)
        for (f in files) {
            if (!f.isFile || !f.name.endsWith(".json") || f.name.startsWith(".")) continue
            val id = f.name.removeSuffix(".json")
            if (!isSafeId(id)) continue
            readOutboxLocked(id)?.let(out::add)
        }
        return out
    }

    private fun readOpIdsLocked(prefix: String): Set<String> {
        val files = opsDir.listFiles() ?: return emptySet()
        val ids = LinkedHashSet<String>()
        for (f in files) {
            if (!f.isFile || !f.name.startsWith(prefix) || !f.name.endsWith(".json")) continue
            val id = f.name.removePrefix(prefix).removeSuffix(".json")
            if (isSafeId(id)) ids.add(id)
        }
        return ids
    }

    private fun writeInboxCacheLocked(cache: InboxCache) {
        val arr = JSONArray()
        for (it in cache.items) {
            arr.put(
                JSONObject().apply {
                    put("id", it.id)
                    put("appPackage", it.appPackage)
                    put("deviceId", it.deviceId)
                    put("createdAtMs", it.createdAtMs)
                    put("receivedAtMs", it.receivedAtMs)
                    put("updatedAtMs", it.updatedAtMs)
                    put("status", it.status)
                    put("repliedAtMs", it.repliedAtMs)
                    if (it.reply != null) put("reply", it.reply)
                    put("hasAttachments", it.hasAttachments)
                    put("attachmentsEvicted", it.attachmentsEvicted)
                    put("attBytes", it.attBytes)
                    put("sha256", it.sha256)
                },
            )
        }
        val root = JSONObject()
            .put("fetchedAtMs", cache.fetchedAtMs)
            .put("items", arr)
        writeFileAtomic(inboxCacheFile, root.toString().toByteArray(StandardCharsets.UTF_8), ownerOnly = true)
    }

    private fun readInboxCacheLocked(): InboxCache? {
        if (!inboxCacheFile.isFile) return null
        val root = runCatching { JSONObject(inboxCacheFile.readText(StandardCharsets.UTF_8)) }.getOrNull() ?: return null
        val fetchedAtMs = root.optLong("fetchedAtMs", 0L)
        val arr = root.optJSONArray("items") ?: JSONArray()
        val items = ArrayList<CachedServerItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "")
            if (id.isEmpty() || !isSafeId(id)) continue
            val reply = if (o.has("reply") && !o.isNull("reply")) {
                o.optString("reply").takeIf { it.isNotEmpty() }
            } else {
                null
            }
            items.add(
                CachedServerItem(
                    id = id,
                    appPackage = o.optString("appPackage", ""),
                    deviceId = o.optString("deviceId", ""),
                    createdAtMs = o.optLong("createdAtMs", 0L),
                    receivedAtMs = o.optLong("receivedAtMs", 0L),
                    updatedAtMs = o.optLong("updatedAtMs", 0L),
                    status = o.optString("status", FeedbackItem.STATUS_OPEN).ifBlank { FeedbackItem.STATUS_OPEN },
                    repliedAtMs = o.optLong("repliedAtMs", 0L),
                    reply = reply,
                    hasAttachments = o.optBoolean("hasAttachments", false),
                    attachmentsEvicted = o.optBoolean("attachmentsEvicted", false),
                    attBytes = o.optLong("attBytes", 0L),
                    sha256 = o.optString("sha256", ""),
                ),
            )
        }
        return InboxCache(fetchedAtMs = fetchedAtMs, items = items)
    }

    /**
     * Enforces [maxLocalAttachmentsBytes] (2 MiB default) FIFO cap on `local_attachments/`:
     * evicts oldest resolved first, then oldest open, while NEVER evicting attachments still
     * needed by a `pendingSeal` outbox entry.
     */
    private fun sweepLocalAttachmentsLocked() {
        val files = localAttachmentsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") && !it.name.startsWith(".") }
            ?: return
        if (files.isEmpty()) return

        val pendingSealIds = readAllOutboxLocked()
            .filter { it.pendingSeal }
            .mapTo(HashSet()) { it.id }
        val serverById = readInboxCacheLocked()?.items.orEmpty().associateBy { it.id }
        val localById = readAllLocalItemsLocked().associateBy { it.id }

        var totalBytes = files.sumOf { it.length() }
        if (totalBytes <= maxLocalAttachmentsBytes) return

        data class AttFile(val id: String, val file: File, val resolved: Boolean, val ts: Long)
        val candidates = files.mapNotNull { f ->
            val id = f.name.removeSuffix(".json")
            if (id in pendingSealIds) return@mapNotNull null
            val srv = serverById[id]
            val loc = localById[id]
            val resolved = (srv?.status ?: loc?.status).equals(FeedbackItem.STATUS_RESOLVED, ignoreCase = true)
            val ts = loc?.createdAtMs?.takeIf { it > 0L }
                ?: srv?.createdAtMs?.takeIf { it > 0L }
                ?: parseIdTimestampMs(id)
            AttFile(id = id, file = f, resolved = resolved, ts = ts)
        }.sortedWith(
            compareBy<AttFile> { if (it.resolved) 0 else 1 }
                .thenBy { it.ts }
                .thenBy { it.id },
        )

        for (c in candidates) {
            if (totalBytes <= maxLocalAttachmentsBytes) break
            val len = c.file.length()
            if (c.file.delete()) {
                totalBytes -= len
            }
        }
    }

    companion object {
        const val KEY_COLLECTION = "layer.feedback.key"
        const val KEY_RECORD_ID = "mailbox"
        const val MAX_LOCAL_ATTACHMENTS_BYTES = 2L * 1024L * 1024L

        /** Wall 4/5 strict allowlist matching Wave 1 Go `feedback.AllowedAttachmentPackages`. */
        val ALLOWED_ATTACHMENT_PACKAGES: Set<String> = CapturePolicy.ALLOWED_CAPTURE_PACKAGES

        private val ID_TIMESTAMP_REGEX = Regex("^(\\d{13})-[0-9a-f]{8}$")
        private val SAFE_ID_REGEX = Regex("^[0-9]{13}-[0-9a-f]{8}$")

        fun isAttachmentAllowed(appPackage: String): Boolean =
            appPackage in ALLOWED_ATTACHMENT_PACKAGES

        fun isSafeId(id: String): Boolean =
            SAFE_ID_REGEX.matches(id)

        private fun requireSafeId(id: String) {
            require(isSafeId(id)) { "Invalid feedback ID: $id" }
        }

        fun newId(nowMs: Long = System.currentTimeMillis()): String {
            val suffix = UUID.randomUUID().toString().substring(0, 8).lowercase(Locale.US)
            return String.format(Locale.US, "%013d-%s", nowMs.coerceAtLeast(0L), suffix)
        }

        fun parseIdTimestampMs(id: String): Long =
            ID_TIMESTAMP_REGEX.matchEntire(id)?.groupValues?.get(1)?.toLongOrNull() ?: 0L

        fun sortNewestFirst(items: List<FeedbackItem>): List<FeedbackItem> =
            items.sortedWith(compareByDescending<FeedbackItem> { it.createdAtMs }.thenByDescending { it.id })

        fun parseMailboxPublicKey(rawJson: String): MailboxPublicKey? {
            if (rawJson.isBlank()) return null
            val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
            val ageRecipient = obj.optString("ageRecipient", "").trim()
            val replyPub = obj.optString("replyPub", "").trim()
            val version = obj.optInt("version", 1)
            if (ageRecipient.isEmpty() || replyPub.isEmpty()) return null
            return MailboxPublicKey(version = version, ageRecipient = ageRecipient, replyPub = replyPub)
        }

        fun encodeLocalItemJson(item: FeedbackItem): JSONObject = JSONObject().apply {
            put("appName", item.appName)
            put("appPackage", item.appPackage)
            put("appVersion", item.appVersion)
            put("screen", item.screen)
            put("folded", item.folded)
            put("dark", item.dark)
            put("text", item.text)
            put("status", item.status.ifBlank { FeedbackItem.STATUS_OPEN })
            put("createdAtMs", item.createdAtMs)
            item.reply?.takeIf { it.isNotEmpty() }?.let { put("reply", it) }
            item.resolvedAtMs?.let { put("resolvedAtMs", it) }
            item.att?.takeIf { !it.isEmpty }?.let { put("att", it.encodeJson()) }
        }

        fun decodeLocalItemJson(id: String, json: JSONObject): FeedbackItem {
            val reply = if (json.has("reply") && !json.isNull("reply")) {
                json.optString("reply").takeIf { it.isNotEmpty() }
            } else {
                null
            }
            val resolvedAtMs = if (json.has("resolvedAtMs") && !json.isNull("resolvedAtMs")) {
                runCatching { json.getLong("resolvedAtMs") }.getOrNull()
            } else {
                null
            }
            val att = if (json.has("att") && !json.isNull("att")) {
                json.optJSONObject("att")?.let(FeedbackAttachmentSummary::decodeJson)
            } else {
                null
            }
            return FeedbackItem(
                id = id,
                appName = json.optString("appName", ""),
                appPackage = json.optString("appPackage", ""),
                appVersion = json.optString("appVersion", ""),
                screen = json.optString("screen", ""),
                folded = json.optBoolean("folded", false),
                dark = json.optBoolean("dark", false),
                text = json.optString("text", ""),
                status = json.optString("status", FeedbackItem.STATUS_OPEN).ifBlank { FeedbackItem.STATUS_OPEN },
                createdAtMs = json.optLong("createdAtMs", 0L),
                reply = reply,
                resolvedAtMs = resolvedAtMs,
                att = att,
            )
        }

        internal fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
            }
            return sb.toString()
        }

        internal fun isConfirmedSubmitResponse(body: String, expectedId: String, expectedSha256: String): Boolean {
            if (expectedId.isBlank() || expectedSha256.isBlank()) return false
            val obj = runCatching { JSONObject(body) }.getOrNull() ?: return false
            val id = obj.optString("id", "").trim()
            val sha = obj.optString("sha256", "").trim()
            return id == expectedId && sha.equals(expectedSha256, ignoreCase = true)
        }

        internal fun isMatchingIdJsonObject(body: String, expectedId: String): Boolean {
            if (expectedId.isBlank()) return false
            val obj = runCatching { JSONObject(body) }.getOrNull() ?: return false
            return obj.optString("id", "").trim() == expectedId
        }

        internal fun permanentErrorMessage(status: Int, body: String): String = when (status) {
            409 -> "Could not deliver: report ID conflict on server (409)."
            413 -> "Could not deliver: report exceeded server size limit (413)."
            422 -> "Could not deliver: attachments are not allowed for this app (422)."
            400 -> "Could not deliver: server rejected report format (400)."
            else -> "Could not deliver (HTTP $status)."
        }

        private fun fallbackAppName(appPackage: String): String = when (appPackage) {
            "dev.mandel.layer" -> "Layer"
            "dev.mandel.layer.pods" -> "Pods"
            "dev.mandel.layer.scroll" -> "Scroll"
            "dev.mandel.layer.helm" -> "Helm"
            "dev.mandel.layer.leaf" -> "Leaf"
            "dev.mandel.layer.reed" -> "Reed"
            "dev.mandel.layer.pass" -> "Pass"
            "dev.mandel.layer.totp" -> "Codes"
            else -> appPackage.substringAfterLast('.').replaceFirstChar { it.uppercase(Locale.US) }
        }

        /** Atomic write: create sibling temp file, write, `fsync()`, chmod 0600, atomic rename. */
        internal fun writeFileAtomic(target: File, bytes: ByteArray, ownerOnly: Boolean = true) {
            val parent = target.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            val tmp = File(parent, ".${target.name}.tmp.${UUID.randomUUID().toString().substring(0, 8)}")
            try {
                FileOutputStream(tmp).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    fos.fd.sync()
                }
                if (ownerOnly) {
                    tmp.setReadable(false, false)
                    tmp.setReadable(true, true)
                    tmp.setWritable(false, false)
                    tmp.setWritable(true, true)
                }
                try {
                    Files.move(
                        tmp.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: Exception) {
                    Files.move(
                        tmp.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
        }
    }
}

/** Non-200 HTTP response raised by [FeedbackMailboxEngine.refreshFromServer]. */
class FeedbackHttpException(val status: Int, message: String) : Exception(message)
