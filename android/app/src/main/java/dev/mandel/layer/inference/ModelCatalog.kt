package dev.mandel.layer.inference

import android.content.Context
import dev.mandel.layer.client.inference.InputModality
import java.io.File

data class LocalModelSpec(
    val id: String,
    val label: String,
    val subtitle: String,
    val downloadUrl: String,
    val expectedBytes: Long,
    val sha256: String,
    val inputs: Set<InputModality>,
    val contextTokens: Int,
)

/**
 * Pinned catalog of verified local Gemma 4 `.litertlm` models stored once in Layer's
 * `noBackupFilesDir/inference/models/` directory and shared across all approved Layer apps.
 */
object ModelCatalog {
    const val GEMMA_4_E2B_ID = "gemma-4-e2b"
    const val GEMMA_4_E4B_ID = "gemma-4-e4b"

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
        ),
    )

    fun byId(id: String): LocalModelSpec? = LOCAL_MODELS.firstOrNull { it.id == id }

    fun modelsRoot(context: Context): File = File(context.noBackupFilesDir, "inference/models").apply { mkdirs() }

    fun downloadsRoot(context: Context): File = File(context.noBackupFilesDir, "inference/downloads").apply { mkdirs() }

    fun cacheRoot(context: Context): File = File(context.cacheDir, "inference_rt").apply { mkdirs() }

    fun installedFile(context: Context, modelId: String): File =
        File(File(modelsRoot(context), modelId), "model.litertlm")

    fun partFile(context: Context, modelId: String): File =
        File(downloadsRoot(context), "$modelId.part")

    fun isInstalled(context: Context, modelId: String): Boolean {
        val spec = byId(modelId) ?: return false
        val f = installedFile(context, modelId)
        return f.exists() && f.length() == spec.expectedBytes
    }
}
