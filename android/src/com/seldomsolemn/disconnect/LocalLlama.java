package com.seldomsolemn.disconnect;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

/**
 * The model that runs on the phone itself: llama.cpp, in libdisconnect_llama.so (android/native). Nothing here
 * touches a network. One model is loaded at a time, and load, generate and chat take turns: they block the
 * thread that calls them, so they are called from a worker (Phone has one). cancel(), isLoaded() and stats()
 * answer at once from any thread.
 *
 * Text crosses to the native side as UTF-8 bytes, since JNI's own strings garble characters outside the basic plane.
 */
final class LocalLlama {
    interface TokenCallback {
        /** A piece of text as soon as the model has written it. Called on the thread that called generate(). */
        void onToken(String piece);
    }

    interface ChatCallback {
        /** A piece of the model's thinking ({@code reasoning}) or of its answer. Called on the thread that called chat(). */
        void onDelta(boolean reasoning, String text);
    }

    /** What the native side calls with each piece: 0 for the answer, 1 for thinking. */
    private interface Sink {
        void piece(int kind, byte[] utf8);
    }

    private static boolean tried, usable;
    private static String problem = "";

    private LocalLlama() {}

    /** Whether this build of the app has the libraries of the on-device model, and this phone can load them. */
    static synchronized boolean available(Context c) {
        if (!tried) {
            tried = true;
            try {
                System.loadLibrary("disconnect_llama");
                // the folder the libraries are installed in: ggml looks there for the libggml-cpu-*.so that fits this processor
                nativeInit(bytes(c.getApplicationInfo().nativeLibraryDir));
                usable = true;
            } catch (UnsatisfiedLinkError e) {
                usable = false;
                String why = String.valueOf(e.getMessage());
                problem = why.contains("couldn't find \"libdisconnect_llama.so\"")
                        ? "This build of the app has no on-device model (it was built without the native libraries, or this phone's processor is not 64-bit ARM)."
                        : "The on-device model could not be started on this phone: " + why;
            }
        }
        return usable;
    }

    /** Why available() said no. */
    static synchronized String problem() {
        return problem;
    }

    /**
     * Loads a GGUF file. {@code nCtx}: the context in tokens (0: 4096; never more than the model was trained with).
     * {@code nThreads}: 0 lets the engine choose: as many as the phone has fast cores, and kept on those (see
     * native/cores.h). Returns "" when it worked, otherwise why it did not.
     */
    static String load(String modelPath, int nCtx, int nThreads) {
        return text(nativeLoad(bytes(modelPath), nCtx, Math.max(0, nThreads)));
    }

    static void unload() {
        nativeUnload();
    }

    static boolean isLoaded() {
        return usable && nativeIsLoaded();
    }

    /**
     * {"loaded", "busy", "name", "path", "n_ctx", "n_ctx_train", "size_bytes", "n_params", "rss_bytes", "template",
     * "thinking", "system"}, and how it computes: "backend_lib" (the libggml-cpu-*.so that was picked for this
     * processor), "kleidiai", "openmp", "thread_pool", "n_threads" and "cores" (writing), "n_threads_batch" and "cores_batch"
     * (reading a prompt), "pinned", "clusters": [{"cores", "speed"}] with "clusters_by", "kv_type", and the speed:
     * "writing", "live_tokens", "live_tok_s", "last_tokens", "last_tok_s", "last_read_tokens", "last_read_tok_s".
     * Does not wait for a reply that is being written.
     */
    static JSONObject stats() {
        return usable ? json(nativeStats()) : new JSONObject();
    }

    /**
     * Continues {@code prompt} exactly as given: no template, nothing added. Negative {@code temp} or zero {@code topP}:
     * the value stored in the model file. Returns {"text", "finish": "stop" | "length" | "cancelled" | "error", "error",
     * "prompt_tokens", "cached_tokens", "completion_tokens", "tok_s", ...}.
     */
    static JSONObject generate(String prompt, float temp, float topP, int maxTokens, TokenCallback cb) {
        Sink sink = cb == null ? null : (kind, utf8) -> cb.onToken(text(utf8));
        return json(nativeGenerate(bytes(prompt), temp, topP, maxTokens, sink));
    }

    /**
     * One turn of a conversation, formatted with the chat template stored in the model file. {@code messages}: a JSON
     * array as in the OpenAI chat API, and all the model is given: no system message is added anywhere.
     * {@code tools}: a JSON array of function definitions, or "" for none. Returns what generate() returns without "text",
     * and with "content", "reasoning" and "tool_calls": [{"id", "name", "arguments"}].
     */
    static JSONObject chat(String messages, String tools, boolean thinking, float temp, float topP, int maxTokens, ChatCallback cb) {
        Sink sink = cb == null ? null : (kind, utf8) -> cb.onDelta(kind == 1, text(utf8));
        return json(nativeChat(bytes(messages), bytes(tools), thinking, temp, topP, maxTokens, sink));
    }

    /** The prompt chat() would send and its length in tokens: {"prompt", "tokens"} or {"error"}. Runs nothing. */
    static JSONObject template(String messages, String tools, boolean thinking) {
        return json(nativeTemplate(bytes(messages), bytes(tools), thinking));
    }

    /** Pre-warms the system + tools prefix and snapshots sequence 0 in RAM so new chats skip re-reading it. */
    static JSONObject warm(String system, String tools, boolean thinking) {
        if (!usable) return Api.json("ok", false);
        return json(nativeWarm(bytes(system), bytes(tools), thinking));
    }

    /** Stops an in-flight warm() without affecting normal cancel()/resume() state. */
    static void cancelWarm() {
        if (usable) nativeCancelWarm();
    }

    /**
     * Ends the load or generation in progress as soon as it can stop, and holds: a load(), generate() or chat()
     * called afterwards gives up at once, until {@link #resume()}. A stop that arrives just before the call it was
     * meant for is therefore not lost.
     */
    static void cancel() {
        if (usable) nativeCancel();
    }

    /** Call once before a piece of work that cancel() should be able to stop: a reply, before its load and first chat(). */
    static void resume() {
        if (usable) nativeResume();
    }

    private static byte[] bytes(String text) {
        return (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
    }

    private static String text(byte[] utf8) {
        return utf8 == null ? "" : new String(utf8, StandardCharsets.UTF_8);
    }

    private static JSONObject json(byte[] utf8) {
        try {
            return new JSONObject(text(utf8));
        } catch (JSONException e) {
            return Api.json("finish", "error", "error", "The on-device model gave an answer that could not be read.");
        }
    }

    private static native void nativeInit(byte[] backendDir);
    private static native byte[] nativeLoad(byte[] path, int nCtx, int nThreads);
    private static native void nativeUnload();
    private static native boolean nativeIsLoaded();
    private static native byte[] nativeStats();
    private static native byte[] nativeGenerate(byte[] prompt, float temp, float topP, int maxTokens, Sink sink);
    private static native byte[] nativeChat(byte[] messages, byte[] tools, boolean thinking, float temp, float topP, int maxTokens, Sink sink);
    private static native byte[] nativeTemplate(byte[] messages, byte[] tools, boolean thinking);
    private static native byte[] nativeWarm(byte[] system, byte[] tools, boolean thinking);
    private static native void nativeCancelWarm();
    private static native void nativeCancel();
    private static native void nativeResume();
}
