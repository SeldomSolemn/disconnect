package com.seldomsolemn.disconnect;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import java.util.ArrayDeque;
import java.util.List;

/**
 * The microphone and the loudspeaker of a call, open at the same time. Both use Android's path for phone calls, so
 * that its echo canceller takes the reply out of what the microphone hears: without that the model would hear
 * itself, and interrupt itself. Used from the main thread; what it reports comes back there.
 */
final class CallAudio {
    interface Listener {
        /** 20 ms of sound from the microphone; silence while it is muted. On the microphone's thread. */
        void heard(byte[] pcm);

        /**
         * The microphone is really capturing: {@link #heard} has had a frame with sound in it (any real microphone
         * has some, even in a quiet room; while Android is still switching the sound to a call, to the loudspeaker
         * or to a Bluetooth headset, it gives frames of nothing but zeros), or the microphone is muted or held, or
         * {@link #LIVE_MS} have passed since it started so that it is never waited for longer than that. Once per
         * call, after that frame. On the microphone's thread.
         */
        void live();

        /** A sentence that was given to {@link #play} has begun to be heard. */
        void audible(long turn, String text);

        /** All that was given to {@link #play} has been heard. */
        void drained();

        /** Another app took the sound ({@code on}) or gave it back. */
        void held(boolean on);

        /** The microphone or the loudspeaker is gone for good. */
        void lost(String why);
    }

    static final int IN_RATE = 16000;
    /** The longest the microphone is given to show that it captures, from its start. */
    static final int LIVE_MS = 1500;
    private static final int FRAME_MS = 20, IN_FRAME = IN_RATE / 1000 * FRAME_MS * 2;

