package com.seldomsolemn.disconnect;

import android.app.Dialog;
import android.content.Context;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Settings, Memory: everything the app remembers about you, to read, change and delete. Plain on purpose; what
 * matters here is that nothing is out of sight.
 *
 * <ul>
 * <li>the core block: a short text of yours that every chat and every call is given, shown with the words the
 * model reads before it;</li>
 * <li>what the model proposed after a conversation, each waiting for you to say yes or no;</li>
 * <li>the facts you wrote or approved, with where they came from.</li>
 * </ul>
 *
 * It all lives on your own server (GET /api/memory and the routes under it). A phone with no server has the core
 * block only, kept on the phone ({@link MemoryStore}).
 */
final class MemorySheet {
    private static final int LONG_TEXT = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;

    private MemorySheet() {}

    static void show(MainActivity a) {
        LinearLayout box = Sheets.sheet(a, "Memory");
        Dialog dialog = Sheets.dialog(box);
        LinearLayout body = Ui.column(a);
        box.addView(body, Rows.gap(a, 0));
        if (a.signedIn()) load(a, body);
        else onPhone(a, body);
        dialog.show();
    }

    /** The notes that went with one message, word for word as the model read them. */
    static void attached(Context c, JSONArray memory) {
        LinearLayout box = Sheets.sheet(c, "From memory");
        box.addView(Ui.text(c, "These notes were put after your message for the model to read. You approved or wrote each of them; "
                + "Settings, Memory has them all.", 14, R.color.muted), Rows.gap(c, 0));
        LinearLayout card = Rows.card(c);
        for (int i = 0; i < memory.length(); i++) {
            JSONObject one = memory.optJSONObject(i);
            if (one != null) Rows.add(card, Rows.row(c, 0, one.optString("text"), null));
        }
        box.addView(card, Rows.gap(c, 12));
        Sheets.dialog(box).show();
    }

    // ---- a phone without a server: the core block alone -------------------------------------------------
    private static void onPhone(MainActivity a, LinearLayout body) {
        body.addView(Ui.text(a, "A short text about you that the model on this phone is given in every chat. It stays on this phone.",
                14, R.color.muted), Rows.gap(a, 0));
        EditText text = coreField(a, body, a.app.memory.coreText());
        TextView save = Ui.button(a, "Save", Ui.PRIMARY);
        save.setOnClickListener(v -> {
            a.app.memory.setLocalCore(text.getText().toString());
            a.app.phone.memoryChanged();
            Ui.toast(a, "Core block saved");
        });
        body.addView(save, Rows.gap(a, 8));
    }

    private static EditText coreField(Context c, LinearLayout body, String now) {
        body.addView(Ui.label(c, "Core block"));
        // the words the model reads before it, so that nothing it is given is out of sight
        body.addView(Ui.text(c, Memory.CORE_HEAD.trim(), 13, R.color.muted), Rows.gap(c, 0));
        EditText text = Ui.field(c, "For example: I'm vegetarian. I live in Lisbon. Keep answers short.", LONG_TEXT);
        text.setMinLines(4);
        text.setMaxLines(12);
        text.setGravity(Gravity.TOP);
        text.setText(now);
        body.addView(text, Rows.gap(c, 6));
        return text;
    }

    // ---- with a server --------------------------------------------------------------------------------
    private static void load(MainActivity a, LinearLayout body) {
        a.call("GET", "/api/memory", null, view -> a.call("GET", "/api/memory/pending", null, pending ->
                a.call("GET", "/api/memory/facts?state=all&limit=500", null, facts -> {
                    paint(a, body, view, pending.optJSONArray("pending"), facts.optJSONArray("facts"));
                    a.app.phone.syncMemory(); // the phone's copy follows what was changed here
                }, null), null), failure -> {
                    body.removeAllViews();
                    body.addView(Ui.text(a, failure.status == 404 ? "Your server is too old to have a memory." : failure.getMessage(),
                            15, R.color.muted), Rows.gap(a, 0));
                });
    }

