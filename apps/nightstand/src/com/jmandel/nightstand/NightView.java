package com.jmandel.nightstand;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * A dim clock that drifts to avoid burn-in, plus a status line and a
 * transient volume bar. Color, brightness, thickness, size and format come
 * from {@link Settings}.
 */
class NightView extends View {
    private static final long VOLUME_SHOWN_MS = 2500;
    static final long READING_SHOWN_MS = 5000;
    private static final String CANCEL_HINT = "Lift to cancel · slide for volume";

    private final Paint clock = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bar = new Paint();
    private SimpleDateFormat fmt;
    private float sizeFraction;
    private boolean drift, showStatus, cancelHint;
    private String status, reading, alternative, title, mode, caption;
    private int volume, volumeMax;
    private long volumeShownAt;

    NightView(Context ctx) {
        super(ctx);
        setBackgroundColor(Color.BLACK);
        clock.setTextAlign(Paint.Align.CENTER);
        apply(new Settings(ctx));
    }

    /** Takes the clock's look from the settings and redraws. */
    void apply(Settings s) {
        int full = s.clockColor();
        float k = s.clockBrightness() / 100f;
        int c = Color.rgb(Math.round(Color.red(full) * k), Math.round(Color.green(full) * k),
                Math.round(Color.blue(full) * k));
        clock.setColor(c);
        clock.setTypeface(Typeface.create(Typeface.SANS_SERIF, s.clockWeight(), false));
        text.setColor(c);
        bar.setColor(Color.rgb(Color.red(c) / 2, Color.green(c) / 2, Color.blue(c) / 2));
        fmt = new SimpleDateFormat(s.clock24h() ? "H:mm" : "h:mm", Locale.US);
        sizeFraction = s.clockSize() / 100f;
        drift = s.drift();
        showStatus = s.showEpisode();
        invalidate();
    }

    void setStatus(String s) {
        status = s;
        invalidate();
    }

    /** Where you are when that isn't the bare clock, and the way out; null on the clock. */
    void setMode(String s) {
        mode = s;
        invalidate();
    }

    /** Simulation only: the strip along the bottom with what the headphones would be playing. */
    void setCaption(String s) {
        caption = s;
        invalidate();
    }

    void showReading(String text) {
        showReading(text, null);
    }

    void showReading(String text, String other) {
        reading = text;
        alternative = other;
        removeCallbacks(clearReading);
        if (text != null) postDelayed(clearReading, READING_SHOWN_MS);
        invalidate();
    }

    /** Takes the place of the letters while lifting a held finger would cancel spelling. */
    void showCancelHint(boolean shown) {
        cancelHint = shown;
        invalidate();
    }

    void setOfferedTitle(String name) {
        removeCallbacks(clearTitle);
        title = name;
        invalidate();
    }

    void showTitle(String name) {
        setOfferedTitle(name);
        if (name != null) postDelayed(clearTitle, READING_SHOWN_MS);
    }

    private final Runnable clearTitle = () -> setOfferedTitle(null);

    private final Runnable clearReading = () -> {
        reading = null;
        alternative = null;
        invalidate();
    };

    void showVolume(int v, int max) {
        volume = v;
        volumeMax = max;
        volumeShownAt = SystemClock.uptimeMillis();
        invalidate();
        removeCallbacks(fadeVolume);
        postDelayed(fadeVolume, VOLUME_SHOWN_MS + 50);
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        long minute = System.currentTimeMillis() / 60_000;
        // Drift a little each minute so nothing stays lit in one place.
        float dx = drift ? (float) Math.sin(minute * 0.7) * w * 0.12f : 0;
        float dy = drift ? (float) Math.cos(minute * 0.5) * h * 0.12f : 0;

        float side = Math.min(w, h);
        if (cancelHint || reading != null || title != null) {
            boolean both = (cancelHint || reading != null) && title != null;
            if (cancelHint) {
                drawBlock(c, CANCEL_HINT, h * .06f, h * (both ? .40f : .78f), side * .14f, false);
            } else if (reading != null) {
                float available = h * (both ? .40f : .78f);
                float mainHeight = alternative == null ? available : available * .65f;
                drawBlock(c, reading, h * .06f, mainHeight, side * .19f, true);
                if (alternative != null) drawBlock(c, alternative + " ?", h * .06f + mainHeight,
                        available - mainHeight, side * .115f, true);
            }
            if (title != null) drawBlock(c, title, h * (both ? .47f : .06f), h * (both ? .39f : .78f), side * .14f, false);
        } else {
            clock.setTextSize(side * sizeFraction);
            float baseline = h / 2f + dy;
            c.drawText(fmt.format(new Date()), w / 2f + dx, baseline, clock);
            if (showStatus && status != null) {
                float top = baseline + clock.descent() + side * .025f;
                drawBlock(c, status, top, h * .84f - top, side * .085f, false);
            }
        }

        if (SystemClock.uptimeMillis() - volumeShownAt < VOLUME_SHOWN_MS && volumeMax > 0) {
            float barW = w * 0.5f, left = (w - barW) / 2f, y = h * 0.85f, bh = h * 0.012f;
            float filled = barW * Math.min(volume, volumeMax) / volumeMax;
            bar.setStyle(Paint.Style.STROKE);
            c.drawRect(left, y, left + barW, y + bh, bar);
            bar.setStyle(Paint.Style.FILL);
            c.drawRect(left, y, left + filled, y + bh, bar);
        }

        if (mode != null) drawBlock(c, mode, h * .875f, h * .05f, side * .04f, false);
        if (caption != null) drawBlock(c, caption, h * .925f, h * .06f, side * .05f, false);

        // Redraw at the next minute boundary.
        long now = System.currentTimeMillis();
        removeCallbacks(nextMinute);
        postDelayed(nextMinute, 60_000 - now % 60_000 + 50);
    }

    /** Wrap at the largest size that fits. For exceptionally long queries keep the editable end visible. */
    private void drawBlock(Canvas c, String value, float top, float height, float size, boolean showEnd) {
        int width = Math.max(1, (int) (getWidth() * .92f));
        if (height <= 0) return;
        float minimum = size * .60f;
        StaticLayout layout;
        while (true) {
            text.setTextSize(size);
            StaticLayout.Builder builder = StaticLayout.Builder.obtain(value, 0, value.length(), text, width)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false);
            if (size <= minimum && !showEnd) {
                int lines = Math.max(1, (int) (height / text.getFontSpacing()));
                builder.setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END);
            }
            layout = builder.build();
            if (layout.getHeight() <= height || size <= minimum) break;
            size = Math.max(minimum, size * .86f);
        }
        c.save();
        c.clipRect(0, top, getWidth(), top + height);
        float space = height - layout.getHeight();
        c.translate((getWidth() - width) / 2f, top + (space >= 0 ? space / 2 : showEnd ? space : 0));
        layout.draw(c);
        c.restore();
    }

    private final Runnable nextMinute = this::invalidate;
    private final Runnable fadeVolume = this::invalidate;
}
