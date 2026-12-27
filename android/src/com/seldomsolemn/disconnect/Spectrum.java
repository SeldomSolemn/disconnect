package com.seldomsolemn.disconnect;

/**
 * What a voice sounds like, for the eye: how strong it is in each of a few bands from low to high, 0 to 1. Fed with
 * the sound as it comes, 16 bit and mono; looks at the last 512 samples. Nothing of Android in it. One thread at a time.
 */
final class Spectrum {
    static final int BANDS = 16;
    private static final int N = 512;
    private static final double LOW = 110, HIGH = 5200;

    private final float[] past = new float[N], window = new float[N], re = new float[N], im = new float[N];
    private final int[] edges = new int[BANDS + 1];

    Spectrum(int rate) {
        for (int i = 0; i < N; i++) window[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / (N - 1)));
        for (int b = 0; b <= BANDS; b++) {
            int bin = (int) Math.round(LOW * Math.pow(HIGH / LOW, (double) b / BANDS) * N / rate);
            edges[b] = b == 0 ? Math.max(1, bin) : Math.max(edges[b - 1] + 1, bin);
        }
    }

    float[] add(byte[] pcm, int from, int length) {
        int n = Math.min(length / 2, N);
        System.arraycopy(past, n, past, 0, N - n);
        for (int i = 0; i < n; i++) {
            int at = from + length - 2 * (n - i);
            past[N - n + i] = (short) (pcm[at] & 0xFF | pcm[at + 1] << 8) / 32768f;
        }
        for (int i = 0; i < N; i++) {
            re[i] = past[i] * window[i];
            im[i] = 0;
        }
        transform();
        float[] out = new float[BANDS];
        for (int b = 0; b < BANDS; b++) {
            double sum = 0;
            for (int k = edges[b]; k < edges[b + 1]; k++) sum += re[k] * re[k] + im[k] * im[k];
            double db = 10 * Math.log10(sum / (N * N / 16.0) + 1e-12);
            // a voice is weaker the higher the band: raised a little with each, so that all of them move
            out[b] = (float) Math.max(0, Math.min(1, (db + 58 + b * 0.9) / 44));
        }
        return out;
    }

    /** The usual fast Fourier transform, in place. */
    private void transform() {
        for (int i = 1, j = 0; i < N; i++) {
            int bit = N >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                float t = re[i];
                re[i] = re[j];
                re[j] = t;
            }
        }
        for (int size = 2; size <= N; size <<= 1) {
            double angle = -2 * Math.PI / size;
            float stepRe = (float) Math.cos(angle), stepIm = (float) Math.sin(angle);
            for (int start = 0; start < N; start += size) {
                float wRe = 1, wIm = 0;
                for (int k = start; k < start + size / 2; k++) {
                    int o = k + size / 2;
                    float oRe = re[o] * wRe - im[o] * wIm, oIm = re[o] * wIm + im[o] * wRe;
                    re[o] = re[k] - oRe;
                    im[o] = im[k] - oIm;
                    re[k] += oRe;
                    im[k] += oIm;
                    float next = wRe * stepRe - wIm * stepIm;
                    wIm = wRe * stepIm + wIm * stepRe;
                    wRe = next;
                }
            }
        }
    }
}
