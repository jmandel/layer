package com.jmandel.nightstand;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.media.AudioManager;
import android.media.browse.MediaBrowser;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings.Secure;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/** Everything configurable about Nightstand, plus a setup checklist. Built in code, no layouts. */
public class SettingsActivity extends Activity {
    private static final String DREAM =
            new ComponentName("com.jmandel.nightstand", NightDream.class.getName()).flattenToShortString();
    /** Pixel's stock clock screensaver, put back when Nightstand is switched off if nothing else was saved. */
    private static final String PIXEL_CLOCK =
            "com.google.assistant.hubui/com.google.assistant.hubui.dream.EverydayClockDreamService";

    /** Shown for an empty auto-start show. */
    private static final String LAST_PLAYED = "Last played";

    private Settings settings;
    private SettingsStyle style;
    /** The whole page, and the rounded group of rows being filled. */
    private LinearLayout root, group, checklist;
    private final List<View> swatches = new ArrayList<>();
    private Switch useDream, autoPlay;
    private NightView preview;
    private int pad;
    private boolean wide;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        settings = new Settings(this);
        style = new SettingsStyle(this);
        pad = dp(16);
        wide = getResources().getConfiguration().screenWidthDp >= 600;
        setContentView(frame());

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        action(actions, pill("Start bedside clock", true, () -> startActivity(new Intent(this, BedsideActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION))));
        action(actions, pill("Try simulation", false, () -> startActivity(new Intent(this, PreviewActivity.class)
                .putExtra(PreviewActivity.INTERACTIVE, true))));
        action(actions, pill("Practice handwriting", false,
                () -> startActivity(new Intent(this, LetterTrainingActivity.class))));
        root.addView(actions);
        text("The bedside clock stays on until you exit. Try simulation without a dock or headphones. Captions show what you'd hear.\n\n"
                + "Turn on your headphones and a podcast starts quietly through them. Tap to pause, double-tap to skip "
                + "ahead, triple-tap to go back. Drag up or down for volume.\n\n"
                + "Hold still to open the Shelf, then flick right for the next episode and your shows, and tap the one "
                + "you want. Flick left from the start to spell a show's name instead. Hold again to close. "
                + "Swipe inward from either side edge to go back or exit.\n\n"
                + "Never starts anything out loud, never vibrates.",
                14, style.onSurfaceVariant, root).setPadding(0, pad, 0, 0);

        heading("Behavior");
        useDream = toggle("Nightstand screensaver",
                "When off, the phone goes back to Android's usual clock.",
                false, on -> { if (on != isScreensaver()) setScreensaver(on); });
        autoPlay = toggle("Auto-play",
                "While the screensaver is showing, start the podcast when your headphones connect.",
                settings.autoStart(), on -> settings.set("autoStart", on));
        toggle("Sound cues", "Soft tones in the headphones for pausing, the Shelf, and the volume limits.",
                settings.soundCues(), on -> settings.set("soundCues", on));
        toggle("Simulate headphones in Try Nightstand",
                "Without your headphones, act as if they're connected and show captions. Nothing plays out loud.",
                settings.simulate(), on -> settings.set("simulate", on));

        heading("Headphones");
        headphonePicker();

        heading("Show to start when headphones connect");
        podcastPicker();

        int maxSteps = getSystemService(AudioManager.class).getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        heading("Volume");
        slider("Starting volume", 1, 10, 1, settings.startVolume(),
                v -> v + " of " + maxSteps + " (" + Math.round(100f * v / maxSteps) + "%)",
                v -> settings.set("startVolume", v));
        slider("Never louder than", 5, 50, 5, settings.maxVolumePct(),
                v -> v + "%", v -> settings.set("maxVolumePct", v));

        heading("Episodes & skipping");
        slider("Skip episodes already played this much", 5, 100, 5, settings.maxPlayedPercent(),
                v -> v + "%", v -> settings.set("maxPlayedPercent", v));
        slider("Double-tap skips forward", 10, 120, 5, settings.skipSeconds(),
                v -> v + " s", v -> settings.set("skipSeconds", v));
        slider("Triple-tap skips back", 5, 60, 5, settings.skipBackSeconds(),
                v -> v + " s", v -> settings.set("skipBackSeconds", v));

