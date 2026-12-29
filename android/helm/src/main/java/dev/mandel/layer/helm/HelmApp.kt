package dev.mandel.layer.helm

import dev.mandel.layer.helm.web.Browser
import android.app.Application
import android.content.Context
import android.content.ComponentCallbacks2.*
import kotlinx.coroutines.async

@Suppress("DEPRECATION")
internal fun shouldTrimBrowser(level: Int) = level in listOf(
    TRIM_MEMORY_RUNNING_LOW, TRIM_MEMORY_RUNNING_CRITICAL, TRIM_MEMORY_BACKGROUND, TRIM_MEMORY_COMPLETE
)

class HelmApp : Application() {
    internal val browser by lazy { Browser.get(this) }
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
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            DisplayPictures.clear()
        }
        if (shouldTrimBrowser(level)) browser.onTrimMemory()
    }

    internal val jobs by lazy { JobAlarms(this) }
    val agent by lazy { Agent(this) }
}

internal val Context.browser: Browser
    get() = (applicationContext as HelmApp).browser

val Context.agent: Agent
    get() = (applicationContext as HelmApp).agent

internal val Context.jobs: JobAlarms
    get() = (applicationContext as HelmApp).jobs