    private static void paint(MainActivity a, LinearLayout body, JSONObject view, JSONArray pending, JSONArray facts) {
        body.removeAllViews();
        Runnable again = () -> load(a, body);
        JSONObject settings = view.optJSONObject("settings") == null ? new JSONObject() : view.optJSONObject("settings");
        JSONObject core = view.optJSONObject("core") == null ? new JSONObject() : view.optJSONObject("core");
        body.addView(Ui.text(a, "Kept on your own server and nowhere else. Nothing is remembered unless you write it or approve it.",
                14, R.color.muted), Rows.gap(a, 0));

        LinearLayout switches = Rows.card(a);
        Rows.add(switches, Rows.toggle(a, R.drawable.ic_edit, "Core block", "A short text about you that every chat and call is given",
                settings.optBoolean("core", true), on -> set(a, "core", on, again)));
        Rows.add(switches, Rows.toggle(a, R.drawable.ic_note, "Facts", "The few that bear on a message go with it",
                settings.optBoolean("recall", true), on -> set(a, "recall", on, again)));
        Rows.add(switches, Rows.toggle(a, R.drawable.ic_inbox, "Propose facts", "After a chat, the idle model lists what it says about you. You approve each one",
                settings.optBoolean("extract"), on -> set(a, "extract", on, again)));
        if (settings.optBoolean("extract")) {
            Rows.add(switches, Rows.toggle(a, R.drawable.ic_desktop, "Wake the model for that", "Otherwise it is only asked while it is loaded anyway",
                    settings.optBoolean("extract_wake"), on -> set(a, "extract_wake", on, again)));
        }
        body.addView(switches, Rows.gap(a, 12));

        // the core block
        EditText text = coreField(a, body, core.optString("text"));
        String unsent = a.app.memory.unsent();
        if (unsent != null) {
            body.addView(Ui.text(a, "Written on this phone before, and not on the server: " + unsent, 13.5f, R.color.muted), Rows.gap(a, 6));
        }
        TextView message = Ui.text(a, "", 14, R.color.danger);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(message, Rows.gap(a, 6));
        TextView save = Ui.button(a, "Save core block", Ui.PRIMARY);
        save.setOnClickListener(v -> a.call("PATCH", "/api/memory/core",
                Api.json("text", text.getText().toString().trim(), "base_rev", core.optLong("rev")), result -> {
                    if (unsent != null) a.app.memory.dropUnsent();
                    Ui.toast(a, "Core block saved");
                    again.run();
                }, failure -> message.setText(failure.status == 409
                        ? "It was changed on another device in the meantime. Copy your text, close this and open it again."
                        : failure.getMessage())));
        body.addView(save, Rows.gap(a, 2));

        // what waits for a decision
        int waiting = pending == null ? 0 : pending.length();
        if (waiting > 0) {
            body.addView(Rows.title(a, "Waiting for your approval (" + waiting + ")"), Rows.gap(a, 20));
            LinearLayout card = Rows.card(a);
            for (int i = 0; i < waiting; i++) {
                JSONObject item = pending.optJSONObject(i);
                if (item != null) Rows.add(card, proposal(a, item, again));
            }
            body.addView(card, Rows.gap(a, 6));
        }

        // the facts
        int count = facts == null ? 0 : facts.length();
        body.addView(Rows.title(a, count == 0 ? "Facts" : "Facts (" + count + ")"), Rows.gap(a, 20));
        LinearLayout card = Rows.card(a);
        for (int i = 0; i < count; i++) {
            JSONObject fact = facts.optJSONObject(i);
            if (fact != null && !"replaced".equals(fact.optString("state"))) Rows.add(card, fact(a, fact, again));
        }
        if (card.getChildCount() > 0) body.addView(card, Rows.gap(a, 6));
        else body.addView(Ui.text(a, "None yet. Add one here, or turn on \"Propose facts\" and approve what the model finds.", 14, R.color.muted), Rows.gap(a, 6));
        TextView add = Ui.button(a, "Add a fact", Ui.PLAIN);
        add.setOnClickListener(v -> write(a, null, again));
        body.addView(add, Rows.gap(a, 10));

        LinearLayout danger = Rows.card(a);
        Rows.add(danger, Rows.action(a, R.drawable.ic_delete, "Delete all memory", "The core block, every fact, and what waits for approval", true,
                () -> a.confirm("Delete all memory?", "The core block with its earlier versions, every fact and every proposal are deleted from your server. Your chats stay.",
                        "Delete", true, () -> a.call("POST", "/api/memory/wipe", Api.json("confirm", "wipe"), result -> again.run(), null))));
        body.addView(danger, Rows.gap(a, 20));
    }

    private static void set(MainActivity a, String key, boolean on, Runnable again) {
        a.call("PATCH", "/api/memory", Api.json(key, on), result -> again.run(), failure -> {
            a.fail(failure);
            again.run();
        });
    }

    private static String day(double seconds) {
        return new SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(new Date((long) (seconds * 1000)));
    }