    private final AudioManager audio;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private AudioFocusRequest focus;
    /** A headset that comes or goes during the call takes the sound with it. */
    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            if (!closed) route();
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            if (!closed) route();
        }
    };
    private Mic mic;
    private Speaker speaker;
    private volatile boolean muted, held, closed;
    private volatile float[] heard; // the bands of your voice at this moment

    CallAudio(Context c, Listener listener) {
        audio = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        this.listener = listener;
    }

    /** Opens both. Returns null, or why it did not work. */
    String open(int outRate) {
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(speech())
                .setOnAudioFocusChangeListener(change -> {
                    if (closed) return;
                    if (change == AudioManager.AUDIOFOCUS_GAIN) hold(false);
                    else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) hold(true);
                    else if (change == AudioManager.AUDIOFOCUS_LOSS) listener.lost("Another app started using the sound.");
                }, main).build();
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            focus = null;
            return "Another call is using the sound. Finish it, then try again.";
        }
        try {
            audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
            audio.registerAudioDeviceCallback(devices, main); // says at once what is there, which routes the sound
            speaker = new Speaker(outRate);
            mic = new Mic();
        } catch (RuntimeException e) {
            close();
            return mic == null && speaker != null ? "The microphone could not be opened. Another app may be using it." : "The sound could not be opened.";
        }
        speaker.thread.start();
        mic.thread.start();
        return null;
    }

    void close() {
        closed = true;
        if (mic != null) mic.stop();
        if (speaker != null) speaker.close();
        if (focus == null) return;
        try {
            audio.unregisterAudioDeviceCallback(devices);
            if (Build.VERSION.SDK_INT >= 31) AudioManager.class.getMethod("clearCommunicationDevice").invoke(audio);
            else speakerphone(false);
            audio.setMode(AudioManager.MODE_NORMAL);
            audio.abandonAudioFocusRequest(focus);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Android puts it back itself once the app has let go of the sound
        }
        focus = null;
    }

    static AudioAttributes speech() {
        return new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
    }

    /**
     * Where a call is heard: a headset if there is one, else the loudspeaker. Not the earpiece, which is what Android
     * would choose: the phone is looked at here, not held to the ear.
     */
    @SuppressWarnings("unchecked")
    private void route() {
        if (Build.VERSION.SDK_INT < 31) {
            boolean wired = false;
            for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) wired |= rank(d.getType()) == 2;
            speakerphone(!wired);
            return;
        }
        try { // both by name: the app is built against the oldest Android it runs on
            List<AudioDeviceInfo> all = (List<AudioDeviceInfo>) AudioManager.class.getMethod("getAvailableCommunicationDevices").invoke(audio);
            AudioDeviceInfo best = null;
            for (AudioDeviceInfo d : all) if (rank(d.getType()) > (best == null ? 0 : rank(best.getType()))) best = d;
            if (best != null) AudioManager.class.getMethod("setCommunicationDevice", AudioDeviceInfo.class).invoke(audio, best);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Android's own choice stays
        }
    }

    private static int rank(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case 22: // TYPE_USB_HEADSET
                return 2;
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
            case 26: // TYPE_BLE_HEADSET
            case 23: // TYPE_HEARING_AID
                return 3;
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
                return 1;
            default:
                return 0;
        }
    }

    @SuppressWarnings("deprecation")
    private void speakerphone(boolean on) {
        audio.setSpeakerphoneOn(on);
    }

    // ---- the microphone ------------------------------------------------------------------------------
    void mute(boolean on) {
        muted = on;
    }

    /** Another app has the sound for a moment: nothing is heard and nothing is said. */
    private void hold(boolean on) {
        if (held == on) return;
        held = on;
        if (speaker != null) speaker.wake();
        listener.held(on);
    }

    /** The bands of your voice at this moment; null when nothing of it is sent. */
    float[] heard() {
        return muted || held ? null : heard;
    }

    private final class Mic implements Runnable {
        final Thread thread = new Thread(this, "call-microphone");
        private final AudioRecord record;
        private AcousticEchoCanceler echo;
        private NoiseSuppressor noise;
        private volatile boolean stop;
        private boolean live; // live() has been told
        private long started; // when startRecording() returned

        @SuppressWarnings("MissingPermission")
        Mic() {
            int least = AudioRecord.getMinBufferSize(IN_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            record = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, IN_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(least * 2, IN_FRAME * 10));
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                record.release();
                throw new IllegalStateException("no microphone");
            }
            // the source for calls has these on most phones already; where it has not, they are asked for
            if (AcousticEchoCanceler.isAvailable()) echo = AcousticEchoCanceler.create(record.getAudioSessionId());
            if (echo != null) echo.setEnabled(true);
            if (NoiseSuppressor.isAvailable()) noise = NoiseSuppressor.create(record.getAudioSessionId());
            if (noise != null) noise.setEnabled(true);
        }

        private boolean hasSound(byte[] frame) {
            for (byte b : frame) if (b != 0) return true;
            return false;
        }

        void stop() {
            stop = true;
            try {
                record.stop(); // ends a read that waits
            } catch (RuntimeException ignored) {
                // it never started
            }
        }

        @Override
        public void run() {
            Spectrum bands = new Spectrum(IN_RATE);
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
                record.startRecording();
                started = SystemClock.elapsedRealtime();
                while (!stop) {
                    byte[] frame = new byte[IN_FRAME];
                    int at = 0;
                    while (at < IN_FRAME) {
                        int got = record.read(frame, at, IN_FRAME - at);
                        if (got <= 0) break;
                        at += got;
                    }
                    if (stop) return;
                    if (at < IN_FRAME) {
                        main.post(() -> {
                            if (!closed) listener.lost("The microphone stopped working.");
                        });
                        return;
                    }
                    boolean silent = muted || held;
                    boolean captures = silent || hasSound(frame) || SystemClock.elapsedRealtime() - started >= LIVE_MS;
                    // Muted, the server gets silence and not nothing: its clock is the sound, and only silence tells
                    // it that you have stopped talking.
                    if (silent) frame = new byte[IN_FRAME];
                    listener.heard(frame);
                    heard = bands.add(frame, 0, IN_FRAME);
                    if (!live && captures) {
                        live = true;
                        listener.live();
                    }
                }
            } catch (RuntimeException e) {
                main.post(() -> {
                    if (!closed) listener.lost("The microphone could not be used.");
                });
            } finally {
                if (echo != null) echo.release();
                if (noise != null) noise.release();
                record.release();
            }
        }
    }

    // ---- the loudspeaker -----------------------------------------------------------------------------
    /** Plays a piece of a sentence after what is there already. {@code text}: the sentence, with its first piece only. */
    void play(byte[] pcm, long turn, String text) {
        if (speaker != null) speaker.add(new Piece(pcm, turn, text));
    }

    void pause() {
        if (speaker != null) speaker.pause(true);
    }

    void resume() {
        if (speaker != null) speaker.pause(false);
    }

    void drop() {
        if (speaker != null) speaker.drop();
    }

    /** The bands of what is heard from the loudspeaker at this moment; null when it is silent. */
    float[] said() {
        return speaker == null ? null : speaker.said;
    }

    private static final class Piece {
        final byte[] pcm;
        final long turn;
        final String text;
        int at;       // bytes given to the phone
        long starts;  // the place in the stream at which it begins

        Piece(byte[] pcm, long turn, String text) {
            this.pcm = pcm;
            this.turn = turn;
            this.text = text;
        }
    }

    /**
     * One stream for the whole call. All of it happens under one lock and nothing waits inside it, so that pause and
     * drop take hold at once: not one more sample is given to the phone after them.
     */
    private final class Speaker implements Runnable {
        final Thread thread = new Thread(this, "call-speaker");
        private final Object lock = new Object();
        private final AudioTrack track;
        private final int chunk; // 20 ms in bytes
        private final ArrayDeque<Piece> waiting = new ArrayDeque<>(); // not given to the phone yet
        private final ArrayDeque<Piece> marks = new ArrayDeque<>();   // given, first sample not heard yet
        private final ArrayDeque<Object[]> looks = new ArrayDeque<>(); // {place, bands}: shown when it is heard
        private final Spectrum bands;
        private long given, soundEnd; // samples given to the phone since the last drop, and where the last real one is
        private long headWas, stuckSince;
        private int number; // goes up with every drop: what an earlier one had to report is void
        private boolean paused, busy, over;
        volatile float[] said;

        Speaker(int rate) {
            bands = new Spectrum(rate);
            chunk = rate / 1000 * FRAME_MS * 2;
            int least = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            track = new AudioTrack.Builder().setAudioAttributes(speech())
                    .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(Math.max(least, chunk * 5))
                    .build();
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    // the first sound starts with the first 20 ms and not when the buffer is full
                    AudioTrack.class.getMethod("setStartThresholdInFrames", int.class).invoke(track, chunk / 2);
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // it starts a little later
                }
            }
        }

        void add(Piece piece) {
            synchronized (lock) {
                waiting.add(piece);
                busy = true;
                lock.notifyAll();
            }
        }

        void pause(boolean on) {
            synchronized (lock) {
                paused = on;
                if (on) still();
                lock.notifyAll();
            }
        }

        void wake() {
            synchronized (lock) {
                if (held) still();
                lock.notifyAll();
            }
        }

        private void still() {
            said = null;
            try {
                track.pause();
            } catch (RuntimeException ignored) {
                // released meanwhile
            }
        }

        void drop() {
            synchronized (lock) {
                number++;
                waiting.clear();
                marks.clear();
                looks.clear();
                given = soundEnd = headWas = 0;
                paused = busy = false;
                still();
                try {
                    track.flush(); // and the stream is at its beginning again
                } catch (RuntimeException ignored) {
                    // released meanwhile
                }
                lock.notifyAll();
            }
        }

        void close() {
            synchronized (lock) {
                over = true;
                still();
                if (thread.getState() == Thread.State.NEW) track.release(); // the microphone did not open: nobody else would
                lock.notifyAll();
            }
        }

        @Override
        public void run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            try {
                synchronized (lock) {
                    while (!over) {
                        if (paused || held || !busy) lock.wait();
                        else if (!step()) lock.wait(8);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                main.post(() -> {
                    if (!closed) listener.lost("The sound stopped working.");
                });
            } finally {
                synchronized (lock) {
                    over = true;
                    track.release();
                }
            }
        }

        /** Gives the phone as much as it takes, and looks how far it is. False: nothing to do for a few milliseconds. */
        private boolean step() {
            boolean gave = false;
            Piece piece = waiting.peek();
            if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                track.play();
                stuckSince = System.nanoTime();
            }
            if (piece != null) {
                if (piece.at == 0) piece.starts = given;
                int length = Math.min(chunk, piece.pcm.length - piece.at);
                int wrote = length <= 0 ? 0 : track.write(piece.pcm, piece.at, length, AudioTrack.WRITE_NON_BLOCKING);
                if (wrote < 0) throw new IllegalStateException("write " + wrote);
                if (wrote > 0) {
                    if (piece.at == 0 && piece.text != null) marks.add(piece);
                    looks.add(new Object[] {given, bands.add(piece.pcm, piece.at, wrote)});
                    piece.at += wrote;
                    given += wrote / 2;
                    soundEnd = given;
                    gave = true;
                }
                if (piece.at >= piece.pcm.length) waiting.poll();
            }
            long head = track.getPlaybackHeadPosition() & 0xffffffffL;
            if (head != headWas) {
                headWas = head;
                stuckSince = System.nanoTime();
            } else if (waiting.isEmpty() && head < soundEnd && System.nanoTime() - stuckSince > 150_000_000L) {
                // a sound shorter than the phone's buffer never starts on older versions: silence pushes it out
                int wrote = track.write(new byte[chunk], 0, chunk, AudioTrack.WRITE_NON_BLOCKING);
                if (wrote > 0) given += wrote / 2;
            }
            while (!marks.isEmpty() && marks.peek().starts <= head) {
                Piece begun = marks.poll();
                int mine = number;
                main.post(() -> {
                    if (current(mine)) listener.audible(begun.turn, begun.text);
                });
            }
            while (!looks.isEmpty() && (Long) looks.peek()[0] <= head) said = (float[]) looks.poll()[1];
            if (waiting.isEmpty() && head >= soundEnd) {
                busy = false;
                said = null;
                int mine = number;
                main.post(() -> {
                    if (current(mine) && !busyNow()) listener.drained();
                });
            }
            return gave;
        }

        private boolean current(int mine) {
            synchronized (lock) {
                return mine == number && !over;
            }
        }

        private boolean busyNow() {
            synchronized (lock) {
                return busy;
            }
        }
    }
}
