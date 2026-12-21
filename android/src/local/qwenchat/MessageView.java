package local.qwenchat;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/** One message in the conversation: a bubble for yours, thoughts + formatted text for the model's. */
final class MessageView extends LinearLayout {
    interface Host {
        void edit(Msg message);

        void regenerate();

        /** The answer to the model's request to make call number {@code index} (a web search, a run of code, a tool). */
        void answerSearch(int index, boolean allow, boolean always);
    }

    private static final int CLAMP_LINES = 12;

    final Msg msg;
    String signature = "";
    private final Host host;
    private TextView thinkHead, thinkBody, waiting, note;
    private LinearLayout steps, thinkWrap, actions, searchBox;
    // what the list of calls was last drawn from: it is only drawn again when one of these is another object
    private JSONArray shownCalls;
    private JSONObject shownRunning, shownAsking;
    private int shownCount = -1, shownAsk = -1;
    private final java.util.Set<Integer> openCalls = new java.util.HashSet<>(); // calls whose request and output are shown
    private MarkdownView md;
    private boolean thinkOpen, rendered;
    private String thinkLabel = "Thoughts";
    private CharSequence thoughts = "";

    MessageView(Context c, Msg msg, Host host) {
        super(c);
        this.msg = msg;
        this.host = host;
        setOrientation(VERTICAL);
        if (msg.isUser()) buildUser();
        else buildAssistant();
    }

    // ---- your message -------------------------------------------------------------------------
    private void buildUser() {
        Context c = getContext();
        setGravity(Gravity.END);
        for (int i = 0; i < msg.fileNames.length; i++) {
            TextView file = Ui.text(c, msg.fileNames[i] + "  ·  " + Ui.shortCount(msg.fileChars[i]) + " characters", 13.5f, R.color.text);
            Ui.singleLine(file);
            file.setBackground(Ui.round(c, Ui.color(c, R.color.surface2), 12, Ui.color(c, R.color.border)));
            file.setPadding(Ui.dp(c, 12), Ui.dp(c, 7), Ui.dp(c, 12), Ui.dp(c, 7));
            LayoutParams fileParams = new LayoutParams(Ui.WRAP, Ui.WRAP);
            fileParams.bottomMargin = Ui.dp(c, 4);
            addView(file, fileParams);
        }
        TextView bubble = Ui.text(c, msg.content, 16, R.color.text);
        if (msg.content.trim().isEmpty()) bubble.setVisibility(GONE);
        bubble.setLineSpacing(0, 1.25f);
        bubble.setTextIsSelectable(true);
        bubble.setBackground(Ui.round(c, Ui.color(c, R.color.user_bubble), 18));
        bubble.setPadding(Ui.dp(c, 14), Ui.dp(c, 10), Ui.dp(c, 14), Ui.dp(c, 10));
        bubble.setMaxWidth((int) (Math.min(c.getResources().getDisplayMetrics().widthPixels, Ui.dp(c, 760)) * 0.86f));
        addView(bubble, new LayoutParams(Ui.WRAP, Ui.WRAP));

        LinearLayout row = Ui.row(c);
        int lines = 1;
        for (int i = 0; i < msg.content.length(); i++) if (msg.content.charAt(i) == '\n') lines++;
        if (msg.content.length() > 900 || lines > CLAMP_LINES) {
            bubble.setMaxLines(CLAMP_LINES);
            TextView more = Ui.action(c, "Show all");
            more.setOnClickListener(v -> {
                boolean open = bubble.getMaxLines() > CLAMP_LINES;
                bubble.setMaxLines(open ? CLAMP_LINES : Integer.MAX_VALUE);
                more.setText(open ? "Show all" : "Show less");
            });
            row.addView(more);
        }
        TextView copy = Ui.action(c, "Copy");
        copy.setOnClickListener(v -> Ui.copy(c, msg.content));
        row.addView(copy);
        TextView edit = Ui.action(c, "Edit");
        edit.setOnClickListener(v -> host.edit(msg));
        row.addView(edit);
        addView(row, new LayoutParams(Ui.WRAP, Ui.WRAP));
    }

