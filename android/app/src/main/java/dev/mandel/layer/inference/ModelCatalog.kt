package dev.mandel.layer.inference

import android.content.Context
import android.os.Build
import dev.mandel.layer.client.inference.InputModality
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.inference.providers.ChatGptAuth
import dev.mandel.layer.inference.providers.OpenAiResponsesEngine
import dev.mandel.layer.inference.providers.OpenRouterEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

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
        val fetched = when (account.provider) {
            Provider.OPENROUTER -> OpenRouterEngine.fetchAllModels(account.secret)
            Provider.OPENAI_API -> OpenAiResponsesEngine.fetchOpenAiApiModels(account.secret)
            Provider.CHATGPT -> {
                val token = chatGptAuth.getValidAccessToken().getOrElse { e ->
                    if (e is CancellationException) throw e
                    return Result.failure(e)
                }
                OpenAiResponsesEngine.fetchChatGptModels(token)
            }
            else -> return Result.failure(IllegalArgumentException("Unsupported cloud provider: ${account.provider}"))
        }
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

enum class ModelKind {
    GENERATION,
    TRANSCRIPTION,
}

enum class AsrArchitecture {
    NONE,
    NEMO_TRANSDUCER,
    NEMO_CTC,
    SENSE_VOICE,
    LITERT_AUDIO_TRANSCRIBER,
}

/**
 * Detected Google Tensor SoC generation for selecting AOT-compiled LiteRT NPU/TPU bundles.
 */
enum class TensorSoc {
    TENSOR_G6,
    TENSOR_G5,
    OTHER,
    ;

    val isTensorTpu: Boolean
        get() = this == TENSOR_G6 || this == TENSOR_G5
}

/**
 * Pure, unit-testable Google Tensor SoC detector using `Build.SOC_MANUFACTURER` + `Build.SOC_MODEL`
 * (API 31+) with fallback checks on `Build.HARDWARE` and `Build.BOARD`.
 */
object DeviceSoc {
    private val TENSOR_G6_REGEX = Regex("""(?i)(?:^|[^a-z0-9])tensor[\s_-]*g6(?:$|[^a-z0-9])""")
    private val TENSOR_G5_REGEX = Regex("""(?i)(?:^|[^a-z0-9])tensor[\s_-]*g5(?:$|[^a-z0-9])""")
    private val BARE_G6_REGEX = Regex("""(?i)(?:^|[^a-z0-9])g6(?:$|[^a-z0-9])""")
    private val BARE_G5_REGEX = Regex("""(?i)(?:^|[^a-z0-9])g5(?:$|[^a-z0-9])""")

    fun currentSocManufacturer(): String = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER.orEmpty() else ""
    }.getOrDefault("")

    fun currentSocModel(): String = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.orEmpty() else ""
    }.getOrDefault("")

    fun currentHardware(): String = runCatching { Build.HARDWARE.orEmpty() }.getOrDefault("")

    fun currentBoard(): String = runCatching { Build.BOARD.orEmpty() }.getOrDefault("")

    fun detectTensorSoc(
        socModel: String = currentSocModel(),
        hardware: String = currentHardware(),
        board: String = currentBoard(),
        socManufacturer: String = currentSocManufacturer(),
    ): TensorSoc {
        val cleanManufacturer = socManufacturer.trim()
        val isGoogleManufacturer = cleanManufacturer.contains("google", ignoreCase = true)
        if (cleanManufacturer.isNotEmpty() && !isGoogleManufacturer) {
            return TensorSoc.OTHER
        }

        val cleanSoc = socModel.trim().lowercase(Locale.ROOT)
        if (cleanSoc.isNotEmpty()) {
            if (TENSOR_G6_REGEX.containsMatchIn(cleanSoc)) return TensorSoc.TENSOR_G6
            if (TENSOR_G5_REGEX.containsMatchIn(cleanSoc)) return TensorSoc.TENSOR_G5
            if (isGoogleManufacturer) {
                if (BARE_G6_REGEX.containsMatchIn(cleanSoc)) return TensorSoc.TENSOR_G6
                if (BARE_G5_REGEX.containsMatchIn(cleanSoc)) return TensorSoc.TENSOR_G5
            }
        }
        val fallback = "${hardware.trim()} ${board.trim()}".trim().lowercase(Locale.ROOT)
        if (fallback.isNotEmpty()) {
            if (TENSOR_G6_REGEX.containsMatchIn(fallback)) return TensorSoc.TENSOR_G6
            if (TENSOR_G5_REGEX.containsMatchIn(fallback)) return TensorSoc.TENSOR_G5
        }
        return TensorSoc.OTHER
    }

    val current: TensorSoc
        get() = detectTensorSoc()

    fun tpuDisplayLabel(soc: TensorSoc = detectTensorSoc()): String? = when (soc) {
        TensorSoc.TENSOR_G6 -> "Tensor G6 TPU"
        TensorSoc.TENSOR_G5 -> "Tensor G5 TPU"
        TensorSoc.OTHER -> null
    }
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
) {
    val isMultiFile: Boolean
        get() = assets.isNotEmpty()

    /** Final verified files expected inside `installedDir` once downloads/extractions complete. */
    val installedAssets: List<InstalledAssetSpec>
        get() = assets.flatMap { asset ->
            if (asset.isTarBz2Archive) {
                asset.archiveMembers.map { m ->
                    InstalledAssetSpec(fileName = m.fileName, sizeBytes = m.sizeBytes, sha256 = m.sha256)
                }
            } else {
                listOf(InstalledAssetSpec(fileName = asset.fileName, sizeBytes = asset.sizeBytes, sha256 = asset.sha256))
            }
        }
}

