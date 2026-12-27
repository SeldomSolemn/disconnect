package com.seldomsolemn.disconnect;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * The model files of the on-device model: which ones can be had, which are on the phone, and getting one there.
 *
 * A model is described by {"id", "name", "size_bytes", "sha256", "context_default"} and where to get it:
 * "download_url" (or "url"), a path on your own server or an https address anywhere. Your server's list
 * (GET /api/phone-models) is the first source; a list that points at a public host works the same way, and a file
 * that is already on the phone can be brought in with Android's file picker. A downloaded file counts only once
 * its SHA-256 is the one the list gave. The files live in the app's private storage, never in the APK.
 *
 * The files of the voice (VoiceFiles) are listed, fetched and checked by a second one of these, with a folder,
 * a list on the server and remembered state of its own.
 */
final class PhoneModels {
    static final class Entry {
        String id = "", name = "", filename = "", url = "", sha256 = "", error;
        /** For a file of the voice, what it is for: "stt", "tts" or "tts_voices". Empty for a model. */
        String role = "";
        long size;
        int context = 8192;
        boolean imported;

        static Entry from(JSONObject o) {
            Entry e = new Entry();
            e.id = o.optString("id");
            e.name = o.optString("name", e.id);
            e.filename = o.optString("filename", e.id + ".gguf");
            e.url = Api.str(o, "download_url") != null ? o.optString("download_url") : o.optString("url");
            e.sha256 = Api.str(o, "sha256") == null ? "" : o.optString("sha256").toLowerCase(Locale.ROOT);
            e.size = o.optLong("size_bytes");
            e.context = o.optInt("context_default", 8192);
            e.error = Api.str(o, "error");
            e.imported = o.optBoolean("imported");
            e.role = o.optString("role");
            return e;
        }

        JSONObject json() {
            return Api.json("id", id, "name", name, "filename", filename, "download_url", url, "sha256", sha256,
                    "size_bytes", size, "context_default", context, "imported", imported, "role", role);
        }
    }

    /** A file on its way to the phone: a download, or a copy of a picked file. */
    static final class Transfer {
        final String id, name;
        volatile long done, total;
        volatile String phase = "starting"; // "starting", "downloading", "copying", "checking"
        volatile boolean cancel;
        volatile HttpURLConnection connection;

