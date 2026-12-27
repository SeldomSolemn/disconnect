package com.seldomsolemn.disconnect;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** Small helpers for building views in code. */
final class Ui {
    static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private Ui() {}

    static int dp(Context c, float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, c.getResources().getDisplayMetrics()));
    }

    static int color(Context c, int res) {
        return Theme.color(c, res);
    }

    /** {@code share} of the way from one colour to the other. */
    static int blend(int from, int to, float share) {
        int out = 0;
        for (int shift = 0; shift < 32; shift += 8) {
            int a = from >>> shift & 0xFF, b = to >>> shift & 0xFF;
            out |= Math.round(a + (b - a) * share) << shift;
        }
        return out;
    }

    static GradientDrawable round(Context c, int fill, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    static GradientDrawable round(Context c, int fill, float radiusDp, int stroke) {
        GradientDrawable d = round(c, fill, radiusDp);
        d.setStroke(Math.max(1, dp(c, 1)), stroke);
        return d;
    }

    static Drawable ripple(Context c, Drawable content, float radiusDp) {
        GradientDrawable mask = round(c, 0xFFFFFFFF, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(color(c, R.color.text) & 0x00FFFFFF | 0x24000000), content, mask);
    }

    static TextView text(Context c, CharSequence s, float sp, int colorRes) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color(c, colorRes));
        t.setLineSpacing(0, 1.18f);
        return t;
    }

    static final int PLAIN = 0, PRIMARY = 1, DANGER = 2, QUIET = 3;
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    static void medium(TextView t) {
        t.setTypeface(MEDIUM);
    }

    /**
     * A button: PRIMARY is filled in the accent (one to a screen), PLAIN stands on a grey tone, DANGER is a plain one
     * in red, QUIET has no ground at all. Each is at least 48 dp tall, however small its words.
     */
    static TextView button(Context c, String label, int kind) {
        TextView t = text(c, label, 15, kind == PRIMARY ? R.color.on_accent : kind == DANGER ? R.color.danger : kind == QUIET ? R.color.accent : R.color.text);
        t.setGravity(Gravity.CENTER);
        medium(t);
        t.setPadding(dp(c, 18), dp(c, 10), dp(c, 18), dp(c, 10));
        t.setMinimumHeight(dp(c, 48));
        t.setBackground(ripple(c, kind == QUIET ? null : round(c, color(c, kind == PRIMARY ? R.color.accent : R.color.surface2), 24), 24));
        tappable(t);
        return t;
    }

    /** Tapped, focused with a keyboard, and said to be a button by a screen reader. */
    static void tappable(View v) {
        v.setClickable(true);
        v.setFocusable(true);
        v.setAccessibilityDelegate(BUTTON);
    }

    private static final View.AccessibilityDelegate BUTTON = new View.AccessibilityDelegate() {
        @Override
        public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(host, info);
            info.setClassName("android.widget.Button");
        }
    };

    static void enable(View view, boolean on) {
        view.setEnabled(on);
        view.setAlpha(on ? 1f : 0.45f);
    }

    /** A background drawn a little smaller than its view, which keeps the padding it was given. */
    static final class Inset extends android.graphics.drawable.InsetDrawable {
        Inset(Drawable d, int by) {
            super(d, by);
        }

        Inset(Drawable d, int side, int ends) {
            super(d, side, ends, side, ends);
        }

        @Override
        public boolean getPadding(android.graphics.Rect padding) {
            padding.setEmpty();
            return false;
        }
    }

    /** The background of something small whose touch area is 48 dp all the same: the ground is drawn further in. */
    static Drawable inset(Drawable d, int by) {
        return new Inset(d, 0, by);
    }

    /** A small button with room for one or two words. It looks 36 dp tall and takes touches over 48. */
    static TextView small(Context c, String label, int kind) {
        TextView t = button(c, label, kind);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12));
        t.setBackground(inset(ripple(c, kind == QUIET ? null : round(c, color(c, kind == PRIMARY ? R.color.accent : R.color.surface2), 18), 18), dp(c, 6)));
        singleLine(t);
        return t;
    }

    /** A choice shown as an icon and its value, such as the thinking level under the message box. */
    static LinearLayout chip(Context c, int icon, int ground) {
        LinearLayout chip = row(c);
        chip.setPadding(dp(c, 10), 0, dp(c, 11), 0);
        chip.setMinimumHeight(dp(c, 48));
        chip.setBackground(inset(ripple(c, round(c, color(c, ground), 18), 18), dp(c, 6)));
        ImageView mark = icon(c, icon, R.color.muted);
        chip.addView(mark, margins(lp(dp(c, 17), dp(c, 17)), 0, 0, dp(c, 5), 0));
        TextView label = text(c, "", 13.5f, R.color.text);
        medium(label);
        singleLine(label);
        chip.addView(label);
        tappable(chip);
        return chip;
    }

    static void paintChip(LinearLayout chip, String label, boolean on, String spoken) {
        Context c = chip.getContext();
        TextView words = (TextView) chip.getChildAt(1);
        if (!label.contentEquals(words.getText())) words.setText(label);
        words.setVisibility(label.isEmpty() ? View.GONE : View.VISIBLE);
        words.setTextColor(color(c, on ? R.color.accent : R.color.text));
        ((ImageView) chip.getChildAt(0)).setColorFilter(color(c, on ? R.color.accent : R.color.muted));
        chip.setContentDescription(spoken);
    }

    static ImageView icon(Context c, int drawable, int colorRes) {
        ImageView v = new ImageView(c);
        v.setImageResource(drawable);
        v.setColorFilter(color(c, colorRes));
        v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return v;
    }

    /** A small text action such as "Show all" under a message. */
    static TextView action(Context c, String label) {
        TextView t = text(c, label, 13.5f, R.color.muted);
        medium(t);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setMinimumHeight(dp(c, 48));
        t.setPadding(dp(c, 10), dp(c, 6), dp(c, 10), dp(c, 6));
        t.setBackground(inset(ripple(c, null, 10), dp(c, 6)));
        tappable(t);
        return t;
    }

    /** An action under a message, as an icon: 48 dp to touch, the icon itself small and quiet. */
    static ImageView quietIcon(Context c, int drawable, String description) {
        ImageView v = iconButton(c, drawable, description);
        v.setColorFilter(color(c, R.color.muted));
        v.setPadding(dp(c, 15), dp(c, 15), dp(c, 15), dp(c, 15));
        return v;
    }

    /** A screen reader can go from heading to heading. */
    static void headingFor(View v) {
        since(28, v, "setAccessibilityHeading", boolean.class, true);
    }

    /** What a screen reader says when this part of the screen comes into view. */
    static void pane(View v, String name) {
        since(28, v, "setAccessibilityPaneTitle", CharSequence.class, name);
    }

    /** "Open", "Closed" and the like, said after the view's own words. */
    static void state(View v, String state) {
        since(30, v, "setStateDescription", CharSequence.class, state);
    }

    /** A setter that only newer versions of Android have; called by name so that the app still loads on older ones. */
    private static void since(int version, View v, String setter, Class<?> type, Object value) {
        if (Build.VERSION.SDK_INT < version) return;
        try {
            View.class.getMethod(setter, type).invoke(v, value);
        } catch (Exception ignored) {
            // only what a screen reader adds is missing
        }
    }

    static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    static LinearLayout.LayoutParams lp(int w, int h, float weight) {
        return new LinearLayout.LayoutParams(w, h, weight);
    }

    static LinearLayout.LayoutParams margins(LinearLayout.LayoutParams p, int l, int t, int r, int b) {
        p.setMargins(l, t, r, b);
        return p;
    }

    static View space(Context c, int widthDp, int heightDp) {
        View v = new View(c);
        v.setLayoutParams(lp(dp(c, widthDp), dp(c, heightDp)));
        return v;
    }

    static void singleLine(TextView t) {
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
    }

    static TextView label(Context c, String text) {
        TextView t = text(c, text, 13.5f, R.color.muted);
        t.setPadding(0, dp(c, 12), 0, dp(c, 6));
        return t;
    }

    static TextView heading(Context c, String text) {
        TextView t = text(c, text, 20, R.color.text);
        medium(t);
        headingFor(t);
        return t;
    }

    static EditText field(Context c, String hint, int inputType) {
        EditText e = new EditText(c);
        e.setHint(hint);
        e.setInputType(inputType);
        e.setTypeface(Typeface.DEFAULT); // password fields would otherwise show their hint in monospace
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        e.setTextColor(color(c, R.color.text));
        e.setHintTextColor(color(c, R.color.muted));
        e.setBackground(round(c, color(c, R.color.surface2), 14));
        e.setPadding(dp(c, 16), dp(c, 13), dp(c, 16), dp(c, 13));
        e.setMinimumHeight(dp(c, 48));
        noLearning(e);
        return e;
    }

    /** Asks the keyboard not to learn from, or keep a history of, what is typed into this field. */
    static void noLearning(EditText e) {
        e.setImeOptions(e.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
    }

    static ImageView iconButton(Context c, int drawable, String description) {
        ImageView v = new ImageView(c);
        v.setImageResource(drawable);
        v.setColorFilter(color(c, R.color.text));
        v.setPadding(dp(c, 12), dp(c, 12), dp(c, 12), dp(c, 12));
        v.setBackground(ripple(c, null, 24));
        v.setContentDescription(description);
        v.setTooltipText(description);
        tappable(v);
        v.setLayoutParams(lp(dp(c, 48), dp(c, 48)));
        return v;
    }

    static void toast(Context c, String message) {
        Toast.makeText(c.getApplicationContext(), message, message.length() > 60 ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
    }

    static void copy(Context c, String text) {
        ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("chat", text));
        // Android 13+ shows its own "copied" notice
        if (Build.VERSION.SDK_INT < 33) toast(c, "Copied");
    }

    /** A thin bar filled to {@code share} (0 to 1), in the style of the graphics memory bar. */
    static LinearLayout bar(Context c, float share) {
        LinearLayout track = row(c);
        track.setBackground(round(c, color(c, R.color.surface2), 4));
        track.setClipToOutline(true);
        View fill = new View(c);
        fill.setBackground(round(c, color(c, R.color.accent), 4));
        share = Math.max(0.01f, Math.min(1f, share));
        track.addView(fill, lp(0, dp(c, 8), share));
        track.addView(new View(c), lp(0, dp(c, 8), 1f - share));
        return track;
    }

    static String seconds(double s) {
        if (s < 60) return Math.max(1, Math.round(s)) + " s";
        return (long) (s / 60) + " min " + Math.round(s % 60) + " s";
    }

    static String count(long n) {
        return String.format(java.util.Locale.US, "%,d", n);
    }

    /** A size in bytes as people say it: "2.55 GB", "340 MB". */
    static String bytes(long bytes) {
        if (bytes >= 1000L * 1000 * 1000) return String.format(java.util.Locale.US, "%.2f GB", bytes / 1e9);
        if (bytes >= 1000L * 1000) return Math.round(bytes / 1e6) + " MB";
        return Math.max(0, Math.round(bytes / 1e3)) + " kB";
    }

    static String shortCount(long n) {
        return n >= 1000 ? Math.round(n / 1024.0) + "k" : String.valueOf(n);
    }
}
