package dev.mandel.layer.inference

import android.content.Context
import dev.mandel.layer.client.inference.InputModality
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.inference.providers.ChatGptAuth
import dev.mandel.layer.inference.providers.OpenAiResponsesEngine
import dev.mandel.layer.inference.providers.OpenRouterEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Unified descriptor for a dynamically fetched cloud model across OpenRouter, ChatGPT SIWC,
 * and OpenAI API accounts.
 */
data class CloudModelOption(
    val id: String,
    val label: String,
    val vision: Boolean = true,
    val contextTokens: Int? = null,
) {
    /** Backward-compatible alias for [vision]. */
    val supportsVision: Boolean get() = vision
}

/**
 * Snapshot of a cached dynamic cloud model list persisted in [InferenceStore].
 */
data class CachedCloudCatalog(
    val models: List<CloudModelOption>,
    val updatedAtMs: Long,
)

/**
 * Result of refreshing a connected cloud account's live model catalog and reconciling its active model.
 */
data class CloudModelRefreshResult(
    val accountId: String,
    val models: List<CloudModelOption>,
    val selectedModelId: String?,
)

/**
 * Shared helpers for fetching, caching, selecting, and naming live cloud models across
 * OpenRouter, ChatGPT SIWC, and OpenAI API.
 */
object CloudModelCatalog {
    /**
     * Resolves a human-readable model label from [cachedModels] first, falling back to
     * `modelId.substringAfterLast('/')` (no hard-coded model-name table).
     */
    fun resolveLabel(modelId: String, cachedModels: List<CloudModelOption>): String {
        val trimmed = modelId.trim()
        if (trimmed.isEmpty()) return ""
        return cachedModels.firstOrNull { it.id == trimmed }?.label?.takeIf { it.isNotBlank() }
            ?: trimmed.substringAfterLast('/').ifBlank { trimmed }
    }

    /**
     * Picks the active model ID for an account given [currentModelId] and freshly fetched
     * [liveModels] (in server order):
     * - If [liveModels] is non-empty and [currentModelId] is blank or missing from [liveModels],
     *   picks `liveModels.first().id` (the server's top model, never a hard-coded deprecated slug).
     * - If [currentModelId] is present in [liveModels], preserves the user's selection.
     * - If [liveModels] is empty, preserves [currentModelId] (if non-blank).
     */
    fun selectActiveModel(currentModelId: String?, liveModels: List<CloudModelOption>): String? {
        val cur = currentModelId?.trim()?.takeIf { it.isNotEmpty() }
        if (liveModels.isEmpty()) return cur
        if (cur != null && liveModels.any { it.id == cur }) return cur
        return liveModels.first().id
    }

    /**
     * Fetches the live model list for [account] without mutating [InferenceStore].
     */
    suspend fun fetchModels(
        account: CloudAccount,
        chatGptAuth: ChatGptAuth,
    ): Result<List<CloudModelOption>> = when (account.provider) {
        Provider.OPENROUTER -> OpenRouterEngine.fetchAllModels(account.secret)
        Provider.OPENAI_API -> OpenAiResponsesEngine.fetchOpenAiApiModels(account.secret)
        Provider.CHATGPT -> {
            val token = chatGptAuth.getValidAccessToken().getOrElse { e ->
                if (e is CancellationException) throw e
                return Result.failure(e)
            }
            OpenAiResponsesEngine.fetchChatGptModels(token)
        }
        else -> Result.failure(IllegalArgumentException("Unsupported cloud provider: ${account.provider}"))
    }

    /**
     * Refreshes ONLY the cached catalog for [accountId] without changing the account's active
     * `meta.model`. If `meta.model` was blank and a prior cached fallback was active and still
     * exists in the refreshed catalog, pins it so the active model never silently shifts.
     */
    suspend fun refreshCatalogOnly(
        store: InferenceStore,
        chatGptAuth: ChatGptAuth,
        accountId: String,
    ): Result<CachedCloudCatalog> {
        val account = withContext(Dispatchers.IO) { store.getAccount(accountId) }
            ?: return Result.failure(IllegalStateException("Account '$accountId' is not connected."))
        val priorCache = withContext(Dispatchers.IO) { store.getCachedCloudCatalog(accountId) }
        val fetched = fetchModels(account, chatGptAuth)
        return fetched.map { models ->
            val nowMs = System.currentTimeMillis()
            withContext(Dispatchers.IO) {
                val freshAcc = store.getAccount(accountId)
                if (freshAcc != null) {
                    val explicit = freshAcc.meta.optString("model").trim()
                    if (explicit.isEmpty() && priorCache.models.isNotEmpty()) {
                        val priorFirst = priorCache.models.first().id
                        if (models.any { it.id == priorFirst }) {
                            val updatedMeta = org.json.JSONObject(freshAcc.meta.toString()).put("model", priorFirst)
                            store.updateAccountMeta(freshAcc.id, updatedMeta)
                        }
                    }
                    store.saveCachedCloudModels(accountId, models, nowMs)
                }
            }
            CachedCloudCatalog(models = models, updatedAtMs = nowMs)
        }
    }

