package com.seldomsolemn.disconnect;

import android.animation.ValueAnimator;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The list of commands that comes up while a "/" line is typed. It is the upper part of the message box itself: the
 * box grows to hold it and the conversation makes room. Each row says what it does; the command that does it stands
 * at the end. The first row is marked: the Enter key and the send button take it. Back, Escape or a touch on the
 * conversation puts the list away while the text stays; it is offered again at the next part of the command, or when
 * the message box is tapped.
 */
final class SlashMenu {
    private static final float ROW_DP = 48;
    private static final float MOST_ROWS = 5.5f; // a cut-off row at the edge shows that there is more

    private final Context c;
    private final View room;
    private final FrameLayout box;
    private final ScrollView scroll;
    private final LinearLayout inside, rows;
    private final TextView heading;
    private final List<Row> pool = new ArrayList<>();
    private List<Commands.Item> items = new ArrayList<>();
    private int selected;
    private boolean shown;
    private String putAway; // the part of a command at which the list was put away
    private String stage; // the part being typed now: "name", or "arg:<command>"
    private ValueAnimator resize;

    private static final class Row {
        LinearLayout box;
        ImageView icon, check;
        TextView title, hint, command;
    }

    /** {@code room}: the view above the message box, which gives the list its space. */
    SlashMenu(Context c, View room) {
        this.c = c;
        this.room = room;
        box = new FrameLayout(c);
        box.setVisibility(View.GONE);
        inside = Ui.column(c);
        heading = Rows.title(c, "");
        heading.setPadding(Ui.dp(c, 16), Ui.dp(c, 10), Ui.dp(c, 16), Ui.dp(c, 4));
        inside.addView(heading);
        scroll = new ScrollView(c);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        rows = Ui.column(c);
        rows.setPadding(Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 4));
        scroll.addView(rows, new FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP));
        inside.addView(scroll, Ui.lp(Ui.MATCH, 0, 1));
        View line = new View(c);
        line.setBackgroundColor(Ui.color(c, R.color.border));
        inside.addView(line, Ui.lp(Ui.MATCH, Math.max(1, Ui.dp(c, 0.7f))));
        box.addView(inside, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        // the keyboard coming or going changes how much room there is
        room.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            boolean moving = resize != null && resize.isRunning();
            if (shown && !moving && (b - t != ob - ot || r - l != or - ol)) room.post(() -> { if (shown) fit(false); });
        });
    }

    View view() {
        return box;
    }

    boolean shown() {
        return shown;
    }

    private static String stageOf(String text) {
        if (!text.startsWith("/") || text.indexOf('\n') >= 0) return null;
        int space = text.indexOf(' ');
        return space < 0 ? "name" : "arg:" + text.substring(1, space).toLowerCase(Locale.ROOT);
    }

    /** The text in the message box changed, or what can be offered for it did. */
    void update(List<Commands.Item> found, String text) {
        stage = stageOf(text);
        if (stage == null) putAway = null; // no longer a command: the next "/" starts afresh
        boolean show = !found.isEmpty() && stage != null && !stage.equals(putAway);
        if (!show) {
            hide();
            return;
        }
        items = found;
        selected = 0; // what was typed changed what is offered: the best match is on top, and marked
        String about = Commands.heading(stage);
        heading.setText(about);
        heading.setVisibility(about.isEmpty() ? View.GONE : View.VISIBLE);
        for (int i = 0; i < items.size(); i++) {
            Row row = i < pool.size() ? pool.get(i) : add();
            Commands.Item item = items.get(i);
            row.icon.setVisibility(item.icon == 0 ? View.GONE : View.VISIBLE);
            if (item.icon != 0) row.icon.setImageResource(item.icon);
            row.title.setText(item.title);
            row.title.setTextColor(Ui.color(c, item.run == null ? R.color.muted : R.color.text));
            row.hint.setText(item.hint);
            row.hint.setVisibility(item.hint == null || item.hint.isEmpty() ? View.GONE : View.VISIBLE);
            row.command.setText("name".equals(stage) ? item.command : "");
            row.check.setVisibility(item.on ? View.VISIBLE : View.GONE);
            row.box.setVisibility(View.VISIBLE);
            row.box.setContentDescription(item.title + (item.hint == null || item.hint.isEmpty() ? "" : ", " + item.hint) + (item.on ? ", chosen now" : ""));
            int index = i;
            row.box.setOnClickListener(item.run == null ? null : v -> take(index));
            row.box.setClickable(item.run != null);
        }
        for (int i = items.size(); i < pool.size(); i++) pool.get(i).box.setVisibility(View.GONE);
        mark();
        scroll.scrollTo(0, 0);
        shown = true;
        fit(true);
    }

    private Row add() {
        Row row = new Row();
        row.box = Ui.row(c);
        row.box.setPadding(Ui.dp(c, 10), Ui.dp(c, 5), Ui.dp(c, 12), Ui.dp(c, 5));
        row.box.setMinimumHeight(Ui.dp(c, ROW_DP));
        Ui.tappable(row.box);
        row.icon = Ui.icon(c, R.drawable.ic_tools, R.color.muted);
        row.box.addView(row.icon, Ui.margins(Ui.lp(Ui.dp(c, 20), Ui.dp(c, 20)), 0, 0, Ui.dp(c, 14), 0));
        LinearLayout words = Ui.column(c);
        row.title = Ui.text(c, "", 15.5f, R.color.text);
        Ui.singleLine(row.title);
        words.addView(row.title, Ui.lp(Ui.MATCH, Ui.WRAP));
        row.hint = Ui.text(c, "", 13, R.color.muted);
        Ui.singleLine(row.hint);
        words.addView(row.hint, Ui.lp(Ui.MATCH, Ui.WRAP));
        row.box.addView(words, Ui.lp(0, Ui.WRAP, 1));
        row.command = Ui.text(c, "", 13.5f, R.color.muted);
        Ui.singleLine(row.command);
        row.box.addView(row.command, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), Ui.dp(c, 10), 0, 0, 0));
        row.check = Ui.icon(c, R.drawable.ic_check, R.color.accent);
        row.box.addView(row.check, Ui.margins(Ui.lp(Ui.dp(c, 20), Ui.dp(c, 20)), Ui.dp(c, 10), 0, 0, 0));
        rows.addView(row.box, Ui.lp(Ui.MATCH, Ui.WRAP));
        pool.add(row);
        return row;
    }

    private void mark() {
        for (int i = 0; i < items.size() && i < pool.size(); i++) {
            boolean on = i == selected && items.get(i).run != null;
            pool.get(i).box.setBackground(Ui.ripple(c, on ? Ui.round(c, Ui.color(c, R.color.surface2), 14) : null, 14));
        }
    }

    /** Gives the list the height its rows need, up to a few rows and to the room there is. */
    private void fit(boolean animated) {
        int width = ((View) box.getParent()).getWidth();
        if (width <= 0) width = c.getResources().getDisplayMetrics().widthPixels;
        int exact = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), any = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        rows.measure(exact, any);
        heading.measure(exact, any);
        int head = heading.getVisibility() == View.GONE ? 0 : heading.getMeasuredHeight();
        int now = box.getVisibility() == View.VISIBLE ? box.getHeight() : 0;
        int most = Math.round(Ui.dp(c, ROW_DP) * MOST_ROWS) + rows.getPaddingTop();
        if (room.getHeight() > 0) most = Math.min(most, Math.round((room.getHeight() + now) * 0.75f) - head);
        to(Math.min(rows.getMeasuredHeight() + Ui.dp(c, 1), Math.max(most, Ui.dp(c, ROW_DP))) + head, animated);
    }

    private void to(int want, boolean animated) {
        if (resize != null) resize.cancel();
        int from = box.getVisibility() == View.VISIBLE ? box.getLayoutParams().height : 0;
        box.setVisibility(View.VISIBLE);
        if (!animated || !Motion.on() || from == want) {
            height(want);
            return;
        }
        resize = ValueAnimator.ofInt(Math.max(0, from), want);
        resize.setDuration(want == 0 ? 130 : 180);
        resize.setInterpolator(want == 0 ? Motion.MOVE : Motion.ARRIVE);
        resize.addUpdateListener(a -> height((Integer) a.getAnimatedValue()));
        resize.start();
    }

    private void height(int height) {
        ViewGroup.LayoutParams p = box.getLayoutParams();
        box.setVisibility(height == 0 && !shown ? View.GONE : View.VISIBLE);
        if (p.height == height) return;
        p.height = height;
        box.setLayoutParams(p);
    }

    private void hide() {
        if (!shown) return;
        shown = false;
        to(0, true);
    }

    /** The user put the list away. The text stays; the list is not offered again for this part of the command. */
    void dismiss() {
        if (!shown) return;
        putAway = stage;
        hide();
    }

    /** The message box was tapped: a list that was put away is offered again. */
    boolean wanted() {
        if (shown || putAway == null) return false;
        putAway = null;
        return true;
    }

    /** Moves the mark up or down (keys of a real keyboard). */
    void move(int by) {
        if (!shown || items.isEmpty()) return;
        selected = (selected + by + items.size()) % items.size();
        mark();
        View row = pool.get(selected).box;
        if (row.getTop() < scroll.getScrollY()) scroll.smoothScrollTo(0, row.getTop() - rows.getPaddingTop());
        else if (row.getBottom() > scroll.getScrollY() + scroll.getHeight()) scroll.smoothScrollTo(0, row.getBottom() + rows.getPaddingBottom() - scroll.getHeight());
    }

    /** The command of the marked row; null when the list is not up. */
    String marked() {
        return shown && selected < items.size() ? items.get(selected).command : null;
    }

    /** Takes the marked row. False when the list is not up or the row is only a hint. */
    boolean accept() {
        return shown && take(selected);
    }

    private boolean take(int index) {
        if (index < 0 || index >= items.size() || items.get(index).run == null) return false;
        items.get(index).run.run();
        return true;
    }
}
