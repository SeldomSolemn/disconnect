package com.seldomsolemn.disconnect;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/** The panels that slide up from the bottom: model, tools, saved prompts, settings and what is behind them. */
final class Sheets {
    private Sheets() {}

    private static final List<Dialog> OPEN = new ArrayList<>();
    /** The sheets that are opened now were open before the screen was made again: they do not slide in. */
    static boolean still;

    static void closeAll() {
        for (Dialog dialog : new ArrayList<>(OPEN)) dialog.dismiss();
        OPEN.clear();
    }

    /** From the next frame on, closing them moves nothing. */
    static void hold() {
        for (Dialog dialog : OPEN) if (dialog.getWindow() != null) dialog.getWindow().setWindowAnimations(R.style.NoMotion);
    }

    /** Draws what is open, over a picture of the screen behind it. */
    static void draw(android.graphics.Canvas canvas) {
        int[] at = new int[2];
        for (Dialog dialog : OPEN) {
            Window window = dialog.getWindow();
            if (window == null) continue;
            View decor = window.getDecorView();
            decor.getLocationOnScreen(at);
            // Android dims the screen once, under the last one
            if (dialog == OPEN.get(OPEN.size() - 1)) canvas.drawColor(Math.round(255 * window.getAttributes().dimAmount) << 24);
            canvas.save();
            canvas.translate(at[0], at[1]);
            decor.draw(canvas);
            canvas.restore();
        }
    }

    private static final int TEXT = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;
    private static final int LONG_TEXT = TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
    private static final int PASSWORD = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;

    /**
     * What a sheet stands in: its name and the cross stay at the top while the rest scrolls, some of the screen
     * behind it always stays in view, and pulling the top down puts it away.
     */
    private static final class Frame extends LinearLayout {
        private final Dialog dialog;
        private final int slop;
        private float from;
        private boolean pulling;

