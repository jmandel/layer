package com.jmandel.nightstand;

import android.app.Activity;
import android.os.Bundle;
import android.view.WindowManager;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

/** Full-screen visual preview or an interactive Nightstand session while unplugged. */
public class PreviewActivity extends Activity {
    static final String INTERACTIVE = "interactive";
    private NightView view;
    private NightSession session;
    private final OnBackInvokedCallback back = () -> session.back();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        view = new NightView(this);
        if (getIntent().getBooleanExtra(INTERACTIVE, false)) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            view.setStatus("playing · Episode 771: Naan");
            view.setOnClickListener(v -> finish());
            view.setHapticFeedbackEnabled(false);
            view.setOnLongClickListener(v -> true);
        }
        setContentView(view);
        // Same backlight as the screensaver itself.
        NightDream.holdBacklight(getWindow(), new Settings(this));
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (getIntent().getBooleanExtra(INTERACTIVE, false)) {
            session = new NightSession(this, view, getWindow(), this::finish);
            session.start();
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
        }
    }

    @Override protected void onPause() {
        if (session != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
            session.close();
            session = null;
        }
        super.onPause();
    }
}