    /**
     * Fetches the live model catalog for connected [accountId], saves it in [InferenceStore],
     * and reconciles the account's active `meta.model` if unset or no longer present.
     */
    suspend fun refreshAccount(
        store: InferenceStore,
        chatGptAuth: ChatGptAuth,
        accountId: String,
    ): Result<CloudModelRefreshResult> {
        val account = withContext(Dispatchers.IO) { store.getAccount(accountId) }
            ?: return Result.failure(IllegalStateException("Account '$accountId' is not connected."))
        val fetched = fetchModels(account, chatGptAuth)
        return fetched.map { models ->
            val selected = withContext(Dispatchers.IO) {
                store.applyLiveCloudModels(accountId, models)
            }
            CloudModelRefreshResult(
                accountId = accountId,
                models = models,
                selectedModelId = selected,
            )
        }
    }
}

/**
 * Curated per-provider defaults, projection, and local search for Layer's offered cloud models.
 */
object CloudModelOffers {
    const val MAX_EXPLICIT_OFFERS = 20

    fun defaults(provider: Provider): List<String> = when (provider) {
        Provider.OPENROUTER -> listOf(
            "anthropic/claude-sonnet-5.6",
            "anthropic/claude-opus-5.6",
            "anthropic/claude-haiku-5.5",
        )
        Provider.CHATGPT -> listOf(
            "gpt-5.4",
            "gpt-5.4-mini",
        )
        Provider.OPENAI_API -> listOf(
            "gpt-5.4",
            "gpt-5.4-mini",
        )
        else -> emptyList()
    }

    data class ProjectedOffer(
        val id: String,
        val modelId: String,
        val label: String,
        val vision: Boolean,
        val contextTokens: Int?,
        val options: CloudModelOptions,
        val effectiveOptions: CloudModelOptions,
        val active: Boolean,
    )

    /**
     * Backward-compatible overload projecting bare [CloudModelOption]s for existing callers/tests.
     */
    fun visibleOffers(
        provider: Provider,
        activeModelId: String,
        explicitOfferIds: List<String>?,
        catalog: List<CloudModelOption>,
    ): List<CloudModelOption> {
        val byId = catalog.associateBy { it.id }
        val active = byId[activeModelId] ?: CloudModelOption(
            id = activeModelId,
            label = CloudModelCatalog.resolveLabel(activeModelId, catalog),
            vision = true,
            contextTokens = null,
        )
        val ids = explicitOfferIds ?: defaults(provider)
        val alternatives = ids.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != activeModelId }
            .distinct()
            .mapNotNull(byId::get)
            .toList()
        return listOf(active) + alternatives
    }

    /**
     * Unified projection for capabilities, search, and routing.
     * - Active entry always appears first, preserving any configured options/label for `activeModelId`.
     * - Configured alternatives (including `preset:` variants) appear in stored order when their
     *   upstream `modelId` is present in [catalog] (or equals [activeModelId]).
     * - Hidden entries (`offered == false`) are excluded from picker projection but retained for
     *   direct route resolution so existing chats keep their privacy/routing config.
     */
    fun projectOffers(
        account: CloudAccount,
        activeModelId: String,
        storedOffers: List<CloudModelOffer>?,
        catalog: List<CloudModelOption>,
    ): List<ProjectedOffer> {
        val byId = catalog.associateBy { it.id }
        val storedById = storedOffers?.associateBy { it.id }.orEmpty()

        fun toProjected(offer: CloudModelOffer, isActive: Boolean): ProjectedOffer? {
            val cat = byId[offer.modelId]
            if (!isActive && cat == null && offer.modelId != activeModelId) return null
            val resolvedLabel = offer.label?.takeIf { it.isNotBlank() }
                ?: cat?.label?.takeIf { it.isNotBlank() }
                ?: CloudModelCatalog.resolveLabel(offer.modelId, catalog)
            val eff = CloudModelOptionsCodec.enforceAccountPolicy(account, offer.options)
            return ProjectedOffer(
                id = offer.id,
                modelId = offer.modelId,
                label = resolvedLabel,
                vision = cat?.vision ?: true,
                contextTokens = cat?.contextTokens?.takeIf { it > 0 },
                options = offer.options,
                effectiveOptions = eff,
                active = isActive,
            )
        }

        val activeOffer = storedById[activeModelId] ?: CloudModelOffer(activeModelId, activeModelId)
        val out = ArrayList<ProjectedOffer>()
        toProjected(activeOffer, isActive = true)?.let(out::add)

        val candidates: List<CloudModelOffer> = storedOffers
            ?: defaults(account.provider).map { CloudModelOffer(it, it) }
        val seen = hashSetOf(activeModelId)
        for (offer in candidates) {
            if (!offer.offered || !seen.add(offer.id)) continue
            toProjected(offer, isActive = false)?.let(out::add)
        }
        return out
    }

    data class SearchSource(
        val accountId: String,
        val provider: Provider,
        val activeModelId: String,
        val offeredIds: Set<String>,
        val catalog: List<CloudModelOption>,
        val presetsByModelId: Map<String, List<String>> = emptyMap(),
    )

    fun search(
        query: String,
        sources: List<SearchSource>,
        limit: Int = 20,
    ): Pair<List<dev.mandel.layer.client.inference.CloudModelSearchMatch>, Boolean> {
        val q = query.trim().lowercase(java.util.Locale.US)
        val capped = limit.coerceIn(1, 50)
        data class Ranked(
            val rank: Int,
            val offered: Boolean,
            val order: Int,
            val match: dev.mandel.layer.client.inference.CloudModelSearchMatch,
        )
        val hits = ArrayList<Ranked>()
        var seq = 0
        for (src in sources) {
            for (opt in src.catalog) {
                val idLow = opt.id.lowercase(java.util.Locale.US)
                val labelLow = opt.label.lowercase(java.util.Locale.US)
                val rank = when {
                    q.isEmpty() -> if (opt.id == src.activeModelId) 0 else if (opt.id in src.offeredIds) 1 else 2
                    idLow == q -> 0
                    labelLow == q -> 1
                    idLow.startsWith(q) || labelLow.startsWith(q) -> 2
                    idLow.contains(q) || labelLow.contains(q) -> 3
                    else -> continue
                }
                val isActive = opt.id == src.activeModelId
                val isOffered = isActive || opt.id in src.offeredIds
                hits += Ranked(
                    rank = rank,
                    offered = isOffered,
                    order = seq++,
                    match = dev.mandel.layer.client.inference.CloudModelSearchMatch(
                        accountId = src.accountId,
                        provider = src.provider,
                        modelId = opt.id,
                        label = opt.label,
                        vision = opt.vision,
                        contextTokens = opt.contextTokens?.takeIf { it > 0 },
                        active = isActive,
                        offered = isOffered,
                        presetIds = src.presetsByModelId[opt.id].orEmpty(),
                    ),
                )
            }
        }
        hits.sortWith(compareBy<Ranked>({ it.rank }, { if (it.offered) 0 else 1 }, { it.order }))
        val more = hits.size > capped
        return hits.take(capped).map { it.match } to more
    }
}

