package dev.mandel.layer.pods.widget

import android.app.Application
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import dev.mandel.layer.pods.PodsApp
import dev.mandel.layer.pods.R
import dev.mandel.layer.pods.art.ArtworkCache
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.PlayTarget
import dev.mandel.layer.pods.model.PodsController
import dev.mandel.layer.pods.ui.Fmt
import dev.mandel.layer.pods.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Which target each show tile plays, keyed by appWidgetId. */
object WidgetPrefs {
    private fun prefs(c: Context) = c.getSharedPreferences("widgets", Context.MODE_PRIVATE)
    fun target(c: Context, id: Int): PlayTarget? = PlayTarget.decode(prefs(c).getString("t$id", null))
    fun setTarget(c: Context, id: Int, t: PlayTarget) = prefs(c).edit().putString("t$id", t.encode()).apply()
    fun remove(c: Context, id: Int) = prefs(c).edit().remove("t$id").apply()
}

/**
 * Home-screen widgets, drawn with plain RemoteViews (instant, no Glance
 * session), and kept current from the controller's flows while the process
 * lives. Call [install] once from Application.onCreate.
 */
object PodsWidgets {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var installed = false

    /** Per refreshed feed, how many of its (newest-first) episode images to warm on an unmetered network. */
    private const val EPISODE_ART_PER_FEED = 40

    /**
     * Artwork arrives on disk before anyone scrolls to it: every show's art
     * (tile + row sizes) whenever the show list changes, and each refreshed
     * feed's episode art as it's parsed. Episode art can be hundreds of
     * multi-MB originals, so it waits for an unmetered network; show art is
     * on screen at once, so it always goes. [ArtworkCache.prefetch] skips
     * anything already on disk, so repeats are free.
     */
    @OptIn(FlowPreview::class)
    private fun installArtPrefetch(app: Application, c: PodsController) {
        val feedSizes = listOf(ArtworkCache.TILE, ArtworkCache.SIZE)
        (app as? PodsApp)?.refreshEngine?.let { engine -> engine.onArtworkUrlsDiscovered = { feedUrls, episodeUrls ->
            val art = ArtworkCache.get(app)
            art.prefetch(feedUrls, feedSizes)
            if (!isMetered(app)) art.prefetch(episodeUrls.take(EPISODE_ART_PER_FEED), listOf(ArtworkCache.SIZE))
        } }
        scope.launch(Dispatchers.IO) {
            c.homeState.map { h -> h.feeds.map { it.imageUrl }.filter { it.isNotBlank() }.toSet() }
                .distinctUntilChanged()
                .debounce(2_000)
                .collect { urls ->
                    if (urls.isNotEmpty()) ArtworkCache.get(app).prefetch(urls, feedSizes)
                }
        }
    }