    // ---- the model's message ------------------------------------------------------------------
    private void buildAssistant() {
        Context c = getContext();
        // the steps of the reply in the order they happen: thoughts, tool calls and, while it is being written,
        // what it waits for. A finished reply keeps the same lines, so nothing moves when it ends.
        steps = Ui.column(c);
        steps.setVisibility(GONE);
        steps.setPadding(0, 0, 0, Ui.dp(c, 4));
        addView(steps, new LayoutParams(Ui.MATCH, Ui.WRAP));

        thinkHead = step(c, "", true);
        thinkHead.setVisibility(GONE);
        thinkHead.setOnClickListener(v -> {
            thinkOpen = !thinkOpen;
            if (thinkOpen) thinkBody.setText(thoughts.toString());
            thinkWrap.setVisibility(thinkOpen ? VISIBLE : GONE);
            paintThinkHead();
        });
        steps.addView(thinkHead, new LayoutParams(Ui.WRAP, Ui.WRAP));
        paintThinkHead();

        thinkWrap = Ui.row(c);
        thinkWrap.setVisibility(GONE);
        View bar = new View(c);
        bar.setBackgroundColor(Ui.color(c, R.color.border));
        thinkWrap.addView(bar, new LayoutParams(Ui.dp(c, 2), Ui.MATCH));
        thinkBody = Ui.text(c, "", 14, R.color.muted);
        thinkBody.setPadding(Ui.dp(c, 12), Ui.dp(c, 2), 0, Ui.dp(c, 2));
        thinkWrap.addView(thinkBody, new LayoutParams(0, Ui.WRAP, 1));
        LayoutParams wrapParams = new LayoutParams(Ui.MATCH, Ui.WRAP);
        wrapParams.bottomMargin = Ui.dp(c, 6);
        steps.addView(thinkWrap, wrapParams);

        searchBox = Ui.column(c);
        searchBox.setVisibility(GONE);
        steps.addView(searchBox, new LayoutParams(Ui.MATCH, Ui.WRAP));

        // only while the reply is being written and nothing above says what is going on ("Starting…")
        waiting = step(c, "", false);
        waiting.setVisibility(GONE);
        steps.addView(waiting, new LayoutParams(Ui.MATCH, Ui.WRAP));

        md = new MarkdownView(c);
        addView(md, new LayoutParams(Ui.MATCH, Ui.WRAP));

        note = Ui.text(c, "", 14, R.color.muted);
        note.setVisibility(GONE);
        note.setPadding(Ui.dp(c, 12), Ui.dp(c, 8), Ui.dp(c, 12), Ui.dp(c, 8));
        LayoutParams noteParams = new LayoutParams(Ui.MATCH, Ui.WRAP);
        noteParams.bottomMargin = Ui.dp(c, 4);
        addView(note, noteParams);

        actions = Ui.row(c);
        addView(actions, new LayoutParams(Ui.MATCH, Ui.WRAP));
    }

    /**
     * One line among the steps of a reply: the thoughts, a tool call, what the reply waits for. They all look
     * alike, so a line that turns into another ("Searching…" into "Searched…") stays where it is.
     */
    private static TextView step(Context c, CharSequence text, boolean opens) {
        TextView line = Ui.text(c, text, 13.5f, R.color.muted);
        line.setPadding(0, Ui.dp(c, 5), Ui.dp(c, 10), Ui.dp(c, 5));
        if (opens) {
            line.setBackground(Ui.ripple(c, null, 8));
            line.setClickable(true);
            line.setFocusable(true);
        }
        return line;
    }

    /** The steps take no room in a reply that has none. */
    private void tidy() {
        boolean any = thinkHead.getVisibility() == VISIBLE || searchBox.getVisibility() == VISIBLE || waiting.getVisibility() == VISIBLE;
        steps.setVisibility(any ? VISIBLE : GONE);
    }

    boolean thoughtsOpen() {
        return thinkOpen;
    }

    /** Carries an open thoughts panel over when the view is rebuilt at the end of a reply. */
    void openThoughts() {
        if (thinkHead == null) return;
        thinkOpen = true;
        thinkWrap.setVisibility(VISIBLE);
    }