enum class ModelKind {
    GENERATION,
    TRANSCRIPTION,
    SYNTHESIS,
}

enum class AsrArchitecture {
    NONE,
    NEMO_TRANSDUCER,
    NEMO_CTC,
    SENSE_VOICE,
}

data class ArchiveMember(
    val fileName: String,
    val archivePath: String,
    val sizeBytes: Long,
    val sha256: String,
)

data class InstalledAssetSpec(
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
)

data class ModelAsset(
    val fileName: String,
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
    val archiveMembers: List<ArchiveMember> = emptyList(),
    /** Optional on-device post-download Q8_0 GGUF quantization target (replaces downloaded F16/F32 file). */
    val postQuantizeQ8: InstalledAssetSpec? = null,
) {
    val isTarBz2Archive: Boolean
        get() = archiveMembers.isNotEmpty()
}

data class LocalModelSpec(
    val id: String,
    val label: String,
    val subtitle: String,
    val downloadUrl: String,
    val expectedBytes: Long,
    val sha256: String,
    val inputs: Set<InputModality>,
    val contextTokens: Int,
    val kind: ModelKind = ModelKind.GENERATION,
    val revision: String = "r1",
    val languages: Set<String> = emptySet(),
    val assets: List<ModelAsset> = emptyList(),
    val attribution: String? = null,
    val segmentTimestamps: Boolean = false,
    val wordTimestamps: Boolean = false,
    val architecture: AsrArchitecture = AsrArchitecture.NONE,
    val parallelWorkersCap: Int = 1,
    val family: String = "",
    val supportsCloning: Boolean = false,
) {
    val isMultiFile: Boolean
        get() = assets.isNotEmpty()

    /** Final verified files expected inside `installedDir` once downloads/extractions complete. */
    val installedAssets: List<InstalledAssetSpec>
        get() = assets.flatMap { asset ->
            when {
                asset.isTarBz2Archive -> asset.archiveMembers.map { m ->
                    InstalledAssetSpec(fileName = m.fileName, sizeBytes = m.sizeBytes, sha256 = m.sha256)
                }
                asset.postQuantizeQ8 != null -> listOf(asset.postQuantizeQ8)
                else -> listOf(InstalledAssetSpec(fileName = asset.fileName, sizeBytes = asset.sizeBytes, sha256 = asset.sha256))
            }
        }
}

