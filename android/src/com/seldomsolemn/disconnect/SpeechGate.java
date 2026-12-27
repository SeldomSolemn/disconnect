package com.seldomsolemn.disconnect;

import java.util.Arrays;

/**
 * Tells a voice from the room it is in, while the microphone is open: where the talking began, where it was last
 * heard, and when the speaker has stopped. Whisper is only given sound in which this found a voice, since it makes
 * up words for silence; and a microphone that was opened by a tap closes when this says that the talking is over.
 *
 * It goes by loudness alone, 50 times a second. The room is as loud as the quiet moments of the last second and a
 * half: a steady noise is all quiet moments, and talking has gaps between its words that show the room behind
 * it. A voice is what is clearly louder than that. This tells talking from not talking, which is all that is asked
 * here; it does not tell a voice from a door that slams for a second.
 * Nothing in it knows about Android: tests/SpeechGateTest.java runs on any computer.
 */
final class SpeechGate {
    static final int RATE = 16000, FRAME = RATE / 50; // 20 ms
    private static final int SETTLE = RATE / 10; // the microphone's first tenth of a second is not judged
    private static final int LEAD = RATE * 3 / 10, TAIL = RATE * 4 / 10; // kept before the first sound of a voice and after the last
    private static final int ENOUGH = 6; // frames with a voice in them (0.12 s) that make it speech
    private static final int PAUSE = RATE * 9 / 10; // this long without a voice: you have stopped talking
    private static final int WAIT = RATE * 8; // this long without any voice at all: nobody is talking
    private static final float QUIETEST = 0.012f; // nothing below this loudness counts as a voice
    private static final float NOTHING = 1e-4f; // below this the microphone is not delivering yet: no room is that quiet
    private static final float ABOVE = 3.5f; // a voice is this many times as loud as the room
    private static final int ROOM = 75; // the room is judged by this many frames (a second and a half)
    private static final int GAP = 15; // talking that began before it was noticed: followed back over gaps up to this long (0.3 s)

    private int n, loud, run, first = -1, last;
    /** Every judged frame: how loud it was, and where it began among the samples. */
    private float[] level = new float[512];
    private int[] start = new int[512];
    private int frames;
    private final float[] sorted = new float[ROOM];
    /** The lowest limit between room and voice that the earlier frames have been looked through with. */
    private float judged = Float.MAX_VALUE;

    /** The next samples from the microphone, each between -1 and 1: {@code count} of them from {@code from}, at most a frame. */
    void add(float[] samples, int from, int count) {
        if (count <= 0) return;
        double sum = 0;
        for (int i = from; i < from + count; i++) sum += samples[i] * samples[i];
        int began = n;
        n += count;
        if (n < SETTLE) return;
        float loudness = (float) Math.sqrt(sum / count);
        if (loudness < NOTHING) { // not a quiet room: no sound at all, which says nothing about the room
            run = 0;
            return;
        }
        if (frames == level.length) {
            level = Arrays.copyOf(level, frames * 2);
            start = Arrays.copyOf(start, frames * 2);
        }
        level[frames] = loudness;
        start[frames] = began;
        frames++;
        float limit = Math.max(QUIETEST, room() * ABOVE);
        boolean voice = loudness > limit;
        run = voice ? run + 1 : 0;
        if (first >= 0) {
            if (voice) loud++;
            if (run >= 3) last = n; // a click is shorter
            return;
        }
        if (run >= 3) {
            found(frames - 3, frames - 1, limit);
        } else if (limit < judged * 0.8f) {
            // The room has turned out to be quieter than it seemed: a sound from the first moment on hid it, and
            // now that it has ended the room shows. Was that talking? The frames so far are looked through again.
            judged = limit;
            for (int i = frames - 1, loudOnes = 0; i >= 0; i--) {
                loudOnes = level[i] > limit ? loudOnes + 1 : 0;
                if (loudOnes == 3) {
                    found(i, i + 2, limit);
                    break;
                }
            }
        }
    }

    /**
     * Talking has been noticed, in the frames {@code from} to {@code to}. It may have begun earlier, before a gap
     * between words showed how quiet the room is: what was as loud before, with no gap longer than a breath,
     * belongs to it.
     */
    private void found(int from, int to, float limit) {
        int at = from;
        for (int i = from - 1, quiet = 0; i >= 0 && quiet <= GAP; i--) {
            if (level[i] > limit) {
                at = i;
                quiet = 0;
            } else {
                quiet++;
            }
        }
        first = Math.max(0, start[at] - LEAD);
        last = to + 1 < frames ? start[to + 1] : n;
        loud = 0;
        for (int i = at; i <= to; i++) if (level[i] > limit) loud++;
    }

    /**
     * How loud the room is now: the fourth quietest of the last frames. Not the quietest, which one odd frame
     * would decide; and a gap between two words is a few frames long, so it still counts.
     */
    private float room() {
        int have = Math.min(frames, ROOM);
        System.arraycopy(level, frames - have, sorted, 0, have);
        Arrays.sort(sorted, 0, have);
        return sorted[Math.min(3, have - 1)];
    }

    /** Somebody talked. */
    boolean spoke() {
        return first >= 0 && loud >= ENOUGH;
    }

    /** For a microphone that closes by itself: the speaker has stopped, or nobody has said anything for long. */
    boolean over() {
        return n - (first < 0 ? 0 : last) > (spoke() ? PAUSE : WAIT);
    }

    /** Where what was said begins among all the samples given, a little before the first sound of the voice. */
    int from() {
        return Math.max(0, first);
    }

    /** Where it ends, a little after the last sound: the pause that closed the microphone is left out. */
    int to() {
        return Math.max(from() + 1, Math.min(n, last + TAIL));
    }
}