        clockSection();

        heading("Settings transfer");
        LinearLayout transfer = new LinearLayout(this);
        transfer.setOrientation(LinearLayout.VERTICAL);
        transfer.setPadding(pad, pad, pad, pad);
        text("All of these settings are one block of text. Copy a prompt for an AI chat app, tell it "
                + "what you want, and tap the settings link in its reply to review the changes.",
                14, style.onSurfaceVariant, transfer).setPadding(0, 0, 0, dp(12));
        LinearLayout copies = new LinearLayout(this);
        copies.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        action(copies, pill("Copy prompt for AI", false, () -> copy("Nightstand prompt", PolicyTransfer.prompt(settings),
                "Prompt copied. Paste it into your AI app.")));
        action(copies, pill("Copy settings only", false,
                () -> copy("Nightstand settings", settings.toJson(), "Settings copied.")));
        transfer.addView(copies);
        group.addView(transfer);

        heading("Setup");
        checklist = group;

        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.BLUETOOTH_CONNECT}, 1);
        }
        if (state == null) reviewLink(getIntent());
    }

    /** Header over a scrolling column, drawn edge to edge but kept clear of the bars and any cutout. */
    private View frame() {
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarContrastEnforced(false);
        WindowInsetsController bars = getWindow().getDecorView().getWindowInsetsController();
        if (bars != null) {
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            bars.setSystemBarsAppearance(style.night ? 0 : light, light);
        }

        int gutter = dp(wide ? 24 : 16), maxWidth = dp(600);
        FrameLayout top = new FrameLayout(this);
        top.setPadding(gutter, 0, gutter, 0);
        SettingsStyle.Column header = new SettingsStyle.Column(this, maxWidth);
        header.addView(header());
        top.addView(header, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL));

        root = new SettingsStyle.Column(this, maxWidth);
        ScrollView scroll = new ScrollView(this);
        scroll.setId(R.id.settings_scroll);
        scroll.setClipToPadding(false);
        scroll.addView(root, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL));

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(style.surface);
        page.addView(top, new LinearLayout.LayoutParams(-1, -2));
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        page.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(safe.left, safe.top, safe.right, 0);
            scroll.setPadding(gutter, dp(8), gutter, safe.bottom + dp(24));
            return WindowInsets.CONSUMED;
        });
        return page;
    }

    private View header() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(64));
        row.addView(icon(R.drawable.pl_sleep_moon, style.primary), new LinearLayout.LayoutParams(dp(24), dp(24)));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPadding(dp(12), dp(4), 0, dp(4));
        text("Nightstand", 22, style.onSurface, words).setAccessibilityHeading(true);
        text("A screensaver for sleepless nights", 14, style.onSurfaceVariant, words);
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        return row;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        reviewLink(intent);
    }

    /** Opened from a nightstand.config.joshuamandel.com/nightstand link: review the policy it carries. */
    private void reviewLink(Intent intent) {
        if (intent == null || intent.getData() == null) return;
        JSONObject o = PolicyTransfer.fromLink(intent.getData());
        if (o == null) toast("That link doesn't contain readable Nightstand settings.");
        else review(o);
    }

    // --- Clock -------------------------------------------------------------

    private static final String[][] COLORS = {
            {"Red", "#8B0000"}, {"Orange", "#B34700"}, {"Amber", "#B38F00"},
            {"Green", "#2E8B57"}, {"Blue", "#2F5FBF"}, {"White", "#B0B0B0"},
    };

    private void clockSection() {
        heading("Clock");
        preview = new NightView(this);
        preview.setStatus("playing · Episode 771: Naan");
        // The clock is always pure black, so it sits in its own rounded screen in either theme.
        FrameLayout screen = new FrameLayout(this);
        screen.setBackground(style.rounded(Color.BLACK, 16));
        screen.setClipToOutline(true);
        screen.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout look = new LinearLayout(this);
        look.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, dp(200));
        slp.setMargins(pad, pad, pad, dp(8));
        look.addView(screen, slp);

        LinearLayout colors = new LinearLayout(this);
        // 8 dp here plus 8 dp inside each 48 dp target lines the dots up with the text.
        colors.setPadding(dp(8), 0, dp(8), dp(8));
        swatches.clear();
        for (String[] c : COLORS) {
            View v = new View(this);
            v.setTag(Color.parseColor(c[1]));
            v.setContentDescription(c[0]);
            v.setForeground(style.circleTouch());
            v.setOnClickListener(x -> {
                clockChanged("clockColor", c[1]);
                showChosenColor();
            });
            swatches.add(v);
            colors.addView(v, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }
        showChosenColor();
        look.addView(colors);
        group.addView(look);
        slider("Brightness", 5, 100, 5, settings.clockBrightness(), v -> v + "%",
                v -> clockChanged("clockBrightness", v));
        slider("Thickness", 100, 900, 100, settings.clockWeight(),
                v -> v <= 100 ? "hairline" : v <= 300 ? "light" : v <= 500 ? "regular" : v <= 700 ? "bold" : "heavy",
                v -> clockChanged("clockWeight", v));
        slider("Size", 10, 45, 1, settings.clockSize(), v -> v + "%", v -> clockChanged("clockSize", v));
        toggle("24-hour clock", "Show 19:06 instead of 7:06.", settings.clock24h(),
                on -> clockChanged("clockFormat", on ? "24h" : "12h"));
        toggle("Show episode", "The playing or paused episode, under the clock.", settings.showEpisode(),
                on -> clockChanged("showEpisode", on));
        toggle("Drift", "Move the clock a little each minute so nothing burns in.", settings.drift(),
                on -> clockChanged("drift", on));
        toggle("Lowest backlight", "Keeps the screen at its dimmest, so it looks the same in any room "
                + "and the full-screen preview shows exactly what you'll see.", settings.lowestBacklight(),
                on -> clockChanged("lowestBacklight", on));
        LinearLayout full = new LinearLayout(this);
        full.setOrientation(LinearLayout.VERTICAL);
        full.setPadding(pad, pad, pad, dp(12));
        full.addView(pill("Full-screen preview", false, () -> startActivity(new Intent(this, PreviewActivity.class))),
                new LinearLayout.LayoutParams(-1, -2));
        text("Best judged in the dark: your eyes adapt, so the same clock looks brighter at night.",
                14, style.onSurfaceVariant, full).setPadding(0, dp(8), 0, 0);
        group.addView(full);
    }

    /** Rings the color in use; none if an imported policy chose one that isn't offered here. */
    private void showChosenColor() {
        int current = settings.clockColor();
        for (View v : swatches) {
            int color = (Integer) v.getTag();
            boolean chosen = color == current;
            v.setBackground(style.swatch(color, chosen));
            v.setSelected(chosen);
        }
    }

    private void clockChanged(String key, Object v) {
        settings.set(key, v);
        preview.apply(settings);
    }

    // --- Policy as text ----------------------------------------------------

    private void copy(String label, String text, String done) {
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(label, text));
        toast(done);
    }

    /** Shows what a proposed policy would change, and applies it only on Accept. */
    private void review(JSONObject proposal) {
        List<String> errors = new ArrayList<>();
        JSONObject proposed = settings.parse(proposal, errors);
        AlertDialog.Builder b = new AlertDialog.Builder(this);
        if (proposed == null) {
            b.setTitle("Can't use these settings")
                    .setMessage("• " + String.join("\n• ", errors))
                    .setPositiveButton("OK", null);
        } else {
            List<String> changes = settings.changes(proposed);
            if (changes.isEmpty()) {
                b.setTitle("Proposed settings").setMessage("Same as what you have now.").setPositiveButton("OK", null);
            } else {
                b.setTitle("Apply these changes?")
                        .setMessage("• " + String.join("\n• ", changes))
                        .setPositiveButton("Apply", (d, w) -> {
                            settings.replace(proposed);
                            recreate();  // every control reads the new policy
                        })
                        .setNegativeButton("Discard", null);
            }
        }
        b.show();
    }

    private void toast(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshChecklist();
    }

    /** Auto-play only happens inside the screensaver, so it's greyed out without it. */
    private void refreshSwitches() {
        boolean on = isScreensaver();
        useDream.setChecked(on);
        autoPlay.setEnabled(on);
        ((View) autoPlay.getParent()).setEnabled(on);
        ((View) autoPlay.getParent()).setAlpha(on ? 1f : 0.4f);
    }

    private boolean canWriteSecure() {
        return checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean isScreensaver() {
        String dream = readSecure("screensaver_components");
        return dream != null && dream.contains(DREAM) && "1".equals(readSecure("screensaver_enabled"));
    }

    /**
     * Switches between Nightstand and whatever screensaver was set before it
     * (Pixel's clock if unknown), along with the dark-room clock that Pixel
     * would otherwise swap in over Nightstand. Without permission to change
     * settings directly, opens the system screensaver settings instead.
     */
    private void setScreensaver(boolean on) {
        if (!canWriteSecure()) {
            startActivity(new Intent(android.provider.Settings.ACTION_DREAM_SETTINGS));
            return;
        }
        android.content.ContentResolver cr = getContentResolver();
        if (on) {
            String current = readSecure("screensaver_components");
            if (current != null && !current.isEmpty() && !current.contains(DREAM)) {
                settings.setPreviousScreensaver(current);
            }
            Secure.putString(cr, "screensaver_components", DREAM);
            Secure.putInt(cr, "screensaver_enabled", 1);
            Secure.putInt(cr, "low_light_display_behavior_enabled", 0);
        } else {
            Secure.putString(cr, "screensaver_components", settings.previousScreensaver(PIXEL_CLOCK));
            Secure.putInt(cr, "low_light_display_behavior_enabled", 1);
        }
        refreshChecklist();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        recreate();  // fill the headphone list now that we can see paired devices
    }

    // --- Pickers -----------------------------------------------------------

    private void headphonePicker() {
        List<String> names = new ArrayList<>();
        try {
            for (BluetoothDevice d : getSystemService(BluetoothManager.class).getAdapter().getBondedDevices()) {
                if (d.getName() != null) names.add(d.getName());
            }
        } catch (SecurityException e) {
            // No BLUETOOTH_CONNECT yet; the current choice still shows.
        }
        picker(names, settings.headphones(), v -> settings.set("headphones", v),
                "Only plays when these are the Bluetooth media output.");
    }

    private void podcastPicker() {
        List<String> names = new ArrayList<>();
        Podcasts podcasts = new Podcasts(this);
        String player = podcasts.playerName();
        names.add(LAST_PLAYED);
        LinearLayout row = picker(names, autoStartShow(),
                v -> settings.set("podcast", v.equals(LAST_PLAYED) ? "" : v),
                "Loading your " + player + " subscriptions…");
        Spinner spinner = (Spinner) row.getChildAt(0);
        TextView note = (TextView) row.getChildAt(1);
        podcasts.connect().thenCompose(c -> podcasts.children("subscriptions")).thenAccept(feeds -> {
            List<String> titles = new ArrayList<>();
            for (MediaBrowser.MediaItem f : feeds) titles.add(String.valueOf(f.getDescription().getTitle()));
            titles.sort(String.CASE_INSENSITIVE_ORDER);
            titles.add(0, LAST_PLAYED);
            fill(spinner, titles, autoStartShow());
            note.setText("Plays its newest episode from " + player + " under " + settings.maxPlayedPercent() + "% played. "
                    + "It's also always the first show on the Shelf.");
            podcasts.disconnect();
        }).exceptionally(error -> {
            note.setText("Couldn’t load " + player + " subscriptions.");
            podcasts.disconnect();
            return null;
        });
    }

    private String autoStartShow() { return settings.podcast().isEmpty() ? LAST_PLAYED : settings.podcast(); }

    /** A dropdown with a note under it; returns the row holding exactly those two views. */
    private LinearLayout picker(List<String> options, String current, java.util.function.Consumer<String> onPick,
                                String note) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(8), dp(4), dp(8), dp(12));
        Spinner s = new Spinner(this);
        s.setMinimumHeight(dp(48));
        fill(s, options, current);
        s.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) {
                onPick.accept((String) parent.getItemAtPosition(pos));
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });
        row.addView(s, new LinearLayout.LayoutParams(-1, -2));
        text(note, 14, style.onSurfaceVariant, row).setPadding(dp(8), 0, dp(8), 0);
        group.addView(row);
        return row;
    }

    private void fill(Spinner s, List<String> options, String current) {
        List<String> all = new ArrayList<>(options);
        if (!all.contains(current)) all.add(0, current);
        s.setAdapter(new ArrayAdapter<>(this, R.layout.settings_choice, all));
        s.setSelection(all.indexOf(current));
    }

    private void slider(String label, int min, int max, int step, int value,
                        IntFunction<String> show, IntConsumer onChange) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, dp(12), 0, dp(4));
        LinearLayout words = new LinearLayout(this);
        words.setPadding(pad, 0, pad, 0);
        TextView name = new TextView(this);
        name.setText(label);
        name.setTextSize(16);
        name.setTextColor(style.onSurface);
        words.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        TextView t = text("", 14, style.onSurfaceVariant, words);
        t.setFontFeatureSettings("tnum");
        t.setPadding(dp(12), dp(2), 0, 0);
        row.addView(words);

        SeekBar bar = new SeekBar(this);
        bar.setContentDescription(label);
        bar.setMinimumHeight(dp(48));
        bar.setProgressTintList(ColorStateList.valueOf(style.primary));
        bar.setThumbTintList(ColorStateList.valueOf(style.primary));
        bar.setMax((max - min) / step);
        bar.setProgress((Math.max(min, Math.min(max, value)) - min) / step);
        t.setText(show.apply(min + bar.getProgress() * step));
        bar.setStateDescription(t.getText());
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar b, int p, boolean user) {
                int v = min + p * step;
                t.setText(show.apply(v));
                b.setStateDescription(t.getText());
                if (user) onChange.accept(v);
            }

            @Override public void onStartTrackingTouch(SeekBar b) {}
            @Override public void onStopTrackingTouch(SeekBar b) {}
        });
        row.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        group.addView(row);
    }

    // --- Setup checklist ---------------------------------------------------

    private void refreshChecklist() {
        refreshSwitches();
        checklist.removeAllViews();
        boolean canWrite = canWriteSecure();

        if (isScreensaver()) {
            check(true, "Nightstand is your screensaver", null, null, null, null);
            // Android hides this setting from apps, so it can't be checked; with
            // permission to write it, just make sure it's off every time.
            String lowLight = readSecure("low_light_display_behavior_enabled");
            if (!"0".equals(lowLight) && canWrite) {
                Secure.putInt(getContentResolver(), "low_light_display_behavior_enabled", 0);
                lowLight = "0";
            }
            check("0".equals(lowLight), "Nightstand shows in the dark too",
                    lowLight == null ? "Pixel's dark-room clock may replace Nightstand"
                            : "In a dark room, Pixel's own clock replaces Nightstand",
                    "Then Nightstand never starts at night. Fix it with the adb grant below, "
                            + "or turn off the low-light clock in screen saver settings.",
                    null, null);
        } else {
            check(false, null, "Nightstand isn't your screensaver",
                    "Turn on \"Nightstand screensaver\" above.", null, null);
        }

        if (!canWrite) {
            TextView tip = text("Tip: the switch above can change the screensaver directly after a one-time "
                    + "`adb shell pm grant com.jmandel.nightstand android.permission.WRITE_SECURE_SETTINGS`.",
                    14, style.onSurfaceVariant, checklist);
            tip.setPadding(pad, dp(12), pad, dp(12));
        }
    }

    /** A secure setting's value, or null when it's unset or hidden from apps. */
    private String readSecure(String key) {
        try {
            String v = Secure.getString(getContentResolver(), key);
            android.util.Log.i(Podcasts.TAG, "setting " + key + " = " + v);
            return v;
        } catch (SecurityException e) {
            android.util.Log.i(Podcasts.TAG, "setting " + key + " is hidden from apps");
            return null;
        }
    }

    /** One checklist row: what's true now, and when it needs fixing, why and a button named for the result. */
    private void check(boolean ok, String okTitle, String badTitle, String badDetail,
                       String action, Runnable fix) {
        LinearLayout row = row();
        ImageView mark = icon(ok ? R.drawable.pl_check : R.drawable.pl_close, ok ? style.primary : style.error);
        mark.setContentDescription(ok ? "Done" : "Needs attention");
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(dp(20), dp(20));
        mlp.setMarginEnd(dp(12));
        row.addView(mark, mlp);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        text(ok ? okTitle : badTitle, 16, ok ? style.onSurface : style.error, words);
        if (!ok && badDetail != null) text(badDetail, 14, style.onSurfaceVariant, words);
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        if (!ok && action != null && fix != null) {
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-2, -2);
            blp.setMarginStart(dp(12));
            row.addView(pill(action, false, fix), blp);
        }
        checklist.addView(row);
    }

    // --- Little view helpers -----------------------------------------------

    /** A setting row: title over a dimmer one-line explanation, switch on the right. */
    private Switch toggle(String title, String summary, boolean checked,
                          java.util.function.Consumer<Boolean> onChange) {
        LinearLayout row = row();
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        text(title, 16, style.onSurface, words);
        text(summary, 14, style.onSurfaceVariant, words);
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        Switch sw = new Switch(this);
        sw.setContentDescription(title);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((b, on) -> onChange.accept(on));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
        slp.setMarginStart(pad);
        row.addView(sw, slp);
        row.setBackground(style.rowTouch());
        row.setOnClickListener(v -> sw.toggle());
        group.addView(row);
        return sw;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(pad, dp(10), pad, dp(10));
        return row;
    }

    /** A capsule button: solid for the page's main action, tonal for the rest. */
    private Button pill(String label, boolean main, Runnable onClick) {
        int content = main ? style.onPrimary : style.onTonal;
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTypeface(medium(b));
        b.setTextColor(content);
        b.setBackground(style.pill(main ? style.primary : style.tonal, content));
        b.setStateListAnimator(null);
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setPadding(dp(20), dp(8), dp(20), dp(8));
        b.setOnClickListener(v -> onClick.run());
        return b;
    }

    /** Adds a button to a set that is stacked on the cover screen and side by side on the open Fold. */
    private void action(LinearLayout set, Button b) {
        boolean across = set.getOrientation() == LinearLayout.HORIZONTAL;
        LinearLayout.LayoutParams lp = across
                ? new LinearLayout.LayoutParams(0, -2, 1) : new LinearLayout.LayoutParams(-1, -2);
        if (set.getChildCount() > 0) {
            if (across) lp.setMarginStart(dp(8));
            else lp.topMargin = dp(8);
        }
        set.addView(b, lp);
    }

    /** Starts a section: its label, then the rounded group that the following rows go into. */
    private void heading(String s) {
        TextView t = text(s, 14, style.primary, root);
        t.setTypeface(medium(t));
        t.setPadding(pad, dp(24), pad, dp(8));
        t.setAccessibilityHeading(true);
        group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setBackground(style.rounded(style.container, 16));
        group.setClipToOutline(true);
        group.setDividerDrawable(style.divider());
        group.setDividerPadding(pad);
        group.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);
        root.addView(group, new LinearLayout.LayoutParams(-1, -2));
    }

    private ImageView icon(int res, int tint) {
        ImageView v = new ImageView(this);
        v.setImageResource(res);
        v.setImageTintList(ColorStateList.valueOf(tint));
        v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return v;
    }

    private TextView text(String s, int sp, int color, LinearLayout parent) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        parent.addView(t);
        return t;
    }

    /** The phone's own font at medium weight. */
    private static Typeface medium(TextView t) {
        return Typeface.create(t.getTypeface(), 500, false);
    }

    private int dp(int v) {
        return style.dp(v);
    }
}