/**
 * Pinned catalog of verified local on-device models stored once in Layer's
 * `noBackupFilesDir/inference/models/` directory and shared across all approved Layer apps.
 *
 * - [LOCAL_MODELS] lists local generation models (Gemma 4 `.litertlm`) for backward compatibility.
 * - [ASR_MODELS] lists local speech transcription models ordered fastest-default first:
 *   Parakeet 110M CTC -> SenseVoice Small (Multilingual) -> Parakeet TDT 0.6B v2.
 * - [ALL_MODELS] combines both for download management and storage accounting.
 */
object ModelCatalog {
    const val GEMMA_4_E2B_ID = "gemma-4-e2b"
    const val GEMMA_4_E4B_ID = "gemma-4-e4b"

    const val PARAKEET_V3_TPU_ID = "parakeet-tdt-0.6b-v3-tpu"
    const val PARAKEET_V3_G6_REVISION = "r1-g6"
    const val PARAKEET_V3_G5_REVISION = "r1-g5"
    const val PARAKEET_V3_CPU_REVISION = "r1-cpu"

    const val PARAKEET_CTC_110M_ID = "parakeet-tdt-ctc-110m-en-int8"
    const val PARAKEET_CTC_110M_REVISION = "r1"
    const val SENSE_VOICE_SMALL_ID = "sense-voice-small-int8"
    const val SENSE_VOICE_SMALL_REVISION = "r1"
    const val PARAKEET_TDT_V2_ID = "parakeet-tdt-0.6b-v2-int8"
    const val PARAKEET_TDT_V2_REVISION = "r1"

    const val ASSET_LITERT_MODEL = "model.litertlm"
    const val ASSET_MODEL = "model.int8.onnx"
    const val ASSET_ENCODER = "encoder.int8.onnx"
    const val ASSET_DECODER = "decoder.int8.onnx"
    const val ASSET_JOINER = "joiner.int8.onnx"
    const val ASSET_TOKENS = "tokens.txt"
    const val ASSET_SILERO_VAD = "silero_vad.onnx"

    /** All 25 European languages supported by NVIDIA Parakeet TDT 0.6B v3. */
    val PARAKEET_V3_LANGUAGES: Set<String> = setOf(
        "en", "bg", "hr", "cs", "da", "nl", "et", "fi", "fr", "de",
        "el", "hu", "it", "lv", "lt", "mt", "pl", "pt", "ro", "sk",
        "sl", "es", "sv", "ru", "uk",
    )

    private val PARAKEET_V3_G6_ASSET = ModelAsset(
        fileName = ASSET_LITERT_MODEL,
        url = "https://huggingface.co/litert-community/parakeet-tdt-0.6b-v3/resolve/main/parakeet_tdt_0.6b_v3_5s_i8_stateful_Google_Tensor_G6.litertlm",
        sizeBytes = 761_676_464L,
        sha256 = "eb2b1287c98b817c8dbe836a4148fea08b727887489edb753a693ba0e83d205f",
    )

    private val PARAKEET_V3_G5_ASSET = ModelAsset(
        fileName = ASSET_LITERT_MODEL,
        url = "https://huggingface.co/litert-community/parakeet-tdt-0.6b-v3/resolve/main/parakeet_tdt_0.6b_v3_5s_i8_stateful_Google_Tensor_G5.litertlm",
        sizeBytes = 722_972_848L,
        sha256 = "67af330fd9b012d45f0a5f8af853a66be54310f2381f9a7a6eef21488540e2be",
    )

