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
import android.graphics.Color;
import android.media.AudioManager;
import android.media.browse.MediaBrowser;
import android.os.Bundle;
import android.provider.Settings.Secure;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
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

    private Settings settings;
    private LinearLayout root, checklist;
    private Switch useDream, autoPlay;
    private NightView preview;
    private int pad;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        settings = new Settings(this);
        pad = dp(16);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad * 2, pad, pad * 2);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);

        text("Nightstand", 26, true);
        text("A screensaver for sleepless nights: turn on your headphones and a podcast starts "
                + "quietly through them. Tap to pause, double-tap to skip ahead, triple-tap to go "
                + "back. Write anywhere on the screen with one finger to pause the podcast and search. Flick left to erase one letter. Swipe inward from either side edge to exit. For volume, hold still for half a second, then slide right for louder or left for quieter. Tap during a show’s name or within one second after it ends to select it through your headphones. Never plays out loud, never vibrates.", 14, false);

        button("Try Nightstand now", () -> startActivity(new Intent(this, PreviewActivity.class)
                .putExtra(PreviewActivity.INTERACTIVE, true)));
        button("Practice handwriting", () -> startActivity(new Intent(this, LetterTrainingActivity.class)));
        heading("Behavior");
        useDream = toggle("Nightstand screensaver",
                "When off, the phone goes back to Android's usual clock.",
                false, on -> { if (on != isScreensaver()) setScreensaver(on); });
        autoPlay = toggle("Auto-play",
                "While the screensaver is showing, start the podcast when your headphones connect.",
                settings.autoStart(), on -> settings.set("autoStart", on));

        heading("Headphones");
        headphonePicker();

        heading("Podcast");
        podcastPicker();

        int maxSteps = getSystemService(AudioManager.class).getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        heading("Volume");
        slider("Starting volume", 1, 10, 1, settings.startVolume(),
                v -> v + " of " + maxSteps + " (" + Math.round(100f * v / maxSteps) + "%)",
                v -> settings.set("startVolume", v));
        slider("Never louder than", 5, 50, 5, settings.maxVolumePct(),
                v -> v + "%", v -> settings.set("maxVolumePct", v));

        heading("Episodes and skipping");
        slider("Skip episodes with less left than", 0, 60, 5, settings.minMinutesLeft(),
                v -> v == 0 ? "never skip" : v + " min", v -> settings.set("minMinutesLeft", v));
        slider("Double-tap skips forward", 10, 120, 5, settings.skipSeconds(),
                v -> v + " s", v -> settings.set("skipSeconds", v));
        slider("Triple-tap skips back", 5, 60, 5, settings.skipBackSeconds(),
                v -> v + " s", v -> settings.set("skipBackSeconds", v));

        clockSection();

        heading("Copy or change everything at once");
        text("All of these settings are one block of text. Copy a prompt for an AI chat app, tell it "
                + "what you want, and tap the settings link in its reply to review the changes.", 13, false).setAlpha(0.6f);
        button("Copy prompt for AI", () -> copy("Nightstand prompt", PolicyTransfer.prompt(settings),
                "Prompt copied. Paste it into your AI app."));
        button("Copy settings only", () -> copy("Nightstand settings", settings.toJson(), "Settings copied."));

        heading("Setup");
        checklist = new LinearLayout(this);
        checklist.setOrientation(LinearLayout.VERTICAL);
        root.addView(checklist);

        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.BLUETOOTH_CONNECT}, 1);
        }
        if (state == null) reviewLink(getIntent());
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
        root.addView(preview, new LinearLayout.LayoutParams(-1, dp(200)));

        LinearLayout swatches = new LinearLayout(this);
        swatches.setPadding(0, pad / 2, 0, pad / 2);
        for (String[] c : COLORS) {
            View v = new View(this);
            int color = Color.parseColor(c[1]);
            android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
            d.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            d.setColor(color);
            v.setBackground(d);
            v.setContentDescription(c[0]);
            v.setOnClickListener(x -> clockChanged("clockColor", c[1]));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(36), dp(36));
            lp.setMarginEnd(dp(12));
            swatches.addView(v, lp);
        }
        root.addView(swatches);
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
        button("Full-screen preview", () -> startActivity(new Intent(this, PreviewActivity.class)));
        text("Best judged in the dark: your eyes adapt, so the same clock looks brighter at night.",
                13, false).setAlpha(0.6f);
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
        picker(names, settings.headphones(), android.R.layout.simple_spinner_item, v -> settings.set("headphones", v));
        text("Only plays when these are the Bluetooth media output.", 13, false);
    }

    private void podcastPicker() {
        List<String> names = new ArrayList<>();
        Spinner spinner = picker(names, settings.podcast(), R.layout.handwriting_choice, v -> settings.set("podcast", v));
        Podcasts podcasts = new Podcasts(this);
        String player = podcasts.playerName();
        TextView note = text("Loading your " + player + " subscriptions…", 13, false);
        podcasts.connect().thenCompose(c -> podcasts.children("subscriptions")).thenAccept(feeds -> {
            List<String> titles = new ArrayList<>();
            for (MediaBrowser.MediaItem f : feeds) titles.add(String.valueOf(f.getDescription().getTitle()));
            titles.sort(String.CASE_INSENSITIVE_ORDER);
            fill(spinner, titles, settings.podcast(), R.layout.handwriting_choice);
            note.setText("Plays the newest unfinished episode from " + player + " with enough time left.");
            podcasts.disconnect();
        }).exceptionally(error -> {
            note.setText("Couldn’t load " + player + " subscriptions.");
            podcasts.disconnect();
            return null;
        });
    }

    private Spinner picker(List<String> options, String current, int row, java.util.function.Consumer<String> onPick) {
        Spinner s = new Spinner(this);
        fill(s, options, current, row);
        s.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) {
                onPick.accept((String) parent.getItemAtPosition(pos));
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });
        root.addView(s);
        return s;
    }

    private void fill(Spinner s, List<String> options, String current, int row) {
        List<String> all = new ArrayList<>(options);
        if (!all.contains(current)) all.add(0, current);
        ArrayAdapter<String> a = new ArrayAdapter<>(this, row, all);
        a.setDropDownViewResource(row == android.R.layout.simple_spinner_item ? android.R.layout.simple_spinner_dropdown_item : row);
        s.setAdapter(a);
        s.setSelection(all.indexOf(current));
    }

    private void slider(String label, int min, int max, int step, int value,
                        IntFunction<String> show, IntConsumer onChange) {
        TextView t = text("", 15, false);
        SeekBar bar = new SeekBar(this);
        bar.setMax((max - min) / step);
        bar.setProgress((Math.max(min, Math.min(max, value)) - min) / step);
        t.setText(label + ": " + show.apply(min + bar.getProgress() * step));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar b, int p, boolean user) {
                int v = min + p * step;
                t.setText(label + ": " + show.apply(v));
                if (user) onChange.accept(v);
            }

            @Override public void onStartTrackingTouch(SeekBar b) {}
            @Override public void onStopTrackingTouch(SeekBar b) {}
        });
        root.addView(bar);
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
                    "Turn on \"Use Nightstand as the screensaver\" above.", null, null);
        }

        if (!canWrite) {
            text("Tip: the buttons above can fix settings directly after a one-time "
                    + "`adb shell pm grant com.jmandel.nightstand android.permission.WRITE_SECURE_SETTINGS`.",
                    12, false, checklist);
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
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, pad / 2, 0, pad / 2);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView t = text((ok ? "✓  " : "✗  ") + (ok ? okTitle : badTitle), 15, false, words);
        t.setTextColor(ok ? Color.rgb(120, 200, 120) : Color.rgb(230, 140, 120));
        if (!ok && badDetail != null) text(badDetail, 13, false, words);
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        if (!ok && action != null && fix != null) {
            Button b = new Button(this);
            b.setText(action);
            b.setOnClickListener(v -> fix.run());
            row.addView(b);
        }
        checklist.addView(row);
    }

    // --- Little view helpers -----------------------------------------------

    /** A setting row: title over a dimmer one-line explanation, switch on the right. */
    private Switch toggle(String title, String summary, boolean checked,
                          java.util.function.Consumer<Boolean> onChange) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, pad / 2, 0, pad / 2);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        text(title, 16, false, words);
        text(summary, 13, false, words).setAlpha(0.6f);
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((b, on) -> onChange.accept(on));
        row.addView(sw);
        row.setOnClickListener(v -> sw.toggle());
        root.addView(row);
        return sw;
    }

    private void button(String label, Runnable onClick) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(v -> onClick.run());
        root.addView(b, new LinearLayout.LayoutParams(-2, -2));
    }

    private void heading(String s) {
        TextView t = text(s, 18, true);
        t.setPadding(0, pad * 2, 0, pad / 2);
    }

    private TextView text(String s, int sp, boolean bold) {
        return text(s, sp, bold, root);
    }

    private TextView text(String s, int sp, boolean bold, LinearLayout parent) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        t.setPadding(0, pad / 4, 0, pad / 4);
        parent.addView(t);
        return t;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }
}
