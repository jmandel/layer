package dev.mandel.antennapod.layer

import de.danoeh.antennapod.model.feed.FeedMedia
import de.danoeh.antennapod.net.sync.serviceinterface.EpisodeAction
import de.danoeh.antennapod.net.sync.serviceinterface.SynchronizationQueue

/**
 * AntennaPod calls SynchronizationQueue (its gpodder.net / Nextcloud hook) at
 * exactly the moments the layer cares about: playback paused, stopped or
 * ended, episodes marked played, subscriptions added or removed. This passes
 * every call on to the original queue unchanged and also asks [LayerSync] for
 * a pass.
 */
internal class LayerSyncQueue(private val inner: SynchronizationQueue) : SynchronizationQueue() {
    override fun sync() = inner.sync()
    override fun syncImmediately() = inner.syncImmediately()
    override fun fullSync() = inner.fullSync()
    override fun syncIfNotSyncedRecently() = inner.syncIfNotSyncedRecently()
    override fun clear() = inner.clear()

    override fun enqueueFeedAdded(downloadUrl: String?) {
        inner.enqueueFeedAdded(downloadUrl)
        LayerSync.request()
    }

    override fun enqueueFeedRemoved(downloadUrl: String?) {
        inner.enqueueFeedRemoved(downloadUrl)
        LayerSync.request()
    }

    override fun enqueueEpisodeAction(action: EpisodeAction) {
        inner.enqueueEpisodeAction(action)
        LayerSync.episodeChanged(action.podcast)
    }

    override fun enqueueEpisodePlayed(media: FeedMedia, startPosition: Int, completed: Boolean) {
        inner.enqueueEpisodePlayed(media, startPosition, completed)
        LayerSync.episodeChanged(media.item?.feed?.downloadUrl)
    }
}
