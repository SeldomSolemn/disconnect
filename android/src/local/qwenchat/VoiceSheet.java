package local.qwenchat;

import android.app.Dialog;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

/** The voice sheet: the microphone and hands-free switches, whose voice it is, and the files they need. */
final class VoiceSheet {
    private VoiceSheet() {}

    /** What is drawn now: a download's progress changes one line, and only something else makes the rows again. */
    private static final class Shown {
        String signature = "";
        TextView progress;
        LinearLayout bar;
    }

    static void show(MainActivity a) {
        LinearLayout box = Sheets.sheet(a, "Voice");
        Dialog dialog = Sheets.dialog(box);
        Voice voice = a.app.voice;
        if (!voice.possible()) {
            box.addView(Ui.text(a, LocalLlama.problem(), 15, R.color.muted), Rows.gap(a, 4));
            dialog.show();
            return;
        }
        LinearLayout body = Ui.column(a);
        body.setTag(new Shown());
        box.addView(body, Rows.gap(a, 0));
        Runnable paint = () -> paint(a, body);
        a.voiceSheet = paint;
        dialog.setOnDismissListener(d -> {
            if (a.voiceSheet == paint) a.voiceSheet = null;
            voice.stopPreview(); // a sample of a voice that is still being said ends with the sheet
        });
        paint.run();
        voice.files.store.refresh(null); // what the server offers now; the sheet repaints when it has answered
        voice.warm(); // the names of the voices are in the file
        dialog.show();
    }

    private static String seconds(long ms) {
        return String.format(Locale.US, "%.1f s", ms / 1000.0);
    }

    private static String progress(PhoneModels.Transfer t) {
        return ("checking".equals(t.phase) ? "Checking " : "Downloading ") + t.name
                + (t.total > 0 ? " · " + Math.min(100, Math.round(100.0 * t.done / t.total)) + "%" : "");
    }

    private static void paint(MainActivity a, LinearLayout body) {
        Voice voice = a.app.voice;
        VoiceFiles files = voice.files;
        PhoneModels store = files.store;
        PhoneModels.Transfer transfer = store.transfer();
        List<PhoneModels.Entry> missing = files.missing(false), newer = files.missing(true);
        List<String> voices = voice.voices();
        String chosen = a.prefs.voiceName(), active = voices.isEmpty() || voices.contains(chosen) ? chosen : voices.get(0);
        JSONObject times = voice.times();
        long size = 0;
        for (String role : VoiceFiles.ROLES) if (files.have(role) != null) size += files.have(role).size;

        Shown shown = (Shown) body.getTag();
        String signature = (transfer == null ? "" : transfer.id + transfer.phase) + "|" + missing.size() + "|" + newer.size() + "|" + size + "|" + store.problem
                + "|" + voices + active + "|" + a.prefs.voiceButton() + a.prefs.handsFree() + "|" + times;
        if (signature.equals(shown.signature)) {
            if (transfer != null && shown.progress != null) {
                shown.progress.setText(progress(transfer));
                shown.bar.removeAllViews();
                if (transfer.total > 0) shown.bar.addView(Ui.bar(a, transfer.done / (float) transfer.total), Ui.lp(Ui.MATCH, Ui.WRAP));
            }
            return;
        }
        shown.signature = signature;
        shown.progress = null;
        body.removeAllViews();

        // nothing works without the files, so getting them comes first
        if (transfer != null) {
            LinearLayout row = Ui.row(a);
            shown.progress = Ui.text(a, progress(transfer), 15, R.color.text);
            row.addView(shown.progress, Ui.lp(0, Ui.WRAP, 1));
            TextView stop = Ui.small(a, "Pause", Ui.PLAIN);
            stop.setOnClickListener(v -> files.stop());
            row.addView(stop);
            body.addView(row, Rows.gap(a, 0));
            shown.bar = Ui.column(a);
            if (transfer.total > 0) shown.bar.addView(Ui.bar(a, transfer.done / (float) transfer.total), Ui.lp(Ui.MATCH, Ui.WRAP));
            body.addView(shown.bar, Rows.gap(a, 4));
        } else if (!missing.isEmpty() || !newer.isEmpty()) {
            boolean first = !missing.isEmpty();
            if (first) body.addView(Ui.text(a, "Talk to the model and hear its answer. Both happen on this phone.", 15, R.color.muted), Rows.gap(a, 0));
            TextView get = Ui.button(a, (first ? "Download voice files (" : "Update voice files (") + Ui.bytes(VoiceFiles.bytes(first ? missing : newer)) + ")", Ui.PRIMARY);
            get.setOnClickListener(v -> {
                a.notificationsWanted(); // the download goes on when the app leaves the screen, with a notice
                files.fetch(!first);
            });
            body.addView(get, Rows.gap(a, 12));
        }
        if (store.problem != null) body.addView(Ui.text(a, store.problem, 14, R.color.danger), Rows.gap(a, 8));

        LinearLayout controls = Rows.card(a);
        Rows.add(controls, Rows.toggle(a, R.drawable.ic_mic, "Microphone button", a.prefs.voiceButton() ? null : "Type /voice to come back here", a.prefs.voiceButton(), on -> {
            a.prefs.setVoiceButton(on);
            if (!on) voice.quiet();
            a.voiceChanged();
        }));
        Rows.add(controls, Rows.toggle(a, R.drawable.ic_redo, "Hands-free", "Listens again after each answer", a.prefs.handsFree(), on -> {
            a.prefs.setHandsFree(on);
            a.voiceChanged();
        }));
        if (voices.size() > 1) {
            LinearLayout[] who = new LinearLayout[1];
            who[0] = Rows.choice(a, R.drawable.ic_person, "Voice", null, active, true, () -> {
                Menu menu = new Menu(a);
                for (String name : voices) menu.pick(name, null, name.equals(active), () -> {
                    a.prefs.setVoiceName(name);
                    a.voiceChanged();
                    voice.preview(name); // a sample of it, said on the phone
                });
                menu.show(who[0], true);
            });
            Rows.add(controls, who[0]);
        }
        body.addView(controls, Rows.gap(a, body.getChildCount() == 0 ? 0 : 18));

        if (size > 0 && transfer == null) {
            LinearLayout card = Rows.card(a);
            Rows.add(card, Rows.action(a, R.drawable.ic_delete, "Delete voice files", "Frees " + Ui.bytes(size), true,
                    () -> a.confirm("Delete the voice files?", "Voice stops working until you download them again.", "Delete", true, () -> {
                        voice.quiet();
                        files.delete();
                    })));
            body.addView(card, Rows.gap(a, 14));
        }

        StringBuilder said = new StringBuilder();
        if (times.has("heard_ms")) said.append("heard in ").append(seconds(times.optLong("heard_ms")));
        if (times.has("to_first_sound_ms")) said.append(said.length() == 0 ? "" : ", ").append("answered aloud after ").append(seconds(times.optLong("to_first_sound_ms")));
        else if (times.has("first_sound_ms")) said.append(said.length() == 0 ? "" : ", ").append("first sound after ").append(seconds(times.optLong("first_sound_ms")));
        if (said.length() > 0) {
            TextView last = Ui.text(a, "Last time: " + said, 13, R.color.muted);
            last.setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0);
            body.addView(last, Rows.gap(a, 12));
        }
    }
}
