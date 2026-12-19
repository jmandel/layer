package dev.mandel.layer.pods.playback

import dev.mandel.layer.pods.PodsControllerImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PlaybackForegroundAndShutdownTest {

    @Test
    fun playAndResumeDefaultToForegroundService() {
        assertTrue(
            "Playback must default to foreground service promotion so screen-off audio is never muted/stopped",
            PodsControllerImpl.defaultPreferForegroundForPlayback(),
        )
    }

    @Test
    fun executeIfActiveRunsOnLiveExecutorAndSkipsAfterShutdown() {
        val exec = Executors.newSingleThreadExecutor()
        val ran = AtomicInteger(0)
        val latch = CountDownLatch(1)

        val accepted = PodsPlaybackService.executeIfActive(exec) {
            ran.incrementAndGet()
            latch.countDown()
        }
        assertTrue(accepted)
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(1, ran.get())

        exec.shutdown()
        assertTrue(exec.awaitTermination(2, TimeUnit.SECONDS))

        val afterShutdown = PodsPlaybackService.executeIfActive(exec) {
            ran.incrementAndGet()
        }
        assertFalse("Shutdown executor must never throw RejectedExecutionException", afterShutdown)
        assertEquals(1, ran.get())
    }

    @Test
    fun executeIfActiveCatchesConcurrentRejectedExecution() {
        val rejecting = object : AbstractExecutorService() {
            override fun shutdown() = Unit
            override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
            override fun isShutdown(): Boolean = false
            override fun isTerminated(): Boolean = false
            override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
            override fun execute(command: Runnable) {
                throw RejectedExecutionException("raced with onDestroy shutdown")
            }
        }

        val accepted = PodsPlaybackService.executeIfActive(rejecting) { }
        assertFalse(accepted)
    }
}