    private fun isMetered(app: Context): Boolean =
        (app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.isActiveNetworkMetered ?: true

    private data class StripKey(val mediaId: String?, val isPlaying: Boolean, val isLoading: Boolean, val isBuffering: Boolean)

    @OptIn(FlowPreview::class)
    fun install(app: Application) {
        if (installed) return
        installed = true
        val c = PodsController.from(app)
        // Now strip: redraw immediately (zero 250 ms debounce) whenever playing/loading/episode flips (H9).
        // Skip the initial cold-start empty emission so widget Binder IPC never competes with Frame 0.
        scope.launch(Dispatchers.IO) {
            var wasPlaying = false
            c.playbackState.map { StripKey(it.episode?.mediaId, it.isPlaying, it.isLoading, it.isBuffering) }
                .distinctUntilChanged()
                .drop(1)
                .collect { key ->
                    updateStrips(app)
                    if (wasPlaying && !key.isPlaying) {
                        runCatching { PodsShortcuts.refresh(app) }
                    }
                    wasPlaying = key.isPlaying
                }
        }
        // Show tiles & dynamic shortcuts: art, unplayed dots, which show "Suggested"/"Resume" resolves to.
        scope.launch(Dispatchers.IO) {
            combine(
                c.homeState.map { h -> h.feeds.map { Triple(it.id, it.unplayedCount, it.imageUrl) } },
                c.predictionsState.map { it.predictions.firstOrNull()?.feed?.id },
            ) { feeds, top -> feeds to top }
                .distinctUntilChanged()
                .drop(1)
                .debounce(1_000)
                .collect {
                    updateTiles(app)
                    runCatching { PodsShortcuts.refresh(app) }
                }
        }
        installArtPrefetch(app, c)
        scope.launch(Dispatchers.IO) {
            // Cancel any legacy periodic ShortcutWorker left behind by older installs (off-main).
            runCatching { PodsShortcuts.cancelLegacyPeriodicWork(app) }
            delay(3_500) // once on cold open, after the first load; event-driven thereafter
            runCatching { PodsShortcuts.refresh(app) }
            runCatching { updateAll(app) }
        }
    }

    /** Re-render every widget (off the main thread). */
    fun requestUpdate(ctx: Context) {
        val app = ctx.applicationContext
        scope.launch { updateAll(app) }
    }

    fun updateAll(ctx: Context) { updateTiles(ctx); updateStrips(ctx) }

    fun updateTiles(ctx: Context) {
        val mgr = AppWidgetManager.getInstance(ctx)
        for (id in mgr.getAppWidgetIds(ComponentName(ctx, ShowTileWidgetProvider::class.java))) {
            runCatching { mgr.updateAppWidget(id, renderTile(ctx, mgr, id)) }
        }
    }

    fun updateStrips(ctx: Context) {
        val mgr = AppWidgetManager.getInstance(ctx)
        val ids = mgr.getAppWidgetIds(ComponentName(ctx, NowStripWidgetProvider::class.java))
        if (ids.isEmpty()) return
        val views = renderStrip(ctx)
        for (id in ids) runCatching { mgr.updateAppWidget(id, views) }
    }

    // ---- rendering ----

    /** What a target means right now: the show (for art) and, when known, the episode. */
    data class Resolved(val feed: Feed?, val episode: Episode?)

    fun resolve(ctx: Context, t: PlayTarget): Resolved {
        val c = PodsController.from(ctx)
        return when (t) {
            is PlayTarget.Latest -> Resolved(c.getFeedSnapshot(t.feedId), null)
            is PlayTarget.NextUnplayed -> Resolved(c.getFeedSnapshot(t.feedId), null)
            is PlayTarget.SpecificEpisode -> Resolved(c.getFeedSnapshot(t.feedId), null)
            PlayTarget.Resume -> c.getPlaybackSnapshot().let { p ->
                val recentInProg = c.getRecentSnapshot(5).firstOrNull { it.episode.isInProgress }
                val e = p.episode ?: recentInProg?.episode ?: c.getTopSuggestedSnapshot(3).firstOrNull { it.episode.isInProgress }?.episode
                Resolved(p.feed ?: recentInProg?.feed ?: e?.let { c.getFeedSnapshot(it.feedId) }, e)
            }
            PlayTarget.Suggested -> c.getTopSuggestedSnapshot(1).firstOrNull().let { Resolved(it?.feed, it?.episode) }
            is PlayTarget.Search -> Resolved(null, null)
        }
    }

    private fun label(t: PlayTarget): String = when (t) {
        is PlayTarget.Latest -> "Latest"
        is PlayTarget.NextUnplayed -> "Next unplayed"
        is PlayTarget.SpecificEpisode -> "Episode"
        is PlayTarget.Search -> t.query.ifBlank { "Search" }
        PlayTarget.Resume -> "Resume"
        PlayTarget.Suggested -> "Suggested now"
    }

    private fun art(ctx: Context, url: String?) =
        ArtworkCache.get(ctx).loadBlocking(url)?.let { ArtworkCache.rounded(it, 0.25f) }

    private fun playIntent(ctx: Context, id: Int, t: PlayTarget): PendingIntent = PendingIntent.getBroadcast(
        ctx, id, PlayTarget.broadcastIntent(ctx, t), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** A tile before it's configured opens the config screen. */
    private fun configIntent(ctx: Context, id: Int): PendingIntent = PendingIntent.getActivity(
        ctx, 10_000 + id,
        Intent(ctx, ShowTileConfigActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun renderTile(ctx: Context, mgr: AppWidgetManager, id: Int): RemoteViews {
        val t = WidgetPrefs.target(ctx, id) ?: PlayTarget.Suggested
        val configured = WidgetPrefs.target(ctx, id) != null
        val r = runCatching { resolve(ctx, t) }.getOrDefault(Resolved(null, null))
        val feed = r.feed
        val bmp = art(ctx, r.episode?.imageUrl?.takeIf { it.isNotBlank() } ?: feed?.imageUrl)
        val title = feed?.title ?: r.episode?.showTitle ?: "Pods"
        val sub = when {
            r.episode != null -> label(t) + " · " + r.episode.title
            feed?.latestEpisodeTitle != null && (t is PlayTarget.Latest || t is PlayTarget.NextUnplayed) -> label(t) + " · " + feed.latestEpisodeTitle
            else -> label(t)
        }
        val unplayed = (feed?.unplayedCount ?: 0) > 0
        val click = if (configured || feed != null) playIntent(ctx, id, t) else configIntent(ctx, id)

        fun build(layout: Int, wide: Boolean) = RemoteViews(ctx.packageName, layout).apply {
            if (bmp != null) setImageViewBitmap(R.id.tile_art, bmp) else setImageViewResource(R.id.tile_art, R.drawable.widget_art_placeholder)
            setViewVisibility(R.id.tile_dot, if (unplayed) View.VISIBLE else View.GONE)
            setContentDescription(R.id.tile_art, "Play ${label(t).lowercase()}: $title")
            if (wide) {
                setTextViewText(R.id.tile_title, title)
                setTextViewText(R.id.tile_subtitle, sub)
            }
            setOnClickPendingIntent(R.id.tile_root, click)
        }

        val small = build(R.layout.widget_show_tile, false)
        val wide = build(R.layout.widget_show_tile_wide, true)
        return if (Build.VERSION.SDK_INT >= 31) {
            RemoteViews(mapOf(SizeF(40f, 40f) to small, SizeF(110f, 40f) to wide))
        } else {
            val minW = mgr.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
            if (minW >= 110) wide else small
        }
    }

    fun renderStrip(ctx: Context): RemoteViews {
        val c = PodsController.from(ctx)
        val p = runCatching { c.getPlaybackSnapshot() }.getOrNull()
        val ep = p?.episode
        val v = RemoteViews(ctx.packageName, R.layout.widget_now_strip)
        val feed = p?.feed ?: ep?.let { c.getFeedSnapshot(it.feedId) }
        val bmp = art(ctx, ep?.imageUrl?.takeIf { it.isNotBlank() } ?: feed?.imageUrl)
        if (bmp != null) v.setImageViewBitmap(R.id.strip_art, bmp) else v.setImageViewResource(R.id.strip_art, R.drawable.widget_art_placeholder)

        val active = p?.isPlaying == true || p?.isLoading == true
        if (ep != null && p != null) {
            v.setTextViewText(R.id.strip_title, ep.title)
            val dur = if (p.durationMs > 0) p.durationMs else ep.effectiveDurationMs
            val sub = if (Fmt.loading(p)) {
                p.statusText?.takeIf { it.isNotBlank() } ?: if (p.isLoading) "Connecting…" else "Buffering…"
            } else {
                val left = if (dur > 0) Fmt.words(dur - p.positionMs) + " left" else ""
                listOf(feed?.title ?: ep.showTitle, left).filter { it.isNotBlank() }.joinToString(" · ")
            }
            v.setTextViewText(R.id.strip_subtitle, sub)
        } else {
            v.setTextViewText(R.id.strip_title, ctx.getString(R.string.widget_nothing))
            v.setTextViewText(R.id.strip_subtitle, ctx.getString(R.string.widget_tap_to_start))
        }

        // H9: Send explicit PAUSE or PLAY matching the drawn icon (never TOGGLE from a stale Pause icon!).
        v.setImageViewResource(R.id.strip_play_icon, if (active) R.drawable.ic_pause else R.drawable.ic_play)
        v.setContentDescription(R.id.strip_play, ctx.getString(if (active) R.string.widget_pause else R.string.widget_play))
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val (reqCode, actionIntent) = when {
            active -> 10 to PlayTarget.pauseBroadcast(ctx)
            ep != null -> 11 to PlayTarget.playBroadcast(ctx)
            else -> 12 to PlayTarget.broadcastIntent(ctx, PlayTarget.Resume)
        }
        v.setOnClickPendingIntent(R.id.strip_play, PendingIntent.getBroadcast(ctx, reqCode, actionIntent, flags))
        v.setOnClickPendingIntent(R.id.strip_skip, PendingIntent.getBroadcast(ctx, 2, PlayTarget.skipForwardBroadcast(ctx), flags))
        v.setViewVisibility(R.id.strip_skip, if (ep != null) View.VISIBLE else View.GONE)
        v.setOnClickPendingIntent(R.id.strip_art, openApp(ctx))
        v.setOnClickPendingIntent(R.id.strip_text, openApp(ctx))
        return v
    }
}

/** Runs [work] on a background thread within the broadcast's goAsync window. */
internal fun android.content.BroadcastReceiver.async(work: () -> Unit) {
    val pending = goAsync()
    Thread {
        try { work() } finally { pending.finish() }
    }.start()
}

class ShowTileWidgetProvider : android.appwidget.AppWidgetProvider() {
    override fun onUpdate(context: Context, mgr: AppWidgetManager, ids: IntArray) = async {
        for (id in ids) runCatching { mgr.updateAppWidget(id, PodsWidgets.renderTile(context, mgr, id)) }
    }

    override fun onAppWidgetOptionsChanged(context: Context, mgr: AppWidgetManager, id: Int, options: Bundle) = async {
        runCatching { mgr.updateAppWidget(id, PodsWidgets.renderTile(context, mgr, id)) }
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        for (id in ids) WidgetPrefs.remove(context, id)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == PlayTarget.ACTION_WIDGETS_CHANGED) async { PodsWidgets.updateTiles(context) }
        else super.onReceive(context, intent)
    }
}

class NowStripWidgetProvider : android.appwidget.AppWidgetProvider() {
    override fun onUpdate(context: Context, mgr: AppWidgetManager, ids: IntArray) = async {
        val v = PodsWidgets.renderStrip(context)
        for (id in ids) runCatching { mgr.updateAppWidget(id, v) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == PlayTarget.ACTION_WIDGETS_CHANGED) async { PodsWidgets.updateStrips(context) }
        else super.onReceive(context, intent)
    }
}
