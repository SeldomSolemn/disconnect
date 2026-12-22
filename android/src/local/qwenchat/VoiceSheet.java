package local.qwenchat;

import android.app.Dialog;
import android.graphics.Typeface;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

/** The voice sheet: voice files, controls, voice picker, and last-turn timings. */
final class VoiceSheet {
    private VoiceSheet() {}

    private static LinearLayout.LayoutParams gap(MainActivity a, int topDp) {
        return Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(a, topDp), 0, 0);
    }

    private static TextView section(MainActivity a, String name) {
        TextView t = Ui.text(a, name, 15.5f, R.color.text);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, Ui.dp(a, 18), 0, 0);
        return t;
    }

    static void show(MainActivity a) {
        LinearLayout box = Sheets.sheet(a, "Voice");
        Dialog dialog = Sheets.dialog(box);
        Voice voice = a.app.voice;
        if (!voice.possible()) {
            box.addView(Ui.text(a, LocalLlama.problem(), 14, R.color.muted), gap(a, 6));
            dialog.show();
            return;
        }
        LinearLayout body = Ui.column(a);
        box.addView(body, Ui.lp(Ui.MATCH, Ui.WRAP));
        Runnable paint = () -> paint(a, body);
        a.voiceSheet = paint;
        dialog.setOnDismissListener(d -> {
            if (a.voiceSheet == paint) a.voiceSheet = null;
        });
        paint.run();
        voice.files.store.refresh(null); // what the server offers now; the sheet repaints when it has answered
        voice.warm(); // the names of the voices are in the file
        dialog.show();
    }

    private static String seconds(long ms) {
        return String.format(Locale.US, "%.1f s", ms / 1000.0);
    }

    private static void pickVoice(MainActivity a, List<String> voices, String active) {
        LinearLayout box = Sheets.sheet(a, "Choose voice");
        Dialog picker = Sheets.dialog(box);
        for (int i = 0; i < voices.size(); i++) {
            String name = voices.get(i);
            TextView item = Ui.button(a, name, name.equals(active) ? Ui.PRIMARY : Ui.PLAIN);
            item.setOnClickListener(v -> {
                a.prefs.setVoiceName(name);
                picker.dismiss();
                a.voiceChanged();
            });
            box.addView(item, gap(a, i == 0 ? 10 : 8));
        }
        picker.show();
    }

    private static void paint(MainActivity a, LinearLayout body) {
        Voice voice = a.app.voice;
        VoiceFiles files = voice.files;
        PhoneModels store = files.store;
        PhoneModels.Transfer transfer = store.transfer();
        body.removeAllViews();

        body.addView(section(a, "Files"));
        List<PhoneModels.Entry> missing = files.missing(false), newer = files.missing(true);
        StringBuilder have = new StringBuilder();
        for (String role : VoiceFiles.ROLES) {
            PhoneModels.Entry e = files.have(role);
            if (e != null) have.append(have.length() == 0 ? "" : "\n").append(VoiceFiles.label(role)).append(" · ").append(Ui.bytes(e.size));
        }
        if (have.length() > 0) body.addView(Ui.text(a, have.toString(), 14, R.color.text), gap(a, 6));
        if (transfer != null) {
            String share = transfer.total > 0 ? " · " + Math.min(100, Math.round(100.0 * transfer.done / transfer.total)) + "%" : "";
            body.addView(Ui.text(a, ("checking".equals(transfer.phase) ? "Checking " : "Downloading ") + transfer.name + share, 14, R.color.text), gap(a, 8));
            if (transfer.total > 0) body.addView(Ui.bar(a, transfer.done / (float) transfer.total), gap(a, 6));
            TextView stop = Ui.button(a, "Stop", Ui.PLAIN);
            stop.setOnClickListener(v -> files.stop());
            body.addView(stop, gap(a, 10));
        } else if (!missing.isEmpty()) {
            TextView get = Ui.button(a, "Download voice files (" + Ui.bytes(VoiceFiles.bytes(missing)) + ")", Ui.PRIMARY);
            get.setOnClickListener(v -> {
                a.notificationsWanted(); // the download goes on when the app leaves the screen, with a notice
                files.fetch(false);
            });
            body.addView(get, gap(a, 10));
        } else if (!newer.isEmpty()) {
            TextView get = Ui.button(a, "Update voice files (" + Ui.bytes(VoiceFiles.bytes(newer)) + ")", Ui.PRIMARY);
            get.setOnClickListener(v -> {
                a.notificationsWanted();
                files.fetch(true);
            });
            body.addView(get, gap(a, 10));
        }
        if (store.problem != null) body.addView(Ui.text(a, store.problem, 14, R.color.danger), gap(a, 8));
        if (have.length() > 0 && transfer == null) {
            TextView delete = Ui.button(a, "Delete voice files", Ui.DANGER);
            delete.setOnClickListener(v -> {
                voice.quiet();
                files.delete();
            });
            body.addView(delete, gap(a, 8));
        }

        body.addView(section(a, "Controls"));
        TextView button = Ui.button(a, "", Ui.PLAIN), hands = Ui.button(a, "", Ui.PLAIN), who = Ui.button(a, "", Ui.PLAIN);
        List<String> voices = voice.voices();
        String chosen = a.prefs.voiceName();
        String active = voices.isEmpty() || voices.contains(chosen) ? chosen : voices.get(0);
        button.setText(a.prefs.voiceButton() ? "Mic button: on" : "Mic button: off");
        hands.setText(a.prefs.handsFree() ? "Hands-free: on" : "Hands-free: off");
        who.setText("Voice: " + active + (voices.size() > 1 ? "  ▾" : ""));
        button.setOnClickListener(v -> {
            a.prefs.setVoiceButton(!a.prefs.voiceButton());
            if (!a.prefs.voiceButton()) voice.quiet();
            a.voiceChanged();
        });
        hands.setOnClickListener(v -> {
            a.prefs.setHandsFree(!a.prefs.handsFree());
            a.voiceChanged();
        });
        who.setOnClickListener(v -> {
            if (voices.size() < 2) return;
            pickVoice(a, voices, active);
        });
        body.addView(button, gap(a, 10));
        body.addView(hands, gap(a, 8));
        body.addView(who, gap(a, 8));
        if (!a.prefs.voiceButton()) body.addView(Ui.text(a, "/voice reopens this menu.", 13.5f, R.color.muted), gap(a, 6));

        JSONObject times = voice.times();
        if (times.length() > 0) {
            StringBuilder said = new StringBuilder();
            if (times.has("heard_ms")) {
                said.append("Heard: ").append(seconds(times.optLong("heard_audio_ms"))).append(" in ").append(seconds(times.optLong("heard_ms")));
            }
            if (times.has("first_sound_ms")) {
                String used = times.optString("voice");
                said.append(said.length() == 0 ? "" : "\n")
                        .append(used.isEmpty() ? "Voice: " : "Voice (" + used + "): ")
                        .append(seconds(times.optLong("first_sound_ms"))).append(" first audio");
            }
            if (times.has("to_first_sound_ms")) {
                said.append(said.length() == 0 ? "" : "\n")
                        .append("Total to audio: ").append(seconds(times.optLong("to_first_sound_ms")));
            }
            if (said.length() > 0) {
                body.addView(section(a, "Last turn"));
                body.addView(Ui.text(a, said.toString(), 14, R.color.muted), gap(a, 6));
            }
        }
    }
}