/**
 * Pinned catalog of verified local on-device models stored once in Layer's
 * `noBackupFilesDir/inference/models/` directory and shared across all approved Layer apps.
 *
 * - [LOCAL_MODELS] lists local generation models (Gemma 4 `.litertlm`) for backward compatibility.
 * - [ASR_MODELS] lists local speech transcription models ordered fastest-default first:
 *   Parakeet 110M -> Parakeet TDT 0.6B v2 -> SenseVoice Small.
 * - [ALL_MODELS] includes voice synthesis for download management and storage accounting.
 */
object ModelCatalog {
    const val GEMMA_4_E2B_ID = "gemma-4-e2b"
    const val GEMMA_4_E4B_ID = "gemma-4-e4b"

    const val PARAKEET_CTC_110M_ID = "parakeet-tdt-ctc-110m-en-int8"
    const val PARAKEET_CTC_110M_REVISION = "r1"
    const val SENSE_VOICE_SMALL_ID = "sense-voice-small-int8"
    const val SENSE_VOICE_SMALL_REVISION = "r1"
    const val PARAKEET_TDT_V2_ID = "parakeet-tdt-0.6b-v2-int8"
    const val PARAKEET_TDT_V2_REVISION = "r1"

    const val ASSET_MODEL = "model.int8.onnx"
    const val ASSET_ENCODER = "encoder.int8.onnx"
    const val ASSET_DECODER = "decoder.int8.onnx"
    const val ASSET_JOINER = "joiner.int8.onnx"
    const val ASSET_TOKENS = "tokens.txt"
    const val ASSET_SILERO_VAD = "silero_vad.onnx"

    private val SILERO_VAD_ASSET = ModelAsset(
        fileName = ASSET_SILERO_VAD,
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
        sizeBytes = 643_854L,
        sha256 = "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6",
    )

    private val PARAKEET_CTC_110M_ASSETS: List<ModelAsset> = listOf(
        ModelAsset(
            fileName = "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8.tar.bz2",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8.tar.bz2",
            sizeBytes = 104_337_827L,
            sha256 = "17f945007b52ccd8b7200ffc7c5652e9e8e961dfdf479cefcabd06cf5703630b",
            archiveMembers = listOf(
                ArchiveMember(
                    fileName = ASSET_MODEL,
                    archivePath = "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8/model.int8.onnx",
                    sizeBytes = 131_652_171L,
                    sha256 = "9177a9146cf32ee0cc8152276ef95116f312018d316be37ccf57f7efea81fc1a",
                ),
                ArchiveMember(
                    fileName = ASSET_TOKENS,
                    archivePath = "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8/tokens.txt",
                    sizeBytes = 9_953L,
                    sha256 = "450e56bd2f036fe5b6aa821865838cc5aa9d8b0106134ce9a9ba0664abe6cd10",
                ),
            ),
        ),
        SILERO_VAD_ASSET,
    )

    private val SENSE_VOICE_SMALL_ASSETS: List<ModelAsset> = listOf(
        ModelAsset(
            fileName = ASSET_MODEL,
            url = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09/resolve/main/model.int8.onnx",
            sizeBytes = 237_115_547L,
            sha256 = "12ca1a2ae7ecf3e0019ef2822307ee0b5cadc9196569e379b4c4026f8205276d",
        ),
        ModelAsset(
            fileName = ASSET_TOKENS,
            url = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09/resolve/main/tokens.txt",
            sizeBytes = 315_894L,
            sha256 = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
        ),
        SILERO_VAD_ASSET,
    )

    private val PARAKEET_ASSETS: List<ModelAsset> = listOf(
        ModelAsset(
            fileName = ASSET_ENCODER,
            url = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8/resolve/main/encoder.int8.onnx",
            sizeBytes = 652_282_309L,
            sha256 = "92a10bd9c23936ea0566c29f963bc57c2a5df4261b6a8921c39abea66557ca8b",
        ),
        ModelAsset(
            fileName = ASSET_DECODER,
            url = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8/resolve/main/decoder.int8.onnx",
            sizeBytes = 7_257_753L,
            sha256 = "4d097bae3bac5c96018d5293ba39f1b657296102b142affda40378f38b020f41",
        ),
        ModelAsset(
            fileName = ASSET_JOINER,
            url = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8/resolve/main/joiner.int8.onnx",
            sizeBytes = 1_739_080L,
            sha256 = "77a29f3e5ac7d37074e0af465391b80f314015d5b97f0f90c6c7767f1d56f428",
        ),
        ModelAsset(
            fileName = ASSET_TOKENS,
            url = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8/resolve/main/tokens.txt",
            sizeBytes = 9_384L,
            sha256 = "ec182b70dd42113aff6c5372c75cac58c952443eb22322f57bbd7f53977d497d",
        ),
        SILERO_VAD_ASSET,
    )

