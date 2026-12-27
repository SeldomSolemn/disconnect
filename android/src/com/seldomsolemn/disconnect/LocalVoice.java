package com.seldomsolemn.disconnect;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

/**
 * Hearing and speaking on the phone itself: whisper.cpp and the Phonon voice, in libdisconnect_llama.so beside
 * the on-device model (android/native/voice.cpp). Nothing here touches a network or a file other than the two
 * models it is given. Hearing and speaking each have their own model and may run at the same time; transcribe()
 * and speak() block the thread that calls them, so they are called from a worker (Voice has them). The cancel
 * methods answer at once from any thread.
 */
final class LocalVoice {
    /** What the ear takes: mono, this many samples a second, each between -1 and 1. */
    static final int HEAR_RATE = 16000;

    interface Sink {
        /**
         * A piece of speech as soon as it is made: mono samples between -1 and 1 at the rate info() gives. Called
         * on the thread that called speak(). Return false to stop speaking.
         */
        boolean audio(float[] samples);
    }

    private LocalVoice() {}

    /** Whether this build of the app has the native libraries (the same ones as the on-device model). */
    static boolean available(Context c) {
        return LocalLlama.available(c);
    }

    /** Loads the whisper model. Returns "" when it worked, otherwise why it did not. */
    static String loadEar(String path) {
        return text(nativeSttLoad(bytes(path)));
    }

    static void unloadEar() {
        nativeSttUnload();
    }

    static boolean earLoaded() {
        return nativeSttLoaded();
    }

    /**
     * What was said in {@code n} samples at HEAR_RATE: {"text", "ms", "audio_ms", "no_speech", "threads", "cores"},
     * {"cancelled": true}, or {"error"}. Silence is not reliably heard as silence (the model makes up a word for
     * it), so the caller only passes sound that has speech in it.
     */
    static JSONObject transcribe(float[] samples, int n) {
        return json(nativeSttTranscribe(samples, n));
    }

    static void cancelEar() {
        nativeSttCancel();
    }

    /** Loads the voice: the model and the file with its voices. Returns "" when it worked, otherwise why it did not. */
    static String loadMouth(String modelPath, String voicesPath) {
        return text(nativeTtsLoad(bytes(modelPath), bytes(voicesPath)));
    }

    static void unloadMouth() {
        nativeTtsUnload();
    }

    static boolean mouthLoaded() {
        return nativeTtsLoaded();
    }

    /** {"loaded", "sample_rate", "voices": [names]}. */
    static JSONObject info() {
        return json(nativeTtsInfo());
    }

    /**
     * Says {@code text} in the voice called {@code voice} (one that is not there: the first one), handing the sound
     * to {@code sink} as it is made. Returns {"finish": "done" | "cancelled" | "error", "error", "audio_ms", "ms",
     * "first_ms", "voice", "threads", "cores"}.
     */
    static JSONObject speak(String text, String voice, Sink sink) {
        return json(nativeTtsSpeak(bytes(text), bytes(voice), sink));
    }

    static void cancelMouth() {
        nativeTtsCancel();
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
            return Api.json("finish", "error", "error", "The voice on this phone gave an answer that could not be read.");
        }
    }

    private static native byte[] nativeSttLoad(byte[] path);

    private static native void nativeSttUnload();

    private static native boolean nativeSttLoaded();

    private static native byte[] nativeSttTranscribe(float[] samples, int n);

    private static native void nativeSttCancel();

    private static native byte[] nativeTtsLoad(byte[] model, byte[] voices);

    private static native void nativeTtsUnload();

    private static native boolean nativeTtsLoaded();

    private static native byte[] nativeTtsInfo();

    private static native byte[] nativeTtsSpeak(byte[] text, byte[] voice, Sink sink);

    private static native void nativeTtsCancel();
}