    private static LinearLayout proposal(MainActivity a, JSONObject item, Runnable again) {
        String op = item.optString("op");
        JSONObject target = item.optJSONObject("target_fact");
        String was = target == null ? "" : target.optString("text");
        String title = "end".equals(op) ? "No longer true: " + was : item.optString("text");
        StringBuilder sub = new StringBuilder();
        if ("update".equals(op) && !was.isEmpty()) sub.append("Replaces: ").append(was).append('\n');
        String quote = Api.str(item, "quote");
        if (quote != null && !quote.isEmpty()) sub.append(item.optBoolean("quote_found") ? "You wrote: “" : "Not found in your words: “").append(quote).append("”");
        String from = Api.str(item, "source_title");
        if (from != null && !from.isEmpty()) sub.append(sub.length() > 0 ? "\n" : "").append("In: ").append(from);
        String path = "/api/memory/pending/" + item.optLong("id");
        LinearLayout[] row = new LinearLayout[1];
        row[0] = Rows.link(a, 0, title, sub, null, () -> {
            Menu menu = new Menu(a).add(R.drawable.ic_check, "end".equals(op) ? "Yes, it is over" : "Remember", false,
                    () -> a.call("POST", path, Api.json("action", "approve"), result -> again.run(), null));
            if (!"end".equals(op)) {
                menu.add(R.drawable.ic_edit, "Add to the core block", false,
                        () -> a.call("POST", path, Api.json("action", "approve", "to", "core"), result -> again.run(), null));
            }
            menu.add(R.drawable.ic_close, "end".equals(op) ? "No, leave it" : "Don't remember", true,
                    () -> a.call("POST", path, Api.json("action", "reject"), result -> again.run(), null));
            menu.show(row[0], true);
        });
        return row[0];
    }

    private static LinearLayout fact(MainActivity a, JSONObject fact, Runnable again) {
        boolean past = "past".equals(fact.optString("state"));
        StringBuilder sub = new StringBuilder();
        if (!fact.isNull("valid_from")) sub.append("Since ").append(day(fact.optDouble("valid_from")));
        if (!fact.isNull("valid_to")) sub.append(sub.length() > 0 ? ", until " : "Until ").append(day(fact.optDouble("valid_to")));
        String from = Api.str(fact, "source_title");
        String origin = fact.isNull("source_chat") ? "Written by you" : from == null ? "From a chat that was deleted" : "From: " + from;
        sub.append(sub.length() > 0 ? "\n" : "").append(origin);
        String path = "/api/memory/facts/" + fact.optLong("id");
        LinearLayout[] row = new LinearLayout[1];
        row[0] = Rows.link(a, 0, fact.optString("text"), sub, past ? "Past" : null, () -> {
            Menu menu = new Menu(a).add(R.drawable.ic_edit, "Change the wording", false, () -> write(a, fact, again));
            if (!past) {
                menu.add(R.drawable.ic_clock, "No longer true", false, () -> a.call("PATCH", path,
                        Api.json("valid_to", System.currentTimeMillis() / 1000.0), result -> again.run(), null));
            }
            menu.add(R.drawable.ic_delete, "Delete", true, () -> a.confirm("Delete this fact?", "It is deleted from your server, with its earlier wordings.",
                    "Delete", true, () -> a.call("DELETE", path, null, result -> again.run(), null)));
            menu.show(row[0], true);
        });
        return row[0];
    }

    /** {@code fact} is null for a new one. */
    private static void write(MainActivity a, JSONObject fact, Runnable changed) {
        LinearLayout box = Sheets.sheet(a, fact == null ? "Add a fact" : "Change the wording");
        Dialog dialog = Sheets.dialog(box);
        EditText text = Ui.field(a, "One sentence, for example: User has a dog named Biscuit.", LONG_TEXT);
        text.setMinLines(2);
        text.setGravity(Gravity.TOP);
        if (fact != null) text.setText(fact.optString("text"));
        box.addView(text, Rows.gap(a, 4));
        TextView message = Ui.text(a, "", 14, R.color.danger);
        box.addView(message, Rows.gap(a, 8));
        TextView save = Ui.button(a, "Save", Ui.PRIMARY);
        save.setOnClickListener(v -> a.call(fact == null ? "POST" : "PATCH", "/api/memory/facts" + (fact == null ? "" : "/" + fact.optLong("id")),
                Api.json("text", text.getText().toString().trim()), result -> {
                    dialog.dismiss();
                    changed.run();
                }, failure -> message.setText(failure.getMessage())));
        box.addView(save, Rows.gap(a, 8));
        dialog.show();
    }
}
