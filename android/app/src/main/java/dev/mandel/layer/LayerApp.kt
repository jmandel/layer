package dev.mandel.layer

import android.app.Application
import android.os.Build
import android.util.Log
import kotlin.concurrent.thread

class LayerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Secondary processes (e.g. :inference) must never initialize the Go sync node,
        // device identity, or periodic sync schedulers (§12 process isolation).
        if (getProcessName() != packageName) return
        Layer.init(this)
        dev.mandel.layer.notifications.Broker.of(this).repair()
        // No setup screen: the device key is created on first launch. The card
        // is public; it's written to files/card.txt so it can be added on
        // woodear over adb (`run-as dev.mandel.layer cat files/card.txt`).
        if (!Layer.hasDevice) Layer.createDevice(Build.MODEL)
        // Off the main thread: the first read of the card unlocks the device key.
        thread(name = "card") {
            runCatching { java.io.File(filesDir, "card.txt").writeText(Layer.card()) }
                .onFailure { Log.w("Layer", "writing card", it) }
        }
        Nightly.cancelLegacyAlarm(this)
        if (Layer.joined) {
            Layer.schedulePeriodic()
            Nightly.schedule(this)
        }
        // Watch physical Wi-Fi in Layer's main process so the uid 2000 helper starts silently on trusted Wi-Fi.
        dev.mandel.layer.remote.HelperSupervisor.installWifiWatcher(this)
        if (dev.mandel.layer.remote.HelperBootstrap.isPaired(this) &&
            dev.mandel.layer.remote.HelperSupervisor.isAutoStartEnabled(this)
        ) {
            dev.mandel.layer.remote.HelperSupervisor.scheduleWifiReconcile(this)
            dev.mandel.layer.remote.HelperSupervisor.requestSilentStart(this, reason = "app_create")
        }
    }
}
