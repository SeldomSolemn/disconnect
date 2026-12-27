package com.seldomsolemn.disconnect;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

/** A short menu at the thing it is about, in the app's own colours. Back or a touch beside it closes it. */
final class Menu {
    private final Context c;
    private final LinearLayout rows;
    private final PopupWindow window;

    Menu(Context c) {
        this.c = c;
        rows = Ui.column(c);
        rows.setPadding(0, Ui.dp(c, 6), 0, Ui.dp(c, 6));
        ScrollView scroll = new ScrollView(c);
        scroll.addView(rows);
        scroll.setBackground(Ui.round(c, Ui.color(c, R.color.surface), 16, Ui.color(c, R.color.border)));
        scroll.setClipToOutline(true);
        window = new PopupWindow(scroll, Ui.WRAP, Ui.WRAP, true);
        window.setElevation(Ui.dp(c, 8));
        window.setAnimationStyle(R.style.PopMotion);
        window.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED); // the keyboard stays as it is
        window.setOutsideTouchable(true);
    }

    /** What the menu is about, when the values alone do not say it. */
    Menu title(String text) {
        TextView t = Rows.title(c, text);
        t.setPadding(Ui.dp(c, 16), Ui.dp(c, 8), Ui.dp(c, 16), Ui.dp(c, 6));
        rows.addView(t);
        return this;
    }

    /** Something to do. */
    Menu add(int icon, String label, boolean danger, Runnable run) {
        LinearLayout row = line(label, null, danger, run);
        ImageView mark = Ui.icon(c, icon, danger ? R.color.danger : R.color.muted);
        row.addView(mark, 0, Ui.margins(Ui.lp(Ui.dp(c, 20), Ui.dp(c, 20)), 0, 0, Ui.dp(c, 14), 0));
        return this;
    }

    /** One of several values, with a check on the one that holds now. */
    Menu pick(String label, String sub, boolean on, Runnable run) {
        LinearLayout row = line(label, sub, false, run);
        ImageView mark = Ui.icon(c, R.drawable.ic_check, R.color.accent);
        mark.setVisibility(on ? View.VISIBLE : View.INVISIBLE);
        row.addView(mark, Ui.margins(Ui.lp(Ui.dp(c, 20), Ui.dp(c, 20)), Ui.dp(c, 14), 0, 0, 0));
        row.setAccessibilityDelegate(new Rows.State("android.widget.RadioButton", () -> on));
        return this;
    }

    private LinearLayout line(String label, String sub, boolean danger, Runnable run) {
        LinearLayout row = Ui.row(c);
        row.setMinimumHeight(Ui.dp(c, 48));
        row.setPadding(Ui.dp(c, 16), Ui.dp(c, 7), Ui.dp(c, 16), Ui.dp(c, 7));
        LinearLayout words = Rows.words(c, label, sub);
        if (danger) ((TextView) words.getChildAt(0)).setTextColor(Ui.color(c, R.color.danger));
        row.addView(words, Ui.lp(0, Ui.WRAP, 1));
        row.setBackground(Ui.ripple(c, null, 0));
        Ui.tappable(row);
        row.setOnClickListener(v -> {
            window.dismiss();
            run.run();
        });
        rows.addView(row, Ui.lp(Ui.MATCH, Ui.WRAP));
        return row;
    }

    /** Opens under {@code anchor}, or above it where there is more room, at its start or ({@code end}) its end. */
    void show(View anchor, boolean end) {
        int most = Math.min(Ui.dp(c, 300), anchor.getRootView().getWidth() - Ui.dp(c, 24));
        rows.measure(View.MeasureSpec.makeMeasureSpec(most, View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        // rows share the width with weights, which measure as nothing: the widest words say how wide it has to be
        int wide = Ui.dp(c, 200);
        for (int i = 0; i < rows.getChildCount(); i++) wide = Math.max(wide, wants(rows.getChildAt(i)));
        window.setWidth(Math.min(most, wide));
        rows.measure(View.MeasureSpec.makeMeasureSpec(window.getWidth(), View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int height = rows.getMeasuredHeight(), gap = Ui.dp(c, 4);
        android.graphics.Rect seen = new android.graphics.Rect();
        anchor.getWindowVisibleDisplayFrame(seen);
        int[] screen = new int[2];
        anchor.getLocationOnScreen(screen);
        int below = seen.bottom - screen[1] - anchor.getHeight() - 2 * gap, above = screen[1] - seen.top - 2 * gap;
        boolean up = height > below && above > below;
        int tall = Math.min(height, Math.max(Ui.dp(c, 96), up ? above : below));
        window.setHeight(tall);
        int w = window.getWidth(), pad = Ui.dp(c, 12);
        int x = end ? screen[0] + anchor.getWidth() - w : screen[0];
        x = Math.max(seen.left + pad, Math.min(x, seen.right - w - pad));
        int y = up ? screen[1] - tall - gap : screen[1] + anchor.getHeight() + gap;
        y = Math.max(seen.top + gap, Math.min(y, seen.bottom - tall - gap));
        window.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);
    }

    private int wants(View v) {
        int none = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        if (!(v instanceof LinearLayout)) {
            v.measure(none, none);
            return v.getMeasuredWidth();
        }
        ViewGroup row = (ViewGroup) v;
        int sum = row.getPaddingLeft() + row.getPaddingRight();
        for (int i = 0; i < row.getChildCount(); i++) {
            View child = row.getChildAt(i);
            ViewGroup.MarginLayoutParams p = (ViewGroup.MarginLayoutParams) child.getLayoutParams();
            if (p.width > 0) {
                sum += p.width;
            } else {
                child.measure(none, none);
                sum += child.getMeasuredWidth();
            }
            sum += p.leftMargin + p.rightMargin;
        }
        return sum + Ui.dp(c, 2);
    }
}
