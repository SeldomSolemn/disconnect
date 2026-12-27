package com.seldomsolemn.disconnect;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.security.NetworkSecurityPolicy;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One call with the model on the desktop: a WebSocket to the voice server, the microphone going up all the time,
 * the spoken reply coming down as it is made (duplex/ in this repository; the messages are in APP-NOTES.md).
 *
 * The server does the hearing, decides whose turn it is, and has the instructions for the model: the visible preset
 * file it was started with. The app sends none of its own; its first message is {"type": "start"}, with the voice
 * chosen in the app ("voice") when there is one, so the call speaks in that voice. How hard the model thinks is the
 * server's setting too.
 *
 * A call is not a chat. The model remembers it for as long as the connection lasts, and nobody writes it down, so a
 * lost connection ends the call: another one could not go on where this one stopped.
 *
 * Everything here is on the main thread but the three threads of the connection and of the sound.
 */
final class VoiceCall {
    /** What can be done about a call that has ended by itself. */
    static final int AGAIN = 0, SIGN_IN = 1;

    /** The port of the voice server when the app is tried over a cable (adb reverse), without the proxy in front. */
    static final int LOCAL_PORT = 8652;
    /** Opening the connection. Waiting for "ready" after it: the server may be starting the voice model (about
     *  40 s from cold) or waking it from sleep (about a minute), and says "ready" only once it is awake. */
    private static final int CONNECT_MS = 12_000, READY_MS = 120_000;
    private static final int UNSENT_MOST = 100; // 2 s of sound: more than that is too old to be worth sending
    /** Longest the call says "Warming up…" for the microphone after the server is ready, if it never says it captures. */
    private static final int MIC_MS = CallAudio.LIVE_MS + 1000;

    private final Api api;
    private final Prefs prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CallAudio audio;
    final Turns turns;
    /** The screen; null while it is being made again. */
    Runnable changed;

    private volatile WebSocket socket;
    private volatile boolean over;
    private volatile Thread sender; // waits for the microphone's sound; woken when the call ends
    private final ArrayBlockingQueue<Heard> unsent = new ArrayBlockingQueue<>(UNSENT_MOST);
    /** 20 ms from the microphone, numbered in the order it was captured. */
    private static final class Heard {
        final byte[] pcm;
        final int n;

        Heard(byte[] pcm, int n) {
            this.pcm = pcm;
            this.n = n;
        }
    }
    private boolean muted, held;
    /** The microphone captures ({@link CallAudio.Listener#live}), and that frame has been sent to the server. */
    private volatile boolean micLive, sentLive;
    /** Frames captured so far (the microphone's thread), and the number of the one that showed it captures. */
    private final AtomicInteger captured = new AtomicInteger();
    private volatile int liveAt = Integer.MAX_VALUE;
    private String problem, advice;
    private int remedy;
    /** Name of the preset file the server uses, "" for none; null until the server has said it. */
    private String preset;
    /** The server writes down what you say. Its "ear" does not: there the model hears the sound itself. */
    private boolean writes;

    // the sentence whose sound is arriving
    private long partTurn;
    private String partText;

    VoiceCall(App app) {
        api = app.api;
        prefs = app.prefs;
        audio = new CallAudio(app, new CallAudio.Listener() {
            @Override
            public void heard(byte[] pcm) {
                Heard h = new Heard(pcm, captured.incrementAndGet());
                while (!unsent.offer(h)) unsent.poll();
            }

            @Override
            public void live() {
                liveAt = captured.get(); // the frame just given to heard()
                micLive = true;
                listening();
            }

            @Override
            public void audible(long turn, String text) {
                turns.audible(turn, text);
                changed();
            }

            @Override
            public void drained() {
                turns.drained();
                changed();
            }

            @Override
            public void held(boolean on) {
                held = on;
                changed();
            }

            @Override
            public void lost(String why) {
                fail("Call ended", why, AGAIN);
            }
        });
        turns = new Turns(new Turns.Sound() {
            @Override
            public void pause() {
                audio.pause();
            }

            @Override
            public void resume() {
                audio.resume();
            }

            @Override
            public void drop() {
                audio.drop();
            }
        });
    }

    // ---- what the screen asks ------------------------------------------------------------------------
    void start() {
        new Thread(this::connect, "call-connection").start();
        main.postDelayed(() -> {
            if (before()) fail("Couldn't start the call", "The voice server didn't answer in time. Check that it's running.", AGAIN);
        }, CONNECT_MS + READY_MS);
        main.postDelayed(ticker, 500);
    }

    boolean over() {
        return over;
    }

    /** What ended the call, when it was not you; null otherwise. */
    String problem() {
        return problem;
    }

    String advice() {
        return advice;
    }

    int remedy() {
        return remedy;
    }

    String preset() {
        return preset;
    }

