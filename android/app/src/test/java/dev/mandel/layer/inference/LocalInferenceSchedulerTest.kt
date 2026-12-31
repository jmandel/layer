package dev.mandel.layer.inference

import dev.mandel.layer.client.inference.TranscriptionPriority
import dev.mandel.layer.client.inference.TranscriptionThermalState
import dev.mandel.layer.inference.asr.ActiveTranscriptionHandle
import dev.mandel.layer.inference.asr.ThermalGovernor
import dev.mandel.layer.inference.asr.TranscriptionEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class LocalInferenceSchedulerTest {

    private val interactive = LocalWorkPriority.INTERACTIVE

    @Test
    fun gemmaWaitsForBothSpeechLeasesAndEvictsBoth() = runBlocking {
        withTimeout(2_000L) {
            val evicted = mutableSetOf<LocalModelSlot>()
            val scheduler = LocalInferenceScheduler(
                unloadGemma = {},
                unloadAsr = { evicted.add(LocalModelSlot.ASR) },
                unloadTts = { evicted.add(LocalModelSlot.TTS) },
            )
            val asr = scheduler.acquire(LocalModelSlot.ASR, interactive)
            val tts = scheduler.acquire(LocalModelSlot.TTS, interactive)
            val speech = setOf(LocalModelSlot.ASR, LocalModelSlot.TTS)
            assertEquals(speech, scheduler.currentResidentSlots())
            val gemma = async(start = CoroutineStart.UNDISPATCHED) {
                scheduler.acquire(LocalModelSlot.GEMMA, interactive)
            }
            assertFalse(gemma.isCompleted)
            asr.release()
            assertTrue(scheduler.hasWaiting())
            tts.release()
            gemma.await().release()
            assertEquals(speech, evicted)
        }
    }

    @Test
    fun onlyLiveAsrAllowsTtsPastQueuedGemma() = runBlocking {
        withTimeout(2_000L) {
            for (live in listOf(true, false)) {
                val scheduler = LocalInferenceScheduler({}, {})
                val priority = if (live) interactive else LocalWorkPriority.BACKGROUND
                val asr = scheduler.acquire(LocalModelSlot.ASR, priority, liveSession = live)
                assertEquals(live, scheduler.hasActiveLiveAsr())
                var idleCheckRan = false
                scheduler.unloadIfIdle(LocalModelSlot.TTS, skipDuringLiveAsr = true) {
                    idleCheckRan = true
                    false
                }
                assertEquals(!live, idleCheckRan)
                val gemma = async(start = CoroutineStart.UNDISPATCHED) {
                    scheduler.acquire(LocalModelSlot.GEMMA, interactive)
                }
                val voices = List(2) {
                    async(start = CoroutineStart.UNDISPATCHED) { scheduler.acquire(LocalModelSlot.TTS, interactive) }
                }
                assertFalse(gemma.isCompleted)
                voices.forEach { assertEquals(live, it.isCompleted) }
                if (live) voices.forEach { it.await().release() }
                assertTrue(scheduler.hasWaiting())
                asr.release()
                val exclusive = gemma.await()
                assertFalse(scheduler.hasActiveLiveAsr())
                if (!live) assertTrue(voices.none { it.isCompleted })
                exclusive.release()
                if (!live) voices.forEach { it.await().release() }
            }
        }
    }

    @Test
    fun idleTtsEvictionWhileAsrActiveRequiresFreshAdmission() = runBlocking {
        var checks = 0
        val scheduler = LocalInferenceScheduler({}, {}, canAdmit = {
            if (it == LocalModelSlot.TTS) checks++
            true
        })
        scheduler.withSlot(LocalModelSlot.ASR, interactive) {
            scheduler.withSlot(LocalModelSlot.TTS, interactive) {
                scheduler.markUnloaded(LocalModelSlot.TTS)
                scheduler.unloadIfIdle(LocalModelSlot.TTS) { error("Still active") }
            }
            scheduler.unloadIfIdle(LocalModelSlot.TTS) { false }
            scheduler.acquire(LocalModelSlot.TTS, interactive).release()
            assertEquals(1, checks)
            scheduler.markUnloaded(LocalModelSlot.TTS)
            assertEquals(setOf(LocalModelSlot.ASR), scheduler.currentResidentSlots())
            scheduler.acquire(LocalModelSlot.TTS, interactive).release()
            assertEquals(2, checks)
            scheduler.unloadIfIdle(LocalModelSlot.TTS) { true }
            assertEquals(setOf(LocalModelSlot.ASR), scheduler.currentResidentSlots())
            scheduler.acquire(LocalModelSlot.TTS, interactive).release()
            assertEquals(3, checks)
        }
    }

    @Test
    fun sharedAsrBlocksGemmaUntilBothReleaseAndLaterAsrWaitsItsTurn() = runBlocking {
        withTimeout(2_000L) {
            val scheduler = LocalInferenceScheduler({}, {})
            val priority = LocalWorkPriority.INTERACTIVE
            val first = scheduler.acquire(LocalModelSlot.ASR, priority)
            val second = async { scheduler.acquire(LocalModelSlot.ASR, priority) }.await()
            assertEquals(2, scheduler.queuedAhead(priority))
            val gemma = async(start = CoroutineStart.UNDISPATCHED) {
                scheduler.acquire(LocalModelSlot.GEMMA, priority)
            }
            val later = async(start = CoroutineStart.UNDISPATCHED) {
                scheduler.acquire(LocalModelSlot.ASR, priority)
            }
            assertFalse(gemma.isCompleted)
            first.release()
            yield()
            assertEquals(3, scheduler.queuedAhead(priority))
            assertTrue(scheduler.hasWaiting(priority))
            assertFalse(scheduler.tryWithSlotIfIdle(LocalModelSlot.ASR) {})
            scheduler.markUnloaded(LocalModelSlot.ASR)
            assertEquals(LocalModelSlot.ASR, scheduler.currentResidentSlot())
            assertFalse(gemma.isCompleted)
            second.release()
            val exclusive = gemma.await()
            assertFalse(later.isCompleted)
            assertEquals(LocalModelSlot.GEMMA, scheduler.currentResidentSlot())
            exclusive.release()
            later.await().release()
        }
    }

    @Test
    fun cancellingGemmaUnblocksAsrAndInteractiveWorkPreemptsAllBackgroundHolders() = runBlocking {
        withTimeout(2_000L) {
            val scheduler = LocalInferenceScheduler({}, {})
            val holders = List(2) { scheduler.acquire(LocalModelSlot.ASR, LocalWorkPriority.BACKGROUND) }
            val gemma = launch(start = CoroutineStart.UNDISPATCHED) {
                scheduler.withSlot(LocalModelSlot.GEMMA, LocalWorkPriority.INTERACTIVE) { error("Unexpected admission") }
            }
            assertTrue(holders.all { it.isPreempted })
            val peer = async(start = CoroutineStart.UNDISPATCHED) {
                scheduler.acquire(LocalModelSlot.ASR, LocalWorkPriority.INTERACTIVE)
            }
            assertFalse(peer.isCompleted)
            gemma.cancelAndJoin()
            peer.await().release()
            holders.forEach { it.release() }
        }
    }

    @Test
    fun concurrentAcquisitionAndCancellationPreserveGemmaExclusivity() = runBlocking(Dispatchers.Default) {
        val activeHolders = AtomicInteger(0)
        val gemmaActive = AtomicInteger(0)
        val gemmaUnloads = AtomicInteger(0)
        val asrUnloads = AtomicInteger(0)

        val scheduler = LocalInferenceScheduler(
            unloadGemma = {
                assertEquals("Must never unload Gemma while another lease is executing", 0, activeHolders.get())
                delay(1L)
                gemmaUnloads.incrementAndGet()
            },
            unloadAsr = {
                assertEquals("Must never unload ASR while another lease is executing", 0, activeHolders.get())
                delay(1L)
                asrUnloads.incrementAndGet()
            },
        )

        val random = kotlin.random.Random(42)
        val slots = listOf(LocalModelSlot.GEMMA, LocalModelSlot.ASR, LocalModelSlot.TTS)
        withTimeout(15_000L) {
            val jobs = (0 until 80).map { i ->
                val slot = slots.random(random)
                val prio = LocalWorkPriority.entries.random(random)
                launch {
                    val lease = scheduler.acquire(slot, prio, liveSession = slot == LocalModelSlot.ASR && i % 2 == 0)
                    try {
                        val cur = activeHolders.incrementAndGet()
                        if (slot == LocalModelSlot.GEMMA) {
                            gemmaActive.incrementAndGet()
                            assertEquals(1, cur)
                        }
                        assertEquals(if (slot == LocalModelSlot.GEMMA) 1 else 0, gemmaActive.get())
                        assertTrue(slot in scheduler.currentResidentSlots())
                        delay(2L)
                    } finally {
                        if (slot == LocalModelSlot.GEMMA) gemmaActive.decrementAndGet()
                        activeHolders.decrementAndGet()
                        lease.release()
                    }
                }
            }

            // Cancel every 3rd job while others are releasing & handing off leases.
            delay(5L)
            for (i in jobs.indices step 3) {
                jobs[i].cancel()
            }
            for (job in jobs) {
                job.join()
            }

            // Verify scheduler is completely unstuck after heavy concurrent cancellation.
            val finalAcquired = CompletableDeferred<Unit>()
            scheduler.withSlot(LocalModelSlot.ASR, LocalWorkPriority.INTERACTIVE) {
                assertEquals(LocalModelSlot.ASR, scheduler.currentResidentSlot())
                finalAcquired.complete(Unit)
            }
            finalAcquired.await()
            assertEquals(0, scheduler.queuedAhead(interactive))
        }
    }

    @Test
    fun cancellingWaiterAtExactHandoffReleasesLeaseToNextWaiterWithoutDeadlock() = runBlocking(Dispatchers.Default) {
        val scheduler = LocalInferenceScheduler(
            unloadGemma = {},
            unloadAsr = {},
        )

        repeat(40) {
            withTimeout(5_000L) {
                val firstLease = scheduler.acquire(LocalModelSlot.GEMMA, LocalWorkPriority.INTERACTIVE)
                val w1Queued = CompletableDeferred<Unit>()
                val w2Queued = CompletableDeferred<Unit>()

                val w1 = launch {
                    w1Queued.complete(Unit)
                    val l = scheduler.acquire(LocalModelSlot.ASR, LocalWorkPriority.INTERACTIVE)
                    try {
                        delay(1L)
                    } finally {
                        l.release()
                    }
                }
                w1Queued.await()
                delay(1L)

                val w2Done = CompletableDeferred<Unit>()
                val w2 = launch {
                    w2Queued.complete(Unit)
                    scheduler.withSlot(LocalModelSlot.GEMMA, LocalWorkPriority.INTERACTIVE) {
                        w2Done.complete(Unit)
                    }
                }
                w2Queued.await()
                delay(1L)

                // Race releasing firstLease right alongside cancelling w1 so w1 may be popped & completed as it cancels!
                val releaser = async { firstLease.release() }
                val canceller = async { w1.cancelAndJoin() }
                releaser.await()
                canceller.await()

                // w2 MUST always wake and complete without deadlocking.
                w2Done.await()
                w2.join()
            }
        }
    }

    @Test
    fun unloadAllNowSkipsWhileActiveLeaseHeldAndUnloadsWhenIdle() = runBlocking {
        val gemmaUnloads = AtomicInteger(0)
        val asrUnloads = AtomicInteger(0)
        val scheduler = LocalInferenceScheduler(
            unloadGemma = { gemmaUnloads.incrementAndGet() },
            unloadAsr = { asrUnloads.incrementAndGet() },
        )

        val lease = scheduler.acquire(LocalModelSlot.ASR, LocalWorkPriority.INTERACTIVE)
        scheduler.unloadAllNow()
        assertEquals("Active ASR lease must not be unloaded on trimMemory", 0, asrUnloads.get())
        assertEquals(LocalModelSlot.ASR, scheduler.currentResidentSlot())

        lease.release()
        scheduler.unloadAllNow()
        assertEquals(1, gemmaUnloads.get())
        assertEquals(1, asrUnloads.get())
        assertEquals(LocalModelSlot.EMPTY, scheduler.currentResidentSlot())
    }

    @Test
    fun failedMemoryAdmissionReleasesSlotAndWakesNextWaiter() = runBlocking {
        var allowAsr = false
        val scheduler = LocalInferenceScheduler(
            unloadGemma = {},
            unloadAsr = {},
            canAdmit = { slot -> slot != LocalModelSlot.ASR || allowAsr },
        )

        var threwOom = false
        try {
            scheduler.acquire(LocalModelSlot.ASR, LocalWorkPriority.INTERACTIVE)
        } catch (_: LocalInferenceScheduler.InsufficientMemoryException) {
            threwOom = true
        }
        assertTrue(threwOom)
        assertFalse(scheduler.queuedAhead(LocalWorkPriority.INTERACTIVE) > 0)

        // Subsequent GEMMA request succeeds cleanly without hanging.
        withTimeout(2_000L) {
            scheduler.withSlot(LocalModelSlot.GEMMA, LocalWorkPriority.INTERACTIVE) {
                assertEquals(LocalModelSlot.GEMMA, scheduler.currentResidentSlot())
            }
        }
        allowAsr = true
        withTimeout(2_000L) {
            scheduler.withSlot(LocalModelSlot.ASR, LocalWorkPriority.INTERACTIVE) {
                assertEquals(LocalModelSlot.ASR, scheduler.currentResidentSlot())
            }
        }
    }

    @Test
    fun residentSlotSkipsMemoryHeadroomCheck() = runBlocking {
        var allowAdmit = true
        val admitCalls = AtomicInteger(0)
        val scheduler = LocalInferenceScheduler(
            unloadGemma = {},
            unloadAsr = {},
            canAdmit = {
                admitCalls.incrementAndGet()
                allowAdmit
            },
        )

        scheduler.acquire(LocalModelSlot.ASR, interactive).release()
        allowAdmit = false
        scheduler.acquire(LocalModelSlot.ASR, interactive).release()
        assertEquals(1, admitCalls.get())

        suspend fun expectRejected(slot: LocalModelSlot) {
            try {
                scheduler.acquire(slot, interactive).release()
                error("Unexpected admission of $slot")
            } catch (_: LocalInferenceScheduler.InsufficientMemoryException) {
                assertEquals(0, scheduler.queuedAhead(interactive))
            }
        }
        expectRejected(LocalModelSlot.TTS)
        scheduler.markUnloaded(LocalModelSlot.ASR)
        expectRejected(LocalModelSlot.ASR)
        assertEquals(3, admitCalls.get())

        // Gemma is incompatible even with itself, so a second lease requires fresh admission.
        allowAdmit = true
        scheduler.acquire(LocalModelSlot.GEMMA, interactive).release()
        allowAdmit = false
        expectRejected(LocalModelSlot.GEMMA)
        assertEquals(5, admitCalls.get())
    }

    @Test
    fun interactiveAsrYieldsBetweenWindowsWhenInteractiveGemmaQueues() = runBlocking(Dispatchers.Default) {
        val asrUnloads = AtomicInteger(0)
        val gemmaUnloads = AtomicInteger(0)
        val scheduler = LocalInferenceScheduler(
            unloadGemma = { gemmaUnloads.incrementAndGet() },
            unloadAsr = { asrUnloads.incrementAndGet() },
        )

        withTimeout(5_000L) {
            var asrLease = scheduler.acquire(LocalModelSlot.ASR, LocalWorkPriority.INTERACTIVE)
            assertFalse(scheduler.hasWaiting(LocalWorkPriority.INTERACTIVE))

            // A BACKGROUND waiter alone must NOT cause INTERACTIVE ASR to thrash-yield.
            val bgQueued = CompletableDeferred<Unit>()
            val bgJob = launch {
                bgQueued.complete(Unit)
                scheduler.withSlot(LocalModelSlot.GEMMA, LocalWorkPriority.BACKGROUND) {}
            }
            bgQueued.await()
            delay(15L)
            assertTrue(scheduler.hasWaiting(LocalWorkPriority.BACKGROUND))
            assertFalse(scheduler.hasWaiting(LocalWorkPriority.INTERACTIVE))
            bgJob.cancelAndJoin()

            // Now Scroll queues an INTERACTIVE Gemma request while manual ASR is running.
            val gemmaRan = CompletableDeferred<Unit>()
            val gemmaJob = launch {
                scheduler.withSlot(LocalModelSlot.GEMMA, LocalWorkPriority.INTERACTIVE) {
                    assertEquals(LocalModelSlot.GEMMA, scheduler.currentResidentSlot())
                    gemmaRan.complete(Unit)
                    delay(10L)
                }
            }
            // Wait until Gemma is queued.
            while (!scheduler.hasWaiting(LocalWorkPriority.INTERACTIVE)) {
                delay(5L)
            }

            // Between windows, ASR yields and re-acquires: Gemma runs first, then ASR resumes cleanly.
            asrLease = TranscriptionEngine.yieldAndReacquireIfWaiting(
                scheduler = scheduler,
                currentLease = asrLease,
                workPriority = LocalWorkPriority.INTERACTIVE,
            )
            assertTrue("Scroll Gemma must have run during ASR window yield", gemmaRan.isCompleted)
            assertEquals(LocalModelSlot.ASR, scheduler.currentResidentSlot())
            assertEquals(1, asrUnloads.get())
            assertEquals(1, gemmaUnloads.get())

            asrLease.release()
            gemmaJob.join()
        }
    }

    @Test
    fun thermalPauseReleasesAsrLeaseBeforeDelaySoGemmaRunsDuringCooldown() = runBlocking(Dispatchers.Default) {
        val fakeClock = AtomicLong(1_000L)
        val governor = ThermalGovernor(
            clockMs = { fakeClock.get() },
            resumeBelowSevereMs = 1_000L,
            restoreNormalMs = 2_000L,
        )
        val scheduler = LocalInferenceScheduler(
            unloadGemma = {},
            unloadAsr = {},
        )

        withTimeout(5_000L) {
            var activeLease: LocalInferenceScheduler.Lease? =
                scheduler.acquire(LocalModelSlot.ASR, LocalWorkPriority.INTERACTIVE)

            // Spike thermal to SEVERE -> PAUSED.
            governor.onRawStatus(ThermalGovernor.RAW_SEVERE)
            assertEquals(TranscriptionThermalState.PAUSED, governor.evaluate())

            val handle = ActiveTranscriptionHandle()
            val leaseReleased = CompletableDeferred<Unit>()

            val thermalWaitJob = async {
                TranscriptionEngine.awaitSafeThermalState(
                    thermalGovernor = governor,
                    priority = TranscriptionPriority.INTERACTIVE,
                    handle = handle,
                    getLease = { activeLease },
                    releaseLease = {
                        activeLease?.let {
                            activeLease = null
                            it.release()
                            leaseReleased.complete(Unit)
                        }
                    },
                    lastThermal = TranscriptionThermalState.NORMAL,
                    onThermalChanged = {},
                    onAbort = { _, _ -> },
                    pollDelayMs = 20L,
                )
            }

            // Lease MUST be released promptly before thermal cooldown finishes!
            leaseReleased.await()

            // Scroll Gemma can acquire the slot immediately during ASR's thermal cooldown!
            val gemmaRan = CompletableDeferred<Unit>()
            scheduler.withSlot(LocalModelSlot.GEMMA, LocalWorkPriority.INTERACTIVE) {
                assertEquals(LocalModelSlot.GEMMA, scheduler.currentResidentSlot())
                gemmaRan.complete(Unit)
            }
            assertTrue(gemmaRan.isCompleted)

            // Cool down past resumeBelowSevereMs -> awaitSafeThermalState returns true and ASR re-acquires.
            governor.onRawStatus(ThermalGovernor.RAW_LIGHT)
            fakeClock.addAndGet(1_500L)

            assertTrue(thermalWaitJob.await())
            val reacquired = TranscriptionEngine.yieldAndReacquireIfWaiting(
                scheduler = scheduler,
                currentLease = activeLease,
                workPriority = LocalWorkPriority.INTERACTIVE,
            )
            assertEquals(LocalModelSlot.ASR, scheduler.currentResidentSlot())
            reacquired.release()
        }
    }
}
