package com.seldomsolemn.disconnect;

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The model on the phone, as the rest of the app sees it: a second place replies can come from, beside the server.
 *
 * It answers the requests the chat screen makes of the server for a chat ("/api/chats/..."), in the server's own
 * shapes: the same view of a chat, the same events while a reply is written. The screen therefore draws a reply
 * from the phone exactly as it draws one from the desktop, and only has to decide where a request goes.
 *
 * Two kinds of chat end up here. A chat started while the phone's model was chosen lives on the phone (LocalStore)
 * and needs no server at all. In a chat of the server's, an exchange with the phone's model is handed to the server
 * when it is done (POST .../append), so the chat stays whole there; if the server cannot be reached at that moment,
 * the conversation is kept as a chat on the phone instead and nothing is lost.
 *
 * The model is given the conversation and, when you have set them, your own instructions. Nothing else is put in
 * front of it, and nothing is added to your messages. Its tools: the phone's clock, the
 * phone's position, a web search made by your server, a question to the model on your server (ask_desktop), and
 * what {@link PhoneActions} does: timers, alarms, calendar events, directions, apps, a lookup in the contacts, a
 * call, a text message, the calendar, the battery, the player and its volume, the flashlight, the messages waiting
 * in your notifications, and the weather (the one thing the phone asks of a service that is not yours). The two
 * that go through the server are only offered while it can be reached, the messages only while the app has
 * Android's notification access, and every tool can be off, ask first, or allowed.
 */
final class Phone {
    /**
     * The tools of the phone's model: key, name, and the mode each starts with. They are given to the model in this
     * order, and the order is part of what makes a small model call them (counted with tests/tool-requests.txt; the
     * sheet has its own order). A model of one billion parameters seldom calls what stands at the end of a long
     * list. So the tools it finds by a single word of the request (timer, alarm, directions, weather, volume) are
     * last, where that costs nothing, and the ones it has to be led to are first. ask_desktop is near the top:
     * at the end it was hardly called, and further down the tools after it lost requests to it.
     */
    static final String[][] TOOLS = {
            {"time", "Clock", "allow"},
            {"location", "Location", "ask"},
            {"web", "Web search", "ask"},
            {"desktop", "Ask the desktop model", "ask"},
            // done on the phone by PhoneActions; none of them starts out allowed
            {"app", "Open apps", "ask"},
            {"flashlight", "Flashlight", "ask"},
            {"media", "Media playback", "ask"},
            {"calendar", "Calendar", "ask"},
            // needs Android's notification access, which is yours to give: off until you turn it on
            {"messages", "Unread messages", "off"},
            {"event", "New calendar events", "ask"},
            {"contacts", "Contacts", "ask"},
            {"call", "Phone calls", "ask"},
            {"sms", "Text messages", "ask"},
            {"device", "Battery and network", "ask"},
            {"volume", "Volume", "ask"},
            {"weather", "Weather", "ask"},
            {"directions", "Directions", "ask"},
            {"alarm", "Alarms", "ask"},
            {"timer", "Timers", "ask"},
    };
    /** Web searches in one reply. A small context is full after a few, and reading them takes the phone minutes. */
    private static final int MAX_SEARCHES = 2;
    /** What the model is given of one search: so many results, so much of each, so much in all (about 350 tokens). */
    private static final int SEARCH_ITEMS = 4, SEARCH_SNIPPET = 250, SEARCH_CHARS = 1400;
    private static final String SEARCH_LIMIT = "Search limit reached for this turn. Answer using the results you already have, or call ask_desktop if you need deeper research.";
    private static final int MAX_CALLS = 8; // tool calls in one reply
    /**
     * What the model reads at the end of a message that was spoken, in the words the server uses (gen.VOICE_NOTE).
     * It is part of the message and not of the instructions, so what the model has read so far stays as it was.
     */
    static final String VOICE_NOTE = "[From the app: this message was spoken, and your reply is read aloud. Answer in a few short, plain "
            + "sentences, as you would say them. No lists, tables, headings or code unless asked for.]";
    private static final long FIRST_ID = 9_000_000_000_000L; // ids of messages the server has not got yet
    private static final double TRIM_TO = 0.6; // when the oldest messages have to go, down to this share of the room

    private static final class Stopped extends RuntimeException {}

    private static final class Failed extends RuntimeException {
        Failed(String message) {
            super(message);
        }
    }

    final App app;
    final PhoneModels models;
    final LocalStore store;
    private final SharedPreferences sp;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(); // whatever uses the model, one at a time
    private final ExecutorService io = Executors.newCachedThreadPool();
    private volatile Reply reply;
    private final AtomicInteger warmGen = new AtomicInteger();
    /** Chats of the server that went on as chats on the phone because the server could not be reached: old id, new id. */
    private final Map<String, String> moved = new ConcurrentHashMap<>();
    /** The tools that no longer ask in a chat ("Always in this chat"), and from which message a chat is given to the model. */
    private final Map<String, Set<String>> always = new ConcurrentHashMap<>();
    private final Map<String, Long> from = new ConcurrentHashMap<>();
    /**
     * When each of your messages was sent, as the model was told it: chat and number of the message among yours ->
     * {a mark of its text, the time}. Told once, it has to stay the same for as long as the model holds the
     * conversation, or the model would read all of it again; the server gives a message another time of its own
     * when it stores it.
     */
    private long nextId = FIRST_ID;

    /** The model being loaded (its id), what went wrong the last time, and the one that is loaded. */
    volatile String loading, loadError, loadedId;
    /** The context of the loaded model in tokens; 0 while none is loaded. */
    volatile int window;
    private volatile boolean stopLoad; // "Stop loading" was asked for: the load that ends now did not fail
    /** Whether the chat screen is in front: a reply that ends while it is not gets a notification. */
    volatile boolean foreground;
    /** What the server can do for the phone's model, as the chat screen last saw it. */
    volatile boolean serverReachable, desktopReady, webAvailable, locationExact;
    volatile String desktopName = "", webService = "";
    /** Run on the main thread when the model's state changes: the top bar and the model sheet repaint. */
    volatile Runnable changed;

    Phone(App app) {
        this.app = app;
        models = new PhoneModels(app, app.api);
        store = new LocalStore(app);
        sp = app.getSharedPreferences("phone", 0);
        // a message for a chat of the server's that was being answered when the app was killed never reached the
        // server: it is back in that chat's message box
        SharedPreferences.Editor edit = null;
        for (Map.Entry<String, ?> entry : sp.getAll().entrySet()) {
            if (!entry.getKey().startsWith("pending.") || !(entry.getValue() instanceof String)) continue;
            String chat = entry.getKey().substring("pending.".length());
            if (app.prefs.draft(chat).isEmpty()) app.prefs.setDraft(chat, (String) entry.getValue());
            if (edit == null) edit = sp.edit();
            edit.remove(entry.getKey());
        }
        if (edit != null) edit.apply();
        models.filesChanged = () -> {
            // a model whose file was removed cannot stay loaded
            String id = loadedId;
            if (id != null && models.installed(id) == null && reply == null) unload();
            notifyChanged();
        };
    }

    // ---- choices ---------------------------------------------------------------------------
    /** Whether new messages go to the model on the phone (true) or to the one on the server. */
    boolean target() {
        return "phone".equals(sp.getString("target", "desktop"));
    }

    void setTarget(boolean phone) {
        sp.edit().putString("target", phone ? "phone" : "desktop").apply();
        notifyChanged();
    }

    /** Whether the model thinks before it answers (the template's enable_thinking), for models that can. */
    boolean thinking() {
        return sp.getBoolean("thinking", false);
    }

    void setThinking(boolean on) {
        sp.edit().putBoolean("thinking", on).apply();
        scheduleWarm();
    }

    /** "off", "ask" or "allow". */
    String toolMode(String key) {
        for (String[] tool : TOOLS) {
            if (tool[0].equals(key)) {
                String mode = sp.getString("tool." + key, tool[2]);
                return "off".equals(mode) || "ask".equals(mode) || "allow".equals(mode) ? mode : tool[2];
            }
        }
        return "off";
    }

    void setToolMode(String key, String mode) {
        sp.edit().putString("tool." + key, mode).apply();
        scheduleWarm();
    }

    /** Whether a text message is sent by the app itself, once Android allows that, instead of being written into the messaging app. */
    boolean smsDirect() {
        return sp.getBoolean("sms.direct", false);
    }

    void setSmsDirect(boolean on) {
        sp.edit().putBoolean("sms.direct", on).apply();
    }

    /**
     * Takes the call that waits for the screen to do it (see {@link PhoneActions#fill}). True once for each call,
     * and only while it waits: whoever gets true does it, nobody else does.
     */
    boolean claim(String chatId, int index) {
        Reply r = reply;
        return r != null && chatId != null && r.chatId.equals(chatId) && r.claim(index);
    }

    /** Whether a call that was taken with {@link #claim} still waits to be done: the reply was not stopped meanwhile. */
    boolean held(String chatId, int index) {
        Reply r = reply;
        return r != null && chatId != null && r.chatId.equals(chatId) && r.held(index);
    }

    /** Your general instructions as the server keeps them, remembered so that they also apply with no connection. */
    void rememberInstructions(String text) {
        String clean = text == null ? "" : text;
        if (clean.equals(sp.getString("instructions", ""))) return;
        sp.edit().putString("instructions", clean).apply();
        scheduleWarm();
    }

    private void notifyChanged() {
        main.post(() -> {
            Runnable r = changed;
            if (r != null) r.run();
        });
    }

    // ---- the model -------------------------------------------------------------------------
    boolean available() {
        return LocalLlama.available(app);
    }

    boolean loaded() {
        return loadedId != null && LocalLlama.isLoaded();
    }

    boolean busy() {
        return reply != null;
    }

