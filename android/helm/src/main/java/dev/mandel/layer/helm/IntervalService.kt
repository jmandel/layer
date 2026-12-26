package dev.mandel.layer.helm

import android.app.job.JobParameters
import android.app.job.JobService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** JobScheduler holds the wake lock. Never try a background foreground-service start here. */
class IntervalService : JobService() {
    private val scope = MainScope()
    private val active = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        active[params.jobId] = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val id = requireNotNull(params.extras.getString("id"))
                    jobs.interval(id, params.extras.getInt("revision"))?.let { jobs.execute(it) }
                }
            } catch (_: CancellationException) {
                // Stopped here or by Android.
            } catch (e: Exception) {
                jobs.failed(e)
            } finally {
                if (active[params.jobId] === coroutineContext[Job]) {
                    active.remove(params.jobId)
                    jobFinished(params, false)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        active.remove(params.jobId)?.cancel(SchedulerPreemptedException(params.stopReason))
        return false
    }

    override fun onDestroy() {
        active.clear()
        scope.cancel()
        super.onDestroy()
    }
}