        Frame(Context c, Dialog dialog) {
            super(c);
            this.dialog = dialog;
            slop = ViewConfiguration.get(c).getScaledTouchSlop();
            setOrientation(VERTICAL);
            GradientDrawable ground = new GradientDrawable();
            float r = Ui.dp(c, 26);
            ground.setColor(Ui.color(c, R.color.surface));
            ground.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
            setBackground(ground);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            OPEN.add(dialog);
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            OPEN.remove(dialog);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int most = Math.round(getResources().getDisplayMetrics().heightPixels * 0.9f);
            if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) most = Math.min(most, MeasureSpec.getSize(heightSpec));
            super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(most, MeasureSpec.AT_MOST));
        }

        /** A pull that starts on the head. The cross and the words under it are still tapped as usual. */
        boolean pull(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    from = e.getRawY();
                    pulling = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float by = e.getRawY() - from;
                    if (!pulling && by > slop) {
                        pulling = true;
                        from += slop;
                        by -= slop;
                    }
                    if (pulling) setTranslationY(Math.max(0, by));
                    return true;
                }
                default:
                    if (!pulling) return true;
                    pulling = false;
                    boolean away = e.getActionMasked() == MotionEvent.ACTION_UP && getTranslationY() > Math.min(Ui.dp(getContext(), 110), getHeight() / 3f);
                    if (away) dialog.cancel();
                    else animate().translationY(0).setDuration(Motion.OUT).setInterpolator(Motion.ARRIVE).start();
                    return true;
            }
        }
    }

    /** Returns the column to fill; call show() on the dialog stored in its tag. */
    static LinearLayout sheet(Context c, String heading) {
        Dialog dialog = new Dialog(c, R.style.Sheet);
        Frame frame = new Frame(c, dialog);
        LinearLayout top = Ui.column(c);
        View handle = new View(c);
        handle.setBackground(Ui.round(c, Ui.color(c, R.color.border), 2));
        LinearLayout.LayoutParams handleAt = Ui.lp(Ui.dp(c, 36), Ui.dp(c, 4));
        handleAt.gravity = Gravity.CENTER_HORIZONTAL;
        handleAt.topMargin = Ui.dp(c, 10);
        top.addView(handle, handleAt);
        LinearLayout head = Ui.row(c);
        head.setPadding(Ui.dp(c, 22), Ui.dp(c, 2), Ui.dp(c, 10), Ui.dp(c, 6));
        head.addView(Ui.heading(c, heading), Ui.lp(0, Ui.WRAP, 1));
        ImageView close = Ui.iconButton(c, R.drawable.ic_close, "Close");
        close.setOnClickListener(v -> dialog.cancel());
        head.addView(close);
        top.addView(head, Ui.lp(Ui.MATCH, Ui.WRAP));
        View line = new View(c); // there once something has scrolled under the head
        line.setBackgroundColor(Ui.color(c, R.color.border));
        line.setVisibility(View.INVISIBLE);
        top.addView(line, Ui.lp(Ui.MATCH, Math.max(1, Ui.dp(c, 0.7f))));
        top.setOnTouchListener((v, e) -> frame.pull(e));
        frame.addView(top, Ui.lp(Ui.MATCH, Ui.WRAP));

        ScrollView scroll = new ScrollView(c);
        LinearLayout box = Ui.column(c);
        box.setPadding(Ui.dp(c, 18), Ui.dp(c, 4), Ui.dp(c, 18), Ui.dp(c, 24));
        scroll.addView(box);
        scroll.setOnScrollChangeListener((v, x, y, ox, oy) -> line.setVisibility(y > 0 ? View.VISIBLE : View.INVISIBLE));
        frame.addView(scroll, Ui.lp(Ui.MATCH, 0, 1));
        dialog.setContentView(frame);
        dialog.setCanceledOnTouchOutside(true);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(Math.min(c.getResources().getDisplayMetrics().widthPixels, Ui.dp(c, 640)), Ui.WRAP);
            window.setGravity(Gravity.BOTTOM);
            if (still) window.setWindowAnimations(R.style.StillMotion);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        }
        box.setTag(dialog);
        return box;
    }

    static Dialog dialog(LinearLayout box) {
        return (Dialog) box.getTag();
    }

    private static LinearLayout.LayoutParams gap(Context c, int topDp) {
        return Rows.gap(c, topDp);
    }

    /** MiB of graphics memory the server estimates for a model in a mode ({@code ""}: a model without modes); 0: not known. */
    static long needs(JSONObject model, String mode) {
        JSONObject vram = model == null ? null : model.optJSONObject("vram");
        return vram == null ? 0 : vram.optLong(mode, 0);
    }

    /** MiB as people say it: "14.6 GB". */
    static String gigabytes(long mib) {
        return String.format(Locale.US, "%.1f GB", mib / 1024.0);
    }

    /** "14.6 GB", or nothing when the figure is not known. */
    static String cost(long needs) {
        return needs > 0 ? gigabytes(needs) : "";
    }

    static String modeInfo(String mode) {
        switch (mode) {
            case "short": return "32k context";
            case "everyday": return "72k context";
            case "desk": return "142k context, slower on code";
            case "full": return "128k context";
            case "256k": return "256k context";
            default: return "";
        }
    }

    static String capital(String text) {
        return text.isEmpty() ? text : text.substring(0, 1).toUpperCase(Locale.ROOT) + text.substring(1);
    }

    /** What an option of the model sheet takes, and by how much that is more than there is room for ({@code room} -1: not known). */
    private static CharSequence takes(Context c, String info, long needs, long room) {
        String cost = cost(needs), second = info.isEmpty() ? cost : cost.isEmpty() ? info : info + " · " + cost;
        if (needs <= 0 || room < 0 || needs <= room) return second;
        String over = gigabytes(needs - room) + " more than is free";
        android.text.SpannableString s = new android.text.SpannableString(second + "\n" + over);
        s.setSpan(new android.text.style.ForegroundColorSpan(Ui.color(c, R.color.warn)), second.length() + 1, s.length(), 0);
        return s;
    }

    // ---- model ------------------------------------------------------------------------------------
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
        // which panel is shown: the side that answers when the sheet opens, then the side tapped last
        boolean[] onPhone = {a.app.phone.target()};

        LinearLayout tabs = Ui.column(a);
        box.addView(tabs, gap(a, 4));
        LinearLayout hint = Ui.row(a); // only when the panel shown is not the side that answers
        TextView hintText = Ui.text(a, "", 13.5f, R.color.muted);
        hint.addView(hintText, Ui.lp(0, Ui.WRAP, 1));
        TextView answerHere = Ui.small(a, "Answer here", Ui.QUIET);
        hint.addView(answerHere);
        box.addView(hint, gap(a, 6));

        LinearLayout phone = Ui.column(a); // the model on this phone
        box.addView(phone, gap(a, 10));
        LinearLayout server = Ui.column(a); // the model on the server
        box.addView(server, gap(a, 14));
        TextView line = Ui.text(a, "", 15.5f, R.color.text);
        Ui.medium(line);
        line.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        line.setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0);
        server.addView(line, gap(a, 0));
        TextView detail = Ui.text(a, "", 13.5f, R.color.muted);
        detail.setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0);
        server.addView(detail, gap(a, 2));
        LinearLayout progress = Ui.column(a);
        progress.setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0);
        server.addView(progress, gap(a, 10));
        TextView failure = Ui.text(a, "", 14, R.color.danger);
        failure.setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0);
        server.addView(failure, gap(a, 8));
        LinearLayout memory = Ui.column(a);
        memory.setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0);
        server.addView(memory, gap(a, 10));
        LinearLayout buttons = Ui.column(a);
        server.addView(buttons, gap(a, 0));
        // what the launcher printed: for finding out why a start failed, so it is folded away
        TextView logToggle = Ui.small(a, "", Ui.QUIET);
        server.addView(logToggle, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), 0, Ui.dp(a, 6), 0, 0));
        TextView log = Ui.text(a, "", 11.5f, R.color.muted);
        log.setTypeface(Typeface.MONOSPACE);
        log.setBackground(Ui.round(a, Ui.color(a, R.color.code_bg), 12));
        log.setPadding(Ui.dp(a, 12), Ui.dp(a, 10), Ui.dp(a, 12), Ui.dp(a, 10));
        log.setTextIsSelectable(true);
        server.addView(log, gap(a, 2));
        boolean[] logOpen = {false};

        Runnable[] painter = new Runnable[1];
        // the two sides and which panel is visible; changed in place, and only when their state changed
        String[] drawn = {"", ""};
        Runnable header = () -> {
            boolean toPhone = a.app.phone.target(), shownPhone = onPhone[0], phoneCan = canAnswer(a, true);
            String phoneWords = phoneState(a), deskWords = deskState(a);
            String sig = toPhone + "|" + shownPhone + "|" + phoneCan + "|" + phoneWords + "|" + deskWords;
            if (sig.equals(drawn[0])) return;
            drawn[0] = sig;
            tabs.removeAllViews();
            // Tapping a side opens its panel, so that a model can be got for the phone before it can answer; it also makes
            // that side answer new messages when it can. Neither side's model is stopped by this.
            LinearLayout pick = Rows.segments(a, new String[]{"This phone", "Desktop"}, shownPhone ? 0 : 1, i -> {
                onPhone[0] = i == 0;
                if (canAnswer(a, i == 0)) a.setTarget(i == 0);
                painter[0].run();
            });
            pick.getChildAt(0).setContentDescription("This phone, " + phoneWords + (toPhone ? ", answers new messages" : ""));
            pick.getChildAt(1).setContentDescription("Desktop, " + deskWords + (toPhone ? "" : ", answers new messages"));
            tabs.addView(pick, Ui.lp(Ui.MATCH, Ui.WRAP));
            if (shownPhone == toPhone) {
                hint.setVisibility(View.GONE);
            } else {
                hintText.setText(toPhone ? "This phone answers new messages." : "The desktop answers new messages.");
                answerHere.setVisibility(!shownPhone || phoneCan ? View.VISIBLE : View.GONE);
                answerHere.setContentDescription(shownPhone ? "Let this phone answer new messages" : "Let the desktop answer new messages");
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
            progress.setVisibility(View.GONE);
            if (!a.signedIn() || st == null) {
                line.setText(a.signedIn() ? "Asking the server…" : "Not signed in");
                for (View v : new View[]{detail, failure, log, logToggle}) v.setVisibility(View.GONE);
                memory.removeAllViews();
                buttons.removeAllViews();
                drawn[1] = "";
                if (a.signedIn()) return;
                TextView in = Ui.button(a, "Sign in", Ui.PRIMARY);
                in.setOnClickListener(v -> {
                    dialog.dismiss();
                    a.openSetup(null);
                });
                buttons.addView(in, gap(a, 12));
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
            if ("ready".equals(state)) {
                first = st.optBoolean("sleeping") ? "Asleep" : st.optBoolean("busy") ? "Answering now" : "Running";
                if (st.optBoolean("sleeping")) second = "Your next message wakes it.";
            } else if ("starting".equals(state) && job != null) {
                String label = models != null ? job.optString("label") : capital(job.optString("mode"));
                first = ("switch".equals(job.optString("action")) ? "Switching to " : "Starting ") + label + "…";
                second = capital(MainActivity.switchPhase(job)) + " · " + Ui.seconds(job.optDouble("age", 0));
                progress.addView(Ui.bar(a, MainActivity.switchShare(job)));
                progress.setVisibility(View.VISIBLE);
            } else if ("loading".equals(state)) {
                first = "Loading…";
            } else if (working && "stop".equals(job.optString("action"))) {
                first = "Stopping…";
            }
            if (!first.contentEquals(line.getText())) line.setText(first);
            detail.setText(second);
            detail.setVisibility(second.isEmpty() ? View.GONE : View.VISIBLE);
            String error = job == null || working ? null : Api.str(job, "error");
            boolean failed = error != null && !error.isEmpty() && job.optDouble("age", 0) < 600;
            if (failed) {
                String back = Api.str(job, "fell_back");
                failure.setText(error + "." + (back != null ? " " + a.modelLabel(back) + " is running again." : ""));
            }
            failure.setVisibility(failed ? View.VISIBLE : View.GONE);

            memory.removeAllViews();
            JSONObject vram = st.optJSONObject("vram");
            if (vram != null && vram.optLong("total", 0) > 0) {
                long used = vram.optLong("used"), total = vram.optLong("total");
                LinearLayout labels = Ui.row(a);
                labels.addView(Ui.text(a, "Graphics memory", 13.5f, R.color.muted), Ui.lp(0, Ui.WRAP, 1));
                labels.addView(Ui.text(a, String.format(Locale.US, "%.1f of ", used / 1024.0) + gigabytes(total), 13.5f, R.color.muted));
                memory.addView(labels);
                memory.addView(Ui.bar(a, used / (float) total), gap(a, 6));
            }

            boolean up = "ready".equals(state) || "loading".equals(state);
            // the graphics memory an option can have: what is free now and what the running model gives back.
            // Not known while a model runs whose share the server cannot measure, or while one is being started.
            long room = -1;
            if (vram != null && vram.optLong("total", 0) > 0 && !working && (!up || vram.has("model"))) {
                room = vram.optLong("total") - vram.optLong("used") + (up ? vram.optLong("model") : 0);
            }
            // the choices are only made again when one of them changed, so that a tap is not lost to a redraw
            String sig = state + "|" + mode + "|" + active + "|" + working + "|" + st.optBoolean("control") + "|" + (room < 0 ? -1 : room / 256)
                    + "|" + st.optJSONArray("models") + "|" + st.optJSONArray("modes");
            if (!sig.equals(drawn[1])) {
                drawn[1] = sig;
                choices(a, buttons, st, models, active, up, working, room);
            }

            String output = job == null ? "" : job.optString("output").trim();
            boolean show = !output.isEmpty() && (working || failed || job.optInt("code", 0) != 0);
            logToggle.setVisibility(show ? View.VISIBLE : View.GONE);
            logToggle.setText(logOpen[0] ? "Hide launcher output" : "Show launcher output");
            log.setVisibility(show && logOpen[0] ? View.VISIBLE : View.GONE);
            if (show) {
                String[] lines = output.split("\n");
                StringBuilder tail = new StringBuilder();
                for (int i = Math.max(0, lines.length - 24); i < lines.length; i++) tail.append(lines[i]).append('\n');
                if (!working && job.optInt("code", 0) != 0) tail.append("(ended with code ").append(job.optInt("code", 0)).append(")\n");
                String text = tail.toString().trim();
                if (!text.contentEquals(log.getText())) log.setText(text);
            }
        };
        painter[0] = paint;
        logToggle.setOnClickListener(v -> {
            logOpen[0] = !logOpen[0];
            paint.run();
        });
        answerHere.setOnClickListener(v -> {
            if (canAnswer(a, onPhone[0])) a.setTarget(onPhone[0]);
            paint.run();
        });

        a.modelSheet = paint;
        // the phone's part: its state on the switch always, its panel while it is shown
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

    /** Every model under its own name with the modes that are its own, the one that runs marked, and the way to stop it. */
    private static void choices(MainActivity a, LinearLayout into, JSONObject st, JSONArray models, String active, boolean up, boolean working, long room) {
        into.removeAllViews();
        if (!st.optBoolean("control")) {
            into.addView(Ui.text(a, "The server does not let the app start or stop the model.", 14, R.color.muted), gap(a, 12));
            return;
        }
        boolean ready = "ready".equals(st.optString("state")), free = !working && !"loading".equals(st.optString("state"));
        String mode = Api.str(st, "mode");
        for (int i = 0; models != null && i < models.length(); i++) {
            JSONObject m = models.optJSONObject(i);
            if (m == null) continue;
            String id = m.optString("id"), label = m.optString("label", id);
            boolean running = up && id.equals(active);
            into.addView(Rows.title(a, label), gap(a, 18));
            LinearLayout card = Rows.card(a);
            JSONArray own = m.optJSONArray("modes");
            if (own == null || own.length() == 0) {
                View row = Rows.add(card, Rows.radio(a, running ? "Running" : up ? "Switch to this model" : "Start", takes(a, "", needs(m, ""), running ? -1 : room), running,
                        () -> { if (!running) a.switchModel(id, null); }));
                if (!running) Ui.enable(row, free);
            }
            for (int k = 0; own != null && k < own.length(); k++) {
                String name = own.optString(k);
                boolean on = running && ready && name.equals(mode);
                View row = Rows.add(card, Rows.radio(a, capital(name), takes(a, modeInfo(name), needs(m, name), on ? -1 : room), on,
                        () -> { if (!on) a.switchModel(id, name); }));
                if (!on) Ui.enable(row, free);
            }
            into.addView(card, gap(a, 6));
        }
        JSONArray modes = models == null ? st.optJSONArray("modes") : null; // one model: its modes are all there is to choose
        JSONArray all = st.optJSONArray("models");
        JSONObject only = models == null && all != null ? all.optJSONObject(0) : null; // the one model, for its estimates
        if (modes != null && modes.length() > 0) {
            into.addView(Rows.title(a, "Mode"), gap(a, 18));
            LinearLayout card = Rows.card(a);
            for (int i = 0; i < modes.length(); i++) {
                String name = modes.optString(i);
                boolean on = ready && name.equals(mode);
                View row = Rows.add(card, Rows.radio(a, capital(name), takes(a, modeInfo(name), needs(only, name), on ? -1 : room), on,
                        () -> { if (!on) a.startModel(name); }));
                if (!on) Ui.enable(row, free);
            }
            into.addView(card, gap(a, 6));
        }
        if (up) {
            TextView stop = Ui.button(a, "Stop the model", Ui.DANGER);
            Ui.enable(stop, !working);
            stop.setOnClickListener(v -> a.stopModel());
            into.addView(stop, gap(a, 18));
        }
    }

    // ---- this chat --------------------------------------------------------------------------------
    /** The instructions of the open chat, in place of the general ones. */
    static void chat(MainActivity a) {
        if (a.chat == null || a.chatId == null) return;
        LinearLayout box = sheet(a, "Instructions for this chat");
        Dialog dialog = dialog(box);
        String id = a.chatId;
        EditText system = Ui.field(a, "Empty: the instructions in Settings apply", LONG_TEXT);
        system.setMinLines(4);
        system.setMaxLines(10);
        system.setGravity(Gravity.TOP);
        String own = Api.str(a.chat, "system_prompt");
        system.setText(own == null ? "" : own);
        box.addView(system, gap(a, 4));
        TextView save = Ui.button(a, "Save instructions", Ui.PRIMARY);
        save.setOnClickListener(v -> {
            String prompt = system.getText().toString().trim();
            a.call("PATCH", "/api/chats/" + id, Api.json("title", a.chat == null ? "" : a.chat.optString("title"), "system_prompt", prompt.isEmpty() ? null : prompt), result -> {
                if (id.equals(a.chatId)) a.chatChanged(result.optJSONObject("chat"));
                dialog.dismiss();
            }, null);
        });
        box.addView(save, gap(a, 16));
        // off: this chat is given nothing from your memory, and nothing is proposed from it
        LinearLayout memory = Rows.card(a);
        Rows.add(memory, Rows.toggle(a, R.drawable.ic_person, "Memory in this chat", "Your core block and facts; proposals from it",
                a.chat.optBoolean("memory", true), on -> a.call("PATCH", "/api/chats/" + id, Api.json("memory", on), result -> {
                    if (id.equals(a.chatId)) a.chatChanged(result.optJSONObject("chat"));
                }, null)));
        box.addView(memory, gap(a, 16));
        dialog.show();
    }

    // ---- tools ------------------------------------------------------------------------------------
    static int toolIcon(String kind) {
        switch (kind) {
            case "web": return R.drawable.ic_globe;
            case "location": return R.drawable.ic_place;
            case "code": return R.drawable.ic_code;
            case "skills": case "skill": return R.drawable.ic_skill;
            case "time": return R.drawable.ic_clock;
            case "desktop": return R.drawable.ic_desktop;
            case "action": return R.drawable.ic_phone;
            default: return R.drawable.ic_plug;
        }
    }

    /** The three answers to "may the model use this", in a menu at the row; {@code onOff}: nothing to ask about, so only two. */
    static void toolMenu(Context c, View anchor, String label, String now, boolean onOff, boolean usable, java.util.function.Consumer<String> choose) {
        Menu menu = new Menu(c).title(label).pick("Off", null, "off".equals(now), () -> choose.accept("off"));
        if (usable || !"off".equals(now)) {
            if (!onOff) menu.pick("Ask first", "You approve each use", "ask".equals(now), () -> choose.accept("ask"));
            menu.pick(onOff ? "On" : "Allow", onOff ? null : "Used without asking", "allow".equals(now), () -> choose.accept("allow"));
        }
        menu.show(anchor, true);
    }

    static String modeName(String mode, boolean onOff) {
        return "off".equals(mode) ? "Off" : onOff ? "On" : "ask".equals(mode) ? "Ask first" : "Allow";
    }

    /** What the model may use: in the open chat, or ({@code defaults}) in every new chat. */
    static void tools(MainActivity a, boolean defaults) {
        LinearLayout box = sheet(a, defaults ? "Tools in new chats" : "Tools in this chat");
        Dialog dialog = dialog(box);
        LinearLayout rows = Ui.column(a);
        box.addView(rows, gap(a, 4));
        Runnable[] paint = new Runnable[1];
        paint[0] = () -> {
            rows.removeAllViews();
            if (a.sources.length() == 0) rows.addView(Ui.text(a, "Asking the server…", 14.5f, R.color.muted), gap(a, 10));
            JSONObject modes = defaults ? a.toolsDefault : a.currentTools();
            LinearLayout card = Rows.card(a);
            for (int i = 0; i < a.sources.length(); i++) {
                JSONObject source = a.sources.optJSONObject(i);
                if (source == null) continue;
                String key = source.optString("key"), kind = source.optString("kind"), label = source.optString("label");
                boolean usable = source.optBoolean("available"), skills = "skills".equals(kind); // a skill is only read: nothing to ask about
                JSONArray items = source.optJSONArray("items");
                int count = items == null ? 0 : items.length();
                String mode = modes.optString(key);
                String now = "ask".equals(mode) || "allow".equals(mode) ? skills ? "allow" : mode : "off";
                String error = Api.str(source, "error"), detail = Api.str(source, "detail");
                String[] facts = detail == null ? new String[0] : detail.split(" · ");
                CharSequence sub = error != null ? warning(a, "Not usable now: " + error)
                        : "web".equals(kind) ? "Search words go to " + a.webServiceName()
                        : "location".equals(kind) ? "Your position goes to your server"
                        : "code".equals(kind) && facts.length > 1 ? capital(facts[1]) : skills || count > 0 ? null : detail;
                LinearLayout[] row = new LinearLayout[1];
                row[0] = Rows.choice(a, toolIcon(kind), label, sub, modeName(now, skills), !"off".equals(now),
                        () -> toolMenu(a, row[0], label, now, skills, usable, to -> {
                            if (defaults) a.setToolDefault(key, to, paint[0]);
                            else a.setTool(key, to, paint[0]);
                        }));
                Rows.add(card, row[0]);
                if (count > 0) {
                    String what = skills ? "skill" : "tool";
                    under(card, Rows.link(a, 0, "See " + (count == 1 ? "the " + what : count + " " + what + "s"), null, null, () -> toolList(a, label, items)));
                }
                if ("location".equals(kind) && !"off".equals(now)) {
                    // one choice for all chats: how much of the position the model gets when it is given it
                    boolean exact = "exact".equals(a.locationDetail);
                    LinearLayout[] how = new LinearLayout[1];
                    how[0] = Rows.choice(a, 0, "Detail, in every chat", null, exact ? "Exact" : "Nearest town", true, () -> new Menu(a)
                            .pick("Nearest town", null, !exact, () -> a.setLocationDetail("place", paint[0]))
                            .pick("Exact coordinates", null, exact, () -> a.setLocationDetail("exact", paint[0])).show(how[0], true));
                    under(card, how[0]);
                }
                // single tools of a server that "don't ask again" was answered for in this chat
                List<String> keys = new ArrayList<>(), names = new ArrayList<>();
                for (Iterator<String> it = modes.keys(); !defaults && it.hasNext(); ) {
                    String other = it.next();
                    if (!other.startsWith(key + "/")) continue;
                    keys.add(other);
                    names.add(other.substring(key.length() + 1));
                }
                if (!keys.isEmpty() && "ask".equals(now)) {
                    under(card, Rows.action(a, 0, "Ask again for all", "Not asked for: " + String.join(", ", names), false, () -> {
                        JSONObject off = new JSONObject();
                        try {
                            for (String other : keys) off.put(other, "off");
                        } catch (JSONException ignored) {
                            // texts are always accepted
                        }
                        a.call("PATCH", "/api/chats/" + a.chatId, Api.json("tools", off), result -> {
                            if (result.optJSONObject("chat") != null) a.chat = result.optJSONObject("chat");
                            paint[0].run();
                        }, null);
                    }));
                }
            }
            if (card.getChildCount() > 0) rows.addView(card, gap(a, 0));
        };
        Runnable before = a.toolsSheet;
        a.toolsSheet = paint[0];
        dialog.setOnDismissListener(d -> {
            a.toolsSheet = before;
            if (before != null) before.run();
        });
        paint[0].run();
        a.loadTools(); // the list may have changed on the server; this also starts tool servers that are not running
        if (!defaults) {
            LinearLayout more = Rows.card(a);
            Rows.add(more, Rows.link(a, 0, "Tools in new chats", null, null, () -> tools(a, true)));
            box.addView(more, gap(a, 14));
        }
        dialog.show();
    }

    /** A row that belongs to the one above it: its words start where that row's words start. */
    private static void under(LinearLayout card, LinearLayout row) {
        row.setPadding(Ui.dp(card.getContext(), 52), 0, Ui.dp(card.getContext(), 14), 0);
        row.setMinimumHeight(Ui.dp(card.getContext(), 48));
        card.addView(row, Ui.lp(Ui.MATCH, Ui.WRAP));
    }

    static CharSequence warning(Context c, String text) {
        android.text.SpannableString s = new android.text.SpannableString(text);
        s.setSpan(new android.text.style.ForegroundColorSpan(Ui.color(c, R.color.warn)), 0, s.length(), 0);
        return s;
    }

    private static void toolList(MainActivity a, String label, JSONArray items) {
        LinearLayout box = sheet(a, label);
        LinearLayout card = Rows.card(a);
        for (int k = 0; k < items.length(); k++) {
            JSONObject item = items.optJSONObject(k);
            if (item == null) continue;
            String note = item.optString("description") + (item.optBoolean("read_only") ? " Only reads." : "");
            Rows.add(card, Rows.row(a, 0, item.optString("name"), note.trim()));
        }
        box.addView(card, gap(a, 4));
        dialog(box).show();
    }

    // ---- saved prompts ----------------------------------------------------------------------------
    static void prompts(MainActivity a) {
        LinearLayout box = sheet(a, "Saved prompts");
        Dialog dialog = dialog(box);
        LinearLayout rows = Ui.column(a);
        box.addView(rows, gap(a, 4));
        Runnable[] paint = new Runnable[1];
        paint[0] = () -> {
            rows.removeAllViews();
            LinearLayout card = Rows.card(a);
            for (int i = 0; i < a.prompts.length(); i++) {
                JSONObject p = a.prompts.optJSONObject(i);
                if (p == null) continue;
                String text = p.optString("text").trim();
                int end = text.indexOf('\n');
                String first = end >= 0 ? text.substring(0, end) : text;
                Rows.add(card, Rows.link(a, 0, "/" + p.optString("name"), first.length() > 80 ? first.substring(0, 80) + "…" : first, null,
                        () -> editPrompt(a, p.optString("name"), p.optString("text"), paint[0])));
            }
            if (card.getChildCount() > 0) rows.addView(card, gap(a, 0));
            else rows.addView(Ui.text(a, "Save text you use often, then type / and its name to use it.", 15, R.color.muted), gap(a, 0));
        };
        paint[0].run();
        TextView add = Ui.button(a, "Add a prompt", Ui.PRIMARY);
        add.setOnClickListener(v -> editPrompt(a, null, "", paint[0]));
        box.addView(add, gap(a, 16));
        dialog.show();
    }

    /** {@code oldName} is null for a new prompt. */
    private static void editPrompt(MainActivity a, String oldName, String oldText, Runnable changed) {
        LinearLayout box = sheet(a, oldName == null ? "New prompt" : "/" + oldName);
        Dialog dialog = dialog(box);
        box.addView(Ui.label(a, "Name, typed after the /"));
        EditText name = Ui.field(a, "review", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        name.setText(oldName == null ? "" : oldName);
        box.addView(name);
        box.addView(Ui.label(a, "Text"));
        EditText text = Ui.field(a, "What goes into the message", LONG_TEXT);
        text.setMinLines(4);
        text.setMaxLines(12);
        text.setGravity(Gravity.TOP);
        text.setText(oldText);
        box.addView(text);
        TextView message = Ui.text(a, "", 14, R.color.danger);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        TextView save = Ui.button(a, "Save prompt", Ui.PRIMARY);
        save.setOnClickListener(v -> {
            String newName = name.getText().toString().trim().toLowerCase(Locale.ROOT);
            if (newName.startsWith("/")) newName = newName.substring(1);
            if (!newName.matches("[a-z0-9][a-z0-9_-]{0,31}")) {
                message.setText("Use 1 to 32 letters, digits, - or _ for the name, without spaces.");
                return;
            }
            if (Commands.isBuiltIn(newName)) {
                message.setText("/" + newName + " is already a command. Pick another name.");
                return;
            }
            if (text.getText().toString().trim().isEmpty()) {
                message.setText("Enter the text of the prompt.");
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
        box.addView(message, gap(a, 8));
        box.addView(save, gap(a, 8));
        if (oldName != null) {
            TextView delete = Ui.button(a, "Delete prompt", Ui.DANGER);
            delete.setOnClickListener(v -> a.confirm("Delete /" + oldName + "?", "This is permanent.", "Delete", true,
                    () -> savePrompts(a, without(a.prompts, oldName), dialog, message, changed)));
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
        LinearLayout body = Ui.column(a);
        box.addView(body, gap(a, 0));
        Runnable[] paint = new Runnable[1];
        paint[0] = () -> {
            body.removeAllViews();
            LinearLayout replies = Rows.card(a);
            if (a.signedIn()) {
                Rows.add(replies, Rows.link(a, R.drawable.ic_edit, "Instructions and reply length", null, null, () -> instructions(a)));
                Rows.add(replies, Rows.link(a, R.drawable.ic_note, "Saved prompts", null, a.prompts.length() == 0 ? null : String.valueOf(a.prompts.length()), () -> prompts(a)));
                if (a.sources.length() > 0) Rows.add(replies, Rows.link(a, R.drawable.ic_tools, "Tools in new chats", null, null, () -> tools(a, true)));
                LinearLayout[] full = new LinearLayout[1];
                full[0] = Rows.choice(a, R.drawable.ic_skill, "When a chat gets too long", null, a.autoCompact ? "Write notes" : "Drop oldest", true, () -> new Menu(a)
                        .pick("Write notes", "The model sums up earlier messages", a.autoCompact, () -> compact(a, true, paint[0]))
                        .pick("Drop oldest", "The model no longer sees them", !a.autoCompact, () -> compact(a, false, paint[0])).show(full[0], true));
                Rows.add(replies, full[0]);
                body.addView(Rows.title(a, "Replies"), gap(a, 4));
                body.addView(replies, gap(a, 6));
            }

            LinearLayout app = Rows.card(a);
            Rows.add(app, Rows.link(a, R.drawable.ic_palette, "Appearance", null, Theme.label(a), () -> appearance(a)));
            Rows.add(app, Rows.link(a, R.drawable.ic_person, "Memory", null, null, () -> MemorySheet.show(a)));
            Rows.add(app, Rows.link(a, R.drawable.ic_mic, "Voice", null, null, () -> VoiceSheet.show(a)));
            Rows.add(app, Rows.link(a, R.drawable.ic_panel, "Assistant panel", null, null, () -> assistantPanel(a)));
            Rows.add(app, Rows.toggle(a, R.drawable.ic_bell, "Notify when a reply is done", null, a.prefs.notifyReplies(), on -> {
                a.prefs.setNotifyReplies(on);
                if (on) a.notificationsWanted();
            }));
            body.addView(Rows.title(a, "App"), gap(a, 20));
            body.addView(app, gap(a, 6));

            LinearLayout account = Rows.card(a);
            String host = a.prefs.server().replaceFirst("^https?://", "");
            if (!a.signedIn()) {
                // offline, or signed out: signing in keeps the chats and models on the phone
                Rows.add(account, Rows.link(a, R.drawable.ic_desktop, "Sign in to a server", null, host.isEmpty() ? "none" : host, () -> {
                    dialog.dismiss();
                    a.openSetup(null);
                }));
            } else {
                Rows.add(account, Rows.link(a, R.drawable.ic_desktop, "Server", null, host.isEmpty() ? null : host, () -> a.confirm("Change the server?",
                        "You sign in again with the password.", "Change server", false, () -> {
                            dialog.dismiss();
                            a.openSetup("Change the address or certificate, then sign in.");
                        })));
            }
            if (a.signedIn()) {
                Rows.add(account, Rows.link(a, R.drawable.ic_lock, "Password", null, null, () -> password(a)));
                Rows.add(account, Rows.link(a, R.drawable.ic_phone, "Signed-in devices", null, null, () -> devices(a)));
                Rows.add(account, Rows.action(a, R.drawable.ic_out, "Sign out", null, true, () -> a.confirm("Sign out on this phone?",
                        "Your chats stay on the server.", "Sign out", true, () -> {
                            dialog.dismiss();
                            a.signOut();
                        })));
            }
            body.addView(Rows.title(a, "Account"), gap(a, 20));
            body.addView(account, gap(a, 6));
            TextView version = Ui.text(a, "Version " + Version.NAME, 13, R.color.muted);
            version.setGravity(Gravity.CENTER);
            body.addView(version, gap(a, 18));
        };
        paint[0].run();
        // back from a sheet that was opened here: its row says what holds now
        box.getViewTreeObserver().addOnWindowFocusChangeListener(has -> {
            if (has && drawnFor(body, a)) paint[0].run();
        });
        drawnFor(body, a);
        dialog.show();
    }

    /** Whether something the settings show has changed since it was asked last. */
    private static boolean drawnFor(View body, MainActivity a) {
        String now = a.prompts.length() + "|" + a.sources.length() + "|" + a.autoCompact;
        boolean changed = !now.equals(body.getTag());
        body.setTag(now);
        return changed;
    }

    private static void compact(MainActivity a, boolean on, Runnable done) {
        JSONObject body = new JSONObject();
        try {
            body.put("compact", on);
        } catch (JSONException ignored) {
            // a boolean is always accepted
        }
        a.call("PATCH", "/api/settings", body, result -> {
            a.autoCompact = on;
            done.run();
        }, null);
    }

    private static void instructions(MainActivity a) {
        LinearLayout box = sheet(a, "Instructions");
        Dialog dialog = dialog(box);
        box.addView(Ui.label(a, "For every chat"));
        EditText system = Ui.field(a, "For example: answer briefly", LONG_TEXT);
        system.setMinLines(4);
        system.setMaxLines(10);
        system.setGravity(Gravity.TOP);
        box.addView(system);
        box.addView(Ui.label(a, "Longest reply, in tokens"));
        EditText longest = Ui.field(a, "16384", InputType.TYPE_CLASS_NUMBER);
        box.addView(longest);
        TextView message = Ui.text(a, "", 14, R.color.danger);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        box.addView(message, gap(a, 8));
        TextView save = Ui.button(a, "Save", Ui.PRIMARY);
        // nothing can be saved before what is there now has come: empty fields would replace it
        for (View v : new View[]{system, longest, save}) Ui.enable(v, false);
        save.setOnClickListener(v -> {
            int tokens;
            try {
                tokens = Integer.parseInt(longest.getText().toString().trim());
            } catch (NumberFormatException e) {
                message.setText("Enter a number for the longest reply.");
                return;
            }
            a.call("PATCH", "/api/settings", Api.json("system_prompt", system.getText().toString().trim(), "max_output_tokens", tokens), result -> {
                Ui.toast(a, "Instructions saved");
                dialog.dismiss();
            }, failure -> message.setText(failure.getMessage()));
        });
        box.addView(save, gap(a, 8));
        a.call("GET", "/api/me", null, me -> {
            JSONObject values = me.optJSONObject("settings");
            if (values == null) return;
            system.setText(values.optString("system_prompt"));
            longest.setText(String.valueOf(values.optInt("max_output_tokens", 16384)));
            for (View v : new View[]{system, longest, save}) Ui.enable(v, true);
        }, failure -> message.setText(failure.getMessage()));
        dialog.show();
    }

    /** Light or dark, the themes as small pictures of themselves, and pure black. A choice holds at once. */
    static void appearance(MainActivity a) {
        LinearLayout box = sheet(a, "Appearance");
        String light = Theme.light(a), theme = Theme.name(a);
        String[] values = {"", "light", "dark"};
        box.addView(Rows.segments(a, new String[]{"System", "Light", "Dark"}, light.isEmpty() ? 0 : "light".equals(light) ? 1 : 2, i -> {
            if (!values[i].equals(light)) themed(a, box, "theme.light", values[i]);
        }), gap(a, 4));

        box.addView(Rows.title(a, "Theme"), gap(a, 20));
        boolean night = Theme.night(a);
        LinearLayout line = null;
        int across = a.getResources().getDisplayMetrics().widthPixels > Ui.dp(a, 560) ? 7 : 4;
        for (int i = 0; i < Theme.ALL.length; i++) {
            String key = Theme.ALL[i][0], name = Theme.ALL[i][1];
            if (i % across == 0) {
                line = Ui.row(a);
                line.setGravity(Gravity.TOP);
                box.addView(line, gap(a, i == 0 ? 8 : 12));
            }
            boolean on = key.equals(theme), can = !"wallpaper".equals(key) || Theme.wallpaper();
            int[] p = Theme.palette(a, key, night, Theme.black(a));
            LinearLayout tile = Ui.column(a);
            FrameLayout picture = new FrameLayout(a);
            GradientDrawable ground = Ui.round(a, p[Theme.BG], 16);
            ground.setStroke(Ui.dp(a, on ? 2.5f : 1), on ? Ui.color(a, R.color.accent) : Ui.color(a, R.color.border));
            picture.setBackground(ground);
            // a conversation in little: your message, lines of an answer, the send button
            picture.addView(shape(a, p[Theme.BUBBLE], 5), place(a, 26, 11, Gravity.TOP | Gravity.END, 10));
            picture.addView(shape(a, p[Theme.TEXT], 2), place(a, 34, 4, Gravity.TOP | Gravity.START, 29));
            picture.addView(shape(a, p[Theme.MUTED], 2), place(a, 24, 4, Gravity.TOP | Gravity.START, 38));
            picture.addView(shape(a, p[Theme.ACCENT], 9), place(a, 18, 18, Gravity.BOTTOM | Gravity.END, 9));
            tile.addView(picture, Ui.lp(Ui.MATCH, Ui.dp(a, 84)));
            TextView label = Ui.text(a, name, 13.5f, on ? R.color.accent : R.color.text);
            label.setGravity(Gravity.CENTER);
            if (on) Ui.medium(label);
            tile.addView(label, gap(a, 5));
            tile.setFocusable(true);
            tile.setContentDescription(name + (can ? "" : ", needs Android 12"));
            tile.setAccessibilityDelegate(new Rows.State("android.widget.RadioButton", () -> on));
            tile.setOnClickListener(v -> {
                if (!can) Ui.toast(a, "Colours from the wallpaper need Android 12.");
                else if (!on) themed(a, box, "theme", key);
            });
            if (!can) tile.setAlpha(0.45f);
            line.addView(tile, Ui.margins(Ui.lp(0, Ui.WRAP, 1), i % across == 0 ? 0 : Ui.dp(a, 10), 0, 0, 0));
        }
        for (int i = Theme.ALL.length; i % across != 0; i++) line.addView(new View(a), Ui.margins(Ui.lp(0, 1, 1), Ui.dp(a, 10), 0, 0, 0));

        LinearLayout card = Rows.card(a);
        Rows.add(card, Rows.toggle(a, 0, "Pure black", "When the app is dark", Theme.black(a), on -> themed(a, box, "theme.black", on)));
        box.addView(card, gap(a, 20));
        dialog(box).show();
    }

    private static View shape(Context c, int color, float radius) {
        View v = new View(c);
        v.setBackground(Ui.round(c, color, radius));
        return v;
    }

    private static FrameLayout.LayoutParams place(Context c, int w, int h, int gravity, int down) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(Ui.dp(c, w), Ui.dp(c, h), gravity);
        p.setMargins(Ui.dp(c, 9), Ui.dp(c, down), Ui.dp(c, 9), Ui.dp(c, down));
        return p;
    }

    private static void themed(MainActivity a, LinearLayout box, String key, Object value) {
        Theme.set(a, key, value);
        a.showInTheme();
    }

    private static void assistantPanel(MainActivity a) {
        LinearLayout box = sheet(a, "Assistant panel");
        LinearLayout card = Rows.card(a);
        box.addView(card, gap(a, 4));
        Runnable paint = () -> {
            card.removeAllViews();
            Boolean held = assistant(a);
            Rows.add(card, Rows.link(a, R.drawable.ic_panel, "Open with the assistant gesture", null, held == null ? "Choose" : held ? "On" : "Off", () -> {
                try {
                    a.startActivity(new Intent(android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS));
                } catch (RuntimeException e) {
                    try {
                        a.startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS));
                    } catch (RuntimeException e2) {
                        Ui.toast(a, "Android Settings → Apps → Default apps → Digital assistant app");
                    }
                }
            }));
            boolean permitted = android.provider.Settings.canDrawOverlays(a);
            Rows.add(card, Rows.toggle(a, R.drawable.ic_bubble, "Keep chats as a bubble", a.prefs.bubble() && !permitted
                    ? warning(a, "Needs “Display over other apps”") : "When you tap beside the panel", a.prefs.bubble() && permitted, on -> {
                a.prefs.setBubble(on);
                if (!on) BubbleService.hide(a);
                if (!on || android.provider.Settings.canDrawOverlays(a)) return;
                try {
                    a.startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + a.getPackageName())));
                } catch (RuntimeException e) {
                    Ui.toast(a, "Android Settings → Apps → Special app access → Display over other apps");
                }
            }));
        };
        paint.run();
        // back from Android's settings: say what is the case now
        box.getViewTreeObserver().addOnWindowFocusChangeListener(has -> {
            if (has) paint.run();
        });
        dialog(box).show();
    }

    private static void password(MainActivity a) {
        LinearLayout box = sheet(a, "Change password");
        Dialog dialog = dialog(box);
        box.addView(Ui.label(a, "Current password"));
        EditText current = Ui.field(a, "", PASSWORD);
        box.addView(current);
        box.addView(Ui.label(a, "New password, 12 characters or more"));
        EditText fresh = Ui.field(a, "", PASSWORD);
        box.addView(fresh);
        TextView message = Ui.text(a, "", 14, R.color.danger);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        box.addView(message, gap(a, 8));
        box.addView(Ui.text(a, "Your other devices are signed out.", 14, R.color.muted), gap(a, 4));
        TextView change = Ui.button(a, "Change password", Ui.PRIMARY);
        change.setOnClickListener(v -> a.call("POST", "/api/password",
                Api.json("current", current.getText().toString(), "new", fresh.getText().toString()), result -> {
                    Ui.toast(a, "Password changed");
                    dialog.dismiss();
                }, failure -> message.setText(failure.getMessage())));
        box.addView(change, gap(a, 12));
        dialog.show();
    }

    private static void devices(MainActivity a) {
        LinearLayout box = sheet(a, "Signed-in devices");
        LinearLayout list = Rows.card(a);
        Rows.add(list, Rows.row(a, 0, "Asking the server…", null));
        box.addView(list, gap(a, 4));
        TextView others = Ui.button(a, "Sign out other devices", Ui.DANGER);
        others.setOnClickListener(v -> a.confirm("Sign out all other devices?", "They need the password to sign in again.", "Sign out", true,
                () -> a.call("POST", "/api/sessions/revoke-others", null, result -> loadDevices(a, list, others), null)));
        others.setVisibility(View.GONE);
        box.addView(others, gap(a, 16));
        loadDevices(a, list, others);
        dialog(box).show();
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

    private static void loadDevices(MainActivity a, LinearLayout list, View others) {
        a.get("/api/sessions", result -> {
            list.removeAllViews();
            JSONArray rows = result.optJSONArray("sessions");
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                long seen = (long) (row.optDouble("last_seen") * 1000), now = System.currentTimeMillis();
                CharSequence used = now - seen < DateUtils.MINUTE_IN_MILLIS ? "Active now"
                        : DateUtils.getRelativeTimeSpanString(seen, now, DateUtils.MINUTE_IN_MILLIS);
                String address = row.optString("address"), agent = row.optString("agent");
                Rows.add(list, Rows.row(a, agent.contains("ndroid") || agent.contains("iPhone") ? R.drawable.ic_phone : R.drawable.ic_desktop,
                        describe(agent) + (row.optBoolean("current") ? " (this phone)" : ""), used + (address.isEmpty() ? "" : " · " + address)));
            }
            others.setVisibility(rows != null && rows.length() > 1 ? View.VISIBLE : View.GONE);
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
