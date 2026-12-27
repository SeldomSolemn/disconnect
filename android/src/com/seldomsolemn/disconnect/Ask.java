package com.seldomsolemn.disconnect;

import android.app.Dialog;
import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.TextView;

/** A question in the middle of the screen, asked before something that cannot be taken back or that stops others. */
final class Ask {
    interface Done {
        /** Returns what is wrong, or null when it is done and the question can go. */
        String check();
    }

    private Ask() {}

    static void confirm(Context c, String title, String text, String yes, boolean danger, Runnable action) {
        show(c, title, text, null, yes, danger, () -> {
            action.run();
            return null;
        });
    }

    interface Picked {
        /** The number of the row that was tapped, or -1 when the question was put away without a choice. Told once. */
        void picked(int index);
    }

    /**
     * Which of several: one row for each, {@code rows[i]} being its name and what tells it from the others (or
     * null). Nothing is chosen for you: Cancel, back and a touch beside it all answer -1.
     */
    static Dialog pick(Context c, String title, String text, String[][] rows, Picked picked) {
        Dialog dialog = new Dialog(c, R.style.Ask);
        LinearLayout box = Ui.column(c);
        box.setBackground(Ui.round(c, Ui.color(c, R.color.surface), 24));
        box.setPadding(Ui.dp(c, 16), Ui.dp(c, 22), Ui.dp(c, 16), Ui.dp(c, 12));
        box.addView(Ui.heading(c, title), Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), Ui.dp(c, 8), 0, Ui.dp(c, 8), 0));
        if (text != null && !text.isEmpty()) {
            TextView words = Ui.text(c, text, 15, R.color.muted);
            words.setMaxLines(6);
            words.setEllipsize(android.text.TextUtils.TruncateAt.END);
            box.addView(words, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), Ui.dp(c, 8), Ui.dp(c, 8), Ui.dp(c, 8), 0));
        }
        int[] chosen = {-1};
        LinearLayout card = Rows.card(c);
        for (int i = 0; i < rows.length; i++) {
            final int index = i;
            Rows.add(card, Rows.action(c, 0, rows[i][0], rows[i].length > 1 ? rows[i][1] : null, false, () -> {
                chosen[0] = index;
                dialog.dismiss();
            }));
        }
        box.addView(card, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(c, 16), 0, 0));
        LinearLayout buttons = Ui.row(c);
        buttons.setGravity(Gravity.END);
        TextView no = Ui.button(c, "Cancel", Ui.QUIET);
        no.setTextColor(Ui.color(c, R.color.text));
        no.setOnClickListener(v -> dialog.dismiss());
        buttons.addView(no);
        box.addView(buttons, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(c, 10), 0, 0));
        android.widget.ScrollView scroll = new android.widget.ScrollView(c); // many rows, or large type in a low window
        scroll.addView(box);
        dialog.setContentView(scroll);
        dialog.setOnDismissListener(d -> picked.picked(chosen[0]));
        Window window = dialog.getWindow();
        if (window != null) window.setLayout(Math.min(c.getResources().getDisplayMetrics().widthPixels - Ui.dp(c, 48), Ui.dp(c, 420)), Ui.WRAP);
        dialog.show();
        return dialog;
    }

    /** {@code inside}: a field between the words and the buttons, or null. */
    static Dialog show(Context c, String title, String text, View inside, String yes, boolean danger, Done done) {
        Dialog dialog = new Dialog(c, R.style.Ask);
        LinearLayout box = Ui.column(c);
        box.setBackground(Ui.round(c, Ui.color(c, R.color.surface), 24));
        box.setPadding(Ui.dp(c, 24), Ui.dp(c, 22), Ui.dp(c, 16), Ui.dp(c, 12));
        box.addView(Ui.heading(c, title), Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, Ui.dp(c, 8), 0));
        if (text != null) box.addView(Ui.text(c, text, 15, R.color.muted), Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(c, 8), Ui.dp(c, 8), 0));
        if (inside != null) box.addView(inside, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(c, 16), Ui.dp(c, 8), 0));
        TextView wrong = Ui.text(c, "", 14, R.color.danger);
        wrong.setVisibility(View.GONE);
        wrong.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        box.addView(wrong, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(c, 8), Ui.dp(c, 8), 0));
        LinearLayout buttons = Ui.row(c);
        buttons.setGravity(Gravity.END);
        TextView no = Ui.button(c, "Cancel", Ui.QUIET);
        no.setTextColor(Ui.color(c, R.color.text));
        no.setOnClickListener(v -> dialog.dismiss());
        buttons.addView(no);
        TextView go = Ui.button(c, yes, danger ? Ui.DANGER : Ui.PRIMARY);
        go.setOnClickListener(v -> {
            String problem = done.check();
            if (problem == null) {
                dialog.dismiss();
                return;
            }
            wrong.setText(problem);
            wrong.setVisibility(View.VISIBLE);
        });
        buttons.addView(go, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), Ui.dp(c, 4), 0, 0, 0));
        box.addView(buttons, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(c, 18), 0, 0));
        android.widget.ScrollView scroll = new android.widget.ScrollView(c); // large type in a low window
        scroll.addView(box);
        dialog.setContentView(scroll);
        Window window = dialog.getWindow();
        if (window != null) window.setLayout(Math.min(c.getResources().getDisplayMetrics().widthPixels - Ui.dp(c, 48), Ui.dp(c, 420)), Ui.WRAP);
        dialog.show();
        return dialog;
    }
}
