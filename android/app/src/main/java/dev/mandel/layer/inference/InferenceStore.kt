package dev.mandel.layer.inference

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dev.mandel.layer.client.inference.CostSource
import dev.mandel.layer.client.inference.InferenceMetrics
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.client.inference.Tier
import dev.mandel.layer.inference.search.SearchProviders
import dev.mandel.layer.inference.search.validSearchKey
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class InferenceGrant(
    val principal: String,
    val localAllowed: Boolean,
    val cloudAllowed: Boolean,
    val updatedAtMs: Long = 0L,
)

data class CloudAccount(
    val id: String,
    val provider: Provider,
    val label: String,
    val secret: String,
    val meta: JSONObject,
    val updatedAtMs: Long = 0L,
)

data class ModelDownloadRecord(
    val modelId: String,
    val status: String, // none | downloading | paused | verifying | ready | error
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val etag: String?,
    val error: String?,
    val updatedAtMs: Long,
)

data class UsageRecord(
    val id: Long,
    val tsMs: Long,
    val principal: String,
    val provider: Provider,
    val modelId: String,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val costMicrosUsd: Long?,
    val costSource: CostSource,
    val outcome: String,
    val cachedTokens: Long? = null,
    val metrics: InferenceMetrics? = null,
)

/**
 * Multi-process safe SQLite WAL store for Layer's inference settings, grants, accounts,
 * download state, and metadata-only usage log.
 *
 * Completely independent from Go `Layer.node` / `LayerProvider` locks (§12).
 * Cloud secrets (OpenRouter key, OpenAI and Gemini API keys, ChatGPT OAuth tokens) are encrypted at rest
 * with an Android Keystore AES-256-GCM key (`setUserAuthenticationRequired(false)`) so approved
 * apps invoke Layer smoothly without biometric nags.
 */
