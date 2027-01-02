package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.InferenceMetrics
import dev.mandel.layer.client.inference.Usage
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local-only per-turn performance and outcome diagnostics stored in `turn_traces`.
 * Never sent to models, never synced between devices, and purged with the chat.
 */
data class TurnTrace(
    val chatId: String,
    val turnId: String,
    val attempt: Int,
    val kind: String, // "model" | "tool" | "direct_model"
    val entryId: String = "",
    val startedAt: Long,
    val durationMs: Long?,
    val outcome: String,
    val provider: String? = null,
    val modelId: String? = null,
    val finishReason: String? = null,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val cachedTokens: Long? = null,
    val loadMs: Long? = null,
    val prefillMs: Long? = null,
    val ttftMs: Long? = null,
    val totalMs: Long? = null,
    val prefillTokens: Long? = null,
    val prefillTokPerSec: Double? = null,
    val decodeTokPerSec: Double? = null,
    val backend: String? = null,
    val kvCacheHit: Boolean? = null,
    val contextTokensAfter: Long? = null,
    val cacheMissReason: String? = null,
    val offerId: String? = null,
    val upstream: String? = null,
    val servedTier: String? = null,
    val costMicrosUsd: Long? = null,
) {
    fun encode(): JSONObject = JSONObject().apply {
        put("turnId", turnId)
        put("attempt", attempt)
        put("kind", kind)
        if (entryId.isNotEmpty()) put("entryId", entryId)
        put("startedAt", startedAt)
        durationMs?.let { put("durationMs", it) }
        put("outcome", outcome)
        provider?.let { put("provider", it) }
        modelId?.let { put("modelId", it) }
        finishReason?.let { put("finishReason", it) }
        inputTokens?.let { put("inputTokens", it) }
        outputTokens?.let { put("outputTokens", it) }
        cachedTokens?.let { put("cachedTokens", it) }
        loadMs?.let { put("loadMs", it) }
        prefillMs?.let { put("prefillMs", it) }
        ttftMs?.let { put("ttftMs", it) }
        totalMs?.let { put("totalMs", it) }
        prefillTokens?.let { put("prefillTokens", it) }
        prefillTokPerSec?.takeIf { it.isFinite() }?.let { put("prefillTokPerSec", it) }
        decodeTokPerSec?.takeIf { it.isFinite() }?.let { put("decodeTokPerSec", it) }
        backend?.let { put("backend", it) }
        kvCacheHit?.let { put("kvCacheHit", it) }
        contextTokensAfter?.let { put("contextTokensAfter", it) }
        cacheMissReason?.let { put("cacheMissReason", it) }
        offerId?.let { put("offerId", it) }
        upstream?.let { put("upstream", it) }
        servedTier?.let { put("servedTier", it) }
        costMicrosUsd?.let { put("costMicrosUsd", it) }
    }

    companion object {
        fun model(
            chatId: String,
            turnId: String,
            attempt: Int,
            startedAt: Long,
            durationMs: Long,
            outcome: String,
            provider: String?,
            modelId: String?,
            finishReason: String?,
            usage: Usage?,
            offerId: String? = null,
            upstream: String? = null,
            servedTier: String? = null,
        ): TurnTrace {
            val m: InferenceMetrics? = usage?.metrics
            return TurnTrace(
                chatId = chatId,
                turnId = turnId,
                attempt = attempt,
                kind = "model",
                startedAt = startedAt,
                durationMs = durationMs.coerceAtLeast(0L),
                outcome = outcome,
                provider = provider,
                modelId = modelId,
                finishReason = finishReason,
                inputTokens = usage?.inputTokens,
                outputTokens = usage?.outputTokens,
                cachedTokens = usage?.cachedTokens,
                loadMs = m?.loadMs,
                prefillMs = m?.prefillMs,
                ttftMs = m?.ttftMs,
                totalMs = m?.totalMs,
                prefillTokens = m?.prefillTokens,
                prefillTokPerSec = m?.prefillTokPerSec,
                decodeTokPerSec = m?.decodeTokPerSec,
                backend = m?.backend,
                kvCacheHit = m?.kvCacheHit,
                contextTokensAfter = m?.contextTokensAfter,
                cacheMissReason = m?.cacheMissReason,
                offerId = offerId,
                upstream = upstream,
                servedTier = servedTier,
                costMicrosUsd = usage?.costMicrosUsd,
            )
        }

        fun encodeAll(traces: List<TurnTrace>): JSONArray = JSONArray().apply {
            for (t in traces) put(t.encode())
        }
    }
}
