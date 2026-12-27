package com.seldomsolemn.disconnect;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Voice mode: a call with the model on the desktop ({@link VoiceCall}). At the top who is talking, below it what has
 * been said, at the bottom two large buttons, for the microphone and for hanging up.
 *
 * It opens with a call and lasts as long as one. "End" and Back hang up and lead back to the chats. The microphone is
 * never open out of sight: leaving the screen for another app, or turning it off, ends the call.
 */
public final class VoiceActivity extends Activity {
    private static final int REQ_MIC = 1;
    private static final long SLOW_MS = 8000;

    private App app;
    private VoiceCall call;
    /** The microphone is not allowed: there is no call, and the screen says what to do. */
    private boolean denied;

    private TextView presetLine, moreLine;
    private CallRing ring;
    private LinearLayout stage, talk;
    private MainActivity.ChatScroll scroll;
    private LinearLayout list, muteButton, endButton;
    private TextView intro;
    private boolean flat, small; // a phone on its side; the ring has made room for what is said
    private int drawn = -1;
    private String shownState = "";

    // ---------------------------------------------------------------------------------------------
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        Configuration look = Theme.override(base);
        if (look != null) applyOverrideConfiguration(look);
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Theme.apply(this, true);
        app = (App) getApplication();
        setVolumeControlStream(AudioManager.STREAM_VOICE_CALL);
        build();
        call = (VoiceCall) getLastNonConfigurationInstance(); // the phone was turned: the call goes on
        if (call != null) {
            follow();
        } else if (allowed()) {
            begin();
        } else {
            denied = true;
            render();
            if (saved == null) requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, REQ_MIC);
        }
    }

    @Override
    public Object onRetainNonConfigurationInstance() {
        return call;
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (denied && allowed()) begin(); // allowed in Android's settings meanwhile
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (call == null || isChangingConfigurations()) return;
        call.fail("Call ended", "Voice mode only listens while this screen is open.", VoiceCall.AGAIN);
    }

    @Override
    protected void onDestroy() {
        if (call != null) {
            call.changed = null;
            if (!isChangingConfigurations()) call.end();
        }
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        leave();
    }

    private boolean allowed() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (denied && allowed()) begin();
    }

    private void begin() {
        denied = false;
        if (call != null) call.changed = null;
        list.removeAllViews();
        drawn = -1;
        call = new VoiceCall(app);
        follow();
        call.start();
    }

    private void follow() {
        call.changed = this::render;
        render();
    }

    private void leave() {
        if (call != null) call.end();
        finish();
    }

    /** The left button when there is no call: what helps against the reason for it. */
    private void remedy() {
        if (denied) {
            // once Android stops asking, only its settings can change the answer
            if (shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            else startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null)));
        } else if (call.remedy() == VoiceCall.SIGN_IN) {
            leave(); // the chats ask the server something as soon as they are back, and it says to sign in
        } else {
            begin();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // the screen
    private int dp(float v) {
        return Ui.dp(this, v);
    }

    private void build() {
        int wide = getResources().getConfiguration().screenWidthDp, tall = getResources().getConfiguration().screenHeightDp;
        flat = tall < 480 && wide > tall; // what is said beside who says it

        LinearLayout head = Ui.row(this);
        head.addView(Ui.heading(this, "Voice mode"));
        presetLine = Ui.text(this, "", 13.5f, R.color.muted);
        presetLine.setGravity(Gravity.END);
        Ui.singleLine(presetLine);
        head.addView(presetLine, Ui.margins(Ui.lp(0, Ui.WRAP, 1), dp(12), 0, 0, 0));

        stage = Ui.column(this);
        stage.setGravity(Gravity.CENTER);
        ring = new CallRing(this, () -> call == null ? null : call.mine(), () -> call == null ? null : call.its());
        stage.addView(ring, Ui.lp(Ui.MATCH, 0, 1));
        moreLine = Ui.text(this, "", 15, R.color.muted);
        moreLine.setGravity(Gravity.CENTER_HORIZONTAL);
        stage.addView(moreLine, Ui.lp(Ui.MATCH, Ui.WRAP));

        scroll = new MainActivity.ChatScroll(this);
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(dp(20));
        LinearLayout inside = Ui.column(this);
        intro = Ui.text(this, "", 14, R.color.muted);
        inside.addView(intro, Ui.lp(Ui.MATCH, Ui.WRAP));
        list = Ui.column(this);
        inside.addView(list, Ui.lp(Ui.MATCH, Ui.WRAP));
        scroll.addView(inside, new FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP));

        LinearLayout controls = Ui.row(this);
        muteButton = big();
        muteButton.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            if (live()) call.mute(!call.muted());
            else remedy();
        });
        controls.addView(muteButton, Ui.lp(0, Ui.MATCH, 1));
        endButton = big();
        endButton.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            leave();
        });
        controls.addView(endButton, Ui.margins(Ui.lp(0, Ui.MATCH, 1), dp(12), 0, 0, 0));

        int side = Math.max(dp(16), dp((wide - 640) / 2f));
        talk = Ui.column(this);
        if (flat) {
            LinearLayout root = Ui.row(this);
            talk.addView(head, Ui.lp(Ui.MATCH, Ui.WRAP));
            talk.addView(stage, Ui.lp(Ui.MATCH, 0, 1));
            talk.addView(controls, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, dp(8), 0, 0));
            root.addView(talk, Ui.lp(0, Ui.MATCH, 1));
            root.addView(scroll, Ui.margins(Ui.lp(0, Ui.MATCH, 1), dp(24), 0, 0, 0));
            root.setPadding(dp(20), dp(8), dp(20), dp(10));
            setContentView(root);
        } else {
            talk.addView(head, Ui.lp(Ui.MATCH, Ui.WRAP));
            talk.addView(stage);
            talk.addView(scroll);
            talk.addView(controls, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, dp(12), 0, 0));
            talk.setPadding(side, dp(10), side, dp(14));
            setContentView(talk);
        }
        arrange(false);
        Ui.pane(talk, "Voice mode");
    }

    /**
     * Upright, the ring has all the room until there is something to read. Then it gets smaller, and what is said
     * takes the rest of the screen.
     */
    private void arrange(boolean words) {
        if (flat) return;
        small = words;
        int tall = getResources().getConfiguration().screenHeightDp;
        stage.setLayoutParams(words ? Ui.lp(Ui.MATCH, Math.max(dp(210), dp(tall * 0.42f))) : Ui.lp(Ui.MATCH, 0, 1));
        scroll.setLayoutParams(Ui.margins(words ? Ui.lp(Ui.MATCH, 0, 1) : Ui.lp(Ui.MATCH, Ui.WRAP), 0, dp(12), 0, 0));
        intro.setGravity(words ? Gravity.START : Gravity.CENTER_HORIZONTAL);
    }

    /** One of the two buttons at the bottom: as large as a thumb that does not look, with its word beside its icon. */
    private LinearLayout big() {
        LinearLayout b = Ui.row(this);
        b.setGravity(Gravity.CENTER);
        b.setMinimumHeight(dp(76));
        b.setPadding(dp(12), dp(12), dp(12), dp(12));
        b.addView(Ui.icon(this, R.drawable.ic_mic, R.color.text), Ui.margins(Ui.lp(dp(28), dp(28)), 0, 0, dp(10), 0));
        TextView word = Ui.text(this, "", 18, R.color.text);
        Ui.medium(word);
        b.addView(word);
        Ui.tappable(b);
        return b;
    }

    private void paint(LinearLayout b, int icon, String word, int ground) {
        String look = icon + word + ground;
        if (look.equals(b.getTag())) return;
        b.setTag(look);
        int on = Color.luminance(ground) > 0.18f ? 0xFF101114 : 0xFFFFFFFF;
        ImageView mark = (ImageView) b.getChildAt(0);
        mark.setVisibility(icon == 0 ? View.GONE : View.VISIBLE);
        if (icon != 0) mark.setImageResource(icon);
        mark.setColorFilter(on);
        TextView words = (TextView) b.getChildAt(1);
        words.setText(word);
        words.setTextColor(on);
        words.setTextSize(TypedValue.COMPLEX_UNIT_SP, word.length() > 12 ? 16 : 18);
        words.setGravity(Gravity.CENTER);
        b.setBackground(Ui.ripple(this, Ui.round(this, ground, 38), 38));
        b.setContentDescription(word);
    }

    private boolean live() {
        return call != null && !call.over();
    }

    private void render() {
        if (isDestroyed()) return;
        boolean live = live();
        if (live) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        String preset = call == null ? null : call.preset();
        presetLine.setText(preset == null ? " " : preset.isEmpty() ? "No preset" : "Preset: " + preset);
        renderState(live);
        renderLines();

        int plain = Ui.color(this, R.color.surface2), red = Ui.color(this, R.color.danger);
        if (live) {
            boolean muted = call.muted();
            paint(muteButton, muted ? R.drawable.ic_mic_off : R.drawable.ic_mic, muted ? "Unmute" : "Mute", muted ? Ui.color(this, R.color.text) : plain);
            Ui.state(muteButton, muted ? "Microphone off" : "Microphone on");
            int state = call.turns.state();
            Ui.enable(muteButton, state != Turns.CONNECTING && state != Turns.WARMING);
            paint(endButton, R.drawable.ic_hang_up, "End", red);
            endButton.setContentDescription("End call");
        } else {
            Ui.enable(muteButton, true);
            Ui.state(muteButton, null);
            paint(muteButton, 0, denied ? "Allow microphone" : call != null && call.remedy() == VoiceCall.SIGN_IN ? "Sign in" : "Call again", Ui.color(this, R.color.accent));
            paint(endButton, 0, "Close", plain);
        }
    }

    private void renderState(boolean live) {
        String what, more = "";
        int kind = CallRing.REST;
        boolean turn = false; // one of the states that follow each other as you talk
        if (denied) {
            kind = CallRing.OFF;
            what = "Voice mode needs your microphone";
            more = "Your voice goes to your own server, and only while this screen is open.";
        } else if (!live) {
            kind = CallRing.OFF;
            what = call.problem() == null ? "Call ended" : call.problem();
            more = call.advice() == null ? "" : call.advice();
        } else if (call.held()) {
            kind = CallRing.OFF;
            what = "On hold";
            more = "Another app is using the sound. The call goes on when it's done.";
        } else {
            int state = call.turns.state();
            boolean muted = call.muted();
            turn = true;
            switch (state) {
                case Turns.CONNECTING:
                    turn = false;
                    kind = CallRing.WAITING;
                    what = "Connecting…";
                    more = "Your voice goes to your own server, and only while this screen is open.";
                    break;
                case Turns.WARMING:
                    turn = false;
                    kind = CallRing.WAITING;
                    what = "Warming up…";
                    more = "Getting the model and microphone ready. Wait for \"Listening\" before you talk.";
                    break;
                case Turns.YOU:
                    what = "You're talking";
                    if (call.turns.waiting()) more = "The reply is paused.";
                    kind = CallRing.YOU;
                    break;
                case Turns.THINKING:
                    what = "Thinking";
                    if (call.turns.thinking(SystemClock.elapsedRealtime()) > SLOW_MS) more = "Still working. If the model was asleep, waking it can take two minutes.";
                    kind = CallRing.THINKING;
                    break;
                case Turns.SPEAKING:
                    what = "The model is talking";
                    more = muted ? "You're muted. Unmute to interrupt." : "Talk to interrupt.";
                    kind = CallRing.MODEL;
                    break;
                default:
                    what = muted ? "You're muted" : "Listening";
                    more = muted ? "The model can't hear you." : "Go ahead and talk.";
                    turn = !muted;
                    if (muted) kind = CallRing.OFF;
                    break;
            }
        }
        ring.show(kind);
        if (!more.contentEquals(moreLine.getText())) moreLine.setText(more);
        if (what.equals(shownState)) return;
        shownState = what;
        TextView stateLine = ring.words();
        ring.say(what);
        // A screen reader says when the call begins, ends or stops hearing you. It does not say whose turn it is each
        // time that changes: it would talk over the very voice it tells about.
        stateLine.setAccessibilityLiveRegion(turn ? View.ACCESSIBILITY_LIVE_REGION_NONE : View.ACCESSIBILITY_LIVE_REGION_POLITE);
    }

    // ---- what has been said --------------------------------------------------------------------------
    private void renderLines() {
        intro.setText(call == null || call.preset() == null ? "" : call.writes() ? "This call starts fresh and isn't saved to your chats."
                : "This call starts fresh and isn't saved to your chats. The model's words show up here. Yours don't, because it hears your voice directly.");
        int n = call == null ? 0 : call.turns.lines.size();
        intro.setVisibility(intro.length() == 0 || n > 0 ? View.GONE : View.VISIBLE);
        if (call == null) return;
        ring.wide(n == 0);
        if (n > 0 != small && !flat) {
            Motion.change(talk);
            arrange(n > 0);
        }
        boolean speaking = live() && call.turns.state() == Turns.SPEAKING;
        int look = call.turns.version * 2 + (speaking ? 1 : 0);
        if (look == drawn) return;
        drawn = look;
        for (int i = 0; i < n; i++) {
            Turns.Line line = call.turns.lines.get(i);
            View there = list.getChildAt(i);
            if (there == null || there.getTag() != line) {
                there = row(line);
                list.addView(there, i, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, dp(12), 0, 0));
                Motion.enter(there);
            }
            fill((LinearLayout) there, line, speaking && i == n - 1);
        }
        while (list.getChildCount() > n) list.removeViewAt(n);
    }

    /** As in a chat: yours in a bubble on the right, the model's across the screen. */
    private LinearLayout row(Turns.Line line) {
        LinearLayout row = Ui.column(this);
        row.setTag(line);
        TextView words = Ui.text(this, "", line.who == Turns.Line.MODEL ? 18 : 15.5f, line.who == Turns.Line.NOTICE ? R.color.danger : R.color.text);
        if (line.who == Turns.Line.MINE) {
            row.setGravity(Gravity.END);
            words.setBackground(Ui.round(this, Ui.color(this, R.color.user_bubble), 18));
            words.setPadding(dp(14), dp(8), dp(14), dp(8));
        }
        row.addView(words, Ui.lp(Ui.WRAP, Ui.WRAP));
        TextView cut = Ui.text(this, "You interrupted", 13.5f, R.color.muted);
        cut.setVisibility(View.GONE);
        row.addView(cut, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), 0, dp(2), 0, 0));
        return row;
    }

    /** {@code speaking}: this is being heard now, and the sentence it has come to stands out from those before. */
    private void fill(LinearLayout row, Turns.Line line, boolean speaking) {
        TextView words = (TextView) row.getChildAt(0);
        boolean unwritten = line.who == Turns.Line.MINE && line.text.isEmpty();
        String text = unwritten ? "You talked for " + Math.max(1, Math.round(line.ms / 1000f)) + " s" : line.text;
        SpannableString shown = new SpannableString(text);
        if (speaking && line.who == Turns.Line.MODEL && line.latest > 0) {
            shown.setSpan(new ForegroundColorSpan(Ui.color(this, R.color.muted)), 0, line.latest, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        words.setText(shown);
        words.setContentDescription(unwritten ? text : (line.who == Turns.Line.MINE ? "You: " : line.who == Turns.Line.MODEL ? "Model: " : "Problem: ") + text);
        row.getChildAt(1).setVisibility(line.cut ? View.VISIBLE : View.GONE);
    }
}
