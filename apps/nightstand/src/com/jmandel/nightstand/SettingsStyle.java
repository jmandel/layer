package com.jmandel.nightstand;

import android.R.color;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.View;
import android.widget.LinearLayout;

/**
 * The settings screen's wallpaper colors and shapes (docs/VISUAL_LANGUAGE.md),
 * without any design library. Android 14 publishes the exact Material roles;
 * Android 13 gets the nearest tones. The bedside clock never uses these.
 */
final class SettingsStyle {
    final boolean night;
    final int surface, container, onSurface, onSurfaceVariant, hairline;
    final int primary, onPrimary, tonal, onTonal, error;
    private final Context ctx;

    SettingsStyle(Context ctx) {
        this.ctx = ctx;
        night = (ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        if (Build.VERSION.SDK_INT >= 34) {
            surface = pick(color.system_surface_light, color.system_surface_dark);
            container = pick(color.system_surface_container_light, color.system_surface_container_dark);
            onSurface = pick(color.system_on_surface_light, color.system_on_surface_dark);
            onSurfaceVariant = pick(color.system_on_surface_variant_light, color.system_on_surface_variant_dark);
            hairline = pick(color.system_outline_variant_light, color.system_outline_variant_dark);
            primary = pick(color.system_primary_light, color.system_primary_dark);
            onPrimary = pick(color.system_on_primary_light, color.system_on_primary_dark);
            tonal = pick(color.system_secondary_container_light, color.system_secondary_container_dark);
            onTonal = pick(color.system_on_secondary_container_light, color.system_on_secondary_container_dark);
            error = pick(color.system_error_light, color.system_error_dark);
        } else {
            surface = pick(color.system_neutral1_10, color.system_neutral1_900);
            container = pick(color.system_neutral1_50, color.system_neutral1_800);
            onSurface = pick(color.system_neutral1_900, color.system_neutral1_100);
            onSurfaceVariant = pick(color.system_neutral2_700, color.system_neutral2_200);
            hairline = pick(color.system_neutral2_200, color.system_neutral2_700);
            primary = pick(color.system_accent1_600, color.system_accent1_200);
            onPrimary = pick(color.system_accent1_0, color.system_accent1_800);
            tonal = pick(color.system_accent2_100, color.system_accent2_700);
            onTonal = pick(color.system_accent2_900, color.system_accent2_100);
            // Android 13 has no system error color; these are Material's.
            error = Color.parseColor(night ? "#F2B8B5" : "#B3261E");
        }
    }

    private int pick(int light, int dark) {
        return ctx.getColor(night ? dark : light);
    }

    int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics());
    }

    GradientDrawable rounded(int fill, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    /** A filled capsule that ripples in its own text color. */
    Drawable pill(int fill, int content) {
        return new RippleDrawable(ripple(content), rounded(fill, 100), null);
    }

    /** Transparent until touched, for rows inside a rounded group. */
    Drawable rowTouch() {
        return new RippleDrawable(ripple(onSurface), null, new ColorDrawable(Color.WHITE));
    }

    Drawable circleTouch() {
        return new RippleDrawable(ripple(onSurface), null, oval(Color.WHITE));
    }

    Drawable divider() {
        GradientDrawable d = new GradientDrawable();
        d.setColor(hairline);
        d.setSize(0, Math.max(1, dp(1)));
        return d;
    }

    /** A clock color dot, sized for a 48 dp target; the chosen one has a ring around it. */
    Drawable swatch(int fill, boolean chosen) {
        GradientDrawable ring = oval(Color.TRANSPARENT);
        if (chosen) ring.setStroke(dp(2), onSurface);
        LayerDrawable d = new LayerDrawable(new Drawable[] {ring, oval(fill)});
        d.setLayerInset(0, dp(3), dp(3), dp(3), dp(3));
        d.setLayerInset(1, dp(8), dp(8), dp(8), dp(8));
        return d;
    }

    private static GradientDrawable oval(int fill) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fill);
        return d;
    }

    private static ColorStateList ripple(int c) {
        return ColorStateList.valueOf(Color.argb(31, Color.red(c), Color.green(c), Color.blue(c)));
    }

    /** A vertical column that stops growing at a readable width, for the open Fold. */
    static final class Column extends LinearLayout {
        private final int maxWidth;

        Column(Context ctx, int maxWidth) {
            super(ctx);
            this.maxWidth = maxWidth;
            setOrientation(VERTICAL);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            if (View.MeasureSpec.getSize(widthSpec) > maxWidth) {
                widthSpec = View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.getMode(widthSpec));
            }
            super.onMeasure(widthSpec, heightSpec);
        }
    }
}
