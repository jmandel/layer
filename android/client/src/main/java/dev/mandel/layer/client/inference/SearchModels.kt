package dev.mandel.layer.client.inference

enum class SearchKind(val wire: String) {
    WEB("web"), NEWS("news"), IMAGES("images"), VIDEOS("videos"), CONTEXT("context");

    companion object {
        fun parse(value: String) = entries.firstOrNull { it.wire == value }
            ?: throw IllegalArgumentException("Unknown search kind.")
    }
}

data class SearchRequest(
    val query: String,
    val kind: SearchKind = SearchKind.WEB,
    val count: Int = 5,
    val freshness: String? = null,
    val country: String? = null,
    val offset: Int = 0,
    val provider: String? = null,
) {
    init {
        require(query.isNotBlank() && query == query.trim() && query.codePointCount(0, query.length) <= 600 &&
            query.split(Regex("\\s+")).size <= 75) { "Use a query of 1–600 characters and at most 75 words." }
        require(count in 1..20) { "count must be 1–20." }
        require(offset in 0..9 && (offset == 0 || kind !in setOf(SearchKind.IMAGES, SearchKind.CONTEXT))) {
            "offset must be 0–9 and is unavailable for images and context."
        }
        require(freshness == null || (kind != SearchKind.IMAGES && freshness in setOf("day", "week", "month", "year"))) {
            "Use day, week, month or year for freshness. Images do not support freshness."
        }
        require(country == null || country.matches(Regex("[a-zA-Z]{2}|ALL"))) { "Use a two-letter country code or ALL." }
        require(provider == null || provider.matches(Regex("[a-z][a-z0-9_-]{0,63}"))) { "Invalid provider." }
    }
}

data class SearchItem(
    val title: String,
    val url: String,
    val snippet: String? = null,
    val chunks: List<String> = emptyList(),
    val age: String? = null,
    val source: String? = null,
    val imageUrl: String? = null,
    val thumbnailUrl: String? = null,
    val duration: String? = null,
)

sealed interface SearchResult {
    data class Success(
        val provider: String,
        val kind: SearchKind,
        val results: List<SearchItem>,
        val truncated: Boolean = false,
    ) : SearchResult

    data class Failed(val error: InferenceError) : SearchResult
}