    val LOCAL_MODELS: List<LocalModelSpec> = listOf(
        LocalModelSpec(
            id = GEMMA_4_E2B_ID,
            label = "Gemma 4 E2B",
            subtitle = "Fast on-device text & image understanding · 2.48 GB",
            downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
            expectedBytes = 2_481_831_936L,
            sha256 = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415",
            inputs = setOf(InputModality.TEXT, InputModality.IMAGE),
            contextTokens = 16_384,
            kind = ModelKind.GENERATION,
        ),
        LocalModelSpec(
            id = GEMMA_4_E4B_ID,
            label = "Gemma 4 E4B",
            subtitle = "Higher-quality on-device reasoning & vision · 3.49 GB",
            downloadUrl = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm",
            expectedBytes = 3_486_040_064L,
            sha256 = "5fe10535721076d52470ace26f54952b1648fbbaf5e56f707e5432a74dc5bd1d",
            inputs = setOf(InputModality.TEXT, InputModality.IMAGE),
            contextTokens = 16_384,
            kind = ModelKind.GENERATION,
        ),
    )

    private val PARAKEET_CTC_110M_SPEC = LocalModelSpec(
        id = PARAKEET_CTC_110M_ID,
        label = "Parakeet 110M",
        subtitle = "Fast on-device English · Timestamped text · 105 MB",
        downloadUrl = PARAKEET_CTC_110M_ASSETS.first().url,
        expectedBytes = PARAKEET_CTC_110M_ASSETS.sumOf { it.sizeBytes },
        sha256 = PARAKEET_CTC_110M_ASSETS.first().sha256,
        inputs = setOf(InputModality.AUDIO),
        contextTokens = 0,
        kind = ModelKind.TRANSCRIPTION,
        revision = PARAKEET_CTC_110M_REVISION,
        languages = setOf("en"),
        assets = PARAKEET_CTC_110M_ASSETS,
        attribution = "Weights: NVIDIA Parakeet TDT-CTC 110M (CC BY 4.0). ONNX export & Silero VAD runtime: Sherpa-ONNX (Apache 2.0).",
        segmentTimestamps = true,
        wordTimestamps = true,
        architecture = AsrArchitecture.NEMO_CTC,
        parallelWorkersCap = 3,
    )

    private val PARAKEET_TDT_V2_SPEC = LocalModelSpec(
        id = PARAKEET_TDT_V2_ID,
        label = "Parakeet TDT 0.6B v2",
        subtitle = "Highest-accuracy English · Timestamped text · 662 MB",
        downloadUrl = PARAKEET_ASSETS.first().url,
        expectedBytes = PARAKEET_ASSETS.sumOf { it.sizeBytes },
        sha256 = PARAKEET_ASSETS.first().sha256,
        inputs = setOf(InputModality.AUDIO),
        contextTokens = 0,
        kind = ModelKind.TRANSCRIPTION,
        revision = PARAKEET_TDT_V2_REVISION,
        languages = setOf("en"),
        assets = PARAKEET_ASSETS,
        attribution = "Weights: NVIDIA Parakeet TDT 0.6B v2 (CC BY 4.0). ONNX export & Silero VAD runtime: Sherpa-ONNX (Apache 2.0).",
        segmentTimestamps = true,
        wordTimestamps = true,
        architecture = AsrArchitecture.NEMO_TRANSDUCER,
        parallelWorkersCap = 1,
    )

    private val SENSE_VOICE_SMALL_SPEC = LocalModelSpec(
        id = SENSE_VOICE_SMALL_ID,
        label = "SenseVoice Small",
        subtitle = "Fast multilingual · EN, ZH, JA, KO, YUE · 238 MB",
        downloadUrl = SENSE_VOICE_SMALL_ASSETS.first().url,
        expectedBytes = SENSE_VOICE_SMALL_ASSETS.sumOf { it.sizeBytes },
        sha256 = SENSE_VOICE_SMALL_ASSETS.first().sha256,
        inputs = setOf(InputModality.AUDIO),
        contextTokens = 0,
        kind = ModelKind.TRANSCRIPTION,
        revision = SENSE_VOICE_SMALL_REVISION,
        languages = setOf("en", "zh", "ja", "ko", "yue"),
        assets = SENSE_VOICE_SMALL_ASSETS,
        attribution = "Weights: FunAudioLLM SenseVoice Small (Apache 2.0). ONNX export & Silero VAD runtime: Sherpa-ONNX (Apache 2.0).",
        segmentTimestamps = true,
        wordTimestamps = true,
        architecture = AsrArchitecture.SENSE_VOICE,
        parallelWorkersCap = 2,
    )

    val ASR_MODELS: List<LocalModelSpec> = listOf(
        PARAKEET_CTC_110M_SPEC,
        PARAKEET_TDT_V2_SPEC,
        SENSE_VOICE_SMALL_SPEC,
    )

    const val SUPERTONIC_TTS_INT8_ID = "supertonic-tts-int8"
    const val SUPERTONIC_TTS_INT8_REVISION = "r1"
    private const val SUPERTONIC_ROOT = "sherpa-onnx-supertonic-tts-int8-2026-03-06"

