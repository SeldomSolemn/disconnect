package local.qwenchat;

import android.app.Dialog;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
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
        return Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(a, topDp), 0, 0);
    }

    private static LinearLayout.LayoutParams after(MainActivity a) {
        return Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), Ui.dp(a, 8), 0, 0, 0);
    }

    private static TextView small(MainActivity a, String label, int kind) {
        TextView button = Ui.button(a, label, kind);
        button.setTextSize(14);
        button.setPadding(Ui.dp(a, 12), Ui.dp(a, 8), Ui.dp(a, 12), Ui.dp(a, 8));
        return button;
    }

    private static void enable(View view, boolean on) {
        view.setEnabled(on);
        view.setAlpha(on ? 1f : 0.45f);
    }

    /** The name over a group of rows, such as "Installed". */
    private static TextView group(MainActivity a, String label) {
        TextView t = Ui.text(a, label, 13, R.color.muted);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    /** A model's name in bold over a muted second line, the words of a row. */
    private static LinearLayout words(MainActivity a, String name, String second) {
        LinearLayout words = Ui.column(a);
        TextView title = Ui.text(a, name, 15, R.color.text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        words.addView(title);
        if (!second.isEmpty()) words.addView(Ui.text(a, second, 13, R.color.muted), gap(a, 1));
        return words;
    }

    /** One of several choices side by side, the chosen one filled. */
    private static TextView choice(MainActivity a, LinearLayout row, String label, boolean chosen) {
        TextView option = Ui.text(a, label, 14.5f, chosen ? R.color.on_accent : R.color.text);
        option.setGravity(Gravity.CENTER);
        option.setPadding(Ui.dp(a, 10), Ui.dp(a, 9), Ui.dp(a, 10), Ui.dp(a, 9));
        option.setBackground(Ui.ripple(a, chosen ? Ui.round(a, Ui.color(a, R.color.accent), 10)
                : Ui.round(a, Ui.color(a, R.color.surface2), 10, Ui.color(a, R.color.border)), 10));
        if (chosen) option.setTypeface(Typeface.DEFAULT_BOLD);
        option.setClickable(true);
        LinearLayout.LayoutParams lp = Ui.lp(0, Ui.WRAP, 1);
        if (row.getChildCount() > 0) lp.leftMargin = Ui.dp(a, 6);
        row.addView(option, lp);
        return option;
    }

    private static String progress(PhoneModels.Transfer t) {
        String what = "checking".equals(t.phase) ? "Checking the file" : "copying".equals(t.phase) ? "Copying" : "starting".equals(t.phase) ? "Connecting" : "Downloading";
        if (t.total <= 0) return what + "… " + Ui.bytes(t.done);
        return what + "… " + Ui.bytes(Math.min(t.done, t.total)) + " of " + Ui.bytes(t.total) + " · " + Math.min(100, Math.round(100.0 * t.done / t.total)) + "%";
    }

    /** Opens or closes Details in place: the full figures of {@link #engine}. */
    private static void details(Shown shown) {
        if (shown.detailsToggle == null || shown.engine == null) return;
        shown.detailsToggle.setText(shown.details ? "Details ▾" : "Details ▸");
        shown.detailsToggle.setContentDescription(shown.details ? "Hide how the model computes on this phone" : "Show how the model computes on this phone");
        shown.engine.setVisibility(shown.details ? View.VISIBLE : View.GONE);
    }

    private static TextView delete(MainActivity a, PhoneModels.Entry e) {
        Phone phone = a.app.phone;
        PhoneModels models = phone.models;
        TextView delete = small(a, "Delete", Ui.DANGER);
        delete.setContentDescription("Delete " + e.name + " from this phone");
        delete.setOnClickListener(v -> a.confirm("Delete " + e.name + " from this phone? " + Ui.bytes(models.file(e).length())
                + " become free. The chats stay.", "Delete", () -> {
            if (e.id.equals(phone.loadedId)) phone.unload();
            models.delete(e);
        }));
        return delete;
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
            box.addView(Ui.text(a, LocalLlama.problem(), 13.5f, R.color.muted), gap(a, 4));
            return;
        }

        // the files that are here, the one that is used first and with its controls
        box.addView(group(a, "Installed"), gap(a, 4));
        if (installed.isEmpty()) box.addView(Ui.text(a, "No model on this phone yet.", 13.5f, R.color.muted), gap(a, 6));
        if (active == null && phone.loadError != null) box.addView(Ui.text(a, phone.loadError, 13.5f, R.color.danger), gap(a, 6));
        List<PhoneModels.Entry> order = new ArrayList<>();
        if (active != null) order.add(active);
        for (PhoneModels.Entry e : installed) if (active == null || !e.id.equals(active.id)) order.add(e);
        for (PhoneModels.Entry e : order) {
            if (e == active) {
                box.addView(card(a, box, shown, e, info, loaded), gap(a, 8));
                continue;
            }
            LinearLayout row = Ui.row(a);
            row.addView(words(a, e.name, Ui.bytes(models.file(e).length()) + (e.imported ? " · imported" : "")), Ui.lp(0, Ui.WRAP, 1));
            TextView use = small(a, "Use", Ui.PLAIN);
            use.setContentDescription("Use " + e.name);
            enable(use, !phone.busy());
            // the whole row does what Use does, so that the small button need not be hit; Delete stays its own button,
            // and a button that is tapped takes the tap itself
            View.OnClickListener select = v -> {
                models.setActive(e.id);
                if (phone.loaded()) phone.unload(); // the other one is loaded by the next message
                a.phoneChanged();
            };
            use.setOnClickListener(select);
            row.setOnClickListener(select);
            row.setClickable(!phone.busy());
            row.setContentDescription("Use " + e.name);
            row.setBackground(Ui.ripple(a, null, 10));
            row.setPadding(Ui.dp(a, 13), Ui.dp(a, 6), Ui.dp(a, 13), Ui.dp(a, 6));
            row.addView(use, after(a));
            row.addView(delete(a, e), after(a));
            LinearLayout.LayoutParams lp = gap(a, 6);
            box.addView(row, lp);
        }

        // a file on its way
        if (transfer != null) {
            LinearLayout head = Ui.row(a);
            head.addView(words(a, transfer.name, ""), Ui.lp(0, Ui.WRAP, 1));
            boolean copying = "copying".equals(transfer.phase);
            TextView stop = small(a, copying ? "Cancel" : "Pause", Ui.PLAIN);
            stop.setContentDescription((copying ? "Cancel copying " : "Pause the download of ") + transfer.name);
            stop.setOnClickListener(v -> models.cancel());
            head.addView(stop, after(a));
            box.addView(head, gap(a, 14));
            shown.progressText = Ui.text(a, progress(transfer), 13, R.color.muted);
            box.addView(shown.progressText, gap(a, 2));
            shown.progressBar = Ui.column(a);
            if (transfer.total > 0) shown.progressBar.addView(Ui.bar(a, transfer.done / (float) transfer.total), Ui.lp(Ui.MATCH, Ui.WRAP));
            box.addView(shown.progressBar, gap(a, 6));
        }
        if (models.problem != null) box.addView(Ui.text(a, models.problem, 13.5f, R.color.danger), gap(a, 10));

        // what the server has
        List<PhoneModels.Entry> more = new ArrayList<>();
        for (PhoneModels.Entry e : offered) {
            if (models.installed(e.id) == null && !(transfer != null && transfer.id.equals(e.id))) more.add(e);
        }
        String none = null;
        if (more.isEmpty() && installed.isEmpty() && transfer == null) {
            none = models.listProblem != null ? models.listProblem
                    : a.serverKnown() ? "The server offers no model for the phone yet." : "The server's list of models is not in yet.";
        } else if (models.listProblem != null && a.serverKnown()) {
            none = models.listProblem;
        }
        if (!more.isEmpty() || none != null) box.addView(group(a, "Available"), gap(a, 20));
        for (PhoneModels.Entry e : more) {
            long have = models.partial(e);
            String state = e.error != null ? e.error : e.sha256.isEmpty() ? "the server is still working out its checksum" : have > 0 ? Ui.bytes(have) + " downloaded so far" : "";
            LinearLayout row = Ui.row(a);
            LinearLayout words = Ui.column(a);
            TextView name = Ui.text(a, e.name, 15, R.color.text);
            name.setTypeface(Typeface.DEFAULT_BOLD);
            words.addView(name);
            words.addView(Ui.text(a, Ui.bytes(e.size) + (state.isEmpty() ? "" : " · " + state), 13, e.error != null ? R.color.warn : R.color.muted), gap(a, 1));
            row.addView(words, Ui.lp(0, Ui.WRAP, 1));
            if (have > 0 && transfer == null) {
                TextView drop = small(a, "Discard", Ui.PLAIN);
                drop.setContentDescription("Discard the part of " + e.name + " downloaded so far");
                drop.setOnClickListener(v -> models.delete(e));
                row.addView(drop, after(a));
            }
            TextView get = small(a, have > 0 ? "Continue" : "Download", Ui.PRIMARY);
            get.setContentDescription((have > 0 ? "Continue the download of " : "Download ") + e.name);
            enable(get, transfer == null && e.error == null && !e.sha256.isEmpty());
            get.setOnClickListener(v -> models.download(e));
            row.addView(get, after(a));
            box.addView(row, gap(a, 10));
            String note = models.memoryNote(e);
            if (note != null) box.addView(Ui.text(a, note, 13, R.color.warn), gap(a, 4));
        }
        if (none != null) box.addView(Ui.text(a, none, 13.5f, R.color.muted), gap(a, 6));

        LinearLayout foot = Ui.row(a);
        TextView bring = small(a, "Import .gguf", Ui.PLAIN);
        bring.setContentDescription("Import a .gguf model file from this phone");
        enable(bring, transfer == null);
        bring.setOnClickListener(v -> a.importModel());
        foot.addView(bring);
        TextView again = small(a, "Refresh", Ui.PLAIN);
        again.setContentDescription("Ask the server for its list of models again");
        again.setOnClickListener(v -> models.refresh(null));
        foot.addView(again, after(a));
        box.addView(foot, gap(a, 20));
    }

    /**
     * The model that is used, highlighted: its state in one line, loading and unloading, the size of its context,
     * deleting, and while it is loaded the full figures behind Details.
     */
    private static LinearLayout card(MainActivity a, LinearLayout box, Shown shown, PhoneModels.Entry e, JSONObject info, boolean loaded) {
        Phone phone = a.app.phone;
        PhoneModels models = phone.models;
        boolean loading = phone.loading != null;
        boolean live = loaded && !loading;
        LinearLayout card = Ui.column(a);
        card.setBackground(Ui.round(a, Ui.color(a, R.color.surface2), 12, Ui.color(a, R.color.accent)));
        card.setPadding(Ui.dp(a, 12), Ui.dp(a, 10), Ui.dp(a, 12), Ui.dp(a, 10));

        LinearLayout top = Ui.row(a);
        String state = loading ? "Loading…" : live ? summary(info) : "Not loaded · " + Ui.bytes(models.file(e).length());
        LinearLayout words = words(a, e.name, state);
        if (live) shown.summary = (TextView) words.getChildAt(1);
        top.addView(words, Ui.lp(0, Ui.WRAP, 1));
        top.addView(delete(a, e), after(a));
        card.addView(top);
        if (phone.loadError != null) card.addView(Ui.text(a, phone.loadError, 13.5f, R.color.danger), gap(a, 6));

        LinearLayout row = Ui.row(a);
        if (loaded || loading) {
            TextView unload = small(a, loading ? "Stop loading" : "Unload", Ui.PLAIN);
            unload.setContentDescription(loading ? "Stop loading the model" : "Unload the model from the phone's memory");
            unload.setOnClickListener(v -> phone.unload());
            row.addView(unload);
        } else {
            TextView load = small(a, "Load", Ui.PLAIN);
            load.setContentDescription("Load " + e.name + " into the phone's memory now");
            load.setOnClickListener(v -> phone.load());
            row.addView(load);
        }
        int chosen = models.chosenContext(), auto = models.contextFor(e);
        TextView context = small(a, "Context: " + (chosen > 0 ? Ui.shortCount(chosen) : "auto, " + Ui.shortCount(auto)) + "  ▾", Ui.PLAIN);
        context.setContentDescription("Context: " + (chosen > 0 ? Ui.count(chosen) + " tokens" : "by this phone's memory, " + Ui.count(auto) + " tokens")
                + ". Opens a list of sizes.");
        context.setOnClickListener(v -> {
            PopupMenu menu = new PopupMenu(a, context);
            int[] sizes = {0, 2048, 4096, 8192, 16384, 32768};
            for (int i = 0; i < sizes.length; i++) {
                menu.getMenu().add(0, i, i, (sizes[i] == 0 ? "By this phone's memory" : Ui.count(sizes[i]) + " tokens") + (sizes[i] == chosen ? "  ✓" : ""));
            }
            menu.setOnMenuItemClickListener(item -> {
                models.setContext(sizes[item.getItemId()]);
                if (phone.loaded() && !phone.busy()) {
                    phone.unload(); // the size is fixed when a model is loaded
                    Ui.toast(a, "The model was unloaded. It is loaded with the new size by the next message.");
                }
                paint(a, box);
                return true;
            });
            menu.show();
        });
        row.addView(context, after(a));
        card.addView(row, gap(a, 10));

        if (live) {
            TextView toggle = Ui.action(a, "");
            shown.detailsToggle = toggle;
            shown.engine = Ui.text(a, engine(info), 12.5f, R.color.muted);
            shown.engine.setTextIsSelectable(true); // to copy into a note when comparing builds
            toggle.setOnClickListener(v -> {
                shown.details = !shown.details;
                details(shown);
            });
            details(shown);
            // the action's own padding is taken back so that its words line up with the name
            card.addView(toggle, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), -Ui.dp(a, 8), Ui.dp(a, 4), 0, 0));
            card.addView(shown.engine, gap(a, 2));
        }
        return card;
    }

    /** What the model on the phone may use. These are the phone's own choices, for every chat it answers in. */
    static void tools(MainActivity a) {
        Phone phone = a.app.phone;
        LinearLayout box = Sheets.sheet(a, "Tools of the phone's model");
        Dialog dialog = Sheets.dialog(box);
        box.addView(Ui.text(a, "What the model on this phone may use, in every chat it answers. “Ask first”: every use waits for your yes, "
                + "and you see exactly what would be done. “Allow”: it is used without asking. Web search and the desktop model go through "
                + "your server and the weather comes from open-meteo.com; everything else is done on the phone and needs no connection. "
                + "The model reads the list of its tools before every conversation: turning off what you do not use makes it start sooner.",
                14, R.color.muted), gap(a, 2));
        LinearLayout rows = Ui.column(a);
        box.addView(rows, gap(a, 4));
        Runnable[] paint = new Runnable[1];
        paint[0] = () -> {
            rows.removeAllViews();
            for (String[] tool : Phone.TOOLS) {
                String key = tool[0], now = phone.toolMode(key);
                TextView name = Ui.text(a, tool[1], 15.5f, R.color.text);
                name.setTypeface(Typeface.DEFAULT_BOLD);
                rows.addView(name, gap(a, 18));
                String detail, missing = null, warning = null;
                switch (key) {
                    case "time":
                        detail = "Each of your messages is given to the model with the day, the date, the time and the time zone it was sent in, from the phone's clock.";
                        break;
                    case "weather":
                        detail = "The weather now, today and tomorrow, from open-meteo.com, a free service without an account. It is told the place the model "
                                + "asks about, or without one this phone's approximate position, rounded to about a kilometre. Nothing else is sent.";
                        break;
                    case "calendar":
                        detail = "Reads the next events from the calendars on this phone, at most 15. They are given to the model and stay in the chat.";
                        break;
                    case "device":
                        detail = "The battery's charge, whether it is charging, and whether the phone is on Wi-Fi, on the mobile network or offline.";
                        break;
                    case "location":
                        detail = "Where the phone is: its coordinates, " + (phone.locationExact ? "as exact as the phone knows them" : "rounded to about a kilometre")
                                + ", and the time zone. Nothing is looked up anywhere.";
                        break;
                    case "web":
                        detail = "A search made by your server" + (phone.webService.isEmpty() ? "" : ", with " + phone.webService) + ". The search words leave the phone.";
                        if (!phone.serverReachable) missing = "the server cannot be reached";
                        else if (!phone.webAvailable) missing = "web search is turned off on the server";
                        break;
                    case "timer":
                        detail = "Starts a timer in the phone's clock app.";
                        break;
                    case "alarm":
                        detail = "Sets an alarm in the phone's clock app.";
                        break;
                    case "directions":
                        detail = "Opens the maps app with directions to a place.";
                        break;
                    case "contacts":
                        detail = "Looks a name up in the contacts on this phone. At most five matches with their numbers are given to the model, and they stay in the chat.";
                        break;
                    case "call":
                        detail = a.checkSelfPermission(android.Manifest.permission.CALL_PHONE) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                ? "Places a call to a number."
                                : "Opens the dialer with the number, and you place the call. Android asks at the first call whether this app may place calls itself.";
                        if ("allow".equals(now)) warning = "Allowed: a call is started without asking you first.";
                        break;
                    case "sms":
                        detail = phone.smsDirect() ? "Sends a text message itself, once Android allows that. Until then the messaging app opens with the message written."
                                : "Opens the messaging app with the message written. You send it there.";
                        if ("allow".equals(now)) warning = phone.smsDirect() ? "Allowed: a message is sent without asking you first." : null;
                        break;
                    default:
                        detail = "The phone's model can put a question to the model on your server and use the answer. That model sees only the question.";
                        if (!phone.serverReachable) missing = "the server cannot be reached";
                        else if (!phone.desktopReady) missing = "no model is running on the server";
                        break;
                }
                rows.addView(Ui.text(a, detail, 13.5f, R.color.muted), gap(a, 2));
                if (missing != null && !"off".equals(now)) rows.addView(Ui.text(a, "Not offered to the model right now: " + missing + ".", 13.5f, R.color.warn), gap(a, 2));
                if (warning != null) rows.addView(Ui.text(a, warning, 13.5f, R.color.warn), gap(a, 2));
                String[][] choices = "time".equals(key) ? new String[][]{{"off", "Off"}, {"allow", "On"}}
                        : new String[][]{{"off", "Off"}, {"ask", "Ask first"}, {"allow", "Allow"}};
                if ("time".equals(key) && "ask".equals(now)) now = "allow";
                LinearLayout pick = Ui.row(a);
                for (String[] choice : choices) {
                    TextView option = choice(a, pick, choice[1], choice[0].equals(now));
                    option.setContentDescription(tool[1] + ": " + choice[1]);
                    option.setOnClickListener(v -> {
                        phone.setToolMode(key, choice[0]);
                        paint[0].run();
                        a.renderTools();
                    });
                }
                rows.addView(pick, gap(a, 8));
                if ("sms".equals(key) && !"off".equals(now)) {
                    // how a message leaves: written into the messaging app for you to send, or sent by this app
                    boolean direct = phone.smsDirect();
                    LinearLayout how = Ui.row(a);
                    how.setGravity(Gravity.CENTER_VERTICAL);
                    how.addView(Ui.text(a, "Direct SMS send", 14, R.color.text), Ui.lp(0, Ui.WRAP, 1));
                    LinearLayout onOff = Ui.row(a);
                    for (boolean value : new boolean[]{false, true}) {
                        TextView option = choice(a, onOff, value ? "On" : "Off", value == direct);
                        option.setContentDescription("Direct SMS send: " + (value ? "on" : "off"));
                        option.setOnClickListener(v -> {
                            phone.setSmsDirect(value);
                            paint[0].run();
                        });
                    }
                    how.addView(onOff, Ui.lp(Ui.dp(a, 132), Ui.WRAP));
                    rows.addView(how, gap(a, 10));
                    if (direct) {
                        rows.addView(Ui.text(a, "Android asks for the permission when the first message is to be sent. It may refuse it to an app that did not come "
                                + "from a store until “Allow restricted settings” is chosen for this app in Android's settings.", 13, R.color.muted), gap(a, 4));
                    }
                }
            }
        };
        paint[0].run();
        dialog.show();
    }
}
