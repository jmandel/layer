package dev.mandel.antennapod.layer

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.MotionEvent
import android.view.Window
import androidx.lifecycle.LifecycleOwner
import dev.mandel.layer.client.LayerSession
import java.util.WeakHashMap

/**
 * Attaches a [LayerSession] to every AntennaPod activity, so the layer syncs
 * every 15 s while any AntennaPod screen is on and touches keep it going.
 * Done from here rather than in each activity to keep upstream files untouched.
 * The session watches no collections itself: [LayerSync] observes them app-wide.
 */
internal object Screens : Application.ActivityLifecycleCallbacks {
    private val sessions = WeakHashMap<Activity, LayerSession>()

    override fun onActivityCreated(activity: Activity, state: Bundle?) {
        val owner = activity as? LifecycleOwner ?: return
        val session = LayerSession(activity, emptyList()) {}
        owner.lifecycle.addObserver(session)
        sessions[activity] = session
    }

    override fun onActivityResumed(activity: Activity) {
        val session = sessions[activity] ?: return
        val window = activity.window ?: return
        val cb = window.callback ?: return
        if (cb !is TouchRenew) window.callback = TouchRenew(cb, session)
    }

    override fun onActivityDestroyed(activity: Activity) {
        sessions.remove(activity)
    }

    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}

    private class TouchRenew(private val inner: Window.Callback, private val session: LayerSession) :
        Window.Callback by inner {
        override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
            session.active()
            return inner.dispatchTouchEvent(event)
        }
    }
}
