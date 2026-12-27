package com.seldomsolemn.disconnect;

import android.animation.ValueAnimator;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.IBinder;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The assistant panel put away as a small bubble at the edge of the screen. Its ring turns while
 * the reply is being written and a dot appears when there is something to read. A tap brings the
 * panel back with the same chat; dragging it to the cross at the bottom removes it.
 *
 * Only used when it is turned on in the app's settings and Android's "Display over other apps"
 * is allowed for this app. It draws its own small window and nothing else; it cannot see the screen.
 */
public final class BubbleService extends Service {
    static final String RESUME = "com.seldomsolemn.disconnect.RESUME";
    private static final int BOX = 66, CIRCLE = 54, TARGET = 60;

    private WindowManager wm;
    private Context look; // this service in the theme's light or dark
    private Prefs prefs;
    private FrameLayout box, targetBox;
    private View dot;
    private Glow.Ring ring;
    private WindowManager.LayoutParams at;
    private String chatId;
    private AtomicBoolean cancel;
    private boolean working, news, overTarget;
    private ValueAnimator settle;

    static boolean usable(Context c) {
        return ((App) c.getApplicationContext()).prefs.bubble() && Settings.canDrawOverlays(c);
    }

    /** Call while the panel is still on the screen. {@code seq} is the last event of the reply already seen;
     * {@code news} that the model already waits for an answer. */
    static void show(Context c, String chatId, boolean working, int seq, boolean news) {
        try {
            c.startService(new Intent(c, BubbleService.class).putExtra("chat", chatId).putExtra("working", working)
                    .putExtra("seq", seq).putExtra("news", news));
        } catch (RuntimeException e) {
            // Android did not allow it this time: the chat is still in the app
        }
    }

    static void hide(Context c) {
        c.stopService(new Intent(c, BubbleService.class));
    }

    private int dp(float v) {
        return Ui.dp(this, v);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        look = Theme.wrap(this);
        prefs = ((App) getApplication()).prefs;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String id = intent == null ? null : intent.getStringExtra("chat");
        if (id == null || !Settings.canDrawOverlays(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        chatId = id;
        news = intent.getBooleanExtra("news", false);
        if (box == null && !build()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (cancel != null) cancel.set(true);
        cancel = null;
        setWorking(intent.getBooleanExtra("working", false));
        if (working) follow(Math.max(0, intent.getIntExtra("seq", 0)));
        return START_NOT_STICKY;
    }

    private void follow(int seq) {
        App app = (App) getApplication();
        cancel = app.api.follow(chatId, seq, event -> {
            String type = event.optString("t");
            boolean asks = "s".equals(type) && ("ask".equals(event.optString("state")) || "need".equals(event.optString("state")));
            if (!asks && !"end".equals(type) && !"idle".equals(type)) return false;
            if (event.optBoolean("next")) {
                // a message that was waiting has been sent: its reply is the one to wait for now
                box.post(() -> { if (working) follow(0); });
                return true;
            }
            news = true; // the reply is there, or the model waits to be allowed a call
            setWorking(false);
            return true;
        }, () -> setWorking(false));
    }

    private void setWorking(boolean on) {
        working = on;
        if (ring != null) ring.setWorking(on);
        if (dot != null) dot.setVisibility(news ? View.VISIBLE : View.GONE);
    }

    // ---------------------------------------------------------------------------------------------
    private WindowManager.LayoutParams window(int size) {
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.START;
        return p;
    }

    /** The part of the screen the bubble may be in: between the status bar and the navigation bar. */
    private Rect frame() {
        Rect r = new Rect();
        if (box != null && box.isAttachedToWindow()) box.getWindowVisibleDisplayFrame(r);
        if (r.isEmpty()) {
            DisplayMetrics m = getResources().getDisplayMetrics();
            r.set(0, 0, m.widthPixels, m.heightPixels);
        }
        return r;
    }

    private int edgeX(boolean right) {
        return right ? frame().width() - dp(BOX) : 0;
    }

    private int clampY(int y) {
        return Math.max(dp(8), Math.min(y, frame().height() - dp(BOX) - dp(8)));
    }

    private boolean build() {
        box = new FrameLayout(this);
        FrameLayout circle = new FrameLayout(this);
        ring = new Glow.Ring(look, Ui.color(look, R.color.surface), -1);
        circle.setBackground(ring);
        circle.setElevation(dp(6));
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_stat);
        mark.setColorFilter(Ui.color(look, R.color.accent));
        circle.addView(mark, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));
        dot = new View(this);
        dot.setBackground(Ui.round(look, Ui.color(look, R.color.accent), 6, Ui.color(look, R.color.surface)));
        dot.setVisibility(View.GONE);
        dot.setElevation(dp(7));
        box.addView(circle, new FrameLayout.LayoutParams(dp(CIRCLE), dp(CIRCLE), Gravity.CENTER));
        FrameLayout.LayoutParams dotAt = new FrameLayout.LayoutParams(dp(12), dp(12), Gravity.TOP | Gravity.END);
        dotAt.setMargins(0, dp(7), dp(7), 0);
        box.addView(dot, dotAt);
        // a screen reader opens it with a double tap and removes it from its menu of actions, without the drag
        box.setClickable(true);
        box.setOnClickListener(v -> open());
        box.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName("android.widget.Button");
                info.addAction(new android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_DISMISS, "Remove"));
            }