        Transfer(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    private static final String ID_CHARS = "[a-z0-9][a-z0-9._-]{0,79}";
    private static final long SPARE = 300L * 1024 * 1024; // left free on the phone after a download
    private static final int TRIES = 6; // in a row without a single new byte

    private final Context context;
    private final Api api;
    private final SharedPreferences sp;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** Where the server lists these files, the name of the list in its answer, and how a file's name ends here. */
    private final String route, listed, suffix;
    final File dir;
    private volatile Transfer transfer;
    /** What went wrong with the last download or import, until the next one starts; shown in the model sheet. */
    volatile String problem;
    /** Whether the last look at the server's list worked, and what the server said when it did not. */
    volatile String listProblem;
    /** Run on the main thread whenever something here changes: the model sheet repaints. */
    volatile Runnable changed;
    /** Run on the main thread when a file has arrived or been removed (Phone unloads a model whose file is gone). */
    volatile Runnable filesChanged;

    PhoneModels(Context context, Api api) {
        this(context, api, "phone", "models", "/api/phone-models", "models", ".gguf");
    }

    /** Files of another kind, kept apart: remembered in {@code prefs}, stored in {@code folder}, listed by {@code route}. */
    PhoneModels(Context context, Api api, String prefs, String folder, String route, String listed, String suffix) {
        this.context = context;
        this.api = api;
        this.route = route;
        this.listed = listed;
        this.suffix = suffix;
        sp = context.getSharedPreferences(prefs, Context.MODE_PRIVATE);
        dir = new File(context.getFilesDir(), folder);
    }

    // ---- what there is ---------------------------------------------------------------------
    private JSONObject stored(String key) {
        try {
            return new JSONObject(sp.getString(key, "{}"));
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    /** The models whose files are on the phone and checked. */
    synchronized List<Entry> installed() {
        List<Entry> out = new ArrayList<>();
        JSONObject all = stored("installed");
        for (Iterator<String> keys = all.keys(); keys.hasNext(); ) {
            JSONObject row = all.optJSONObject(keys.next());
            if (row == null) continue;
            Entry e = Entry.from(row);
            if (file(e).isFile()) out.add(e);
        }
        return out;
    }

    synchronized Entry installed(String id) {
        for (Entry e : installed()) if (e.id.equals(id)) return e;
        return null;
    }

    /** What the server offered when it was last asked (kept, so the sheet has something to show offline). */
    synchronized List<Entry> offered() {
        List<Entry> out = new ArrayList<>();
        try {
            JSONArray rows = new JSONArray(sp.getString("offered", "[]"));
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row != null && row.optString("id").matches(ID_CHARS)) out.add(Entry.from(row));
            }
        } catch (JSONException ignored) {
            // nothing kept
        }
        return out;
    }

    /** The model that is used: the one chosen, or the only one there is. Null when none is on the phone. */
    synchronized Entry active() {
        List<Entry> have = installed();
        String chosen = sp.getString("active", "");
        for (Entry e : have) if (e.id.equals(chosen)) return e;
        return have.isEmpty() ? null : have.get(0);
    }

    synchronized void setActive(String id) {
        sp.edit().putString("active", id).apply();
    }

    File file(Entry e) {
        return new File(dir, e.id + suffix);
    }

    private File part(String id) {
        return new File(dir, id + suffix + ".part");
    }

    /** Bytes of a download that broke off, waiting to be continued. */
    long partial(Entry e) {
        return part(e.id).length();
    }

    Transfer transfer() {
        return transfer;
    }

    /** The phone's memory, for choosing a context that fits. */
    long ramBytes() {
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        ((ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE)).getMemoryInfo(info);
        return info.totalMem;
    }

    /**
     * The context a model is loaded with on this phone: the list's default, lowered where memory is short. The
     * conversation's memory grows with the context and comes on top of the model's own, most of which llama.cpp
     * holds in memory as well (it rearranges a 4-bit file's matrices for the processor), so a phone with 8 GB
     * gets 4096 tokens and a smaller one 2048.
     */
    int contextFor(Entry e) {
        int chosen = sp.getInt("context", 0);
        if (chosen > 0) return chosen;
        long gib = ramBytes() / (1024L * 1024 * 1024);
        int cap = gib >= 11 ? 16384 : gib >= 7 ? 4096 : 2048;
        return Math.max(1024, Math.min(e.context > 0 ? e.context : 4096, cap));
    }

    /** The context chosen by hand in the sheet; 0: by the phone's memory. */
    int chosenContext() {
        return sp.getInt("context", 0);
    }

    void setContext(int tokens) {
        sp.edit().putInt("context", tokens).apply();
    }

    /** Whether the phone has the memory to hold this file at all, with room for the rest of Android. */
    String memoryNote(Entry e) {
        long ram = ramBytes();
        if (e.size > ram * 6 / 10) return "May be too large for this phone's " + Ui.bytes(ram) + " of memory";
        return null;
    }

    private void notifyChanged() {
        main.post(() -> {
            Runnable r = changed;
            if (r != null) r.run();
        });
    }

    private void notifyFiles() {
        main.post(() -> {
            Runnable r = filesChanged;
            if (r != null) r.run();
            r = changed;
            if (r != null) r.run();
        });
    }

    // ---- the server's list -----------------------------------------------------------------
    /** Asks the server what it offers. {@code done} runs on the main thread either way. */
    void refresh(Runnable done) {
        if (!api.hasServer()) { // offline: nothing to list, and nothing to say about it
            listProblem = null;
            if (done != null) main.post(done);
            return;
        }
        new Thread(() -> {
            try {
                JSONObject result = api.request("GET", route, null);
                JSONArray rows = result.optJSONArray(listed);
                synchronized (this) {
                    sp.edit().putString("offered", rows == null ? "[]" : rows.toString()).apply();
                }
                listProblem = Api.str(result, "error");
            } catch (Api.Failure failure) {
                listProblem = failure.status == 404 ? "This server does not offer models for the phone (it is older than the app)."
                        : failure.status == 401 ? "Sign in to the server to see what it offers." : failure.getMessage();
            }
            main.post(() -> {
                if (done != null) done.run();
                Runnable r = changed;
                if (r != null) r.run();
            });
        }, "phone-models-list").start();
    }

    // ---- getting a file --------------------------------------------------------------------
    /** Starts or continues the download of a model. One transfer runs at a time. */
    synchronized void download(Entry e) {
        if (transfer != null) return;
        if (!e.id.matches(ID_CHARS) || e.url.isEmpty() || !e.sha256.matches("[0-9a-f]{64}") || e.size <= 0) {
            problem = e.sha256.isEmpty() ? "The server is still reading this file. Try again in a moment." : "This entry of the list cannot be downloaded.";
            notifyChanged();
            return;
        }
        Transfer t = new Transfer(e.id, e.name);
        t.total = e.size;
        transfer = t;
        problem = null;
        PhoneService.start(context);
        new Thread(() -> {
            String error = null;
            try {
                fetch(e, t);
            } catch (IOException ex) {
                error = t.cancel ? null : ex instanceof Stop ? ex.getMessage() : Api.unreachable(ex).getMessage();
            } finally {
                finish(t, error);
            }
        }, "phone-model-download").start();
        notifyChanged();
    }

    /** Stops the transfer in progress. What a download has got so far stays, to be continued. */
    void cancel() {
        Transfer t = transfer;
        if (t == null) return;
        t.cancel = true;
        HttpURLConnection c = t.connection;
        if (c != null) new Thread(c::disconnect).start(); // not on the main thread: it touches the network
    }

    private synchronized void finish(Transfer t, String error) {
        if (transfer == t) transfer = null;
        problem = error;
        // in this order: whoever is told that a file has arrived may start the next one (the voice's files come
        // one after the other), and the service that keeps downloads going must not see the gap between them
        notifyFiles();
        PhoneService.update(context);
    }

    /** A failure that is said as it is, in place of "could not reach the server". */
    private static final class Stop extends IOException {
        Stop(String message) {
            super(message);
        }
    }

    private void fetch(Entry e, Transfer t) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new Stop("The app's storage could not be written to.");
        File part = part(e.id);
        int failures = 0;
        while (true) {
            long have = part.length();
            if (have > e.size) { // not this file: start over
                part.delete();
                have = 0;
            }
            if (have == e.size) break;
            if (dir.getUsableSpace() < e.size - have + SPARE) {
                throw new Stop("Not enough free storage: this file needs " + Ui.bytes(e.size - have) + " more, and the phone has " + Ui.bytes(dir.getUsableSpace()) + " free.");
            }
            if (t.cancel) throw new Stop("Stopped.");
            long before = have;
            IOException problem = null;
            try {
                receive(e, t, part, have);
            } catch (Stop stop) {
                throw stop;
            } catch (IOException ex) {
                problem = ex;
            }
            if (t.cancel) throw new Stop("Stopped.");
            if (part.length() > before) failures = 0; // it got somewhere: the count starts again
            else failures++;
            if (failures >= TRIES) throw problem != null ? problem : new Stop("The download keeps breaking off. Try again later.");
            if (part.length() < e.size) {
                long until = System.currentTimeMillis() + Math.min(8000, 500L << Math.min(4, failures));
                while (!t.cancel && System.currentTimeMillis() < until) {
                    try {
                        Thread.sleep(150);
                    } catch (InterruptedException ex) {
                        throw new Stop("Stopped.");
                    }
                }
            }
        }
        t.phase = "checking";
        t.done = 0;
        notifyChanged();
        String sum = sha256(part, t);
        if (t.cancel) throw new Stop("Stopped.");
        if (!sum.equals(e.sha256)) {
            part.delete();
            sp.edit().remove("etag." + e.id).apply();
            throw new Stop("The downloaded file is not the one the list describes (its checksum differs), so it was deleted. Download it again.");
        }
        install(e, part);
    }

