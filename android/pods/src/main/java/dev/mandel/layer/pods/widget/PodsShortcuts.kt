package dev.mandel.layer.pods.widget

import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.mandel.layer.pods.art.ArtworkCache
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.PlayTarget
import dev.mandel.layer.pods.model.PodsController
import java.util.concurrent.TimeUnit

/**
 * Launcher shortcuts. Dynamic: the top three Suggest picks for this hour of
 * the week ("Up First" on weekday mornings), refreshed hourly. Pinned: one
 * per show, from its settings or an episode's sheet; both play the show's
 * latest episode through MainActivity.
 */
object PodsShortcuts {
    private const val WORK = "pods-shortcuts"

    fun schedule(ctx: Context) {
        val constraints = Constraints.Builder()
            .setRequiresBatteryNotLow(true)
            .build()
        val req = PeriodicWorkRequestBuilder<ShortcutWorker>(4, TimeUnit.HOURS, 30, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()
        runCatching { WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, req) }
    }

    /** Off the main thread (loads art). */
    fun refresh(ctx: Context) {
        val c = PodsController.from(ctx)
        val picks = c.getTopSuggestedSnapshot(3).distinctBy { it.feed.id }
        val max = ShortcutManagerCompat.getMaxShortcutCountPerActivity(ctx).coerceAtMost(4)
        val list = picks.take(max).mapIndexed { i, p ->
            build(ctx, "s-" + p.feed.id, p.feed, blockingArt = true).setRank(i).build()
        }
        ShortcutManagerCompat.setDynamicShortcuts(ctx, list)
    }

    /** Ask the launcher to pin "Play latest <show>". False when the launcher can't. Safe on the main thread. */
    fun requestPin(ctx: Context, feed: Feed): Boolean {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(ctx)) return false
        val info = build(ctx, "p-" + feed.id, feed, blockingArt = false).build()
        return ShortcutManagerCompat.requestPinShortcut(ctx, info, null)
    }

    private fun build(ctx: Context, id: String, feed: Feed, blockingArt: Boolean): ShortcutInfoCompat.Builder {
        val cache = ArtworkCache.get(ctx)
        val bmp = if (blockingArt) cache.loadBlocking(feed.imageUrl) else cache.peek(feed.imageUrl)
        val icon = bmp?.let { IconCompat.createWithAdaptiveBitmap(ArtworkCache.adaptiveIcon(it)) }
            ?: IconCompat.createWithResource(ctx, dev.mandel.layer.pods.R.drawable.ic_shortcut_play)
        val short = feed.title.removePrefix("The ").let { if (it.length <= 12) it else it.take(11).trimEnd() + "…" }
        return ShortcutInfoCompat.Builder(ctx, id)
            .setShortLabel(short)
            .setLongLabel("Play latest ${feed.title}".let { if (it.length <= 25) it else it.take(24).trimEnd() + "…" })
            .setIcon(icon)
            .setIntent(PlayTarget.activityIntent(ctx, PlayTarget.Latest(feed.id)))
    }

    /** Shortcut tapped: the launcher learns which ones get used. */
    fun reportUsed(ctx: Context, feedId: String) {
        runCatching { ShortcutManagerCompat.reportShortcutUsed(ctx, "s-$feedId") }
    }
}

class ShortcutWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        runCatching { PodsShortcuts.refresh(applicationContext) }
        // "Suggested" tiles change with the hour too.
        runCatching { PodsWidgets.updateTiles(applicationContext) }
        return Result.success()
    }
}
