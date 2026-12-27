package com.seldomsolemn.disconnect;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Random;

/**
 * Tries {@link SpeechGate} on this computer: javac, then java com.seldomsolemn.disconnect.SpeechGateTest [recording.wav]
 * With a recording (16 kHz, mono, 16 bit) it also says where it finds the talking in it.
 */
public final class SpeechGateTest {
    private static final int RATE = SpeechGate.RATE, FRAME = SpeechGate.FRAME;
    private static int failures;

    private static void check(boolean ok, String what) {
        if (!ok) {
            failures++;
            System.out.println("FAIL " + what);
        }
    }

    /** The sound of a room: a hiss of the given loudness. */
    private static float[] room(Random random, double seconds, double loudness) {
        float[] out = new float[(int) (seconds * RATE)];
        for (int i = 0; i < out.length; i++) out[i] = (float) (random.nextGaussian() * loudness);
        return out;
    }

    /** Something like talking: syllables of a humming tone with short gaps between them, over the room's hiss. */
    private static float[] talk(Random random, double seconds, double loudness, double roomLoudness) {
        float[] out = room(random, seconds, roomLoudness);
        int at = 0;
        while (at < out.length) {
            int syllable = (int) ((0.12 + 0.14 * random.nextDouble()) * RATE), gap = (int) ((0.04 + 0.08 * random.nextDouble()) * RATE);
            double pitch = 110 + 60 * random.nextDouble();
            for (int i = 0; i < syllable && at + i < out.length; i++) {
                double shape = Math.sin(Math.PI * i / syllable); // it swells and fades
                out[at + i] += (float) (loudness * 1.6 * shape * (Math.sin(2 * Math.PI * pitch * i / RATE) + 0.5 * Math.sin(2 * Math.PI * 3 * pitch * i / RATE)));
            }
            at += syllable + gap;
        }
        return out;
    }

    private static float[] join(float[]... parts) {
        int n = 0;
        for (float[] part : parts) n += part.length;
        float[] out = new float[n];
        int at = 0;
        for (float[] part : parts) {
            System.arraycopy(part, 0, out, at, part.length);
            at += part.length;
        }
        return out;
    }

    /** Gives the sound to a gate frame by frame. With {@code auto} it stops where the gate says "over": that place is returned in {@code end[0]}. */
    private static SpeechGate hear(float[] sound, boolean auto, int[] end) {
        SpeechGate gate = new SpeechGate();
        int at = 0;
        while (at < sound.length) {
            int count = Math.min(FRAME, sound.length - at);
            gate.add(sound, at, count);
            at += count;
            if (auto && gate.over()) break;
        }
        if (end != null) end[0] = at;
        return gate;
    }

    private static double s(int samples) {
        return samples / (double) RATE;
    }

    private static float[] wav(String path) throws IOException {
        byte[] data = Files.readAllBytes(Paths.get(path));
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int at = 12;
        while (at + 8 <= data.length) {
            String id = new String(data, at, 4, java.nio.charset.StandardCharsets.US_ASCII);
            int size = b.getInt(at + 4);
            if (id.equals("data")) {
                float[] out = new float[Math.min(size, data.length - at - 8) / 2];
                for (int i = 0; i < out.length; i++) out[i] = b.getShort(at + 8 + 2 * i) / 32768f;
                return out;
            }
            at += 8 + size + (size & 1);
        }
        throw new IOException("no sound in " + path);
    }