    /**
     * The tool calls of this reply, one line each. Of a web search: what was searched and how many
     * sources came back; tapping the line lists the sources. Of other calls: what was run or used;
     * tapping the line shows the request and what came back.
     * {@code running}: the call being made right now, or null. {@code asking}: the call the model
     * wants to make and is waiting to be allowed, or null. Both as the server describes them:
     * {"q", "kind", "label", "detail", "note"}.
     */
    void showSearches(JSONArray searches, JSONObject running) {
        showSearches(searches, running, null, -1, "");
    }

    void showSearches(JSONArray searches, JSONObject running, JSONObject asking, int askIndex, String service) {
        if (searchBox == null) return;
        // asked for with every piece of the reply: a list that is given again as the same objects is drawn already
        if (searches == shownCalls && searches.length() == shownCount && running == shownRunning && asking == shownAsking
                && askIndex == shownAsk) return;
        shownCalls = searches;
        shownCount = searches.length();
        shownRunning = running;
        shownAsking = asking;
        shownAsk = askIndex;
        Context c = getContext();
        searchBox.removeAllViews();
        for (int i = 0; i < searches.length(); i++) {
            JSONObject call = searches.optJSONObject(i);
            if (call == null) continue;
            String kind = call.optString("kind", "web"), label = call.optString("label"), query = call.optString("query");
            JSONArray results = call.optJSONArray("results");
            String error = Api.str(call, "error"), out = Api.str(call, "out"), detail = Api.str(call, "detail");
            int count = results == null ? 0 : results.length();
            boolean more = out != null || detail != null && error == null;
            String text;
            if ("web".equals(kind)) {
                more = false;
                text = error != null ? "Search not done: " + (query.isEmpty() ? "" : "“" + query + "” · ") + error
                        : "Searched the web: “" + query + "” · " + (count == 1 ? "1 source" : count + " sources") + (count > 0 ? "  ▾" : "");
            } else if ("code".equals(kind)) {
                text = error == null ? "Ran " + label + ": " + query : out != null ? "Ran " + label + ": " + error : label + " not run: " + error;
            } else if ("skill".equals(kind)) {
                text = error == null ? "Read the skill “" + query + "”" : "Skill not read: " + error;
            } else if ("location".equals(kind)) {
                text = error == null ? "Told the model where you are" : "Location not given: " + error;
            } else if ("desktop".equals(kind)) {
                // the phone's model put a question to the model on the server
                text = error == null ? "Asked " + label + ": " + query : "Not answered by " + label + ": " + error;
                more = out != null || detail != null;
            } else if ("time".equals(kind)) {
                text = error == null ? "Read the phone's clock" : "Clock not read: " + error;
            } else if ("action".equals(kind)) {
                // done on the phone for the phone's model: the label says what, as it was shown before it was done
                text = error == null ? label : "Not done: " + label + " · " + error;
                more = out != null;
            } else {
                text = error == null ? "Used " + label : out != null ? "Used " + label + ": " + error : label + " not used: " + error;
            }
            final int index = i;
            boolean open = more && openCalls.contains(index);
            TextView line;
            if (more || "web".equals(kind) && error == null && count > 0) {
                line = step(c, text + ("web".equals(kind) ? "" : open ? "  ▴" : "  ▾"), true);
                if ("web".equals(kind)) {
                    line.setOnClickListener(v -> sources(v, results));
                } else {
                    line.setOnClickListener(v -> {
                        if (!openCalls.remove(index)) openCalls.add(index);
                        shownCalls = null; // the same calls, drawn again with this one opened or closed
                        showSearches(searches, running, asking, askIndex, service);
                    });
                }
            } else {
                line = step(c, text, false);
            }
            Ui.singleLine(line);
            searchBox.addView(line, new LayoutParams(Ui.WRAP, Ui.WRAP));
            if (open) {
                if (detail != null) searchBox.addView(block(c, "code".equals(kind) ? "The script" : "desktop".equals(kind) ? "The question" : "What was passed", detail, 0));
                if (out != null) searchBox.addView(block(c, "location".equals(kind) || "action".equals(kind) ? "What the model was told" : "What came back", out, 0));
            }
        }
        if (running != null) {
            String kind = running.optString("kind", "web"), label = running.optString("label"), query = running.optString("q");
            String text = "web".equals(kind) ? "Searching the web: “" + query + "”…" : "code".equals(kind) ? "Running " + label + ": " + query + "…"
                    : "skill".equals(kind) ? "Reading the skill “" + query + "”…"
                    : "desktop".equals(kind) ? "Asking " + label + "…"
                    : "action".equals(kind) ? label + "…"
                    : "location".equals(kind) ? "Finding where you are…" : "Using " + label + "…";
            TextView line = step(c, text, false);
            Ui.singleLine(line);
            searchBox.addView(line, new LayoutParams(Ui.WRAP, Ui.WRAP));
        }
        if (asking != null) searchBox.addView(question(asking, askIndex, service), new LayoutParams(Ui.MATCH, Ui.WRAP));
        searchBox.setVisibility(searchBox.getChildCount() == 0 ? GONE : VISIBLE);
        tidy();
    }

