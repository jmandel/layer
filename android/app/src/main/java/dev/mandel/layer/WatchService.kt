package dev.mandel.layer

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder

/**
 * Apps on screen bind here (LayerSession, with BIND_INCLUDE_CAPABILITIES) for
 * as long as they're visible. Android 17 cuts network access for background
 * processes, and a content-provider call doesn't lend the caller's; a binding
 * with BIND_INCLUDE_CAPABILITIES does, so the layer process can sync with
 * woodear while the app is on screen. The service itself does nothing.
 */
class WatchService : Service() {
    private val binder = Binder()
    override fun onBind(intent: Intent?): IBinder = binder
}
