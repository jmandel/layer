package dev.mandel.layer

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters

/**
 * One sync attempt with woodear. A failure (woodear off, Tailscale down) is not
 * retried: the next change, app open or hourly sweep tries again.
 */
class SyncWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        if (!Layer.hasDevice || !Layer.joined) return Result.success()
        Layer.syncNow()
        return Result.success()
    }
}