class InferenceStore private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val helper = DbHelper(appContext)

    internal fun lockDir(): File = File(appContext.noBackupFilesDir, "inference").apply { mkdirs() }

    // ---- Grants (per-device, never synced) ----

    fun getGrant(principal: String): InferenceGrant {
        if (principal == appContext.packageName) {
            return InferenceGrant(principal, localAllowed = true, cloudAllowed = true)
        }
        val db = helper.readableDatabase
        db.rawQuery(
            "SELECT local_allowed, cloud_allowed, updated_at_ms FROM grants WHERE principal = ?",
            arrayOf(principal),
        ).use { c ->
            if (c.moveToFirst()) {
                val local = c.getInt(0) != 0
                val cloud = c.getInt(1) != 0 && !isCloudProhibited(principal)
                return InferenceGrant(principal, localAllowed = local, cloudAllowed = cloud, updatedAtMs = c.getLong(2))
            }
        }
        if (principal.startsWith("dev.mandel.layer.")) {
            return InferenceGrant(
                principal,
                localAllowed = true,
                cloudAllowed = !isCloudProhibited(principal),
            )
        }
        return InferenceGrant(principal, localAllowed = false, cloudAllowed = false)
    }

    fun listGrants(): List<InferenceGrant> {
        val db = helper.readableDatabase
        val out = ArrayList<InferenceGrant>()
        db.rawQuery(
            "SELECT principal, local_allowed, cloud_allowed, updated_at_ms FROM grants ORDER BY principal ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val p = c.getString(0)
                out += InferenceGrant(
                    principal = p,
                    localAllowed = c.getInt(1) != 0,
                    cloudAllowed = c.getInt(2) != 0 && !isCloudProhibited(p),
                    updatedAtMs = c.getLong(3),
                )
            }
        }
        return out
    }

    fun setGrant(principal: String, localAllowed: Boolean, cloudAllowed: Boolean) {
        val effectiveCloud = cloudAllowed && !isCloudProhibited(principal)
        val db = helper.writableDatabase
        val cv = ContentValues().apply {
            put("principal", principal)
            put("local_allowed", if (localAllowed) 1 else 0)
            put("cloud_allowed", if (effectiveCloud) 1 else 0)
            put("updated_at_ms", System.currentTimeMillis())
        }
        db.insertWithOnConflict("grants", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // ---- Cloud Accounts (Keystore AES-256-GCM encrypted at rest) ----

    fun getAccount(id: String): CloudAccount? {
        val db = helper.readableDatabase
        db.rawQuery(
            "SELECT id, provider, label, secret_enc, meta_json, updated_at_ms FROM accounts WHERE id = ?",
            arrayOf(id),
        ).use { c ->
            if (!c.moveToFirst()) return null
            return decodeAccountRow(c)
        }
    }

    fun listAccounts(): List<CloudAccount> {
        val db = helper.readableDatabase
        val out = ArrayList<CloudAccount>()
        db.rawQuery(
            "SELECT id, provider, label, secret_enc, meta_json, updated_at_ms FROM accounts ORDER BY id ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                decodeAccountRow(c)?.let(out::add)
            }
        }
        return out
    }

    fun saveAccount(id: String, provider: Provider, label: String, secret: String, meta: JSONObject = JSONObject()) {
        val enc = KeystoreCrypto.encrypt(appContext, secret)
        val db = helper.writableDatabase
        val cv = ContentValues().apply {
            put("id", id)
            put("provider", provider.wire)
            put("label", label)
            put("secret_enc", enc)
            put("meta_json", meta.toString())
            put("updated_at_ms", System.currentTimeMillis())
        }
        db.insertWithOnConflict("accounts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * Atomically updates ONLY `meta_json` and `updated_at_ms` without reading or touching `secret_enc`.
     * Prevents UI metadata edits (like model selection or ZDR toggle) from clobbering concurrent
     * OAuth refresh-token rotations happening in `:inference`.
     */
    fun updateAccountMeta(id: String, meta: JSONObject): Boolean {
        val db = helper.writableDatabase
        val cv = ContentValues().apply {
            put("meta_json", meta.toString())
            put("updated_at_ms", System.currentTimeMillis())
        }
        return db.update("accounts", cv, "id = ?", arrayOf(id)) > 0
    }

    /**
     * Atomically updates an existing account's encrypted secret ONLY if the row still exists and its
     * `updated_at_ms` matches [expectedUpdatedAtMs]. Never resurrects deleted accounts.
     */
    fun updateAccountSecretIfUnchanged(
        id: String,
        expectedUpdatedAtMs: Long,
        newSecret: JSONObject,
        newUpdatedAtMs: Long = System.currentTimeMillis(),
    ): Boolean = updateAccountSecretIfUnchanged(
        id = id,
        expectedUpdatedAtMs = expectedUpdatedAtMs,
        newSecret = newSecret.toString(),
        newUpdatedAtMs = newUpdatedAtMs,
    )

    fun updateAccountSecretIfUnchanged(
        id: String,
        expectedUpdatedAtMs: Long,
        newSecret: String,
        newUpdatedAtMs: Long = System.currentTimeMillis(),
        newLabel: String? = null,
        metaPatch: ((JSONObject) -> Unit)? = null,
    ): Boolean {
        val enc = KeystoreCrypto.encrypt(appContext, newSecret)
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            var curMetaJson: String? = null
            var matched = false
            db.rawQuery(
                "SELECT meta_json, updated_at_ms FROM accounts WHERE id = ?",
                arrayOf(id),
            ).use { c ->
                if (c.moveToFirst() && c.getLong(1) == expectedUpdatedAtMs) {
                    curMetaJson = c.getString(0)
                    matched = true
                }
            }
            if (!matched) return false

            val cv = ContentValues().apply {
                put("secret_enc", enc)
                put("updated_at_ms", newUpdatedAtMs)
                if (newLabel != null) put("label", newLabel)
                if (metaPatch != null) {
                    val meta = runCatching { JSONObject(curMetaJson ?: "{}") }.getOrDefault(JSONObject())
                    metaPatch(meta)
                    put("meta_json", meta.toString())
                }
            }
            val updated = db.update(
                "accounts",
                cv,
                "id = ? AND updated_at_ms = ?",
                arrayOf(id, expectedUpdatedAtMs.toString()),
            )
            if (updated > 0) {
                db.setTransactionSuccessful()
                return true
            }
            return false
        } finally {
            db.endTransaction()
        }
    }

    fun deleteAccount(id: String) {
        helper.writableDatabase.delete("accounts", "id = ?", arrayOf(id))
        clearCachedCloudModels(id)
        clearOfferedModelIds(id)
    }

    private fun decodeAccountRow(c: android.database.Cursor): CloudAccount? {
        val secret = runCatching { KeystoreCrypto.decrypt(c.getString(3)) }.getOrNull() ?: return null
        val meta = runCatching { JSONObject(c.getString(4) ?: "{}") }.getOrDefault(JSONObject())
        return CloudAccount(
            id = c.getString(0),
            provider = Provider.fromWire(c.getString(1)),
            label = c.getString(2),
            secret = secret,
            meta = meta,
            updatedAtMs = c.getLong(5),
        )
    }

    // ---- Tier defaults & key-value settings ----

    private fun searchSetting(provider: String): String {
        require(SearchProviders.known(provider))
        return "search.credential.$provider"
    }

    internal fun getSearchKey(provider: String): String? =
        getSetting(searchSetting(provider))?.let { KeystoreCrypto.decrypt(it).also { key -> check(validSearchKey(key)) } }

    internal fun saveSearchKey(provider: String, key: String) {
        require(validSearchKey(key))
        val setting = searchSetting(provider)
        val encrypted = KeystoreCrypto.encrypt(appContext, key)
        check(KeystoreCrypto.decrypt(encrypted) == key)
        setSetting(setting, encrypted)
        check(getSetting(setting) == encrypted)
    }

    internal fun deleteSearchKey(provider: String) {
        val setting = searchSetting(provider)
        setSetting(setting, null)
        check(getSetting(setting) == null)
    }

    fun getDefaultProfile(tier: Tier): String? = getSetting("default:${tier.wire}")

    fun setDefaultProfile(tier: Tier, profileId: String?) = setSetting("default:${tier.wire}", profileId)

    fun getPreferredTtsModelId(): String? =
        normalizePreferredTtsModelId(getSetting(KEY_PREFERRED_TTS_MODEL))

    fun setPreferredTtsModelId(modelId: String?) =
        setSetting(KEY_PREFERRED_TTS_MODEL, normalizePreferredTtsModelId(modelId))

    /** Persisted preferred on-device ASR model ID, or null if not explicitly chosen yet. */
    fun getPreferredAsrModelId(): String? =
        normalizePreferredAsrModelId(getSetting(KEY_PREFERRED_ASR_MODEL))

    /** Persists the user's preferred on-device ASR model ID (or clears it when null/blank). */
    fun setPreferredAsrModelId(modelId: String?) {
        val normalized = normalizePreferredAsrModelId(modelId)
        setSetting(KEY_PREFERRED_ASR_MODEL, normalized)
    }

    /**
     * Effective active ASR model ID for UI & capability advertisement: resolves [getPreferredAsrModelId]
     * against installed models via [ModelCatalog.resolvePreferredAsr].
     */
    fun getSelectedAsrModelId(): String =
        ModelCatalog.resolvePreferredAsr(appContext, getPreferredAsrModelId()).id

    fun getSetting(key: String): String? {
        val db = helper.readableDatabase
        db.rawQuery("SELECT value FROM settings WHERE key = ?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    fun setSetting(key: String, value: String?) {
        val db = helper.writableDatabase
        if (value == null) {
            db.delete("settings", "key = ?", arrayOf(key))
        } else {
            val cv = ContentValues().apply {
                put("key", key)
                put("value", value)
            }
            db.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    // ---- Dynamic cloud model catalog cache (stored in settings for instant Frame 0 paint) ----

    fun getCachedCloudModels(accountId: String): List<CloudModelOption> =
        getCachedCloudCatalog(accountId).models

    fun getCachedCloudCatalog(accountId: String): CachedCloudCatalog =
        decodeCloudModelsCache(getSetting("$CLOUD_MODELS_CACHE_PREFIX$accountId"))

    fun saveCachedCloudModels(
        accountId: String,
        models: List<CloudModelOption>,
        updatedAtMs: Long = System.currentTimeMillis(),
    ) {
        setSetting("$CLOUD_MODELS_CACHE_PREFIX$accountId", encodeCloudModelsCache(models, updatedAtMs))
    }

    fun clearCachedCloudModels(accountId: String) {
        setSetting("$CLOUD_MODELS_CACHE_PREFIX$accountId", null)
    }

    // ---- Per-account explicit offered model list / presets (missing = curated defaults, [] = active only) ----

    fun getOfferedModels(accountId: String, provider: Provider): List<CloudModelOffer>? =
        decodeOfferedModels(getSetting("$CLOUD_MODEL_OFFERS_PREFIX$accountId"), provider)

    fun getOfferedModelIds(accountId: String): List<String>? =
        decodeOfferedModels(getSetting("$CLOUD_MODEL_OFFERS_PREFIX$accountId"), null)
            ?.filter { it.offered }
            ?.map { it.id }

    fun setOfferedModelIds(accountId: String, ids: List<String>?) {
        if (ids == null) {
            setSetting("$CLOUD_MODEL_OFFERS_PREFIX$accountId", null)
        } else {
            val clean = ids.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                .map { CloudModelOffer(it, it) }.toList()
            setSetting("$CLOUD_MODEL_OFFERS_PREFIX$accountId", encodeOfferedModels(clean))
        }
    }

    fun clearOfferedModelIds(accountId: String) {
        setSetting("$CLOUD_MODEL_OFFERS_PREFIX$accountId", null)
    }

    /**
     * Backward-compatible v5 adapter: adds (preserving existing config) or removes an ordinary offer.
     */
    fun setModelOffered(
        accountId: String,
        provider: Provider,
        activeModelId: String,
        modelId: String,
        offered: Boolean,
        catalog: List<CloudModelOption>,
    ): dev.mandel.layer.client.inference.CloudModelOfferResult =
        if (offered) {
            upsertModelOffer(
                accountId = accountId,
                provider = provider,
                activeModelId = activeModelId,
                modelId = modelId,
                presetId = null,
                hasLabel = false,
                label = null,
                hasOptions = false,
                options = null,
                catalog = catalog,
            )
        } else {
            removeModelOffer(
                accountId = accountId,
                provider = provider,
                activeModelId = activeModelId,
                offerId = modelId,
                catalog = catalog,
            )
        }

    /**
     * Atomically creates or updates an ordinary offer (`offerId == modelId`) or a named preset
     * (`offerId == "preset:<slug>"`). Materializes curated defaults on first mutation.
     */
    fun upsertModelOffer(
        accountId: String,
        provider: Provider,
        activeModelId: String,
        modelId: String,
        presetId: String?,
        hasLabel: Boolean,
        label: String?,
        hasOptions: Boolean,
        options: CloudModelOptions?,
        catalog: List<CloudModelOption>,
    ): dev.mandel.layer.client.inference.CloudModelOfferResult {
        val cleanModelId = modelId.trim()
        val offerId = try {
            if (presetId != null) CloudModelOptionsCodec.normalizePresetId(presetId) else cleanModelId
        } catch (e: InvalidModelOptionException) {
            return dev.mandel.layer.client.inference.CloudModelOfferResult(
                accountId = accountId,
                modelId = cleanModelId,
                offerId = presetId ?: cleanModelId,
                offered = false,
                changed = false,
                errorCode = "INVALID_OPTIONS",
                error = e.message,
            )
        }
        val cleanLabel = try {
            if (hasLabel && label != null) CloudModelOptionsCodec.validateLabel(label) else null
        } catch (e: InvalidModelOptionException) {
            return dev.mandel.layer.client.inference.CloudModelOfferResult(
                accountId = accountId,
                modelId = cleanModelId,
                offerId = offerId,
                offered = false,
                changed = false,
                errorCode = "INVALID_OPTIONS",
                error = e.message,
            )
        }

        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val key = "$CLOUD_MODEL_OFFERS_PREFIX$accountId"
            val raw = db.rawQuery("SELECT value FROM settings WHERE key = ?", arrayOf(key)).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
            val decoded = try {
                decodeOfferedModelsStrict(raw, provider)
            } catch (e: IllegalStateException) {
                return dev.mandel.layer.client.inference.CloudModelOfferResult(
                    accountId = accountId,
                    modelId = cleanModelId,
                    offerId = offerId,
                    offered = false,
                    changed = false,
                    errorCode = "CORRUPT_OFFERS",
                    error = e.message,
                )
            }
            val catalogIds = catalog.mapTo(HashSet(catalog.size)) { it.id }
            val current = (decoded ?: CloudModelOffers.defaults(provider).filter {
                it in catalogIds && it != activeModelId
            }.map { CloudModelOffer(it, it) }).toMutableList()

            val existingIdx = current.indexOfFirst { it.id == offerId }
            val existing = current.getOrNull(existingIdx)
            if (existing != null && existing.modelId != cleanModelId) {
                return dev.mandel.layer.client.inference.CloudModelOfferResult(
                    accountId = accountId,
                    modelId = cleanModelId,
                    offerId = offerId,
                    offered = existing.offered,
                    changed = false,
                    errorCode = "PRESET_ID_CONFLICT",
                    error = "Preset '$offerId' already belongs to '${existing.modelId}'. Choose a different presetId or remove it first.",
                )
            }
            if (cleanModelId !in catalogIds && cleanModelId != activeModelId) {
                return dev.mandel.layer.client.inference.CloudModelOfferResult(
                    accountId = accountId,
                    modelId = cleanModelId,
                    offerId = offerId,
                    offered = false,
                    changed = false,
                    errorCode = "MODEL_NOT_FOUND",
                    error = "Model '$cleanModelId' was not found in $accountId's catalog.",
                )
            }

            val nextLabel = if (hasLabel) cleanLabel else existing?.label
            val nextOptions = if (hasOptions) (options ?: CloudModelOptions()) else (existing?.options ?: CloudModelOptions())
            val nextOffer = CloudModelOffer(
                id = offerId,
                modelId = cleanModelId,
                label = nextLabel,
                options = nextOptions,
                offered = true,
            )

            val isAlreadyVisible = offerId == activeModelId || existing?.offered == true
            val visibleAlternatives = current.count { it.offered && it.id != activeModelId }
            if (!isAlreadyVisible && visibleAlternatives >= CloudModelOffers.MAX_EXPLICIT_OFFERS) {
                return dev.mandel.layer.client.inference.CloudModelOfferResult(
                    accountId = accountId,
                    modelId = cleanModelId,
                    offerId = offerId,
                    offered = false,
                    changed = false,
                    errorCode = "LIMIT_EXCEEDED",
                    error = "At most ${CloudModelOffers.MAX_EXPLICIT_OFFERS} offered alternatives per account. Remove one first.",
                )
            }

            val changed = when {
                existing != null -> existing != nextOffer
                offerId == activeModelId -> nextLabel != null || !nextOptions.isEmpty
                else -> true
            }
            if (existingIdx >= 0) {
                if (offerId == activeModelId && nextLabel == null && nextOptions.isEmpty) {
                    current.removeAt(existingIdx)
                } else {
                    current[existingIdx] = nextOffer
                }
            } else if (offerId != activeModelId || nextLabel != null || !nextOptions.isEmpty) {
                current += nextOffer
            }

            if (changed || raw == null) {
                val cv = ContentValues().apply {
                    put("key", key)
                    put("value", encodeOfferedModels(current))
                }
                db.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
            return dev.mandel.layer.client.inference.CloudModelOfferResult(
                accountId = accountId,
                modelId = cleanModelId,
                offerId = offerId,
                offered = true,
                changed = changed,
                label = nextLabel,
                optionsJson = CloudModelOptionsCodec.encodeJsonOrNull(nextOptions),
            )
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Atomically removes an offer or preset.
     * - Active ordinary model returns `ACTIVE_MODEL`.
     * - Named presets (`preset:*`) are deleted completely (existing chats fail closed with `MODEL_MISSING`).
     * - Configured ordinary offers are marked `offered = false` (hidden from picker, retaining
     *   their routing/privacy config for existing chats referencing that raw `modelId`).
     */
    fun removeModelOffer(
        accountId: String,
        provider: Provider,
        activeModelId: String,
        offerId: String,
        catalog: List<CloudModelOption>,
    ): dev.mandel.layer.client.inference.CloudModelOfferResult {
        val cleanId = offerId.trim()
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val key = "$CLOUD_MODEL_OFFERS_PREFIX$accountId"
            val raw = db.rawQuery("SELECT value FROM settings WHERE key = ?", arrayOf(key)).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
            val decoded = try {
                decodeOfferedModelsStrict(raw, provider)
            } catch (e: IllegalStateException) {
                return dev.mandel.layer.client.inference.CloudModelOfferResult(
                    accountId = accountId,
                    modelId = cleanId,
                    offerId = cleanId,
                    offered = false,
                    changed = false,
                    errorCode = "CORRUPT_OFFERS",
                    error = e.message,
                )
            }
            if (cleanId == activeModelId) {
                return dev.mandel.layer.client.inference.CloudModelOfferResult(
                    accountId = accountId,
                    modelId = cleanId,
                    offerId = cleanId,
                    offered = true,
                    changed = false,
                    errorCode = "ACTIVE_MODEL",
                    error = "This is the account's active model. Change the active model in Layer → AI & Models first.",
                )
            }
            val catalogIds = catalog.mapTo(HashSet(catalog.size)) { it.id }
            val current = (decoded ?: CloudModelOffers.defaults(provider).filter {
                it in catalogIds && it != activeModelId
            }.map { CloudModelOffer(it, it) }).toMutableList()

            val idx = current.indexOfFirst { it.id == cleanId }
            val existing = current.getOrNull(idx)
            var changed = false
            if (existing != null) {
                if (existing.isPreset || (existing.options.isEmpty && existing.label == null)) {
                    current.removeAt(idx)
                    changed = existing.offered || existing.isPreset
                } else if (existing.offered) {
                    current[idx] = existing.copy(offered = false)
                    changed = true
                }
            }
            if (changed || raw == null) {
                val cv = ContentValues().apply {
                    put("key", key)
                    put("value", encodeOfferedModels(current))
                }
                db.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
            return dev.mandel.layer.client.inference.CloudModelOfferResult(
                accountId = accountId,
                modelId = existing?.modelId ?: cleanId,
                offerId = cleanId,
                offered = false,
                changed = changed,
            )
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Saves freshly fetched [liveModels] for [accountId] and reconciles the account's active
     * `meta.model`: if unset or missing from [liveModels], selects `liveModels.first().id`
     * without touching `secret_enc`. Returns the resulting active model ID.
     */
    fun applyLiveCloudModels(
        accountId: String,
        liveModels: List<CloudModelOption>,
        updatedAtMs: Long = System.currentTimeMillis(),
    ): String? {
        if (liveModels.isNotEmpty()) {
            saveCachedCloudModels(accountId, liveModels, updatedAtMs)
        }
        val acc = getAccount(accountId) ?: return liveModels.firstOrNull()?.id
        val current = acc.meta.optString("model").trim().takeIf { it.isNotEmpty() }
        val chosen = CloudModelCatalog.selectActiveModel(current, liveModels)
        if (chosen != null && chosen != current) {
            val updatedMeta = JSONObject(acc.meta.toString()).put("model", chosen)
            updateAccountMeta(acc.id, updatedMeta)
        }
        return chosen
    }

    // ---- Local model download state ----

    fun getDownloadState(modelId: String): ModelDownloadRecord? {
        val db = helper.readableDatabase
        db.rawQuery(
            "SELECT model_id, status, bytes_downloaded, total_bytes, etag, error, updated_at_ms FROM model_downloads WHERE model_id = ?",
            arrayOf(modelId),
        ).use { c ->
            if (!c.moveToFirst()) return null
            return ModelDownloadRecord(
                modelId = c.getString(0),
                status = c.getString(1),
                bytesDownloaded = c.getLong(2),
                totalBytes = c.getLong(3),
                etag = if (c.isNull(4)) null else c.getString(4),
                error = if (c.isNull(5)) null else c.getString(5),
                updatedAtMs = c.getLong(6),
            )
        }
    }

    fun listDownloadStates(): Map<String, ModelDownloadRecord> {
        val db = helper.readableDatabase
        val out = LinkedHashMap<String, ModelDownloadRecord>()
        db.rawQuery(
            "SELECT model_id, status, bytes_downloaded, total_bytes, etag, error, updated_at_ms FROM model_downloads",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val r = ModelDownloadRecord(
                    modelId = c.getString(0),
                    status = c.getString(1),
                    bytesDownloaded = c.getLong(2),
                    totalBytes = c.getLong(3),
                    etag = if (c.isNull(4)) null else c.getString(4),
                    error = if (c.isNull(5)) null else c.getString(5),
                    updatedAtMs = c.getLong(6),
                )
                out[r.modelId] = r
            }
        }
        return out
    }

    fun saveDownloadState(record: ModelDownloadRecord) {
        val db = helper.writableDatabase
        val cv = ContentValues().apply {
            put("model_id", record.modelId)
            put("status", record.status)
            put("bytes_downloaded", record.bytesDownloaded)
            put("total_bytes", record.totalBytes)
            if (record.etag != null) put("etag", record.etag) else putNull("etag")
            if (record.error != null) put("error", record.error) else putNull("error")
            put("updated_at_ms", record.updatedAtMs)
        }
        db.insertWithOnConflict("model_downloads", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteDownloadState(modelId: String) {
        helper.writableDatabase.delete("model_downloads", "model_id = ?", arrayOf(modelId))
    }

    // ---- Metadata-only usage log (never logs prompts, images, or completions) ----

    fun logUsage(
        principal: String,
        provider: Provider,
        modelId: String,
        inputTokens: Long?,
        outputTokens: Long?,
        costMicrosUsd: Long?,
        costSource: CostSource,
        outcome: String,
        cachedTokens: Long? = null,
        metrics: InferenceMetrics? = null,
    ) {
        val db = helper.writableDatabase
        val cv = ContentValues().apply {
            put("ts_ms", System.currentTimeMillis())
            put("principal", principal)
            put("provider", provider.wire)
            put("model_id", modelId)
            if (inputTokens != null) put("input_tokens", inputTokens) else putNull("input_tokens")
            if (outputTokens != null) put("output_tokens", outputTokens) else putNull("output_tokens")
            if (costMicrosUsd != null) put("cost_micros", costMicrosUsd) else putNull("cost_micros")
            put("cost_source", costSource.wire)
            put("outcome", outcome)
            if (cachedTokens != null) put("cached_tokens", cachedTokens) else putNull("cached_tokens")
            if (metrics?.loadMs != null) put("load_ms", metrics.loadMs) else putNull("load_ms")
            if (metrics?.prefillMs != null) put("prefill_ms", metrics.prefillMs) else putNull("prefill_ms")
            if (metrics?.ttftMs != null) put("ttft_ms", metrics.ttftMs) else putNull("ttft_ms")
            if (metrics?.totalMs != null) put("total_ms", metrics.totalMs) else putNull("total_ms")
            if (metrics?.prefillTokens != null) put("prefill_tokens", metrics.prefillTokens) else putNull("prefill_tokens")
            val prefillTps = metrics?.prefillTokPerSec?.takeIf { it.isFinite() && it >= 0.0 }
            val decodeTps = metrics?.decodeTokPerSec?.takeIf { it.isFinite() && it >= 0.0 }
            if (prefillTps != null) put("prefill_tps", prefillTps) else putNull("prefill_tps")
            if (decodeTps != null) put("decode_tps", decodeTps) else putNull("decode_tps")
            if (metrics?.backend != null) put("backend", metrics.backend) else putNull("backend")
            if (metrics?.kvCacheHit != null) put("kv_cache_hit", if (metrics.kvCacheHit == true) 1 else 0) else putNull("kv_cache_hit")
            if (metrics?.contextTokensAfter != null) put("context_tokens_after", metrics.contextTokensAfter) else putNull("context_tokens_after")
            if (metrics?.cacheMissReason != null) put("cache_miss_reason", metrics.cacheMissReason) else putNull("cache_miss_reason")
        }
        db.beginTransaction()
        try {
            db.insert("usage_log", null, cv)
            // Trim to most recent 500 metadata entries.
            db.execSQL("DELETE FROM usage_log WHERE id NOT IN (SELECT id FROM usage_log ORDER BY id DESC LIMIT 500)")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun recentUsage(limit: Int = 50): List<UsageRecord> {
        val db = helper.readableDatabase
        val out = ArrayList<UsageRecord>()
        db.rawQuery(
            """
            SELECT id, ts_ms, principal, provider, model_id, input_tokens, output_tokens, cost_micros, cost_source, outcome,
                   cached_tokens, load_ms, prefill_ms, ttft_ms, total_ms, prefill_tokens, prefill_tps, decode_tps, backend,
                   kv_cache_hit, context_tokens_after, cache_miss_reason
            FROM usage_log ORDER BY id DESC LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val m = InferenceMetrics(
                    loadMs = if (c.isNull(11)) null else c.getLong(11),
                    prefillMs = if (c.isNull(12)) null else c.getLong(12),
                    ttftMs = if (c.isNull(13)) null else c.getLong(13),
                    totalMs = if (c.isNull(14)) null else c.getLong(14),
                    prefillTokens = if (c.isNull(15)) null else c.getLong(15),
                    prefillTokPerSec = if (c.isNull(16)) null else c.getDouble(16),
                    decodeTokPerSec = if (c.isNull(17)) null else c.getDouble(17),
                    backend = if (c.isNull(18)) null else c.getString(18),
                    kvCacheHit = if (c.isNull(19)) null else c.getInt(19) != 0,
                    contextTokensAfter = if (c.isNull(20)) null else c.getLong(20),
                    cacheMissReason = if (c.isNull(21)) null else c.getString(21),
                ).takeIf { it != InferenceMetrics() }
                out += UsageRecord(
                    id = c.getLong(0),
                    tsMs = c.getLong(1),
                    principal = c.getString(2),
                    provider = Provider.fromWire(c.getString(3)),
                    modelId = c.getString(4),
                    inputTokens = if (c.isNull(5)) null else c.getLong(5),
                    outputTokens = if (c.isNull(6)) null else c.getLong(6),
                    costMicrosUsd = if (c.isNull(7)) null else c.getLong(7),
                    costSource = CostSource.fromWire(c.getString(8)),
                    outcome = c.getString(9),
                    cachedTokens = if (c.isNull(10)) null else c.getLong(10),
                    metrics = m,
                )
            }
        }
        return out
    }

    private class DbHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
            db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE grants (
                    principal TEXT PRIMARY KEY,
                    local_allowed INTEGER NOT NULL,
                    cloud_allowed INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE accounts (
                    id TEXT PRIMARY KEY,
                    provider TEXT NOT NULL,
                    label TEXT NOT NULL,
                    secret_enc TEXT NOT NULL,
                    meta_json TEXT NOT NULL,
                    updated_at_ms INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE settings (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE model_downloads (
                    model_id TEXT PRIMARY KEY,
                    status TEXT NOT NULL,
                    bytes_downloaded INTEGER NOT NULL,
                    total_bytes INTEGER NOT NULL,
                    etag TEXT,
                    error TEXT,
                    updated_at_ms INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE usage_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts_ms INTEGER NOT NULL,
                    principal TEXT NOT NULL,
                    provider TEXT NOT NULL,
                    model_id TEXT NOT NULL,
                    input_tokens INTEGER,
                    output_tokens INTEGER,
                    cost_micros INTEGER,
                    cost_source TEXT NOT NULL,
                    outcome TEXT NOT NULL,
                    cached_tokens INTEGER,
                    load_ms INTEGER,
                    prefill_ms INTEGER,
                    ttft_ms INTEGER,
                    total_ms INTEGER,
                    prefill_tokens INTEGER,
                    prefill_tps REAL,
                    decode_tps REAL,
                    backend TEXT,
                    kv_cache_hit INTEGER,
                    context_tokens_after INTEGER,
                    cache_miss_reason TEXT
                )
                """.trimIndent(),
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                val existing = HashSet<String>()
                db.rawQuery("PRAGMA table_info(usage_log)", null).use { c ->
                    while (c.moveToNext()) existing += c.getString(1)
                }
                val columns = listOf(
                    "cached_tokens INTEGER",
                    "load_ms INTEGER",
                    "prefill_ms INTEGER",
                    "ttft_ms INTEGER",
                    "total_ms INTEGER",
                    "prefill_tokens INTEGER",
                    "prefill_tps REAL",
                    "decode_tps REAL",
                    "backend TEXT",
                    "kv_cache_hit INTEGER",
                    "context_tokens_after INTEGER",
                    "cache_miss_reason TEXT",
                )
                for (col in columns) {
                    if (col.substringBefore(' ') !in existing) {
                        db.execSQL("ALTER TABLE usage_log ADD COLUMN $col")
                    }
                }
            }
            if (oldVersion < 3) {
                // One-shot upgrade from Claude 4.6 defaults/selections to Claude 5.6.
                val upgrades = mapOf(
                    "anthropic/claude-sonnet-4.6" to "anthropic/claude-sonnet-5.6",
                    "anthropic/claude-opus-4.6" to "anthropic/claude-opus-5.6",
                )
                val accountUpdates = ArrayList<Pair<String, String>>()
                db.rawQuery("SELECT id, meta_json FROM accounts", null).use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0)
                        val meta = runCatching { JSONObject(c.getString(1) ?: "{}") }.getOrNull() ?: continue
                        val cur = meta.optString("model").trim()
                        val next = upgrades[cur]
                        if (next != null) {
                            meta.put("model", next)
                            accountUpdates += id to meta.toString()
                        }
                    }
                }
                for ((id, json) in accountUpdates) {
                    val cv = ContentValues().apply { put("meta_json", json) }
                    db.update("accounts", cv, "id = ?", arrayOf(id))
                }
                val offerUpdates = ArrayList<Pair<String, String>>()
                db.rawQuery("SELECT key, value FROM settings WHERE key LIKE ?", arrayOf("$CLOUD_MODEL_OFFERS_PREFIX%")).use { c ->
                    while (c.moveToNext()) {
                        val key = c.getString(0)
                        val offers = decodeOfferedModels(c.getString(1), null) ?: continue
                        val mapped = offers.map { o ->
                            val nextModel = upgrades[o.modelId] ?: o.modelId
                            val nextId = if (!o.isPreset && o.id == o.modelId) nextModel else o.id
                            o.copy(id = nextId, modelId = nextModel)
                        }.distinctBy { it.id }
                        if (mapped != offers) offerUpdates += key to encodeOfferedModels(mapped)
                    }
                }
                for ((key, value) in offerUpdates) {
                    val cv = ContentValues().apply { put("value", value) }
                    db.update("settings", cv, "key = ?", arrayOf(key))
                }
            }
        }
    }

    companion object {
        @Volatile private var instance: InferenceStore? = null

        /** One store, and so one set of database connections, per process. */
        fun shared(context: Context): InferenceStore = instance ?: synchronized(this) {
            instance ?: InferenceStore(context).also { instance = it }
        }

        private const val DB_NAME = "layer_inference.db"
        private const val DB_VERSION = 3

        const val ACCOUNT_OPENROUTER = "openrouter"
        const val ACCOUNT_OPENAI_API = "openai_api"
        const val ACCOUNT_GEMINI_API = "gemini_api"
        const val ACCOUNT_CHATGPT = "chatgpt"

        internal const val CLOUD_MODELS_CACHE_PREFIX = "cloud_models_cache:"
        internal const val CLOUD_MODEL_OFFERS_PREFIX = "cloud_model_offers:"
        internal const val KEY_PREFERRED_TTS_MODEL = "tts:preferred_model_id"
        internal const val KEY_PREFERRED_ASR_MODEL = "asr:preferred_model_id"
        private const val OFFERS_SCHEMA_VERSION = 2

        fun encodeOfferedModels(offers: List<CloudModelOffer>): String {
            val arr = JSONArray()
            for (o in offers) {
                val obj = JSONObject()
                    .put("id", o.id)
                    .put("modelId", o.modelId)
                o.label?.let { obj.put("label", it) }
                if (!o.options.isEmpty) obj.put("options", CloudModelOptionsCodec.encode(o.options))
                if (!o.offered) obj.put("offered", false)
                arr.put(obj)
            }
            return JSONObject()
                .put("version", OFFERS_SCHEMA_VERSION)
                .put("offers", arr)
                .toString()
        }

        /** Lenient read decoder: returns null on missing or corrupt settings. */
        fun decodeOfferedModels(raw: String?, provider: Provider?): List<CloudModelOffer>? =
            runCatching { decodeOfferedModelsStrict(raw, provider) }.getOrNull()

        /** Strict decoder used on mutations so corrupt or future-version data is never clobbered. */
        fun decodeOfferedModelsStrict(raw: String?, provider: Provider?): List<CloudModelOffer>? {
            if (raw == null) return null
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) error("Stored model offers are empty/corrupt.")
            if (trimmed.startsWith("[")) {
                val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: error("Stored model offers JSON is corrupt.")
                val out = ArrayList<CloudModelOffer>(arr.length())
                val seen = HashSet<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val elem = arr.get(i)
                    if (elem !is String) error("Unexpected non-string entry in legacy model offers.")
                    val id = elem.trim()
                    if (id.isNotEmpty() && seen.add(id)) out += CloudModelOffer(id, id)
                }
                return out
            }
            val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: error("Stored model offers JSON is corrupt.")
            val version = root.optInt("version", -1)
            if (version != OFFERS_SCHEMA_VERSION) error("Unsupported model offers schema version: $version.")
            val arr = root.optJSONArray("offers") ?: error("Missing offers array in stored model offers.")
            val out = ArrayList<CloudModelOffer>(arr.length())
            val seen = HashSet<String>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: error("Invalid offer object at index $i.")
                val id = (o.opt("id") as? String)?.trim().orEmpty()
                val modelId = (o.opt("modelId") as? String)?.trim().orEmpty()
                if (id.isEmpty() || modelId.isEmpty()) error("Offer at index $i is missing id or modelId.")
                if (!seen.add(id)) continue
                val label = (o.opt("label") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                val offered = if (o.has("offered")) o.optBoolean("offered", true) else true
                val optObj = o.optJSONObject("options")
                val options = if (optObj != null) {
                    val p = provider ?: Provider.OPENROUTER
                    CloudModelOptionsCodec.parseStrict(optObj, p)
                } else {
                    CloudModelOptions()
                }
                out += CloudModelOffer(id = id, modelId = modelId, label = label, options = options, offered = offered)
            }
            return out
        }

        fun decodeOfferedModelIds(raw: String?): List<String>? =
            decodeOfferedModels(raw, null)?.filter { it.offered }?.map { it.id }

        fun normalizePreferredTtsModelId(raw: String?): String? =
            raw?.trim()?.takeIf(ModelCatalog::isTtsModel)

        /** Normalizes a preferred ASR model ID against [ModelCatalog.ASR_MODELS], returning null if blank/unknown. */
        fun normalizePreferredAsrModelId(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return ModelCatalog.asrById(trimmed)?.id
        }

        /** Encodes a dynamic cloud model list + timestamp for storage in the `settings` table. */
        fun encodeCloudModelsCache(
            models: List<CloudModelOption>,
            updatedAtMs: Long = System.currentTimeMillis(),
        ): String {
            val arr = JSONArray()
            for (m in models) {
                val o = JSONObject()
                    .put("id", m.id)
                    .put("label", m.label)
                    .put("vision", m.vision)
                if (m.contextTokens != null && m.contextTokens > 0) {
                    o.put("contextTokens", m.contextTokens)
                }
                arr.put(o)
            }
            return JSONObject()
                .put("updatedAtMs", updatedAtMs)
                .put("models", arr)
                .toString()
        }

        /** Decodes a cached dynamic cloud model list + timestamp from the `settings` table. */
        fun decodeCloudModelsCache(raw: String?): CachedCloudCatalog {
            if (raw.isNullOrBlank()) return CachedCloudCatalog(emptyList(), 0L)
            val root = runCatching { JSONObject(raw) }.getOrNull()
                ?: return CachedCloudCatalog(emptyList(), 0L)
            val updatedAtMs = root.optLong("updatedAtMs", 0L)
            val arr = root.optJSONArray("models") ?: return CachedCloudCatalog(emptyList(), updatedAtMs)
            val out = ArrayList<CloudModelOption>(arr.length())
            val seen = HashSet<String>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                if (id.isEmpty() || !seen.add(id)) continue
                val label = o.optString("label").trim().ifBlank { id }
                val vision = o.optBoolean("vision", true)
                val contextTokens = if (o.has("contextTokens") && !o.isNull("contextTokens")) {
                    o.optInt("contextTokens", -1).takeIf { it > 0 }
                } else {
                    null
                }
                out += CloudModelOption(
                    id = id,
                    label = label,
                    vision = vision,
                    contextTokens = contextTokens,
                )
            }
            return CachedCloudCatalog(out, updatedAtMs)
        }

        /** Pass and Codes are permanently prohibited from cloud inference inside Layer. */
        val CLOUD_PROHIBITED_PACKAGES = setOf(
            "dev.mandel.layer.pass",
            "dev.mandel.layer.totp",
        )

        fun isCloudProhibited(principal: String): Boolean = principal in CLOUD_PROHIBITED_PACKAGES
    }
}

private object KeystoreCrypto {
    private const val ALIAS = "layer_inference_aes_v1"
    private const val PROVIDER = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private val KEY_LOCK = Any()

    private fun getKeyOrNull(): SecretKey? {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        return ks.getKey(ALIAS, null) as? SecretKey
    }

    private fun getOrCreateKey(context: Context): SecretKey {
        getKeyOrNull()?.let { return it }
        synchronized(KEY_LOCK) {
            getKeyOrNull()?.let { return it }
            val lockFile = File(context.noBackupFilesDir, "inference/.keystore.lock").apply {
                parentFile?.mkdirs()
            }
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use {
                    getKeyOrNull()?.let { return it }
                    val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
                    val spec = KeyGenParameterSpec.Builder(
                        ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .setUserAuthenticationRequired(false)
                        .build()
                    gen.init(spec)
                    return gen.generateKey()
                }
            }
        }
    }

    fun encrypt(context: Context, plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey(context))
        val iv = cipher.iv
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + ct.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(ct, 0, combined, 1 + iv.size, ct.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    fun decrypt(encoded: String): String {
        val key = getKeyOrNull() ?: throw IllegalStateException("Keystore AES key is not present.")
        val raw = Base64.decode(encoded, Base64.NO_WRAP)
        require(raw.size > 2) { "Malformed encrypted payload." }
        val ivLen = raw[0].toInt() and 0xff
        require(ivLen > 0 && raw.size > 1 + ivLen) { "Malformed IV length." }
        val iv = raw.copyOfRange(1, 1 + ivLen)
        val ct = raw.copyOfRange(1 + ivLen, raw.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }
}
