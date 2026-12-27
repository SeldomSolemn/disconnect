package com.seldomsolemn.disconnect;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.SweepGradient;
import android.os.SystemClock;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * The middle of a call: a ring of thin lines that is the sound itself, with the state in words inside it. Each line is
 * one band of the voice that is talking ({@link Spectrum}), from low to high and back, six times around. Your voice
 * goes in: the lines grow towards the middle, in the colour of text. The model's comes out: they grow away from it, in
 * the theme's colours. While the model thinks a light runs around the ring. So who has the turn can be told by the
 * direction as much as by the colour, and from across a room.
 *
 * With Android's animations turned off each state is a still picture.
 */
final class CallRing extends FrameLayout {
    static final int REST = 0, YOU = 1, MODEL = 2, THINKING = 3, WAITING = 4, OFF = 5;

    /** The bands of a voice at this moment, or null when it is silent. */
    interface Voice {
        float[] now();
    }

    private static final int FOLDS = 6, LINES = FOLDS * Spectrum.BANDS;
    private static final float RING = 0.73f, WIDE = 0.93f, OUT = 0.25f, IN = 0.23f; // shares of the largest circle that fits

    private final TextView words;
    private final Voice mine, its;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG), lit = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float[] in = new float[Spectrum.BANDS], out = new float[Spectrum.BANDS];
    private final Matrix turn = new Matrix();
    private final int text, muted, border;
    private final int[] colours;
    private SweepGradient sweep;
    private int kind = WAITING;
    private float share = WIDE, aim = WIDE; // how large the ring is, and is to be
    private float run; // how much of the running light is there, 0 to 1
    private long before;

    CallRing(Context c, Voice mine, Voice its) {
        super(c);
        this.mine = mine;
        this.its = its;
        text = Ui.color(c, R.color.text);
        muted = Ui.color(c, R.color.muted);
        border = Ui.color(c, R.color.border);
        colours = Glow.colours(c);
        paint.setStrokeCap(Paint.Cap.ROUND);
        lit.setStrokeCap(Paint.Cap.ROUND);
        setWillNotDraw(false);
        words = Ui.text(c, "", 26, R.color.text);
        Ui.medium(words);
        words.setGravity(Gravity.CENTER);
        words.setLineSpacing(0, 1.05f);
        addView(words, new LayoutParams(0, 0, Gravity.CENTER));
    }

    TextView words() {
        return words;
    }

    void say(String text) {
        if (text.contentEquals(words.getText())) return;
        words.setText(text);
        fit();
    }

    /** The largest type that stays inside the ring without breaking a word. (Android's own way of it breaks them.) */
    private void fit() {
        int w = words.getLayoutParams().width, h = words.getLayoutParams().height, sp = 27;
        if (w <= 0) return;
        TextPaint p = new TextPaint(words.getPaint());
        for (; sp > 9; sp--) {
            p.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, getResources().getDisplayMetrics()));
            float widest = 0;
            for (String word : words.getText().toString().split(" ")) widest = Math.max(widest, p.measureText(word));
            if (widest <= w - 2 && StaticLayout.Builder.obtain(words.getText(), 0, words.length(), p, w)
                    .setLineSpacing(0, 1.05f).build().getHeight() <= h) break;
        }
        words.setTextSize(sp);
    }

    void show(int kind) {
        if (this.kind == kind) return;
        this.kind = kind;
        invalidate();
    }

    /** Nothing has been said yet, so no lines will grow outwards: the ring takes their room too. */
    void wide(boolean wide) {
        aim = wide ? WIDE : RING;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        // no taller than wide: what is written under the ring stays close to it
        int w = MeasureSpec.getSize(widthSpec), h = Math.min(MeasureSpec.getSize(heightSpec), w);
        // the largest square that fits into the circle your voice leaves free
        int free = (int) (Math.min(w, h) / 2f * (RING - IN * 0.55f) * 1.5f);
        words.getLayoutParams().width = free;
        words.getLayoutParams().height = (int) (free * 0.72f);
        fit();
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        sweep = new SweepGradient(w / 2f, h / 2f, colours, null);
        lit.setShader(sweep);
    }

    private static void follow(float[] shown, float[] heard, float dt) {
        for (int i = 0; i < shown.length; i++) {
            float to = heard == null ? 0 : heard[i], speed = to > shown[i] ? 28 : 9; // up at once, down slower
            shown[i] += (to - shown[i]) * Math.min(1, dt * speed);
        }
    }

    /** Neighbouring bands run into each other: a wave rather than a comb. */
    private static float smooth(float[] v, int i) {
        return v[i] * 0.6f + v[Math.max(0, i - 1)] * 0.2f + v[Math.min(v.length - 1, i + 1)] * 0.2f;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        long now = SystemClock.uptimeMillis();
        boolean moves = Motion.on();
        float dt = Math.min(0.1f, (now - before) / 1000f);
        before = now;
        share = moves ? share + (aim - share) * Math.min(1, dt * 8) : aim;
        if (moves) {
            follow(in, kind == YOU || kind == REST ? mine.now() : null, dt);
            follow(out, kind == MODEL ? its.now() : null, dt);
            float to = kind == THINKING ? 1 : kind == WAITING ? 0.55f : 0;
            run += (to - run) * Math.min(1, dt * 6);
        } else {
            for (int i = 0; i < in.length; i++) {
                float still = 0.35f + 0.45f * (i * 5 % 7) / 6f;
                in[i] = kind == YOU ? still : 0;
                out[i] = kind == MODEL ? still : 0;
            }
            run = kind == THINKING ? 1 : kind == WAITING ? 0.55f : 0;
        }

        float cx = getWidth() / 2f, cy = getHeight() / 2f, full = Math.min(cx, cy), ring = full * share;
        float thick = Math.max(Ui.dp(getContext(), 1.6f), full * 0.017f), time = moves ? now % 3_600_000 / 1000f : 0;
        paint.setStrokeWidth(thick);
        lit.setStrokeWidth(thick);
        turn.setRotate(time * 14 % 360, cx, cy);
        if (sweep != null) sweep.setLocalMatrix(turn);
        float base = kind == OFF ? 0.006f : 0.018f, head = time * 0.75f % 1;
        for (int i = 0; i < LINES; i++) {
            int place = i % (2 * Spectrum.BANDS), band = place < Spectrum.BANDS ? place : 2 * Spectrum.BANDS - 1 - place;
            double angle = 2 * Math.PI * i / LINES - Math.PI / 2 + time * 0.05; // turns once in two minutes
            float cos = (float) Math.cos(angle), sin = (float) Math.sin(angle);
            float breath = kind == OFF ? 0 : 0.008f * (float) Math.sin(time * 1.6f + i * 2 * Math.PI * 3 / LINES);
            float tail = 1 - ((head - (float) i / LINES) % 1 + 1) % 1 / 0.45f; // 1 at the light's head, 0 where it ends
            float light = run * Math.max(0, tail) * Math.max(0, tail);
            float inward = smooth(in, band) * (kind == REST ? 0.35f : 1), outward = smooth(out, band);
            float a = ring - full * (base + breath + inward * IN), b = ring + full * (base + breath + outward * OUT + light * 0.10f);
            float said = Math.min(1, inward * 3);
            paint.setColor(kind == OFF ? border : Ui.blend(muted, text, kind == YOU ? Math.max(0.55f, said) : said));
            float x0 = cx + cos * a, y0 = cy + sin * a, x1 = cx + cos * b, y1 = cy + sin * b;
            canvas.drawLine(x0, y0, x1, y1, paint);
            float glow = Math.max(Math.min(1, outward * 4), light);
            if (glow > 0.02f) {
                lit.setAlpha(Math.round(255 * glow));
                canvas.drawLine(x0, y0, x1, y1, lit);
            }
        }
        // switched off it comes to rest first, and then stands still
        boolean settling = Math.abs(share - aim) > 0.001f || run > 0.02f;
        for (int i = 0; i < in.length && !settling; i++) settling = in[i] > 0.01f || out[i] > 0.01f;
        if (moves && isShown() && (kind != OFF || settling)) postInvalidateOnAnimation();
    }

    @Override
    protected void onVisibilityChanged(View changed, int visibility) {
        super.onVisibilityChanged(changed, visibility);
        if (visibility == VISIBLE) invalidate();
    }
}
