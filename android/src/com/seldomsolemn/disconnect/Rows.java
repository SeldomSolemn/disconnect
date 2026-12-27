package com.seldomsolemn.disconnect;

import android.content.Context;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

/** The rows sheets are made of: a card of them, and rows that open something, switch something or choose one of several. */
final class Rows {
    interface Changed {
        void to(boolean on);
    }

    private Rows() {}

    static LinearLayout.LayoutParams gap(Context c, int topDp) {
        return Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(c, topDp), 0, 0);
    }

    /** The name over a card. */
    static TextView title(Context c, String text) {
        TextView t = Ui.text(c, text, 13.5f, R.color.muted);
        Ui.medium(t);
        t.setPadding(Ui.dp(c, 4), 0, Ui.dp(c, 4), 0);
        Ui.headingFor(t);
        return t;
    }

    static LinearLayout card(Context c) {
        LinearLayout card = Ui.column(c);
        card.setBackground(Ui.round(c, Ui.color(c, R.color.surface2), 16));
        card.setClipToOutline(true);
        return card;
    }

    /** Adds a row to a card, with a thin line above it when it is not the first. */
    static <T extends View> T add(LinearLayout card, T row) {
        Context c = card.getContext();
        if (card.getChildCount() > 0) {
            View line = new View(c);
            line.setBackgroundColor(Ui.color(c, R.color.border));
            card.addView(line, Ui.margins(Ui.lp(Ui.MATCH, Math.max(1, Ui.dp(c, 0.7f))), Ui.dp(c, 16), 0, 0, 0));
        }
        card.addView(row, Ui.lp(Ui.MATCH, Ui.WRAP));
        return row;
    }

    /** Icon (0: none), words, and room at the end for what the row is about. */
    static LinearLayout row(Context c, int icon, String title, CharSequence sub) {
        LinearLayout row = Ui.row(c);
        row.setMinimumHeight(Ui.dp(c, 56));
        row.setPadding(Ui.dp(c, 16), Ui.dp(c, 9), Ui.dp(c, 14), Ui.dp(c, 9));
        if (icon != 0) row.addView(Ui.icon(c, icon, R.color.muted), Ui.margins(Ui.lp(Ui.dp(c, 22), Ui.dp(c, 22)), 0, 0, Ui.dp(c, 14), 0));
        row.addView(words(c, title, sub), Ui.lp(0, Ui.WRAP, 1));
        return row;
    }

    static LinearLayout words(Context c, String title, CharSequence sub) {
        LinearLayout words = Ui.column(c);
        words.addView(Ui.text(c, title, 15.5f, R.color.text), Ui.lp(Ui.MATCH, Ui.WRAP));
        if (sub != null && sub.length() > 0) words.addView(Ui.text(c, sub, 13.5f, R.color.muted), gap(c, 1));
        return words;
    }

    private static void press(LinearLayout row, Runnable run) {
        row.setBackground(Ui.ripple(row.getContext(), null, 0));
        Ui.tappable(row);
        row.setOnClickListener(v -> run.run());
    }

    /** Opens another sheet or screen. {@code value}: what is chosen there now, or null. */
    static LinearLayout link(Context c, int icon, String title, CharSequence sub, String value, Runnable open) {
        LinearLayout row = row(c, icon, title, sub);
        value(row, value, R.drawable.ic_next);
        press(row, open);
        return row;
    }

    /** Opens a menu of values under the row. {@code on}: the value is something other than off. */
    static LinearLayout choice(Context c, int icon, String title, CharSequence sub, String value, boolean on, Runnable open) {
        LinearLayout row = row(c, icon, title, sub);
        value(row, value, R.drawable.ic_expand).setTextColor(Ui.color(c, on ? R.color.accent : R.color.muted));
        press(row, open);
        return row;
    }

    private static TextView value(LinearLayout row, String value, int mark) {
        Context c = row.getContext();
        TextView t = Ui.text(c, value == null ? "" : value, 14.5f, R.color.muted);
        t.setGravity(Gravity.END);
        t.setMaxWidth(Ui.dp(c, 170));
        t.setMaxLines(2);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(t, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), Ui.dp(c, 10), 0, Ui.dp(c, 2), 0));
        row.addView(Ui.icon(c, mark, R.color.muted), Ui.lp(Ui.dp(c, 20), Ui.dp(c, 20)));
        return t;
    }

    /** Does something at once. {@code danger}: it takes something away. */
    static LinearLayout action(Context c, int icon, String title, CharSequence sub, boolean danger, Runnable run) {
        LinearLayout row = row(c, icon, title, sub);
        if (danger) {
            int red = Ui.color(c, R.color.danger);
            if (icon != 0) ((ImageView) row.getChildAt(0)).setColorFilter(red);
            ((TextView) ((LinearLayout) row.getChildAt(icon == 0 ? 0 : 1)).getChildAt(0)).setTextColor(red);
        }
        press(row, run);
        return row;
    }

    /** On or off, changed by a tap anywhere on the row. */
    static LinearLayout toggle(Context c, int icon, String title, CharSequence sub, boolean on, Changed changed) {
        LinearLayout row = row(c, icon, title, sub);
        Switch knob = new Switch(c);
        int accent = Ui.color(c, R.color.accent), muted = Ui.color(c, R.color.muted);
        int[][] states = {{android.R.attr.state_checked}, {}};
        knob.setThumbTintList(new ColorStateList(states, new int[]{accent, Ui.blend(muted, Ui.color(c, R.color.surface), 0.25f)}));
        knob.setTrackTintList(new ColorStateList(states, new int[]{accent & 0x00FFFFFF | 0x80000000, muted & 0x00FFFFFF | 0x60000000}));
        knob.setChecked(on);
        knob.setClickable(false);
        knob.setFocusable(false);
        knob.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(knob, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), Ui.dp(c, 10), 0, 0, 0));
        press(row, () -> {
            knob.setChecked(!knob.isChecked());
            changed.to(knob.isChecked());
        });
        row.setAccessibilityDelegate(new State("android.widget.Switch", knob::isChecked));
        return row;
    }

    /** One of several: a ring that is filled for the one that is chosen. */
    static LinearLayout radio(Context c, String title, CharSequence sub, boolean on, Runnable choose) {
        LinearLayout row = Ui.row(c);
        row.setMinimumHeight(Ui.dp(c, 56));
        row.setPadding(Ui.dp(c, 16), Ui.dp(c, 9), Ui.dp(c, 14), Ui.dp(c, 9));
        android.widget.FrameLayout ring = new android.widget.FrameLayout(c);
        android.graphics.drawable.GradientDrawable edge = Ui.round(c, 0, 10);
        edge.setStroke(Ui.dp(c, 2), Ui.color(c, on ? R.color.accent : R.color.muted));
        ring.setBackground(edge);
        if (on) {
            View dot = new View(c);
            dot.setBackground(Ui.round(c, Ui.color(c, R.color.accent), 5));
            ring.addView(dot, new android.widget.FrameLayout.LayoutParams(Ui.dp(c, 10), Ui.dp(c, 10), Gravity.CENTER));
        }
        row.addView(ring, Ui.margins(Ui.lp(Ui.dp(c, 20), Ui.dp(c, 20)), 0, 0, Ui.dp(c, 16), 0));
        row.addView(words(c, title, sub), Ui.lp(0, Ui.WRAP, 1));
        press(row, choose);
        row.setAccessibilityDelegate(new State("android.widget.RadioButton", () -> on));
        return row;
    }

    /** Two or three choices side by side in one track. The chosen one is filled, and said to be selected. */
    static LinearLayout segments(Context c, String[] labels, int chosen, java.util.function.IntConsumer choose) {
        LinearLayout track = Ui.row(c);
        track.setBackground(Ui.round(c, Ui.color(c, R.color.surface2), 24));
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            boolean on = i == chosen;
            TextView t = Ui.text(c, labels[i], 14.5f, on ? R.color.on_accent : R.color.text);
            Ui.medium(t);
            t.setGravity(Gravity.CENTER);
            t.setMinimumHeight(Ui.dp(c, 48));
            t.setPadding(Ui.dp(c, 8), Ui.dp(c, 8), Ui.dp(c, 8), Ui.dp(c, 8));
            android.graphics.drawable.Drawable ground = Ui.ripple(c, on ? Ui.round(c, Ui.color(c, R.color.accent), 20) : null, 20);
            t.setBackground(new Ui.Inset(ground, Ui.dp(c, 4)));
            t.setClickable(true);
            t.setFocusable(true);
            t.setSelected(on);
            t.setAccessibilityDelegate(new State("android.widget.RadioButton", () -> on));
            t.setOnClickListener(v -> choose.accept(index));
            track.addView(t, Ui.lp(0, Ui.MATCH, 1));
        }
        return track;
    }

    /** Says to a screen reader what kind of control this is and whether it is on. */
    static final class State extends View.AccessibilityDelegate {
        private final String kind;
        private final java.util.function.BooleanSupplier on;

        State(String kind, java.util.function.BooleanSupplier on) {
            this.kind = kind;
            this.on = on;
        }

        @Override
        public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(host, info);
            info.setClassName(kind);
            info.setCheckable(true);
            info.setChecked(on.getAsBoolean());
        }
    }
}
