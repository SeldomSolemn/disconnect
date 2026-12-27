package com.seldomsolemn.disconnect;

import org.json.JSONArray;
import org.json.JSONObject;

/** One message of a chat as the server stores it. */
final class Msg {
    long id;
    String role = "", content = "", reasoning = "", status = "done", error;
    JSONObject stats = new JSONObject();
    /** Text files that went along with a message of yours: names and lengths in characters. */
    String[] fileNames = new String[0];
    long[] fileChars = new long[0];
    /**
     * The tool calls made for a reply: [{"query", "results": [{"title", "url"}], "error", "kind", "label", "detail", "out"}].
     * The name is from when web searches were the only kind.
     */
    JSONArray searches = new JSONArray();
    /** A message of yours that was spoken: its answer is read aloud, and the model was told so. */
    boolean voice;
    /** The facts from your memory that went with a message of yours: [{"id", "text"}]. */
    JSONArray memory = new JSONArray();

    static Msg from(JSONObject o) {
        Msg m = new Msg();
        m.id = o.optLong("id");
        m.role = o.optString("role");
        m.content = o.optString("content");
        m.reasoning = o.optString("reasoning");
        m.status = o.optString("status", "done");
        m.error = Api.str(o, "error");
        JSONObject stats = o.optJSONObject("stats");
        if (stats != null) m.stats = stats;
        JSONArray files = o.optJSONArray("attachments");
        if (files != null && files.length() > 0) {
            m.fileNames = new String[files.length()];
            m.fileChars = new long[files.length()];
            for (int i = 0; i < files.length(); i++) {
                JSONObject file = files.optJSONObject(i);
                m.fileNames[i] = file == null ? "file" : file.optString("name", "file");
                m.fileChars[i] = file == null ? 0 : file.optLong("chars");
            }
        }
        JSONArray searches = o.optJSONArray("searches");
        if (searches != null) m.searches = searches;
        m.voice = o.optBoolean("voice");
        JSONArray memory = o.optJSONArray("memory");
        if (memory != null) m.memory = memory;
        return m;
    }

    /** The message as the server gives it, for the model on the phone to read the chat from. */
    JSONObject json() {
        JSONArray files = new JSONArray();
        for (int i = 0; i < fileNames.length; i++) files.put(Api.json("name", fileNames[i], "chars", fileChars[i]));
        return Api.json("id", id, "role", role, "content", content, "reasoning", reasoning, "status", status, "error", error,
                "stats", stats, "searches", searches, "attachments", files, "voice", voice, "memory", memory);
    }

    boolean isUser() {
        return "user".equals(role);
    }

    String signature() {
        return id + ":" + status + ":" + content.length() + ":" + content.hashCode() + ":" + reasoning.length() + ":" + error + ":" + stats.toString().hashCode() + ":" + fileNames.length + ":" + searches.toString().hashCode() + ":" + memory.length();
    }
}
