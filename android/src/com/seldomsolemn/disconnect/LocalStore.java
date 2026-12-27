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
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Chats that live on the phone: the ones held with the on-device model while no server was involved. One JSON
 * file each in the app's private storage, in the shape the server gives a chat ({"chat": {...}, "messages": [...]}),
 * so the screen that shows a server's chat shows these as they are. Their ids start with "p.", which no id of a
 * server's chat can.
 */
final class LocalStore {
    static final String PREFIX = "p.";
    private static final String ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";

    private final File dir;
    private final SecureRandom random = new SecureRandom();
    private Map<String, JSONObject> index; // the rows of the list of chats: read from the files once, then kept up to date

    LocalStore(Context c) {
        dir = new File(c.getFilesDir(), "chats");
    }

    static boolean isLocal(String chatId) {
        return chatId != null && chatId.startsWith(PREFIX);
    }

    private File file(String id) {
        // an id is only ever one this class made: letters and digits after the prefix
        if (!isLocal(id) || !id.substring(PREFIX.length()).matches("[a-z0-9]{1,32}")) return new File(dir, "none");
        return new File(dir, id.substring(PREFIX.length()) + ".json");
    }

    private JSONObject read(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] data = new byte[(int) file.length()];
            int at = 0, n;
            while (at < data.length && (n = in.read(data, at, data.length - at)) > 0) at += n;
            return new JSONObject(new String(data, 0, at, StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    private void write(String id, JSONObject data) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("no folder");
        File target = file(id), tmp = new File(target.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data.toString().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!tmp.renameTo(target)) throw new IOException("could not replace the file");
    }

    /** A new, empty chat. */
    synchronized JSONObject create() throws IOException {
        StringBuilder id = new StringBuilder(PREFIX);
        for (int i = 0; i < 12; i++) id.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        double now = System.currentTimeMillis() / 1000.0;
        JSONObject chat = Api.json("id", id.toString(), "title", "", "created", now, "updated", now, "pinned", false,
                "effort", null, "system_prompt", null, "tools", new JSONObject(), "web_search", "off", "compaction", null, "local", true);
        JSONObject data = Api.json("chat", chat, "messages", new JSONArray(), "next", 1);
        write(id.toString(), data);
        index().put(id.toString(), row(chat));
        return data;
    }

    /** {"chat", "messages", "next"} of a chat, or null when there is no such chat. */
    synchronized JSONObject load(String id) {
        JSONObject data = read(file(id));
        if (data == null || data.optJSONObject("chat") == null) return null;
        if (data.optJSONArray("messages") == null) {
            try {
                data.put("messages", new JSONArray());
            } catch (JSONException ignored) {
                // an array is always accepted
            }
        }
        return data;
    }

    synchronized void save(JSONObject data) throws IOException {
        JSONObject chat = data.optJSONObject("chat");
        if (chat == null) return;
        try {
            chat.put("updated", System.currentTimeMillis() / 1000.0);
        } catch (JSONException ignored) {
            // a number is always accepted
        }
        write(chat.optString("id"), data);
        index().put(chat.optString("id"), row(chat));
    }

    synchronized void delete(String id) {
        file(id).delete();
        index().remove(id);
    }

    private static JSONObject row(JSONObject chat) {
        return Api.json("id", chat.optString("id"), "title", chat.optString("title"), "created", chat.optDouble("created", 0),
                "updated", chat.optDouble("updated", 0), "pinned", chat.optBoolean("pinned"), "local", true);
    }

    private Map<String, JSONObject> index() {
        if (index != null) return index;
        index = new HashMap<>();
        File[] files = dir.listFiles();
        for (File file : files == null ? new File[0] : files) {
            if (!file.getName().endsWith(".json")) continue;
            JSONObject data = read(file);
            JSONObject chat = data == null ? null : data.optJSONObject("chat");
            if (chat != null) index.put(chat.optString("id"), row(chat));
        }
        return index;
    }

    /** Adds a message and returns it, with its id. */
    static JSONObject add(JSONObject data, String role, String content, String status) {
        long id = data.optLong("next", 1);
        JSONObject message = Api.json("id", id, "role", role, "content", content, "reasoning", "", "status", status, "error", null,
                "stats", null, "attachments", new JSONArray(), "searches", new JSONArray(), "created", System.currentTimeMillis() / 1000.0);
        try {
            data.optJSONArray("messages").put(message);
            data.put("next", id + 1);
        } catch (JSONException ignored) {
            // plain values
        }
        return message;
    }

    /** The rows of the list of chats: pinned ones first, then the latest first. */
    synchronized List<JSONObject> list() {
        List<JSONObject> rows = new ArrayList<>(index().values());
        Collections.sort(rows, (a, b) -> {
            if (a.optBoolean("pinned") != b.optBoolean("pinned")) return a.optBoolean("pinned") ? -1 : 1;
            return Double.compare(b.optDouble("updated"), a.optDouble("updated"));
        });
        return rows;
    }
}