            @Override
            public boolean performAccessibilityAction(View host, int action, android.os.Bundle args) {
                if (action != android.view.accessibility.AccessibilityNodeInfo.ACTION_DISMISS) return super.performAccessibilityAction(host, action, args);
                leave();
                return true;
            }
        });

        at = window(dp(BOX));
        at.x = edgeX(prefs.bubbleRight());
        at.y = clampY(Math.round(prefs.bubbleDown() * frame().height()));
        box.setOnTouchListener(new Drag());
        try {
            wm.addView(box, at);
        } catch (RuntimeException e) {
            box = null;
            return false;
        }
        box.post(() -> { // now that Android has said how much of the screen there is: exactly where it was left
            if (box == null) return;
            at.x = edgeX(prefs.bubbleRight());
            at.y = clampY(Math.round(prefs.bubbleDown() * frame().height()));
            wm.updateViewLayout(box, at);
        });
        box.setScaleX(0.4f);
        box.setScaleY(0.4f);
        box.setAlpha(0f);
        box.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(Motion.IN).setInterpolator(Motion.ARRIVE).start();
        return true;
    }

    /** Removed by hand: it shrinks away. */
    private void leave() {
        if (box == null || !Motion.on()) {
            stopSelf();
            return;
        }
        box.setOnTouchListener(null);
        box.animate().scaleX(0.3f).scaleY(0.3f).alpha(0f).setDuration(Motion.QUICK).setInterpolator(Motion.LEAVE).withEndAction(this::stopSelf).start();
    }

    private void showTarget(boolean show) {
        if (show == (targetBox != null)) return;
        if (!show) {
            FrameLayout gone = targetBox;
            targetBox = null;
            overTarget = false;
            gone.animate().alpha(0f).translationY(dp(24)).setDuration(Motion.QUICK).setInterpolator(Motion.LEAVE).withEndAction(() -> wm.removeView(gone)).start();
            return;
        }
        targetBox = new FrameLayout(this);
        ImageView cross = new ImageView(this);
        cross.setImageResource(R.drawable.ic_close);
        cross.setColorFilter(Ui.color(look, R.color.text));
        cross.setPadding(dp(16), dp(16), dp(16), dp(16));
        cross.setBackground(Ui.round(look, Ui.color(look, R.color.surface), TARGET / 2f, Ui.color(look, R.color.border)));
        targetBox.addView(cross, new FrameLayout.LayoutParams(dp(TARGET), dp(TARGET), Gravity.CENTER));
        WindowManager.LayoutParams p = window(dp(TARGET + 24));
        p.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        p.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        p.y = dp(20);
        try {
            wm.addView(targetBox, p);
            targetBox.setAlpha(0f);
            targetBox.setTranslationY(dp(24));
            targetBox.animate().alpha(1f).translationY(0).setDuration(Motion.OUT).setInterpolator(Motion.ARRIVE).start();
        } catch (RuntimeException e) {
            targetBox = null;
        }
    }

    /** Whether the bubble is held over the cross. */
    private boolean nearTarget() {
        if (targetBox == null || box == null) return false;
        int[] a = new int[2], b = new int[2];
        box.getLocationOnScreen(a);
        targetBox.getLocationOnScreen(b);
        float dx = a[0] + box.getWidth() / 2f - (b[0] + targetBox.getWidth() / 2f);
        float dy = a[1] + box.getHeight() / 2f - (b[1] + targetBox.getHeight() / 2f);
        return targetBox.getWidth() > 0 && Math.hypot(dx, dy) < dp(80);
    }

    private final class Drag implements View.OnTouchListener {
        private float downX, downY;
        private int fromX, fromY;
        private boolean moved;

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (settle != null) settle.cancel();
                    downX = e.getRawX();
                    downY = e.getRawY();
                    fromX = at.x;
                    fromY = at.y;
                    moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                    if (!moved && Math.hypot(dx, dy) < ViewConfiguration.get(BubbleService.this).getScaledTouchSlop()) return true;
                    moved = true;
                    showTarget(true);
                    at.x = fromX + Math.round(dx);
                    at.y = fromY + Math.round(dy);
                    wm.updateViewLayout(box, at);
                    boolean over = nearTarget();
                    if (over != overTarget && targetBox != null) {
                        overTarget = over;
                        targetBox.getChildAt(0).animate().scaleX(over ? 1.25f : 1f).scaleY(over ? 1.25f : 1f).setDuration(120).start();
                        box.setAlpha(over ? 0.6f : 1f);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    boolean remove = moved && nearTarget();
                    showTarget(false);
                    if (!moved && e.getActionMasked() == MotionEvent.ACTION_UP) v.performClick();
                    else if (remove) leave();
                    else settle();
                    return true;
                }
                default:
                    return false;
            }
        }
    }

    /** Slides to the nearer side of the screen and remembers the place. */
    private void settle() {
        Rect frame = frame();
        boolean right = at.x + dp(BOX) / 2f > frame.width() / 2f;
        at.y = clampY(at.y);
        prefs.setBubblePlace(right, at.y / (float) Math.max(1, frame.height()));
        box.setAlpha(1f);
        int target = edgeX(right);
        if (!ValueAnimator.areAnimatorsEnabled()) {
            at.x = target;
            wm.updateViewLayout(box, at);
            return;
        }
        settle = ValueAnimator.ofInt(at.x, target);
        settle.setDuration(Motion.IN);
        settle.setInterpolator(Motion.ARRIVE);
        settle.addUpdateListener(a -> {
            if (box == null) return;
            at.x = (int) a.getAnimatedValue();
            wm.updateViewLayout(box, at);
        });
        settle.start();
    }

    private void open() {
        Intent intent = new Intent(this, AssistActivity.class).setAction(RESUME).putExtra("chat", chatId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            Ui.toast(this, "Open the app to see the chat.");
        }
        stopSelf();
    }

    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (box == null) return;
        // turned, or light and dark swapped: build it again in its place
        boolean wasWorking = working;
        look = Theme.wrap(this);
        remove();
        if (build()) setWorking(wasWorking);
        else stopSelf();
    }

    private void remove() {
        if (settle != null) settle.cancel();
        if (ring != null) ring.stop();
        showTarget(false);
        if (box != null) {
            try {
                wm.removeView(box);
            } catch (RuntimeException ignored) {
                // it was never attached
            }
        }
        box = null;
    }

    @Override
    public void onDestroy() {
        if (cancel != null) cancel.set(true);
        remove();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
