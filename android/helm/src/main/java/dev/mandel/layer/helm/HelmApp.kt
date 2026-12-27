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

    internal val jobs by lazy { JobAlarms(this) }
    val agent by lazy { Agent(this) }
}

val Context.agent: Agent
    get() = (applicationContext as HelmApp).agent

internal val Context.jobs: JobAlarms
    get() = (applicationContext as HelmApp).jobs