    private fun supertonicMember(name: String, bytes: Long, sha256: String) =
        ArchiveMember(name, "$SUPERTONIC_ROOT/$name", bytes, sha256)

    private val SUPERTONIC_ARCHIVE = ModelAsset(
        fileName = "$SUPERTONIC_ROOT.tar.bz2",
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/$SUPERTONIC_ROOT.tar.bz2",
        sizeBytes = 84_692_981L,
        sha256 = "8c74359f63edd5045d47747f65331f0f6dbcbc91d7e898dd756d631295fe3259",
        archiveMembers = listOf(
            supertonicMember("duration_predictor.int8.onnx", 1_521_526L,
                "6d556b3691165c364be91dc0bd894656b5949f5acd2750d8ec2f954010845011"),
            supertonicMember("text_encoder.int8.onnx", 27_431_318L,
                "dd5f535ed629f7df86071043e15f541ce1b2ab7f1bdbce4c7892b307bca79fa3"),
            supertonicMember("vector_estimator.int8.onnx", 40_686_657L,
                "9cce89801068dc998719fbc91777f99f3f4d16ee36592281f8703f32e305daa2"),
            supertonicMember("vocoder.int8.onnx", 25_977_132L,
                "db99c36fb871fbfb128b903662995f2e22213e875f2434f319f8d10ee0f10e90"),
            supertonicMember("tts.json", 8_699L,
                "ee531d9af9b80438a2ed703e22155ee6c83b12595ab22fd3bb6de94c7502fe96"),
            supertonicMember("unicode_indexer.bin", 262_144L,
                "06557ec23778a2c67130a99e28f5f550b9598fc1f04049cbb35d864549913154"),
            supertonicMember("voice.bin", 517_168L,
                "12e0919ffc641ff20858026a4c655fbd9e5c414800bb1b756c9d4011e2536325"),
        ),
    )

    const val SUPERTONIC_3_TTS_INT8_ID = "supertonic-3-tts-int8"
    private const val SUPERTONIC_3_ROOT = "sherpa-onnx-supertonic-3-tts-int8-2026-05-11"

    private fun supertonic3Member(name: String, bytes: Long, sha256: String) =
        ArchiveMember(name, "$SUPERTONIC_3_ROOT/$name", bytes, sha256)

    private val SUPERTONIC_3_ARCHIVE = ModelAsset(
        fileName = "$SUPERTONIC_3_ROOT.tar.bz2",
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/$SUPERTONIC_3_ROOT.tar.bz2",
        sizeBytes = 128_774_318L,
        sha256 = "82fa96f91c4ef8abaae3a14a3f4153facf88bed821d1f7331cec2700f432c427",
        archiveMembers = listOf(
            supertonic3Member("duration_predictor.int8.onnx", 3_700_147L,
                "c3eb91414d5ff8a7a239b7fe9e34e7e2bf8a8140d8375ffb14718b1c639325db"),
            supertonic3Member("text_encoder.int8.onnx", 36_416_150L,
                "c7befd5ea8c3119769e8a6c1486c4edc6a3bc8365c67621c881bbb774b9902ff"),
            supertonic3Member("vector_estimator.int8.onnx", 78_400_833L,
                "20cd86fa5c6effedfda0e7cffe5b0569ca401c440a0c3a1d72bf39286c0db3fd"),
            supertonic3Member("vocoder.int8.onnx", 25_991_073L,
                "e923d60f53f95eb1ce235f1dc33ec56d9c057823c96fa6f8acf98f32b0da6152"),
            supertonic3Member("tts.json", 8_253L,
                "42078d3aef1cd43ab43021f3c54f47d2d75ceb4e75f627f118890128b06a0d09"),
            supertonic3Member("unicode_indexer.bin", 262_144L,
                "8402ca48e5189a8950138580b0fff64db6f072f24ac07cd54ba8b2fbb9883b30"),
            supertonic3Member("voice.bin", 517_168L,
                "67d5209b0ee8ce6c74105ffbe12fe6a7628aea3b4ba2fcb308a4a67938a93ce8"),
        ),
    )

    const val ZONOS3_MINI_TTS_ID = "zonos3-mini-tts"
    const val ZONOS3_BACKBONE_FILE = "backbone-ptq.gguf"
    const val ZONOS3_ZAC_Q8_FILE = "zac-keep2-q8_0.gguf"
    const val ZONOS3_SPK_ENCODER_FILE = "spk-encoder.gguf"