    /** A piece of code, arguments or output, as written. {@code lines}: how many to show before "Show all" (0: all). */
    private static View block(Context c, String title, String text, int lines) {
        LinearLayout wrap = Ui.column(c);
        wrap.setPadding(0, Ui.dp(c, 2), 0, Ui.dp(c, 6));
        if (title != null) {
            TextView head = Ui.text(c, title, 12.5f, R.color.muted);
            head.setPadding(Ui.dp(c, 2), 0, 0, Ui.dp(c, 3));
            wrap.addView(head);
        }
        TextView body = Ui.text(c, text, 12.5f, R.color.text);
        body.setTypeface(android.graphics.Typeface.MONOSPACE);
        body.setTextIsSelectable(true);
        body.setBackground(Ui.round(c, Ui.color(c, R.color.code_bg), 10, Ui.color(c, R.color.border)));
        body.setPadding(Ui.dp(c, 10), Ui.dp(c, 8), Ui.dp(c, 10), Ui.dp(c, 8));
        wrap.addView(body, new LayoutParams(Ui.MATCH, Ui.WRAP));
        int count = 1;
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n') count++;
        if (lines > 0 && (count > lines || text.length() > lines * 60)) {
            body.setMaxLines(lines);
            TextView all = Ui.action(c, "Show all of it");
            all.setOnClickListener(v -> {
                boolean open = body.getMaxLines() > lines;
                body.setMaxLines(open ? lines : Integer.MAX_VALUE);
                all.setText(open ? "Show all of it" : "Show less");
            });
            wrap.addView(all, new LayoutParams(Ui.WRAP, Ui.WRAP));
        }
        return wrap;
    }