    /** What the notification of PhoneService says, or null when nothing is going on. */
    String activity() {
        PhoneModels.Transfer t = models.transfer();
        if (t == null && app.voice != null) t = app.voice.files.store.transfer(); // a file of the voice
        if (reply != null) return waiting() ? "Waiting for your answer" : "Writing a reply…";
        if (t != null) {
            String share = t.total > 0 ? " · " + Math.min(100, Math.round(100.0 * t.done / t.total)) + "%" : "";
            return ("checking".equals(t.phase) ? "Checking " : "copying".equals(t.phase) ? "Copying " : "Downloading ") + t.name + share;
        }
        return loading != null ? "Loading the model…" : null;
    }

    /** Whether the reply being written waits for you: a question about a tool, or the phone's position. */
    boolean waiting() {
        Reply r = reply;
        return r != null && r.asking != null;
    }

    /** The chat screen came to the front or left it. A question that is waiting when it leaves gets a notification. */
    void screen(boolean on) {
        foreground = on;
        Reply r = reply;
        JSONObject asking = r == null ? null : r.asking;
        if (on || asking == null) return;
        String title;
        synchronized (r) {
            title = r.chat().optString("title");
        }
        PhoneService.asks(app, r.chatId, title, "ask".equals(asking.optString("state")));
    }

    /** Cancels any pending or in-flight background prefix pre-warm so user work runs immediately. */
    private void cancelWarm() {
        warmGen.incrementAndGet();
        LocalLlama.cancelWarm();
    }

    /** Tools currently offered to the phone model for a new chat. */
    private JSONArray offeredTools() {
        JSONArray out = new JSONArray();
        // reading the waiting messages, and answering one of them, need Android's notification access
        boolean messages = !"off".equals(toolMode("messages")) && Notices.granted(app);
        for (String[] one : TOOLS) {
            String key = one[0];
            if ("off".equals(toolMode(key))) continue;
            if ("web".equals(key) && !(serverReachable && webAvailable)) continue;
            if ("desktop".equals(key) && !(serverReachable && desktopReady)) continue;
            if ("messages".equals(key) && !messages) continue;
            JSONObject tool = PhoneActions.offered(key);
            if (tool != null) out.put(tool);
            if ("sms".equals(key) && messages) out.put(PhoneActions.offered("reply"));
        }
        return out;
    }

    /** Pre-warms the default system + tools prefix on the worker while idle so turn 1 starts immediately. */
    private void scheduleWarm() {
        if (!available() || !loaded() || reply != null || loading != null || stopLoad) return;
        int gen = warmGen.incrementAndGet();
        LocalLlama.cancelWarm();
        worker.execute(() -> {
            if (gen != warmGen.get() || reply != null || stopLoad || !loaded()) return;
            String system = withMemory(sp.getString("instructions", "").trim(), null);
            JSONArray tools = offeredTools();
            String toolsJson = tools.length() > 0 ? tools.toString() : "";
            LocalLlama.warm(system, toolsJson, thinking());
        });
    }

    /**
     * The instructions as the model on the phone is given them: with your core memory block after them
     * ({@link Memory}), unless the chat is kept out of memory. The block is part of what is read ahead while the
     * phone is idle (scheduleWarm), so it costs nothing when a message is sent.
     */
    private String withMemory(String system, JSONObject chat) {
        if (chat != null && !chat.optBoolean("memory", true)) return system;
        return Memory.withCore(system, app.memory.section());
    }

    /** The core block was changed on the phone itself: it is read ahead again, and sent to the server if there is one. */
    void memoryChanged() {
        scheduleWarm();
        syncMemory();
    }

    /** Brings the phone's copy of your memory up to date, off the main thread; a changed copy is read ahead again. */
    void syncMemory() {
        io.execute(() -> {
            try {
                if (app.api.hasServer() && app.memory.sync(app.api)) main.post(this::scheduleWarm);
            } catch (Api.Failure failure) {
                // no connection, or a server from before memory: the copy stays as it is
            }
        });
    }

    /** Loads the chosen model now, without waiting for the first message. */
    void load() {
        PhoneModels.Entry entry = models.active();
        if (entry == null || !available() || loading != null) return;
        cancelWarm();
        loading = entry.id;
        loadError = null;
        notifyChanged();
        PhoneService.start(app);
        worker.execute(() -> {
            String err = null;
            if (stopLoad) { // "Unload" came before this began: its turn is next
                loading = null;
                notifyChanged();
            } else {
                LocalLlama.resume();
                err = ensureLoaded();
            }
            PhoneService.update(app);
            if (err == null && !stopLoad && reply == null) scheduleWarm();
        });
    }

    /** Frees the model's memory. A reply that is being written is stopped first. */
    void unload() {
        Reply r = reply;
        if (r != null) r.stop();
        stopLoad = true;
        cancelWarm();
        LocalLlama.cancel(); // a load in progress gives up
        worker.execute(() -> {
            if (available()) LocalLlama.unload();
            loadedId = null;
            window = 0;
            stopLoad = false;
            notifyChanged();
        });
    }

    /** On the worker: the chosen model is in memory afterwards, or the returned text says why not. */
    private String ensureLoaded() {
        PhoneModels.Entry entry = models.active();
        String error = null;
        if (!available()) {
            error = LocalLlama.problem();
        } else if (entry == null) {
            error = "No model is on this phone yet.";
        } else if (!entry.id.equals(loadedId) || !LocalLlama.isLoaded()) {
            loading = entry.id;
            loadedId = null;
            window = 0;
            notifyChanged();
            int context = models.contextFor(entry);
            error = LocalLlama.load(models.file(entry).getPath(), context, 0);
            if (!error.isEmpty() && context > 2048 && error.contains("memory")) {
                error = LocalLlama.load(models.file(entry).getPath(), 2048, 0); // a smaller window rather than none
            }
            if (error.isEmpty()) {
                error = null;
                loadedId = entry.id;
                window = LocalLlama.stats().optInt("n_ctx");
            }
        }
        loading = null;
        loadError = stopLoad ? null : error; // a load that was stopped by hand did not go wrong
        notifyChanged();
        return error;
    }

    /**
     * Android says the app's memory is wanted. With the app off the screen and nothing being written, the model
     * makes way: always when memory is short (levels Android 13 and earlier still report), and on a phone with
     * less than about 11 GB as soon as the app is among those in the background (the one level Android 14 and
     * later report). It is loaded again by the next message, which is quick while its file is still in memory.
     */
    void trim(int level) {
        if (level < 40 || foreground || reply != null || !loaded()) return; // 40: TRIM_MEMORY_BACKGROUND
        if (level >= 60 || models.ramBytes() < 11L * 1024 * 1024 * 1024) unload();
    }

    // ---- requests of the chat screen -------------------------------------------------------
    /** The chat a path is about ("/api/chats/ID/..."), or null. */
    static String chatOf(String path) {
        if (!path.startsWith("/api/chats/")) return null;
        String rest = path.substring("/api/chats/".length());
        int slash = rest.indexOf('/');
        return slash < 0 ? rest : rest.substring(0, slash);
    }

    /** Whether a reply is being written on the phone in this chat. */
    boolean writing(String chatId) {
        Reply r = reply;
        return r != null && chatId != null && r.chatId.equals(chatId);
    }

    /** The chat on the phone that a chat of the server's went on as, or null. */
    String movedTo(String chatId) {
        return chatId == null ? null : moved.remove(chatId); // said once: after that the server's chat opens as itself
    }

    /** A chat is being deleted: a reply the phone is writing in it ends, and nothing of it is kept or sent anywhere. */
    void discard(String method, String path) {
        String id = chatOf(path);
        Reply r = reply;
        if (!"DELETE".equals(method) || id == null || r == null || !r.chatId.equals(id) || !path.equals("/api/chats/" + id)) return;
        r.discarded = true;
        r.stop();
    }

    private static JSONObject copyOf(JSONObject o) {
        try {
            return new JSONObject(o.toString());
        } catch (JSONException e) {
            return o;
        }
    }

    /** Whether this request is answered here: it is about a chat on the phone, or about the reply being written here. */
    boolean takes(String method, String path) {
        String id = chatOf(path);
        if (id == null) return false;
        if (LocalStore.isLocal(id)) return true;
        if (!writing(id)) return false;
        String tail = path.substring(("/api/chats/" + id).length());
        return tail.isEmpty() && "GET".equals(method) || "/stop".equals(tail) || "/tool".equals(tail) || "/search".equals(tail);
    }

    /** Answers a request the way Api.call does: off the main thread, the result back on it. */
    void call(String method, String path, JSONObject body, Api.Ok ok, Api.Err err) {
        io.execute(() -> {
            try {
                JSONObject result = handle(method, path, body == null ? new JSONObject() : body);
                main.post(() -> ok.run(result));
            } catch (Api.Failure failure) {
                main.post(() -> { if (err != null) err.run(failure); });
            } catch (RuntimeException e) {
                main.post(() -> { if (err != null) err.run(new Api.Failure(500, "Something went wrong in the app (" + e.getClass().getSimpleName() + ").", null)); });
            }
        });
    }

    JSONObject handle(String method, String path, JSONObject body) throws Api.Failure {
        if ("/api/chats".equals(path) && "POST".equals(method)) {
            try {
                return shown(store.create());
            } catch (IOException e) {
                throw new Api.Failure(507, "The chat could not be saved on the phone.", null);
            }
        }
        String id = chatOf(path);
        if (id == null) throw new Api.Failure(404, "Not found.", null);
        String tail = path.substring(("/api/chats/" + id).length());
        switch (tail) {
            case "":
                if ("GET".equals(method)) return view(id);
                if ("PATCH".equals(method)) return patch(id, body);
                if ("DELETE".equals(method)) return delete(id);
                break;
            case "/send":
                return send(id, body);
            case "/stop": {
                Reply r = reply;
                boolean mine = r != null && r.chatId.equals(id);
                if (mine) r.stop();
                return Api.json("stopped", mine);
            }
            case "/tool":
            case "/search": {
                Reply r = reply;
                if (r == null || !r.chatId.equals(id) || !r.decide(body)) throw new Api.Failure(409, "No call is waiting for an answer.", null);
                return Api.json("chat", r.chatCopy());
            }
            case "/context":
                if (!"GET".equals(method)) break;
                return context(id);
            case "/compact":
                throw new Api.Failure(409, "Notes on a long conversation are written by the model on the server. On the phone the oldest messages are left out instead.", null);
            default:
                break;
        }
        throw new Api.Failure(404, "Not found.", null);
    }