    public static void main(String[] args) throws IOException {
        Random random = new Random(7);
        int[] end = new int[1];

        // a quiet room, a noisy one, and nothing at all: nobody talked
        check(!hear(room(random, 5, 0.002), false, null).spoke(), "a quiet room is not speech");
        check(!hear(room(random, 5, 0.008), false, null).spoke(), "a room with a fan is not speech");
        check(!hear(new float[RATE * 3], false, null).spoke(), "silence is not speech");
        // a click, a knock
        float[] knock = room(random, 3, 0.002);
        for (int i = 0; i < RATE / 40; i++) knock[RATE + i] = 0.6f;
        check(!hear(knock, false, null).spoke(), "a knock is not speech");

        // talking in a quiet room: found, with a little kept before and after
        float[] sound = join(room(random, 1.0, 0.002), talk(random, 2.0, 0.08, 0.002), room(random, 2.0, 0.002));
        SpeechGate gate = hear(sound, false, null);
        check(gate.spoke(), "talking is speech");
        check(s(gate.from()) > 0.5 && s(gate.from()) <= 1.0, "it begins a little before the voice: " + s(gate.from()));
        check(s(gate.to()) >= 3.0 && s(gate.to()) < 3.7, "it ends a little after the voice: " + s(gate.to()));

        // the microphone that closes by itself: about a second after the last word, not in the middle of a sentence
        gate = hear(sound, true, end);
        check(gate.spoke() && s(end[0]) > 3.7 && s(end[0]) < 4.3, "it closes after the pause: " + s(end[0]));
        // a pause for breath in the middle does not end it
        float[] breath = join(room(random, 0.5, 0.002), talk(random, 1.5, 0.08, 0.002), room(random, 0.6, 0.002), talk(random, 1.5, 0.08, 0.002), room(random, 2, 0.002));
        gate = hear(breath, true, end);
        check(s(end[0]) > 4.8 && s(end[0]) < 5.4, "a breath does not close it: " + s(end[0]));
        check(s(gate.from()) < 0.5 && s(gate.to()) > 4.0, "both halves are kept: " + s(gate.from()) + " to " + s(gate.to()));
        // nobody says anything: it gives up after a while, and says that nobody talked
        gate = hear(room(random, 12, 0.003), true, end);
        check(!gate.spoke() && s(end[0]) > 7.9 && s(end[0]) < 8.2, "it gives up when nobody talks: " + s(end[0]));
        // a knock and then nothing: the same
        float[] knocked = room(random, 12, 0.002);
        for (int i = 0; i < RATE / 12; i++) knocked[RATE + i] = 0.5f;
        gate = hear(knocked, true, end);
        check(!gate.spoke() && s(end[0]) < 9.5, "a knock and then nothing ends as well: " + s(end[0]));

        // talking from the first moment, as when the button is pressed in the middle of a word
        gate = hear(join(talk(random, 2.5, 0.06, 0.003), room(random, 1.5, 0.003)), true, end);
        check(gate.spoke() && s(gate.from()) < 0.3 && s(end[0]) > 3.2 && s(end[0]) < 3.8, "talking at once: " + s(gate.from()) + ", closed at " + s(end[0]));
        // talking at once without a gap for a while: the beginning is found when the first gap shows the room
        float[] noGap = room(random, 6, 0.002);
        for (int i = 0; i < RATE * 2; i++) noGap[i] += (float) (0.1 * Math.sin(2 * Math.PI * 140 * i / RATE));
        gate = hear(noGap, true, end);
        check(gate.spoke() && s(gate.from()) < 0.2, "one long sound from the first moment is kept from its beginning: " + s(gate.from()));
        check(s(end[0]) > 2.8 && s(end[0]) < 3.2, "and closes after it: " + s(end[0]));
        // a loud room is not speech, also when the microphone delivers nothing at first
        check(!hear(room(random, 6, 0.03), false, null).spoke(), "a loud room is not speech");
        check(!hear(join(new float[RATE / 2], room(random, 6, 0.03)), false, null).spoke(), "nor after half a second of nothing at all");
        gate = hear(join(new float[RATE / 2], room(random, 12, 0.03)), true, end);
        check(!gate.spoke() && s(end[0]) > 7.9 && s(end[0]) < 8.7, "and the microphone gives up there as well: " + s(end[0]));
        // talking in that loud room, after the nothing
        gate = hear(join(new float[RATE / 2], room(random, 1, 0.03), talk(random, 2, 0.3, 0.03), room(random, 2, 0.03)), true, end);
        check(gate.spoke() && s(gate.from()) > 0.9 && s(gate.from()) < 1.6 && s(end[0]) > 4.1 && s(end[0]) < 4.9,
                "talking in a loud room: from " + s(gate.from()) + ", closed at " + s(end[0]));
        // one odd quiet moment in a loud room does not turn the room into a voice
        float[] dip = room(random, 6, 0.03);
        for (int i = RATE * 2; i < RATE * 2 + FRAME; i++) dip[i] *= 0.05f;
        check(!hear(dip, false, null).spoke(), "a dropout in a loud room is not speech");
        // a quiet voice in a quiet room, and a loud voice in a loud room
        check(hear(join(room(random, 1, 0.001), talk(random, 2, 0.02, 0.001), room(random, 1, 0.001)), false, null).spoke(), "a quiet voice is heard");
        gate = hear(join(room(random, 1, 0.02), talk(random, 3, 0.2, 0.02), room(random, 2, 0.02)), true, end);
        check(gate.spoke() && s(end[0]) > 4.6 && s(end[0]) < 5.4, "a loud voice in a loud room: closed at " + s(end[0]));
        // a long sentence without a breath is not cut short by the room's loudness creeping up
        gate = hear(join(room(random, 0.5, 0.002), talk(random, 20, 0.08, 0.002), room(random, 2, 0.002)), true, end);
        check(s(end[0]) > 21 && s(end[0]) < 21.9, "a long sentence stays whole: closed at " + s(end[0]));

        for (String path : args) {
            float[] real = wav(path);
            SpeechGate found = hear(real, false, null);
            hear(join(real, new float[RATE * 2]), true, end);
            System.out.println(path + ": " + s(real.length) + " s, speech " + found.spoke() + " from " + s(found.from()) + " to " + s(found.to())
                    + ", a tapped microphone would close at " + s(end[0]));
            check(found.spoke(), "the recording has speech in it");
        }

        if (failures == 0) System.out.println("SpeechGateTest: all passed");
        else {
            System.out.println("SpeechGateTest: " + failures + " failed");
            System.exit(1);
        }
    }
}
