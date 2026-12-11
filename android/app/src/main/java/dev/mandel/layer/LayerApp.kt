package dev.mandel.layer

import android.app.Application

class LayerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Layer.init(this)
        if (Layer.hasDevice && Layer.joined) {
            Layer.schedulePeriodic()
            Nightly.schedule(this)
        }
    }
}
