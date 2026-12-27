package com.seldomsolemn.disconnect;

import android.app.Dialog;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The "This phone" panel of the model sheet: the model files (download, check, import, delete), loading and
 * unloading, and what the model takes of the phone's memory. Also the sheet for the tools of the phone's model.
 */
final class PhoneSheet {
    private PhoneSheet() {}

    /**
     * What is drawn in the panel right now, so that a download's progress or the live speed changes a few views and
     * not all of them. Whether Details is open is kept here too, so that a rebuild keeps it; a new panel is made each
     * time the sheet opens, so it starts closed.
     */
    private static final class Shown {
        String signature = "";
        TextView progressText;
        LinearLayout progressBar;
        TextView summary;
        TextView detailsToggle;
        TextView engine;
        boolean details;
    }

    /**
     * How the loaded model computes, from {@link LocalLlama#stats()}: which processor code was picked for this phone,
     * the threads and the cores they are kept on, and how fast it writes. Shown under Details and nowhere else.
     */
    static String engine(JSONObject info) {
        StringBuilder out = new StringBuilder();
        String lib = info.optString("backend_lib");
        out.append("Processor code: ").append(lib.isEmpty() ? "built in" : lib)
                .append(info.optBoolean("kleidiai") ? " · KleidiAI kernels" : " · no KleidiAI kernels")
                .append(info.optBoolean("openmp") ? " · OpenMP threads" : "")
                .append(info.optBoolean("thread_pool", true) ? "" : " · no pool of threads");
        int write = info.optInt("n_threads"), read = info.optInt("n_threads_batch");
        String cores = info.optString("cores"), coresRead = info.optString("cores_batch");
        out.append("\nThreads: ").append(write).append(cores.isEmpty() ? ", not kept on particular cores" : " on cores " + cores);
        if (read != write || !coresRead.equals(cores)) {
            out.append(" · ").append(read).append(coresRead.isEmpty() ? "" : " on cores " + coresRead).append(" to read a prompt");
        }
        JSONArray clusters = info.optJSONArray("clusters");
        if (clusters != null && clusters.length() > 0) {
            boolean hertz = "cpuinfo_max_freq".equals(info.optString("clusters_by"));
            out.append("\nCores: ");
            for (int i = clusters.length() - 1; i >= 0; i--) { // the list is fastest first; read it by core number
                JSONObject c = clusters.optJSONObject(i);
                if (c == null) continue;
                if (i < clusters.length() - 1) out.append(" · ");
                out.append(c.optString("cores")).append(hertz
                        ? String.format(Locale.US, " at %.2f GHz", c.optLong("speed") / 1e6)
                        : " of capacity " + c.optLong("speed"));
            }
        }
        String kv = info.optString("kv_type");
        if (!kv.isEmpty()) out.append("\nAttention memory: ").append("q8_0".equals(kv) ? "8 bits a number, flash attention" : "f16".equals(kv) ? "16 bits a number" : kv);
        if (info.optBoolean("writing")) {
            out.append("\nWriting now: ").append(rate(info.optDouble("live_tok_s", 0))).append(" tok/s, ").append(info.optInt("live_tokens")).append(" tokens so far");
        } else if (info.optInt("last_tokens") > 0) {
            out.append("\nLast reply: ").append(rate(info.optDouble("last_tok_s", 0))).append(" tok/s over ").append(info.optInt("last_tokens")).append(" tokens");
            if (info.optInt("last_read_tokens") > 0) {
                out.append(" · read ").append(info.optInt("last_read_tokens")).append(" tokens at ").append(rate(info.optDouble("last_read_tok_s", 0))).append(" tok/s");
            }
        }
        return out.toString();
    }

    /**
     * The loaded model in one line, such as "Loaded · 5.7 tok/s · 8k ctx · 5.40 GB": the speed of the reply being
     * written or else of the last one, the context and the memory the app holds. A figure not known yet is left out.
     */
    static String summary(JSONObject info) {
        boolean writing = info.optBoolean("writing");
        StringBuilder out = new StringBuilder(writing ? "Writing" : "Loaded");
        double speed = writing ? info.optDouble("live_tok_s", 0) : info.optInt("last_tokens") > 0 ? info.optDouble("last_tok_s", 0) : 0;
        if (speed > 0) out.append(" · ").append(rate(speed)).append(" tok/s");
        long context = info.optLong("n_ctx");
        if (context > 0) out.append(" · ").append(Ui.shortCount(context)).append(" ctx");
        long memory = info.optLong("rss_bytes");
        if (memory > 0) out.append(" · ").append(Ui.bytes(memory));
        return out.toString();
    }

