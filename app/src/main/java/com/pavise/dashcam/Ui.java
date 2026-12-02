package com.pavise.dashcam;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Small design system: colours, dp maths, cards and the segmented control. */
final class Ui {

    static final int BG = 0xFF000000;
    static final int SURFACE = 0xFF0A0A0A;
    static final int SURF2 = 0xFF121212;
    static final int STROKE = 0xFF2A2A2A;
    static final int ACCENT = 0xFFE2622B;
    static final int ACCENT_FILL = 0xFFC24E1F;
    static final int ACCENT_DK = 0xFF8C3412;
    static final int TEXT = 0xFFF5F2EF;
    static final int DIM = 0xFFA8A29C;
    static final int AMBER = 0xFFE8A33D;

    static final float MARGIN = 18f;   // page margin
    static final float PAD = 18f;      // card inner padding
    static final float RADIUS = 20f;   // card radius

    private Ui() {}

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    /**
     * Edge-to-edge for every screen. Targeting API 35+ makes the platform enforce it:
     * the window draws behind the status and navigation bars and
     * {@code statusBarColor} / {@code navigationBarColor} are ignored, so the only
     * correct fix is to pad the content root by the real insets.
     *
     * <p>Call once, after {@code setContentView()}, with the view {@code build()}
     * returned (the ScrollView on the list screens, the LinearLayout in
     * PlayerActivity). The view's own padding is kept and the insets are added to
     * it, so the fixed dp in each {@code build()} still applies. The display cutout
     * is folded into the top inset. Bars stay light-iconed: the whole UI is black
     * (see {@link #BG}), so dark icons would be invisible.
     *
     * <p>No-op below API 30 ({@code setDecorFitsSystemWindows} does not exist there):
     * on API 26-29 the theme's opaque black bars apply and nothing changes. The
     * API 30+ calls are guarded the same way the rest of the codebase guards
     * NotificationChannel creation (DashcamService, BootReceiver).
     */
    static void edgeToEdge(Activity a, View root) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        a.getWindow().setDecorFitsSystemWindows(false);
        WindowInsetsController ic = a.getWindow().getInsetsController();
        if (ic != null) {
            ic.setSystemBarsAppearance(0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }
        final int baseL = root.getPaddingLeft();
        final int baseT = root.getPaddingTop();
        final int baseR = root.getPaddingRight();
        final int baseB = root.getPaddingBottom();
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            Insets cut = insets.getInsets(WindowInsets.Type.displayCutout());
            v.setPadding(baseL + bars.left,
                    baseT + Math.max(bars.top, cut.top),
                    baseR + bars.right,
                    baseB + Math.max(bars.bottom, cut.bottom));
            return insets;
        });
        root.requestApplyInsets();
    }

    static GradientDrawable round(int fill, int radiusPx) {
        return round(fill, radiusPx, 0, 0);
    }

    static GradientDrawable round(int fill, int radiusPx, int strokeColor, int strokePx) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(radiusPx);
        g.setColor(fill);
        if (strokePx > 0) g.setStroke(strokePx, strokeColor);
        return g;
    }

    /** Rounded, hairline-stroked surface used for every card. */
    static LinearLayout card(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(c, PAD), dp(c, PAD), dp(c, PAD), dp(c, PAD));
        l.setBackground(round(SURFACE, dp(c, RADIUS), STROKE, Math.max(1, dp(c, 0.7f))));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(c, 14);
        l.setLayoutParams(lp);
        return l;
    }

    static TextView text(Context c, String s, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    static TextView sectionLabel(Context c, String s) {
        TextView t = text(c, s, 10f, DIM);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setLetterSpacing(0.14f);
        t.setPadding(dp(c, 4), 0, 0, dp(c, 8));
        return t;
    }

    static TextView fieldLabel(Context c, String s) {
        return text(c, s, 11f, DIM);
    }

    static TextView mono(Context c, String s, float sp) {
        TextView t = text(c, s, sp, DIM);
        t.setTypeface(Typeface.MONOSPACE);
        return t;
    }

    /** Pill button that fills the card width. */
    static TextView button(Context c, String label, int textColor) {
        TextView b = text(c, label, 12f, textColor);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        b.setPadding(0, dp(c, 14), 0, dp(c, 14));
        b.setMinimumHeight(dp(c, 48));
        b.setBackground(round(SURF2, dp(c, 11), STROKE, Math.max(1, dp(c, 0.7f))));
        return b;
    }

    interface OnSelect {
        void onSelect(int index);
    }

    /**
     * Segmented control: a sunken track with one highlighted pill.
     * Mirrors the mock: container 40dp, 4dp inset, 12dp / 9dp radii.
     */
    static final class Segmented extends LinearLayout {
        private final TextView[] items;
        private int selected = -1;
        private OnSelect listener;

        Segmented(Context c, String[] labels, int initial, OnSelect cb) {
            super(c);
            this.listener = cb;
            setOrientation(HORIZONTAL);
            setPadding(dp(c, 4), dp(c, 4), dp(c, 4), dp(c, 4));
            setBackground(round(SURF2, dp(c, 12), STROKE, Math.max(1, dp(c, 0.7f))));
            items = new TextView[labels.length];
            for (int i = 0; i < labels.length; i++) {
                TextView t = text(c, labels[i], 12f, DIM);
                t.setGravity(Gravity.CENTER);
                t.setPadding(0, dp(c, 14), 0, dp(c, 14));
                t.setMinimumHeight(dp(c, 40));
                LinearLayout.LayoutParams lp =
                        new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                t.setLayoutParams(lp);
                final int idx = i;
                t.setOnClickListener(v -> {
                    if (selected != idx) setSelected(idx, true);
                });
                addView(t);
                items[i] = t;
            }
            setSelected(initial, false);
        }

        void setSelected(int idx, boolean notify) {
            if (idx < 0 || idx >= items.length) return;
            selected = idx;
            Context c = getContext();
            for (int i = 0; i < items.length; i++) {
                TextView t = items[i];
                if (i == idx) {
                    t.setTextColor(Color.WHITE);
                    t.setTypeface(Typeface.DEFAULT_BOLD);
                    t.setBackground(round(ACCENT_FILL, dp(c, 9)));
                } else {
                    t.setTextColor(DIM);
                    t.setTypeface(Typeface.DEFAULT);
                    t.setBackground(null);
                }
            }
            if (notify && listener != null) listener.onSelect(idx);
        }

        void setEnabledState(boolean on) {
            setAlpha(on ? 1f : 0.4f);
            for (TextView t : items) t.setEnabled(on);
        }

        int selected() {
            return selected;
        }
    }
}
