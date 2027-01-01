package dev.mandel.layer.pods.playback

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.mandel.layer.pods.model.AdCutSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class PodsForwardingPlayerTest {

    private class FakePlayer(
        private var rawPositionMs: Long,
        private var rawDurationMs: Long,
    ) : SimpleBasePlayer(android.os.Looper.getMainLooper()) {
        val recordedRawSeeks = mutableListOf<Long>()
        var preparedCount = 0

        override fun getState(): State = State.Builder()
            .setAvailableCommands(
                Player.Commands.Builder()
                    .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_FORWARD)
                    .add(Player.COMMAND_SEEK_BACK)
                    .add(Player.COMMAND_PLAY_PAUSE)
                    .add(Player.COMMAND_PREPARE)
                    .build(),
            )
            .setPlaybackState(Player.STATE_READY)
            .setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setContentPositionMs { rawPositionMs }
            .setPlaylist(
                listOf(
                    MediaItemData.Builder("ep1")
                        .setDurationUs(rawDurationMs * 1000L)
                        .build(),
                ),
            )
            .build()

        override fun handleSeek(
            mediaItemIndex: Int,
            positionMs: Long,
            seekCommand: Int,
        ): ListenableFuture<*> {
            recordedRawSeeks += positionMs
            rawPositionMs = positionMs
            return Futures.immediateVoidFuture()
        }

        override fun handlePrepare(): ListenableFuture<*> {
            preparedCount++
            return Futures.immediateVoidFuture()
        }
    }

    @Test
    fun seekForwardAndBackProjectProgrammeTimeClampNearEndAndNotifyService() {
        val fake = FakePlayer(rawPositionMs = 150_000L, rawDurationMs = 360_000L)
        val serviceSeeks = mutableListOf<Long>()
        val forwarding = PodsForwardingPlayer(
            player = fake,
            onExternalSeek = { serviceSeeks += it },
        ).apply {
            // 60s ad from 60s..120s -> raw 150s == programme 90s; raw 360s == programme 300s.
            adCutPlan = AdCutPlan(
                cuts = listOf(AdCutSegment(startMs = 60_000L, endMs = 120_000L, label = "Ad")),
                rawDurationMs = 360_000L,
                programmeDurationMs = 300_000L,
            )
        }

        assertEquals(90_000L, forwarding.currentPosition)
        assertEquals(300_000L, forwarding.duration)

        // +30s forward -> programme 120s -> raw 180s
        forwarding.seekForward()
        assertEquals(180_000L, fake.recordedRawSeeks.last())
        assertEquals(120_000L, serviceSeeks.last())

        // -10s back -> programme 110s -> raw 170s
        forwarding.seekBack()
        assertEquals(170_000L, fake.recordedRawSeeks.last())
        assertEquals(110_000L, serviceSeeks.last())

        // Seek near end (programme 285s -> raw 345s), then +30s clamps to duration - 1s (299s) instead of EOF
        forwarding.seekTo(285_000L)
        forwarding.seekForward()
        assertEquals(299_000L, serviceSeeks.last())
        assertEquals(359_000L, fake.recordedRawSeeks.last())
    }

    @Test
    fun onExternalPrepareSwallowsPrepareWhenRebuildNeeded() {
        val fake = FakePlayer(rawPositionMs = 0L, rawDurationMs = 100_000L)
        var shouldSwallow = true
        val forwarding = PodsForwardingPlayer(
            player = fake,
            onExternalPrepare = { shouldSwallow },
        )

        forwarding.prepare()
        assertEquals(0, fake.preparedCount)

        shouldSwallow = false
        forwarding.prepare()
        assertEquals(1, fake.preparedCount)
        assertTrue(forwarding.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT))
        assertTrue(forwarding.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS))
    }
}
