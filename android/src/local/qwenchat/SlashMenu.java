package local.qwenchat;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Typeface;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The list of commands that comes up while a "/" line is typed. It floats over the conversation,
 * right above the message box, so nothing on the screen moves when it comes or goes. The first
 * row is marked: the Enter key and the send button take it. Back, Escape or a touch beside the
 * list puts it away while the text stays; it is offered again at the next part of the command,
 * or when the message box is tapped.
 */
final class SlashMenu {
    private static final float ROW_DP = 54;
    private static final float MOST_ROWS = 4.6f; // a cut-off row at the edge shows that there is more

    private final Context c;
    private final FrameLayout host;
    private final FrameLayout card;
    private final ScrollView scroll;
    private final LinearLayout rows;
    private final List<Row> pool = new ArrayList<>();
    private List<Commands.Item> items = new ArrayList<>();
    private int selected;
    private boolean shown;
    private String putAway; // the part of a command at which the list was put away
    private String stage; // the part being typed now: "name", or "arg:<command>"
    private ValueAnimator resize;

    private static final class Row {
        LinearLayout box;
        TextView title, hint;
    }

    SlashMenu(Context c, FrameLayout host) {
        this.c = c;
        this.host = host;
        card = new FrameLayout(c);
        card.setBackground(Ui.round(c, Ui.color(c, R.color.surface), 16, Ui.color(c, R.color.border)));
        card.setClipToOutline(true);
        card.setElevation(Ui.dp(c, 8));
        card.setVisibility(View.GONE);
        card.setClickable(true); // a touch between two rows is not a touch on the conversation
        scroll = new ScrollView(c);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        rows = Ui.column(c);
        rows.setPadding(Ui.dp(c, 5), Ui.dp(c, 5), Ui.dp(c, 5), Ui.dp(c, 5));
        scroll.addView(rows, new FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP));
        card.addView(scroll, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        host.addView(card, new FrameLayout.LayoutParams(Ui.MATCH, 0, Gravity.BOTTOM));
        // the keyboard coming or going changes how much room there is
        host.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (shown && (b - t != ob - ot || r - l != or - ol)) host.post(() -> { if (shown) fit(false); });
        });
    }

    /** Left and right edges, in step with the message box below. */
    void setSides(int left, int right) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        lp.setMargins(left, Ui.dp(c, 8), right, Ui.dp(c, 2));
        card.setLayoutParams(lp);
    }

    boolean shown() {
        return shown;
    }

    /** Whether a touch at this place of the screen is on the list. */
    boolean covers(MotionEvent e) {
        if (!shown) return false;
        int[] at = new int[2];
        card.getLocationOnScreen(at);
        return e.getRawX() >= at[0] && e.getRawX() < at[0] + card.getWidth() && e.getRawY() >= at[1] && e.getRawY() < at[1] + card.getHeight();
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
        String typed = text.toLowerCase(Locale.ROOT);
        for (int i = 0; i < items.size(); i++) {
            Row row = i < pool.size() ? pool.get(i) : add();
            Commands.Item item = items.get(i);
            SpannableString title = new SpannableString(item.title);
            if (item.title.toLowerCase(Locale.ROOT).startsWith(typed) && typed.length() > 1) {
                title.setSpan(new ForegroundColorSpan(Ui.color(c, R.color.accent)), 0, typed.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            row.title.setText(title);
            row.title.setTextColor(Ui.color(c, item.run == null ? R.color.muted : R.color.text));
            row.hint.setText(item.hint);
            row.hint.setVisibility(item.hint == null || item.hint.isEmpty() ? View.GONE : View.VISIBLE);
            row.box.setVisibility(View.VISIBLE);
            row.box.setContentDescription(item.title + ". " + item.hint);
            int index = i;
            row.box.setOnClickListener(item.run == null ? null : v -> take(index));
            row.box.setClickable(item.run != null);
        }
        for (int i = items.size(); i < pool.size(); i++) pool.get(i).box.setVisibility(View.GONE);
        mark();
        scroll.scrollTo(0, 0);
        if (shown) {
            fit(true);
            return;
        }
        shown = true;
        fit(false);
        card.animate().cancel();
        card.setVisibility(View.VISIBLE);
        card.setAlpha(0f);
        card.setTranslationY(Ui.dp(c, 12));
        card.animate().alpha(1f).translationY(0).setDuration(170).setInterpolator(new DecelerateInterpolator(1.6f)).withEndAction(null).start();
    }

    private Row add() {
        Row row = new Row();
        row.box = Ui.column(c);
        row.box.setPadding(Ui.dp(c, 12), Ui.dp(c, 8), Ui.dp(c, 12), Ui.dp(c, 8));
        row.box.setMinimumHeight(Ui.dp(c, ROW_DP));
        row.box.setGravity(Gravity.CENTER_VERTICAL);
        row.title = Ui.text(c, "", 15.5f, R.color.text);
        row.title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        Ui.singleLine(row.title);
        row.box.addView(row.title, Ui.lp(Ui.MATCH, Ui.WRAP));
        row.hint = Ui.text(c, "", 13.5f, R.color.muted);
        Ui.singleLine(row.hint);
        row.box.addView(row.hint, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(c, 1), 0, 0));
        rows.addView(row.box, Ui.lp(Ui.MATCH, Ui.WRAP));
        pool.add(row);
        return row;
    }

    private void mark() {
        for (int i = 0; i < items.size() && i < pool.size(); i++) {
            boolean on = i == selected && items.get(i).run != null;
            pool.get(i).box.setBackground(Ui.ripple(c, on ? Ui.round(c, Ui.color(c, R.color.surface2), 11) : null, 11));
        }
    }

    /** Gives the list the height its rows need, up to a few rows and to the room there is. */
    private void fit(boolean animated) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        int width = host.getWidth() - lp.leftMargin - lp.rightMargin;
        if (width <= 0) width = c.getResources().getDisplayMetrics().widthPixels;
        rows.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int room = host.getHeight() - lp.topMargin - lp.bottomMargin;
        int most = Math.round(Ui.dp(c, ROW_DP) * MOST_ROWS) + rows.getPaddingTop();
        int want = Math.min(rows.getMeasuredHeight(), most);
        if (room > 0) want = Math.min(want, room);
        if (resize != null) resize.cancel();
        int from = card.getHeight();
        if (!animated || from <= 0 || from == want || card.getVisibility() != View.VISIBLE) {
            if (lp.height != want) {
                lp.height = want;
                card.setLayoutParams(lp);
            }
            return;
        }
        resize = ValueAnimator.ofInt(from, want);
        resize.setDuration(140);
        resize.setInterpolator(new DecelerateInterpolator(1.4f));
        resize.addUpdateListener(a -> {
            ViewGroup.LayoutParams now = card.getLayoutParams();
            now.height = (Integer) a.getAnimatedValue();
            card.setLayoutParams(now);
        });
        resize.start();
    }

    private void hide() {
        if (!shown) return;
        shown = false;
        if (resize != null) resize.cancel();
        card.animate().cancel();
        card.animate().alpha(0f).translationY(Ui.dp(c, 8)).setDuration(110).setInterpolator(new DecelerateInterpolator())
                .withEndAction(() -> { if (!shown) card.setVisibility(View.GONE); }).start();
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
        View box = pool.get(selected).box;
        if (box.getTop() < scroll.getScrollY()) scroll.smoothScrollTo(0, box.getTop() - rows.getPaddingTop());
        else if (box.getBottom() > scroll.getScrollY() + scroll.getHeight()) scroll.smoothScrollTo(0, box.getBottom() + rows.getPaddingBottom() - scroll.getHeight());
    }

    /** What the marked row would put in the message box; null when the list is not up. */
    String marked() {
        return shown && selected < items.size() ? items.get(selected).title : null;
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
