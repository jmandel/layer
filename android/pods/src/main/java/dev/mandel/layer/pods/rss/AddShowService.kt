package dev.mandel.layer.pods.rss

import dev.mandel.layer.pods.model.AddShowResult
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.sync.Keys

/** Persistence & side-effect boundary for [AddShowService] (pure-JVM testable). */
interface AddShowBackend {
    fun getAllSubscribedFeeds(): List<Feed>
    fun saveValidatedFeed(
        feedId: String,
        feedUrl: String,
        parsed: ParsedFeed,
        etag: String?,
        lastModified: String?,
    ): Feed
    fun onFeedAdded(feed: Feed, parsed: ParsedFeed)
}

/**
 * Coordinates pre-subscribe validation, HTML RSS auto-discovery, duplicate detection,
 * and atomic persistence. Guarantees ZERO rows are written to SQLite or Layer when
 * a URL or feed fails validation.
 */
class AddShowService(
    private val validator: FeedValidator,
    private val backend: AddShowBackend,
) {
    fun addShow(
        rawUrl: String,
        fallbackTitle: String? = null,
        fallbackArtworkUrl: String? = null,
        beforePersist: () -> Unit = {},
    ): AddShowResult {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return AddShowResult.Failure(
                message = "Enter a podcast name or feed link.",
                canSuggestSearch = false,
            )
        }

        // Fast path: exact/canonical match against a healthy already-active subscribed show.
        // Never short-circuit a 0-episode ghost row — re-validate and repair it in place!
        val existingBefore = backend.getAllSubscribedFeeds()
        val directMatch = FeedDiscovery.findSubscribedFeed(trimmed, existingBefore)
        if (directMatch != null && !directMatch.archived && directMatch.episodeCount > 0) {
            return AddShowResult.Success(feed = directMatch, alreadySubscribed = true)
        }

        val outcome = validator.validate(trimmed)
        val validated = when (outcome) {
            is FeedValidationOutcome.Valid -> outcome.validated
            is FeedValidationOutcome.SearchMatches -> return AddShowResult.SearchMatches(
                query = outcome.query,
                results = outcome.results,
                message = outcome.message,
            )
            is FeedValidationOutcome.Invalid -> return AddShowResult.Failure(
                message = outcome.message,
                canSuggestSearch = outcome.canSuggestSearch,
                suggestedSearchQuery = outcome.suggestedSearchQuery,
            )
        }

        // Enrich parsed metadata with search-result fallbacks only when RSS left them blank
        val enrichedParsed = validated.parsed.copy(
            title = validated.parsed.title.ifBlank {
                fallbackTitle?.trim().orEmpty().ifBlank { FeedDiscovery.displayUrl(validated.feedUrl) }
            },
            imageUrl = validated.parsed.imageUrl.ifBlank { fallbackArtworkUrl?.trim().orEmpty() },
        )

        // Honor cancellation right before committing anything to SQLite/Layer
        beforePersist()

        // Re-check after HTML auto-discovery / redirects in case the discovered RSS is already subscribed
        val existingAfter = backend.getAllSubscribedFeeds()
        val discoveredMatch = FeedDiscovery.findSubscribedFeed(validated.feedUrl, existingAfter)
        val alreadyActive = discoveredMatch != null && !discoveredMatch.archived && discoveredMatch.episodeCount > 0
        val targetFeedId = discoveredMatch?.id ?: Keys.feed(validated.feedUrl)
        val targetFeedUrl = discoveredMatch?.url ?: validated.feedUrl

        val savedFeed = backend.saveValidatedFeed(
            feedId = targetFeedId,
            feedUrl = targetFeedUrl,
            parsed = enrichedParsed,
            etag = validated.etag,
            lastModified = validated.lastModified,
        )
        backend.onFeedAdded(savedFeed, enrichedParsed)

        return AddShowResult.Success(
            feed = savedFeed,
            alreadySubscribed = alreadyActive,
        )
    }
}
