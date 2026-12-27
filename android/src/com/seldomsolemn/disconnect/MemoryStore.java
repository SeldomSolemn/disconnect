package com.seldomsolemn.disconnect;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The phone's copy of your memory: the core block and the facts in use, in one file in the app's private storage
 * (memory.json), so that the model on the phone has them with no connection. The server's memory is the one that
 * counts (GET /api/memory/sync brings the copy up to date, and only sends something when it changed); what you
 * change in Settings, Memory, is changed there.
 *
 * A phone that has no server keeps a core block of its own in the same file. When a server is added later and has
 * no block yet, that text is sent to it; when it has one, the server's is used and the phone's is kept under
 * "unsent", for you to carry over by hand.
 */
final class MemoryStore {
    private final File file;
    private JSONObject data;

    MemoryStore(Context c) {
        file = new File(c.getFilesDir(), "memory.json");
    }

    private synchronized JSONObject data() {
        if (data != null) return data;
        data = new JSONObject();
        if (file.isFile()) {
            try (FileInputStream in = new FileInputStream(file)) {
                byte[] raw = new byte[(int) file.length()];
                int at = 0, n;
                while (at < raw.length && (n = in.read(raw, at, raw.length - at)) > 0) at += n;
                data = new JSONObject(new String(raw, 0, at, StandardCharsets.UTF_8));
            } catch (IOException | JSONException e) {
                data = new JSONObject(); // an unreadable copy is no copy: the next sync brings a new one
            }
        }
        return data;
    }

    private synchronized void save() {
        File tmp = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data().toString().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (IOException e) {
            return; // the copy in memory holds until the app ends; the next sync writes it again
        }
        if (!tmp.renameTo(file)) tmp.delete();
    }

    private synchronized JSONObject core() {
        JSONObject core = data().optJSONObject("core");
        return core == null ? new JSONObject() : core;
    }

    /** The version of the server's memory this copy was made of; -1 when there is no copy yet. */
    synchronized long rev() {
        return data().optLong("rev", -1);
    }

    synchronized String coreText() {
        return core().optString("text");
    }

    /** The core block as the model reads it, or "" when it is empty or switched off. */
    synchronized String section() {
        JSONObject core = core();
        if (!core.optBoolean("on", true)) return "";
        return Memory.coreSection(core.optString("text"));
    }

    /** The phone's own text that could not be sent because the server had a block already; null when there is none. */
    synchronized String unsent() {
        return Api.str(data(), "unsent");
    }

    synchronized void dropUnsent() {
        data().remove("unsent");
        save();
    }

    synchronized List<Memory.Fact> facts() {
        List<Memory.Fact> out = new ArrayList<>();
        JSONArray rows = data().optJSONArray("facts");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null) out.add(new Memory.Fact(row.optLong("id"), row.optString("text"), row.optDouble("valid_from"), row.optDouble("valid_to")));
        }
        return out;
    }

    /** A core block written on a phone that has no server (or cannot reach it): kept here, and sent at the next sync. */
    synchronized void setLocalCore(String text) {
        JSONObject core = core();
        try {
            core.put("text", text == null ? "" : text.trim());
            core.put("local", true);
            if (!core.has("on")) core.put("on", true);
            data().put("core", core);
        } catch (JSONException ignored) {
            // plain values
        }
        save();
    }

    /**
     * Brings the copy up to date. Blocking: call it off the main thread. Returns whether what the model is given
     * has changed. A failure leaves the copy as it was.
     */
    boolean sync(Api api) throws Api.Failure {
        String mine;
        long base;
        synchronized (this) {
            mine = core().optBoolean("local") ? core().optString("text") : null;
            base = core().optLong("rev", 0);
        }
        if (mine != null) { // written here while there was no server to give it to
            try {
                api.request("PATCH", "/api/memory/core", Api.json("text", mine, "base_rev", base));
            } catch (Api.Failure failure) {
                if (failure.status != 409) throw failure;
                synchronized (this) { // the server has another text: that one counts, this one is kept to be carried over
                    try {
                        if (!mine.isEmpty()) data().put("unsent", mine);
                    } catch (JSONException ignored) {
                        // a text
                    }
                }
            }
            synchronized (this) {
                core().remove("local");
            }
        }
        long have = rev();
        JSONObject fresh = api.request("GET", "/api/memory/sync" + (have >= 0 ? "?since=" + have : ""), null);
        synchronized (this) {
            if (fresh.optBoolean("unchanged")) {
                if (mine != null) save();
                return false;
            }
            String before = section() + "|" + String.valueOf(data().optJSONArray("facts"));
            String unsent = unsent();
            data = fresh;
            try {
                if (unsent != null) data.put("unsent", unsent);
            } catch (JSONException ignored) {
                // a text
            }
            save();
            return !before.equals(section() + "|" + String.valueOf(data.optJSONArray("facts")));
        }
    }

    /**
     * The facts that go with a message you are sending to the model on the phone: [{"id", "text"}], the text as the
     * model reads it. {@code earlier}: the chat's messages so far; what they were given is not given again.
     */
    synchronized JSONArray attach(String message, JSONArray earlier) {
        JSONArray out = new JSONArray();
        if (!data().optBoolean("recall", true)) return out;
        Set<Long> have = new HashSet<>();
        for (int i = 0; earlier != null && i < earlier.length(); i++) {
            JSONObject m = earlier.optJSONObject(i);
            JSONArray given = m == null ? null : m.optJSONArray("memory");
            for (int k = 0; given != null && k < given.length(); k++) {
                JSONObject one = given.optJSONObject(k);
                if (one != null) have.add(one.optLong("id"));
            }
        }
        int budget = data().optInt("recall_tokens", 256);
        for (Memory.Fact f : Memory.recall(facts(), message, have, budget, System.currentTimeMillis() / 1000.0)) {
            out.put(Api.json("id", f.id, "text", Memory.line(f)));
        }
        return out;
    }

    /** A message as the model reads it: with the facts that were put with it ({@code m.memory}) after its text. */
    synchronized String asRead(String content, JSONObject m) {
        JSONArray given = m == null ? null : m.optJSONArray("memory");
        if (given == null || given.length() == 0) return content;
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < given.length(); i++) {
            JSONObject one = given.optJSONObject(i);
            if (one != null && !one.optString("text").isEmpty()) lines.add(one.optString("text"));
        }
        return Memory.withRecall(content, lines, data().optString("recall_head"));
    }
}