    private val PARAKEET_V3_CPU_ASSET = ModelAsset(
        fileName = ASSET_LITERT_MODEL,
        url = "https://huggingface.co/litert-community/parakeet-tdt-0.6b-v3/resolve/main/parakeet_tdt_0.6b_v3_5s_i8_stateful.litertlm",
        sizeBytes = 614_588_752L,
        sha256 = "66c5a74cf6c2c1d2b990901f6cece5bb53e3214dbceafa0989900a6f0eeb3504",
    )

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
            contextTokens = 4096,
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
            contextTokens = 4096,
            kind = ModelKind.GENERATION,
        ),
    )

    private val PARAKEET_CTC_110M_SPEC = LocalModelSpec(
        id = PARAKEET_CTC_110M_ID,
        label = "Parakeet 110M (Fast)",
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
        parallelWorkersCap = 2,
    )

    private val SENSE_VOICE_SMALL_SPEC = LocalModelSpec(
        id = SENSE_VOICE_SMALL_ID,
        label = "SenseVoice Small (Multilingual)",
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

    /**
     * Builds the SoC-matched LiteRT `parakeet-tdt-0.6b-v3` bundle descriptor:
     * AOT-compiled Tensor G6/G5 TPU bundle on Pixel 11/10, or generic INT8 LiteRT CPU bundle elsewhere.
     */
    fun parakeetV3SpecFor(soc: TensorSoc = DeviceSoc.detectTensorSoc()): LocalModelSpec {
        val asset: ModelAsset
        val revision: String
        val label: String
        val subtitle: String
        when (soc) {
            TensorSoc.TENSOR_G6 -> {
                asset = PARAKEET_V3_G6_ASSET
                revision = PARAKEET_V3_G6_REVISION
                label = "Parakeet v3 (Tensor TPU)"
                subtitle = "On device · Tensor G6 TPU · 25 languages · 762 MB"
            }
            TensorSoc.TENSOR_G5 -> {
                asset = PARAKEET_V3_G5_ASSET
                revision = PARAKEET_V3_G5_REVISION
                label = "Parakeet v3 (Tensor TPU)"
                subtitle = "On device · Tensor G5 TPU · 25 languages · 723 MB"
            }
            TensorSoc.OTHER -> {
                asset = PARAKEET_V3_CPU_ASSET
                revision = PARAKEET_V3_CPU_REVISION
                label = "Parakeet v3 (LiteRT)"
                subtitle = "On device · LiteRT CPU · 25 languages · 615 MB"
            }
        }
        return LocalModelSpec(
            id = PARAKEET_V3_TPU_ID,
            label = label,
            subtitle = subtitle,
            downloadUrl = asset.url,
            expectedBytes = asset.sizeBytes,
            sha256 = asset.sha256,
            inputs = setOf(InputModality.AUDIO),
            contextTokens = 0,
            kind = ModelKind.TRANSCRIPTION,
            revision = revision,
            languages = PARAKEET_V3_LANGUAGES,
            assets = listOf(asset),
            attribution = "Weights: NVIDIA Parakeet TDT 0.6B v3 (CC BY 4.0). LiteRT-LM & Google Tensor NPU runtime: Google AI Edge / MediaPipe (Apache 2.0).",
            segmentTimestamps = true,
            wordTimestamps = false,
            architecture = AsrArchitecture.LITERT_AUDIO_TRANSCRIBER,
            parallelWorkersCap = 1,
        )
    }

    /**
     * Pure SoC-aware ASR catalog ordering:
     * - On Tensor G6 / G5: `[Parakeet v3 TPU, Parakeet 110M Fast, SenseVoice Small, Parakeet 0.6B]`
     * - On other phones: `[Parakeet 110M Fast, Parakeet v3 LiteRT, SenseVoice Small, Parakeet 0.6B]`
     */
    fun asrModelsFor(soc: TensorSoc = DeviceSoc.detectTensorSoc()): List<LocalModelSpec> {
        val parakeetV3 = parakeetV3SpecFor(soc)
        return if (soc.isTensorTpu) {
            listOf(parakeetV3, PARAKEET_CTC_110M_SPEC, SENSE_VOICE_SMALL_SPEC, PARAKEET_TDT_V2_SPEC)
        } else {
            listOf(PARAKEET_CTC_110M_SPEC, parakeetV3, SENSE_VOICE_SMALL_SPEC, PARAKEET_TDT_V2_SPEC)
        }
    }

    val ASR_MODELS: List<LocalModelSpec> = asrModelsFor(DeviceSoc.detectTensorSoc())

    val ALL_MODELS: List<LocalModelSpec> = LOCAL_MODELS + ASR_MODELS

    fun byId(id: String): LocalModelSpec? = ALL_MODELS.firstOrNull { it.id == id }

    fun gemmaById(id: String): LocalModelSpec? = LOCAL_MODELS.firstOrNull { it.id == id }

    fun asrById(id: String): LocalModelSpec? = ASR_MODELS.firstOrNull { it.id == id }

    fun isAsrModel(id: String): Boolean = asrById(id) != null

    /**
     * Resolves the active on-device ASR model:
     * 1. [preferredId] if it is a valid ASR model and currently installed.
     * 2. Otherwise the first installed model in [catalog] order (on Tensor G6/G5: Parakeet v3 TPU first;
     *    on other phones: Parakeet 110M first).
     * 3. Otherwise [preferredId] if it is a valid ASR spec, else `catalog.first()`.
     */
    fun resolvePreferredAsr(context: Context, preferredId: String?): LocalModelSpec =
        resolvePreferredAsr(preferredId = preferredId, isInstalled = { id -> isInstalled(context, id) })

    /** Pure testable overload of [resolvePreferredAsr]. */
    fun resolvePreferredAsr(
        preferredId: String?,
        isInstalled: (String) -> Boolean,
        catalog: List<LocalModelSpec> = ASR_MODELS,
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

    fun cacheRoot(context: Context): File = File(context.cacheDir, "inference_rt").apply { mkdirs() }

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
