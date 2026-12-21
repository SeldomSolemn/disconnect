package local.qwenchat;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/** The sheet behind the context figure under the message box: what fills the model's window, part by part. */
final class ContextSheet {
    private ContextSheet() {}

    /** The bar: one stretch per part, in the order of the list below it. */
    private static final class Bar extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path clip = new Path();
        private final RectF box = new RectF();
        private long[] sizes = {};
        private int[] colors = {};
        private long total = 1;

        Bar(Context c) {
            super(c);
        }

        void set(long[] sizes, int[] colors, long total) {
            this.sizes = sizes;
            this.colors = colors;
            this.total = Math.max(1, total);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            box.set(0, 0, w, h);
            clip.reset();
            clip.addRoundRect(box, h / 2, h / 2, Path.Direction.CW);
            canvas.save();
            canvas.clipPath(clip);
            paint.setColor(Ui.color(getContext(), R.color.surface2));
            canvas.drawRect(box, paint);
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            float at = 0;
            for (int i = 0; i < sizes.length; i++) {
                float len = w * Math.min(1f, sizes[i] / (float) total);
                if (len <= 0) continue;
                paint.setColor(colors[i]);
                if (rtl) canvas.drawRect(w - at - len, 0, w - at, h, paint);
                else canvas.drawRect(at, 0, at + len, h, paint);
                at += len;
            }
            canvas.restore();
        }
    }

    private static String name(String part) {
        switch (part) {
            case "instructions": return "Instructions";
            case "tool": return "Tool definitions";
            case "notes": return "Notes on earlier messages";
            case "user": return "Your messages";
            case "files": return "Attached files";
            case "replies": return "Replies";
            case "searches": return "Tool calls and results";
            case "thoughts": return "Thoughts of the last reply";
            case "formatting": return "Formatting";
            default: return part;
        }
    }

    private static int color(Context c, String part) {
        switch (part) {
            case "notes": return Ui.color(c, R.color.part_notes);
            case "user": return Ui.color(c, R.color.hl_fn);
            case "replies": return Ui.color(c, R.color.hl_key);
            case "files": return Ui.color(c, R.color.hl_num);
            case "searches": return Ui.color(c, R.color.hl_type);
            case "thoughts": return Ui.color(c, R.color.hl_str);
            case "reserve": return Ui.color(c, R.color.border);
            case "free": return Ui.color(c, R.color.surface2);
            default: return Ui.color(c, R.color.hl_com);
        }
    }

    private static String share(long tokens, long total) {
        if (total <= 0) return "";
        double percent = 100.0 * tokens / total;
        if (tokens > 0 && percent < 0.1) return "<0.1%";
        return String.format(Locale.US, "%.1f%%", percent);
    }

    private static void row(LinearLayout into, int dot, String name, long tokens, long total) {
        Context c = into.getContext();
        LinearLayout row = Ui.row(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        View mark = new View(c);
        mark.setBackground(Ui.round(c, dot, 5, Ui.color(c, R.color.border)));
        row.addView(mark, Ui.margins(Ui.lp(Ui.dp(c, 10), Ui.dp(c, 10)), 0, 0, Ui.dp(c, 10), 0));
        TextView label = Ui.text(c, name, 15, R.color.text);
        row.addView(label, Ui.lp(0, Ui.WRAP, 1));
        TextView count = Ui.text(c, Ui.count(tokens), 15, R.color.text);
        count.setGravity(Gravity.END);
        row.addView(count, Ui.lp(Ui.WRAP, Ui.WRAP));
        TextView percent = Ui.text(c, share(tokens, total), 15, R.color.muted);
        percent.setGravity(Gravity.END);
        row.addView(percent, Ui.lp(Ui.dp(c, 62), Ui.WRAP));
        into.addView(row, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(c, 9), 0, 0));
    }

    private static TextView note(LinearLayout into, String text) {
        Context c = into.getContext();
        TextView note = Ui.text(c, text, 13.5f, R.color.muted);
        note.setLineSpacing(0, 1.2f);
        into.addView(note, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(c, 10), 0, 0));
        return note;
    }

    static void show(MainActivity a) {
        LinearLayout box = Sheets.sheet(a, "Context window");
        Dialog dialog = Sheets.dialog(box);
        LinearLayout body = Ui.column(a);
        box.addView(body, Ui.lp(Ui.MATCH, Ui.WRAP));
        long window = a.status == null ? 0 : a.status.optLong("n_ctx", 0);
        if (a.chatId == null) {
            fill(body, null, window);
        } else {
            note(body, "Counting…");
            a.call("GET", "/api/chats/" + a.chatId + "/context", null, result -> {
                if (!dialog.isShowing()) return;
                fill(body, result, window);
                actions(a, dialog, body, result);
            }, failure -> {
                if (!dialog.isShowing()) return;
                body.removeAllViews();
                note(body, failure.status == 404 ? "This server does not give the details yet. Update it to see them."
                        : failure.getMessage());
            });
        }
        dialog.show();
    }

    /** What can be done about the window, under the numbers. */
    private static void actions(MainActivity a, Dialog dialog, LinearLayout body, JSONObject ctx) {
        if (ctx.optLong("notes", 0) > 0) {
            TextView read = Ui.button(a, "Read the notes", Ui.PLAIN);
            read.setOnClickListener(v -> {
                dialog.dismiss();
                notes(a);
            });
            body.addView(read, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(a, 12), 0, 0));
        }
        if (ctx.optBoolean("can_compact") && ctx.optLong("n_ctx", 0) > 0) {
            TextView now = Ui.button(a, "Make room now: put earlier messages in notes", Ui.PLAIN);
            now.setOnClickListener(v -> {
                dialog.dismiss();
                a.compact(null);
            });
            body.addView(now, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(a, 8), 0, 0));
        }
    }

    /** The notes the model works from in place of the older messages. */
    static void notes(MainActivity a) {
        JSONObject notes = a.chat == null ? null : a.chat.optJSONObject("compaction");
        if (notes == null) return;
        LinearLayout box = Sheets.sheet(a, "Notes on earlier messages");
        Dialog dialog = Sheets.dialog(box);
        long at = (long) (notes.optDouble("at", 0) * 1000), now = System.currentTimeMillis();
        String when = now - at < 60_000 ? "just now" : android.text.format.DateUtils.getRelativeTimeSpanString(
                at, now, android.text.format.DateUtils.MINUTE_IN_MILLIS).toString().toLowerCase(java.util.Locale.ROOT);
        String focus = Api.str(notes, "focus");
        note(box, "Written by the model " + when + ", in place of " + notes.optLong("messages") + " messages: "
                + Ui.count(notes.optLong("before")) + " → " + Ui.count(notes.optLong("after")) + " tokens in the window"
                + (notes.optDouble("took", 0) > 0 ? ", in " + Ui.seconds(notes.optDouble("took")) + "." : ".")
                + (focus == null ? "" : " Asked to attend to: " + focus));
        MarkdownView text = new MarkdownView(a);
        text.setMarkdown(notes.optString("text"), true);
        box.addView(text, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(a, 12), 0, 0));
        TextView copy = Ui.button(a, "Copy", Ui.PLAIN);
        copy.setOnClickListener(v -> Ui.copy(a, notes.optString("text")));
        box.addView(copy, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(a, 12), 0, 0));
        TextView drop = Ui.button(a, "Drop the notes", Ui.PLAIN);
        drop.setOnClickListener(v -> a.confirm("Drop the notes? The model is then given the messages themselves again, as far as they fit.",
                "Drop", () -> {
                    dialog.dismiss();
                    a.dropNotes();
                }));
        box.addView(drop, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(a, 8), 0, 0));
        dialog.show();
    }

    /** {@code ctx} is null for a chat that does not exist yet. */
    private static void fill(LinearLayout body, JSONObject ctx, long knownWindow) {
        Context c = body.getContext();
        body.removeAllViews();
        long window = ctx == null ? knownWindow : ctx.optLong("n_ctx", 0);
        if (window == 0) window = knownWindow;
        long used = ctx == null ? 0 : ctx.optLong("used", 0);
        JSONArray parts = ctx == null ? new JSONArray() : ctx.optJSONArray("parts");
        if (parts == null) parts = new JSONArray();
        boolean exact = ctx != null && ctx.optBoolean("exact");

        LinearLayout card = Ui.column(c);
        card.setBackground(Ui.round(c, Ui.color(c, R.color.bg), 14, Ui.color(c, R.color.border)));
        card.setPadding(Ui.dp(c, 14), Ui.dp(c, 12), Ui.dp(c, 14), Ui.dp(c, 14));
        LinearLayout head = Ui.row(c);
        TextView title = Ui.text(c, "This chat", 16.5f, R.color.text);
        head.addView(title, Ui.lp(0, Ui.WRAP, 1));
        String percent = window <= 0 ? "" : used > 0 && used * 100 < window ? "under 1% used"
                : Math.min(100, Math.round(100.0 * used / window)) + "% used";
        head.addView(Ui.text(c, percent, 14.5f, R.color.muted));
        card.addView(head, Ui.lp(Ui.MATCH, Ui.WRAP));

        if (window <= 0) {
            note(card, "The model is not running, so the size of its window is not known."
                    + (used > 0 ? " This chat holds about " + Ui.count(used) + " tokens." : ""));
        } else {
            long reserve = ctx == null ? 0 : Math.max(0, Math.min(ctx.optLong("reserve", 0), window - used));
            long free = Math.max(0, window - used - reserve);
            int n = parts.length();
            long[] sizes = new long[n + 1];
            int[] colors = new int[n + 1];
            for (int i = 0; i < n; i++) {
                JSONObject part = parts.optJSONObject(i);
                sizes[i] = part == null ? 0 : part.optLong("tokens", 0);
                colors[i] = color(c, part == null ? "" : part.optString("part"));
            }
            sizes[n] = reserve;
            colors[n] = color(c, "reserve");
            Bar bar = new Bar(c);
            bar.set(sizes, colors, window);
            bar.setContentDescription(percent);
            card.addView(bar, Ui.margins(Ui.lp(Ui.MATCH, Ui.dp(c, 8)), 0, Ui.dp(c, 10), 0, 0));
            TextView sum = Ui.text(c, (exact || used == 0 ? "" : "About ") + Ui.count(used) + " of " + Ui.count(window) + " tokens",
                    13.5f, R.color.muted);
            card.addView(sum, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(c, 8), 0, Ui.dp(c, 4)));
            for (int i = 0; i < n; i++) {
                JSONObject part = parts.optJSONObject(i);
                if (part != null) row(card, colors[i], name(part.optString("part")), sizes[i], window);
            }
            if (reserve > 0) row(card, colors[n], "Kept free for the reply", reserve, window);
            row(card, color(c, "free"), "Free space", free, window);
        }
        body.addView(card, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(c, 6), 0, 0));

        if (ctx == null) {
            note(body, "This chat is empty. The parts are listed here after the first reply.");
            return;
        }
        long leftOut = ctx.optLong("left_out", 0), inNotes = ctx.optLong("notes", 0);
        if (inNotes > 0) {
            note(body, "The model works from notes in place of the " + inNotes + " oldest messages. They are still in the chat.");
        }
        if (leftOut > 0) {
            note(body, (leftOut == 1 ? "The oldest message no longer fits and is" : "The " + leftOut + " oldest messages no longer fit and are")
                    + " left out of what the model reads. They are still in the chat.");
        } else if (window > 0 && ctx.optBoolean("auto_compact", true)) {
            note(body, "When the room for a prompt is used up, the model first writes notes on the earlier messages and then "
                    + "works from those and the newest messages. Every message stays in the chat.");
        } else if (window > 0) {
            note(body, "When the window fills up, the oldest messages are left out of what the model reads. They stay in the chat. "
                    + "Settings can have the model write notes on them instead.");
        }
        boolean thoughts = false;
        for (int i = 0; i < parts.length(); i++) {
            JSONObject part = parts.optJSONObject(i);
            thoughts |= part != null && "thoughts".equals(part.optString("part"));
        }
        if (thoughts) note(body, "Thoughts are not sent again with your next message, so that room comes back.");
        if (!exact && used > 0 && window > 0) note(body, "These sizes are estimates until the reply is finished.");
    }
}
