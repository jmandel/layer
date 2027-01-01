package dev.mandel.layer.pods.db

import android.content.Context
import dev.mandel.layer.pods.playback.SpeedHistory
import dev.mandel.layer.pods.playback.speedKey
import dev.mandel.layer.pods.playback.toggleTarget
import dev.mandel.layer.pods.model.EpisodeDisplayPrefs
import dev.mandel.layer.pods.model.FeedSortMode
import dev.mandel.layer.pods.model.FeedViewMode
import dev.mandel.layer.pods.model.PredictiveCacheStatus
import dev.mandel.layer.pods.model.SleepTimerPresets

/**
 * Local device preferences for Pods (UI view/sort mode & Smart Predictive Cache settings).
 */
class PodsLocalPrefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val history by lazy {
        val saved = sp.getStringSet("speedHistory", null).orEmpty().mapNotNull { line ->
            runCatching {
                val (key, seconds, updated, last) = line.split(',')
                SpeedHistory.Entry(key.toInt(), seconds.toDouble(), updated.toLong(), last.toLong())
            }.getOrNull()
        }
        SpeedHistory(System.currentTimeMillis(), saved)
    }

    fun rememberSpeed(speed: Float, feedId: String) {
        val key = speedKey(speed)
        if (key != 100) sp.edit().putInt("lastNonOne:$feedId", key).putInt("lastNonOneGlobal", key).apply()
    }

    @Synchronized fun recordSpeed(speed: Float, seconds: Double) {
        history.record(speed, seconds, System.currentTimeMillis())
        val rows = history.snapshot().mapTo(mutableSetOf()) {
            "${it.hundredths},${it.decayedSeconds},${it.updatedAtMs},${it.lastUsedAtMs}"
        }
        sp.edit().putStringSet("speedHistory", rows).apply()
    }

    fun targetSpeed(feedId: String?, current: Float, default: Float) = toggleTarget(
        current, feedId?.let { sp.getInt("lastNonOne:$it", 0) }, sp.getInt("lastNonOneGlobal", 0), default,
    )

    @Synchronized fun suggestedSpeeds(current: Float, last: Float?) =
        history.topSpeeds(current, last, nowMs = System.currentTimeMillis())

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

    /** Optimistic cached Layer grant state so cold start & reinstalls never flash the Layer access prompt. */
    var layerGranted: Boolean
        get() = sp.getBoolean(KEY_LAYER_GRANTED, false)
        set(value) { sp.edit().putBoolean(KEY_LAYER_GRANTED, value).apply() }

    /** Once dismissed on Home, the optional Layer connect card stays away (Settings still lets the user connect). */
    var layerCardDismissed: Boolean
        get() = sp.getBoolean(KEY_LAYER_CARD_DISMISSED, false)
        set(value) { sp.edit().putBoolean(KEY_LAYER_CARD_DISMISSED, value).apply() }

    fun hasPlaybackSpeed(): Boolean = sp.contains(KEY_PLAYBACK_SPEED)

    var playbackSpeed: Float
        get() = sp.getFloat(KEY_PLAYBACK_SPEED, dev.mandel.layer.pods.model.ShowDefaults.DEFAULT_PLAYBACK_SPEED)
            .coerceIn(0.5f, 3.0f)
        set(value) { sp.edit().putFloat(KEY_PLAYBACK_SPEED, value.coerceIn(0.5f, 3.0f)).apply() }

    /**
     * When the user switches global `Delete after playing` to `Right away` and chooses
     * "Only from now on", stores the cutoff timestamp so pre-existing played downloads are spared
     * while newly finished episodes delete immediately. `0L` means sweep all played downloads.
     */
    var globalImmediateDeleteSinceMs: Long
        get() = sp.getLong(KEY_GLOBAL_IMMEDIATE_DELETE_SINCE_MS, 0L)
        set(value) { sp.edit().putLong(KEY_GLOBAL_IMMEDIATE_DELETE_SINCE_MS, value.coerceAtLeast(0L)).apply() }

    var sleepTimerPresets: List<Int>
        get() = SleepTimerPresets.parse(sp.getString(KEY_SLEEP_TIMER_PRESETS, null))
        set(value) {
            sp.edit().putString(KEY_SLEEP_TIMER_PRESETS, SleepTimerPresets.encode(value)).apply()
        }

    var lastSleepTimerMinutes: Int?
        get() = sp.getInt(KEY_LAST_SLEEP_TIMER_MINUTES, 0).takeIf(SleepTimerPresets::isValidDuration)
        set(value) {
            val valid = value?.takeIf(SleepTimerPresets::isValidDuration)
            if (valid != null) {
                sp.edit().putInt(KEY_LAST_SLEEP_TIMER_MINUTES, valid).apply()
            } else {
                sp.edit().remove(KEY_LAST_SLEEP_TIMER_MINUTES).apply()
            }
        }

    var episodeDisplayPrefs: EpisodeDisplayPrefs
        get() = EpisodeDisplayPrefs(
            showDate = sp.getBoolean(KEY_EP_SHOW_DATE, true),
            showDuration = sp.getBoolean(KEY_EP_SHOW_DURATION, true),
            descriptionLines = sp.getInt(KEY_EP_DESC_LINES, 2).coerceIn(0, 3),
            showEpisodeArt = sp.getBoolean(KEY_EP_SHOW_ART, true),
            showEpisodeNumber = sp.getBoolean(KEY_EP_SHOW_NUMBER, false),
            showFileSize = sp.getBoolean(KEY_EP_SHOW_FILE_SIZE, false),
            showAdCutCount = sp.getBoolean(KEY_EP_SHOW_AD_CUTS, true),
        )
        set(value) {
            sp.edit()
                .putBoolean(KEY_EP_SHOW_DATE, value.showDate)
                .putBoolean(KEY_EP_SHOW_DURATION, value.showDuration)
                .putInt(KEY_EP_DESC_LINES, value.descriptionLines.coerceIn(0, 3))
                .putBoolean(KEY_EP_SHOW_ART, value.showEpisodeArt)
                .putBoolean(KEY_EP_SHOW_NUMBER, value.showEpisodeNumber)
                .putBoolean(KEY_EP_SHOW_FILE_SIZE, value.showFileSize)
                .putBoolean(KEY_EP_SHOW_AD_CUTS, value.showAdCutCount)
                .apply()
        }

    // Device-local AI / Taste preferences (never synced via Layer KV per privacy policy)
    /** On unless the user turned it off: the key is only there once they've chosen. */
    var tasteCloudEnabled: Boolean
        get() = sp.getBoolean(KEY_TASTE_CLOUD_ENABLED, true)
        set(value) { sp.edit().putBoolean(KEY_TASTE_CLOUD_ENABLED, value).apply() }

    var tasteIncludeExcerpts: Boolean
        get() = sp.getBoolean(KEY_TASTE_INCLUDE_EXCERPTS, false)
        set(value) { sp.edit().putBoolean(KEY_TASTE_INCLUDE_EXCERPTS, value).apply() }

    /** The model the user picked, or null to follow the default. */
    var tasteModelKey: String?
        get() = sp.getString(KEY_TASTE_MODEL, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) sp.edit().remove(KEY_TASTE_MODEL).apply()
            else sp.edit().putString(KEY_TASTE_MODEL, value).apply()
        }

    var tasteLastRefreshAtMs: Long
        get() = sp.getLong(KEY_TASTE_LAST_REFRESH_AT, 0L)
        set(value) { sp.edit().putLong(KEY_TASTE_LAST_REFRESH_AT, value.coerceAtLeast(0L)).apply() }

    var tasteLastProviderLabel: String?
        get() = sp.getString(KEY_TASTE_LAST_PROVIDER, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) sp.edit().remove(KEY_TASTE_LAST_PROVIDER).apply()
            else sp.edit().putString(KEY_TASTE_LAST_PROVIDER, value).apply()
        }

    var tasteLastCostLabel: String?
        get() = sp.getString(KEY_TASTE_LAST_COST, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) sp.edit().remove(KEY_TASTE_LAST_COST).apply()
            else sp.edit().putString(KEY_TASTE_LAST_COST, value).apply()
        }

    var autoTranscribeBlockedReason: String?
        get() = sp.getString(KEY_AUTO_TRANSCRIBE_BLOCKED, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) sp.edit().remove(KEY_AUTO_TRANSCRIBE_BLOCKED).apply()
            else sp.edit().putString(KEY_AUTO_TRANSCRIBE_BLOCKED, value).apply()
        }

    /**
     * Media id (`feedId.episodeId`) of the episode parked paused on the deck (e.g. popped from Up Next
     * after an episode ended or was dismissed), preserved across idle service stop and process death.
     */
    var parkedEpisodeMediaId: String?
        get() = sp.getString(KEY_PARKED_EPISODE_MEDIA_ID, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) sp.edit().remove(KEY_PARKED_EPISODE_MEDIA_ID).apply()
            else sp.edit().putString(KEY_PARKED_EPISODE_MEDIA_ID, value).apply()
        }

    companion object {
        private const val PREFS_NAME = "pods_local_prefs"
        private const val KEY_FEED_SORT = "feed_sort_mode"
        private const val KEY_FEED_VIEW = "feed_view_mode"
        private const val KEY_CACHE_ENABLED = "predictive_cache_enabled"
        private const val KEY_CACHE_BUDGET_BYTES = "predictive_cache_budget_bytes"
        private const val KEY_CACHE_LAST_RUN_MS = "predictive_cache_last_run_ms"
        private const val KEY_LAYER_GRANTED = "layer_granted"
        private const val KEY_LAYER_CARD_DISMISSED = "layer_card_dismissed"
        private const val KEY_PLAYBACK_SPEED = "playback_speed"
        private const val KEY_GLOBAL_IMMEDIATE_DELETE_SINCE_MS = "global_immediate_delete_since_ms"
        private const val KEY_SLEEP_TIMER_PRESETS = "sleep_timer_presets"
        private const val KEY_LAST_SLEEP_TIMER_MINUTES = "last_sleep_timer_minutes"
        private const val KEY_EP_SHOW_DATE = "ep_display_show_date"
        private const val KEY_PARKED_EPISODE_MEDIA_ID = "parked_episode_media_id"
        private const val KEY_EP_SHOW_DURATION = "ep_display_show_duration"
        private const val KEY_EP_DESC_LINES = "ep_display_desc_lines"
        private const val KEY_EP_SHOW_ART = "ep_display_show_art"
        private const val KEY_EP_SHOW_NUMBER = "ep_display_show_number"
        private const val KEY_EP_SHOW_FILE_SIZE = "ep_display_show_file_size"
        private const val KEY_EP_SHOW_AD_CUTS = "ep_display_show_ad_cuts"
        private const val KEY_TASTE_CLOUD_ENABLED = "taste_cloud_enabled"
        private const val KEY_TASTE_INCLUDE_EXCERPTS = "taste_include_excerpts"
        private const val KEY_TASTE_MODEL = "taste_model"
        private const val KEY_TASTE_LAST_REFRESH_AT = "taste_last_refresh_at"
        private const val KEY_TASTE_LAST_PROVIDER = "taste_last_provider"
        private const val KEY_TASTE_LAST_COST = "taste_last_cost"
        private const val KEY_AUTO_TRANSCRIBE_BLOCKED = "auto_transcribe_blocked"
        const val MIN_BUDGET_BYTES: Long = 256L * 1024L * 1024L // 256 MiB floor
    }
}
