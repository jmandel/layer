package dev.mandel.layer.pods.transcript

import dev.mandel.layer.pods.model.TranscriptThermalBanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class TranscriptionForegroundTest {

    // ---- Notification formatting tests ----

    @Test
    fun titleUsesEpisodeTitleOrCalmFallback() {
        val withTitle = formatTranscriptionNotification(
            TranscriptionNotificationState(
                feedId = "f1",
                epId = "e1",
                episodeTitle = "  How Rockets Work  ",
                durationMs = 1_800_000L,
            ),
        )
        assertEquals("Transcribing · How Rockets Work", withTitle.title)

        val blankTitle = formatTranscriptionNotification(
            TranscriptionNotificationState(
                feedId = "f1",
                epId = "e1",
                episodeTitle = "   ",
                durationMs = 1_800_000L,
            ),
        )
        assertEquals("Transcribing episode", blankTitle.title)
    }

    @Test
    fun beforeChunkOneShowsStartingWithDeterminateZeroWhenDurationKnown() {
        val knownDur = formatTranscriptionNotification(
            TranscriptionNotificationState(
                feedId = "f1",
                epId = "e1",
                episodeTitle = "Episode 1",
                coveredMs = 0L,
                durationMs = 1_820_000L,
                estimatedRemainingMs = null,
            ),
        )
        assertEquals("Starting…", knownDur.contentText)
        assertFalse("Known duration must use determinate progress bar (§8)", knownDur.indeterminate)
        assertEquals(1000, knownDur.progressMax)
        assertEquals(0, knownDur.progressCurrent)

        val unknownDur = formatTranscriptionNotification(
            TranscriptionNotificationState(
                feedId = "f1",
                epId = "e1",
                episodeTitle = "Episode 1",
                coveredMs = 0L,
                durationMs = null,
                estimatedRemainingMs = null,
            ),
        )
        assertEquals("Starting…", unknownDur.contentText)
        assertTrue("Unknown duration uses indeterminate progress bar (§8)", unknownDur.indeterminate)
        assertEquals(0, unknownDur.progressCurrent)
    }

    @Test
    fun liveProgressFormatsTruthfulCoveragePercentEtaAndPermille() {
        // 8:00 of 30:20 · 26% · ~2 min left
        val content = formatTranscriptionNotification(
            TranscriptionNotificationState(
                feedId = "f1",
                epId = "e1",
                episodeTitle = "Deep Dive",
                coveredMs = 8L * 60_000L,
                durationMs = 30L * 60_000L + 20_000L,
                estimatedRemainingMs = 2L * 60_000L,
            ),
        )
        assertEquals("Transcribing · Deep Dive", content.title)
        assertEquals("8:00 of 30:20 · 26% · ~2 min left", content.contentText)
        assertFalse(content.indeterminate)
        assertEquals(1000, content.progressMax)
        assertEquals(264, content.progressCurrent) // 480 / 1820 * 1000 = 263.7 -> 264
    }

    @Test
    fun unknownDurationWithCoverageRemainsIndeterminateAndOmitsPercentage() {
        val content = formatTranscriptionNotification(
            TranscriptionNotificationState(
                feedId = "f1",
                epId = "e1",
                episodeTitle = "Live Stream",
                coveredMs = 8L * 60_000L,
                durationMs = null,
                estimatedRemainingMs = null,
            ),
        )
        assertEquals("8:00 transcribed", content.contentText)
        assertTrue(content.indeterminate)
        assertEquals(0, content.progressCurrent)
    }

    @Test
    fun resumedEpisodeBeforeNewEtaShowsCoverageOnlyAndThermalStatesRenderClearly() {
        val resumed = formatTranscriptionNotification(
            TranscriptionNotificationState(
                feedId = "f1",
                epId = "e1",
                episodeTitle = "Ep 2",
                coveredMs = 8L * 60_000L,
                durationMs = 30L * 60_000L + 20_000L,
                estimatedRemainingMs = null,
            ),
        )
        assertEquals("8:00 of 30:20 · 26%", resumed.contentText)

        val reduced = formatTranscriptionNotification(
            TranscriptionNotificationState(
                feedId = "f1",
                epId = "e1",
                episodeTitle = "Ep 2",
                coveredMs = 8L * 60_000L,
                durationMs = 30L * 60_000L + 20_000L,
                estimatedRemainingMs = 2L * 60_000L,
                thermal = TranscriptThermalBanner.REDUCED,
            ),
        )
        assertEquals("8:00 of 30:20 · 26% · ~2 min left · Going slower to stay cool", reduced.contentText)

        val thermalPaused = formatTranscriptionNotification(
            TranscriptionNotificationState(
                feedId = "f1",
                epId = "e1",
                episodeTitle = "Ep 2",
                coveredMs = 8L * 60_000L,
                durationMs = 30L * 60_000L + 20_000L,
                thermal = TranscriptThermalBanner.PAUSED,
            ),
        )
        assertEquals("Paused while cooling · 8:00 of 30:20 · 26%", thermalPaused.contentText)

        val queued = formatTranscriptionNotification(
            TranscriptionNotificationState(
                feedId = "f1",
                epId = "e1",
                episodeTitle = "Ep 2",
                durationMs = 30L * 60_000L,
                queuedAhead = 2,
            ),
        )
        assertEquals("Queued · 2 episodes ahead", queued.contentText)
    }

    // ---- Foreground tracker lifecycle & throttling tests ----

    @Test
    fun trackerThrottlesRoutineUpdatesToOneHzAndHonorsForcedUpdates() {
        val tracker = TranscriptionForegroundTracker(throttleIntervalMs = 1_000L)
        val base = TranscriptionNotificationState(
            feedId = "f1",
            epId = "e1",
            episodeTitle = "Ep 1",
            durationMs = 600_000L,
        )

        // Initial start launches the foreground service.
        val d0 = tracker.onSessionStarted("f1.e1", base, nowMs = 1_000L)
        assertEquals(ForegroundDirective.StartOrUpdate(base, startService = true), d0)
        assertTrue(tracker.isServiceRunning())
        assertEquals(1, tracker.activeCount())

        // Routine update within 1000ms is throttled.
        val tick1 = base.copy(coveredMs = 30_000L, estimatedRemainingMs = 90_000L)
        assertEquals(ForegroundDirective.NoOp, tracker.onSessionUpdated("f1.e1", tick1, nowMs = 1_400L))
        assertEquals(ForegroundDirective.NoOp, tracker.onSessionUpdated("f1.e1", tick1, nowMs = 1_999L))

        // Update at >= 1000ms publishes without re-triggering startService.
        val tick2 = base.copy(coveredMs = 60_000L, estimatedRemainingMs = 80_000L)
        assertEquals(
            ForegroundDirective.StartOrUpdate(tick2, startService = false),
            tracker.onSessionUpdated("f1.e1", tick2, nowMs = 2_000L),
        )

        // Forced update (e.g. thermal change or chunk 1 transition) bypasses throttle immediately.
        val thermal = tick2.copy(thermal = TranscriptThermalBanner.PAUSED, estimatedRemainingMs = null)
        assertEquals(
            ForegroundDirective.StartOrUpdate(thermal, startService = false),
            tracker.onSessionUpdated("f1.e1", thermal, nowMs = 2_100L, force = true),
        )
    }

    @Test
    fun trackerStopsCleanlyOnLastSessionAndIgnoresStaleLateEvents() {
        val tracker = TranscriptionForegroundTracker(throttleIntervalMs = 1_000L)
        val epA = TranscriptionNotificationState("f1", "e1", "Episode A", durationMs = 600_000L)
        val epB = TranscriptionNotificationState("f2", "e2", "Episode B", durationMs = 900_000L)

        // Start A -> starts FGS.
        assertEquals(
            ForegroundDirective.StartOrUpdate(epA, startService = true),
            tracker.onSessionStarted("f1.e1", epA, nowMs = 100L),
        )

        // Start B while A is still active -> keeps A primary and does not re-start FGS.
        assertEquals(
            ForegroundDirective.NoOp,
            tracker.onSessionStarted("f2.e2", epB, nowMs = 200L),
        )
        assertEquals(2, tracker.activeCount())
        assertEquals(epA, tracker.currentDisplayed())

        // Stop A -> promotes B to the notification; FGS stays running!
        assertEquals(
            ForegroundDirective.StartOrUpdate(epB, startService = false),
            tracker.onSessionStopped("f1.e1", nowMs = 500L),
        )
        assertTrue(tracker.isServiceRunning())
        assertEquals(1, tracker.activeCount())
        assertEquals(epB, tracker.currentDisplayed())

        // Stale update for A after it stopped must be ignored.
        assertEquals(
            ForegroundDirective.NoOp,
            tracker.onSessionUpdated("f1.e1", epA.copy(coveredMs = 90_000L), nowMs = 2_000L, force = true),
        )

        // Stop B (last active session) -> emits Stop.
        assertEquals(ForegroundDirective.Stop, tracker.onSessionStopped("f2.e2", nowMs = 2_500L))
        assertFalse(tracker.isServiceRunning())
        assertEquals(0, tracker.activeCount())
        assertNull(tracker.currentDisplayed())

        // Repeat stop (e.g. pause() + finally block) is idempotent.
        assertEquals(ForegroundDirective.NoOp, tracker.onSessionStopped("f2.e2", nowMs = 2_600L))

        // Late update after all sessions stopped never resurrects FGS.
        assertEquals(
            ForegroundDirective.NoOp,
            tracker.onSessionUpdated("f2.e2", epB.copy(coveredMs = 120_000L), nowMs = 5_000L, force = true),
        )
        assertFalse(tracker.isServiceRunning())

        // Starting a fresh session later re-triggers startService = true.
        assertEquals(
            ForegroundDirective.StartOrUpdate(epA, startService = true),
            tracker.onSessionStarted("f1.e1", epA, nowMs = 6_000L),
        )
        assertTrue(tracker.isServiceRunning())
    }

    @Test
    fun safeForegroundCallCatchesBackgroundStartRefusalsWithoutCrashing() {
        var refused: Throwable? = null
        val okIllegalState = runSafeForegroundCall(onRefused = { refused = it }) {
            throw IllegalStateException("ForegroundServiceStartNotAllowedException simulated")
        }
        assertFalse(okIllegalState)
        assertTrue(refused is IllegalStateException)

        refused = null
        val okSecurity = runSafeForegroundCall(onRefused = { refused = it }) {
            throw SecurityException("Missing FGS permission")
        }
        assertFalse(okSecurity)
        assertTrue(refused is SecurityException)

        var ran = false
        val okNormal = runSafeForegroundCall {
            ran = true
        }
        assertTrue(okNormal)
        assertTrue(ran)
    }

    // ---- Service concurrency & Android 12–16 FGS contract race tests ----

    private class FakeForegroundServiceOps(
        private val onUpdateNotification: () -> Unit = {},
    ) : ForegroundServiceOps {
        val events: MutableList<String> = Collections.synchronizedList(ArrayList())
        val notificationVisible = AtomicBoolean(false)
        val wakeLockHeld = AtomicBoolean(false)
        val notifyAfterCancelCount = AtomicInteger(0)
        private val cancelledAfterStop = AtomicBoolean(false)

        override fun startForegroundWithState(state: TranscriptionNotificationState): Boolean {
            events += "startForeground:${state.epId}"
            notificationVisible.set(true)
            cancelledAfterStop.set(false)
            return true
        }

        override fun updateNotification(state: TranscriptionNotificationState): Boolean {
            onUpdateNotification()
            if (cancelledAfterStop.get()) {
                notifyAfterCancelCount.incrementAndGet()
            }
            events += "notify:${state.coveredMs}"
            notificationVisible.set(true)
            return true
        }

        override fun stopForegroundRemove() {
            events += "stopForeground"
            notificationVisible.set(false)
        }

        override fun cancelNotification() {
            events += "cancel"
            notificationVisible.set(false)
            cancelledAfterStop.set(true)
        }

        override fun stopSelfNow() {
            events += "stopSelf"
        }

        override fun refreshWakeLock() {
            wakeLockHeld.set(true)
        }

        override fun releaseWakeLock() {
            wakeLockHeld.set(false)
        }
    }

    @Test
    fun updateIfRunningCannotPostGhostNotificationAfterStop() {
        // 1. Deterministic interleaving: thread A enters updateNotification and holds the lock
        //    while thread B calls stop(); stop() must wait and cancel strictly AFTER notify!
        val enteredNotify = CountDownLatch(1)
        val allowNotifyFinish = CountDownLatch(1)
        val lifecycle = ForegroundServiceLifecycle()
        val ops = FakeForegroundServiceOps(
            onUpdateNotification = {
                enteredNotify.countDown()
                allowNotifyFinish.await(2, TimeUnit.SECONDS)
            },
        )
        val base = TranscriptionNotificationState("f1", "e1", "Episode 1", durationMs = 600_000L)

        lifecycle.onCreated(ops)
        lifecycle.startOrUpdate(base, startService = true) {}
        assertTrue(lifecycle.onStartCommand(ops, base))

        val pool = Executors.newFixedThreadPool(2)
        try {
            val updateFuture = pool.submit<Boolean> {
                lifecycle.updateIfRunning(ops, base.copy(coveredMs = 30_000L))
            }
            assertTrue("Update thread must enter notify", enteredNotify.await(2, TimeUnit.SECONDS))

            val stopFinished = AtomicBoolean(false)
            val stopFuture = pool.submit {
                lifecycle.stop()
                stopFinished.set(true)
            }
            // Give stop() a moment to contend on the shared lock.
            Thread.sleep(40L)
            assertFalse("stop() must serialize behind in-flight notify()", stopFinished.get())

            allowNotifyFinish.countDown()
            assertTrue(updateFuture.get(2, TimeUnit.SECONDS))
            stopFuture.get(2, TimeUnit.SECONDS)

            assertFalse("Ghost ongoing notification must NEVER remain visible after stop()", ops.notificationVisible.get())
            assertFalse("WakeLock must be released after stop()", ops.wakeLockHeld.get())
            assertEquals(0, ops.notifyAfterCancelCount.get())
            assertTrue(
                "cancel must happen strictly after notify: ${ops.events}",
                ops.events.lastIndexOf("cancel") > ops.events.lastIndexOf("notify:30000"),
            )

            // Late updateIfRunning() after stop() returns false and never posts notify.
            assertFalse(lifecycle.updateIfRunning(ops, base.copy(coveredMs = 60_000L)))
            assertFalse(ops.notificationVisible.get())
            assertEquals(0, ops.notifyAfterCancelCount.get())

            // 2. Concurrent stress test: race startOrUpdate(startService=false) vs stop() 200 times.
            repeat(200) { iter ->
                val stressLifecycle = ForegroundServiceLifecycle()
                val stressOps = FakeForegroundServiceOps()
                stressLifecycle.onCreated(stressOps)
                stressLifecycle.startOrUpdate(base, startService = true) {}
                stressLifecycle.onStartCommand(stressOps, base)

                val go = CountDownLatch(1)
                val f1 = pool.submit {
                    go.await()
                    repeat(5) { tick ->
                        stressLifecycle.startOrUpdate(
                            base.copy(coveredMs = (iter * 10L + tick + 1) * 1_000L),
                            startService = false,
                        ) {}
                    }
                }
                val f2 = pool.submit {
                    go.await()
                    stressLifecycle.stop()
                }
                go.countDown()
                f1.get(2, TimeUnit.SECONDS)
                f2.get(2, TimeUnit.SECONDS)

                assertFalse("Iteration $iter left ghost notification!", stressOps.notificationVisible.get())
                assertFalse("Iteration $iter leaked WakeLock!", stressOps.wakeLockHeld.get())
                assertEquals("Iteration $iter posted notify after cancel!", 0, stressOps.notifyAfterCancelCount.get())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun stopBeforeStartForegroundDefersTeardownToOnStartCommandSoFgsContractIsAlwaysSatisfied() {
        val lifecycle = ForegroundServiceLifecycle()
        val ops = FakeForegroundServiceOps()
        val state = TranscriptionNotificationState("f1", "e1", "Episode 1", durationMs = 600_000L)

        var serviceLaunches = 0
        lifecycle.startOrUpdate(state, startService = true) { serviceLaunches++ }
        assertEquals(1, serviceLaunches)

        // Window between onCreate() and onStartCommand() (inForeground == false):
        lifecycle.onCreated(ops)
        lifecycle.stop()

        assertTrue(
            "stop() before startForeground() MUST NOT call stopSelf() directly (Android 12-16 FGS crash risk): ${ops.events}",
            ops.events.isEmpty(),
        )

        // Now Android delivers onStartCommand(): MUST call startForeground() FIRST, then stop cleanly!
        assertFalse(lifecycle.onStartCommand(ops, state))
        assertEquals(
            listOf("startForeground:e1", "stopForeground", "cancel", "stopSelf"),
            ops.events,
        )
        assertFalse(ops.notificationVisible.get())
        assertFalse(ops.wakeLockHeld.get())

        // Also verify stop() BEFORE onCreate() satisfies startForeground() first when onStartCommand() arrives.
        val earlyLifecycle = ForegroundServiceLifecycle()
        val earlyOps = FakeForegroundServiceOps()
        earlyLifecycle.startOrUpdate(state, startService = true) {}
        earlyLifecycle.stop()
        earlyLifecycle.onCreated(earlyOps)
        assertTrue(earlyOps.events.isEmpty())
        assertFalse(earlyLifecycle.onStartCommand(earlyOps, state))
        assertEquals(
            listOf("startForeground:e1", "stopForeground", "cancel", "stopSelf"),
            earlyOps.events,
        )

        // Conversely, when already inForeground == true, stop() tears down immediately!
        val activeLifecycle = ForegroundServiceLifecycle()
        val activeOps = FakeForegroundServiceOps()
        activeLifecycle.onCreated(activeOps)
        activeLifecycle.startOrUpdate(state, startService = true) {}
        assertTrue(activeLifecycle.onStartCommand(activeOps, state))
        activeLifecycle.stop()
        assertEquals(
            listOf("startForeground:e1", "stopForeground", "cancel", "stopSelf"),
            activeOps.events,
        )
        assertFalse(activeOps.notificationVisible.get())
        assertFalse(activeOps.wakeLockHeld.get())
    }
}