    /** One request: from byte {@code have} to the end, appended to the part file. */
    private void receive(Entry e, Transfer t, File part, long have) throws IOException {
        HttpURLConnection c = api.connect("GET", e.url, 30000);
        t.connection = c;
        try {
            c.setRequestProperty("Accept", "application/octet-stream");
            c.setRequestProperty("Accept-Encoding", "identity");
            String etag = sp.getString("etag." + e.id, null);
            if (have > 0) {
                c.setRequestProperty("Range", "bytes=" + have + "-");
                if (etag != null) c.setRequestProperty("If-Range", etag); // another file by now: send all of it
            }
            int status = c.getResponseCode();
            if (status == 401) throw new Stop("Sign in to the server again, then continue the download.");
            if (status == 404) throw new Stop("That file is not there any more (" + e.filename + ").");
            if (status == 409) throw new Stop("The server does not hand this file out: it does not match its checksum there.");
            if (status == 416) { // the part is as long as the file, or longer
                if (have != e.size) part.delete();
                return;
            }
            if (status != 200 && status != 206) throw new IOException("status " + status);
            long start = status == 206 ? have : 0;
            String seen = c.getHeaderField("ETag");
            if (seen != null) sp.edit().putString("etag." + e.id, seen).apply();
            else sp.edit().remove("etag." + e.id).apply();
            t.phase = "downloading";
            try (InputStream in = c.getInputStream(); RandomAccessFile out = new RandomAccessFile(part, "rw")) {
                out.setLength(start);
                out.seek(start);
                byte[] buffer = new byte[256 * 1024];
                long at = start, told = 0;
                int n;
                while ((n = in.read(buffer)) > 0) {
                    if (t.cancel) throw new Stop("Stopped.");
                    if (at + n > e.size) throw new Stop("The server sent more than the file's size. Nothing of it is kept.");
                    out.write(buffer, 0, n);
                    at += n;
                    t.done = at;
                    long now = System.currentTimeMillis();
                    if (now - told > 300) {
                        told = now;
                        notifyChanged();
                        PhoneService.update(context);
                    }
                }
            }
        } finally {
            t.connection = null;
            c.disconnect();
        }
    }

