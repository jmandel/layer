package dev.mandel.layer.pods.playback

import dev.mandel.layer.pods.model.EffectiveFeedPrefs
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.PlayTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Pure, bounded single-feed freshness check + episode resolver for home shortcuts and widgets
 * (`PlayTarget.Latest` and `PlayTarget.NextUnplayed`).
 *
 * Performs a conditional single-feed refresh (`ETag` / `If-Modified-Since`) ONLY when ALL three hold:
 * 1. The show is active (`!feed.archived`) and `effectivePrefs.autoRefresh == true`.
 * 2. The device has validated online connectivity.
 * 3. The feed has not been refreshed within [FRESHNESS_WINDOW_MS] (10 minutes).
 *
 * Bounded by [REFRESH_TIMEOUT_MS] (3 seconds) with silent fallback to local SQLite on
 * `304 Not Modified`, offline, network error, or timeout, and strict cancellation checks
 * via [isRequestActive] so pausing or switching episodes never hijacks playback.
 */
object ShortcutPlayResolver {
    const val FRESHNESS_WINDOW_MS: Long = 10 * 60_000L
    const val REFRESH_TIMEOUT_MS: Long = 3_000L

    interface Backend {
        fun getFeed(feedId: String): Feed?
        fun getEffectiveFeedPrefs(feedId: String): EffectiveFeedPrefs
        fun isNetworkAvailable(): Boolean
        suspend fun refreshFeedConditional(feedId: String)
        fun resolveLocalEpisode(target: PlayTarget): Episode?
    }

    /** Returns the feed ID for shortcut/widget targets that support fresh-episode checks, or null. */
    fun feedIdForRefreshCheck(target: PlayTarget): String? = when (target) {
        is PlayTarget.Latest -> target.feedId
        is PlayTarget.NextUnplayed -> target.feedId
        else -> null
    }

    /** Pure predicate: true iff all 3 eligibility/freshness conditions hold. */
    fun shouldCheckFeed(
        feed: Feed?,
        prefs: EffectiveFeedPrefs,
        isOnline: Boolean,
        nowMs: Long,
        freshnessWindowMs: Long = FRESHNESS_WINDOW_MS,
    ): Boolean {
        if (feed == null) return false
        if (feed.archived) return false
        if (!prefs.autoRefresh) return false
        if (!isOnline) return false
        if (feed.lastRefreshAt <= 0L) return true
        return (nowMs - feed.lastRefreshAt) >= freshnessWindowMs
    }

    /**
     * Resolves [target], optionally running a bounded conditional single-feed refresh first.
     *
     * @param onCheckingFeed invoked synchronously just before the network refresh starts so the
     *        Player Deck can immediately show `"Checking for new episode…"` with the show's artwork/title.
     * @param isRequestActive checked before and after the refresh; returns `null` if superseded or paused.
     */
    suspend fun resolve(
        target: PlayTarget,
        backend: Backend,
        isRequestActive: () -> Boolean,
        onCheckingFeed: (Feed) -> Unit = {},
        clockMs: () -> Long = { System.currentTimeMillis() },
        freshnessWindowMs: Long = FRESHNESS_WINDOW_MS,
        refreshTimeoutMs: Long = REFRESH_TIMEOUT_MS,
    ): Episode? {
        if (!isRequestActive()) return null

        val feedId = feedIdForRefreshCheck(target)
        if (feedId != null) {
            val feed = backend.getFeed(feedId)
            val prefs = backend.getEffectiveFeedPrefs(feedId)
            val online = backend.isNetworkAvailable()
            if (shouldCheckFeed(feed, prefs, online, clockMs(), freshnessWindowMs) && feed != null) {
                if (!isRequestActive()) return null
                onCheckingFeed(feed)
                try {
                    withTimeoutOrNull(refreshTimeoutMs) {
                        backend.refreshFeedConditional(feedId)
                    }
                } catch (ce: CancellationException) {
                    if (!isRequestActive() || !currentCoroutineContext().isActive) return null
                } catch (_: Throwable) {
                    // Silent fallback to local SQLite episode — zero error banners, zero stall.
                }
                if (!isRequestActive()) return null
            }
        }

        if (!isRequestActive()) return null
        val ep = backend.resolveLocalEpisode(target)
        if (!isRequestActive()) return null
        return ep
    }
}
