package com.seldomsolemn.disconnect;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * The light of the assistant panel: a glow along the edges of the screen when the panel comes up,
 * and a ring around the message box (and the bubble) that turns while the model is working.
 * Both are still when the phone has animations turned off.
 */
final class Glow {
    private Glow() {}

    static int[] colours(Context c) {
        if ("mono".equals(Theme.name(c))) { // a theme without colour glows without it
            int text = Ui.color(c, R.color.text), muted = Ui.color(c, R.color.muted);
            return new int[] {text, muted, Ui.color(c, R.color.border), muted, text};
        }
        return new int[] {Ui.color(c, R.color.accent), Ui.color(c, R.color.hl_key), Ui.color(c, R.color.part_notes),
                Ui.color(c, R.color.hl_type), Ui.color(c, R.color.accent)};
    }

    private static int alpha(int colour, float a) {
        return (colour & 0x00FFFFFF) | (Math.round(255 * a) << 24);
    }

    /** Shown once when the panel comes up: light rising from the bottom edge and up both sides. */
    static final class Edges extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int[] colours;
        private final int band;
        private RadialGradient[] blobs;
        private float t = 1f; // 0 at the start, 1 when gone
        private ValueAnimator run;

        Edges(Context c) {
            super(c);
            colours = Glow.colours(c);
            band = Ui.dp(c, 30);
        }

        void play() {
            if (!ValueAnimator.areAnimatorsEnabled()) return;
            if (run != null) run.cancel();
            run = ValueAnimator.ofFloat(0f, 1f);
            run.setDuration(2200);
            run.setInterpolator(new LinearInterpolator());
            run.addUpdateListener(a -> {
                t = (float) a.getAnimatedValue();
                invalidate();
            });
            run.start();
        }

        @Override
        protected void onDetachedFromWindow() {
            if (run != null) run.cancel();
            super.onDetachedFromWindow();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            float r = Math.max(1, w * 0.62f);
            blobs = new RadialGradient[] {
                    new RadialGradient(0, 0, r, alpha(colours[1], 0.85f), alpha(colours[1], 0f), Shader.TileMode.CLAMP),
                    new RadialGradient(0, 0, r, alpha(colours[0], 0.95f), alpha(colours[0], 0f), Shader.TileMode.CLAMP),
                    new RadialGradient(0, 0, r, alpha(colours[3], 0.85f), alpha(colours[3], 0f), Shader.TileMode.CLAMP)};
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (t >= 1f || blobs == null) return;
            float strength = t < 0.1f ? t / 0.1f : t < 0.4f ? 1f : (1f - t) / 0.6f;
            int w = getWidth(), h = getHeight();
            float r = w * 0.62f;
            paint.setAlpha(Math.round(255 * strength));
            for (int i = 0; i < blobs.length; i++) {
                // three patches of light along the bottom edge that drift a little sideways
                float x = w * (0.12f + 0.38f * i) + (float) Math.sin(t * 5 + i * 2.1f) * w * 0.07f;
                canvas.save();
                canvas.translate(x, h);
                canvas.scale(1f, 0.42f);
                paint.setShader(blobs[i]);
                canvas.drawCircle(0, 0, r, paint);
                canvas.restore();
            }
            // and up both sides, thinning out towards the top
            for (int side = 0; side < 2; side++) {
                canvas.save();
                canvas.translate(side == 0 ? 0 : w, h);
                canvas.scale(band / r, h * 0.8f / r);
                paint.setShader(blobs[side == 0 ? 0 : 2]);
                canvas.drawCircle(0, 0, r, paint);
                canvas.restore();
            }
        }
    }

    /** A filled, rounded shape whose outline lights up in colour, and turns, while something is going on. */
    static final class Ring extends Drawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG),
                lit = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int[] colours;
        private final float radius, width;
        private final RectF box = new RectF();
        private final Matrix turn = new Matrix();
        private SweepGradient sweep;
        private float angle, level;
        private boolean working;
        private ValueAnimator spin, fade;

        /** {@code radiusDp} below zero makes the ends fully round. */
        Ring(Context c, int fillColour, float radiusDp) {
            colours = Glow.colours(c);
            radius = radiusDp < 0 ? -1 : Ui.dp(c, radiusDp);
            width = Ui.dp(c, 2);
            fill.setColor(fillColour);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(Math.max(1, Ui.dp(c, 1)));
            line.setColor(Ui.color(c, R.color.border));
            lit.setStyle(Paint.Style.STROKE);
            lit.setStrokeWidth(width);
        }

        /** Lit and turning for as long as this is on. */
        void setWorking(boolean on) {
            if (on == working) return;
            working = on;
            if (on) {
                fadeTo(1f, 200, 0);
                spin();
            } else {
                fadeTo(0f, 500, 0);
            }
        }

        /** Lit for a moment, as a greeting. */
        void flash() {
            if (working) return;
            level = 1f;
            spin();
            fadeTo(0f, 900, 1100);
        }

        void stop() {
            if (spin != null) spin.cancel();
            if (fade != null) fade.cancel();
        }

        private void spin() {
            if (!ValueAnimator.areAnimatorsEnabled() || spin != null && spin.isRunning()) return;
            spin = ValueAnimator.ofFloat(0f, 360f);
            spin.setDuration(2600);
            spin.setRepeatCount(ValueAnimator.INFINITE);
            spin.setInterpolator(new LinearInterpolator());
            spin.addUpdateListener(a -> {
                angle = (float) a.getAnimatedValue();
                invalidateSelf();
            });
            spin.start();
        }

        private void fadeTo(float target, long time, long delay) {
            if (fade != null) fade.cancel();
            if (!ValueAnimator.areAnimatorsEnabled()) {
                level = target;
                invalidateSelf();
                return;
            }
            fade = ValueAnimator.ofFloat(level, target);
            fade.setDuration(time);
            fade.setStartDelay(delay);
            fade.addUpdateListener(a -> {
                level = (float) a.getAnimatedValue();
                if (level <= 0f && !working && spin != null) spin.cancel();
                invalidateSelf();
            });
            fade.start();
        }

        private float corner(Rect b) {
            float half = Math.min(b.width(), b.height()) / 2f;
            return radius < 0 ? half : Math.min(radius, half);
        }

        @Override
        protected void onBoundsChange(Rect b) {
            sweep = new SweepGradient(b.exactCenterX(), b.exactCenterY(), colours, null);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float r = corner(b), inset = width / 2f;
            box.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset);
            canvas.drawRoundRect(box, r - inset, r - inset, fill);
            if (level < 1f) canvas.drawRoundRect(box, r - inset, r - inset, line);
            if (level > 0f && sweep != null) {
                turn.setRotate(angle, b.exactCenterX(), b.exactCenterY());
                sweep.setLocalMatrix(turn);
                lit.setShader(sweep);
                lit.setAlpha(Math.round(255 * level));
                canvas.drawRoundRect(box, r - inset, r - inset, lit);
            }
        }

        @Override
        public void getOutline(Outline outline) {
            outline.setRoundRect(getBounds(), corner(getBounds()));
        }

        @Override
        public void setAlpha(int alpha) {}

        @Override
        public void setColorFilter(ColorFilter filter) {}

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
