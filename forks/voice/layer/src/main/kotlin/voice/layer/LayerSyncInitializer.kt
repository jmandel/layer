package voice.layer

import android.app.Activity
import android.app.Application
import android.database.ContentObserver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.Window
import androidx.lifecycle.LifecycleOwner
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.LayerSession
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import voice.core.initializer.AppInitializer

/**
 * Wires [LayerSync] into Voice at app start:
 * - a [LayerSession] on every activity, so the layer app syncs every 15 s while Voice is on screen
 *   (touches renew it), as in every layer app;
 * - a process-wide observer of Voice's collections, so changes from the other phone also reach a
 *   Voice that plays in the background (the session's own observer only runs while on screen);
 * - a pass when Voice comes to the foreground.
 */
@ContributesIntoSet(AppScope::class)
@Inject
public class LayerSyncInitializer(private val sync: LayerSync) : AppInitializer {

  override fun onAppStart(application: Application) {
    sync.start()
    val observer =
      object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = sync.requestSync()
      }
    for (coll in listOf(POSITIONS, BOOKMARKS)) {
      try {
        application.contentResolver.registerContentObserver(LayerClient.uri(coll), false, observer)
      } catch (_: SecurityException) {
        // platform: without the layer app (or its permission) there is nothing to observe.
      }
    }
    application.registerActivityLifecycleCallbacks(
      object : Application.ActivityLifecycleCallbacks {
        private var started = 0

        override fun onActivityCreated(
          activity: Activity,
          savedInstanceState: Bundle?,
        ) {
          if (activity !is LifecycleOwner) return
          // The process-wide observer above already reacts to changes.
          val session = LayerSession(activity, listOf(POSITIONS, BOOKMARKS)) {}
          activity.lifecycle.addObserver(session)
          val window = activity.window
          window.callback = TouchCallback(window.callback) { session.active() }
        }

        override fun onActivityStarted(activity: Activity) {
          if (started++ == 0) sync.requestSync()
        }

        override fun onActivityStopped(activity: Activity) {
          started--
        }

        override fun onActivityResumed(activity: Activity) {}

        override fun onActivityPaused(activity: Activity) {}

        override fun onActivitySaveInstanceState(
          activity: Activity,
          outState: Bundle,
        ) {}

        override fun onActivityDestroyed(activity: Activity) {}
      },
    )
  }
}

/** Passes every window event on, and tells [onTouch] about touches (LayerSession.active). */
private class TouchCallback(
  private val inner: Window.Callback,
  private val onTouch: () -> Unit,
) : Window.Callback by inner {
  override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
    onTouch()
    return inner.dispatchTouchEvent(event)
  }
}