    private const val ZONOS3_HF_BASE = "https://huggingface.co/Zyphra/ZONOS3-Mini/resolve/main/gguf"
    private val ZONOS3_ASSETS = listOf(
        ModelAsset(
            fileName = ZONOS3_BACKBONE_FILE,
            url = "$ZONOS3_HF_BASE/backbone-ptq.gguf",
            sizeBytes = 663_150_624L,
            sha256 = "66fceb6d73a8c30bde80249e4112bb308380ab7f3384fa11c8e4048115e4ceec",
        ),
        ModelAsset(
            fileName = "zac-keep2.gguf",
            url = "$ZONOS3_HF_BASE/zac-keep2.gguf",
            sizeBytes = 452_325_440L,
            sha256 = "834e5b70b88294afc3c702a478487e0664dcc6b574c16fc6167d72444aabeafd",
            postQuantizeQ8 = InstalledAssetSpec(
                fileName = ZONOS3_ZAC_Q8_FILE,
                sizeBytes = 236_625_184L,
                sha256 = "",
            ),
        ),
        ModelAsset(
            fileName = ZONOS3_SPK_ENCODER_FILE,
            url = "$ZONOS3_HF_BASE/spk-encoder.gguf",
            sizeBytes = 45_385_728L,
            sha256 = "9539f340b70be246005403b9c254732e180e85e0b3c57fb1973f0d6bc6c59bdc",
        ),
    )

    val TTS_MODELS: List<LocalModelSpec> = listOf(
        LocalModelSpec(
            id = SUPERTONIC_TTS_INT8_ID,
            label = "Supertonic TTS",
            subtitle = "Fast on-device neural voice · 10 voices · 85 MB",
            downloadUrl = SUPERTONIC_ARCHIVE.url,
            expectedBytes = SUPERTONIC_ARCHIVE.sizeBytes,
            sha256 = SUPERTONIC_ARCHIVE.sha256,
            inputs = setOf(InputModality.TEXT),
            contextTokens = 0,
            family = "supertonic",
            kind = ModelKind.SYNTHESIS,
            revision = SUPERTONIC_TTS_INT8_REVISION,
            languages = setOf("en", "ko", "es", "pt", "fr"),
            assets = listOf(SUPERTONIC_ARCHIVE),
            attribution = "Weights: Supertone Supertonic (OpenRAIL-M / MIT). ONNX export & runtime: Sherpa-ONNX (Apache 2.0).",
        ),
        LocalModelSpec(
            id = SUPERTONIC_3_TTS_INT8_ID,
            label = "Supertonic 3 TTS",
            subtitle = "Higher-quality on-device voice · 10 voices · 129 MB",
            downloadUrl = SUPERTONIC_3_ARCHIVE.url,
            expectedBytes = SUPERTONIC_3_ARCHIVE.sizeBytes,
            sha256 = SUPERTONIC_3_ARCHIVE.sha256,
            inputs = setOf(InputModality.TEXT),
            contextTokens = 0,
            family = "supertonic",
            kind = ModelKind.SYNTHESIS,
            revision = "r1",
            languages = setOf("en", "ko", "es", "pt", "fr"),
            assets = listOf(SUPERTONIC_3_ARCHIVE),
            attribution = "Weights: Supertone Supertonic 3 (OpenRAIL-M). ONNX export & runtime: Sherpa-ONNX (Apache 2.0).",
        ),
        LocalModelSpec(
            id = ZONOS3_MINI_TTS_ID,
            label = "ZONOS3-Mini Voice Clone",
            subtitle = "Natural on-device voice + cloning · ~900 MB kept",
            downloadUrl = ZONOS3_ASSETS.first().url,
            expectedBytes = ZONOS3_ASSETS.sumOf { it.sizeBytes },
            sha256 = "",
            inputs = setOf(InputModality.TEXT),
            contextTokens = 0,
            family = "zonos",
            supportsCloning = true,
            kind = ModelKind.SYNTHESIS,
            revision = "r1",
            languages = setOf("en"),
            assets = ZONOS3_ASSETS,
            attribution = "Weights & runtime: Zyphra ZONOS3-Mini (Apache 2.0), GGML & Arm KleidiAI.",
        ),
    )

    val ALL_MODELS: List<LocalModelSpec> = LOCAL_MODELS + ASR_MODELS + TTS_MODELS

    fun ttsById(id: String): LocalModelSpec? = TTS_MODELS.firstOrNull { it.id == id }

    fun isTtsModel(id: String): Boolean = ttsById(id) != null

    fun byId(id: String): LocalModelSpec? = ALL_MODELS.firstOrNull { it.id == id }

    fun gemmaById(id: String): LocalModelSpec? = LOCAL_MODELS.firstOrNull { it.id == id }

    fun asrById(id: String): LocalModelSpec? = ASR_MODELS.firstOrNull { it.id == id }

    fun isAsrModel(id: String): Boolean = asrById(id) != null

    /**
     * Resolves the active on-device ASR model:
     * 1. [preferredId] if it is a valid ASR model and currently installed.
     * 2. Otherwise the first installed model in [catalog] order (Parakeet 110M -> Parakeet TDT 0.6B v2 -> SenseVoice Small).
     * 3. Otherwise [preferredId] if it is a valid ASR spec, else `catalog.first()`.
     */
    fun resolvePreferredAsr(context: Context, preferredId: String?): LocalModelSpec =
        resolvePreferredAsr(preferredId = preferredId, isInstalled = { id -> isInstalled(context, id) })

