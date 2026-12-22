package dev.mandel.layer.inference.ui

import dev.mandel.layer.inference.CloudModelOption
import dev.mandel.layer.inference.providers.ChatGptAuthException
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Pure helpers behind the AI & Models cloud model picker: search, context-window labels and
 * plain-English refresh errors. Kept free of Compose so they are cheap to unit-test.
 */

/** A model plus its pre-lowercased search text (built once per list, not per keystroke). */
internal class SearchableModel(val option: CloudModelOption, val haystack: String)

/** De-duplicates by id (LazyColumn keys must be unique) while preserving server order. */
internal fun buildModelSearchIndex(models: List<CloudModelOption>): List<SearchableModel> {
    val seen = HashSet<String>(models.size)
    val out = ArrayList<SearchableModel>(models.size)
    for (m in models) {
        if (!seen.add(m.id)) continue
        out += SearchableModel(m, "${m.label}\n${m.id}".lowercase(Locale.ROOT))
    }
    return out
}

/**
 * Filters [index] by every whitespace-separated term in [query] (matched against label and id),
 * and optionally to vision-capable models. Server order is preserved: ChatGPT lists its
 * recommended models first, so the picker never re-sorts.
 */
internal fun filterModels(index: List<SearchableModel>, query: String, visionOnly: Boolean): List<CloudModelOption> {
    val terms = query.trim().lowercase(Locale.ROOT).split(WHITESPACE).filter { it.isNotEmpty() }
    if (terms.isEmpty() && !visionOnly) return index.map { it.option }
    return index.asSequence()
        .filter { !visionOnly || it.option.vision }
        .filter { m -> terms.all { it in m.haystack } }
        .map { it.option }
        .toList()
}

/** True when the list mixes vision and text-only models, i.e. a "Vision" filter would change anything. */
internal fun hasMixedVision(models: List<CloudModelOption>): Boolean =
    models.any { it.vision } && models.any { !it.vision }

/**
 * Compact context-window label: `128K`, `32K`, `200K`, `1M`, `1.5M`. Binary sizes (131 072,
 * 1 048 576) read as their familiar round numbers. Returns null when unknown.
 */
internal fun formatContextTokens(tokens: Int?): String? {
    if (tokens == null || tokens <= 0) return null
    // Round decimal sizes first: 128 000 is also 125 × 1024 but is meant as "128K".
    if (tokens % 1_000_000 == 0) return "${tokens / 1_000_000}M"
    if (tokens < 1_000_000 && tokens % 1_000 == 0) return "${tokens / 1_000}K"
    val mebi = 1 shl 20
    if (tokens % mebi == 0) return "${tokens / mebi}M"
    if (tokens >= 1_000_000) {
        val m = tokens / 1_000_000.0
        return if (m >= 10.0 || abs(m - m.roundToLong()) < 0.05) "${m.roundToLong()}M"
        else String.format(Locale.US, "%.1fM", m)
    }
    if (tokens % 1024 == 0) return "${tokens / 1024}K"
    if (tokens >= 1_000) {
        val k = tokens / 1_000.0
        return if (k >= 10.0 || abs(k - k.roundToLong()) < 0.05) "${k.roundToLong()}K"
        else String.format(Locale.US, "%.1fK", k)
    }
    return tokens.toString()
}

/** Maps a model-list refresh failure to calm, actionable copy (§6: never raw exception text). */
internal fun friendlyModelsError(provider: String, t: Throwable): String {
    val msg = t.message.orEmpty().lowercase(Locale.ROOT)
    return when {
        t is ChatGptAuthException && t.requiresReauth -> "Sign in to ChatGPT again to load its models."
        t is ChatGptAuthException && t.isNetworkError -> "Couldn't reach ChatGPT. Check your connection and try again."
        t is java.net.UnknownHostException || t is java.net.ConnectException || t is java.net.NoRouteToHostException ->
            "Couldn't reach $provider. Check your connection and try again."
        t is java.net.SocketTimeoutException || "timeout" in msg || "timed out" in msg ->
            "$provider took too long to answer. Try again in a moment."
        "session expired" in msg || "sign in again" in msg -> "Sign in to $provider again to load its models."
        "rejected" in msg || "invalid" in msg || "http 401" in msg || "http 403" in msg || "unauthorized" in msg ->
            if (provider == "ChatGPT") "Sign in to ChatGPT again to load its models."
            else "$provider didn't accept the saved key. Disconnect and connect again."
        "usage limit" in msg || "rate limit" in msg || "quota" in msg || "http 429" in msg ->
            "$provider is limiting requests right now. Try again in a few minutes."
        "no available models" in msg || "empty model list" in msg ->
            "$provider didn't list any models for this account."
        else -> "Couldn't load models from $provider. Try again in a moment."
    }
}

private val WHITESPACE = Regex("\\s+")