    boolean writes() {
        return writes;
    }

    boolean muted() {
        return muted;
    }

    /** Another app has the sound for the moment. */
    boolean held() {
        return held;
    }

    void mute(boolean on) {
        muted = on;
        audio.mute(on);
        changed();
    }

    /** The bands of your voice ({@link Spectrum}) at this moment, and of the model's; null for silence. */
    float[] mine() {
        return over ? null : audio.heard();
    }

    float[] its() {
        return over ? null : audio.said();
    }

    /** Hangs up. */
    void end() {
        if (over) return;
        over = true;
        main.removeCallbacksAndMessages(null);
        audio.close();
        WebSocket ws = socket;
        unsent.clear();
        Thread sending = sender;
        if (sending != null) sending.interrupt(); // else it waits for sound that the stopped microphone no longer gives
        if (ws != null) new Thread(ws::close, "call-goodbye").start();
    }

    /** Ends the call for a reason that is not yours, which the screen then shows. */
    void fail(String what, String todo, int how) {
        if (over) return;
        end();
        problem = what;
        advice = todo;
        remedy = how;
        changed();
    }

    private void changed() {
        if (changed != null) changed.run();
    }

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            turns.tick(SystemClock.elapsedRealtime());
            changed();
            if (!over) main.postDelayed(this, 500);
        }
    };

    // ---- the connection ------------------------------------------------------------------------------
    /** Where the voice server is: beside the gateway behind the same proxy, or on its own port when tried over a cable. */
    static URI address(String server) throws IOException {
        URI base;
        try {
            base = URI.create(server);
        } catch (IllegalArgumentException e) {
            throw new IOException("not an address", e);
        }
        String host = base.getHost();
        if (host == null) throw new IOException("not an address");
        boolean local = "127.0.0.1".equals(host) || "localhost".equals(host);
        if (!local && !"https".equals(base.getScheme())) throw new IOException("CLEARTEXT");
        if (local && "http".equals(base.getScheme())) return URI.create("ws://" + host + ":" + LOCAL_PORT + "/duplex");
        String path = base.getRawPath() == null ? "" : base.getRawPath().replaceAll("/+$", "");
        return URI.create("wss://" + host + (base.getPort() > 0 ? ":" + base.getPort() : "") + path + "/duplex");
    }

    /** On a thread of its own, for as long as the call lasts. */
    private void connect() {
        WebSocket ws = null;
        IOException why;
        try {
            URI url = address(prefs.server());
            if ("ws".equals(url.getScheme()) && !NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(url.getHost())) throw new IOException("CLEARTEXT");
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("User-Agent", "qwen-chat-android/" + Version.NAME);
            String cookie = prefs.cookie();
            if (cookie != null) headers.put("Cookie", cookie); // the same session as every other call to the server
            ws = WebSocket.open(url, api.factory(), headers, CONNECT_MS);
            socket = ws;
            if (over) {
                ws.close();
                return;
            }
            String voice = prefs.voiceName();
            voice = voice == null ? "" : voice.trim();
            ws.send((voice.isEmpty() ? Api.json("type", "start") : Api.json("type", "start", "voice", voice)).toString());
            ws.read(new WebSocket.Listener() {
                @Override
                public void text(String message) {
                    JSONObject event;
                    try {
                        event = new JSONObject(message);
                    } catch (JSONException e) {
                        return;
                    }
                    main.post(() -> on(event));
                }

                @Override
                public void binary(byte[] data) {
                    main.post(() -> sound(data));
                }
            });
            return;
        } catch (IOException e) {
            why = e;
        }
        if (ws != null) ws.abort();
        IOException reason = why;
        main.post(() -> lost(reason));
    }

    /** Sends what the microphone hears, on a thread of its own: a slow network holds up neither it nor the screen. */
    private void send() {
        WebSocket ws = socket;
        try {
            while (!over) {
                Heard h = unsent.take();
                if (over) break;
                ws.send(h.pcm);
                if (!sentLive && micLive && h.n >= liveAt) { // that frame, or a later one if it was dropped as too old
                    sentLive = true;
                    listening();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            ws.abort(); // the reading thread finds out why, and says so
        }
    }

    private void lost(IOException e) {
        if (over) return;
        boolean started = !before();
        String failed = started ? "Call ended" : "Couldn't start the call";
        if (e instanceof WebSocket.Refused) {
            int status = ((WebSocket.Refused) e).status;
            if (status == 401 || status == 403) fail("You're signed out", "Sign in again to use voice mode.", SIGN_IN);
            else if (status == 502 || status == 503 || status == 504) fail(failed, "The voice server isn't running. Start it on your desktop, then try again.", AGAIN);
            else fail(failed, "Your server doesn't offer voice mode yet. It needs the voice server at /duplex.", AGAIN);
        } else if (started) {
            fail(failed, e instanceof WebSocket.Closed ? "The voice server hung up." : "The connection was lost.", AGAIN);
        } else if (socket != null && (e instanceof WebSocket.Closed || e instanceof java.io.EOFException)) {
            fail(failed, "The voice server hung up before the call began. Its log says why.", AGAIN);
        } else if (e instanceof java.io.EOFException // adb reverse takes the call, and hangs up when nobody is there
                || e instanceof ConnectException && String.valueOf(e.getMessage()).contains("ECONNREFUSED")) {
            fail(failed, "The voice server isn't running. Start it on your desktop, then try again.", AGAIN);
        } else {
            fail(failed, Api.unreachable(e).getMessage(), AGAIN);
        }
    }

    // ---- what the server says ------------------------------------------------------------------------
    private void on(JSONObject e) {
        if (over) return;
        long now = SystemClock.elapsedRealtime();
        switch (e.optString("type")) {
            case "ready":
                ready(e);
                break;
            case "status":
                // the server is starting, swapping to or waking the voice model: it is not ready to hear you yet
                if ("warming".equals(e.optString("phase"))) turns.warming();
                break;
            case "speech_started":
                turns.speechStarted(e.optBoolean("during_reply"), now);
                break;
            case "speech_resumed":
                turns.speechResumed(now);
                break;
            case "speech_stopped":
                turns.speechStopped(now);
                break;
            case "transcript":
                turns.transcript(e.optString("text").trim(), e.optBoolean("final"), e.has("audio_stream"), now);
                // the model hears the sound itself, and this time it was not given any: the server says it no other way
                if (!writes() && e.optBoolean("final") && !e.has("audio_stream") && e.optString("text").trim().isEmpty()) {
                    turns.unheard("The model didn't hear that. Check that it's running on your desktop, then say it again.");
                }
                break;
            case "backchannel":
                turns.backchannel();
                break;
            case "interrupted":
                turns.interrupted(now);
                break;
            case "audio_clear":
                partText = null;
                turns.audioClear(e.optString("why"));
                break;
            case "reply_delta":
                turns.written(e.optLong("turn"), e.optString("text"));
                return;
            case "audio_begin":
                partTurn = e.optLong("turn");
                partText = e.optString("text");
                if ("speech".equals(e.optString("kind"))) turns.audioBegin(partTurn);
                break;
            case "audio_end":
                turns.audioEnd();
                break;
            case "reply_done":
                turns.replyDone(e.optLong("turn"), e.optString("text").trim());
                break;
            case "error":
                String said = e.optString("message");
                // before the call has begun the server says why it cannot, and hangs up
                if (before()) fail("Couldn't start the call", "The voice server said: " + said, AGAIN);
                else turns.failed("The model couldn't answer. Try saying that again. (" + said + ")");
                break;
            default:
                return; // "speculate", "config": nothing that the screen shows
        }
        changed();
    }

    private void ready(JSONObject e) {
        if (e.optInt("input_rate", CallAudio.IN_RATE) != CallAudio.IN_RATE || !"pcm_s16le".equals(e.optString("format", "pcm_s16le"))) {
            fail("Couldn't start the call", "The voice server uses a sound format this app doesn't know.", AGAIN);
            return;
        }
        String wrong = audio.open(e.optInt("output_rate", 24000));
        if (wrong != null) {
            fail("Couldn't start the call", wrong, AGAIN);
            return;
        }
        String name = Api.str(e, "preset");
        preset = name == null ? "" : name;
        writes = !"ear".equals(e.optString("input"));
        // The server is ready, but the microphone is not yet: Android is still switching the sound to the call, and
        // what is said now is not captured. So "Warming up…" until the microphone captures and a frame of it has
        // been sent (listening()).
        turns.warming();
        Thread sending = new Thread(this::send, "call-sending");
        sender = sending;
        sending.start();
        main.postDelayed(() -> {
            if (!over && before()) {
                liveAt = 0;
                micLive = sentLive = true; // the microphone never said it captures: it is not waited for any longer
                listening();
            }
        }, MIC_MS);
    }

    /** Before "Listening": connecting, or warming up. On the main thread. */
    private boolean before() {
        int state = turns.state();
        return state == Turns.CONNECTING || state == Turns.WARMING;
    }

    /**
     * The microphone captures, and the sending thread has sent the frame that showed it (or all that came before it).
     * From the microphone's thread, the sending thread, or the main thread.
     */
    private void listening() {
        if (!micLive && !sentLive) return;
        main.post(() -> {
            if (over || !before() || !(micLive && sentLive)) return;
            turns.ready();
            changed();
        });
    }

    private void sound(byte[] pcm) {
        if (over || pcm.length < 2) return;
        audio.play(pcm, partTurn, partText);
        partText = null; // goes with the first piece of the sentence only
    }
}
