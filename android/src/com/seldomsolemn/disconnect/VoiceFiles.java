package com.seldomsolemn.disconnect;

import android.content.Context;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * The three files the voice needs on the phone: a whisper.cpp model that hears ("stt"), the Phonon model that
 * speaks ("tts") and the file with its decoder and its voices ("tts_voices"). None of them is in the APK.
 *
 * Which files they are is said by your server (GET /api/voice-files: its own files, when it has some, else the
 * public ones) and, when no server says anything, by the list below: the same public files, each at a fixed
 * revision and with its SHA-256. They are fetched when you ask for them in the voice sheet and at no other time,
 * and a file counts only once its checksum is the listed one. Fetching, continuing and checking is PhoneModels'.
 */
final class VoiceFiles {
    static final String[] ROLES = {"stt", "tts", "tts_voices"};

    private static final String WHISPER = "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/";
    private static final String PHONON = "https://huggingface.co/gradium/phonon-31m-en-llamacpp/resolve/87f0398c28c8bb4222b05ff3d441ce7fddf1b252/";
    /** Role, id, name, file name, bytes, SHA-256, address: qwenchat/voice.py has the same list. */
    private static final String[][] PUBLIC = {
            {"stt", "ggml-base.en-q5_1", "Whisper base.en", "ggml-base.en-q5_1.bin", "59721011",
                    "4baf70dd0d7c4247ba2b81fafd9c01005ac77c2f9ef064e00dcf195d0e2fdd2f", WHISPER + "ggml-base.en-q5_1.bin"},
            {"tts", "phonon-31m-en-q8_0", "Phonon 31M", "phonon-31m-en-Q8_0.gguf", "22376288",
                    "a2953a66f02e13e25cb4430e7b146f62d429999c10b370977776be5b5512d928", PHONON + "phonon-31m-en-Q8_0.gguf"},
            {"tts_voices", "mmproj-phonon-31m-en-f32", "Phonon 31M voices", "mmproj-phonon-31m-en-F32.gguf", "71564224",
                    "d36be92bad02d12f3e6c698642549a64ac2dfe717b47f05a7861ad55450ac803", PHONON + "mmproj-phonon-31m-en-F32.gguf"},
    };

    final PhoneModels store;
    private boolean fetching, renewing;
    /** Run on the main thread when a file has arrived or gone: what is loaded from the old ones is let go. */
    volatile Runnable filesChanged;

    VoiceFiles(Context context, Api api) {
        store = new PhoneModels(context, api, "voice", "voice", "/api/voice-files", "files", ".bin");
        store.filesChanged = this::next;
    }

    static String label(String role) {
        return "stt".equals(role) ? "Hearing" : "tts".equals(role) ? "Speaking" : "Voices";
    }

    private static PhoneModels.Entry listed(String role) {
        for (String[] row : PUBLIC) {
            if (!row[0].equals(role)) continue;
            PhoneModels.Entry e = new PhoneModels.Entry();
            e.role = row[0];
            e.id = row[1];
            e.name = row[2];
            e.filename = row[3];
            e.size = Long.parseLong(row[4]);
            e.sha256 = row[5];
            e.url = row[6];
            return e;
        }
        throw new IllegalArgumentException(role);
    }

    /** The file to have for a role: the one the server last named, else the public one. */
    PhoneModels.Entry wanted(String role) {
        for (PhoneModels.Entry e : store.offered()) if (role.equals(e.role)) return e;
        return listed(role);
    }

    /** The file of a role that is on the phone: the wanted one, else an earlier one. Null when there is none. */
    PhoneModels.Entry have(String role) {
        PhoneModels.Entry wanted = wanted(role), other = null;
        for (PhoneModels.Entry e : store.installed()) {
            if (!role.equals(e.role)) continue;
            if (e.id.equals(wanted.id) && same(e, wanted)) return e;
            other = e;
        }
        return other;
    }

    private static boolean same(PhoneModels.Entry a, PhoneModels.Entry b) {
        return a.sha256.isEmpty() || b.sha256.isEmpty() || a.sha256.equals(b.sha256);
    }

    File file(String role) {
        PhoneModels.Entry e = have(role);
        return e == null ? null : store.file(e);
    }

    /** All three are on the phone. */
    boolean ready() {
        for (String role : ROLES) if (have(role) == null) return false;
        return true;
    }

    /** The files still to fetch: those of a role that has none, and with {@code newer} those that another file has replaced. */
    List<PhoneModels.Entry> missing(boolean newer) {
        List<PhoneModels.Entry> out = new ArrayList<>();
        for (String role : ROLES) {
            PhoneModels.Entry wanted = wanted(role), have = have(role);
            if (have == null || newer && !(have.id.equals(wanted.id) && same(have, wanted))) out.add(wanted);
        }
        return out;
    }

    static long bytes(List<PhoneModels.Entry> entries) {
        long sum = 0;
        for (PhoneModels.Entry e : entries) sum += e.size;
        return sum;
    }

    boolean fetching() {
        return fetching || store.transfer() != null;
    }

    /** Fetches what is missing, one file after the other. {@code newer}: also what the list has replaced. Main thread. */
    void fetch(boolean newer) {
        fetching = true;
        renewing = newer;
        store.problem = null;
        next();
    }

    void stop() {
        fetching = false;
        store.cancel();
    }

    /** On the main thread, whenever a file has arrived, failed or gone: the next one, or the end. */
    private void next() {
        if (fetching && store.transfer() == null) {
            List<PhoneModels.Entry> left = store.problem == null ? missing(renewing) : new ArrayList<PhoneModels.Entry>();
            if (left.isEmpty()) {
                fetching = false;
                // a file that another one has replaced goes
                for (PhoneModels.Entry e : store.installed()) {
                    PhoneModels.Entry now = e.role.isEmpty() ? null : have(e.role);
                    if (now == null || !now.id.equals(e.id)) store.delete(e);
                }
            } else {
                // the file it replaces stays in use until this one has arrived and has been checked
                PhoneModels.Entry one = left.get(0);
                store.download(one);
                if (store.transfer() == null) fetching = false; // it could not even start; store.problem says why
            }
        }
        Runnable r = filesChanged;
        if (r != null) r.run();
    }

    /** Removes all of them. */
    void delete() {
        stop();
        for (PhoneModels.Entry e : store.installed()) store.delete(e);
    }
}
