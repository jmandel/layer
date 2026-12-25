package dev.mandel.layer.helm

import android.app.Application
import android.content.Context

class HelmApp : Application() {
    internal val jobs by lazy { JobAlarms(this) }
    val agent by lazy { Agent(this) }
}

val Context.agent: Agent get() = (applicationContext as HelmApp).agent

internal val Context.jobs: JobAlarms get() = (applicationContext as HelmApp).jobs
