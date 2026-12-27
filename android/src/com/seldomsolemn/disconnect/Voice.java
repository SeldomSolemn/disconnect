package com.seldomsolemn.disconnect;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Talking with the model: the microphone, what was said as text, and the answer read aloud. All of it happens on
 * the phone (LocalVoice), in a chat with the desktop model as much as in one with the phone's own model: what goes
 * to the model is the text, the way a typed message goes, and what is read aloud is the text of its answer.
 *
 * Hearing. The microphone is open while its button is held (let go: sent), or after a tap until the speaker has
 * stopped talking. Only sound with a voice in it is given to whisper, which makes up words for silence.
 *
 * Speaking. Only the final answer is read, never thinking and never a line the model wrote before it used a tool:
 * say() is called once the reply has said that its text stays ({"t": "final"}), and from then on with every
 * addition. Speakable cuts the text into sentences as it grows and leaves the code out; each is spoken as soon as
 * it is whole, a few seconds ahead of what is heard, so one sentence follows the other without a gap.
 *
 * The microphone and the voice take turns and are never open at the same time, so the phone does not hear itself:
 * an answer that becomes ready while you talk waits (and is not read at all once what you said has been sent), and
 * with "hands-free" on, the microphone opens again only when the last sound of the answer has left the speaker.
 */
final class Voice {
    interface Listener {
        /** Something that the screen shows has changed. */
        void voiceChanged();

        /** What you said, ready to be sent. False: it could not be sent now (the screen keeps the words). */
        boolean heard(String text);

        /** The microphone was asked for and cannot be used yet: "files" are not on the phone, or the "permission" is not given. */
        void voiceNeeds(String what);
    }

    static final int IDLE = 0, LISTENING = 1, WRITING = 2;

    private static final int RATE = LocalVoice.HEAR_RATE, FRAME = SpeechGate.FRAME;
    private static final int LONGEST = RATE * 90; // one message
    private static final long HOLD_MS = 350; // held at least this long: let go means "sent"
    private static final double AHEAD = 6; // seconds of speech made before they are heard, at most
    private static final long STALL_MS = 60_000; // an answer that is being read and gets no word for this long is over

    final VoiceFiles files;
    private final App app;
    private final AudioManager audio;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService ear = Executors.newSingleThreadExecutor(r -> new Thread(r, "voice-ear"));
    private final ExecutorService mouth = Executors.newSingleThreadExecutor(r -> new Thread(r, "voice-mouth"));
    /** The chat screen while it is in front; null otherwise, and then nothing is heard or said. */
    private Listener listener;

    // ---- hearing: main thread
    private int state = IDLE;
    private Take take;
    private int hearing; // goes up when what is being written down is not wanted any more
    private long pressedAt;
    private boolean pressed, wasSpeaking, endOnRelease;
    private String note;
    private int noteNumber;
    private volatile long spokeUntil; // when you stopped talking, for the measured times

    // ---- speaking: guarded by `lock`
    private final Object lock = new Object();
    private long sayId = -1, mutedId = -1;
    private String answer = "";
    private boolean answerDone;
    private int from;
    private int saying; // goes up with every interruption: a speaker of an earlier number stops
    private boolean talking, paused;
    private boolean previewing; // what is being said is a sample of a voice from the voice sheet, not an answer
    private Player player;
    private volatile String loadedEar = "", loadedMouth = "";
    private AudioFocusRequest focus;
    /** All three files are on the phone: as it was when one last arrived or went (say() is called with every word). */
    private boolean haveFiles;

    /** How long the last ones took, for the voice sheet: {"heard_ms", "heard_audio_ms", "first_sound_ms", "to_first_sound_ms", ...}. */
    private final JSONObject times = new JSONObject();
    private volatile JSONArray voices = new JSONArray();

    Voice(App app) {
        this.app = app;
        audio = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        files = new VoiceFiles(app, app.api);
        haveFiles = files.ready();
        files.filesChanged = () -> {
            haveFiles = files.ready();
            unload(); // a file may have been replaced: the next use loads what is there now
            if (haveFiles) warm();
            changed();
        };
    }

    // ---- what the screen asks ------------------------------------------------------------------------
    /** Whether this build of the app can hear and speak at all (it has the native libraries). */
    boolean possible() {
        return LocalVoice.available(app);
    }