    private static String rate(double perSecond) {
        return String.format(Locale.US, perSecond < 10 ? "%.1f" : "%.0f", perSecond);
    }

    private static LinearLayout.LayoutParams gap(MainActivity a, int topDp) {
        return Rows.gap(a, topDp);
    }

    private static String progress(PhoneModels.Transfer t) {
        String what = "checking".equals(t.phase) ? "Checking the file" : "copying".equals(t.phase) ? "Copying" : "starting".equals(t.phase) ? "Connecting" : "Downloading";
        if (t.total <= 0) return what + "… " + Ui.bytes(t.done);
        return what + "… " + Ui.bytes(Math.min(t.done, t.total)) + " of " + Ui.bytes(t.total) + " · " + Math.min(100, Math.round(100.0 * t.done / t.total)) + "%";
    }

    /** Opens or closes Details in place: the full figures of {@link #engine}. */
    private static void details(Shown shown) {
        if (shown.detailsToggle == null || shown.engine == null) return;
        shown.detailsToggle.setText(shown.details ? "Hide details" : "Show details");
        shown.detailsToggle.setContentDescription(shown.details ? "Hide how the model computes on this phone" : "Show how the model computes on this phone");
        shown.engine.setVisibility(shown.details ? View.VISIBLE : View.GONE);
    }

    /** The dots at the end of a model's row: what is not needed every day, such as deleting it. */
    private static ImageView more(MainActivity a, PhoneModels.Entry e) {
        Phone phone = a.app.phone;
        PhoneModels models = phone.models;
        ImageView more = Ui.quietIcon(a, R.drawable.ic_more, "More for " + e.name);
        more.setOnClickListener(v -> new Menu(a).add(R.drawable.ic_delete, "Delete from this phone", true, () ->
                a.confirm("Delete " + e.name + "?", "This frees " + Ui.bytes(models.file(e).length()) + ". Your chats stay.", "Delete", true, () -> {
                    if (e.id.equals(phone.loadedId)) phone.unload();
                    models.delete(e);
                })).show(more, true));
        return more;
    }

