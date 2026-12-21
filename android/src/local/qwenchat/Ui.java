package local.qwenchat;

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
        return c.getColor(res);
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
        return new RippleDrawable(ColorStateList.valueOf(color(c, R.color.border)), content, mask);
    }

    static TextView text(Context c, CharSequence s, float sp, int colorRes) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color(c, colorRes));
        t.setLineSpacing(0, 1.18f);
        return t;
    }

    /** A filled or outlined button. */
    static TextView button(Context c, String label, int kind) {
        TextView t = text(c, label, 15, kind == PRIMARY ? R.color.on_accent : kind == DANGER ? R.color.danger : R.color.text);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 16), dp(c, 11), dp(c, 16), dp(c, 11));
        if (kind == PRIMARY) {
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setBackground(ripple(c, round(c, color(c, R.color.accent), 12), 12));
        } else {
            t.setBackground(ripple(c, round(c, color(c, R.color.surface2), 12, color(c, R.color.border)), 12));
        }
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    static final int PLAIN = 0, PRIMARY = 1, DANGER = 2;

    /** A small text action such as "Copy" under a message. */
    static TextView action(Context c, String label) {
        TextView t = text(c, label, 13, R.color.muted);
        t.setPadding(dp(c, 8), dp(c, 6), dp(c, 8), dp(c, 6));
        t.setBackground(ripple(c, null, 8));
        t.setClickable(true);
        t.setFocusable(true);
        return t;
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
        TextView t = text(c, text, 18, R.color.text);
        t.setTypeface(Typeface.DEFAULT_BOLD);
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
        e.setBackground(round(c, color(c, R.color.surface2), 12, color(c, R.color.border)));
        e.setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12));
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
        v.setPadding(dp(c, 11), dp(c, 11), dp(c, 11), dp(c, 11));
        v.setBackground(ripple(c, null, 23));
        v.setContentDescription(description);
        v.setClickable(true);
        v.setFocusable(true);
        v.setLayoutParams(lp(dp(c, 46), dp(c, 46)));
        return v;
    }

    static void toast(Context c, String message) {
        Toast.makeText(c.getApplicationContext(), message, Toast.LENGTH_SHORT).show();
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