    void attach(Listener l) {
        listener = l;
    }

    /** The screen has gone: nothing is heard or said without it. */
    void detach(Listener l) {
        if (listener != l) return;
        quiet();
        listener = null;
    }

    int state() {
        return state;
    }

    boolean speaking() {
        synchronized (lock) {
            return talking;
        }
    }

    /** The line above the message box; null when there is nothing to say. */
    String line() {
        if (state == LISTENING) {
            Take t = take;
            return t != null && t.auto ? "Listening… stop talking to send" : "Listening… let go to send";
        }
        if (state == WRITING) return "Turning speech into text…";
        synchronized (lock) {
            if (talking) return paused ? "Reading paused until you answer" : "Reading aloud · tap to stop";
        }
        return note;
    }

    /** The voices of the loaded file; empty until it has been loaded once. */
    List<String> voices() {
        List<String> out = new ArrayList<>();
        JSONArray all = voices;
        for (int i = 0; i < all.length(); i++) out.add(all.optString(i));
        return out;
    }

    JSONObject times() {
        synchronized (times) {
            try {
                return new JSONObject(times.toString());
            } catch (org.json.JSONException e) {
                return new JSONObject();
            }
        }
    }

    private void time(String key, Object value) {
        synchronized (times) {
            try {
                times.put(key, value);
            } catch (org.json.JSONException ignored) {
                // a number or a text
            }
        }
    }

    private void changed() {
        Listener l = listener;
        if (l != null) l.voiceChanged();
    }

    private void note(String text) {
        note = text;
        final int mine = ++noteNumber;
        if (text != null) {
            main.postDelayed(() -> {
                if (mine != noteNumber) return;
                note = null;
                changed();
            }, 4000);
        }
        changed();
    }

