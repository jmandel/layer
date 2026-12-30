package dev.mandel.layer.inference.search

import dev.mandel.layer.client.inference.*
import dev.mandel.layer.inference.InferenceStore

internal interface SearchProvider {
    val id: String
    val kinds: Set<SearchKind>
    suspend fun search(request: SearchRequest, apiKey: String): SearchResult
}

internal fun validSearchKey(key: String) = key.length in 1..512 && key.all { it in '!'..'~' }

internal fun failure(code: InferenceErrorCode, message: String) = SearchResult.Failed(InferenceError(code, message))

internal class SearchProviders(
    private val read: (String) -> String?,
    private val save: (String, String) -> Unit,
    private val delete: (String) -> Unit,
    private val providers: List<SearchProvider>,
) {
    constructor(store: InferenceStore) : this(store::getSearchKey, store::saveSearchKey, store::deleteSearchKey, installed)

    companion object {
        private val installed = listOf(BraveSearchProvider())
        fun known(id: String) = installed.any { it.id == id }
    }

    fun capabilities(): Set<String> = providers.filter { runCatching { read(it.id) }.getOrNull() != null }
        .mapTo(linkedSetOf()) { it.id }

    private val denied = failure(InferenceErrorCode.ACCESS_REQUIRED, "Allow cloud access in Layer → AI & Models.")
    private val unsupported = failure(InferenceErrorCode.UNSUPPORTED_INPUT, "Unsupported search provider or kind.")
    private val locked = failure(InferenceErrorCode.ACCOUNT_LOCKED, "Reconnect the search provider in Layer.")

    suspend fun search(request: SearchRequest, authorized: () -> Boolean): SearchResult {
        if (!authorized()) return denied
        val candidates = providers.filter { (request.provider == null || request.provider == it.id) && request.kind in it.kinds }
        if (candidates.isEmpty()) return unsupported
        for (provider in candidates) {
            val key = try { read(provider.id) } catch (_: Exception) { return locked } ?: continue
            if (!authorized()) return denied
            val result = provider.search(request, key)
            return if (authorized()) result else denied
        }
        return failure(InferenceErrorCode.SIGN_IN_REQUIRED, "Connect a search provider in Layer → AI & Models.")
    }

    suspend fun connect(provider: String, apiKey: String): InferenceError? {
        val adapter = providers.find { it.id == provider } ?: return unsupported.error
        val key = apiKey.trim()
        if (!validSearchKey(key)) return InferenceError(InferenceErrorCode.UNSUPPORTED_INPUT, "Invalid search key format.")
        val result = adapter.search(SearchRequest("example.com", count = 1), key)
        if (result is SearchResult.Failed) return result.error
        return try {
            save(provider, key)
            null
        } catch (_: Exception) {
            locked.error
        }
    }

    suspend fun test(provider: String): InferenceError? =
        (search(SearchRequest("example.com", count = 1, provider = provider)) { true } as? SearchResult.Failed)?.error

    fun disconnect(provider: String) = delete(provider)
}