    /**
     * Draws the panel into {@code box}. Called whenever anything about the phone's model or the server changes, and
     * every second while a model is loaded; the views are only made again when what there is to show has changed,
     * so a tap is not lost to a redraw, and the live figures and a download's progress change in place.
     */
    static void paint(MainActivity a, LinearLayout box) {
        Phone phone = a.app.phone;
        PhoneModels models = phone.models;
        Shown shown = box.getTag() instanceof Shown ? (Shown) box.getTag() : new Shown();
        box.setTag(shown);
        boolean engine = phone.available();
        List<PhoneModels.Entry> installed = models.installed(), offered = models.offered();
        PhoneModels.Entry active = models.active();
        PhoneModels.Transfer transfer = models.transfer();
        boolean loaded = phone.loaded();
        JSONObject info = loaded ? LocalLlama.stats() : new JSONObject();

        StringBuilder sig = new StringBuilder();
        sig.append(engine).append('|').append(active == null ? "" : active.id).append('|')
                .append(phone.loadedId).append('|').append(phone.loading).append('|').append(phone.loadError).append('|')
                .append(phone.busy()).append('|').append(models.problem).append('|').append(models.listProblem).append('|')
                .append(transfer == null ? "" : transfer.id + transfer.phase).append('|').append(models.chosenContext()).append('|')
                .append(a.serverKnown());
        for (PhoneModels.Entry e : installed) sig.append("|i:").append(e.id);
        for (PhoneModels.Entry e : offered) sig.append("|o:").append(e.id).append(e.sha256.isEmpty()).append(e.error).append(models.partial(e) > 0);
        if (sig.toString().equals(shown.signature)) {
            if (loaded && shown.summary != null) {
                String now = summary(info);
                if (!now.contentEquals(shown.summary.getText())) shown.summary.setText(now);
            }
            if (loaded && shown.engine != null) {
                String now = engine(info);
                if (!now.contentEquals(shown.engine.getText())) shown.engine.setText(now);
            }
            if (transfer != null && shown.progressText != null) {
                shown.progressText.setText(progress(transfer));
                shown.progressBar.removeAllViews();
                if (transfer.total > 0) shown.progressBar.addView(Ui.bar(a, transfer.done / (float) transfer.total), Ui.lp(Ui.MATCH, Ui.WRAP));
            }
            return;
        }
        shown.signature = sig.toString();
        shown.progressText = null;
        shown.progressBar = null;
        shown.summary = null;
        shown.detailsToggle = null;
        shown.engine = null;
        box.removeAllViews();

        if (!engine) {
            box.addView(Ui.text(a, LocalLlama.problem(), 15, R.color.muted), gap(a, 4));
            return;
        }

        // the files that are here, the one that is used first and with its controls
        if (active == null && phone.loadError != null) box.addView(Ui.text(a, phone.loadError, 14, R.color.danger), gap(a, 6));
        if (!installed.isEmpty()) {
            List<PhoneModels.Entry> order = new ArrayList<>();
            if (active != null) order.add(active);
            for (PhoneModels.Entry e : installed) if (active == null || !e.id.equals(active.id)) order.add(e);
            LinearLayout card = Rows.card(a);
            for (PhoneModels.Entry e : order) {
                boolean on = e == active;
                String size = Ui.bytes(models.file(e).length()) + (e.imported ? " · imported" : "");
                String state = !on ? size : phone.loading != null ? "Loading…" : loaded ? summary(info) : size + " · loads with your next message";
                LinearLayout row = Rows.radio(a, e.name, state, on, () -> {
                    if (on || phone.busy()) return;
                    models.setActive(e.id);
                    if (phone.loaded()) phone.unload(); // the other one is loaded by the next message
                    a.phoneChanged();
                });
                if (on && loaded && phone.loading == null) shown.summary = (TextView) ((LinearLayout) row.getChildAt(1)).getChildAt(1);
                row.setPadding(Ui.dp(a, 16), Ui.dp(a, 6), Ui.dp(a, 2), Ui.dp(a, 6));
                row.addView(more(a, e));
                Rows.add(card, row);
                if (on) controls(a, box, card, shown, e, info, loaded);
            }
            box.addView(card, gap(a, 4));
        }

        // a file on its way
        if (transfer != null) {
            LinearLayout head = Ui.row(a);
            head.addView(Rows.words(a, transfer.name, ""), Ui.lp(0, Ui.WRAP, 1));
            boolean copying = "copying".equals(transfer.phase);
            TextView stop = Ui.small(a, copying ? "Cancel" : "Pause", Ui.PLAIN);
            stop.setContentDescription((copying ? "Cancel copying " : "Pause the download of ") + transfer.name);
            stop.setOnClickListener(v -> models.cancel());
            head.addView(stop);
            box.addView(head, gap(a, 14));
            shown.progressText = Ui.text(a, progress(transfer), 13.5f, R.color.muted);
            box.addView(shown.progressText, gap(a, 0));
            shown.progressBar = Ui.column(a);
            if (transfer.total > 0) shown.progressBar.addView(Ui.bar(a, transfer.done / (float) transfer.total), Ui.lp(Ui.MATCH, Ui.WRAP));
            box.addView(shown.progressBar, gap(a, 6));
        }
        if (models.problem != null) box.addView(Ui.text(a, models.problem, 14, R.color.danger), gap(a, 10));

        // what the server has
        LinearLayout get = Rows.card(a);
        for (PhoneModels.Entry e : offered) {
            if (models.installed(e.id) != null || transfer != null && transfer.id.equals(e.id)) continue;
            long have = models.partial(e);
            String note = models.memoryNote(e), state = Ui.bytes(e.size) + (e.sha256.isEmpty() ? " · being checked by the server" : have > 0 ? " · " + Ui.bytes(have) + " done" : "");
            String wrong = e.error != null ? e.error : note;
            CharSequence sub = wrong == null ? state : android.text.TextUtils.concat(state, "\n", Sheets.warning(a, wrong));
            LinearLayout row = Rows.row(a, 0, e.name, sub);
            row.setPadding(Ui.dp(a, 16), Ui.dp(a, 6), Ui.dp(a, 8), Ui.dp(a, 6));
            if (have > 0 && transfer == null) {
                ImageView drop = Ui.quietIcon(a, R.drawable.ic_delete, "Delete the part of " + e.name + " downloaded so far");
                drop.setOnClickListener(v -> a.confirm("Delete the partial download?", "This frees " + Ui.bytes(have) + ".", "Delete", true, () -> models.delete(e)));
                row.addView(drop);
            }
            TextView load = Ui.small(a, have > 0 ? "Resume" : "Download", installed.isEmpty() ? Ui.PRIMARY : Ui.QUIET);
            load.setContentDescription((have > 0 ? "Resume the download of " : "Download ") + e.name);
            Ui.enable(load, transfer == null && e.error == null && !e.sha256.isEmpty());
            load.setOnClickListener(v -> models.download(e));
            row.addView(load, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), Ui.dp(a, 6), 0, 0, 0));
            Rows.add(get, row);
        }
        String none = models.listProblem != null && (a.serverKnown() || installed.isEmpty()) ? models.listProblem
                : get.getChildCount() == 0 && installed.isEmpty() && transfer == null
                ? a.serverKnown() ? "The server has no model for the phone. Import a .gguf file instead." : "The server's models are not listed yet." : null;
        if (get.getChildCount() > 0 || none != null) box.addView(Rows.title(a, "Get a model"), gap(a, 20));
        if (none != null) {
            TextView why = Ui.text(a, none, 14, R.color.muted);
            why.setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0);
            box.addView(why, gap(a, 4));
        }
        if (get.getChildCount() > 0) box.addView(get, gap(a, 6));

        LinearLayout foot = Rows.card(a);
        LinearLayout bring = Rows.add(foot, Rows.action(a, R.drawable.ic_download, "Import a .gguf file", null, false, a::importModel));
        Ui.enable(bring, transfer == null);
        Rows.add(foot, Rows.action(a, R.drawable.ic_redo, "Refresh the list", null, false, () -> models.refresh(null)));
        box.addView(foot, gap(a, 16));
    }

    /** Under the model that is used: loading and unloading it, the size of its context, and while it is loaded the full figures. */
    private static void controls(MainActivity a, LinearLayout box, LinearLayout card, Shown shown, PhoneModels.Entry e, JSONObject info, boolean loaded) {
        Phone phone = a.app.phone;
        PhoneModels models = phone.models;
        boolean loading = phone.loading != null;
        LinearLayout under = Ui.column(a);
        under.setPadding(Ui.dp(a, 52), 0, Ui.dp(a, 14), Ui.dp(a, 6));
        if (phone.loadError != null) under.addView(Ui.text(a, phone.loadError, 14, R.color.danger), gap(a, 0));

        int chosen = models.chosenContext(), auto = models.contextFor(e);
        LinearLayout buttons = Ui.row(a);
        TextView load = Ui.small(a, loading ? "Stop loading" : loaded ? "Unload" : "Load now", Ui.PLAIN);
        load.setBackground(Ui.inset(Ui.ripple(a, Ui.round(a, Ui.color(a, R.color.surface), 18), 18), Ui.dp(a, 6)));
        load.setOnClickListener(v -> {
            if (loaded || loading) phone.unload();
            else phone.load();
        });
        buttons.addView(load);
        TextView context = Ui.small(a, "Context: " + Ui.shortCount(chosen > 0 ? chosen : auto), Ui.PLAIN);
        context.setBackground(Ui.inset(Ui.ripple(a, Ui.round(a, Ui.color(a, R.color.surface), 18), 18), Ui.dp(a, 6)));
        context.setContentDescription("Context: " + Ui.count(chosen > 0 ? chosen : auto) + " tokens" + (chosen > 0 ? "" : ", chosen automatically") + ". Change");
        context.setOnClickListener(v -> {
            Menu menu = new Menu(a).title("Context size");
            for (int size : new int[]{0, 2048, 4096, 8192, 16384, 32768}) {
                menu.pick(size == 0 ? "Automatic" : Ui.count(size) + " tokens", size == 0 ? "Fits this phone's memory: " + Ui.count(auto) : null, size == chosen, () -> {
                    models.setContext(size);
                    if (phone.loaded() && !phone.busy()) {
                        phone.unload(); // the size is fixed when a model is loaded
                        Ui.toast(a, "Your next message loads the model with the new size.");
                    }
                    paint(a, box);
                });
            }
            menu.show(context, false);
        });
        buttons.addView(context, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), Ui.dp(a, 8), 0, 0, 0));
        under.addView(buttons);

        if (loaded && !loading) {
            TextView toggle = Ui.action(a, "");
            shown.detailsToggle = toggle;
            shown.engine = Ui.text(a, engine(info), 12.5f, R.color.muted);
            shown.engine.setTextIsSelectable(true); // to copy into a note when comparing builds
            toggle.setOnClickListener(v -> {
                shown.details = !shown.details;
                Motion.change(box);
                details(shown);
            });
            details(shown);
            // the action's own padding is taken back so that its words line up with the name
            under.addView(toggle, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), -Ui.dp(a, 10), 0, 0, 0));
            under.addView(shown.engine, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, Ui.dp(a, 6)));
        }
        card.addView(under, Ui.lp(Ui.MATCH, Ui.WRAP));
    }

    private static final String[][] GROUPS = {
            {"Looks things up on the phone", "time", "calendar", "contacts", "location", "device", "messages"},
            {"Goes online", "weather", "web", "desktop"},
            {"Does things on the phone", "timer", "alarm", "event", "directions", "app", "call", "sms", "media", "volume", "flashlight"},
    };

    private static int icon(String tool) {
        switch (tool) {
            case "time": case "timer": return R.drawable.ic_clock;
            case "calendar": return R.drawable.ic_calendar;
            case "contacts": return R.drawable.ic_person;
            case "location": return R.drawable.ic_place;
            case "device": return R.drawable.ic_battery;
            case "weather": return R.drawable.ic_cloud;
            case "web": return R.drawable.ic_globe;
            case "desktop": return R.drawable.ic_desktop;
            case "alarm": return R.drawable.ic_bell;
            case "event": return R.drawable.ic_calendar;
            case "directions": return R.drawable.ic_route;
            case "app": return R.drawable.ic_apps;
            case "call": return R.drawable.ic_call;
            case "media": return R.drawable.ic_play;
            case "volume": return R.drawable.ic_volume;
            case "flashlight": return R.drawable.ic_torch;
            case "messages": return R.drawable.ic_inbox;
            default: return R.drawable.ic_message;
        }
    }

    /** What the model on the phone may use. These are the phone's own choices, for every chat it answers in. */
    static void tools(MainActivity a) {
        Phone phone = a.app.phone;
        LinearLayout box = Sheets.sheet(a, "Tools on this phone");
        Dialog dialog = Sheets.dialog(box);
        TextView about = Ui.text(a, "For every chat this phone answers. Fewer tools make replies start sooner.", 14, R.color.muted);
        about.setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0);
        box.addView(about, gap(a, 0));
        LinearLayout rows = Ui.column(a);
        box.addView(rows, gap(a, 0));
        Runnable[] paint = new Runnable[1];
        paint[0] = () -> {
            rows.removeAllViews();
            List<String> placed = new ArrayList<>();
            for (int g = 0; g <= GROUPS.length; g++) {
                LinearLayout card = Rows.card(a);
                // in the order of the group, which is made for reading. Phone.TOOLS has the order the model is given.
                for (int k = 1; g < GROUPS.length && k < GROUPS[g].length; k++) {
                    for (String[] tool : Phone.TOOLS) {
                        if (!tool[0].equals(GROUPS[g][k])) continue;
                        placed.add(tool[0]);
                        row(a, card, tool[0], tool[1], paint);
                    }
                }
                // a tool that is in no group is not lost: it stands at the end
                for (String[] tool : Phone.TOOLS) if (g == GROUPS.length && !placed.contains(tool[0])) row(a, card, tool[0], tool[1], paint);
                if (card.getChildCount() == 0) continue;
                rows.addView(Rows.title(a, g < GROUPS.length ? GROUPS[g][0] : "Other"), gap(a, g == 0 ? 14 : 20));
                rows.addView(card, gap(a, 6));
            }
        };
        paint[0].run();
        // notification access is given in Android's settings: what the rows say about it is read again on the way back
        boolean[] had = {Notices.granted(a)};
        box.getViewTreeObserver().addOnWindowFocusChangeListener(focused -> {
            boolean has = Notices.granted(a);
            if (!focused || has == had[0]) return;
            had[0] = has;
            paint[0].run();
            a.renderTools();
        });
        dialog.show();
    }

    /** One tool. What is said under its name is only what matters for the choice: where something goes, or what happens unasked. */
    private static void row(MainActivity a, LinearLayout card, String key, String label, Runnable[] paint) {
        Phone phone = a.app.phone;
        boolean onOff = "time".equals(key);
        String mode = phone.toolMode(key), now = onOff && "ask".equals(mode) ? "allow" : mode;
        boolean on = !"off".equals(now), allowed = "allow".equals(now);
        String sub = null, warning = null;
        switch (key) {
            case "weather":
                sub = "The place goes to open-meteo.com";
                break;
            case "web":
                sub = "Search words go to your server" + (phone.webService.isEmpty() ? "" : " and " + phone.webService);
                if (!phone.serverReachable) warning = "Not usable now: no connection to the server";
                else if (!phone.webAvailable) warning = "Not usable now: turned off on the server";
                break;
            case "desktop":
                sub = "The question goes to your server";
                if (!phone.serverReachable) warning = "Not usable now: no connection to the server";
                else if (!phone.desktopReady) warning = "Not usable now: the desktop model is off";
                break;
            case "location":
                sub = phone.locationExact ? "Exact coordinates" : "Rounded to about a kilometre";
                break;
            case "call":
                boolean direct = a.checkSelfPermission(android.Manifest.permission.CALL_PHONE) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                if (allowed) warning = "Calls without asking you";
                else if (!direct) sub = "Opens the dialer until Android allows calls";
                break;
            case "sms":
                if (allowed && phone.smsDirect()) warning = "Sends without asking you";
                else if (!phone.smsDirect()) sub = "Opens the message for you to send";
                break;
            case "event":
                sub = "Opens the event for you to save";
                break;
            case "messages":
                sub = "Those waiting in your notifications";
                if (!Notices.granted(a)) warning = "Not usable now: no notification access";
                break;
            default:
                break;
        }
        if (warning != null && !on) warning = null;
        CharSequence line = warning == null ? sub : sub == null ? Sheets.warning(a, warning) : android.text.TextUtils.concat(sub, "\n", Sheets.warning(a, warning));
        LinearLayout[] row = new LinearLayout[1];
        row[0] = Rows.choice(a, icon(key), label, line, Sheets.modeName(now, onOff), on, () -> Sheets.toolMenu(a, row[0], label, now, onOff, true, to -> {
            phone.setToolMode(key, to);
            paint[0].run();
            a.renderTools();
        }));
        Rows.add(card, row[0]);
        if ("sms".equals(key) && on) {
            // how a message leaves: written into the messaging app for you to send, or sent by this app
            LinearLayout how = Rows.toggle(a, 0, "Send without the messaging app", phone.smsDirect() ? "Android may need “Allow restricted settings” for this app" : null, phone.smsDirect(), value -> {
                phone.setSmsDirect(value);
                paint[0].run();
            });
            how.setPadding(Ui.dp(a, 52), Ui.dp(a, 6), Ui.dp(a, 14), Ui.dp(a, 6));
            card.addView(how, Ui.lp(Ui.MATCH, Ui.WRAP));
        }
        if (("messages".equals(key) || "media".equals(key)) && on && !Notices.granted(a)) {
            // the one thing here that Android's settings have to be opened for: only Android can give it, and only to you
            String what = "media".equals(key) ? "To name what is playing. " : "";
            LinearLayout give = Rows.link(a, 0, "Give notification access", what + "Android may need “Allow restricted settings” for this app", null, () -> {
                try {
                    a.startActivity(Notices.settings(a));
                } catch (RuntimeException e) {
                    try {
                        a.startActivity(new android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
                    } catch (RuntimeException none) {
                        Ui.toast(a, "Android's settings have it under Notifications: notification access.");
                    }
                }
            });
            give.setPadding(Ui.dp(a, 52), Ui.dp(a, 6), Ui.dp(a, 14), Ui.dp(a, 6));
            card.addView(give, Ui.lp(Ui.MATCH, Ui.WRAP));
        }
    }
}