    /** The model's request to make a call, with the three answers. Nothing is run or sent anywhere until one is chosen. */
    private View question(JSONObject asking, int index, String service) {
        Context c = getContext();
        String kind = asking.optString("kind", "web"), label = asking.optString("label"), query = asking.optString("q");
        String detail = Api.str(asking, "detail"), said = Api.str(asking, "note");
        LinearLayout card = Ui.column(c);
        card.setBackground(Ui.round(c, Ui.color(c, R.color.surface), 12, Ui.color(c, R.color.border)));
        card.setPadding(Ui.dp(c, 14), Ui.dp(c, 12), Ui.dp(c, 14), Ui.dp(c, 12));
        String head = "web".equals(kind) ? "The model wants to search the web for:"
                : "code".equals(kind) ? "The model wants to run this " + label + " script:"
                : "location".equals(kind) ? "The model wants to know where you are."
                : "desktop".equals(kind) ? "The model on this phone wants to ask " + label + ":"
                : "action".equals(kind) ? "The model on this phone wants to do this:"
                : "The model wants to use " + label + (detail == null ? "." : " with:");
        card.addView(Ui.text(c, head, 13.5f, R.color.muted));
        if ("action".equals(kind)) {
            // exactly what would be done: the time, the place, the number, the words of the message
            TextView what = Ui.text(c, label, 16, R.color.text);
            what.setPadding(0, Ui.dp(c, 4), 0, Ui.dp(c, 4));
            what.setTextIsSelectable(true);
            card.addView(what);
        } else if ("web".equals(kind)) {
            TextView what = Ui.text(c, query, 16, R.color.text);
            what.setPadding(0, Ui.dp(c, 4), 0, Ui.dp(c, 4));
            what.setTextIsSelectable(true);
            card.addView(what);
            if (said == null) said = "If you allow it, these words go to " + (service.isEmpty() ? "the search service" : service) + ".";
        } else if (detail != null) {
            View shown = block(c, null, detail, 14);
            shown.setPadding(0, Ui.dp(c, 6), 0, Ui.dp(c, 4));
            card.addView(shown, new LayoutParams(Ui.MATCH, Ui.WRAP));
        }
        if (said != null) card.addView(Ui.text(c, said, 13, R.color.muted));
        LinearLayout buttons = Ui.row(c);
        buttons.setPadding(0, Ui.dp(c, 10), 0, 0);
        TextView allow = Ui.button(c, "code".equals(kind) ? "Run it" : "Allow", Ui.PRIMARY);
        TextView always = Ui.button(c, "web".equals(kind) || "code".equals(kind) || "location".equals(kind) || "desktop".equals(kind) || "time".equals(kind) || "action".equals(kind) ? "Always in this chat" : "Always for this tool, in this chat", Ui.PLAIN);
        TextView deny = Ui.button(c, "Don't allow", Ui.PLAIN);
        allow.setOnClickListener(v -> host.answerSearch(index, true, false));
        always.setOnClickListener(v -> host.answerSearch(index, true, true));
        deny.setOnClickListener(v -> host.answerSearch(index, false, false));
        LayoutParams gap = new LayoutParams(Ui.WRAP, Ui.WRAP);
        gap.rightMargin = Ui.dp(c, 8);
        buttons.addView(allow, gap);
        buttons.addView(deny, new LayoutParams(gap));
        card.addView(buttons);
        LayoutParams below = new LayoutParams(Ui.WRAP, Ui.WRAP);
        below.topMargin = Ui.dp(c, 8);
        // a call or a message to somebody is asked about every time: there is no "always" to choose
        if (!asking.optBoolean("once")) card.addView(always, below);
        LinearLayout wrap = Ui.column(c);
        wrap.setPadding(0, Ui.dp(c, 4), 0, Ui.dp(c, 4));
        wrap.addView(card, new LayoutParams(Ui.MATCH, Ui.WRAP));
        return wrap;
    }

