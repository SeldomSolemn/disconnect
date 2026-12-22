package local.qwenchat;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.format.DateUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

/** The panels that slide up from the bottom: model, chat options, settings. */
final class Sheets {
    private Sheets() {}

    private static final int TEXT = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;
    private static final int LONG_TEXT = TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
    private static final int PASSWORD = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;

    /** Returns the column to fill; call show() on the dialog stored in its tag. */
    static LinearLayout sheet(Context c, String heading) {
        Dialog dialog = new Dialog(c, R.style.Sheet);
        ScrollView scroll = new ScrollView(c);
        LinearLayout box = Ui.column(c);
        box.setPadding(Ui.dp(c, 20), Ui.dp(c, 10), Ui.dp(c, 20), Ui.dp(c, 22));
        scroll.addView(box);
        LinearLayout head = Ui.row(c);
        head.addView(Ui.heading(c, heading), Ui.lp(0, Ui.WRAP, 1));
        ImageView close = Ui.iconButton(c, R.drawable.ic_close, "Close");
        close.setOnClickListener(v -> dialog.dismiss());
        head.addView(close);
        box.addView(head, Ui.lp(Ui.MATCH, Ui.WRAP));
        dialog.setContentView(scroll);
        dialog.setCanceledOnTouchOutside(true);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(Ui.MATCH, Ui.WRAP);
            window.setGravity(Gravity.BOTTOM);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        }
        box.setTag(dialog);
        return box;
    }

    static Dialog dialog(LinearLayout box) {
        return (Dialog) box.getTag();
    }

    private static LinearLayout.LayoutParams gap(Context c, int topDp) {
        return Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(c, topDp), 0, 0);
    }

    private static void enable(View view, boolean on) {
        view.setEnabled(on);
        view.setAlpha(on ? 1f : 0.45f);
    }

    private static CharSequence twoLines(Context c, String first, String second) {
        if (second == null || second.isEmpty()) return first;
        SpannableString s = new SpannableString(first + "\n" + second);
        s.setSpan(new RelativeSizeSpan(0.82f), first.length(), s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        s.setSpan(new ForegroundColorSpan(Ui.color(c, R.color.muted)), first.length(), s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        s.setSpan(new StyleSpan(Typeface.NORMAL), first.length(), s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return s;
    }

    /**
     * The words on an option of the model sheet: its name, and under it what it is ({@code info}) and what it
     * takes of the graphics memory ({@code needs} MiB as the server estimates it, 0: not known).
     * {@code room}: MiB that will be free for it once what runs now is stopped, or -1 when that is not
     * known; an option that needs more than that says by how much.
     */
    private static CharSequence option(Context c, String first, String info, long needs, long room) {
        String cost = cost(needs);
        String second = info.isEmpty() ? cost : cost.isEmpty() ? info : info + " · " + cost;
        if (needs <= 0 || room < 0 || needs <= room) return twoLines(c, first, second);
        String over = Ui.count(needs - room) + " MiB more than is free";
        SpannableString s = new SpannableString(first + "\n" + second + " · " + over);
        s.setSpan(new RelativeSizeSpan(0.82f), first.length(), s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        s.setSpan(new StyleSpan(Typeface.NORMAL), first.length(), s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        s.setSpan(new ForegroundColorSpan(Ui.color(c, R.color.muted)), first.length(), s.length() - over.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        s.setSpan(new ForegroundColorSpan(Ui.color(c, R.color.warn)), s.length() - over.length(), s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return s;
    }

    /** MiB of graphics memory the server estimates for a model in a mode ({@code ""}: a model without modes); 0: not known. */
    static long needs(JSONObject model, String mode) {
        JSONObject vram = model == null ? null : model.optJSONObject("vram");
        return vram == null ? 0 : vram.optLong(mode, 0);
    }

    /** "about 14,979 MiB", or nothing when the figure is not known. */
    static String cost(long needs) {
        return needs > 0 ? "about " + Ui.count(needs) + " MiB" : "";
    }

    private static String spoken(long needs) {
        return needs > 0 ? ", about " + Ui.count(needs) + " MiB of graphics memory" : "";
    }

    static String modeInfo(String mode) {
        switch (mode) {
            case "short": return "32k context";
            case "everyday": return "72k context";
            case "desk": return "142k context, the largest; slower on code than everyday";
            case "full": return "128k context, needs the most graphics memory";
            default: return "";
        }
    }

    // ---- model ------------------------------------------------------------------------------------
    /** A tab of the model sheet: a dot that says whether that side's model is loaded, and the side's name. */
    private static LinearLayout tab(Context c, LinearLayout row, String label) {
        LinearLayout tab = Ui.row(c);
        tab.setGravity(Gravity.CENTER);
        tab.setPadding(Ui.dp(c, 10), Ui.dp(c, 9), Ui.dp(c, 10), Ui.dp(c, 9));
        tab.setClickable(true);
        tab.setFocusable(true);
        tab.addView(new View(c), Ui.margins(Ui.lp(Ui.dp(c, 8), Ui.dp(c, 8)), 0, 0, Ui.dp(c, 7), 0));
        TextView name = Ui.text(c, label, 14.5f, R.color.text);
        Ui.singleLine(name);
        tab.addView(name);
        LinearLayout.LayoutParams lp = Ui.lp(0, Ui.WRAP, 1);
        if (row.getChildCount() > 0) lp.leftMargin = Ui.dp(c, 6);
        row.addView(tab, lp);
        return tab;
    }

    /**
     * Paints a tab: filled in the accent when its side answers new messages, outlined in the accent when its panel
     * is shown without answering; the dot filled green when its model is loaded, hollow when not.
     */
    private static void paintTab(Context c, LinearLayout tab, boolean answers, boolean shown, boolean up, String spoken) {
        int accent = Ui.color(c, R.color.accent);
        tab.setBackground(Ui.ripple(c, answers ? Ui.round(c, accent, 10)
                : Ui.round(c, Ui.color(c, R.color.surface2), 10, shown ? accent : Ui.color(c, R.color.border)), 10));
        TextView name = (TextView) tab.getChildAt(1);
        name.setTextColor(Ui.color(c, answers ? R.color.on_accent : R.color.text));
        name.setTypeface(answers || shown ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        int ring = Ui.color(c, answers ? R.color.on_accent : R.color.muted);
        if (up) {
            dot.setColor(Ui.color(c, R.color.ok));
            if (answers) dot.setStroke(Ui.dp(c, 1.5f), ring); // keeps the green apart from the accent around it
        } else {
            dot.setColor(0);
            dot.setStroke(Ui.dp(c, 1.5f), ring);
        }
        tab.getChildAt(0).setBackground(dot);
        tab.setContentDescription(spoken);
        tab.setSelected(shown);
    }

    /** Whether that side can answer new messages now: the phone only with a model file and its engine. */
    private static boolean canAnswer(MainActivity a, boolean phone) {
        return !phone || a.app.phone.available() && a.app.phone.models.active() != null;
    }

    /** The state of the server's model in a word or two, for its tab. */
    private static String deskState(MainActivity a) {
        if (!a.signedIn()) return "not signed in";
        if (!a.serverKnown()) return "not connected";
        String state = a.status.optString("state");
        if ("ready".equals(state)) return a.status.optBoolean("sleeping") ? "asleep" : "loaded";
        if ("starting".equals(state) || "loading".equals(state)) return "starting";
        return "not running";
    }

    /** The state of the phone's model in a word or two, for its tab. */
    private static String phoneState(MainActivity a) {
        Phone phone = a.app.phone;
        if (!phone.available()) return "cannot run a model";
        if (phone.loading != null) return "loading";
        if (phone.loaded()) return "loaded";
        return phone.models.active() == null ? "no model yet" : "not loaded";
    }

    static void model(MainActivity a) {
        LinearLayout box = sheet(a, "Model");
        Dialog dialog = dialog(box);
        // which panel is shown: the side that answers when the sheet opens, then the tab tapped last
        boolean[] onPhone = {a.app.phone.target()};

        LinearLayout tabs = Ui.row(a);
        LinearLayout phoneTab = tab(a, tabs, "This phone");
        LinearLayout deskTab = tab(a, tabs, "Desktop server");
        box.addView(tabs, gap(a, 6));
        LinearLayout hint = Ui.row(a); // shown only when the panel open is not the side that answers
        TextView hintText = Ui.text(a, "", 13, R.color.muted);
        hint.addView(hintText, Ui.lp(0, Ui.WRAP, 1));
        TextView answerHere = Ui.action(a, "Answer here");
        hint.addView(answerHere);
        box.addView(hint, gap(a, 4));

        LinearLayout phone = Ui.column(a); // the model on this phone
        box.addView(phone, gap(a, 8));
        LinearLayout server = Ui.column(a); // the model on the server
        box.addView(server, gap(a, 8));
        TextView line = Ui.text(a, "", 15.5f, R.color.text);
        server.addView(line, gap(a, 4));
        TextView detail = Ui.text(a, "", 13, R.color.muted);
        detail.setVisibility(View.GONE);
        server.addView(detail, gap(a, 2));
        LinearLayout progress = Ui.column(a);
        progress.setVisibility(View.GONE);
        server.addView(progress, gap(a, 8));
        TextView failure = Ui.text(a, "", 13.5f, R.color.danger);
        failure.setVisibility(View.GONE);
        server.addView(failure, gap(a, 8));
        LinearLayout memory = Ui.column(a);
        server.addView(memory, gap(a, 12));
        LinearLayout buttons = Ui.column(a);
        server.addView(buttons, gap(a, 2));
        TextView log = Ui.text(a, "", 11.5f, R.color.muted);
        log.setTypeface(Typeface.MONOSPACE);
        log.setBackground(Ui.round(a, Ui.color(a, R.color.code_bg), 10, Ui.color(a, R.color.border)));
        log.setPadding(Ui.dp(a, 10), Ui.dp(a, 8), Ui.dp(a, 10), Ui.dp(a, 8));
        log.setTextIsSelectable(true);
        log.setVisibility(View.GONE);
        server.addView(log, gap(a, 14));

        // the tabs, the line under them and which panel is visible; changed in place, and only when their state changed
        String[] drawn = {""};
        Runnable header = () -> {
            boolean toPhone = a.app.phone.target(), shownPhone = onPhone[0], phoneCan = canAnswer(a, true);
            String phoneWords = phoneState(a), deskWords = deskState(a);
            String sig = toPhone + "|" + shownPhone + "|" + phoneCan + "|" + phoneWords + "|" + deskWords;
            if (sig.equals(drawn[0])) return;
            drawn[0] = sig;
            paintTab(a, phoneTab, toPhone, shownPhone, "loaded".equals(phoneWords),
                    "This phone, " + phoneWords + (toPhone ? ", answers new messages" : ""));
            paintTab(a, deskTab, !toPhone, !shownPhone, "loaded".equals(deskWords),
                    "Desktop server, " + deskWords + (toPhone ? "" : ", answers new messages"));
            if (shownPhone == toPhone) {
                hint.setVisibility(View.GONE);
            } else {
                hintText.setText(toPhone ? "This phone answers new messages."
                        : shownPhone && !phoneCan && a.app.phone.available() ? "The desktop server answers until there is a model here."
                        : "The desktop server answers new messages.");
                boolean can = shownPhone ? phoneCan : true;
                answerHere.setVisibility(can ? View.VISIBLE : View.GONE);
                answerHere.setContentDescription(shownPhone ? "Let this phone answer new messages" : "Let the desktop server answer new messages");
                hint.setVisibility(View.VISIBLE);
            }
            phone.setVisibility(shownPhone ? View.VISIBLE : View.GONE);
            server.setVisibility(shownPhone ? View.GONE : View.VISIBLE);
        };

        Runnable paint = () -> {
            header.run();
            if (onPhone[0]) {
                PhoneSheet.paint(a, phone);
                return;
            }
            JSONObject st = a.status;
            if (!a.signedIn()) {
                line.setText("Not signed in");
                detail.setVisibility(View.GONE);
                progress.setVisibility(View.GONE);
                failure.setVisibility(View.GONE);
                log.setVisibility(View.GONE);
                memory.removeAllViews();
                buttons.removeAllViews();
                TextView in = Ui.button(a, "Sign in to the server…", Ui.PLAIN);
                in.setOnClickListener(v -> {
                    dialog.dismiss();
                    a.openSetup(null);
                });
                buttons.addView(in, gap(a, 10));
                return;
            }
            if (st == null) {
                line.setText("Asking the server…");
                return;
            }
            String state = st.optString("state");
            JSONObject job = st.optJSONObject("job");
            boolean working = job != null && job.optBoolean("running");
            String mode = Api.str(st, "mode");
            JSONArray models = a.models();
            String active = models == null ? null : Api.str(st, "model");
            String first = "Not running", second = "";
            progress.removeAllViews();
            progress.setVisibility(View.GONE);
            if ("ready".equals(state)) {
                // one line: "Asleep · Muse Glimmer 1.5 · desk (142k)"
                boolean asleep = st.optBoolean("sleeping");
                String label = a.activeModel();
                long context = st.optLong("n_ctx", 0);
                StringBuilder s = new StringBuilder(asleep ? "Asleep" : "Loaded");
                if (label != null) s.append(" · ").append(label);
                if (mode != null) s.append(" · ").append(mode);
                if (context > 0) s.append(" (").append(Ui.shortCount(context)).append(')');
                if (!asleep && st.optBoolean("busy")) s.append(" · answering");
                first = s.toString();
            } else if ("starting".equals(state) && job != null && models != null) {
                first = ("switch".equals(job.optString("action")) ? "Switching to " : "Starting ") + job.optString("label") + "…";
                String phase = MainActivity.switchPhase(job);
                second = Character.toUpperCase(phase.charAt(0)) + phase.substring(1) + " · " + Ui.seconds(job.optDouble("age", 0));
                progress.addView(Ui.bar(a, MainActivity.switchShare(job)));
                progress.setVisibility(View.VISIBLE);
            } else if ("starting".equals(state) && job != null) {
                first = "Starting " + job.optString("mode") + " mode…";
                second = Ui.seconds(job.optDouble("age", 0));
            } else if ("loading".equals(state)) {
                first = "Loading…";
            } else if (working && "stop".equals(job.optString("action"))) {
                first = "Stopping…";
            }
            line.setText(first);
            detail.setText(second);
            detail.setVisibility(second.isEmpty() ? View.GONE : View.VISIBLE);
            String error = job == null || working ? null : Api.str(job, "error");
            if (error != null && !error.isEmpty() && job.optDouble("age", 0) < 600) {
                String back = Api.str(job, "fell_back");
                failure.setText(error + "." + (back != null ? " " + a.modelLabel(back) + " is running again." : ""));
                failure.setVisibility(View.VISIBLE);
            } else {
                failure.setVisibility(View.GONE);
            }

            memory.removeAllViews();
            JSONObject vram = st.optJSONObject("vram");
            if (vram != null && vram.optLong("total", 0) > 0) {
                long used = vram.optLong("used"), total = vram.optLong("total");
                LinearLayout labels = Ui.row(a);
                labels.addView(Ui.text(a, "VRAM", 13, R.color.muted), Ui.lp(0, Ui.WRAP, 1));
                labels.addView(Ui.text(a, Ui.count(used) + " / " + Ui.count(total) + " MiB", 13, R.color.muted));
                labels.setContentDescription("Graphics memory: " + Ui.count(used) + " of " + Ui.count(total) + " MiB used");
                memory.addView(labels);
                memory.addView(Ui.bar(a, used / (float) total), gap(a, 6));
            }

            buttons.removeAllViews();
            if (!st.optBoolean("control")) {
                buttons.addView(Ui.text(a, "Starting and stopping the model from here is turned off.", 13.5f, R.color.muted), gap(a, 10));
            } else {
                // every model under its own name, with the modes that are its own: nothing here starts "a mode" of no model
                boolean up = "ready".equals(state) || "loading".equals(state);
                boolean free = !working && !"loading".equals(state);
                JSONArray modes = models == null ? st.optJSONArray("modes") : null; // one model: its modes are all there is to choose
                // the graphics memory an option can have: what is free now and what the running model gives back.
                // Not known while a model runs whose share the server cannot measure, or while one is being started.
                long room = -1;
                if (vram != null && vram.optLong("total", 0) > 0 && !working && (!up || vram.has("model"))) {
                    room = vram.optLong("total") - vram.optLong("used") + (up ? vram.optLong("model") : 0);
                }
                JSONArray all = st.optJSONArray("models");
                JSONObject only = models == null && all != null ? all.optJSONObject(0) : null; // the one model, for its estimates
                String target = working && !"stop".equals(job.optString("action")) && !"restoring".equals(job.optString("phase"))
                        ? job.optString("model") : null;
                for (int i = 0; models != null && i < models.length(); i++) {
                    JSONObject m = models.optJSONObject(i);
                    if (m == null) continue;
                    String id = m.optString("id"), label = m.optString("label", id);
                    boolean running = up && id.equals(active);
                    LinearLayout head = Ui.row(a);
                    TextView title = Ui.text(a, label, 15, R.color.text);
                    title.setTypeface(Typeface.DEFAULT_BOLD);
                    head.addView(title, Ui.lp(0, Ui.WRAP, 1));
                    String now = id.equals(target) ? "starting…" : !running ? "" : "loading".equals(state) ? "loading…"
                            : st.optBoolean("sleeping") ? "asleep" : "running now";
                    head.addView(Ui.text(a, now, 13, running && "ready".equals(state) ? R.color.ok : R.color.muted));
                    buttons.addView(head, gap(a, 16));
                    JSONArray own = m.optJSONArray("modes");
                    if (own == null || own.length() == 0) {
                        // a model without modes has the one way to run
                        long needs = needs(m, "");
                        TextView button = Ui.button(a, "", Ui.PLAIN);
                        button.setText(option(a, running ? "✓ " + label : (up ? "Switch to " : "Start ") + label, "", needs, running ? -1 : room));
                        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                        enable(button, !running && !working);
                        button.setContentDescription((running ? label + ", running now" : (up ? "Switch to " : "Start ") + label) + spoken(needs));
                        button.setOnClickListener(v -> a.switchModel(id, null));
                        buttons.addView(button, gap(a, 8));
                    }
                    for (int k = 0; own != null && k < own.length(); k++) {
                        String name = own.optString(k);
                        boolean on = running && "ready".equals(state) && name.equals(mode);
                        TextView button = Ui.button(a, "", Ui.PLAIN);
                        long needs = needs(m, name);
                        button.setText(option(a, (on ? "✓ " : "") + name, modeInfo(name), needs, on ? -1 : room));
                        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                        enable(button, !on && free);
                        button.setContentDescription(label + ", " + name + " mode" + (on ? ", running now" : "") + spoken(needs));
                        button.setOnClickListener(v -> a.switchModel(id, name));
                        buttons.addView(button, gap(a, 8));
                    }
                }
                for (int i = 0; modes != null && i < modes.length(); i++) {
                    String name = modes.optString(i);
                    boolean on = "ready".equals(state) && name.equals(mode);
                    TextView button = Ui.button(a, "", Ui.PLAIN);
                    long needs = needs(only, name);
                    button.setText(option(a, (on ? "✓ " : "") + name, on && modeInfo(name).isEmpty() && needs == 0 ? "Running now" : modeInfo(name),
                            needs, on ? -1 : room));
                    button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                    enable(button, !on && free);
                    button.setContentDescription(name + " mode" + (on ? ", running now" : "") + spoken(needs));
                    button.setOnClickListener(v -> a.startModel(name));
                    buttons.addView(button, gap(a, i == 0 ? 12 : 8));
                }
                if ("ready".equals(state) || "loading".equals(state)) {
                    TextView stop = Ui.button(a, "Stop the model", Ui.DANGER);
                    stop.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                    enable(stop, !working);
                    stop.setOnClickListener(v -> a.stopModel());
                    buttons.addView(stop, gap(a, models != null ? 20 : 8));
                }
            }

            String output = job == null ? "" : job.optString("output").trim();
            int code = job == null ? 0 : job.optInt("code", 0);
            boolean show = !output.isEmpty() && (working || code != 0 || job.optDouble("age", 0) < 120);
            log.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) {
                String[] lines = output.split("\n");
                StringBuilder tail = new StringBuilder();
                for (int i = Math.max(0, lines.length - 24); i < lines.length; i++) tail.append(lines[i]).append('\n');
                if (!working && code != 0) tail.append("(the launcher ended with code ").append(code).append(")\n");
                String text = tail.toString().trim();
                if (!text.contentEquals(log.getText())) log.setText(text);
            }
        };

        // A tab always opens its panel, so that a model can be got for the phone before it can answer; it also makes
        // that side answer new messages when it can. Neither side's model is stopped by this.
        phoneTab.setOnClickListener(v -> {
            onPhone[0] = true;
            if (canAnswer(a, true)) a.setTarget(true);
            paint.run();
        });
        deskTab.setOnClickListener(v -> {
            onPhone[0] = false;
            a.setTarget(false);
            paint.run();
        });
        answerHere.setOnClickListener(v -> {
            if (canAnswer(a, onPhone[0])) a.setTarget(onPhone[0]);
            paint.run();
        });

        a.modelSheet = paint;
        // the phone's part: its tab's dot always, its panel while it is shown
        Runnable section = () -> {
            header.run();
            if (onPhone[0]) PhoneSheet.paint(a, phone);
        };
        a.phoneSection = section;
        // how fast the phone's model is writing, while the sheet is open
        Runnable[] tick = new Runnable[1];
        tick[0] = () -> {
            if (a.phoneSection != section) return; // this sheet was closed
            if (a.app.phone.loaded()) section.run();
            box.postDelayed(tick[0], 1000);
        };
        box.postDelayed(tick[0], 1000);
        a.refreshStatus();
        if (a.signedIn()) a.app.phone.models.refresh(null); // the server may have new files, or a checksum it was still working out
        dialog.setOnDismissListener(d -> {
            a.modelSheet = null;
            a.phoneSection = null;
        });
        paint.run();
        a.pollSoon();
        dialog.show();
    }

    // ---- this chat --------------------------------------------------------------------------------
    static void chat(MainActivity a) {
        if (a.chat == null || a.chatId == null) return;
        LinearLayout box = sheet(a, "This chat");
        Dialog dialog = dialog(box);
        String id = a.chatId;

        box.addView(Ui.label(a, "Title"));
        EditText title = Ui.field(a, "Title", TEXT);
        title.setText(a.chat.optString("title"));
        box.addView(title);

        box.addView(Ui.label(a, "Instructions for this chat"));
        EditText system = Ui.field(a, "Leave empty to use the general instructions from Settings", LONG_TEXT);
        system.setMinLines(3);
        system.setMaxLines(8);
        system.setGravity(Gravity.TOP);
        String own = Api.str(a.chat, "system_prompt");
        system.setText(own == null ? "" : own);
        box.addView(system);

        TextView save = Ui.button(a, "Save", Ui.PRIMARY);
        save.setOnClickListener(v -> {
            String prompt = system.getText().toString().trim();
            a.call("PATCH", "/api/chats/" + id, Api.json("title", title.getText().toString(), "system_prompt", prompt.isEmpty() ? null : prompt), result -> {
                if (id.equals(a.chatId)) a.chatChanged(result.optJSONObject("chat"));
                dialog.dismiss();
            }, null);
        });
        box.addView(save, gap(a, 14));

        boolean pinned = a.chat.optBoolean("pinned");
        TextView pin = Ui.button(a, pinned ? "Unpin from the top of the list" : "Pin to the top of the list", Ui.PLAIN);
        pin.setOnClickListener(v -> {
            a.pinChat(id, !pinned);
            dialog.dismiss();
        });
        box.addView(pin, gap(a, 22));
        TextView copy = Ui.button(a, "Copy the whole chat", Ui.PLAIN);
        copy.setOnClickListener(v -> {
            Ui.copy(a, a.chatAsText());
            dialog.dismiss();
        });
        box.addView(copy, gap(a, 8));
        TextView share = Ui.button(a, "Share as text…", Ui.PLAIN);
        share.setOnClickListener(v -> {
            Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, a.chatAsText());
            a.startActivity(Intent.createChooser(send, null));
            dialog.dismiss();
        });
        box.addView(share, gap(a, 8));
        TextView delete = Ui.button(a, "Delete this chat", Ui.DANGER);
        delete.setOnClickListener(v -> a.confirm("Delete this chat? It cannot be brought back.", "Delete", () ->
                a.call("DELETE", "/api/chats/" + id, null, result -> {
                    dialog.dismiss();
                    if (id.equals(a.chatId)) a.newChat();
                    a.refreshChats();
                }, null)));
        box.addView(delete, gap(a, 8));
        dialog.show();
    }

    // ---- tools ------------------------------------------------------------------------------------
    /** What the model may use: in the open chat, or ({@code defaults}) in every new chat. */
    static void tools(MainActivity a, boolean defaults) {
        LinearLayout box = sheet(a, defaults ? "Tools in new chats" : "Tools in this chat");
        Dialog dialog = dialog(box);
        box.addView(Ui.text(a, (defaults ? "What a new chat starts with. Each chat can then be set differently, under its message box."
                : "What the model may use in this chat.")
                + " “Ask first”: every use waits for your yes. “Allow”: it is used without asking. Nothing that is off is used.",
                14, R.color.muted), gap(a, 2));
        LinearLayout rows = Ui.column(a);
        box.addView(rows, gap(a, 4));
        java.util.Set<String> open = new java.util.HashSet<>(); // sources whose tools are listed
        Runnable[] paint = new Runnable[1];
        paint[0] = () -> {
            rows.removeAllViews();
            if (a.sources.length() == 0) rows.addView(Ui.text(a, "Asking the server…", 14.5f, R.color.muted), gap(a, 10));
            JSONObject modes = defaults ? a.toolsDefault : a.currentTools();
            for (int i = 0; i < a.sources.length(); i++) {
                JSONObject source = a.sources.optJSONObject(i);
                if (source == null) continue;
                String key = source.optString("key"), kind = source.optString("kind");
                boolean usable = source.optBoolean("available");
                TextView name = Ui.text(a, "mcp".equals(kind) ? "Tool server: " + source.optString("label") : source.optString("label"), 15.5f, R.color.text);
                name.setTypeface(Typeface.DEFAULT_BOLD);
                rows.addView(name, gap(a, 18));
                String detail = Api.str(source, "detail"), error = Api.str(source, "error");
                if (detail != null) rows.addView(Ui.text(a, detail, 13.5f, R.color.muted), gap(a, 2));
                if (error != null) rows.addView(Ui.text(a, "Not usable right now: " + error, 13.5f, R.color.warn), gap(a, 2));
                JSONArray items = source.optJSONArray("items");
                if (items != null && items.length() > 0) {
                    boolean listed = open.contains(key);
                    String what = "skills".equals(kind) ? "skill" : "tool";
                    TextView count = Ui.action(a, (items.length() == 1 ? "1 " + what : items.length() + " " + what + "s") + (listed ? "  ▴" : "  ▾"));
                    count.setPadding(0, Ui.dp(a, 6), Ui.dp(a, 10), Ui.dp(a, 6));
                    count.setOnClickListener(v -> {
                        if (!open.remove(key)) open.add(key);
                        paint[0].run();
                    });
                    rows.addView(count, Ui.lp(Ui.WRAP, Ui.WRAP));
                    for (int k = 0; listed && k < items.length(); k++) {
                        JSONObject item = items.optJSONObject(k);
                        if (item == null) continue;
                        String note = item.optString("description") + (item.optBoolean("read_only") ? "  (only reads)" : "");
                        rows.addView(Ui.text(a, twoLines(a, item.optString("name"), note.trim()), 14, R.color.text), gap(a, 4));
                    }
                }
                String mode = modes.optString(key);
                String now = "ask".equals(mode) || "allow".equals(mode) ? mode : "off";
                // a skill is only read, so there is nothing to ask about
                String[][] choices = "skills".equals(kind) ? new String[][]{{"off", "Off"}, {"allow", "On"}}
                        : new String[][]{{"off", "Off"}, {"ask", "Ask first"}, {"allow", "Allow"}};
                if ("skills".equals(kind) && "ask".equals(now)) now = "allow";
                LinearLayout pick = Ui.row(a);
                for (String[] choice : choices) {
                    boolean chosen = choice[0].equals(now);
                    TextView option = Ui.text(a, choice[1], 14.5f, chosen ? R.color.on_accent : R.color.text);
                    option.setGravity(Gravity.CENTER);
                    option.setPadding(Ui.dp(a, 10), Ui.dp(a, 9), Ui.dp(a, 10), Ui.dp(a, 9));
                    option.setBackground(Ui.ripple(a, chosen ? Ui.round(a, Ui.color(a, R.color.accent), 10)
                            : Ui.round(a, Ui.color(a, R.color.surface2), 10, Ui.color(a, R.color.border)), 10));
                    if (chosen) option.setTypeface(Typeface.DEFAULT_BOLD);
                    option.setClickable(true);
                    option.setContentDescription(source.optString("label") + ": " + choice[1]);
                    option.setOnClickListener(v -> {
                        if (defaults) a.setToolDefault(key, choice[0], paint[0]);
                        else a.setTool(key, choice[0], paint[0]);
                    });
                    enable(option, usable || !"off".equals(now));
                    LinearLayout.LayoutParams lp = Ui.lp(0, Ui.WRAP, 1);
                    if (pick.getChildCount() > 0) lp.leftMargin = Ui.dp(a, 6);
                    pick.addView(option, lp);
                }
                rows.addView(pick, gap(a, 8));
                if ("location".equals(kind)) {
                    // one choice for all chats: how much of the position the model gets when it is given it
                    rows.addView(Ui.text(a, "What the model is told, in every chat:", 13.5f, R.color.muted), gap(a, 10));
                    LinearLayout how = Ui.row(a);
                    for (String[] choice : new String[][]{{"place", "Nearest town"}, {"exact", "Exact coordinates"}}) {
                        boolean chosen = choice[0].equals(a.locationDetail);
                        TextView option = Ui.text(a, choice[1], 14.5f, chosen ? R.color.on_accent : R.color.text);
                        option.setGravity(Gravity.CENTER);
                        option.setPadding(Ui.dp(a, 10), Ui.dp(a, 9), Ui.dp(a, 10), Ui.dp(a, 9));
                        option.setBackground(Ui.ripple(a, chosen ? Ui.round(a, Ui.color(a, R.color.accent), 10)
                                : Ui.round(a, Ui.color(a, R.color.surface2), 10, Ui.color(a, R.color.border)), 10));
                        if (chosen) option.setTypeface(Typeface.DEFAULT_BOLD);
                        option.setClickable(true);
                        option.setContentDescription("Location detail: " + choice[1]);
                        option.setOnClickListener(v -> a.setLocationDetail(choice[0], paint[0]));
                        LinearLayout.LayoutParams lp = Ui.lp(0, Ui.WRAP, 1);
                        if (how.getChildCount() > 0) lp.leftMargin = Ui.dp(a, 6);
                        how.addView(option, lp);
                    }
                    rows.addView(how, gap(a, 6));
                }
                // single tools of a server that "always" was answered for in this chat
                StringBuilder single = new StringBuilder();
                java.util.List<String> keys = new java.util.ArrayList<>();
                for (java.util.Iterator<String> it = modes.keys(); !defaults && it.hasNext(); ) {
                    String other = it.next();
                    if (!other.startsWith(key + "/")) continue;
                    keys.add(other);
                    single.append(single.length() > 0 ? ", " : "").append(other.substring(key.length() + 1));
                }
                if (!keys.isEmpty() && "ask".equals(now)) {
                    TextView again = Ui.action(a, "Without asking: " + single + "  ·  Ask again");
                    again.setPadding(0, Ui.dp(a, 6), Ui.dp(a, 10), Ui.dp(a, 6));
                    again.setOnClickListener(v -> {
                        JSONObject off = new JSONObject();
                        try {
                            for (String other : keys) off.put(other, "off");
                        } catch (org.json.JSONException ignored) {
                            // texts are always accepted
                        }
                        a.call("PATCH", "/api/chats/" + a.chatId, Api.json("tools", off), result -> {
                            if (result.optJSONObject("chat") != null) a.chat = result.optJSONObject("chat");
                            paint[0].run();
                        }, null);
                    });
                    rows.addView(again, Ui.lp(Ui.WRAP, Ui.WRAP));
                }
            }
        };
        a.toolsSheet = paint[0];
        dialog.setOnDismissListener(d -> a.toolsSheet = null);
        paint[0].run();
        a.loadTools(); // the list may have changed on the server; this also starts tool servers that are not running
        if (!defaults) {
            TextView fresh = Ui.action(a, "Tools in new chats…"); // the name it has in Settings
            fresh.setPadding(0, Ui.dp(a, 8), Ui.dp(a, 10), Ui.dp(a, 8));
            fresh.setOnClickListener(v -> {
                dialog.dismiss();
                tools(a, true);
            });
            box.addView(fresh, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), 0, Ui.dp(a, 18), 0, 0));
        }
        dialog.show();
    }

    // ---- saved prompts ----------------------------------------------------------------------------
    static void prompts(MainActivity a) {
        LinearLayout box = sheet(a, "Saved prompts");
        Dialog dialog = dialog(box);
        box.addView(Ui.text(a, "Type / and the name in the message box to use one. Sending \"/name more text\" puts your text after it.",
                14, R.color.muted), gap(a, 2));
        LinearLayout rows = Ui.column(a);
        box.addView(rows, gap(a, 8));
        Runnable[] paint = new Runnable[1];
        paint[0] = () -> {
            rows.removeAllViews();
            if (a.prompts.length() == 0) rows.addView(Ui.text(a, "Nothing saved yet.", 14.5f, R.color.muted), gap(a, 6));
            for (int i = 0; i < a.prompts.length(); i++) {
                JSONObject p = a.prompts.optJSONObject(i);
                if (p == null) continue;
                String text = p.optString("text").trim();
                int end = text.indexOf('\n');
                String first = end >= 0 ? text.substring(0, end) : text;
                TextView row = Ui.text(a, twoLines(a, "/" + p.optString("name"), first.length() > 80 ? first.substring(0, 80) + "…" : first), 15, R.color.text);
                row.setPadding(Ui.dp(a, 12), Ui.dp(a, 10), Ui.dp(a, 12), Ui.dp(a, 10));
                row.setBackground(Ui.ripple(a, Ui.round(a, Ui.color(a, R.color.surface2), 12, Ui.color(a, R.color.border)), 12));
                row.setClickable(true);
                row.setOnClickListener(v -> editPrompt(a, p.optString("name"), p.optString("text"), paint[0]));
                rows.addView(row, gap(a, 6));
            }
        };
        paint[0].run();
        TextView add = Ui.button(a, "Add a prompt", Ui.PRIMARY);
        add.setOnClickListener(v -> editPrompt(a, null, "", paint[0]));
        box.addView(add, gap(a, 14));
        dialog.show();
    }

    /** {@code oldName} is null for a new prompt. */
    private static void editPrompt(MainActivity a, String oldName, String oldText, Runnable changed) {
        LinearLayout box = sheet(a, oldName == null ? "New prompt" : "/" + oldName);
        Dialog dialog = dialog(box);
        box.addView(Ui.label(a, "Name (what you type after the /)"));
        EditText name = Ui.field(a, "review", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        name.setText(oldName == null ? "" : oldName);
        box.addView(name);
        box.addView(Ui.label(a, "Text"));
        EditText text = Ui.field(a, "What gets put into the message", LONG_TEXT);
        text.setMinLines(4);
        text.setMaxLines(12);
        text.setGravity(Gravity.TOP);
        text.setText(oldText);
        box.addView(text);
        TextView message = Ui.text(a, "", 14, R.color.danger);
        TextView save = Ui.button(a, "Save", Ui.PRIMARY);
        save.setOnClickListener(v -> {
            String newName = name.getText().toString().trim().toLowerCase(java.util.Locale.ROOT);
            if (newName.startsWith("/")) newName = newName.substring(1);
            if (!newName.matches("[a-z0-9][a-z0-9_-]{0,31}")) {
                message.setText("The name is 1 to 32 letters, digits, - or _, without spaces.");
                return;
            }
            if (Commands.isBuiltIn(newName)) {
                message.setText("/" + newName + " is already a command. Pick another name.");
                return;
            }
            if (text.getText().toString().trim().isEmpty()) {
                message.setText("The text is empty.");
                return;
            }
            JSONArray next = without(a.prompts, oldName);
            for (int i = 0; i < next.length(); i++) {
                if (newName.equals(next.optJSONObject(i).optString("name"))) {
                    message.setText("There is already a prompt called /" + newName + ".");
                    return;
                }
            }
            next.put(Api.json("name", newName, "text", text.getText().toString()));
            savePrompts(a, next, dialog, message, changed);
        });
        box.addView(save, gap(a, 14));
        box.addView(message, gap(a, 8));
        if (oldName != null) {
            TextView delete = Ui.button(a, "Delete this prompt", Ui.DANGER);
            delete.setOnClickListener(v -> savePrompts(a, without(a.prompts, oldName), dialog, message, changed));
            box.addView(delete, gap(a, 8));
        }
        dialog.show();
    }

    private static JSONArray without(JSONArray prompts, String name) {
        JSONArray out = new JSONArray();
        for (int i = 0; i < prompts.length(); i++) {
            JSONObject p = prompts.optJSONObject(i);
            if (p != null && !p.optString("name").equals(name)) out.put(p);
        }
        return out;
    }

    private static void savePrompts(MainActivity a, JSONArray next, Dialog dialog, TextView message, Runnable changed) {
        a.call("PATCH", "/api/settings", Api.json("prompts", next), result -> {
            JSONArray saved = result.optJSONArray("prompts");
            a.prompts = saved == null ? next : saved;
            dialog.dismiss();
            changed.run();
        }, failure -> message.setText(failure.getMessage()));
    }

    // ---- settings ---------------------------------------------------------------------------------
    static void settings(MainActivity a) {
        LinearLayout box = sheet(a, "Settings");
        Dialog dialog = dialog(box);

        box.addView(Ui.label(a, "General instructions for the model"));
        EditText system = Ui.field(a, "For example: answer briefly", LONG_TEXT);
        system.setMinLines(3);
        system.setMaxLines(8);
        system.setGravity(Gravity.TOP);
        box.addView(system);
        box.addView(Ui.label(a, "Longest reply, in tokens"));
        EditText longest = Ui.field(a, "16384", InputType.TYPE_CLASS_NUMBER);
        box.addView(longest);
        TextView message = Ui.text(a, "", 14, R.color.muted);
        TextView save = Ui.button(a, "Save instructions and reply length", Ui.PRIMARY); // everything below saves by itself
        save.setOnClickListener(v -> {
            int tokens;
            try {
                tokens = Integer.parseInt(longest.getText().toString().trim());
            } catch (NumberFormatException e) {
                message.setText("Enter a number for the longest reply.");
                return;
            }
            a.call("PATCH", "/api/settings", Api.json("system_prompt", system.getText().toString().trim(), "max_output_tokens", tokens),
                    result -> message.setText("Saved."), failure -> message.setText(failure.getMessage()));
        });
        box.addView(save, gap(a, 14));
        box.addView(message, gap(a, 8));

        box.addView(section(a, "Saved prompts"));
        box.addView(Ui.text(a, "Text you use often. Type / and its name in the message box.", 14, R.color.muted), gap(a, 6));
        TextView manage = Ui.button(a, "Saved prompts…", Ui.PLAIN);
        manage.setOnClickListener(v -> {
            dialog.dismiss();
            prompts(a);
        });
        box.addView(manage, gap(a, 10));

        box.addView(section(a, "Notifications"));
        box.addView(Ui.text(a, "When you leave the app while a reply is being written, a notification says when it is done. "
                + "It comes from the app itself; no outside service is involved.", 14, R.color.muted), gap(a, 6));
        TextView notify = Ui.button(a, "", Ui.PLAIN);
        Runnable paint = () -> notify.setText(a.prefs.notifyReplies() ? "Notify when a reply is done: on" : "Notify when a reply is done: off");
        paint.run();
        notify.setOnClickListener(v -> {
            a.prefs.setNotifyReplies(!a.prefs.notifyReplies());
            if (a.prefs.notifyReplies()) a.notificationsWanted();
            paint.run();
        });
        box.addView(notify, gap(a, 10));

        box.addView(section(a, "Voice"));
        box.addView(Ui.text(a, "Talk to the model with the microphone in the message box, and hear its answer. Hearing and speaking both "
                + "happen on this phone.", 14, R.color.muted), gap(a, 6));
        TextView voice = Ui.button(a, "Voice…", Ui.PLAIN);
        voice.setOnClickListener(v -> {
            dialog.dismiss();
            VoiceSheet.show(a);
        });
        box.addView(voice, gap(a, 10));

        box.addView(section(a, "Assistant panel"));
        box.addView(Ui.text(a, "When this app is the phone's digital assistant, the assistant gesture brings up a small panel over "
                + "whatever is on the screen. A tap beside the panel puts it away; as a bubble, a chat stays at the edge of the screen "
                + "and a tap brings it back. The bubble needs Android's \"Display over other apps\" for this app.", 14, R.color.muted), gap(a, 6));
        TextView role = Ui.button(a, "", Ui.PLAIN);
        TextView bubble = Ui.button(a, "", Ui.PLAIN);
        Runnable paintPanel = () -> {
            Boolean held = assistant(a);
            role.setText(held == null ? "Choose the phone's assistant…" : held ? "Phone assistant: this app" : "Phone assistant: another app. Choose…");
            bubble.setText(!a.prefs.bubble() ? "Tap beside the panel: it closes"
                    : android.provider.Settings.canDrawOverlays(a) ? "Tap beside the panel: the chat stays as a bubble"
                    : "Bubble: not allowed yet. Tap to allow \"Display over other apps\"");
        };
        paintPanel.run();
        role.setOnClickListener(v -> {
            try {
                a.startActivity(new android.content.Intent(android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS));
            } catch (RuntimeException e) {
                try {
                    a.startActivity(new android.content.Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS));
                } catch (RuntimeException e2) {
                    Ui.toast(a, "Android Settings → Apps → Default apps → Digital assistant app");
                }
            }
        });
        bubble.setOnClickListener(v -> {
            boolean permitted = android.provider.Settings.canDrawOverlays(a);
            if (a.prefs.bubble() && permitted) {
                a.prefs.setBubble(false);
                BubbleService.hide(a);
            } else {
                a.prefs.setBubble(true);
                if (!permitted) {
                    try {
                        a.startActivity(new android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                android.net.Uri.parse("package:" + a.getPackageName())));
                    } catch (RuntimeException e) {
                        Ui.toast(a, "Android Settings → Apps → Special app access → Display over other apps");
                    }
                }
            }
            paintPanel.run();
        });
        box.addView(role, gap(a, 10));
        box.addView(bubble, gap(a, 8));
        // back from Android's settings: say what is the case now
        box.getViewTreeObserver().addOnWindowFocusChangeListener(has -> {
            if (has) paintPanel.run();
        });

        box.addView(section(a, "Long conversations"));
        box.addView(Ui.text(a, "What happens when a conversation no longer fits in the model's context window. With notes, the model "
                + "first writes down what matters in the earlier messages and then works from that and the newest messages.",
                14, R.color.muted), gap(a, 6));
        TextView full = Ui.button(a, "", Ui.PLAIN);
        Runnable paintFull = () -> full.setText(a.autoCompact ? "When full: the model writes notes on earlier messages"
                : "When full: the oldest messages are left out");
        paintFull.run();
        full.setOnClickListener(v -> {
            boolean next = !a.autoCompact;
            org.json.JSONObject body = new org.json.JSONObject();
            try {
                body.put("compact", next);
            } catch (org.json.JSONException ignored) {
                // a boolean is always accepted
            }
            a.call("PATCH", "/api/settings", body, result -> {
                a.autoCompact = next;
                paintFull.run();
            }, null);
        });
        box.addView(full, gap(a, 10));

        if (a.sources.length() > 0) {
            box.addView(section(a, "Tools"));
            box.addView(Ui.text(a, "What the model may use (web search, running code, skills, tool servers) is set for each chat, "
                    + "under the message box. A new chat starts with what you choose here.", 14, R.color.muted), gap(a, 6));
            TextView tools = Ui.button(a, "Tools in new chats…", Ui.PLAIN);
            tools.setOnClickListener(v -> {
                dialog.dismiss(); // one sheet at a time, as with the saved prompts
                tools(a, true);
            });
            box.addView(tools, gap(a, 10));
        }

        box.addView(section(a, "Password"));
        EditText current = Ui.field(a, "Current password", PASSWORD);
        box.addView(current, gap(a, 8));
        EditText fresh = Ui.field(a, "New password (12 characters or more)", PASSWORD);
        box.addView(fresh, gap(a, 8));
        LinearLayout devices = Ui.column(a);
        TextView change = Ui.button(a, "Change password", Ui.PLAIN);
        change.setOnClickListener(v -> a.call("POST", "/api/password",
                Api.json("current", current.getText().toString(), "new", fresh.getText().toString()), result -> {
                    current.setText("");
                    fresh.setText("");
                    message.setText("Password changed. Every other device was signed out.");
                    Ui.toast(a, "Password changed.");
                    loadDevices(a, devices);
                }, failure -> Ui.toast(a, failure.getMessage())));
        box.addView(change, gap(a, 10));

        box.addView(section(a, "Signed-in devices"));
        box.addView(devices, gap(a, 4));
        TextView others = Ui.button(a, "Sign out everywhere else", Ui.PLAIN);
        others.setOnClickListener(v -> a.call("POST", "/api/sessions/revoke-others", null, result -> loadDevices(a, devices), null));
        box.addView(others, gap(a, 10));

        box.addView(section(a, "Connection"));
        TextView server = Ui.text(a, a.prefs.server() + (a.prefs.hasClientCert() ? "\nClient certificate: " + a.prefs.clientCertName() : ""), 14.5f, R.color.muted);
        server.setTextIsSelectable(true);
        box.addView(server, gap(a, 6));
        TextView connection = Ui.button(a, "Change the server or certificate", Ui.PLAIN);
        connection.setOnClickListener(v -> {
            dialog.dismiss();
            a.openSetup("Change the address or the certificate, then enter the password.");
        });
        box.addView(connection, gap(a, 10));
        TextView out = Ui.button(a, "Sign out", Ui.DANGER);
        out.setOnClickListener(v -> {
            dialog.dismiss();
            a.signOut();
        });
        box.addView(out, gap(a, 8));
        box.addView(Ui.text(a, "Version " + Version.NAME, 12.5f, R.color.muted), gap(a, 18));

        a.get("/api/me", me -> {
            JSONObject values = me.optJSONObject("settings");
            if (values == null) return;
            system.setText(values.optString("system_prompt"));
            longest.setText(String.valueOf(values.optInt("max_output_tokens", 16384)));
        });
        loadDevices(a, devices);
        dialog.show();
    }

    /** Whether this app is the phone's digital assistant; null where Android does not say. */
    private static Boolean assistant(Context c) {
        if (android.os.Build.VERSION.SDK_INT < 29) return null;
        try {
            // Android 10 and later; called by name so that the app still loads on older versions
            Object roles = c.getSystemService("role");
            return (Boolean) roles.getClass().getMethod("isRoleHeld", String.class).invoke(roles, "android.app.role.ASSISTANT");
        } catch (Exception e) {
            return null;
        }
    }

    private static TextView section(Context c, String name) {
        TextView t = Ui.text(c, name, 15.5f, R.color.text);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, Ui.dp(c, 26), 0, 0);
        return t;
    }

    private static void loadDevices(MainActivity a, LinearLayout devices) {
        a.get("/api/sessions", result -> {
            devices.removeAllViews();
            JSONArray rows = result.optJSONArray("sessions");
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                CharSequence used = DateUtils.getRelativeTimeSpanString((long) (row.optDouble("last_seen") * 1000),
                        System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS);
                String address = row.optString("address");
                String name = describe(row.optString("agent")) + (row.optBoolean("current") ? " (this one)" : "");
                TextView view = Ui.text(a, twoLines(a, name, "last used " + used + " from " + (address.isEmpty() ? "unknown" : address)), 15, R.color.text);
                view.setPadding(0, Ui.dp(a, 8), 0, Ui.dp(a, 2));
                devices.addView(view);
            }
        });
    }

    private static String describe(String agent) {
        if (agent.startsWith("qwen-chat-android")) return "Android app";
        String os = agent.contains("Android") ? "Android" : agent.contains("iPhone") || agent.contains("iPad") ? "iOS"
                : agent.contains("Windows") ? "Windows" : agent.contains("Mac OS") ? "macOS" : agent.contains("Linux") ? "Linux" : "";
        String browser = agent.contains("Firefox/") ? "Firefox" : agent.contains("OPR/") ? "Opera" : agent.contains("Edg/") ? "Edge"
                : agent.contains("Chrome/") ? "Chrome" : agent.contains("Safari/") ? "Safari" : "";
        if (!browser.isEmpty() && !os.isEmpty()) return browser + " on " + os;
        if (!browser.isEmpty() || !os.isEmpty()) return browser + os;
        return agent.isEmpty() ? "Unknown device" : agent.substring(0, Math.min(40, agent.length()));
    }
}
