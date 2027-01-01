package com.jmandel.nightstand;

import android.service.dreams.DreamService;
import android.util.Log;
import java.util.Set;

/** Hand off to an ordinary window before another display group can interrupt the dream. */
public class NightDream extends DreamService {
    private static final String TAG = Podcasts.TAG;

    /**
     * Turns down SystemUI's dream overlay. Android binds every screensaver to
     * it, through the screensaver's own context; it draws complications and
     * watches touches for swipe-up-to-unlock, pull-down shade and edge swipes.
     * A sleepy tap low on the screen that rolls a millimetre upward counts as
     * a swipe up and wakes the phone to the lit lock screen. Refusing the bind
     * leaves the dream without the overlay, as before Android 12: touches all
     * come here. Nightstand handles an inward Back swipe from either side edge.
     */
    @Override
    public boolean bindService(android.content.Intent service, int flags,
            java.util.concurrent.Executor executor, android.content.ServiceConnection conn) {
        android.content.ComponentName c = service.getComponent();
        // SystemUI registers it at runtime (com.android.systemui/.dreams.DreamOverlayService on Pixel).
        if (c != null && c.getPackageName().equals("com.android.systemui")) {
            Log.i(TAG, "not binding dream overlay " + c.flattenToShortString());
            refused.add(conn);
            return false;
        }
        return super.bindService(service, flags, executor, conn);
    }

    /** Connections turned away above; their owner still unbinds them, which would throw. */
    private final Set<android.content.ServiceConnection> refused =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    @Override
    public void unbindService(android.content.ServiceConnection conn) {
        if (refused.remove(conn)) return;
        super.unbindService(conn);
    }

    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();
        setInteractive(true);
        setFullscreen(true);
        setScreenBright(false);
        holdBacklight(getWindow(), new Settings(this));
        getWindow().setBackgroundDrawableResource(android.R.color.black);
    }

    @Override
    public void onDreamingStarted() {
        super.onDreamingStarted();
        startActivity(BedsideActivity.fromDream(this));
        finish();
    }

    @Override
    public void onWakeUp() {
        finish();
    }

    /**
     * At the lowest backlight the screen looks the same in a dark room and a
     * lit one (auto-brightness otherwise varies it), which also makes the
     * settings preview faithful.
     */
    static void holdBacklight(android.view.Window w, Settings s) {
        android.view.WindowManager.LayoutParams lp = w.getAttributes();
        lp.screenBrightness = s.lowestBacklight() ? 0f
                : android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        w.setAttributes(lp);
    }

}
