package dev.mandel.layer.pods.db

import android.content.Context
import dev.mandel.layer.pods.model.FeedSortMode
import dev.mandel.layer.pods.model.FeedViewMode
import dev.mandel.layer.pods.model.PredictiveCacheStatus

/**
 * Local device preferences for Pods (UI view/sort mode & Smart Predictive Cache settings).
 */
class PodsLocalPrefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var feedSortMode: FeedSortMode
        get() = FeedSortMode.fromWire(sp.getString(KEY_FEED_SORT, FeedSortMode.ALPHABETICAL.wire))
        set(value) { sp.edit().putString(KEY_FEED_SORT, value.wire).apply() }

    var feedViewMode: FeedViewMode
        get() = FeedViewMode.fromWire(sp.getString(KEY_FEED_VIEW, FeedViewMode.TILES.wire))
        set(value) { sp.edit().putString(KEY_FEED_VIEW, value.wire).apply() }

    var predictiveCacheEnabled: Boolean
        get() = sp.getBoolean(KEY_CACHE_ENABLED, true)
        set(value) { sp.edit().putBoolean(KEY_CACHE_ENABLED, value).apply() }

    var predictiveCacheBudgetBytes: Long
        get() = sp.getLong(KEY_CACHE_BUDGET_BYTES, PredictiveCacheStatus.DEFAULT_BUDGET_BYTES)
            .coerceAtLeast(MIN_BUDGET_BYTES)
        set(value) {
            sp.edit().putLong(KEY_CACHE_BUDGET_BYTES, value.coerceAtLeast(MIN_BUDGET_BYTES)).apply()
        }

    var lastPredictiveCacheRunMs: Long
        get() = sp.getLong(KEY_CACHE_LAST_RUN_MS, 0L)
        set(value) { sp.edit().putLong(KEY_CACHE_LAST_RUN_MS, value).apply() }

    companion object {
        private const val PREFS_NAME = "pods_local_prefs"
        private const val KEY_FEED_SORT = "feed_sort_mode"
        private const val KEY_FEED_VIEW = "feed_view_mode"
        private const val KEY_CACHE_ENABLED = "predictive_cache_enabled"
        private const val KEY_CACHE_BUDGET_BYTES = "predictive_cache_budget_bytes"
        private const val KEY_CACHE_LAST_RUN_MS = "predictive_cache_last_run_ms"
        const val MIN_BUDGET_BYTES: Long = 256L * 1024L * 1024L // 256 MiB floor
    }
}