    /** Pure testable overload of [resolvePreferredAsr]. */
    fun resolvePreferredAsr(
        preferredId: String?,
        isInstalled: (String) -> Boolean,
        catalog: List<LocalModelSpec> = ASR_MODELS,
    ): LocalModelSpec = resolvePreferred(preferredId, isInstalled, catalog)

    fun resolvePreferredTts(context: Context, preferredId: String?): LocalModelSpec =
        resolvePreferredTts(preferredId) { isInstalled(context, it) }

    fun resolvePreferredTts(preferredId: String?, isInstalled: (String) -> Boolean): LocalModelSpec =
        resolvePreferred(preferredId, isInstalled, TTS_MODELS)

    private fun resolvePreferred(
        preferredId: String?, isInstalled: (String) -> Boolean, catalog: List<LocalModelSpec>,
    ): LocalModelSpec {
        val clean = preferredId?.trim()?.takeIf { it.isNotEmpty() }
        val preferredSpec = clean?.let { id -> catalog.firstOrNull { it.id == id } }
        if (preferredSpec != null && isInstalled(preferredSpec.id)) {
            return preferredSpec
        }
        catalog.firstOrNull { isInstalled(it.id) }?.let { return it }
        if (preferredSpec != null) {
            return preferredSpec
        }
        return catalog.first()
    }

    /**
     * Returns [ASR_MODELS] with [resolvePreferredAsr] placed first, followed by the remaining
     * models in canonical catalog order.
     */
    fun orderedAsrModels(context: Context, preferredId: String?): List<LocalModelSpec> =
        orderedAsrModels(preferredId = preferredId, isInstalled = { id -> isInstalled(context, id) })

    /** Pure testable overload of [orderedAsrModels]. */
    fun orderedAsrModels(
        preferredId: String?,
        isInstalled: (String) -> Boolean,
        catalog: List<LocalModelSpec> = ASR_MODELS,
    ): List<LocalModelSpec> {
        val active = resolvePreferredAsr(preferredId, isInstalled, catalog)
        return listOf(active) + catalog.filter { it.id != active.id }
    }

    fun modelsRoot(context: Context): File = File(context.noBackupFilesDir, "inference/models").apply { mkdirs() }

    fun downloadsRoot(context: Context): File = File(context.noBackupFilesDir, "inference/downloads").apply { mkdirs() }

    /** Persistent runtime weight/shader cache (stored in noBackupFilesDir so Android doesn't purge it). */
    fun cacheRoot(context: Context): File = File(context.noBackupFilesDir, "inference/rt_cache").apply { mkdirs() }

    fun installedFile(context: Context, modelId: String): File =
        File(File(modelsRoot(context), modelId), "model.litertlm")

    fun installedDir(context: Context, modelId: String): File {
        val spec = byId(modelId)
        return if (spec != null && spec.isMultiFile) {
            File(File(modelsRoot(context), modelId), spec.revision)
        } else {
            File(modelsRoot(context), modelId)
        }
    }

    fun installedAssetFile(context: Context, modelId: String, fileName: String): File =
        File(installedDir(context, modelId), fileName)

    fun readyMarker(context: Context, modelId: String): File =
        File(installedDir(context, modelId), "READY")

    fun partFile(context: Context, modelId: String): File =
        File(downloadsRoot(context), "$modelId.part")

    fun stagingDir(context: Context, modelId: String): File =
        File(downloadsRoot(context), "$modelId.staging")

    fun isInstalled(context: Context, modelId: String): Boolean {
        val spec = byId(modelId) ?: return false
        return if (spec.isMultiFile) {
            val marker = readyMarker(context, modelId)
            if (!marker.exists()) return false
            spec.installedAssets.all { asset ->
                val f = installedAssetFile(context, modelId, asset.fileName)
                f.exists() && f.length() == asset.sizeBytes
            }
        } else {
            val f = installedFile(context, modelId)
            f.exists() && f.length() == spec.expectedBytes
        }
    }

    /** Total bytes on disk for [modelId], including installed files and any partial/staged download. */
    fun diskUsageBytes(context: Context, modelId: String): Long {
        val spec = byId(modelId) ?: return 0L
        return if (spec.isMultiFile) {
            dirSizeBytes(File(modelsRoot(context), modelId)) + dirSizeBytes(stagingDir(context, modelId))
        } else {
            val f = installedFile(context, modelId)
            val part = partFile(context, modelId)
            (if (f.exists()) f.length() else 0L) + (if (part.exists()) part.length() else 0L)
        }
    }

    fun totalDiskUsageBytes(context: Context): Long =
        ALL_MODELS.sumOf { diskUsageBytes(context, it.id) }

    internal fun dirSizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }
}
