package com.jmandel.nightstand;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * Full-screen visual preview or an interactive Nightstand session while unplugged. This is the only
 * place that turns simulation on, so the screensaver itself never pretends to have headphones.
 */
public class PreviewActivity extends Activity {
    static final String INTERACTIVE = "interactive";
    private static final String SIMULATING = "simulating";
    private NightView view;
    private NightSession session;
    private boolean simulating;
    private TextView simulate, connect;
    private final OnBackInvokedCallback back = () -> session.back();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Settings settings = new Settings(this);
        view = new NightView(this);
        FrameLayout screen = new FrameLayout(this);
        screen.addView(view, new FrameLayout.LayoutParams(-1, -1));
        if (getIntent().getBooleanExtra(INTERACTIVE, false)) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            simulating = state == null ? settings.simulate() : state.getBoolean(SIMULATING);
            addSimulationButtons(screen, settings);
        } else {
            view.setStatus("playing · Episode 771: Naan");
            view.setOnClickListener(v -> finish());
            view.setHapticFeedbackEnabled(false);
            view.setOnLongClickListener(v -> true);
        }
        setContentView(screen);
        // Same backlight as the screensaver itself.
        NightDream.holdBacklight(getWindow(), settings);
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    /** Two dim words in the top right corner, clear of the edge where a Back swipe starts. */
    private void addSimulationButtons(FrameLayout screen, Settings settings) {
        LinearLayout corner = new LinearLayout(this);
        connect = button(corner, settings, () -> session.simulateConnect());
        connect.setText("Simulate BT connect");
        simulate = button(corner, settings, () -> {
            simulating = !simulating;
            showSimulation();
        });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        lp.setMargins(0, dp(24), dp(24), 0);
        screen.addView(corner, lp);
    }

    private TextView button(LinearLayout parent, Settings settings, Runnable onClick) {
        TextView t = new TextView(this);
        int c = settings.clockColor();
        t.setTextColor(Color.rgb(Color.red(c) * 2 / 3, Color.green(c) * 2 / 3, Color.blue(c) * 2 / 3));
        t.setTextSize(12);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(48));
        t.setPadding(dp(12), 0, dp(12), 0);
        t.setHapticFeedbackEnabled(false);
        t.setSoundEffectsEnabled(false);
        t.setOnClickListener(v -> { if (session != null) onClick.run(); });
        parent.addView(t);
        return t;
    }

    private void showSimulation() {
        session.simulate(simulating);
        simulate.setText(simulating ? "Simulation on" : "Simulation off");
        connect.setVisibility(simulating ? TextView.VISIBLE : TextView.GONE);
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean(SIMULATING, simulating);
    }

    @Override protected void onResume() {
        super.onResume();
        if (getIntent().getBooleanExtra(INTERACTIVE, false)) {
            session = new NightSession(this, view, getWindow(), this::finish);
            session.start();
            showSimulation();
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
