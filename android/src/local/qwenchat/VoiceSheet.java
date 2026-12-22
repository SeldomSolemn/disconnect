package local.qwenchat;

import android.app.Dialog;
import android.graphics.Typeface;
import android.net.Uri;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** The voice sheet: the three files the voice needs, how the microphone behaves, and which voice reads. */
final class VoiceSheet {
    private VoiceSheet() {}

    private static LinearLayout.LayoutParams gap(MainActivity a, int topDp) {
        return Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(a, topDp), 0, 0);
    }

    private static TextView section(MainActivity a, String name) {
        TextView t = Ui.text(a, name, 15.5f, R.color.text);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, Ui.dp(a, 22), 0, 0);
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
        box.addView(Ui.text(a, "Talk to the model and hear its answer, with the desktop model and with the one on this phone. "
                + "What you say is turned into text on this phone, and the answer is read by a voice that runs on this phone. "
                + "No sound leaves it.", 14, R.color.muted), gap(a, 6));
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

    private static String from(List<PhoneModels.Entry> entries) {
        List<String> hosts = new ArrayList<>();
        for (PhoneModels.Entry e : entries) {
            String host = e.url.startsWith("/") ? "your server" : Uri.parse(e.url).getHost();
            if (host != null && !hosts.contains(host)) hosts.add(host);
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < hosts.size(); i++) out.append(i == 0 ? "" : i == hosts.size() - 1 ? " and " : ", ").append(hosts.get(i));
        return out.toString();
    }

    private static String seconds(long ms) {
        return String.format(Locale.US, "%.1f s", ms / 1000.0);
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
            if (e != null) have.append(have.length() == 0 ? "" : "\n").append(VoiceFiles.label(role)).append(": ").append(e.name).append(" · ").append(Ui.bytes(e.size));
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
            body.addView(Ui.text(a, (files.ready() ? "" : "The voice needs three files on this phone: one to hear, one to speak, one with the voices. ")
                    + "They are downloaded once, from " + from(missing) + ", and checked against their checksums. Nothing else is fetched, now or later.",
                    14, R.color.muted), gap(a, 6));
            TextView get = Ui.button(a, "Download (" + Ui.bytes(VoiceFiles.bytes(missing)) + ")", Ui.PRIMARY);
            get.setOnClickListener(v -> {
                a.notificationsWanted(); // the download goes on when the app leaves the screen, with a notice
                files.fetch(false);
            });
            body.addView(get, gap(a, 10));
        } else if (!newer.isEmpty()) {
            StringBuilder names = new StringBuilder();
            for (PhoneModels.Entry e : newer) names.append(names.length() == 0 ? "" : ", ").append(e.name);
            body.addView(Ui.text(a, "Other files are offered now: " + names + ", from " + from(newer) + ".", 14, R.color.muted), gap(a, 8));
            TextView get = Ui.button(a, "Replace with those (" + Ui.bytes(VoiceFiles.bytes(newer)) + ")", Ui.PLAIN);
            get.setOnClickListener(v -> files.fetch(true));
            body.addView(get, gap(a, 10));
        }
        if (store.problem != null) body.addView(Ui.text(a, store.problem, 14, R.color.danger), gap(a, 8));
        if (have.length() > 0 && transfer == null) {
            TextView delete = Ui.button(a, "Delete the voice files", Ui.DANGER);
            delete.setOnClickListener(v -> {
                voice.quiet();
                files.delete();
            });
            body.addView(delete, gap(a, 8));
        }

        body.addView(section(a, "Talking"));
        body.addView(Ui.text(a, "Hold the microphone and talk; let go, and it is sent. Or tap it and talk: it is sent when you stop talking. "
                + "While an answer is read, a tap stops the reading. Only the answer itself is read, never the model's thinking or its use of "
                + "tools, and code stays on the screen.", 14, R.color.muted), gap(a, 6));
        TextView button = Ui.button(a, "", Ui.PLAIN), hands = Ui.button(a, "", Ui.PLAIN), who = Ui.button(a, "", Ui.PLAIN);
        List<String> voices = voice.voices();
        String chosen = a.prefs.voiceName();
        button.setText(a.prefs.voiceButton() ? "Microphone in the message box: shown" : "Microphone in the message box: hidden");
        hands.setText(a.prefs.handsFree() ? "Hands-free: on. The microphone opens again after each answer" : "Hands-free: off");
        boolean known = voices.isEmpty() || voices.contains(chosen);
        who.setText("Voice: " + (known ? chosen : voices.get(0) + " (" + chosen + " is not in the voices file)") + (voices.size() > 1 ? "  ▾" : ""));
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
            int at = voices.indexOf(known ? chosen : voices.get(0));
            a.prefs.setVoiceName(voices.get((at + 1) % voices.size()));
            a.voiceChanged();
        });
        body.addView(button, gap(a, 10));
        body.addView(hands, gap(a, 8));
        body.addView(who, gap(a, 8));
        if (!a.prefs.voiceButton()) body.addView(Ui.text(a, "/voice in the message box opens this sheet again.", 13.5f, R.color.muted), gap(a, 6));

        JSONObject times = voice.times();
        if (times.length() > 0) {
            StringBuilder said = new StringBuilder();
            if (times.has("heard_ms")) {
                said.append(seconds(times.optLong("heard_audio_ms"))).append(" of speech written down in ").append(seconds(times.optLong("heard_ms"))).append('.');
            }
            if (times.has("first_sound_ms")) {
                said.append(said.length() == 0 ? "" : " ").append("The voice (").append(times.optString("voice")).append(") needed ")
                        .append(seconds(times.optLong("first_sound_ms"))).append(" for the first sound of a sentence.");
            }
            if (times.has("to_first_sound_ms")) {
                said.append(said.length() == 0 ? "" : " ").append("From your last word to the first sound of the answer: ")
                        .append(seconds(times.optLong("to_first_sound_ms"))).append('.');
            }
            body.addView(section(a, "The last time"));
            body.addView(Ui.text(a, said.toString(), 14, R.color.muted), gap(a, 6));
        }
    }
}
