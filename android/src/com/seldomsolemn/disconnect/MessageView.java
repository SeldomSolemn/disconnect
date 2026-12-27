package com.seldomsolemn.disconnect;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.ProgressBar;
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
    private Step thinkHead, waiting;
    private TextView thinkBody, note;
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
        if (msg.memory.length() > 0) { // what memory put with this message; a tap shows the notes, word for word
            TextView remembered = Ui.action(c, msg.memory.length() == 1 ? "1 note from memory" : msg.memory.length() + " notes from memory");
            remembered.setOnClickListener(v -> MemorySheet.attached(c, msg.memory));
            addView(remembered, new LayoutParams(Ui.WRAP, Ui.WRAP));
        }

        LinearLayout row = Ui.row(c);
        int lines = 1;
        for (int i = 0; i < msg.content.length(); i++) if (msg.content.charAt(i) == '\n') lines++;
        if (msg.content.length() > 900 || lines > CLAMP_LINES) {
            bubble.setMaxLines(CLAMP_LINES);
            TextView more = Ui.action(c, "Show all");
            more.setOnClickListener(v -> {
                boolean open = bubble.getMaxLines() > CLAMP_LINES;
                stay();
                bubble.setMaxLines(open ? CLAMP_LINES : Integer.MAX_VALUE);
                more.setText(open ? "Show all" : "Show less");
            });
            row.addView(more);
        }
        ImageView copy = Ui.quietIcon(c, R.drawable.ic_copy, "Copy message");
        copy.setOnClickListener(v -> Ui.copy(c, msg.content));
        copy.setPadding(Ui.dp(c, 15), Ui.dp(c, 11), Ui.dp(c, 15), Ui.dp(c, 11));
        row.addView(copy, Ui.lp(Ui.dp(c, 48), Ui.dp(c, 40)));
        ImageView edit = Ui.quietIcon(c, R.drawable.ic_edit, "Edit message");
        edit.setOnClickListener(v -> host.edit(msg));
        edit.setPadding(Ui.dp(c, 15), Ui.dp(c, 11), Ui.dp(c, 15), Ui.dp(c, 11));
        row.addView(edit, Ui.lp(Ui.dp(c, 48), Ui.dp(c, 40)));
        LayoutParams rowParams = new LayoutParams(Ui.WRAP, Ui.WRAP);
        rowParams.rightMargin = -Ui.dp(c, 8); // the last icon lines up with the bubble's edge
        addView(row, rowParams);
    }

    /** Something is opened or closed here: it stays where it is on the screen, and what is below it moves. */
    private void stay() {
        for (android.view.ViewParent p = getParent(); p != null; p = p.getParent()) {
            if (!(p instanceof MainActivity.ChatScroll)) continue;
            ((MainActivity.ChatScroll) p).stay();
            break;
        }
        if (getParent() instanceof android.view.ViewGroup) Motion.change((android.view.ViewGroup) getParent());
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

        thinkHead = new Step(c, R.drawable.ic_think, "");
        thinkHead.setVisibility(GONE);
        thinkHead.opens(false, () -> {
            stay();
            thinkOpen = !thinkOpen;
            if (thinkOpen) thinkBody.setText(thoughts.toString());
            thinkWrap.setVisibility(thinkOpen ? VISIBLE : GONE);
            paintThinkHead();
        });
        steps.addView(thinkHead, new LayoutParams(Ui.WRAP, Ui.WRAP));
        paintThinkHead();

        thinkWrap = Ui.row(c);
        thinkWrap.setPadding(Ui.dp(c, 8), 0, 0, 0);
        thinkWrap.setVisibility(GONE);
        View bar = new View(c);
        bar.setBackgroundColor(Ui.color(c, R.color.border));
        thinkWrap.addView(bar, new LayoutParams(Ui.dp(c, 2), Ui.MATCH));
        thinkBody = Ui.text(c, "", 14, R.color.muted);
        thinkBody.setPadding(Ui.dp(c, 17), Ui.dp(c, 2), 0, Ui.dp(c, 2));
        thinkBody.setLineSpacing(0, 1.2f);
        thinkBody.setTextIsSelectable(true);
        thinkWrap.addView(thinkBody, new LayoutParams(0, Ui.WRAP, 1));
        LayoutParams wrapParams = new LayoutParams(Ui.MATCH, Ui.WRAP);
        wrapParams.bottomMargin = Ui.dp(c, 6);
        steps.addView(thinkWrap, wrapParams);

        searchBox = Ui.column(c);
        searchBox.setVisibility(GONE);
        steps.addView(searchBox, new LayoutParams(Ui.MATCH, Ui.WRAP));

        // only while the reply is being written and nothing above says what is going on ("Starting…")
        waiting = new Step(c, 0, "");
        waiting.running(true);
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
        actions.setMinimumHeight(Ui.dp(c, 48)); // kept free while the reply is written, so nothing moves when it ends
        addView(actions, new LayoutParams(Ui.MATCH, Ui.WRAP));
    }

    /**
     * One line among the steps of a reply: the thoughts, a tool call, what the reply waits for. They all look alike:
     * a mark for the kind of step (a turning ring while it is going on), what it is, and an arrow when it opens. A
     * line that turns into another ("Searching…" into "Searched…") stays where it is.
     */
    private static final class Step extends LinearLayout {
        private final ImageView icon, arrow;
        private final ProgressBar ring;
        private final TextView text;
        private final boolean marked;

        Step(Context c, int drawable, CharSequence words) {
            super(c);
            setGravity(Gravity.CENTER_VERTICAL);
            setMinimumHeight(Ui.dp(c, 44));
            setPadding(0, Ui.dp(c, 4), Ui.dp(c, 8), Ui.dp(c, 4));
            marked = drawable != 0;
            icon = Ui.icon(c, marked ? drawable : R.drawable.ic_check, R.color.muted);
            icon.setVisibility(marked ? VISIBLE : GONE);
            addView(icon, new LayoutParams(Ui.dp(c, 18), Ui.dp(c, 18)));
            ring = new ProgressBar(c);
            ring.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(Ui.color(c, R.color.accent)));
            ring.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            ring.setVisibility(GONE);
            addView(ring, new LayoutParams(Ui.dp(c, 18), Ui.dp(c, 18)));
            text = Ui.text(c, words, 14, R.color.muted);
            text.setMaxLines(2);
            text.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LayoutParams textParams = new LayoutParams(0, Ui.WRAP, 1);
            textParams.leftMargin = Ui.dp(c, 10);
            addView(text, textParams);
            arrow = Ui.icon(c, R.drawable.ic_expand, R.color.muted);
            arrow.setVisibility(GONE);
            LayoutParams arrowParams = new LayoutParams(Ui.dp(c, 18), Ui.dp(c, 18));
            arrowParams.leftMargin = Ui.dp(c, 4);
            addView(arrow, arrowParams);
        }

        void words(CharSequence words) {
            if (words.toString().contentEquals(text.getText())) return;
            text.setText(words);
            text.requestLayout(); // its width is a share of the row's: the arrow follows the words
        }

        void running(boolean on) {
            ring.setVisibility(on ? VISIBLE : GONE);
            icon.setVisibility(on || !marked ? GONE : VISIBLE);
        }

        void opens(boolean open, Runnable turn) {
            setBackground(Ui.ripple(getContext(), null, 10));
            arrow.setVisibility(VISIBLE);
            turned(open);
            Ui.tappable(this);
            setOnClickListener(v -> turn.run());
        }

        void turned(boolean open) {
            arrow.setRotation(open ? 180 : 0);
            Ui.state(this, open ? "Open" : "Closed");
        }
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
        boolean asked = searchBox.findViewWithTag(asking) == null; // a question that was not here before
        searchBox.removeAllViews();
        for (int i = 0; i < searches.length(); i++) {
            JSONObject call = searches.optJSONObject(i);
            if (call == null) continue;
            String kind = call.optString("kind", "web"), label = call.optString("label"), query = call.optString("query");
            JSONArray results = call.optJSONArray("results");
            String error = Api.str(call, "error"), out = Api.str(call, "out"), detail = Api.str(call, "detail");
            int count = results == null ? 0 : results.length();
            boolean more = out != null || detail != null && error == null;
            boolean web = "web".equals(kind);
            String text;
            if (web) {
                more = error == null && count > 0;
                text = error != null ? "Search failed" + (query.isEmpty() ? "" : " for “" + query + "”") + ": " + error
                        : "Searched “" + query + "” · " + (count == 1 ? "1\u00a0source" : count + "\u00a0sources");
            } else if ("code".equals(kind)) {
                text = error == null ? "Ran " + label + ": " + query : out != null ? "Ran " + label + ": " + error : label + " not run: " + error;
            } else if ("skill".equals(kind)) {
                text = error == null ? "Read the skill “" + query + "”" : "Skill not read: " + error;
            } else if ("location".equals(kind)) {
                text = error == null ? "Shared your location" : "Location not shared: " + error;
            } else if ("desktop".equals(kind)) {
                // the phone's model put a question to the model on the server
                text = error == null ? "Asked " + label + ": " + query : "No answer from " + label + ": " + error;
                more = out != null || detail != null;
            } else if ("time".equals(kind)) {
                text = error == null ? "Read the clock" : "Clock not read: " + error;
            } else if ("action".equals(kind)) {
                // done on the phone for the phone's model: the label says what, as it was shown before it was done
                text = error == null ? label : "Not done: " + label + " · " + error;
                more = out != null;
            } else {
                text = error == null ? "Used " + label : out != null ? "Used " + label + ": " + error : label + " not used: " + error;
            }
            final int index = i;
            boolean open = more && openCalls.contains(index);
            Step line = new Step(c, error != null && out == null ? R.drawable.ic_warning : Sheets.toolIcon(kind), text);
            if (more) line.opens(open, () -> {
                stay();
                if (!openCalls.remove(index)) openCalls.add(index);
                shownCalls = null; // the same calls, drawn again with this one opened or closed
                showSearches(searches, running, asking, askIndex, service);
            });
            searchBox.addView(line, new LayoutParams(Ui.MATCH, Ui.WRAP));
            if (open) {
                LinearLayout under = Ui.column(c); // in line with the words of the step
                under.setPadding(Ui.dp(c, web ? 16 : 28), 0, 0, Ui.dp(c, 6));
                if (web) sources(under, results);
                else if (detail != null) under.addView(block(c, "code".equals(kind) ? "Script" : "desktop".equals(kind) ? "Question" : "Request", detail, 14));
                if (!web && out != null) under.addView(block(c, "Result", out, 14));
                searchBox.addView(under, new LayoutParams(Ui.MATCH, Ui.WRAP));
            }
        }
        if (running != null) {
            String kind = running.optString("kind", "web"), label = running.optString("label"), query = running.optString("q");
            String text = "web".equals(kind) ? "Searching “" + query + "”…" : "code".equals(kind) ? "Running " + label + ": " + query + "…"
                    : "skill".equals(kind) ? "Reading the skill “" + query + "”…"
                    : "desktop".equals(kind) ? "Asking " + label + "…"
                    : "action".equals(kind) ? label + "…"
                    : "location".equals(kind) ? "Finding where you are…" : "Using " + label + "…";
            Step line = new Step(c, Sheets.toolIcon(kind), text);
            line.running(true);
            searchBox.addView(line, new LayoutParams(Ui.MATCH, Ui.WRAP));
        }
        if (asking != null) {
            View question = question(asking, askIndex, service);
            question.setTag(asking);
            searchBox.addView(question, new LayoutParams(Ui.MATCH, Ui.WRAP));
            if (asked) Motion.enter(question);
        }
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
        body.setBackground(Ui.round(c, Ui.color(c, R.color.code_bg), 12, Ui.color(c, R.color.border)));
        body.setPadding(Ui.dp(c, 10), Ui.dp(c, 8), Ui.dp(c, 10), Ui.dp(c, 8));
        wrap.addView(body, new LayoutParams(Ui.MATCH, Ui.WRAP));
        int count = 1;
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n') count++;
        if (lines > 0 && (count > lines || text.length() > lines * 60)) {
            body.setMaxLines(lines);
            TextView all = Ui.action(c, "Show all");
            all.setOnClickListener(v -> {
                boolean open = body.getMaxLines() > lines;
                body.setMaxLines(open ? lines : Integer.MAX_VALUE);
                all.setText(open ? "Show all" : "Show less");
            });
            wrap.addView(all, new LayoutParams(Ui.WRAP, Ui.WRAP));
        }
        return wrap;
    }

    /** The model's request to make a call. Nothing is run or sent anywhere until one of the two buttons is tapped. */
    private View question(JSONObject asking, int index, String service) {
        Context c = getContext();
        String kind = asking.optString("kind", "web"), label = asking.optString("label"), query = asking.optString("q");
        String detail = Api.str(asking, "detail"), said = Api.str(asking, "note");
        LinearLayout card = Ui.column(c);
        card.setBackground(Ui.round(c, Ui.color(c, R.color.surface), 18, Ui.color(c, R.color.border)));
        card.setPadding(Ui.dp(c, 16), Ui.dp(c, 14), Ui.dp(c, 16), Ui.dp(c, 12));
        card.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        String head = "web".equals(kind) ? "Search the web?" : "code".equals(kind) ? "Run this " + label + " script?"
                : "location".equals(kind) ? "Share your location?" : "desktop".equals(kind) ? "Ask " + label + "?"
                : "action".equals(kind) ? "Do this on your phone?" : "Use " + label + "?";
        LinearLayout top = Ui.row(c);
        top.addView(Ui.icon(c, Sheets.toolIcon(kind), R.color.accent), Ui.margins(Ui.lp(Ui.dp(c, 20), Ui.dp(c, 20)), 0, 0, Ui.dp(c, 10), 0));
        TextView title = Ui.text(c, head, 16, R.color.text);
        Ui.medium(title);
        top.addView(title, Ui.lp(0, Ui.WRAP, 1));
        card.addView(top, new LayoutParams(Ui.MATCH, Ui.WRAP));
        if ("action".equals(kind) || "web".equals(kind)) {
            // exactly what would be done or searched for: the time, the number, the words of the message
            TextView what = Ui.text(c, "web".equals(kind) ? query : label, 16, R.color.text);
            what.setPadding(0, Ui.dp(c, 8), 0, 0);
            what.setTextIsSelectable(true);
            card.addView(what);
            if (said == null && "web".equals(kind)) said = "Goes to " + (service.isEmpty() ? "the search service" : service);
        } else if (detail != null) {
            View shown = block(c, null, detail, 14);
            shown.setPadding(0, Ui.dp(c, 10), 0, 0);
            card.addView(shown, new LayoutParams(Ui.MATCH, Ui.WRAP));
        }
        if (said != null) card.addView(Ui.text(c, said, 13.5f, R.color.muted), Rows.gap(c, 6));
        CheckBox always = new CheckBox(c);
        // a call or a message to somebody is asked about every time: there is no "always" to choose
        if (!asking.optBoolean("once")) {
            boolean own = "web".equals(kind) || "code".equals(kind) || "location".equals(kind) || "desktop".equals(kind) || "time".equals(kind) || "action".equals(kind);
            always.setText(own ? "Don't ask again in this chat" : "Don't ask again for this tool in this chat");
            always.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14.5f);
            always.setTextColor(Ui.color(c, R.color.text));
            always.setButtonTintList(new android.content.res.ColorStateList(new int[][]{{android.R.attr.state_checked}, {}},
                    new int[]{Ui.color(c, R.color.accent), Ui.color(c, R.color.muted)}));
            always.setMinHeight(Ui.dp(c, 48));
            always.setPadding(Ui.dp(c, 6), 0, 0, 0);
            card.addView(always, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), -Ui.dp(c, 6), Ui.dp(c, 6), 0, 0));
        }
        LinearLayout buttons = Ui.row(c);
        TextView deny = Ui.button(c, "Don't allow", Ui.PLAIN);
        TextView allow = Ui.button(c, "code".equals(kind) ? "Run" : "Allow", Ui.PRIMARY);
        deny.setOnClickListener(v -> host.answerSearch(index, false, false));
        allow.setOnClickListener(v -> host.answerSearch(index, true, always.isChecked()));
        buttons.addView(deny, Ui.lp(0, Ui.MATCH, 1));
        buttons.addView(allow, Ui.margins(Ui.lp(0, Ui.MATCH, 1), Ui.dp(c, 8), 0, 0, 0));
        card.addView(buttons, Rows.gap(c, asking.optBoolean("once") ? 14 : 4));
        LinearLayout wrap = Ui.column(c);
        wrap.setPadding(0, Ui.dp(c, 4), 0, Ui.dp(c, 6));
        wrap.addView(card, new LayoutParams(Ui.MATCH, Ui.WRAP));
        return wrap;
    }

    /** The pages a search returned; choosing one opens it in the browser. */
    private static void sources(LinearLayout into, JSONArray results) {
        Context c = into.getContext();
        for (int i = 0; i < results.length(); i++) {
            JSONObject result = results.optJSONObject(i);
            if (result == null) continue;
            Uri uri = Uri.parse(result.optString("url"));
            LinearLayout row = Ui.column(c);
            row.setMinimumHeight(Ui.dp(c, 48));
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(Ui.dp(c, 12), Ui.dp(c, 5), Ui.dp(c, 8), Ui.dp(c, 5));
            TextView title = Ui.text(c, result.optString("title"), 14.5f, R.color.text);
            Ui.singleLine(title);
            row.addView(title, new LayoutParams(Ui.MATCH, Ui.WRAP));
            if (uri.getHost() != null) {
                TextView host = Ui.text(c, uri.getHost().replaceFirst("^www\\.", ""), 13, R.color.muted);
                Ui.singleLine(host);
                row.addView(host, new LayoutParams(Ui.MATCH, Ui.WRAP));
            }
            row.setBackground(Ui.ripple(c, null, 10));
            Ui.tappable(row);
            row.setOnClickListener(v -> {
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                if (!scheme.equals("http") && !scheme.equals("https")) return;
                try {
                    c.startActivity(new Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (ActivityNotFoundException e) {
                    Ui.toast(c, "No app can open that link.");
                }
            });
            into.addView(row, new LayoutParams(Ui.MATCH, Ui.WRAP));
        }
    }

    private void paintThinkHead() {
        thinkHead.words(thinkLabel);
        thinkHead.running(thinkLabel.startsWith("Thinking"));
        thinkHead.turned(thinkOpen);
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
            text = "Cut short by your next message.";
        } else if (msg.error != null) {
            text = msg.error;
        } else if (dropped > 0) {
            text = dropped == 1 ? "The oldest message no longer fit and was left out." : "The " + dropped + " oldest messages no longer fit and were left out.";
        }
        note.setVisibility(text == null ? GONE : VISIBLE);
        if (text != null) {
            note.setText(text);
            note.setTextColor(Ui.color(c, tone));
            note.setBackground(Ui.round(c, Ui.color(c, R.color.surface2), 10));
        }

        actions.removeAllViews();
        if (!msg.content.isEmpty()) {
            ImageView copy = Ui.quietIcon(c, R.drawable.ic_copy, "Copy reply");
            copy.setOnClickListener(v -> Ui.copy(c, msg.content));
            copy.setPadding(0, Ui.dp(c, 15), Ui.dp(c, 30), Ui.dp(c, 15)); // in line with the text, and all 48 dp to touch
            actions.addView(copy, Ui.lp(Ui.dp(c, 48), Ui.dp(c, 48)));
        }
        if (last && "done".equals(msg.status)) {
            ImageView redo = Ui.quietIcon(c, R.drawable.ic_redo, "Redo reply");
            redo.setOnClickListener(v -> host.regenerate());
            actions.addView(redo);
        } else if (last) {
            TextView again = Ui.small(c, "Try again", Ui.PLAIN);
            again.setOnClickListener(v -> host.regenerate());
            actions.addView(again);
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
            TextView stats = Ui.text(c, bits, 13, R.color.muted);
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
        if (!text.isEmpty()) waiting.words(text);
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