    private static String sha256(File file, Transfer t) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1024 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) {
                if (t != null && t.cancel) return "";
                digest.update(buffer, 0, n);
                if (t != null) t.done += n;
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private synchronized void install(Entry e, File part) throws IOException {
        File target = file(e);
        if (target.exists() && !target.delete() || !part.renameTo(target)) throw new Stop("The file could not be put in place.");
        JSONObject all = stored("installed");
        try {
            all.put(e.id, e.json());
        } catch (JSONException ignored) {
            // the entry is made of plain values
        }
        SharedPreferences.Editor edit = sp.edit().putString("installed", all.toString()).remove("etag." + e.id);
        if (sp.getString("active", "").isEmpty()) edit.putString("active", e.id);
        edit.apply();
    }

    /** Removes a model's file (and what was downloaded of it so far). */
    synchronized void delete(Entry e) {
        file(e).delete();
        part(e.id).delete();
        JSONObject all = stored("installed");
        all.remove(e.id);
        SharedPreferences.Editor edit = sp.edit().putString("installed", all.toString()).remove("etag." + e.id);
        if (e.id.equals(sp.getString("active", ""))) edit.remove("active");
        edit.apply();
        notifyFiles();
    }

    /**
     * Brings in a .gguf file picked with Android's file picker: copied into the app's storage, since llama.cpp
     * maps the file into memory and needs a real file for that.
     */
    synchronized void importFile(Uri uri) {
        if (transfer != null) return;
        String shown = "model.gguf";
        long size = 0;
        try (Cursor cursor = context.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                if (!cursor.isNull(0)) shown = cursor.getString(0);
                if (!cursor.isNull(1)) size = cursor.getLong(1);
            }
        } catch (RuntimeException ignored) {
            // a provider that tells nothing about its file: the copy still works
        }
        String stem = shown.toLowerCase(Locale.ROOT).endsWith(".gguf") ? shown.substring(0, shown.length() - 5) : shown;
        String id = stem.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]+", "-").replaceAll("^[-._]+|[-._]+$", "");
        if (id.isEmpty()) id = "model";
        if (id.length() > 70) id = id.substring(0, 70);
        Entry e = new Entry();
        e.id = "file-" + id;
        e.name = stem;
        e.filename = shown;
        e.size = size;
        e.imported = true;
        e.context = 8192;
        Transfer t = new Transfer(e.id, e.name);
        t.total = size;
        t.phase = "copying";
        transfer = t;
        problem = null;
        PhoneService.start(context);
        new Thread(() -> {
            String error = null;
            File part = part(e.id);
            try {
                if (!dir.isDirectory() && !dir.mkdirs()) throw new Stop("The app's storage could not be written to.");
                if (e.size > 0 && dir.getUsableSpace() < e.size + SPARE) {
                    throw new Stop("Not enough free storage: this file is " + Ui.bytes(e.size) + ", and the phone has " + Ui.bytes(dir.getUsableSpace()) + " free.");
                }
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                try (InputStream in = context.getContentResolver().openInputStream(uri); RandomAccessFile out = new RandomAccessFile(part, "rw")) {
                    if (in == null) throw new Stop("That file could not be opened.");
                    out.setLength(0);
                    byte[] buffer = new byte[1024 * 1024];
                    long at = 0, told = 0;
                    int n;
                    while ((n = in.read(buffer)) > 0) {
                        if (t.cancel) throw new Stop("Stopped.");
                        if (at == 0 && (n < 4 || buffer[0] != 'G' || buffer[1] != 'G' || buffer[2] != 'U' || buffer[3] != 'F')) {
                            throw new Stop("That is not a GGUF model file.");
                        }
                        out.write(buffer, 0, n);
                        digest.update(buffer, 0, n);
                        at += n;
                        t.done = at;
                        long now = System.currentTimeMillis();
                        if (now - told > 300) {
                            told = now;
                            notifyChanged();
                        }
                    }
                    if (at == 0) throw new Stop("That file is empty.");
                    e.size = at;
                }
                StringBuilder hex = new StringBuilder();
                for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b));
                e.sha256 = hex.toString();
                install(e, part);
            } catch (IOException ex) {
                part.delete();
                error = t.cancel ? null : ex instanceof Stop ? ex.getMessage() : "The file could not be copied (" + ex.getClass().getSimpleName() + ").";
            } catch (java.security.NoSuchAlgorithmException | RuntimeException ex) {
                part.delete();
                error = "The file could not be copied (" + ex.getClass().getSimpleName() + ").";
            } finally {
                finish(t, error);
            }
        }, "phone-model-import").start();
        notifyChanged();
    }
}
