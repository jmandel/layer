package dev.mandel.layer.helm

import android.app.Application
import android.content.Context
import kotlinx.coroutines.async

class HelmApp : Application() {
    internal val capturesReady by lazy { jobs.scope.async { Captures.sweep(this@HelmApp) } }

    override fun onCreate() {
        super.onCreate()
        if (getProcessName() == packageName) {
            capturesReady
            jobs.repair()
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // UI_HIDDEN and all background levels are above RUNNING_LOW.
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) DisplayPictures.clear()
    }

    internal val jobs by lazy { JobAlarms(this) }
    val agent by lazy { Agent(this) }
}

val Context.agent: Agent
    get() = (applicationContext as HelmApp).agent

internal val Context.jobs: JobAlarms
    get() = (applicationContext as HelmApp).jobs
