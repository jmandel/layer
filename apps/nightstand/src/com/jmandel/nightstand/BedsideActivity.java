package com.jmandel.nightstand;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.os.BatteryManager;
import android.os.Bundle;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

/** The overnight clock stays visible even when another display takes focus. */
public class BedsideActivity extends Activity {
    static final String EXTRA_FROM_DREAM = "from_dream";

    static Intent fromDream(Context context) {
        return new Intent(context, BedsideActivity.class)
                .putExtra(EXTRA_FROM_DREAM, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
    }

    static boolean exitOnUnplug(Intent launch) {
        return launch.getBooleanExtra(EXTRA_FROM_DREAM, false);
    }

    private Settings settings;
    private NightView view;
    private NightSession session;
    private final OnBackInvokedCallback back = () -> {
        if (session != null) session.back();
    };
    private final BroadcastReceiver unplug = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (exitOnUnplug(getIntent())) finish();
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setShowWhenLocked(true);
        setTurnScreenOn(false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        settings = new Settings(this);
        NightDream.holdBacklight(getWindow(), settings);
        view = new NightView(this);
        setContentView(view);
        hideBars();
        registerReceiver(unplug, new IntentFilter(Intent.ACTION_POWER_DISCONNECTED), RECEIVER_NOT_EXPORTED);
        checkPower();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        checkPower();
    }

    private void checkPower() {
        if (!exitOnUnplug(getIntent())) return;
        // A full battery or a charging limit can stop charging while still plugged in.
        Intent battery = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery != null && battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) == 0) finish();
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        NightDream.holdBacklight(getWindow(), settings);
        hideBars();
    }

    private void hideBars() {
        WindowInsetsController bars = getWindow().getInsetsController();
        if (bars == null) return;
        bars.hide(WindowInsets.Type.systemBars());
        bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    }

    @Override protected void onStart() {
        super.onStart();
        if (isFinishing() || session != null) return;
        session = new NightSession(this, view, getWindow(), this::finish);
        session.start();
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
    }

    @Override protected void onStop() {
        if (session != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
            session.close();
            session = null;
        }
        super.onStop();
    }

    @Override protected void onDestroy() {
        unregisterReceiver(unplug);
        super.onDestroy();
    }

    @Override public void finish() {
        super.finish();
        overridePendingTransition(0, 0);
    }
}
