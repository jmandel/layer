package dev.mandel.layer

import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class ZeroBasisSchedulingTest {

    @Test
    fun layerSchedulePeriodicUses24hChargingUnmeteredUpdate() {
        var capturedName: String? = null
        var capturedPolicy: ExistingPeriodicWorkPolicy? = null
        var capturedReq: PeriodicWorkRequest? = null

        Layer.schedulePeriodic { name, policy, req ->
            capturedName = name
            capturedPolicy = policy
            capturedReq = req
        }

        assertEquals("sweep", capturedName)
        assertEquals(ExistingPeriodicWorkPolicy.UPDATE, capturedPolicy)
        val spec = capturedReq!!.workSpec
        assertEquals(SyncWorker::class.java.name, spec.workerClassName)
        assertEquals(TimeUnit.HOURS.toMillis(24), spec.intervalDuration)
        assertEquals(NetworkType.UNMETERED, spec.constraints.requiredNetworkType)
        assertTrue(spec.constraints.requiresCharging())
        assertTrue(spec.constraints.requiresBatteryNotLow())
    }

    @Test
    fun nightlyScheduleCancelsLegacyExactAlarmAndUsesChargingWorkManager() {
        val events = mutableListOf<String>()
        var capturedName: String? = null
        var capturedPolicy: ExistingPeriodicWorkPolicy? = null
        var capturedReq: PeriodicWorkRequest? = null

        Nightly.schedule(
            cancelLegacyAlarm = { events += "cancel_legacy_alarm" },
            enqueuePeriodic = { name, policy, req ->
                events += "enqueue_periodic"
                capturedName = name
                capturedPolicy = policy
                capturedReq = req
            },
        )

        assertEquals(listOf("cancel_legacy_alarm", "enqueue_periodic"), events)
        assertEquals("nightly_bt_sync", capturedName)
        assertEquals(ExistingPeriodicWorkPolicy.UPDATE, capturedPolicy)
        val spec = capturedReq!!.workSpec
        assertNotNull(spec)
        assertEquals(NightlyBtWorker::class.java.name, spec.workerClassName)
        assertEquals(TimeUnit.HOURS.toMillis(24), spec.intervalDuration)
        assertTrue(spec.constraints.requiresCharging())
        assertTrue(spec.constraints.requiresBatteryNotLow())
    }
}