    // ---- the microphone button -----------------------------------------------------------------------
    /** The button went down. */
    void press() {
        pressed = true;
        endOnRelease = false;
        wasSpeaking = false;
        pressedAt = SystemClock.elapsedRealtime();
        Listener l = listener;
        if (l == null) return;
        if (state == WRITING) { // a second thought: what was said is not sent
            hearing++;
            LocalVoice.cancelEar();
            state = IDLE;
            pressed = false;
            note("Not sent.");
            resume();
            return;
        }
        if (state == LISTENING) { // it was listening by itself: this ends it now
            endOnRelease = true;
            return;
        }
        if (!files.ready()) {
            pressed = false;
            l.voiceNeeds("files");
            return;
        }
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pressed = false;
            l.voiceNeeds("permission");
            return;
        }
        wasSpeaking = speaking();
        if (wasSpeaking) hush();
        listen(false);
    }

    /** The button was let go. */
    void release() {
        if (!pressed) return;
        pressed = false;
        if (state != LISTENING) return;
        if (endOnRelease) {
            finish(true);
        } else if (SystemClock.elapsedRealtime() - pressedAt >= HOLD_MS) {
            finish(true); // held and let go: that was the message
        } else if (wasSpeaking) {
            finish(false); // a tap on a voice that was reading only made it stop
        } else {
            Take t = take;
            if (t != null) t.auto = true; // a tap: it listens until you stop talking
            changed();
        }
    }

    /** The touch was taken away (the screen scrolled, a call came): nothing of it is sent. */
    void abort() {
        if (!pressed) return;
        pressed = false;
        if (state == LISTENING) finish(false);
    }

    /** Everything stops: the microphone closes, nothing is written down, nothing is said. */
    void quiet() {
        pressed = false;
        if (state == LISTENING) finish(false);
        if (state == WRITING) {
            hearing++;
            LocalVoice.cancelEar();
            state = IDLE;
        }
        hush();
        changed();
    }

    // ---- hearing -------------------------------------------------------------------------------------
    private final class Take implements Runnable {
        final AudioRecord record;
        final Thread thread = new Thread(this, "voice-microphone");
        volatile boolean stop, auto;
        volatile String failed;
        final SpeechGate gate = new SpeechGate();
        float[] samples = new float[RATE * 8];
        int n;

        Take(AudioRecord record, boolean auto) {
            this.record = record;
            this.auto = auto;
        }

        @Override
        public void run() {
            short[] frame = new short[FRAME];
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
                record.startRecording();
                while (!stop && n < LONGEST) {
                    int got = record.read(frame, 0, FRAME);
                    if (got <= 0) {
                        if (!stop) failed = "The microphone stopped.";
                        break;
                    }
                    if (n + got > samples.length) samples = Arrays.copyOf(samples, Math.min(LONGEST + FRAME, samples.length * 2));
                    for (int i = 0; i < got; i++) samples[n + i] = frame[i] / 32768f;
                    gate.add(samples, n, got);
                    n += got;
                    if (auto && gate.over()) break; // you have stopped talking, or nobody talks
                }
            } catch (RuntimeException e) {
                failed = "The microphone could not be used (" + e.getClass().getSimpleName() + ").";
            } finally {
                try {
                    record.stop();
                } catch (RuntimeException ignored) {
                    // it never started
                }
                record.release();
            }
            if (!stop) main.post(() -> {
                if (take == Take.this) finish(true); // it ended by itself
            });
        }
    }

    private void listen(boolean auto) {
        AudioRecord record;
        try {
            int least = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            // the source for recognition: as the microphone hears it, without the processing meant for calls
            record = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(least, RATE * 2));
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                record.release();
                record = null;
            }
        } catch (RuntimeException e) {
            record = null;
        }
        if (record == null) {
            pressed = false;
            note("The microphone could not be opened.");
            return;
        }
        focus(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
        take = new Take(record, auto);
        state = LISTENING;
        note = null;
        take.thread.start();
        warm(); // the models load while you talk
        changed();
    }

    /** The microphone closes. {@code send}: what it heard is written down and sent. */
    private void finish(boolean send) {
        Take t = take;
        take = null;
        if (t == null) return;
        t.stop = true;
        unfocus();
        spokeUntil = SystemClock.elapsedRealtime();
        if (!send) {
            state = IDLE;
            resume();
            changed();
            return;
        }
        state = WRITING;
        final int mine = ++hearing;
        changed();
        ear.execute(() -> {
            String text = "", problem = null;
            try {
                t.thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (t.failed != null) {
                problem = t.failed;
            } else if (t.gate.spoke()) {
                problem = loadEar();
                if (problem == null && mine == hearing) {
                    float[] sound = Arrays.copyOfRange(t.samples, t.gate.from(), Math.min(t.n, t.gate.to()));
                    JSONObject out = LocalVoice.transcribe(sound, sound.length);
                    if (Api.str(out, "error") != null) problem = out.optString("error");
                    text = out.optString("text").trim();
                    time("heard_ms", out.optLong("ms"));
                    time("heard_audio_ms", out.optLong("audio_ms"));
                    time("heard_threads", out.optInt("threads"));
                }
            }
            final String heard = text, wrong = problem;
            main.post(() -> {
                if (mine != hearing || state != WRITING) return;
                state = IDLE;
                Listener l = listener;
                boolean sent = false;
                if (wrong != null) note(wrong);
                else if (heard.isEmpty()) note("Nothing was heard.");
                else if (l != null) sent = l.heard(heard);
                if (!sent) resume(); // nothing follows from what was heard: an answer that waited meanwhile is read
                changed();
            });
        });
    }

    /** Starts listening by itself, the way a tap does: for the turn after an answer that was read aloud. */
    private void listenAgain() {
        if (listener == null || state != IDLE || pressed || speaking() || !files.ready()) return;
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;
        listen(true);
    }

    // ---- the models ----------------------------------------------------------------------------------
    private String loadEar() {
        File file = files.file("stt");
        if (file == null) return "The file for hearing is not on the phone.";
        if (file.getPath().equals(loadedEar)) return null;
        String problem = LocalVoice.loadEar(file.getPath());
        if (!problem.isEmpty()) return problem;
        loadedEar = file.getPath();
        return null;
    }

    private String loadMouth() {
        File model = files.file("tts"), with = files.file("tts_voices");
        if (model == null || with == null) return "The files for speaking are not on the phone.";
        String key = model.getPath() + "\n" + with.getPath();
        if (key.equals(loadedMouth)) return null;
        String problem = LocalVoice.loadMouth(model.getPath(), with.getPath());
        if (!problem.isEmpty()) return problem;
        loadedMouth = key;
        JSONArray names = LocalVoice.info().optJSONArray("voices");
        voices = names == null ? new JSONArray() : names;
        main.post(this::changed);
        return null;
    }

    /** Loads both models, if they are not loaded: they are then ready when the first word has to be heard or said. */
    void warm() {
        if (!possible() || !files.ready()) return;
        ear.execute(this::loadEar);
        mouth.execute(this::loadMouth);
    }

    /** Lets both models go; the next use loads them again. */
    void unload() {
        if (!possible()) return;
        ear.execute(() -> {
            if (!loadedEar.isEmpty()) LocalVoice.unloadEar();
            loadedEar = "";
        });
        mouth.execute(() -> {
            if (!loadedMouth.isEmpty()) LocalVoice.unloadMouth();
            loadedMouth = "";
            voices = new JSONArray();
        });
    }

    /** Android is short of memory: the models go when nothing is being heard or said. */
    void trim() {
        if (state == IDLE && !speaking()) unload();
    }

    // ---- speaking ------------------------------------------------------------------------------------
    /**
     * The answer of the reply {@code id} as it stands now, for reading aloud. Call it only with text that stays:
     * after the reply's "final", then with every addition, and with {@code done} when the reply has ended.
     */
    void say(long id, String text, boolean done) {
        if (listener == null || !haveFiles || !possible()) return;
        boolean start = false;
        final int mine;
        synchronized (lock) {
            if (id == mutedId) return; // you stopped it: the rest of this reply is not read
            if (id != sayId) {
                if (talking) stopSpeaker();
                sayId = id;
                from = 0;
            } else if (answerDone && done && !talking && from >= text.length()) {
                return; // read to its end already
            }
            answer = text;
            answerDone = done;
            if (from > text.length()) from = text.length();
            // while the microphone is open, or what it heard is being written down, the answer waits: the voice
            // would talk into the microphone, and what you are saying may be about to take this reply's place
            if (!talking && state == IDLE && Speakable.next(answer, from, answerDone) != null) {
                talking = true;
                start = true;
            }
            mine = saying;
            lock.notifyAll();
        }
        if (start) begin(mine);
    }

    private void begin(int mine) {
        focus(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
        mouth.execute(() -> speak(mine));
        changed();
    }

    /** The microphone has closed and nothing was sent: an answer that became ready meanwhile is read now. */
    private void resume() {
        if (listener == null || state != IDLE) return;
        boolean start = false;
        final int mine;
        synchronized (lock) {
            if (sayId != -1 && sayId != mutedId && !talking && Speakable.next(answer, from, answerDone) != null) {
                talking = true;
                start = true;
            }
            mine = saying;
        }
        if (start) begin(mine);
    }

    /**
     * The reply {@code id} has ended where nobody followed it. If it is the one being read: with {@code text}, that
     * is all of its answer and is read to the end; without, reading stops. Any other reply: nothing.
     */
    void close(long id, String text) {
        boolean stopped = false;
        synchronized (lock) {
            if (id != sayId || id == mutedId) return;
            if (text != null) {
                answer = text;
                answerDone = true;
                if (from > text.length()) from = text.length();
                lock.notifyAll();
            } else {
                stopped = talking;
                mutedId = sayId;
                if (talking) stopSpeaker();
            }
        }
        if (stopped) {
            unfocus();
            changed();
        }
    }

    /** Stops reading aloud; what is left of this reply is not read either. */
    void hush() {
        boolean was;
        synchronized (lock) {
            was = talking;
            mutedId = sayId;
            if (talking) stopSpeaker();
        }
        if (was) {
            unfocus();
            changed();
        }
    }

    /** The reply that is being read has come to nothing (it was deleted, another chat is open). */
    void forget() {
        hush();
        synchronized (lock) {
            sayId = mutedId = -1;
            answer = "";
            from = 0;
            paused = false;
            lock.notifyAll();
        }
    }

    /** While the model asks to use a tool, reading waits: the question is on the screen. */
    void hold(boolean on) {
        synchronized (lock) {
            if (paused == on) return;
            paused = on;
            Player p = player;
            if (p != null && on) p.pause();
            lock.notifyAll();
        }
        changed();
    }

    // ---- a sample of a voice -------------------------------------------------------------------------
    /** What a sample of the voice {@code name} says. */
    static String previewText(String name) {
        return "Hi, this is " + ("default".equals(name) ? "the default voice" : name) + ". Ready when you are.";
    }

    /**
     * Says a short sample in the voice {@code name}, on the phone: when that voice is picked in the voice sheet.
     * A sample or an answer that is being said stops first. The sample ends without listening again, also with
     * hands-free on. Nothing is said, and nothing is shown, when the voice cannot speak now: its files are not on
     * the phone, the microphone is open, or what it heard is being written down. Main thread.
     */
    void preview(String name) {
        if (listener == null || name == null || !haveFiles || !possible() || state != IDLE) return;
        final int mine;
        synchronized (lock) {
            if (talking) stopSpeaker();
            talking = true;
            previewing = true;
            previewName = name;
            paused = false;
            mine = saying;
        }
        focus(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
        mouth.execute(() -> previewSpeak(mine, name));
        changed();
    }

    private String previewName; // the voice of the sample being said; guarded by `lock`

    /** The voice whose sample is being said now, from the voices page or the voice sheet; null when none is. */
    String previewingVoice() {
        synchronized (lock) {
            return previewing && talking ? previewName : null;
        }
    }

    /** A sample of a voice stops; an answer that is being read goes on. Main thread. */
    void stopPreview() {
        boolean was = false;
        synchronized (lock) {
            if (previewing && talking) {
                stopSpeaker();
                was = true;
            }
            previewing = false;
        }
        if (was) {
            unfocus();
            changed();
        }
    }

    /** The sample of the voice {@code name}, in number {@code mine}. On the mouth's thread. */
    private void previewSpeak(int mine, String name) {
        Player out = null;
        try {
            String problem = loadMouth();
            synchronized (lock) {
                if (saying != mine) return;
            }
            if (problem != null) return; // the files are not there or did not load: nothing is said
            out = new Player(mine, Math.max(8000, LocalVoice.info().optInt("sample_rate", 24000)));
            synchronized (lock) {
                if (saying != mine) return;
                player = out;
            }
            out.thread.start();
            JSONObject result = LocalVoice.speak(previewText(name), name, out::add);
            if ("done".equals(result.optString("finish"))) out.end();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            // the phone gave no way to play sound: a sample that cannot be heard is left out, not reported
        } finally {
            if (out != null) out.close();
            boolean mineStill;
            synchronized (lock) {
                if (player == out) player = null;
                mineStill = saying == mine;
                if (mineStill) {
                    talking = false;
                    previewing = false;
                }
            }
            if (mineStill) main.post(() -> previewed(mine));
        }
    }

    /** On the main thread: the sample number {@code mine} has ended by itself. The microphone stays closed. */
    private void previewed(int mine) {
        synchronized (lock) {
            if (saying != mine || talking) return;
        }
        unfocus();
        changed();
    }

    /** With `lock` held: the speaker at work stops at once, and a later one may start. */
    private void stopSpeaker() {
        saying++;
        previewing = false;
        talking = false;
        Player p = player;
        if (p != null) p.silence();
        LocalVoice.cancelMouth();
        lock.notifyAll();
    }

    /** The speaker: one sentence after the other for as long as number {@code mine} stands. On the mouth's thread. */
    private void speak(int mine) {
        Player out = null;
        boolean whole = false, stalled = false;
        String problem = loadMouth();
        try {
            while (problem == null) {
                String words;
                synchronized (lock) {
                    int had = answer.length();
                    long since = SystemClock.elapsedRealtime();
                    while (true) {
                        if (saying != mine) return;
                        Speakable.Piece piece = Speakable.next(answer, from, answerDone);
                        if (piece != null) {
                            from = piece.next;
                            words = piece.say;
                            break;
                        }
                        if (answerDone) {
                            words = null;
                            break;
                        }
                        // More is to come. An answer that stays only grows, word after word: when none has come
                        // for this long, the reply has ended somewhere out of sight, and the speaker lets go. (Should
                        // the answer go on after all, say() starts another.)
                        long now = SystemClock.elapsedRealtime();
                        if (answer.length() != had) {
                            had = answer.length();
                            since = now;
                        }
                        if (now - since >= STALL_MS) {
                            stalled = true;
                            words = null;
                            break;
                        }
                        lock.wait(STALL_MS - (now - since));
                    }
                }
                if (words == null) {
                    whole = !stalled;
                    break;
                }
                if (words.isEmpty()) continue;
                if (out == null) {
                    out = new Player(mine, Math.max(8000, LocalVoice.info().optInt("sample_rate", 24000)));
                    synchronized (lock) {
                        if (saying != mine) return;
                        player = out;
                    }
                    out.thread.start();
                }
                final Player to = out;
                JSONObject result = LocalVoice.speak(words, app.prefs.voiceName(), to::add);
                String finish = result.optString("finish");
                if ("error".equals(finish)) problem = result.optString("error", "The voice stopped with an error.");
                else if (!"done".equals(finish)) return;
                time("first_sound_ms", result.optLong("first_ms"));
                time("speak_ms", result.optLong("ms"));
                time("speak_audio_ms", result.optLong("audio_ms"));
                time("speak_threads", result.optInt("threads"));
                time("voice", result.optString("voice"));
            }
            if (out != null) out.end(); // returns when the last sound has been heard, or when it was stopped
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            // the phone gave no way to play sound (no output at this rate, the audio service gone): said, not thrown
            problem = "The answer could not be read aloud (" + e.getClass().getSimpleName() + ").";
        } finally {
            if (out != null) out.close();
            final boolean ended = whole && problem == null;
            final String wrong = problem;
            boolean mineStill;
            synchronized (lock) {
                if (player == out) player = null;
                mineStill = saying == mine;
                if (mineStill) {
                    talking = false;
                    if (wrong != null) mutedId = sayId; // not tried again with every word that comes
                }
            }
            if (mineStill) main.post(() -> spoken(mine, ended, wrong));
        }
    }

    /** On the main thread: the speaker number {@code mine} has ended by itself. */
    private void spoken(int mine, boolean whole, String problem) {
        synchronized (lock) {
            if (saying != mine || talking) return; // stopped meanwhile, or more of the answer came and is being read
        }
        unfocus();
        if (problem != null) note(problem);
        changed();
        if (whole && app.prefs.handsFree()) {
            // the turn is yours again; a moment later, so that the room has gone quiet
            main.postDelayed(() -> {
                synchronized (lock) {
                    if (saying != mine || talking) return;
                }
                listenAgain();
            }, 250);
        }
    }

    /** Plays what the speaker makes. The speaker runs ahead of it, so the sentences join without a gap. */
    private final class Player implements Runnable {
        final int mine, rate;
        final Thread thread = new Thread(this, "voice-player");
        final ArrayDeque<float[]> waiting = new ArrayDeque<>();
        private final AudioTrack track;
        private long queued, written; // samples waiting, and samples given to the phone
        private boolean ending, over, begun;

        Player(int mine, int rate) {
            this.mine = mine;
            this.rate = rate;
            int least = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT);
            AudioTrack.Builder builder = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STREAM);
            // Android starts a stream once its buffer has filled for the first time. From Android 12 on that can be
            // set apart from the buffer's size; before, a small buffer is what makes the first sound come soon.
            boolean threshold = Build.VERSION.SDK_INT >= 31;
            builder.setBufferSizeInBytes(Math.max(least, 4 * (threshold ? rate / 2 : rate / 10)));
            track = builder.build();
            if (threshold) {
                try {
                    // AudioTrack.setStartThresholdInFrames, by name: the app is built against the oldest Android it runs on
                    AudioTrack.class.getMethod("setStartThresholdInFrames", int.class).invoke(track, Math.max(1, rate / 50));
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // it starts when the buffer is full, a little later
                }
            }
        }

        /** A piece of speech from the speaker. Waits while enough is ready ahead. False: stop speaking. */
        boolean add(float[] samples) {
            synchronized (lock) {
                try {
                    while (!over && saying == mine && queued > AHEAD * rate) lock.wait(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                if (over || saying != mine) return false; // stopped, or the phone took the sound away
                waiting.add(samples);
                queued += samples.length;
                lock.notifyAll();
            }
            return true;
        }

        /** With `lock` held. */
        void pause() {
            try {
                if (track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) track.pause();
            } catch (RuntimeException ignored) {
                // released meanwhile
            }
        }

        /** With `lock` held: not another sound. */
        void silence() {
            try {
                track.pause();
                track.flush();
            } catch (RuntimeException ignored) {
                // released meanwhile
            }
        }

        @Override
        public void run() {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
                while (true) {
                    float[] next;
                    synchronized (lock) {
                        while (true) {
                            if (saying != mine) return;
                            if (paused) {
                                lock.wait();
                                continue;
                            }
                            next = waiting.poll();
                            if (next != null || ending) break;
                            lock.wait();
                        }
                        if (next != null && track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) track.play();
                    }
                    if (next == null) break;
                    if (!begun) {
                        begun = true;
                        if (spokeUntil > 0) time("to_first_sound_ms", SystemClock.elapsedRealtime() - spokeUntil);
                        spokeUntil = 0;
                    }
                    int at = 0;
                    while (at < next.length) {
                        synchronized (lock) {
                            while (paused && saying == mine) lock.wait();
                            if (saying != mine) return;
                            if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) track.play();
                        }
                        // in short runs, so that a pause or a stop is not held up by a long write
                        int wrote = track.write(next, at, Math.min(next.length - at, rate / 10), AudioTrack.WRITE_BLOCKING);
                        if (wrote < 0) return;
                        at += wrote;
                        written += wrote;
                        synchronized (lock) {
                            queued -= wrote;
                            lock.notifyAll();
                        }
                    }
                }
                // Everything is with the phone: wait until it has been heard. (Not by stopping the stream first:
                // a stopped stream says that it is at its beginning.)
                long left = Math.max(0, written - (track.getPlaybackHeadPosition() & 0xffffffffL)) * 1000 / rate;
                long deadline = SystemClock.elapsedRealtime() + left + 400;
                boolean heard = false;
                while (!heard && SystemClock.elapsedRealtime() < deadline) {
                    synchronized (lock) {
                        if (saying != mine) return;
                        if (paused) {
                            long before = SystemClock.elapsedRealtime();
                            lock.wait(200);
                            deadline += SystemClock.elapsedRealtime() - before;
                            continue;
                        }
                        if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) track.play();
                    }
                    heard = (track.getPlaybackHeadPosition() & 0xffffffffL) >= written;
                    if (!heard) Thread.sleep(20);
                }
                long rest = heard ? 0 : Math.max(0, written - (track.getPlaybackHeadPosition() & 0xffffffffL)) * 1000 / rate;
                synchronized (lock) {
                    if (saying != mine) return;
                    track.stop(); // what is still in the buffer plays out, also a sound so short that the stream never started
                }
                Thread.sleep(120 + Math.min(rest, 2000)); // the way from the buffer to the speaker
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                // the phone took the sound away (a call, another output): reading ends here
            } finally {
                synchronized (lock) {
                    over = true;
                    lock.notifyAll();
                }
            }
        }

        /** Nothing more comes. Returns when all of it has been heard, or when the speaker was stopped. */
        void end() throws InterruptedException {
            synchronized (lock) {
                ending = true;
                lock.notifyAll();
                while (!over && saying == mine) lock.wait(200);
            }
        }

        void close() {
            synchronized (lock) {
                ending = true;
                lock.notifyAll();
            }
            try {
                thread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            synchronized (lock) {
                try {
                    track.release();
                } catch (RuntimeException ignored) {
                    // gone already
                }
            }
        }
    }

    // ---- the phone's other sounds --------------------------------------------------------------------
    /** Music gets quieter while the answer is read and stops while the microphone is open. A call ends both. */
    private void focus(int gain) {
        unfocus();
        try {
            focus = new AudioFocusRequest.Builder(gain)
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setOnAudioFocusChangeListener(change -> {
                        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) quiet();
                    }, main)
                    .build();
            audio.requestAudioFocus(focus);
        } catch (RuntimeException e) {
            focus = null;
        }
    }

    private void unfocus() {
        AudioFocusRequest had = focus;
        focus = null;
        if (had == null) return;
        try {
            audio.abandonAudioFocusRequest(had);
        } catch (RuntimeException ignored) {
            // nothing was held
        }
    }
}
