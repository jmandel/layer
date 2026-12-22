package dev.mandel.layer.pods.refresh

import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import dev.mandel.layer.pods.widget.PodsShortcuts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class RefreshScheduleZeroBasisTest {

    @Test
    fun applyWakeScheduleCancelsLegacyExactAlarmAndUsesDozeFriendlyWorkManager() {
        val now = 1_700_000_000_000L
        val inputs = listOf(
            RefreshPlanner.FeedScheduleInput(
                feedId = "up-first",
                archived = false,
                lastRefreshAt = now - 3_600_000L,
                newestReleaseAt = now - 86_400_000L,
                nextCheckAt = now + 2 * 3_600_000L,
                consecutiveMisses = 0,
                medianGapHours = 24.0,
                pubHist = DoubleArray(168),
                pinnedExactWake = true,
                autoRefresh = true,
            ),
        )

        val events = mutableListOf<String>()
        var nextName: String? = null
        var nextPolicy: ExistingWorkPolicy? = null
        var nextReq: OneTimeWorkRequest? = null
        var cancelledNextName: String? = null
        var sweepName: String? = null
        var sweepPolicy: ExistingPeriodicWorkPolicy? = null
        var sweepReq: PeriodicWorkRequest? = null

        RefreshEngine.applyWakeSchedule(
            inputs = inputs,
            now = now,
            cancelLegacyExactAlarm = { events += "cancel_legacy_exact_alarm" },
            enqueueNextWake = { name, policy, req ->
                events += "enqueue_next_wake"
                nextName = name
                nextPolicy = policy
                nextReq = req
            },
            cancelNextWake = { name ->
                events += "cancel_next_wake"
                cancelledNextName = name
            },
            enqueueDailySweep = { name, policy, req ->
                events += "enqueue_daily_sweep"
                sweepName = name
                sweepPolicy = policy
                sweepReq = req
            },
        )

        assertEquals(
            listOf("cancel_legacy_exact_alarm", "enqueue_next_wake", "enqueue_daily_sweep"),
            events,
        )
        assertNull(cancelledNextName)

        assertEquals(RefreshEngine.WORK_NEXT_WAKE, nextName)
        assertEquals(ExistingWorkPolicy.REPLACE, nextPolicy)
        val nextSpec = nextReq!!.workSpec
        assertEquals(RefreshWorker::class.java.name, nextSpec.workerClassName)
        assertEquals(2 * 3_600_000L, nextSpec.initialDelay)
        assertEquals(NetworkType.CONNECTED, nextSpec.constraints.requiredNetworkType)
        assertTrue(nextSpec.constraints.requiresBatteryNotLow())
        assertEquals(RefreshWorker.MODE_DUE, nextSpec.input.getString(RefreshWorker.KEY_MODE))

        assertEquals(RefreshEngine.WORK_DAILY_SWEEP, sweepName)
        assertEquals(ExistingPeriodicWorkPolicy.UPDATE, sweepPolicy)
        val sweepSpec = sweepReq!!.workSpec
        assertEquals(RefreshWorker::class.java.name, sweepSpec.workerClassName)
        assertEquals(TimeUnit.HOURS.toMillis(24), sweepSpec.intervalDuration)
        assertTrue(sweepSpec.constraints.requiresCharging())
        assertEquals(NetworkType.UNMETERED, sweepSpec.constraints.requiredNetworkType)
        assertTrue(sweepSpec.constraints.requiresBatteryNotLow())
        assertEquals(RefreshWorker.MODE_ALL, sweepSpec.input.getString(RefreshWorker.KEY_MODE))
    }

    @Test
    fun applyWakeScheduleCancelsNextWakeWhenNoActiveFeeds() {
        var cancelledLegacy = false
        var cancelledNextName: String? = null
        var enqueuedNext = false
        var enqueuedSweep = false

        RefreshEngine.applyWakeSchedule(
            inputs = emptyList(),
            now = 1_700_000_000_000L,
            cancelLegacyExactAlarm = { cancelledLegacy = true },
            enqueueNextWake = { _, _, _ -> enqueuedNext = true },
            cancelNextWake = { name -> cancelledNextName = name },
            enqueueDailySweep = { _, _, _ -> enqueuedSweep = true },
        )

        assertTrue(cancelledLegacy)
        assertEquals(RefreshEngine.WORK_NEXT_WAKE, cancelledNextName)
        assertTrue(!enqueuedNext)
        assertTrue(enqueuedSweep)
    }

    @Test
    fun podsShortcutsCancelsLegacyPeriodicWork() {
        val cancelled = mutableListOf<String>()
        PodsShortcuts.cancelLegacyPeriodicWork { name -> cancelled += name }
        assertEquals(listOf("pods-shortcuts"), cancelled)
    }

    @Test
    fun applyWakeScheduleWhileWorkerActiveUsesAppendOrReplaceAndNeverCancelsActiveWorker() {
        val now = 1_700_000_000_000L
        val inputs = listOf(
            RefreshPlanner.FeedScheduleInput(
                feedId = "up-first",
                archived = false,
                lastRefreshAt = now,
                newestReleaseAt = now - 86_400_000L,
                nextCheckAt = now + 3_600_000L,
                consecutiveMisses = 0,
                medianGapHours = 24.0,
                pubHist = DoubleArray(168),
                pinnedExactWake = false,
                autoRefresh = true,
            ),
        )

        var nextPolicy: ExistingWorkPolicy? = null
        var cancelledWhileActive = false
        RefreshEngine.applyWakeSchedule(
            inputs = inputs,
            now = now,
            cancelLegacyExactAlarm = {},
            enqueueNextWake = { _, policy, _ -> nextPolicy = policy },
            cancelNextWake = { cancelledWhileActive = true },
            enqueueDailySweep = { _, _, _ -> },
            workerActive = true,
        )
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, nextPolicy)
        assertTrue(!cancelledWhileActive)

        // Empty feeds while worker is active must NOT cancel the currently running worker!
        RefreshEngine.applyWakeSchedule(
            inputs = emptyList(),
            now = now,
            cancelLegacyExactAlarm = {},
            enqueueNextWake = { _, _, _ -> },
            cancelNextWake = { cancelledWhileActive = true },
            enqueueDailySweep = { _, _, _ -> },
            workerActive = true,
        )
        assertTrue("Active RefreshWorker must not be cancelled via cancelUniqueWork", !cancelledWhileActive)
    }
}