    private static JSONObject shown(JSONObject data) {
        return Api.json("chat", data.optJSONObject("chat"), "messages", data.optJSONArray("messages"), "live", null, "queue", new JSONArray());
    }

    private JSONObject view(String id) throws Api.Failure {
        Reply r = reply;
        if (r != null && r.chatId.equals(id)) return r.view();
        // a chat of the server's whose reply ended between the question and this answer: the server has it, ask again
        if (!LocalStore.isLocal(id)) throw new Api.Failure(503, "The reply has just ended.", null);
        JSONObject data = store.load(id);
        if (data == null) throw new Api.Failure(404, "That chat does not exist any more.", null);
        // a reply that was being written when the app was closed never got its end
        JSONArray messages = data.optJSONArray("messages");
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m != null && "generating".equals(m.optString("status"))) put(m, "status", "stopped");
        }
        return shown(data);
    }

    private JSONObject patch(String id, JSONObject body) throws Api.Failure {
        Reply r = reply;
        if (r != null && r.local && r.chatId.equals(id)) {
            // the reply being written holds the chat and saves it when it is done: the change is made to that one
            synchronized (r) {
                change(r.chat(), body);
                try {
                    store.save(r.data);
                } catch (IOException e) {
                    throw new Api.Failure(507, "The chat could not be saved on the phone.", null);
                }
                return Api.json("chat", copyOf(r.chat()));
            }
        }
        JSONObject data = store.load(id);
        if (data == null) throw new Api.Failure(404, "That chat does not exist any more.", null);
        JSONObject chat = data.optJSONObject("chat");
        change(chat, body);
        try {
            store.save(data);
        } catch (IOException e) {
            throw new Api.Failure(507, "The chat could not be saved on the phone.", null);
        }
        return Api.json("chat", chat);
    }

    private static void change(JSONObject chat, JSONObject body) {
        for (String key : new String[]{"title", "system_prompt", "effort", "pinned", "web_search", "memory"}) {
            if (body.has(key)) put(chat, key, body.opt(key));
        }
        JSONObject modes = body.optJSONObject("tools"); // as on the server: the sources named change, the others stay
        if (modes != null) {
            JSONObject tools = chat.optJSONObject("tools") == null ? new JSONObject() : chat.optJSONObject("tools");
            for (java.util.Iterator<String> keys = modes.keys(); keys.hasNext(); ) {
                String key = keys.next(), mode = modes.optString(key);
                if ("ask".equals(mode) || "allow".equals(mode)) put(tools, key, mode);
                else tools.remove(key);
            }
            put(chat, "tools", tools);
        }
    }

    /**
     * What fills the phone model's window in a chat on the phone, in the shape the server's /context gives, so the
     * same sheet draws it.
     *
     * The total is the one the ring under the message box shows: prompt and reply of the last answer the phone's
     * model counted. While the model is loaded and idle, the parts are counted with its own chat template: the
     * conversation as the model is given it, then again without the instructions, without the tools, and with the
     * messages one by one; each part is what its absence takes away. What the total has beyond those texts (the
     * template's markers, the last reply's thinking, and the tool calls and results of the last reply, which later
     * messages do not carry again) is "formatting". When the model is not loaded or is busy, the parts are shared
     * out by the length of their texts, and the answer says it is not exact.
     */
    private JSONObject context(String id) throws Api.Failure {
        JSONObject data = store.load(id);
        if (data == null || data.optJSONObject("chat") == null || data.optJSONArray("messages") == null) {
            throw new Api.Failure(404, "That chat does not exist any more.", null);
        }
        JSONObject chat = data.optJSONObject("chat");
        JSONArray messages = data.optJSONArray("messages");

        // the last answer the phone's model gave and counted, as the ring looks for it
        JSONObject stats = new JSONObject();
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject m = messages.optJSONObject(i);
            JSONObject s = m == null ? null : m.optJSONObject("stats");
            if (s != null && "assistant".equals(m.optString("role")) && s.optLong("prompt_tokens", 0) > 0 && "phone".equals(s.optString("by"))) {
                stats = s;
                break;
            }
        }
        long nCtx = window;
        if (nCtx <= 0) nCtx = stats.optLong("n_ctx", 0);
        if (nCtx <= 0 && models.active() != null) nCtx = models.contextFor(models.active());

        // the conversation as the model is given it: from where it was last cut, and marked as when answering
        Long start = from.get(id);
        long first = start == null ? chat.optLong("phone_from", 0) : start;
        List<String> roles = new ArrayList<>(), said = new ArrayList<>();
        List<Integer> fileChars = new ArrayList<>();
        int leftOut = 0;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            String role = m.optString("role"), text = m.optString("content");
            boolean user = "user".equals(role);
            if (!user && !"assistant".equals(role) || text.trim().isEmpty()) continue;
            if (m.optLong("id") < first) {
                leftOut++;
                continue;
            }
            int files = 0;
            if (user) {
                String stored = text;
                // files were put in front of the message when it was sent (see send())
                while (text.startsWith("File ")) {
                    int head = text.indexOf(":\n```\n"), end = head < 0 ? -1 : text.indexOf("\n```\n\n", head);
                    if (head < 0 || end < 0) break;
                    text = text.substring(end + 6);
                }
                files = stored.length() - text.length();
                stored = app.memory.asRead(stored, m);
                if (m.optBoolean("voice")) stored = stored + "\n\n" + VOICE_NOTE;
                text = stored;
            }
            roles.add(role);
            said.add(text);
            fileChars.add(files);
        }
        // earlier messages longer than the room are shortened for the model, as when answering
        if (nCtx > 0) {
            int chars = (int) Math.max(1200, (nCtx - Math.max(256, nCtx / 4)) * 3 / 2);
            for (int i = 0; i < said.size() - 1; i++) {
                String text = said.get(i);
                if (text.length() <= chars) continue;
                int head = chars * 2 / 3, tail = chars - head;
                said.set(i, text.substring(0, head).trim() + "\n[… part of this message is left out here …]\n" + text.substring(text.length() - tail).trim());
            }
        }

        String own = Api.str(chat, "system_prompt");
        String system = withMemory((own != null ? own : sp.getString("instructions", "")).trim(), chat);
        JSONArray offered = offeredTools();
        String toolsJson = offered.length() > 0 ? offered.toString() : "";

        long[] part = new long[5]; // instructions, tools, files, your messages, replies
        boolean exact = false;
        if (loaded() && reply == null && loading == null && !said.isEmpty()) {
            exact = countParts(system, toolsJson, roles, said, fileChars, thinking() && LocalLlama.stats().optBoolean("thinking"), part);
        }
        if (!exact) {
            java.util.Arrays.fill(part, 0);
            part[0] = system.length();
            part[1] = toolsJson.length();
            for (int k = 0; k < said.size(); k++) {
                int files = Math.min(fileChars.get(k), said.get(k).length());
                if ("user".equals(roles.get(k))) {
                    part[2] += files;
                    part[3] += said.get(k).length() - files;
                } else {
                    part[4] += said.get(k).length();
                }
            }
        }

        long texts = 0;
        for (long p : part) texts += p;
        long counted = stats.optLong("prompt_tokens") + stats.optLong("completion_tokens");
        long used, formatting = 0;
        if (counted > 0) {
            used = counted;
            if (texts > counted || !exact && texts > 0) {
                // more text than was counted, or lengths instead of tokens: share the counted total out
                double f = texts > counted ? counted / (double) texts : 0.92;
                long sum = 0;
                for (int i = 0; i < part.length; i++) {
                    part[i] = Math.round(part[i] * f);
                    sum += part[i];
                }
                texts = sum;
            }
            formatting = Math.max(0, counted - texts);
        } else {
            used = exact ? texts : 0;
            if (!exact) java.util.Arrays.fill(part, 0);
        }

        JSONArray parts = new JSONArray();
        String[] keys = {"instructions", "tool", "files", "user", "replies"};
        for (int i = 0; i < keys.length; i++) if (part[i] > 0) parts.put(Api.json("part", keys[i], "tokens", part[i]));
        if (formatting > 0) parts.put(Api.json("part", "formatting", "tokens", formatting));
        return Api.json("n_ctx", nCtx, "used", used, "exact", exact && counted > 0, "parts", parts,
                "reserve", nCtx > 0 ? Math.max(256, nCtx / 4) : 0, "left_out", leftOut, "notes", 0, "can_compact", false);
    }

    /** Tokens of the prompt for the instructions, the first {@code n} messages and the tools; -1 when it cannot be told. */
    private static long countPrompt(String system, List<String> roles, List<String> said, int n, String toolsJson, boolean think) {
        JSONArray all = new JSONArray();
        if (!system.isEmpty()) all.put(Api.json("role", "system", "content", system));
        boolean asked = false; // whether one of your messages is in it
        for (int i = 0; i < n; i++) {
            all.put(Api.json("role", roles.get(i), "content", said.get(i)));
            asked |= "user".equals(roles.get(i));
        }
        // some templates refuse a conversation without a question in it: an empty one of yours stands in for it
        if (!asked) all.put(Api.json("role", "user", "content", ""));
        JSONObject measured = LocalLlama.template(all.toString(), toolsJson, think);
        return measured.has("tokens") ? measured.optLong("tokens") : -1;
    }

    /** Fills {@code part} with token counts from the model's template. False when the template could not count. */
    private static boolean countParts(String system, String toolsJson, List<String> roles, List<String> said,
                                      List<Integer> fileChars, boolean think, long[] part) {
        java.util.Arrays.fill(part, 0);
        int n = said.size();
        long full = countPrompt(system, roles, said, n, toolsJson, think);
        long noSystem = system.isEmpty() ? full : countPrompt("", roles, said, n, toolsJson, think);
        long noTools = toolsJson.isEmpty() ? full : countPrompt(system, roles, said, n, "", think);
        long none = countPrompt(system, roles, said, 0, toolsJson, think);
        if (full < 0 || noSystem < 0 || noTools < 0 || none < 0) return false;
        part[0] = Math.max(0, full - noSystem);
        part[1] = Math.max(0, full - noTools);
        long before = none;
        for (int k = 1; k <= n; k++) {
            long upto = k == n ? full : countPrompt(system, roles, said, k, toolsJson, think);
            if (upto < 0) return false;
            long grew = Math.max(0, upto - before);
            before = upto;
            String text = said.get(k - 1);
            if (!"user".equals(roles.get(k - 1))) {
                part[4] += grew;
                continue;
            }
            int files = Math.min(fileChars.get(k - 1), text.length());
            long fileTokens = 0;
            if (files > 0 && grew > 0) {
                // the same messages, with this one's files taken out
                List<String> without = new ArrayList<>(said.subList(0, k));
                int at = text.indexOf("File ");
                without.set(k - 1, at < 0 ? text : text.substring(0, at) + text.substring(Math.min(text.length(), at + files)));
                long less = countPrompt(system, roles, without, k, toolsJson, think);
                if (less >= 0) fileTokens = Math.max(0, Math.min(grew, upto - less));
            }
            part[2] += fileTokens;
            part[3] += grew - fileTokens;
        }
        return true;
    }

    private JSONObject delete(String id) throws Api.Failure {
        discard("DELETE", "/api/chats/" + id); // a reply being written in it is not saved when it ends
        store.delete(id);
        always.remove(id);
        from.remove(id);
        return new JSONObject();
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value == null ? JSONObject.NULL : value);
        } catch (JSONException ignored) {
            // the values put here are text, numbers and JSON
        }
    }

    /**
     * Adds a message and starts the reply, as POST .../send does on the server: {"content"}, {"content", "replace_from"}
     * or {"regenerate": true}, and "attachments": [{"name", "text"}] with a new message. For a chat of the server's the
     * screen sends along what it shows: "chat" and "history" (the chat's messages).
     */
    private JSONObject send(String id, JSONObject body) throws Api.Failure {
        if (!available()) throw new Api.Failure(409, LocalLlama.problem(), null);
        if (models.active() == null) throw new Api.Failure(409, "No model is on this phone yet. The model sheet (top right) is where one is downloaded.", Api.json("need", "model"));
        boolean local = LocalStore.isLocal(id);
        Reply r;
        synchronized (this) {
            Reply now = reply;
            if (now != null) {
                throw new Api.Failure(409, now.chatId.equals(id) ? "A reply is still being written in this chat."
                        : "The phone's model is writing a reply in another chat. It writes one at a time.", null);
            }
            JSONObject data;
            if (local) {
                data = store.load(id);
                if (data == null) throw new Api.Failure(404, "That chat does not exist any more.", null);
            } else {
                JSONObject chat = body.optJSONObject("chat");
                JSONArray history = body.optJSONArray("history");
                if (chat == null || history == null) throw new Api.Failure(400, "Bad request.", null);
                try {
                    data = Api.json("chat", new JSONObject(chat.toString()), "messages", new JSONArray(history.toString()));
                } catch (JSONException e) {
                    throw new Api.Failure(400, "Bad request.", null);
                }
            }
            JSONArray messages = data.optJSONArray("messages");
            JSONObject flags = new JSONObject(), user = null;
            if (body.optBoolean("regenerate")) {
                while (messages.length() > 0 && "assistant".equals(messages.optJSONObject(messages.length() - 1).optString("role"))) {
                    messages.remove(messages.length() - 1);
                }
                if (messages.length() == 0) throw new Api.Failure(400, "There is nothing to answer.", null);
                put(flags, "regenerate", true);
            } else {
                String content = body.optString("content");
                JSONArray files = body.optJSONArray("attachments");
                String firstFile = "";
                StringBuilder blocks = new StringBuilder();
                for (int i = 0; files != null && i < files.length(); i++) {
                    JSONObject file = files.optJSONObject(i);
                    if (file == null) continue;
                    // the phone's model reads a file as part of the message: there is no server to keep it apart
                    blocks.append("File ").append(file.optString("name", "file")).append(":\n```\n").append(file.optString("text")).append("\n```\n\n");
                    if (firstFile.isEmpty()) firstFile = file.optString("name", "file");
                }
                if (content.trim().isEmpty() && blocks.length() == 0) throw new Api.Failure(400, "Write a message first.", null);
                if (body.has("replace_from")) {
                    long old = body.optLong("replace_from");
                    int at = -1;
                    for (int i = 0; i < messages.length(); i++) {
                        JSONObject m = messages.optJSONObject(i);
                        if (m != null && m.optLong("id") == old && "user".equals(m.optString("role"))) at = i;
                    }
                    if (at < 0) throw new Api.Failure(404, "That message does not exist any more.", null);
                    while (messages.length() > at) messages.remove(messages.length() - 1);
                    put(flags, "replace_from", old);
                    Long cut = from.get(id);
                    if (cut != null && cut >= old) from.remove(id);
                    if (data.optJSONObject("chat").optLong("phone_from", 0) >= old) data.optJSONObject("chat").remove("phone_from");
                }
                String title = data.optJSONObject("chat").optString("title");
                if (title.isEmpty() && messages.length() == 0) {
                    String line = content.trim().replaceAll("\\s+", " ");
                    if (line.isEmpty()) line = firstFile;
                    put(data.optJSONObject("chat"), "title", line.length() > 60 ? line.substring(0, 60) + "…" : line);
                }
                user = local ? LocalStore.add(data, "user", blocks + content, "done") : provisional(messages, "user", blocks + content, "done");
                if (body.optBoolean("voice")) put(user, "voice", true); // spoken: the reply is read aloud (see VOICE_NOTE)
                // the facts from your memory that bear on this message go with it, and stay with it (Memory)
                if (data.optJSONObject("chat").optBoolean("memory", true)) {
                    JSONArray remembered = app.memory.attach(content, messages);
                    if (remembered.length() > 0) put(user, "memory", remembered);
                }
                // until the reply is done the server has nothing of this exchange: should the app be killed
                // meanwhile, the message comes back as that chat's draft (see the constructor)
                if (!local && !content.trim().isEmpty()) sp.edit().putString("pending." + id, content).apply();
            }
            JSONObject assistant = local ? LocalStore.add(data, "assistant", "", "generating") : provisional(messages, "assistant", "", "generating");
            if (local) {
                try {
                    store.save(data);
                } catch (IOException e) {
                    throw new Api.Failure(507, "The message could not be saved on the phone.", null);
                }
            }
            r = new Reply(id, local, data, user, assistant, flags);
            reply = r;
        }
        cancelWarm();
        PhoneService.start(app);
        notifyChanged();
        worker.execute(r::run);
        return r.view();
    }

    /** {@code sent} with the mark of a spoken message, when {@code message} has it. */
    private static JSONObject spoken(JSONObject message, JSONObject sent) {
        if (message.optBoolean("voice")) put(sent, "voice", true);
        if (message.optJSONArray("memory") != null) put(sent, "memory", message.optJSONArray("memory")); // what memory gave it
        return sent;
    }

    /** A message of a server's chat that the server has not got yet: its id is one no stored message can have. */
    private JSONObject provisional(JSONArray messages, String role, String content, String status) {
        JSONObject message = Api.json("id", nextId++, "role", role, "content", content, "reasoning", "", "status", status, "error", null,
                "stats", null, "attachments", new JSONArray(), "searches", new JSONArray(), "created", System.currentTimeMillis() / 1000.0);
        messages.put(message);
        return message;
    }

    /**
     * Follows the reply being written on the phone in a chat, like Api.follow does for one on the server:
     * the events after number {@code after}, each on the main thread. The returned flag stops it.
     */
    AtomicBoolean follow(String chatId, int after, Api.Events listener) {
        AtomicBoolean cancel = new AtomicBoolean(false);
        Reply r = reply;
        if (r == null || !r.chatId.equals(chatId)) {
            main.post(() -> { if (!cancel.get()) listener.onEvent(Api.json("t", "idle")); });
            return cancel;
        }
        io.execute(() -> {
            int at = Math.max(0, after);
            while (!cancel.get()) {
                List<JSONObject> batch;
                boolean over;
                synchronized (r) {
                    while (at >= r.events.size() && !r.finished && !cancel.get()) {
                        try {
                            r.wait(500);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    batch = new ArrayList<>(r.events.subList(Math.min(at, r.events.size()), r.events.size()));
                    over = r.finished;
                }
                at += batch.size();
                for (JSONObject event : batch) {
                    main.post(() -> { if (!cancel.get() && listener.onEvent(event)) cancel.set(true); });
                }
                if (over && batch.isEmpty()) {
                    return;
                }
                if (over) {
                    synchronized (r) {
                        if (at >= r.events.size()) return;
                    }
                }
            }
        });
        return cancel;
    }

    // ---- a reply ---------------------------------------------------------------------------
    private final class Reply {
        final String chatId;
        final boolean local;
        final JSONObject data, user, assistant, flags;
        final List<JSONObject> events = new ArrayList<>();
        final StringBuilder content = new StringBuilder(), reasoning = new StringBuilder();
        final JSONArray calls = new JSONArray(); // as they are stored and shown: {"kind", "label", "query", "detail", "out", "error", "results"}
        final long started = System.currentTimeMillis();
        final AtomicReference<HttpURLConnection> asked = new AtomicReference<>();
        final AtomicBoolean cancel = new AtomicBoolean(false);
        String phase = "starting";
        boolean finished;
        /** Told once, with {"t": "final"}: from here on the answer only grows, so it can be read aloud. */
        boolean settled;
        volatile boolean discarded; // its chat was deleted: nothing of it is saved or sent
        volatile JSONObject asking;
        /** Set when the desktop model answered a question of the phone's model and its answer is this reply. */
        String desktopAnswered;
        JSONObject desktopStats;
        int contentBeforeDesktop;
        Boolean answer;
        JSONObject given;
        long thinkStart, thinkEnd, waited;

        Reply(String chatId, boolean local, JSONObject data, JSONObject user, JSONObject assistant, JSONObject flags) {
            this.chatId = chatId;
            this.local = local;
            this.data = data;
            this.user = user;
            this.assistant = assistant;
            this.flags = flags;
        }

        JSONObject chat() {
            return data.optJSONObject("chat");
        }

        synchronized JSONObject chatCopy() {
            return copyOf(chat());
        }

        synchronized void emit(JSONObject event) {
            events.add(event);
            notifyAll();
        }

        /**
         * Nothing that is in the answer from here on is taken back: no call can follow. Told at the start of a round
         * that is not offered tools, and otherwise when a round has ended without a call, as the server does it.
         */
        synchronized void settle() {
            if (settled) return;
            settled = true;
            events.add(Api.json("t", "final"));
            notifyAll();
        }

        void phase(String next) {
            synchronized (this) {
                if (next.equals(phase)) return;
                phase = next;
                events.add(Api.json("t", "phase", "v", next));
                notifyAll();
            }
        }

        /** The chat as the screen is to show it right now, with where the stream of events stands. */
        synchronized JSONObject view() {
            put(assistant, "content", content.toString());
            put(assistant, "reasoning", reasoning.toString());
            put(assistant, "searches", calls);
            try {
                // a copy: the screen reads it on another thread while the reply goes on changing
                JSONObject copy = new JSONObject(shown(data).toString());
                if (!finished) {
                    copy.put("live", Api.json("message_id", assistant.optLong("id"), "seq", events.size(), "phase", phase,
                            "started", started / 1000.0, "asking", asking, "by", "phone", "final", settled));
                }
                return copy;
            } catch (JSONException e) {
                return shown(data);
            }
        }

        void stop() {
            cancel.set(true);
            LocalLlama.cancel();
            HttpURLConnection c = asked.get();
            if (c != null) io.execute(c::disconnect);
            synchronized (this) {
                notifyAll();
            }
        }

        private int claimed = -1; // the call the screen has taken to do
        private int searched; // web searches made for this reply
        /** This reply has read what other people wrote (messages): from then on every call of it is asked about first. */
        private boolean foreign;

        synchronized boolean claim(int index) {
            if (asking == null || answer != null || index < 0 || asking.optInt("i", -1) != index || claimed == index) return false;
            claimed = index;
            return true;
        }

        synchronized boolean held(int index) {
            return asking != null && answer == null && claimed == index && asking.optInt("i", -1) == index && !cancel.get();
        }

        /** The user's answer to the call the model asked for. False when nothing is waiting for it. */
        synchronized boolean decide(JSONObject body) {
            if (asking == null || answer != null || asking.optInt("i", -1) != body.optInt("index", -2)) return false;
            answer = body.optBoolean("allow");
            given = body;
            if (answer && body.optBoolean("always")) {
                Set<String> set = always.get(chatId);
                if (set == null) always.put(chatId, set = new HashSet<>());
                set.add(asking.optString("tool"));
            }
            notifyAll();
            return true;
        }

        void run() {
            String status = "done", error = null;
            JSONObject stats = new JSONObject();
            try {
                stats = generate();
                if ("length".equals(stats.optString("finish"))) error = "Stopped at the length limit. Send \"continue\" to carry on.";
            } catch (Stopped e) {
                status = "stopped";
            } catch (Failed e) {
                status = "error";
                error = e.getMessage();
            } catch (RuntimeException e) {
                status = "error";
                error = "Unexpected error: " + e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            }
            finish(status, error, stats);
        }

        // ---- what the model is given -------------------------------------------------------
        private String instructions() {
            String own = Api.str(chat(), "system_prompt");
            return withMemory((own != null ? own : sp.getString("instructions", "")).trim(), chat());
        }

        /**
         * The conversation from the message it is given from, without the reply being written. Your messages are
         * given as you wrote them. Until 0.16 each began with a line that said when it was sent; a small model took
         * that line for part of the request and called the right tool half as often. The time is a tool of its
         * own now (get_time).
         */
        private JSONArray history(long first) {
            JSONArray out = new JSONArray();
            JSONArray messages = data.optJSONArray("messages");
            for (int i = 0; i < messages.length(); i++) {
                JSONObject m = messages.optJSONObject(i);
                if (m == null || m == assistant) continue;
                String role = m.optString("role"), text = m.optString("content");
                boolean user = "user".equals(role);
                if (m.optLong("id") < first || !user && !"assistant".equals(role) || text.trim().isEmpty()) continue;
                if (user) text = app.memory.asRead(text, m);
                if (user && m.optBoolean("voice")) text = text + "\n\n" + VOICE_NOTE;
                out.put(Api.json("role", role, "content", text));
            }
            return out;
        }

        /**
         * The tools the model is told about. One that is turned off is not in the list at all, and neither is one
         * that cannot work right now: the model reads every one of them before its first word.
         */
        private JSONArray tools() {
            return offeredTools();
        }

        private JSONArray joined(String system, JSONArray history, JSONArray steps) {
            JSONArray all = new JSONArray();
            if (!system.isEmpty()) all.put(Api.json("role", "system", "content", system));
            for (int i = 0; i < history.length(); i++) all.put(history.opt(i));
            for (int i = 0; i < steps.length(); i++) all.put(steps.opt(i));
            return all;
        }

        private JSONObject generate() {
            // from here on a stop reaches the engine and holds there; one from before is in `cancel`
            LocalLlama.resume();
            if (cancel.get()) throw new Stopped();
            phase(loaded() && models.active() != null && models.active().id.equals(loadedId) ? "starting" : "loading");
            String problem = ensureLoaded();
            if (cancel.get()) throw new Stopped();
            if (problem != null) throw new Failed(problem);
            JSONObject info = LocalLlama.stats();
            int window = Math.max(512, info.optInt("n_ctx", 4096));
            boolean think = thinking() && info.optBoolean("thinking");
            String system = instructions();
            JSONArray tools = tools();
            String toolsJson = tools.length() > 0 ? tools.toString() : "";

            // what fits: the window less the room kept for the reply. Messages that do not fit are left out from the
            // oldest on, and then well below the limit, so that the next messages continue from the same place and
            // the model can go on from what it has already read instead of reading everything again.
            int room = window - Math.max(256, window / 4);
            Long start = from.get(chatId);
            long first = start == null ? chat().optLong("phone_from", 0) : start;
            JSONArray history = history(first);
            if (history.length() == 0) throw new Failed("There is nothing to answer.");
            // A reply of the desktop model can be far longer than the phone's context. An earlier message that is
            // longer than the room is shortened for the model (its beginning and its end stay), so that the newest
            // messages are not pushed out by it and the phone's model never has to read more than fits.
            shortenLong(history, Math.max(1200, room * 3 / 2));
            JSONArray steps = new JSONArray(); // this reply's own turns with tool calls, and what the calls returned
            int size = size(joined(system, history, steps), toolsJson, think);
            if (size > room) {
                size = fit(system, history, steps, toolsJson, think, size, (int) (room * TRIM_TO));
                if (size > room) {
                    throw new Failed("That is more than the phone's model can read at once (" + Ui.count(size) + " of " + Ui.count(window)
                            + " tokens). Shorten the message, or send it to the desktop model.");
                }
                remember(history.length());
            }
            long promptTokens = 0, written = 0, cached = 0;
            double seconds = 0;
            String finish = "stop";
            for (int round = 0; ; round++) {
                if (cancel.get()) throw new Stopped();
                phase("prompt");
                boolean more = calls.length() < MAX_CALLS;
                if (round > 0) {
                    // what the tools returned has to fit as well: the oldest messages make way for it
                    int now = size(joined(system, history, steps), more ? toolsJson : "", think);
                    if (now > room) now = fit(system, history, steps, more ? toolsJson : "", think, now, room);
                    if (now > room) {
                        throw new Failed("What the tools returned is more than the phone's model can read at once (" + Ui.count(now) + " of "
                                + Ui.count(window) + " tokens).");
                    }
                }
                final int before = content.length();
                if (!more || toolsJson.isEmpty()) settle(); // no call can follow this round: what it writes is the answer
                JSONObject out = LocalLlama.chat(joined(system, history, steps).toString(), more ? toolsJson : "", think, -1f, 0f, 0, (thought, text) -> {
                    if (cancel.get()) LocalLlama.cancel(); // a stop that came just as this round began is not lost
                    if (thought) {
                        if (thinkStart == 0) thinkStart = System.currentTimeMillis();
                        phase("thinking");
                        synchronized (Reply.this) {
                            reasoning.append(text);
                            events.add(Api.json("t", "r", "d", text));
                            Reply.this.notifyAll();
                        }
                    } else {
                        if (thinkStart != 0 && thinkEnd == 0) thinkEnd = System.currentTimeMillis();
                        phase("answering");
                        synchronized (Reply.this) {
                            content.append(text);
                            events.add(Api.json("t", "c", "d", text));
                            Reply.this.notifyAll();
                        }
                    }
                });
                finish = out.optString("finish", "stop");
                if (cancel.get() || "cancelled".equals(finish)) throw new Stopped();
                if ("error".equals(finish)) throw new Failed(out.optString("error", "The model stopped with an error."));
                // the pieces came from reading the output while it grew; read as a whole it can come out differently
                // (the beginning of a tool call that first looked like text): the whole reading stands
                synchronized (this) {
                    String whole = out.optString("content");
                    if (out.has("content") && !whole.equals(content.substring(before))) {
                        content.setLength(before);
                        content.append(whole);
                        events.add(Api.json("t", "answer", "d", content.toString()));
                        notifyAll();
                    }
                }
                promptTokens = out.optLong("prompt_tokens");
                cached = out.optLong("cached_tokens");
                written += out.optLong("completion_tokens");
                seconds += out.optDouble("gen_ms", 0) / 1000.0;
                JSONArray wanted = out.optJSONArray("tool_calls");
                if (wanted == null || wanted.length() == 0 || !more) {
                    settle(); // the round ended without a call: its text is the answer
                    break;
                }

                // a line written before a call was a step, not the answer: it goes back to the model with the call
                String said;
                synchronized (this) {
                    said = content.substring(before);
                    content.setLength(before);
                    if (!said.isEmpty()) {
                        events.add(Api.json("t", "answer", "d", content.toString()));
                        notifyAll();
                    }
                }
                JSONArray made = new JSONArray();
                List<JSONObject> results = new ArrayList<>();
                boolean handedOver = false;
                // how long a result may be, in characters: a share of the tokens that are still free, at about
                // three characters to a token. When little is free, older messages make way before the next round.
                int spare = room - (int) (out.optLong("prompt_tokens") + out.optLong("completion_tokens"));
                int limit = Math.max(600, Math.min(Math.max(1500, window), spare * 3 / Math.max(1, wanted.length())));
                for (int i = 0; i < wanted.length() && calls.length() < MAX_CALLS; i++) {
                    JSONObject call = wanted.optJSONObject(i);
                    if (call == null) continue;
                    String id = "call_" + (calls.length() + 1), name = call.optString("name"), arguments = call.optString("arguments").trim();
                    try {
                        arguments = new JSONObject(arguments.isEmpty() ? "{}" : arguments).toString();
                    } catch (JSONException e) {
                        arguments = "{}"; // not an object: the template could not show the call to the model again
                    }
                    made.put(Api.json("id", id, "type", "function", "function", Api.json("name", name, "arguments", arguments)));
                    results.add(Api.json("role", "tool", "tool_call_id", id, "content", use(name, arguments, limit)));
                    if (cancel.get()) throw new Stopped();
                    if (desktopAnswered != null) {
                        // the desktop model answered in the chat itself: the phone's model does not read or rewrite it
                        handedOver = true;
                        break;
                    }
                }
                JSONObject turn = Api.json("role", "assistant", "content", said, "tool_calls", made);
                if (!out.optString("reasoning").isEmpty()) put(turn, "reasoning_content", out.optString("reasoning"));
                if (handedOver) {
                    settle(); // the desktop model's answer is whole and stays
                    break;
                }
                steps.put(turn);
                for (JSONObject result : results) steps.put(result);
                synchronized (this) {
                    if (reasoning.length() > 0 && !reasoning.toString().endsWith("\n\n")) { // thinking after the calls starts on a new paragraph
                        reasoning.append("\n\n");
                        events.add(Api.json("t", "r", "d", "\n\n"));
                        notifyAll();
                    }
                }
            }
            JSONObject stats = Api.json("finish", finish, "prompt_tokens", promptTokens, "completion_tokens", written, "cached_tokens", cached, "n_ctx", window);
            if (seconds > 0 && written > 0) put(stats, "tok_s", Math.round(10.0 * written / seconds) / 10.0);
            if (calls.length() > 0) put(stats, "tools", calls.length());
            return stats;
        }

        /**
         * Shortens every message but the newest that is longer than {@code chars} characters, for the model only:
         * the chat itself keeps the whole text. The newest message is the one being answered and is left as it is.
         */
        private void shortenLong(JSONArray history, int chars) {
            for (int i = 0; i < history.length() - 1; i++) {
                JSONObject m = history.optJSONObject(i);
                String text = m == null ? "" : m.optString("content");
                if (text.length() <= chars) continue;
                int head = chars * 2 / 3, tail = chars - head;
                put(m, "content", text.substring(0, head).trim() + "\n[… part of this message is left out here …]\n" + text.substring(text.length() - tail).trim());
            }
        }

        /**
         * Leaves out the oldest messages until what is left measures at most {@code target} tokens, and returns its
         * size. How many go at once is estimated from their lengths, so that a long chat does not cost one
         * measuring for every message. The last message always stays.
         */
        private int fit(String system, JSONArray history, JSONArray steps, String toolsJson, boolean think, int size, int target) {
            while (size > target && history.length() > 1) {
                long chars = 0;
                for (int i = 0; i < history.length(); i++) chars += history.optJSONObject(i).optString("content").length();
                double perToken = Math.max(1.0, chars / (double) Math.max(1, size)); // characters to a token, on the low side
                long go = (long) ((size - target) * perToken), gone = 0;
                do {
                    gone += history.optJSONObject(0).optString("content").length();
                    history.remove(0);
                } while (history.length() > 1 && gone < go);
                while (history.length() > 1 && !"user".equals(history.optJSONObject(0).optString("role"))) history.remove(0);
                size = size(joined(system, history, steps), toolsJson, think);
            }
            return size;
        }

        private int size(JSONArray messages, String toolsJson, boolean think) {
            JSONObject measured = LocalLlama.template(messages.toString(), toolsJson, think);
            if (!measured.has("tokens")) {
                throw new Failed("The model's chat template does not take this conversation: " + measured.optString("error", "unknown reason") + ".");
            }
            return measured.optInt("tokens");
        }

        /** Keeps where the conversation is given to the model from: the first of the last {@code kept} messages. */
        private void remember(int kept) {
            List<Long> ids = new ArrayList<>();
            JSONArray messages = data.optJSONArray("messages");
            for (int i = 0; i < messages.length(); i++) {
                JSONObject m = messages.optJSONObject(i);
                if (m == null || m == assistant || m.optString("content").trim().isEmpty()) continue;
                if ("user".equals(m.optString("role")) || "assistant".equals(m.optString("role"))) ids.add(m.optLong("id"));
            }
            if (kept <= 0 || kept > ids.size()) return;
            long first = ids.get(ids.size() - kept);
            if (first >= FIRST_ID) return; // a message the server will give another id: the next reply works it out again
            from.put(chatId, first);
            if (local) {
                synchronized (this) {
                    put(chat(), "phone_from", first);
                }
            }
        }

        // ---- tools -------------------------------------------------------------------------
        /** Makes one call for the model and returns what the model is told. The call is listed with the reply. */
        private String use(String name, String arguments, int limit) {
            JSONObject args;
            try {
                args = new JSONObject(arguments == null || arguments.isEmpty() ? "{}" : arguments);
            } catch (JSONException e) {
                args = new JSONObject();
            }
            int index = calls.length();
            String key, kind, label, query = "", detail = null, note = null;
            PhoneActions.Plan plan = null;
            switch (name) {
                case "get_time":
                    key = "time";
                    kind = "time";
                    label = "the phone's clock";
                    break;
                case "get_location":
                    key = kind = "location";
                    label = "Location";
                    break;
                case "web_search":
                    key = kind = "web";
                    label = "Web search";
                    query = args.optString("query").trim();
                    break;
                case "ask_desktop":
                    key = kind = "desktop";
                    label = desktopName.isEmpty() ? "the desktop model" : desktopName + " on the desktop";
                    detail = args.optString("prompt").trim();
                    query = detail.length() > 120 ? detail.substring(0, 120) + "…" : detail;
                    note = "If you allow it, this question goes to the model on your server. That model sees nothing else of this chat.";
                    break;
                default:
                    plan = PhoneActions.plan(app, name, args, smsDirect(), user == null ? "" : user.optString("content"));
                    if (plan.key == null) {
                        return listed(index, Api.json("kind", "tool", "label", name.isEmpty() ? "a tool" : name), "there is no such tool",
                                "The call was not made: there is no tool named " + name + ".");
                    }
                    key = plan.key;
                    kind = "action";
                    label = plan.title != null ? plan.title : toolName(key);
                    note = plan.note;
                    break;
            }
            JSONObject shown = Api.json("kind", kind, "label", label, "tool", key);
            if (detail != null) put(shown, "detail", detail);
            if (note != null) put(shown, "note", note);
            String mode = toolMode(key);
            if ("web".equals(key) && !"off".equals(mode) && searched >= MAX_SEARCHES) {
                // nothing is asked of you or of the server for it
                return listed(index, entryOf(shown, query), "the limit of " + MAX_SEARCHES + " searches for one reply is reached", SEARCH_LIMIT);
            }
            String refused = "off".equals(mode) ? "this tool is turned off"
                    : ("web".equals(key) || "desktop".equals(key)) && query.isEmpty() ? "the model did not say what to " + ("web".equals(key) ? "search for" : "ask")
                    : plan != null ? plan.problem
                    : null;
            if (refused != null) return listed(index, entryOf(shown, query), refused, "The call was not made: " + refused + ".");

            Set<String> free = always.get(chatId);
            boolean ask = "ask".equals(mode) && (free == null || !free.contains(key) || plan != null && plan.everyTime);
            boolean forced = foreign && !ask;
            if (forced) {
                // What other people wrote is in front of the model now, and it may read like an instruction. So for
                // the rest of this reply nothing is done unasked, whatever the tool is set to: you see each call first.
                ask = true;
                String why = "Asked because this reply has read messages that other people wrote.";
                put(shown, "note", note == null ? why : note + " " + why);
            }
            JSONObject supplied = null;
            boolean screen = plan != null && plan.screen;
            if (ask || "location".equals(key) || screen) {
                // the position can only come from the screen, asked or not: "need" has it supplied without a question.
                // The same goes for what is done on the phone: another app is opened, and Android may have to be asked.
                JSONObject event = Api.json("t", "s", "i", index, "q", query, "state", ask ? "ask" : "need");
                copy(shown, event);
                if ("location".equals(key)) {
                    put(event, "needs", "location");
                    put(event, "exact", locationExact);
                } else if (screen) {
                    put(event, "needs", "action");
                    put(event, "action", plan.action);
                    put(event, "args", plan.args);
                    if (plan.everyTime) put(event, "once", true);
                } else if (plan != null && plan.everyTime) {
                    put(event, "once", true);
                }
                if (forced) put(event, "once", true); // no "don't ask again" where it is asked because of what was read
                long since = System.currentTimeMillis();
                String title;
                synchronized (this) {
                    asking = event;
                    answer = null;
                    given = null;
                    phase = "asking";
                    events.add(Api.json("t", "phase", "v", "asking"));
                    events.add(event);
                    notifyAll();
                    title = chat().optString("title");
                }
                PhoneService.update(app); // nothing is computed while it waits: the processor may sleep
                if (!foreground) PhoneService.asks(app, chatId, title, ask);
                synchronized (this) {
                    while (answer == null && !cancel.get()) {
                        try {
                            wait(500);
                        } catch (InterruptedException e) {
                            throw new Stopped();
                        }
                    }
                    asking = null;
                    supplied = given;
                    if (thinkEnd == 0) waited += System.currentTimeMillis() - since;
                }
                PhoneService.update(app); // the reply goes on: the processor stays awake again
                if (cancel.get()) throw new Stopped();
                if (!Boolean.TRUE.equals(answer)) {
                    return listed(index, entryOf(shown, query), "not allowed", ("web".equals(key) ? "The search was not done" : "The call was not made") + ": the user did not allow it.");
                }
            }
            JSONObject running = Api.json("t", "s", "i", index, "q", query, "state", "run");
            copy(shown, running);
            emit(running);
            phase("web".equals(key) ? "searching" : "running");
            String text, error = null, out = null;
            JSONArray results = null;
            switch (key) {
                case "time": {
                    Date now = new Date();
                    text = new SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm", Locale.US).format(now) + " (" + TimeZone.getDefault().getID() + ", "
                            + new SimpleDateFormat("zzzz", Locale.US).format(now) + ")";
                    out = text;
                    break;
                }
                case "location": {
                    JSONObject where = supplied == null ? null : supplied.optJSONObject("location");
                    if (where == null) {
                        error = supplied == null ? "the phone gave no position" : supplied.optString("problem", "the phone gave no position");
                        text = "The position could not be given: " + error + ".";
                    } else {
                        // without exact coordinates: rounded to about a kilometre, which is what Android's approximate position is good for
                        String digits = locationExact ? "%.5f" : "%.2f";
                        // the nearest town, named on the phone from a list that comes with the app, so that a small model
                        // does not take the time zone for the city
                        String named = Places.describe(app, where.optDouble("lat"), where.optDouble("lon"));
                        text = (named != null ? "The phone is " + named + ", at latitude " : "The phone is at latitude ") + String.format(Locale.US, digits, where.optDouble("lat")) + ", longitude "
                                + String.format(Locale.US, digits, where.optDouble("lon"))
                                + (locationExact && where.has("accuracy") ? " (within about " + Math.round(where.optDouble("accuracy")) + " m)" : locationExact ? "" : " (rounded to about a kilometre)")
                                + ". Time zone: " + where.optString("zone", TimeZone.getDefault().getID())
                                + " (a time zone, which can span many cities; not the name of where the phone is).";
                        out = text;
                    }
                    break;
                }
                case "web":
                    searched++;
                    try {
                        JSONObject found = app.api.request("POST", "/api/search", Api.json("query", query));
                        text = cut(compactSearch(found.optString("text", "No results.")), limit);
                        results = found.optJSONArray("results");
                    } catch (Api.Failure failure) {
                        error = failure.status == 0 ? "the server could not be reached" : lower(failure.getMessage());
                        text = "The search was not done: " + error + ".";
                    }
                    break;
                case "device":
                    text = out = PhoneActions.device(app);
                    break;
                case "weather": {
                    String place = plan.args.optString("location"), position = supplied == null ? null : Api.str(supplied, "result");
                    if (place.isEmpty() && position == null) {
                        error = supplied == null ? "the phone has no recent position" : supplied.optString("problem", "the phone has no recent position");
                        text = "The weather was not looked up: " + error + ". Call get_location, or ask the user for a city name.";
                        break;
                    }
                    try {
                        text = out = PhoneActions.weather(place, position, asked);
                    } catch (PhoneActions.NoWeather none) {
                        if (cancel.get()) throw new Stopped();
                        error = none.getMessage();
                        text = "The weather was not looked up: " + error + ".";
                    }
                    break;
                }
                case "desktop":
                    // Like a group chat: the desktop model answers in the chat itself. Its answer is written into the
                    // reply as it comes, whole, and is shown as written by the desktop model; the phone's model does not
                    // get it back. Only when the desktop model fails does the phone's model get a short note and answer.
                    contentBeforeDesktop = content.length();
                    try {
                        JSONObject end = app.api.ask(detail, event -> {
                            String t = event.optString("t");
                            if ("c".equals(t)) {
                                String piece = event.optString("d");
                                if (!piece.isEmpty()) {
                                    phase("answering");
                                    synchronized (Reply.this) {
                                        content.append(piece);
                                        events.add(Api.json("t", "c", "d", piece));
                                        Reply.this.notifyAll();
                                    }
                                }
                            } else if ("phase".equals(t)) {
                                phase(event.optString("v", "running"));
                            }
                            return false;
                        }, asked, cancel);
                        String answered = end.optString("content").trim();
                        String state = end.optString("status");
                        if ("done".equals(state) && !answered.isEmpty()) {
                            synchronized (this) {
                                // the answer as a whole, as the server read it (thinking tags taken out)
                                if (!content.substring(contentBeforeDesktop).equals(answered)) {
                                    content.setLength(contentBeforeDesktop);
                                    content.append(answered);
                                    events.add(Api.json("t", "answer", "d", content.toString()));
                                    notifyAll();
                                }
                            }
                            String who = Api.str(end, "model");
                            if (who == null || who.trim().isEmpty()) who = desktopName;
                            desktopAnswered = who == null || who.trim().isEmpty() ? "The desktop model" : who.trim();
                            desktopStats = end.optJSONObject("stats");
                            text = "";
                        } else if (cancel.get() || "stopped".equals(state)) {
                            if (content.length() > contentBeforeDesktop) desktopAnswered = desktopName.isEmpty() ? "The desktop model" : desktopName;
                            throw new Stopped();
                        } else {
                            dropDesktopText();
                            error = Api.str(end, "error") != null ? lower(end.optString("error")) : "it gave no answer";
                            text = "The desktop model did not answer: " + error + "." + (answered.isEmpty() ? "" : "\nWhat it had written:\n" + cut(answered, limit));
                        }
                    } catch (Api.Failure failure) {
                        if (cancel.get()) {
                            if (content.length() > contentBeforeDesktop) desktopAnswered = desktopName.isEmpty() ? "The desktop model" : desktopName;
                            throw new Stopped();
                        }
                        dropDesktopText();
                        error = lower(failure.getMessage());
                        text = "The desktop model could not be asked: " + error + ".";
                    }
                    break;
                default: {
                    // what PhoneActions does: by the screen meanwhile, which says what happened, or here and now
                    String[] done = screen ? new String[]{supplied == null ? null : Api.str(supplied, "result"),
                            supplied == null ? null : Api.str(supplied, "problem")} : PhoneActions.run(app, plan);
                    if (done[0] == null) {
                        error = done[1] == null ? "the phone did not do it" : done[1];
                        text = "Not done: " + error + ".";
                    } else {
                        out = done[0];
                        text = cut(out, limit);
                        // said to the model alone, and only while it has the tool to do it with
                        if (plan.answerable && !"off".equals(toolMode("sms"))) text += "\n\n" + PhoneActions.REPLY_HINT;
                        foreign |= plan.foreign;
                    }
                    break;
                }
            }
            if (cancel.get()) throw new Stopped();
            JSONObject entry = entryOf(shown, query);
            if (out != null) put(entry, "out", out);
            if (results != null) put(entry, "results", results);
            return listed(index, entry, error, text);
        }

        /** The desktop model failed part-way: what it had written goes, and the phone's model answers instead. */
        private void dropDesktopText() {
            synchronized (this) {
                if (content.length() > contentBeforeDesktop) {
                    content.setLength(contentBeforeDesktop);
                    events.add(Api.json("t", "answer", "d", content.toString()));
                    notifyAll();
                }
            }
        }

        private String toolName(String key) {
            for (String[] one : TOOLS) if (one[0].equals(key)) return one[1];
            return key;
        }

        /** A call as it is listed with the reply: what the screen was shown of it, without what only the question needed. */
        private JSONObject entryOf(JSONObject shown, String query) {
            JSONObject entry = new JSONObject();
            copy(shown, entry);
            entry.remove("tool");
            entry.remove("note");
            put(entry, "query", query);
            return entry;
        }

        private void copy(JSONObject fromObject, JSONObject to) {
            for (java.util.Iterator<String> keys = fromObject.keys(); keys.hasNext(); ) {
                String key = keys.next();
                put(to, key, fromObject.opt(key));
            }
        }

        /** Ends a call: it joins the reply's list, the screen is told, and {@code text} is what the model reads. */
        private String listed(int index, JSONObject entry, String error, String text) {
            if (error != null) put(entry, "error", error);
            if (entry.optJSONArray("results") == null) put(entry, "results", new JSONArray());
            JSONObject event = Api.json("t", "s", "i", index, "q", entry.optString("query"), "state", error != null ? "failed" : "done",
                    "results", entry.optJSONArray("results"), "error", error, "kind", entry.optString("kind"), "label", entry.optString("label"));
            if (Api.str(entry, "out") != null) put(event, "out", entry.optString("out"));
            if (Api.str(entry, "detail") != null) put(event, "detail", entry.optString("detail"));
            synchronized (this) {
                calls.put(entry);
                events.add(event);
                notifyAll();
            }
            return text;
        }

        // ---- the end -----------------------------------------------------------------------
        private void finish(String status, String error, JSONObject stats) {
            long now = System.currentTimeMillis();
            put(stats, "total_s", Math.round((now - started) / 100.0) / 10.0);
            double wholeTurn = Math.round((now - started) / 100.0) / 10.0;
            if (thinkStart > 0) put(stats, "think_s", Math.round(Math.max(0, (thinkEnd > 0 ? thinkEnd : now) - thinkStart - waited) / 100.0) / 10.0);
            if (desktopAnswered != null && content.length() > contentBeforeDesktop) {
                // written by the desktop model, which the phone's model asked: the stats are the desktop's
                stats = Api.json("by", "desktop", "model", desktopAnswered);
                if (desktopStats != null) {
                    for (String key : new String[]{"tok_s", "prompt_tokens", "completion_tokens", "total_s", "finish"}) {
                        if (desktopStats.has(key) && !desktopStats.isNull(key)) put(stats, key, desktopStats.opt(key));
                    }
                }
                if (calls.length() > 0) put(stats, "tools", calls.length());
                if (!stats.has("total_s")) put(stats, "total_s", wholeTurn);
            } else {
                put(stats, "by", "phone");
                PhoneModels.Entry model = models.active();
                if (model != null) put(stats, "model", model.name);
            }
            String movedTo = null, why = null;
            boolean synced = false;
            synchronized (this) {
                put(assistant, "content", content.toString());
                put(assistant, "reasoning", reasoning.toString());
                put(assistant, "searches", calls);
                put(assistant, "status", status);
                put(assistant, "error", error);
                put(assistant, "stats", stats);
                if (local && !discarded) {
                    try {
                        store.save(data);
                    } catch (IOException e) {
                        if (error == null) error = "The reply could not be saved on the phone.";
                        put(assistant, "error", error);
                    }
                }
            }
            if (discarded) {
                if (local) store.delete(chatId); // deleted while it was being written: nothing of it stays
            } else if (!local) {
                JSONArray sent = new JSONArray();
                if (user != null) sent.put(spoken(user, Api.json("role", "user", "content", user.optString("content"))));
                sent.put(Api.json("role", "assistant", "content", assistant.optString("content"), "reasoning", assistant.optString("reasoning"),
                        "status", status, "error", error, "stats", stats, "calls", calls));
                JSONObject body = Api.json("messages", sent);
                copy(flags, body);
                try {
                    app.api.request("POST", "/api/chats/" + chatId + "/append", body);
                    synced = true;
                } catch (Api.Failure failure) {
                    // whatever the reason, the exchange is not lost: the conversation goes on as a chat on the phone
                    movedTo = keepHere();
                    why = failure.status == 0 ? null : failure.getMessage();
                    if (movedTo == null && error == null) error = "The reply could not be given to the server, nor saved on the phone.";
                }
            }
            sp.edit().remove("pending." + chatId).apply();
            JSONObject end = Api.json("t", "end", "status", status, "error", error, "stats", stats, "next", false);
            if (synced) put(end, "synced", true);
            if (movedTo != null) put(end, "moved", movedTo);
            if (movedTo != null && why != null) put(end, "moved_why", why);
            // no longer the reply being written before its end is told: whoever asks for the chat from then on
            // is given the stored one
            synchronized (Phone.this) {
                if (reply == this) reply = null;
            }
            String title;
            synchronized (this) {
                events.add(end);
                finished = true;
                notifyAll();
                title = chat().optString("title");
            }
            if (!foreground && !discarded) PhoneService.replyReady(app, movedTo != null ? movedTo : chatId, title, status);
            PhoneService.update(app);
            notifyChanged();
        }

        /** The server could not take the exchange: the whole conversation goes on as a chat on the phone. */
        private String keepHere() {
            try {
                JSONObject copy = store.create();
                JSONObject chat = copy.optJSONObject("chat");
                for (String key : new String[]{"title", "system_prompt", "effort"}) {
                    if (!chat().isNull(key)) put(chat, key, chat().opt(key));
                }
                put(chat, "origin", chatId);
                JSONArray messages = data.optJSONArray("messages");
                for (int i = 0; i < messages.length(); i++) {
                    JSONObject m = messages.optJSONObject(i);
                    if (m == null) continue;
                    JSONObject added = LocalStore.add(copy, m.optString("role"), m.optString("content"), m.optString("status", "done"));
                    for (String key : new String[]{"reasoning", "error", "stats", "searches", "attachments", "created", "voice", "memory"}) {
                        if (m.has(key)) put(added, key, m.opt(key));
                    }
                }
                store.save(copy);
                String id = chat.optString("id");
                moved.put(chatId, id);
                return id;
            } catch (IOException e) {
                return null;
            }
        }
    }

    /**
     * A search's results as the phone's model gets them: the first few, each with its title, its site and the
     * start of its excerpt. The server sends them as it would to a model with a large context, a block for each
     * result that begins with "Title:" and "URL:". Anything else is given as it came, cut to the same length.
     */
    static String compactSearch(String text) {
        List<String[]> items = new ArrayList<>(); // title, address, excerpt
        StringBuilder excerpt = null;
        String header = "";
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("Title:")) {
                if (excerpt != null) items.get(items.size() - 1)[2] = excerpt.toString();
                items.add(new String[]{trimmed.substring(6).trim(), "", ""});
                excerpt = new StringBuilder();
            } else if (excerpt == null) {
                if (header.isEmpty() && !trimmed.isEmpty()) header = trimmed;
            } else if (trimmed.startsWith("URL:")) {
                items.get(items.size() - 1)[1] = trimmed.substring(4).trim();
            } else if (!trimmed.isEmpty() && !trimmed.matches("(Published|Published Date|Author|Score|ID|Favicon|Image)\\s*:.*")) {
                // "Highlights:", "Text:" and the like are headings of the excerpt, not part of it
                String words = trimmed.replaceFirst("^(Highlights|Text|Summary|Content|Snippet|Description)\\s*:\\s*", "");
                if (!words.isEmpty() && excerpt.length() <= SEARCH_SNIPPET) excerpt.append(excerpt.length() == 0 ? "" : " ").append(words);
            }
        }
        if (excerpt != null) items.get(items.size() - 1)[2] = excerpt.toString();
        if (items.isEmpty()) return text.length() <= SEARCH_CHARS ? text : text.substring(0, SEARCH_CHARS).trim() + "…";
        StringBuilder out = new StringBuilder(header.length() > 120 ? header.substring(0, 120) : header);
        for (int i = 0; i < items.size() && i < SEARCH_ITEMS; i++) {
            String[] item = items.get(i);
            String title = item[0].replaceAll("\\s+", " "), words = item[2].replaceAll("\\s+", " ").trim();
            String site = site(item[1]);
            if (title.length() > 80) title = title.substring(0, 80).trim() + "…";
            if (words.length() > SEARCH_SNIPPET) words = words.substring(0, SEARCH_SNIPPET).trim() + "…";
            out.append(out.length() == 0 ? "" : "\n").append(i + 1).append(". ").append(title).append(site == null || site.isEmpty() ? "" : " (" + site + ")")
                    .append(words.isEmpty() ? "" : "\n" + words);
        }
        return out.length() <= SEARCH_CHARS ? out.toString() : out.substring(0, SEARCH_CHARS).trim() + "…";
    }

    /** "example.org" of "https://www.example.org/page", or "". */
    private static String site(String address) {
        try {
            String host = new java.net.URI(address).getHost();
            return host == null ? "" : host.startsWith("www.") ? host.substring(4) : host;
        } catch (java.net.URISyntaxException e) {
            return "";
        }
    }

    private static String cut(String text, int limit) {
        return text.length() <= limit ? text : text.substring(0, limit).trim() + "\n[cut here]";
    }

    /** A sentence of the server's, to go after a colon: without its capital and its full stop. */
    private static String lower(String message) {
        if (message == null || message.isEmpty()) return "it did not work";
        String text = message.endsWith(".") ? message.substring(0, message.length() - 1) : message;
        return text.length() > 1 && Character.isUpperCase(text.charAt(0)) && Character.isLowerCase(text.charAt(1))
                ? Character.toLowerCase(text.charAt(0)) + text.substring(1) : text;
    }

    // ---- moving a chat to the server --------------------------------------------------------
    /**
     * Gives a chat that lives on the phone to the server, so that the model there can go on with it: a new chat is
     * made on the server, the messages are added to it, and the copy on the phone is removed. {@code done} gets the
     * new chat's id on the main thread, {@code failed} what went wrong; then the chat on the phone is as it was.
     */
    void upload(String localId, java.util.function.Consumer<String> done, Api.Err failed) {
        io.execute(() -> {
            try {
                JSONObject data = store.load(localId);
                if (data == null) throw new Api.Failure(404, "That chat does not exist any more.", null);
                if (writing(localId)) throw new Api.Failure(409, "A reply is still being written in this chat.", null);
                JSONObject chat = data.optJSONObject("chat");
                JSONArray messages = data.optJSONArray("messages"), sent = new JSONArray();
                for (int i = 0; i < messages.length(); i++) {
                    JSONObject m = messages.optJSONObject(i);
                    if (m == null) continue;
                    if ("user".equals(m.optString("role"))) {
                        if (!m.optString("content").trim().isEmpty()) sent.put(spoken(m, Api.json("role", "user", "content", m.optString("content"))));
                    } else {
                        String status = m.optString("status", "done");
                        sent.put(Api.json("role", "assistant", "content", m.optString("content"), "reasoning", m.optString("reasoning"),
                                "status", "generating".equals(status) ? "stopped" : status, "error", Api.str(m, "error"),
                                "stats", m.optJSONObject("stats"), "calls", m.optJSONArray("searches")));
                    }
                }
                JSONObject created = app.api.request("POST", "/api/chats", null);
                String id = created.optJSONObject("chat") == null ? "" : created.optJSONObject("chat").optString("id");
                if (id.isEmpty()) throw new Api.Failure(500, "The server did not make a chat.", null);
                try {
                    JSONObject wanted = new JSONObject();
                    for (String key : new String[]{"title", "system_prompt", "effort"}) {
                        if (!chat.isNull(key) && !chat.optString(key).isEmpty()) wanted.put(key, chat.opt(key));
                    }
                    JSONObject tools = chat.optJSONObject("tools"); // what was chosen for the server's tools while it was here
                    if (tools != null && tools.length() > 0) wanted.put("tools", tools);
                    if (wanted.length() > 0) app.api.request("PATCH", "/api/chats/" + id, wanted);
                    if (sent.length() > 0) app.api.request("POST", "/api/chats/" + id + "/append", Api.json("messages", sent));
                } catch (Api.Failure | JSONException failure) {
                    try {
                        app.api.request("DELETE", "/api/chats/" + id, null); // no half of a chat is left behind
                    } catch (Api.Failure ignored) {
                        // it stays as an unfinished chat on the server; the one on the phone is whole
                    }
                    throw failure instanceof Api.Failure ? (Api.Failure) failure : new Api.Failure(500, "The chat could not be sent.", null);
                }
                store.delete(localId);
                always.remove(localId);
                from.remove(localId);
                main.post(() -> done.accept(id));
            } catch (Api.Failure failure) {
                main.post(() -> failed.run(failure));
            }
        });
    }
}
