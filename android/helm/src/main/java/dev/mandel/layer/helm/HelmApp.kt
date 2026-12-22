package dev.mandel.layer.helm

import android.app.Application
import android.content.Context

class HelmApp : Application() {
    val agent by lazy { Agent(this) }
}

val Context.agent: Agent get() = (applicationContext as HelmApp).agent