    /** The pages a search returned; choosing one opens it in the browser. */
    private void sources(View anchor, JSONArray results) {
        Context c = getContext();
        PopupMenu menu = new PopupMenu(c, anchor);
        for (int i = 0; i < results.length(); i++) {
            JSONObject result = results.optJSONObject(i);
            if (result == null) continue;
            String host = Uri.parse(result.optString("url")).getHost();
            String title = result.optString("title");
            if (title.length() > 44) title = title.substring(0, 44) + "…";
            menu.getMenu().add(0, i, i, title + (host == null ? "" : "  ·  " + host));
        }
        menu.setOnMenuItemClickListener(item -> {
            JSONObject result = results.optJSONObject(item.getItemId());
            Uri uri = result == null ? null : Uri.parse(result.optString("url"));
            String scheme = uri == null || uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return true;
            try {
                c.startActivity(new Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (ActivityNotFoundException e) {
                Ui.toast(c, "No app can open that link.");
            }
            return true;
        });
        menu.show();
    }

    private void paintThinkHead() {
        thinkHead.setText(thinkLabel + (thinkOpen ? "  ▴" : "  ▾"));
    }

    /** A finished (or failed, or stopped) reply. {@code last} adds the "Redo" action. */
    void showFinished(boolean last) {
        if (msg.isUser()) return;
        Context c = getContext();
        if (!rendered) {
            md.setMarkdown(msg.content, true);
            rendered = true;
        }
        thoughts = msg.reasoning;
        if (thinkOpen && !msg.reasoning.contentEquals(thinkBody.getText())) thinkBody.setText(msg.reasoning);
        showSearches(msg.searches, null);
        waiting.setVisibility(GONE);
        thinkHead.setVisibility(msg.reasoning.isEmpty() ? GONE : VISIBLE);
        double thinkSeconds = msg.stats.optDouble("think_s", 0);
        thinkLabel = thinkSeconds > 0 ? "Thought for " + Ui.seconds(thinkSeconds) : "Thoughts";
        paintThinkHead();
        tidy();

        String text = null;
        int tone = R.color.muted;
        int dropped = msg.stats.optInt("dropped", 0);
        if ("error".equals(msg.status)) {
            text = msg.error != null ? msg.error : "The reply failed.";
            tone = R.color.danger;
        } else if ("stopped".equals(msg.status)) {
            text = msg.error != null ? msg.error : "Stopped.";
        } else if (msg.stats.optBoolean("steered")) {
            text = "Ended here to answer your next message.";
        } else if (msg.error != null) {
            text = msg.error;
        } else if (dropped > 0) {
            text = "This chat is longer than the model's context: the " + dropped + " oldest messages were left out.";
        }
        note.setVisibility(text == null ? GONE : VISIBLE);
        if (text != null) {
            note.setText(text);
            note.setTextColor(Ui.color(c, tone));
            note.setBackground(Ui.round(c, Ui.color(c, R.color.surface2), 10));
        }

        actions.removeAllViews();
        if (!msg.content.isEmpty()) {
            TextView copy = Ui.action(c, "Copy");
            copy.setPadding(0, Ui.dp(c, 6), Ui.dp(c, 12), Ui.dp(c, 6));
            copy.setOnClickListener(v -> Ui.copy(c, msg.content));
            actions.addView(copy);
        }
        if (last) {
            TextView redo = Ui.action(c, "done".equals(msg.status) ? "Redo" : "Try again");
            redo.setOnClickListener(v -> host.regenerate());
            actions.addView(redo);
        }
        StringBuilder bits = new StringBuilder();
        if ("phone".equals(msg.stats.optString("by"))) { // written by the model on the phone, not by the server's
            String model = msg.stats.optString("model");
            bits.append(model.isEmpty() ? "On this phone" : model + " on this phone");
        } else if ("desktop".equals(msg.stats.optString("by"))) { // the desktop model, asked by the model on the phone
            String model = msg.stats.optString("model");
            bits.append(model.isEmpty() || "The desktop model".equals(model) ? "On the desktop" : model + " on the desktop");
        }
        double speed = msg.stats.optDouble("tok_s", 0);
        long tokens = msg.stats.optLong("completion_tokens", 0);
        double total = msg.stats.optDouble("total_s", 0);
        if (speed > 0) bits.append(bits.length() > 0 ? " · " : "").append(speed < 10 ? String.valueOf(Math.round(speed * 10) / 10.0) : String.valueOf(Math.round(speed))).append(" tok/s");
        if (tokens > 0) bits.append(bits.length() > 0 ? " · " : "").append(Ui.count(tokens)).append(" tokens");
        if (total > 0) bits.append(bits.length() > 0 ? " · " : "").append(Ui.seconds(total));
        if (bits.length() > 0) {
            TextView stats = Ui.text(c, bits, 12.5f, R.color.muted);
            stats.setGravity(Gravity.END);
            actions.addView(stats, new LayoutParams(0, Ui.WRAP, 1));
        }
    }

    // ---- a reply that is still being written ----------------------------------------------------
    void showLive(CharSequence content, CharSequence thoughtsSoFar) {
        thoughts = thoughtsSoFar;
        if (thinkOpen) thinkBody.setText(thoughts.toString());
        note.setVisibility(GONE);
        actions.removeAllViews();
        liveContent(content.toString());
    }

    void liveContent(String content) {
        md.setMarkdown(content, false);
        rendered = false;
    }

    void liveThought(String delta) {
        if (thinkOpen) thinkBody.append(delta);
    }

    /**
     * {@code think}: the label of the thoughts toggle, or null to hide it. {@code text}: what the reply waits for,
     * or "" when a line above (thinking, a call being made) or the answer itself already shows that it is going on.
     */
    void liveLabels(String think, String text) {
        thinkHead.setVisibility(think == null ? GONE : VISIBLE);
        if (think != null && !think.equals(thinkLabel)) {
            thinkLabel = think;
            paintThinkHead();
        }
        waiting.setVisibility(text.isEmpty() ? GONE : VISIBLE);
        if (!text.contentEquals(waiting.getText())) waiting.setText(text);
        tidy();
    }

    /**
     * The reply that was being written here has ended: the view stays and takes the finished reply's
     * signature, so the conversation is not built again under the reader. False when this view shows something else.
     */
    boolean ended(Msg message, String finished) {
        if (message != msg || !"live".equals(signature)) return false;
        signature = finished;
        return true;
    }
}
